package com.termux.app.terminal.pager;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.Context;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.animation.AccelerateDecelerateInterpolator;
import android.widget.HorizontalScrollView;
import android.widget.OverScroller;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.R;
import com.termux.app.TermuxAppConstants;
import com.termux.view.ElasticOverdrag;
import com.termux.view.FiniteMath;

import java.util.ArrayList;
import java.util.List;

/**
 * The session tab strip, with the same elastic ("rubber band") over-drag the terminal pager has.
 *
 * <p>In the ordinary panel, while the tabs fit inside the window there is no end to pull away
 * from and the strip is deliberately inert (see {@link #overScrollBy}). The over-terminal strip
 * is the exception: it floats centered and stays elastic even when it fits, so a pull in either
 * direction still stretches it. Mirrors {@link PagerOverscrollController} (a
 * {@code ViewPager2} cannot be subclassed into one) — same {@link ElasticOverdrag} model, same
 * accumulators/bleed/spring/fly-out, so a pull feels identical on both surfaces; read that
 * class's doc for the shared reasoning. Only the genuinely different parts are documented here.
 *
 * <h2>1. Unconsumed finger travel</h2>
 * The pager reconstructs it from a spy {@code EdgeEffect}; a {@link HorizontalScrollView} has no
 * such hook, but {@code overScrollBy} hands over the delta, position and range directly, so the
 * unconsumed slice is plain arithmetic — no touch or velocity tracking needed.
 *
 * <h2>2. What gets displaced</h2>
 * The strip translates its content child, not the {@link HorizontalScrollView} itself. That is
 * load-bearing: a {@link android.ViewGroup} undoes a child's translation when dispatching touch,
 * so translating the scrolling container would shift every {@code MotionEvent} and corrupt its
 * gesture maths. Translating the content leaves {@code getScrollX()}, child-index arithmetic and
 * {@code PagerSnapHelper} reading the real layout while looking identical.
 *
 * <h2>3. When a fling has "run into the end"</h2>
 * A clamped {@code OverScroller} fling stops <b>precisely on</b> the end with no leftover delta,
 * so watching for unconsumed travel sees nothing. The rule is positional: <b>a fling frame that
 * leaves the scroll position pinned to either end of the range is an impact</b> — covering
 * landing on, clamping onto, and starting on the end.
 *
 * <h2>4. No diagnostics in this class</h2>
 * This ships from {@code src/main}: no counters, dumps or test toggles. Release builds keep
 * {@code -dontobfuscate} for readable stack traces, while R8 still shrinks and optimizes code.
 * Observation now lives in {@code TermuxDebugCommandReceiver} ({@code tabs} /
 * {@code tabs watch}) via public {@link android.view.View} API.
 */
public class ElasticHorizontalScrollView extends HorizontalScrollView {

    /** Stateless curve shared by the centring and handoff animations. */
    private static final AccelerateDecelerateInterpolator ACCELERATE_DECELERATE =
            new AccelerateDecelerateInterpolator();

    /** The first (left) end of the list: the content is pulled to the RIGHT, so translationX > 0. */
    private static final int DIRECTION_LEFT = -1;

    /** The last (right) end of the list: the content is pulled to the LEFT, so translationX < 0. */
    private static final int DIRECTION_RIGHT = 1;

    /**
     * How long the scroller may be silent before later frames are no longer assumed to belong to
     * this view's fling — a live fling delivers a frame every animation frame; see
     * {@link #mFlingArmed}.
     */
    private static final long FLING_IDLE_NANOS =
            TermuxAppConstants.Overview.FLING_IDLE_MS * 1_000_000L;

    /**
     * Time for the fitted strip's centring offset to follow a width change. Kept equal to the
     * tab row's LayoutTransition.CHANGING so a selection that reveals/hides a close button
     * moves the row and its centring together instead of jumping the whole strip sideways.
     */
    private static final long CENTER_REFLOW_DURATION_MS =
            TermuxAppConstants.TabStrip.REFLOW_DURATION_MS;

    /**
     * The damped displacement currently applied on top of the centering offset, in px. The
     * content's actual {@code translationX} is {@link #mCenterTranslationPx} plus this value.
     */
    private float mTranslationPx;

    /** Mirrored pager displacement, scaled to this strip's maximum overscroll. */
    private float mPagerOverscrollPx;

    /** True while the pager's physical over-drag supplies the displacement. */
    private boolean mPagerOverscrollActive;

    /**
     * Ignore pager over-drag updates until the pager reports zero, after the user grabbed the
     * strip while the pager was springing back from its own over-drag.
     */
    private boolean mPagerOverscrollSuppressed;

    /** Fly-out, spring-back and raw-accumulator state shared with the other elastic surfaces. */
    private final ElasticOverscrollState mOverscroll =
            new ElasticOverscrollState(new Surface());

    // ── fling bookkeeping ──────────────────────────────────────────────────────────────────
    // One flag per hole in "a fling ran into the end of the list":
    //   mFlingFrameSeen   — a fling frame arrived since the last settle check (still travelling),
    //   mFlingImpactSpent — the one bounce per fling has already been played,
    //   mDragPullAbsorbed — the release that launched this fling already held a pull, so the
    //                       impulse must not be stacked on top of it.
    private boolean mFlingFrameSeen;
    private boolean mFlingImpactSpent;
    private boolean mDragPullAbsorbed;

    /**
     * True while the scroller frames arriving are a fling this view launched. Armed by
     * {@link #fling(int)}, disarmed by {@link #mFlingDisarm} after {@link #TermuxAppConstants.Overview.FLING_IDLE_MS} of
     * silence. Needed because {@code HorizontalScrollView} also starts the same private
     * {@code OverScroller} from {@code smoothScrollBy}/{@code smoothScrollTo} (both final), whose
     * frames are indistinguishable from a fling's — a programmatic scroll finishing on an end
     * must not read as an impact. Nothing in {@code TermuxSessionTabsController} uses those, but
     * the guard keeps that true by construction rather than by luck.
     */
    private boolean mFlingArmed;

    /** Timestamp of the previous fling frame, for {@link #onFlingFrame}'s speed measurement. */
    private long mLastFlingFrameNanos;

    /**
     * The speed the fling is carrying, in px/s — refreshed by every frame the list absorbed and
     * left alone by the frames it did not, so by the time a frame leaves the strip on an end it
     * still holds the last speed the fling genuinely had. See {@link #onFlingFrame}.
     */
    private float mFlingArrivalPxPerSec;

    /**
     * The velocity the fling was launched with, as handed to {@link #fling(int)} (signed, px/s).
     * The fallback for {@link #mFlingArrivalPxPerSec}: a fling that reaches the wall with no
     * in-range frame in front of it had nothing in between to slow it down, so it arrived at
     * exactly the speed it left with.
     */
    private float mFlingLaunchVelocityPx;

    /** Deferred {@link #settleNow()} — see {@link #ensureSettled()} for why it is posted. */
    private final Runnable mSettleRunnable = this::settleNow;

    /**
     * Fired on ACTION_DOWN before the strip handles the gesture. The tabs controller uses it to
     * release the right-edge pin as soon as the user grabs the strip.
     */
    @Nullable
    private Runnable mOnUserInteraction;

    /** Listener for the coupled mode's viewport-width virtual padding. */
    public interface OnTabStripGestureListener {
        void onBegin();
        void onEnd(boolean canceled);
    }

    /** Called synchronously after the strip's scrollX actually changes (never for pager writes). */
    @Nullable
    private Runnable mOnStripScrollChanged;

    /** Called when a strip touch gesture begins/ends, including child-handled taps. */
    @Nullable
    private OnTabStripGestureListener mOnStripGesture;

    /** Called once the coupled strip's own inertial fling has stopped or been cancelled. */
    @Nullable
    private Runnable mOnStripFlingEnd;

    /**
     * Called after the strip's elastic over-drag displacement changes in coupled mode, with the
     * signed displacement in px and the strip's maximum possible displacement. Includes the
     * spring-back and fly-out frames, so the pager mirror returns to zero with the strip.
     */
    public interface OnTabStripOverscrollListener {
        void onTabStripOverscroll(float translationPx, float maxPullPx);
    }

    @Nullable
    private OnTabStripOverscrollListener mOnStripOverscroll;

    /**
     * In coupled mode the strip runs its own {@link OverScroller} fling instead of the widget's
     * private one, so the strip keeps its native inertia while the pager is driven along and the
     * coupler learns the exact end of the fling (or stops it) without reflection.
     */
    @Nullable
    private OverScroller mCoupledScroller;
    private boolean mCoupledFlingActive;

    /** True while a touch stream is down on this scroll view. */
    private boolean mUserTouching;

    /** Suppresses the scroll-changed callback while the pager owns the strip scroll write. */
    private boolean mSuppressStripScrollCallback;

    /**
     * Coupled mode: scrolling the tab strip drives the session pager and the strip's
     * HorizontalScrollView range is virtualized to span the first-to-last tab centers.
     */
    private boolean mTabStripCoupled;

    /** Original XML padding of the tab row, saved before coupled mode rewrites it. */
    private boolean mCoupledBasePaddingCaptured;
    private int mCoupledBasePadLeft;
    private int mCoupledBasePadRight;

    /**
     * Center the content child when the whole strip is narrower than this viewport. Used by the
     * over-terminal mode, where the strip floats above the terminal and should not look glued to
     * the left edge when there are only one or two tabs. Once the tabs overflow, normal scrolling
     * takes over and the content starts at the leading edge again.
     */
    private boolean mCenterContentWhenFits;

    /**
     * Current centering offset, kept separate from the elastic displacement. It is applied as
     * translationX rather than by moving the child's layout left: a LayoutTransition or a normal
     * layout pass can re-run layout for the tab row without the old {@code getLeft()} offset, and
     * the strip then visibly snapped back to the leading edge. Translation is not reset by layout.
     */
    private float mCenterTranslationPx;

    /**
     * Target of the current centring move. Layout can run repeatedly while a width transition is
     * in flight; comparing against the target, not the animated value, keeps those passes from
     * restarting the same move.
     */
    private float mCenterTargetPx;

    /**
     * True while the controller is driving the content width frame by frame (a tab opening or a
     * width-collapsing close). In that mode the width change is already the animation, so the
     * centring offset must follow the live width directly instead of starting a second glide that
     * would lag every frame.
     */
    private boolean mCenterTracksContentWidth;

    /** Animates a centring change between two fitted-strip offsets; null once settled. */
    @Nullable
    private ValueAnimator mCenterAnimator;

    /**
     * Temporary visual-only offset used when the strip crosses between fitted centring and
     * overflow scrolling. The two layout models have no common scroll position at the moment
     * they switch (a fitted strip has no scroll range at all), so the canonical values alone
     * would move the whole row in one frame. This offset keeps the chosen visual anchor for the
     * first frame of the new model and then glides to zero with the normal reflow timing.
     *
     * <p>The anchor is not always the leading edge. A row pinned to the right end (a new tab
     * opening, or a full strip being closed while scrolled to the end) is perceived by its
     * trailing edge, so carrying the leading edge there would unpin the (+) button and make it
     * jump away from the viewport edge.</p>
     */
    private float mHandoffTranslationPx;

    /** Animates {@link #mHandoffTranslationPx} back to zero; null once settled. */
    @Nullable
    private ValueAnimator mHandoffAnimator;

    private static final int HANDOFF_ANCHOR_START = 0;
    private static final int HANDOFF_ANCHOR_CENTER = 1;
    private static final int HANDOFF_ANCHOR_END = 2;

    /** Whether the previous layout had usable width information and whether it fit. */
    private boolean mHasLayout;
    private boolean mFits;

    /**
     * Viewport width of the last live layout. A LayoutTransition.CHANGING can suppress the
     * container's layout while the ScrollView itself is still laid out, so the {@code changed}
     * flag of the pass that finally lands may be false. Comparing this value detects a resize
     * that arrived during the suppressed window.
     */
    private int mLastLiveViewportWidth;

    /**
     * Keeps the trailing edge of an overflowing row at the viewport's end. The tabs controller
     * owns the lifetime of this anchor around a tab add; applying it here makes the anchor part
     * of the same layout pass as the width change instead of a second listener pass that can
     * race the centring code.
     */
    private boolean mEndPinned;

    /**
     * Coupled-mode progress of the add pin, from 0 at the tab's insertion to 1 when its width
     * animation finishes. The pinned scroll target interpolates from the scroll position at
     * insertion to the final end, so adding a tab does not teleport the strip before its width
     * animation starts. Uncoupled mode always pins directly and keeps this at 1.
     */
    private float mEndPinProgress = 1f;

    /** Scroll position captured when the current add pin was armed, in coupled mode. */
    private int mEndPinStartScrollX;

    /** Old trailing-end scroll captured when the coupled add pin was armed. */
    private int mEndPinOldMaxScrollX;

    /** Coupled close-scroll runs while width-collapsing closes drive the row. */
    private final List<CoupledCloseRun> mCoupledCloseRuns = new ArrayList<>();

    /** State for one width-collapsing close; overlapping closes track independently. */
    private static final class CoupledCloseRun {
        final View closingTab;
        final View activeTab;
        final float drift;
        float progress;

        CoupledCloseRun(View closingTab, View activeTab, float drift) {
            this.closingTab = closingTab;
            this.activeTab = activeTab;
            this.drift = drift;
        }
    }

    /**
     * Set by a close animation that clears per-tab translations in the same layout that removes
     * a tab slot. That layout must land the centring offset immediately and must not bridge a
     * fitted/overflow change; see {@link #snapCenterOnNextLayout()}.
     */
    private boolean mSnapCenterOnNextLayout;

    /** {@link #mFlingArmed}'s expiry — see {@link #armFlingLifetime()}. */
    private final Runnable mFlingDisarm = () -> mFlingArmed = false;

    public ElasticHorizontalScrollView(Context context) {
        this(context, null);
    }

    public ElasticHorizontalScrollView(Context context, AttributeSet attrs) {
        this(context, attrs, 0);
    }

    public ElasticHorizontalScrollView(Context context, AttributeSet attrs, int defStyleAttr) {
        this(context, attrs, defStyleAttr, 0);
    }

    public ElasticHorizontalScrollView(Context context, AttributeSet attrs, int defStyleAttr,
                                       int defStyleRes) {
        super(context, attrs, defStyleAttr, defStyleRes);
        // OVER_SCROLL_NEVER for the same reason the pager's controller sets it: the platform's
        // edge glow / stretch would otherwise stack on top of the elastic displacement rather
        // than being replaced by it. It also pins View#overScrollBy's clamp to exactly
        // [0, scrollRange] (maxOverScrollX is zeroed in this mode), which is what makes the
        // unconsumed-delta arithmetic in overScrollBy() exact.
        setOverScrollMode(View.OVER_SCROLL_NEVER);
    }

    public void setOnUserInteractionListener(@Nullable Runnable listener) {
        mOnUserInteraction = listener;
    }

    public void setOnTabStripScrollChangedListener(@Nullable Runnable listener) {
        mOnStripScrollChanged = listener;
    }

    public void setOnTabStripGestureListener(@Nullable OnTabStripGestureListener listener) {
        mOnStripGesture = listener;
    }

    public void setOnTabStripFlingEndListener(@Nullable Runnable listener) {
        mOnStripFlingEnd = listener;
    }

    public void setOnTabStripOverscrollListener(
            @Nullable OnTabStripOverscrollListener listener) {
        mOnStripOverscroll = listener;
    }

    /** True while the strip's own coupled-mode inertia fling is running. */
    public boolean isTabStripFlingActive() {
        return mCoupledFlingActive;
    }

    /** Abort the coupled-mode inertial fling, if any, and notify the listener once. */
    public void stopTabStripFling() {
        if (!mCoupledFlingActive) {
            return;
        }
        mCoupledFlingActive = false;
        if (mCoupledScroller != null) {
            mCoupledScroller.abortAnimation();
        }
        if (mOnStripFlingEnd != null) {
            mOnStripFlingEnd.run();
        }
    }

    /** True while a finger is down on the strip. */
    public boolean isStripUserTouching() {
        return mUserTouching;
    }

    /**
     * Switch the strip between the legacy layout and the coupled virtual-padding model.
     *
     * <p>When coupled, {@link #onMeasure} writes symmetrical horizontal padding onto the tab
     * row so its scroll range starts at the first tab's center and ends at the last tab's
     * center, with the current scroll marker at the viewport center. The range is always at
     * least one viewport wide, so the fitted/centered path stays off and the normal scroll
     * arithmetic in {@code TabStripScroller} works unchanged.</p>
     */
    public void setTabStripCoupled(boolean coupled) {
        if (mTabStripCoupled == coupled) {
            return;
        }
        stopTabStripFling();
        clearPagerOverscroll();
        mPagerOverscrollSuppressed = false;
        mTabStripCoupled = coupled;
        mEndPinProgress = 1f;
        mEndPinStartScrollX = 0;
        mEndPinOldMaxScrollX = 0;
        clearCoupledCloseTracking();
        if (coupled) {
            captureCoupledBasePadding();
            clearHandoff();
            snapCenterOnNextLayout();
            // Finish any legacy fling before coupling takes over so it cannot resume later when
            // the preference is turned back off.
            if (getChildCount() > 0) {
                super.fling(0);
                super.computeScroll();
            }
        } else {
            restoreCoupledBasePadding();
            snapCenterOnNextLayout();
        }
        requestLayout();
    }

    public boolean isTabStripCoupled() {
        return mTabStripCoupled;
    }

    /**
     * Mirror the pager's physical elastic over-drag on the strip.
     *
     * <p>Same symmetric mapping as {@link PagerOverscrollController#setTabStripOverscroll}:
     * the pager supplies its signed displacement and cap, and the fraction is applied to this
     * strip's own cap. While active the strip's physical elastic state is suspended so the two
     * sources cannot stack or overwrite each other.</p>
     */
    public void setPagerOverscroll(float pagerDisplacementPx, float pagerMaxPullPx) {
        if (!mTabStripCoupled) {
            clearPagerOverscroll();
            return;
        }
        final float scaledPx = ElasticOverscrollMath.scaleOverscroll(
            pagerDisplacementPx, pagerMaxPullPx, extentPx());
        if (scaledPx == 0f) {
            mPagerOverscrollSuppressed = false;
            clearPagerOverscroll();
            return;
        }
        if (mPagerOverscrollSuppressed) {
            return;
        }
        if (!mPagerOverscrollActive) {
            mPagerOverscrollActive = true;
            // Drop the strip's own physical pull/spring before taking over the displacement.
            mOverscroll.reset();
            removeCallbacks(mSettleRunnable);
        }
        if (mPagerOverscrollPx == scaledPx) {
            return;
        }
        mPagerOverscrollPx = scaledPx;
        applyContentTranslation();
    }

    /** Stop mirroring the pager's over-drag and drop the mirrored displacement. */
    public void clearPagerOverscroll() {
        if (!mPagerOverscrollActive && mPagerOverscrollPx == 0f) {
            return;
        }
        mPagerOverscrollActive = false;
        mPagerOverscrollPx = 0f;
        applyContentTranslation();
    }

    /** Scroll the strip on behalf of the pager without treating it as a user scroll. */
    public void scrollFromPager(int x) {
        scrollProgrammatically(x, 0);
    }

    /**
     * Scroll the strip from code (selection centring, clamp, pin, followSwipe) without notifying
     * the coupled strip-to-pager listener. A programmatic jump that happens to land while a
     * finger is down on the strip (for example the centring scroll a tab tap triggers) must not
     * be read as the finger dragging the strip.
     */
    public void scrollProgrammatically(int x, int y) {
        final boolean wasSuppressed = mSuppressStripScrollCallback;
        mSuppressStripScrollCallback = true;
        try {
            scrollTo(x, y);
        } finally {
            mSuppressStripScrollCallback = wasSuppressed;
        }
    }

    private void captureCoupledBasePadding() {
        if (mCoupledBasePaddingCaptured || getChildCount() == 0) {
            return;
        }
        final View child = getChildAt(0);
        mCoupledBasePadLeft = child.getPaddingLeft();
        mCoupledBasePadRight = child.getPaddingRight();
        mCoupledBasePaddingCaptured = true;
    }

    private void restoreCoupledBasePadding() {
        if (!mCoupledBasePaddingCaptured || getChildCount() == 0) {
            return;
        }
        final View child = getChildAt(0);
        // Coupled mode only rewrites horizontal padding; vertical padding is owned by the
        // activity's panel-position logic and must keep its current value.
        if (child.getPaddingLeft() != mCoupledBasePadLeft
                || child.getPaddingRight() != mCoupledBasePadRight) {
            child.setPadding(mCoupledBasePadLeft, child.getPaddingTop(),
                    mCoupledBasePadRight, child.getPaddingBottom());
        }
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        if (!mTabStripCoupled) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec);
            return;
        }
        captureCoupledBasePadding();
        super.onMeasure(widthMeasureSpec, heightMeasureSpec);

        final View child = getChildCount() > 0 ? getChildAt(0) : null;
        if (!(child instanceof ViewGroup)) {
            return;
        }
        final int viewport = getMeasuredWidth() - getPaddingLeft() - getPaddingRight();
        if (viewport <= 0) {
            return;
        }
        final int[] padding = computeCoupledHorizontalPadding((ViewGroup) child, viewport);
        final int padLeft = padding[0];
        final int padRight = padding[1];
        if (child.getPaddingLeft() == padLeft && child.getPaddingRight() == padRight) {
            return;
        }
        child.setPadding(padLeft, child.getPaddingTop(), padRight, child.getPaddingBottom());
        // The tab row's measured width just changed; run the ScrollView measure again so its
        // own measured size and scroll range reflect the new virtual padding in this pass.
        super.onMeasure(widthMeasureSpec, heightMeasureSpec);
    }

    /**
     * Compute the row's horizontal padding from the children's measured geometry (independent
     * of the row's current padding, so one remeasure converges).
     */
    private static int[] computeCoupledHorizontalPadding(@NonNull ViewGroup row, int viewport) {
        int offset = 0;
        int firstCenter = -1;
        int lastCenter = -1;
        for (int i = 0, n = row.getChildCount(); i < n; i++) {
            final View child = row.getChildAt(i);
            if (child == null || child.getVisibility() == View.GONE) {
                continue;
            }
            int leftMargin = 0;
            int rightMargin = 0;
            final ViewGroup.LayoutParams lp = child.getLayoutParams();
            if (lp instanceof ViewGroup.MarginLayoutParams) {
                final ViewGroup.MarginLayoutParams mlp = (ViewGroup.MarginLayoutParams) lp;
                leftMargin = mlp.leftMargin;
                rightMargin = mlp.rightMargin;
            }
            final int width = child.getMeasuredWidth();
            final int childLeft = offset + leftMargin;
            final int center = childLeft + width / 2;
            offset += leftMargin + width + rightMargin;
            if (child.getId() != R.id.new_session_tab_button) {
                if (firstCenter < 0) {
                    firstCenter = center;
                }
                lastCenter = center;
            }
        }
        final int totalRaw = offset;
        // Split viewport half-widths as floor/ceil so the full range always fits
        // padLeft + totalRaw + padRight = viewport + (lastCenter - firstCenter).
        // With a single tab the span is zero and the row still measures exactly one
        // viewport wide, keeping it out of the fitted/centred path.
        final int halfLeft = viewport / 2;
        final int halfRight = viewport - halfLeft;
        if (firstCenter < 0 || lastCenter < 0) {
            final int free = Math.max(0, viewport - totalRaw);
            final int left = free / 2;
            return new int[]{left, free - left};
        }
        final int trailingRaw = totalRaw - lastCenter;
        return new int[]{
                Math.max(0, halfLeft - firstCenter),
                Math.max(0, halfRight - trailingRaw)
        };
    }

    /**
     * Center the tab row inside the viewport while it fits. A requestLayout is enough: the
     * position is decided from the measured widths in {@link #onLayout}.
     *
     * <p>This is also the over-terminal mode. Unlike the ordinary fitted strip, the centered
     * strip stays elastic even when the tabs do not fill the viewport: see
     * {@link #overScrollBy}.
     */
    public void setCenterContentWhenFits(boolean center) {
        if (mCenterContentWhenFits == center) {
            return;
        }
        mCenterContentWhenFits = center;
        if (!center) {
            // Leaving overlay mode must not wait for the next layout to drop the offset.
            clearHandoff();
            settleCenterTranslation(0f);
        }
        requestLayout();
    }

    /**
     * Declare whether the caller is currently driving the content width frame by frame.
     *
     * <p>An open or a width-collapsing close writes the tab's width on every frame. The container
     * is laid out live for each of those writes, so the fitted strip's centring offset can simply
     * follow the new width in the same frame. Leaving the normal 220 ms centring glide in place
     * would make the offset chase every intermediate width and settle long after the width
     * animation has ended. A discrete reflow (selection, title) does not call this: there the
     * width is not animated by the caller, and the centring glide is the only motion.</p>
     */
    public void setCenterTracksContentWidth(boolean tracks) {
        mCenterTracksContentWidth = tracks;
    }

    /**
     * The committed visible mode: true when the last live layout had the row narrower than the
     * viewport. It deliberately does not use the measured width, which runs ahead while a
     * LayoutTransition.CHANGING suppresses the container's real layout.
     */
    public boolean isContentFitted() {
        return mHasLayout && mFits;
    }

    /**
     * The committed mode used by the close animation: the strip fits AND is drawn centred.
     * Resolving from the same laid-out state as {@link #onLayout} keeps the close mode and the
     * centring mode from using different width sources.
     */
    public boolean isCenteredFitted() {
        return mCenterContentWhenFits && mHasLayout && mFits;
    }

    /**
     * True when the content's measured and laid-out widths agree. A running CHANGING transition
     * suppresses the container's layout, leaving {@code getMeasuredWidth()} new and
     * {@code getWidth()} old until the transition's deferred layout lands.
     */
    public boolean isLayoutLive() {
        final View content = getChildCount() > 0 ? getChildAt(0) : null;
        final int viewportWidth = getWidth() - getPaddingLeft() - getPaddingRight();
        return mHasLayout && content != null && viewportWidth > 0
                && content.getMeasuredWidth() == content.getWidth();
    }

    /** Current centring offset, before the elastic and handoff displacements. */
    public float getCenterTranslationPx() {
        return mCenterTranslationPx;
    }

    /** Current temporary fitted/overflow handoff offset. */
    public float getHandoffTranslationPx() {
        return mHandoffTranslationPx;
    }

    /**
     * Keep the trailing edge of an overflowing row against the viewport's end.
     *
     * <p>The tabs controller turns this on while a new tab opens. The scroll position is then
     * part of the same {@link #onLayout} pass that measures the new width, so the add button
     * cannot be pinned by a later listener after the centring transition has already been
     * captured. When the row still fits there is no scroll range and the anchor has no effect.</p>
     */
    public void setEndPinned(boolean pinned) {
        if (!pinned) {
            mEndPinned = false;
            mEndPinProgress = 1f;
            mEndPinStartScrollX = 0;
            mEndPinOldMaxScrollX = 0;
            return;
        }
        if (mEndPinned) {
            return;
        }
        mEndPinned = true;
        if (mTabStripCoupled) {
            mEndPinStartScrollX = getScrollX();
            mEndPinOldMaxScrollX = currentMaxScrollX();
            mEndPinProgress = 0f;
        } else {
            mEndPinStartScrollX = 0;
            mEndPinOldMaxScrollX = 0;
            mEndPinProgress = 1f;
        }
    }

    private int currentMaxScrollX() {
        final View content = getChildCount() > 0 ? getChildAt(0) : null;
        final int viewportWidth = getWidth() - getPaddingLeft() - getPaddingRight();
        if (content == null || viewportWidth <= 0) {
            return 0;
        }
        final int contentWidth = content.getWidth() > 0
                ? content.getWidth() : content.getMeasuredWidth();
        return Math.max(0, contentWidth - viewportWidth);
    }

    /** Advance the coupled add-pin interpolation; 0 keeps the current scroll, 1 pins to end. */
    public void setEndPinProgress(float progress) {
        if (!mTabStripCoupled || !FiniteMath.isFinite(progress)) {
            return;
        }
        progress = Math.max(0f, Math.min(1f, progress));
        if (mEndPinProgress == progress) {
            return;
        }
        mEndPinProgress = progress;
        if (mEndPinned) {
            requestLayout();
        }
    }

    /**
     * Re-apply the coupled add pin at its current progress without waiting for a layout pass.
     * A title-triggered re-pin can arrive mid-animation; pinning directly to maxScroll there
     * would skip the remaining interpolation and jump the strip.
     */
    public void applyEndPinScroll() {
        if (!mEndPinned || !mTabStripCoupled) {
            return;
        }
        final View content = getChildCount() > 0 ? getChildAt(0) : null;
        final int viewportWidth = getWidth() - getPaddingLeft() - getPaddingRight();
        if (content == null || viewportWidth <= 0) {
            return;
        }
        final int contentWidth = content.getWidth() > 0
                ? content.getWidth() : content.getMeasuredWidth();
        final int target = endPinScrollX(contentWidth, viewportWidth);
        if (getScrollX() != target) {
            scrollProgrammatically(target, 0);
        }
    }

    /**
     * Start moving the coupled strip alongside a width-collapsing close. The marker initially
     * stays where it is (so closing the active tab does not jump to the heir before the gap
     * closes), then converges on the active tab's centered position as the collapse completes.
     */
    public void beginCoupledClose(@Nullable View closingTab, @Nullable View activeTab) {
        if (!mTabStripCoupled || closingTab == null || activeTab == null) {
            clearCoupledCloseTracking();
            return;
        }
        final int viewportWidth = getWidth() - getPaddingLeft() - getPaddingRight();
        if (viewportWidth <= 0) {
            clearCoupledCloseTracking();
            return;
        }
        for (int i = mCoupledCloseRuns.size() - 1; i >= 0; i--) {
            if (mCoupledCloseRuns.get(i).closingTab == closingTab) {
                mCoupledCloseRuns.remove(i);
            }
        }
        final int maxScroll = currentMaxScrollX();
        final int activeCentered = centeredScrollX(activeTab, viewportWidth, maxScroll);
        mCoupledCloseRuns.add(new CoupledCloseRun(closingTab, activeTab,
                activeCentered - getScrollX()));
    }

    /** Advance one closing tab's coupled close-scroll interpolation with its width animation. */
    public void setCoupledCloseProgress(@Nullable View closingTab, float progress) {
        if (closingTab == null || !FiniteMath.isFinite(progress)) {
            return;
        }
        progress = Math.max(0f, Math.min(1f, progress));
        for (int i = 0, n = mCoupledCloseRuns.size(); i < n; i++) {
            final CoupledCloseRun run = mCoupledCloseRuns.get(i);
            if (run.closingTab != closingTab) {
                continue;
            }
            if (run.progress == progress) {
                return;
            }
            run.progress = progress;
            requestLayout();
            return;
        }
    }

    private void clearCoupledCloseTracking() {
        mCoupledCloseRuns.clear();
    }

    private void applyCoupledCloseScroll(int contentWidth, int viewportWidth) {
        if (mCoupledCloseRuns.isEmpty()) {
            return;
        }
        final View content = getChildCount() > 0 ? getChildAt(0) : null;
        if (content == null) {
            clearCoupledCloseTracking();
            return;
        }
        int target = Integer.MIN_VALUE;
        final int maxScroll = Math.max(0, contentWidth - viewportWidth);
        for (int i = mCoupledCloseRuns.size() - 1; i >= 0; i--) {
            final CoupledCloseRun run = mCoupledCloseRuns.get(i);
            if (run.activeTab.getParent() != content) {
                mCoupledCloseRuns.remove(i);
                continue;
            }
            final boolean closingGone = run.closingTab.getParent() != content;
            if (run.progress >= 1f && closingGone) {
                mCoupledCloseRuns.remove(i);
                continue;
            }
            if (target == Integer.MIN_VALUE) {
                final int activeCentered = centeredScrollX(run.activeTab, viewportWidth, maxScroll);
                final float remaining = 1f - run.progress;
                final float targetF = activeCentered - remaining * run.drift;
                target = Math.round(Math.max(0f, Math.min(maxScroll, targetF)));
            }
        }
        if (target != Integer.MIN_VALUE && getScrollX() != target) {
            scrollProgrammatically(target, 0);
        }
    }

    private static int centeredScrollX(@NonNull View tab, int viewportWidth, int maxScroll) {
        final int scrollX = tab.getLeft() + tab.getWidth() / 2 - viewportWidth / 2;
        return Math.max(0, Math.min(maxScroll, scrollX));
    }

    /** Scroll target for the end pin at the current coupled interpolation progress. */
    private int endPinScrollX(int contentWidth, int viewportWidth) {
        final int maxScroll = Math.max(0, contentWidth - viewportWidth);
        if (!mTabStripCoupled) {
            return maxScroll;
        }
        if (mEndPinProgress >= 1f) {
            return maxScroll;
        }
        final View content = getChildCount() > 0 ? getChildAt(0) : null;
        if (!(content instanceof ViewGroup)) {
            return maxScroll;
        }
        final ViewGroup row = (ViewGroup) content;
        final int childCount = row.getChildCount();
        int addButtonIndex = -1;
        for (int i = childCount - 1; i >= 0; i--) {
            if (row.getChildAt(i).getId() == R.id.new_session_tab_button) {
                addButtonIndex = i;
                break;
            }
        }
        final int newTabIndex = (addButtonIndex >= 0 ? addButtonIndex : childCount) - 1;
        final int previousTabIndex = newTabIndex - 1;
        if (newTabIndex < 1 || previousTabIndex < 0) {
            return maxScroll;
        }
        final View lastTab = row.getChildAt(newTabIndex);
        final View previousTab = row.getChildAt(previousTabIndex);
        if (lastTab == null || previousTab == null) {
            return maxScroll;
        }
        // Distance from the old last tab's center to the newly inserted tab's leading edge.
        // It stays fixed while the new tab's width animates, so adding it and the live width
        // keeps the strip's scroll linear in the same fraction the width animation uses:
        // start + (oldEnd - start) * f + d * f + currentWidth / 2.
        final float anchorDelta = lastTab.getLeft()
                - (previousTab.getLeft() + previousTab.getWidth() / 2f);
        final int start = Math.max(0, Math.min(mEndPinStartScrollX, maxScroll));
        final int oldEnd = Math.max(0, Math.min(mEndPinOldMaxScrollX, maxScroll));
        final float target = start
                + (oldEnd - start) * mEndPinProgress
                + anchorDelta * mEndPinProgress
                + lastTab.getWidth() / 2f;
        return Math.max(0, Math.min(maxScroll, Math.round(target)));
    }

    /**
     * Make the next centring target change land in one frame instead of gliding.
     *
     * <p>The symmetric tab close removes a tab slot and clears the survivors' per-tab
     * translations in the same layout. Those two changes normally cancel exactly; animating the
     * centring offset there would move the survivors twice. The same layout also skips a
     * fitted/overflow handoff, because the close has already resolved the final geometry. The
     * flag is consumed by the next {@link #onLayout}, even when no target change occurs.</p>
     */
    public void snapCenterOnNextLayout() {
        mSnapCenterOnNextLayout = true;
    }

    @Override
    protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        // Capture the last drawn frame before super.onLayout() re-lays out the row. The canonical
        // fitted/overflow positions have no common scroll coordinate, so a mode switch has to be
        // bridged; this is the only place that still has the old frame.
        final LayoutSnapshot before = captureSnapshot();

        // Scroll changes during the ScrollView's own layout are corrections (clamping to a new
        // range, pinning), never the finger moving the strip; keep them out of the coupled
        // strip-to-pager listener even if a finger is down during a layout pass.
        final boolean wasSuppressed = mSuppressStripScrollCallback;
        mSuppressStripScrollCallback = true;
        try {
            super.onLayout(changed, left, top, right, bottom);
        } finally {
            mSuppressStripScrollCallback = wasSuppressed;
        }

        final View content = getChildCount() > 0 ? getChildAt(0) : null;
        final int viewportWidth = getWidth() - getPaddingLeft() - getPaddingRight();
        final int measuredContentWidth = content != null ? content.getMeasuredWidth() : 0;
        final int laidOutContentWidth = content != null ? content.getWidth() : 0;

        // LayoutTransition.CHANGING makes ViewGroup.layout() a no-op until its animator ends.
        // Measuring has already produced the eventual width, so measured != laid-out means the
        // row on screen is still the old one. Committing a mode change or a centring target from
        // the measured width here would move the strip before the reflow it is supposed to
        // accompany; the real landing frame would then see no mode change to bridge.
        if (!hasLiveLayout(content, viewportWidth, measuredContentWidth, laidOutContentWidth)) {
            return;
        }

        // A CHANGING transition can resize the viewport while the container's layout is
        // suppressed. The ScrollView's own {@code changed} flag belongs to that suppressed pass,
        // so compare against the last live viewport instead of trusting it here.
        final boolean viewportChanged = before.hadLayout && viewportWidth != mLastLiveViewportWidth;
        final boolean fits = laidOutContentWidth < viewportWidth;
        final boolean snap = mSnapCenterOnNextLayout;
        mSnapCenterOnNextLayout = false;

        updateCenterTranslation(content, viewportWidth, laidOutContentWidth, fits, changed,
                viewportChanged, snap);
        pinLayoutEdges(laidOutContentWidth, viewportWidth);
        bridgeModeChange(before, content, fits, viewportChanged, snap);
        applyCoupledCloseScroll(laidOutContentWidth, viewportWidth);

        mFits = fits;
        mHasLayout = true;
        mLastLiveViewportWidth = viewportWidth;
    }

    private LayoutSnapshot captureSnapshot() {
        final View oldContent = getChildCount() > 0 ? getChildAt(0) : null;
        final int oldScrollX = getScrollX();
        final int oldViewportWidth = getWidth() - getPaddingLeft() - getPaddingRight();
        final int oldContentWidth = oldContent != null ? oldContent.getWidth() : 0;
        final float oldVisualLeft = oldContent == null ? 0f
                : oldContent.getLeft() + oldContent.getTranslationX()
                    - mTranslationPx - oldScrollX;
        final boolean oldAtEnd = oldViewportWidth > 0
                && oldContentWidth >= oldViewportWidth
                && oldScrollX >= oldContentWidth - oldViewportWidth - 1;
        return new LayoutSnapshot(mHasLayout, mFits, oldScrollX, oldContentWidth,
                oldVisualLeft, oldAtEnd);
    }

    private static boolean hasLiveLayout(View content, int viewportWidth,
                                         int measuredContentWidth, int laidOutContentWidth) {
        final boolean geometryValid = content != null && viewportWidth > 0;
        return geometryValid && measuredContentWidth == laidOutContentWidth;
    }

    private void updateCenterTranslation(@NonNull View content, int viewportWidth,
                                         int laidOutContentWidth, boolean fits,
                                         boolean changed, boolean viewportChanged,
                                         boolean snap) {
        final float centerTranslation;
        if (!mCenterContentWhenFits || !fits) {
            centerTranslation = 0f;
        } else {
            final int centeredLeft =
                getPaddingLeft() + (viewportWidth - laidOutContentWidth) / 2;
            centerTranslation = centeredLeft - content.getLeft();
        }
        // A width change inside a fitted strip (an OSC title update or a tab open/close) must
        // glide: the tab row itself is already moving through LayoutTransition.CHANGING. A
        // viewport change (rotation, split-screen) is a new frame, not a row animation, so it
        // snaps. A per-frame width animation has no separate row transition left to follow, so
        // its centring tracks the width directly. A transition to/from an overflowing strip is
        // bridged below unless this layout is a close's snap layout, which already owns the
        // final geometry.
        if (snap || viewportChanged) {
            settleCenterTranslation(centerTranslation);
        } else if (mCenterTracksContentWidth) {
            settleCenterTranslation(centerTranslation);
        } else {
            moveCenterTranslation(centerTranslation,
                !changed && centerTranslation != 0f && mCenterTranslationPx != 0f);
        }
    }

    private void pinLayoutEdges(int laidOutContentWidth, int viewportWidth) {
        // Keep the trailing edge anchored while the controller owns an add. Applying it here,
        // before the bridged position is computed, makes the width layout, the centring change
        // and the pin part of one visual frame. Controller layout listeners must not duplicate
        // this: a second scroll write after this pass would invalidate the captured handoff.
        if (mEndPinned) {
            final int target = endPinScrollX(laidOutContentWidth, viewportWidth);
            if (getScrollX() != target) {
                scrollProgrammatically(target, 0);
            }
        }

        // A centered strip has no scroll range. A stale scroll position (from a wider set of tabs
        // before they were closed) would shift the centered row to the left, so pin it back.
        if (mCenterTranslationPx != 0f && getScrollX() != 0) {
            scrollProgrammatically(0, getScrollY());
        }
    }

    private void bridgeModeChange(@NonNull LayoutSnapshot before, @NonNull View content,
                                  boolean fits, boolean viewportChanged, boolean snap) {
        if (viewportChanged || snap) {
            // A viewport change is a new frame, not a width animation. A symmetric close's
            // removal layout is already the final answer too: its survivors' translations and
            // the removed slot cancel against the new centring offset, so that offset must land
            // immediately. In both cases drop any carried visual offset rather than finishing it
            // against unrelated geometry. Without the snap check a close that briefly overflowed
            // (an heir's close button can widen a nearly full row) would re-pin the old left edge
            // here and then glide the whole strip to the centre after the gap had closed.
            clearHandoff();
            return;
        }
        if (!before.hadLayout) {
            return;
        }
        final boolean modeChanged = fits != before.wasFits;
        // A shrinking row lowers the scroll range, and HorizontalScrollView clamps scrollX
        // in one frame. At the trailing end that clamp is exactly what keeps the (+) button
        // in place; anywhere else it is a visible jump. Only the latter is bridged.
        final boolean scrollClamped = !mEndPinned && getScrollX() < before.oldScrollX;
        if (!modeChanged && (!scrollClamped || before.oldAtEnd)) {
            return;
        }
        final int anchor = modeChanged
                ? handoffAnchor(before.wasFits, before.oldAtEnd)
                : HANDOFF_ANCHOR_START;
        final float newVisualLeft =
                content.getLeft() + mCenterTranslationPx - getScrollX();
        final float oldAnchor =
                handoffAnchorPosition(anchor, before.oldVisualLeft, before.oldContentWidth);
        final float newAnchor =
                handoffAnchorPosition(anchor, newVisualLeft, content.getWidth());
        bridgeVisualGap(oldAnchor - newAnchor);
    }

    private static final class LayoutSnapshot {
        final boolean hadLayout;
        final boolean wasFits;
        final int oldScrollX;
        final int oldContentWidth;
        final float oldVisualLeft;
        final boolean oldAtEnd;

        LayoutSnapshot(boolean hadLayout, boolean wasFits, int oldScrollX,
                       int oldContentWidth, float oldVisualLeft, boolean oldAtEnd) {
            this.hadLayout = hadLayout;
            this.wasFits = wasFits;
            this.oldScrollX = oldScrollX;
            this.oldContentWidth = oldContentWidth;
            this.oldVisualLeft = oldVisualLeft;
            this.oldAtEnd = oldAtEnd;
        }
    }

    /**
     * Pick the edge that should appear stationary across a fitted/overflow switch.
     *
     * <p>Right-edge pinning is the important case. It is used while a tab opens and is also the
     * natural position when a full strip is scrolled to its end; carrying the leading edge there
     * moves the (+) button left by the width delta, which is the regression this bridge must
     * avoid. In a fitted row the centre is the stable visual reference, and that stays true for a
     * centered strip whose overflowing row is parked at its leading end: anchoring that row's
     * left edge makes it wait at the left and then glide to the centre after the switch. Outside
     * the trailing-end case, only a strip that is not centered falls back to its leading edge.</p>
     */
    private int handoffAnchor(boolean wasFits, boolean oldAtEnd) {
        if (mEndPinned) {
            return HANDOFF_ANCHOR_END;
        }
        if (wasFits) {
            return mCenterContentWhenFits ? HANDOFF_ANCHOR_CENTER : HANDOFF_ANCHOR_START;
        }
        if (oldAtEnd) {
            return HANDOFF_ANCHOR_END;
        }
        if (mCenterContentWhenFits) {
            return HANDOFF_ANCHOR_CENTER;
        }
        return HANDOFF_ANCHOR_START;
    }

    private static float handoffAnchorPosition(int anchor, float visualLeft, int width) {
        switch (anchor) {
            case HANDOFF_ANCHOR_END:
                return visualLeft + width;
            case HANDOFF_ANCHOR_CENTER:
                return visualLeft + width / 2f;
            case HANDOFF_ANCHOR_START:
            default:
                return visualLeft;
        }
    }

    // ── gesture input ──────────────────────────────────────────────────────────────────────

    /**
     * The single hook into the strip's own scrolling (class doc §1). Called with the delta the
     * widget is <em>about</em> to apply, before it is clamped — the only moment the unconsumed
     * part is still visible. {@code maxOverScrollX} is deliberately ignored: with
     * {@link #OVER_SCROLL_NEVER} the framework forces it to 0, so honouring a non-zero margin
     * here would let the framework scroll past the end and count it as finger travel as well.
     *
     * <p><b>In the ordinary panel, a strip with nothing to scroll has no end to pull away from.</b>
     * {@code scrollRangeX} is 0 while the tabs fit inside the window (the ordinary case for one or
     * two of them); every drag frame would then read as a full-width pull out of a gesture with
     * nowhere to go, so the gate keeps the whole elastic layer switched off. Runtime rather than
     * one-off at attach time because the range moves as tabs come and go; a pull already held at
     * such a moment is simply no longer fed, and the release still springs back to 0.
     *
     * <p>The over-terminal strip is the exception: it is centered even while it fits, and a pull
     * in either direction is part of that floating surface's feel. With a zero range the whole
     * delta is unconsumed, which is exactly the travel the elastic layer should absorb, so the
     * same arithmetic works without a scroll range.
     */
    @Override
    protected boolean overScrollBy(int deltaX, int deltaY, int scrollX, int scrollY,
                                   int scrollRangeX, int scrollRangeY,
                                   int maxOverScrollX, int maxOverScrollY, boolean isTouchEvent) {
        if (!mPagerOverscrollActive && deltaX != 0
                && (scrollRangeX > 0 || mCenterContentWhenFits)) {
            final int wanted = scrollX + deltaX;
            final int clamped = Math.max(0, Math.min(scrollRangeX, wanted));
            // Where the list will actually stop. The difference is finger travel it had nowhere
            // to put — the over-pull — and the rest is travel it absorbed, i.e. real scroll.
            final int unconsumedPx = Math.abs(wanted - clamped);
            final int consumedPx = Math.abs(deltaX) - unconsumedPx;
            // Direction from the delta (direction of travel), not from where the frame ends up:
            // a clamped fling finishes with `wanted` exactly on an end (class doc §3), and a
            // sign test on `wanted` would read a fling into the left end as a right-end pull.
            final int direction = deltaX < 0 ? DIRECTION_LEFT : DIRECTION_RIGHT;
            if (isTouchEvent) {
                if (unconsumedPx > 0) {
                    onDragDelta(direction, consumedPx, unconsumedPx);
                }
                else {
                    mOverscroll.bleed(consumedPx);
                }
            } else {
                onFlingFrame(direction, Math.abs(deltaX), consumedPx, clamped, scrollRangeX);
            }
        }
        return super.overScrollBy(deltaX, deltaY, scrollX, scrollY, scrollRangeX, scrollRangeY,
                maxOverScrollX, maxOverScrollY, isTouchEvent);
    }

    /**
     * {@inheritDoc}
     *
     * <p>A centered fitted strip is drawn with a translation, but {@code HorizontalScrollView}'s
     * private {@code inChild()} test uses the child's layout bounds. A horizontal drag that starts
     * on the visually centered tabs can therefore look outside those bounds on the down event,
     * and the scroll view never arms its gesture. Offset the child's layout bounds only for the
     * duration of the down-event check; the translation and the final layout are restored before
     * the event is dispatched to the children.
     */
    @Override
    public boolean onInterceptTouchEvent(MotionEvent ev) {
        if (ev.getActionMasked() == MotionEvent.ACTION_DOWN
                && mCenterContentWhenFits && isContentFitted()) {
            final View content = getChildCount() > 0 ? getChildAt(0) : null;
            if (content != null) {
                // inChild() already subtracts scrollX from the child's layout bounds, so only
                // the visual translation has to be added for the hit test to see the drawn row.
                final int visualOffset = Math.round(
                        mCenterTranslationPx + mHandoffTranslationPx + mTranslationPx);
                if (visualOffset != 0) {
                    content.offsetLeftAndRight(visualOffset);
                    try {
                        return super.onInterceptTouchEvent(ev);
                    } finally {
                        content.offsetLeftAndRight(-visualOffset);
                    }
                }
            }
        }
        return super.onInterceptTouchEvent(ev);
    }

    /**
     * One drag frame that ran past an end.
     *
     * <p>A frame can do both at once — the last of the scroll and the first of the pull — when the
     * finger crosses the boundary mid-frame. The scroll half is handed back first, so the pull the
     * frame leaves behind is measured from the boundary rather than from the frame's start; doing
     * it the other way round would leave the pull holding travel the scroll had already spent.
     */
    private void onDragDelta(int direction, int consumedPx, int unconsumedPx) {
        if (consumedPx > 0) {
            mOverscroll.bleed(consumedPx);
        }
        if (unconsumedPx > 0) {
            mOverscroll.pull(direction == DIRECTION_LEFT, unconsumedPx);
        }
    }

    private boolean isFlingImpactBlocked() {
        return mFlingImpactSpent || mDragPullAbsorbed || !mFlingArmed;
    }

    private static boolean isAtScrollEnd(int position, int range) {
        return position == 0 || position == range;
    }

    /**
     * One fling frame: either still travelling (bleed + record speed) or left pinned to an end —
     * the impulse {@link ElasticOverscrollState#absorb(boolean, float)} wants. See class doc §3 for why "at an end" is the test
     * rather than "had a leftover".
     *
     * <p><b>Residual velocity.</b> A {@code HorizontalScrollView} keeps its {@code OverScroller}
     * private (the pager reads {@code getCurrVelocity()} / {@code absorbGlows} directly), so the
     * speed is measured: refreshed from {@code |deltaX| / dt} only on frames the list absorbed
     * (for a clamped fling that last in-range frame <em>is</em> the arrival speed), falling back
     * to {@link #mFlingLaunchVelocityPx} when a flick started on an end and never had an
     * in-range frame. Measuring the pinned frame's own {@code deltaX} would read the scroller's
     * leftover as a frame step and saturate the band on every bounce.
     *
     * <p><b>Must not fire on a release already holding a pull.</b> The widget flings on
     * <em>every</em> release above {@code mMinimumVelocity}, including the one ending a drag past
     * an end, which is already answered by {@link ElasticOverscrollState#release()}'s spring — stacking the impulse
     * would kick the strip twice for one gesture. ({@code TerminalView} swallows that fling
     * outright; here only the impulse is dropped.) A flick that merely <em>ends</em> at an end
     * without holding a pull still bounces — that is the gesture this class exists for.
     *
     * @param direction       direction of travel ({@link #DIRECTION_LEFT}/{@link #DIRECTION_RIGHT}).
     * @param requestedPx     the frame's step, always positive.
     * @param consumedPx      how much of it the list absorbed as real scroll.
     * @param clampedPosition where the frame left the scroll position (after the clamp).
     * @param scrollRangeX    the range to test {@code clampedPosition} against — reading the view
     *                        here would give the <em>old</em> position, not the one this frame
     *                        is about to write.
     */
    private void onFlingFrame(int direction, int requestedPx, int consumedPx,
                              int clampedPosition, int scrollRangeX) {
        mFlingFrameSeen = true;
        armFlingLifetime();

        final long now = System.nanoTime();
        final float dtSeconds = mLastFlingFrameNanos == 0L
                ? 0f : (now - mLastFlingFrameNanos) / 1_000_000_000f;
        mLastFlingFrameNanos = now;

        if (consumedPx > 0) {
            // In range: one frame's travel over that frame's own duration is a real speed.
            if (dtSeconds > 0f && FiniteMath.isFinite(dtSeconds)) {
                mFlingArrivalPxPerSec = requestedPx / dtSeconds;
            }
            mOverscroll.bleed(consumedPx);
            // It is a fling giving the pull back — nothing else will notice if this one stops
            // before the displacement reaches 0.
            ensureSettled();
        }

        if (isFlingImpactBlocked()) {
            return;
        }
        // "At an end": the position is pinned to one of the two ends — landed exactly on one or
        // was clamped back onto one (class doc §3). Range 0 never arrives here: overScrollBy()
        // gates the elastic layer on scrollRangeX > 0.
        if (!isAtScrollEnd(clampedPosition, scrollRangeX)) {
            return;
        }

        final float velocity = mFlingArrivalPxPerSec > 0f
                ? mFlingArrivalPxPerSec
                : Math.abs(mFlingLaunchVelocityPx);
        mFlingImpactSpent = true;
        mOverscroll.absorb(direction == DIRECTION_LEFT, velocity);
    }

    /**
     * {@inheritDoc}
     *
     * <p>Handled here rather than in {@link #onTouchEvent} because this is the only place that
     * sees the whole gesture: a tap on a child never reaches {@code onTouchEvent}, so a release
     * hooked there would leave the previous pull hanging. The user-interaction callback runs
     * before {@code super} so a touch releases the right-edge pin before the strip moves. The
     * rest runs <em>after</em> {@code super}, so the fling launched on ACTION_UP is registered
     * before the spring is armed and the held pull is recorded before {@link ElasticOverscrollState#release()}
     * consumes it. The first scrolling fling frame cancels the spring via
     * {@link ElasticOverscrollState#bleed(float)}, so pull-then-flick is one motion; a fling with nowhere to go
     * produces no scroll frames and the spring runs alone.
     */
    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        final int action = ev.getActionMasked();
        final boolean down = action == MotionEvent.ACTION_DOWN;
        if (down) {
            if (mPagerOverscrollActive) {
                // The finger takes over the strip; ignore the pager's remaining spring frames
                // until it reaches the boundary again instead of snapping the strip back.
                clearPagerOverscroll();
                mPagerOverscrollSuppressed = true;
            }
            abortCoupledFlingForTouch();
            mUserTouching = true;
            if (mOnStripGesture != null) {
                mOnStripGesture.onBegin();
            }
            if (mOnUserInteraction != null) {
                mOnUserInteraction.run();
            }
        }
        final boolean handled = super.dispatchTouchEvent(ev);
        if (down) {
            mDragPullAbsorbed = false;
            if (!handled) {
                mUserTouching = false;
                if (mOnStripGesture != null) {
                    mOnStripGesture.onEnd(true);
                }
            }
        } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            if (action == MotionEvent.ACTION_CANCEL) {
                stopTabStripFling();
                reset();
            } else {
                // Read before the release zeroes the accumulators: this release is already being
                // answered by the pull's own spring, so the fling it launched must not add an
                // impulse on top (see onFlingFrame).
                mDragPullAbsorbed = mTranslationPx != 0f;
                mOverscroll.release();
            }
            if (mUserTouching) {
                mUserTouching = false;
                if (mOnStripGesture != null) {
                    mOnStripGesture.onEnd(action == MotionEvent.ACTION_CANCEL);
                }
            }
        }
        return handled;
    }

    /**
     * {@inheritDoc}
     *
     * <p>Records the start of a fling: its launch velocity (the fallback the impulse uses when the
     * fling reaches an end with no in-range frame in front of it) and the state that makes the
     * bounce happen at most once per fling. Also arms {@link #mFlingArmed} — see there for what
     * disarms it.</p>
     *
     * <p>In coupled mode the strip keeps its ordinary inertial fling. A dedicated scroller lets
     * the coupler keep driving the pager along the marker during inertia and learn when the
     * strip has finally stopped, so the pager can then settle to the landing tab.</p>
     */
    @Override
    public void fling(int velocityX) {
        mFlingLaunchVelocityPx = velocityX;
        mFlingArrivalPxPerSec = 0f;
        mFlingImpactSpent = false;
        mFlingFrameSeen = false;
        mFlingArmed = true;
        mLastFlingFrameNanos = 0L;
        armFlingLifetime();
        if (mTabStripCoupled) {
            if (mCoupledScroller == null) {
                mCoupledScroller = new OverScroller(getContext());
            }
            if (mCoupledFlingActive) {
                mCoupledScroller.abortAnimation();
            }
            final int width = Math.max(0,
                    getWidth() - getPaddingLeft() - getPaddingRight());
            mCoupledFlingActive = true;
            mCoupledScroller.fling(getScrollX(), getScrollY(), velocityX, 0,
                    0, coupledScrollRange(), 0, 0, width / 2, 0);
            postInvalidateOnAnimation();
            return;
        }
        super.fling(velocityX);
    }

    /**
     * {@inheritDoc}
     *
     * <p>In coupled mode a running strip fling is advanced by {@link #mCoupledScroller}; every
     * other scroller use (keyboard smooth scrolling, legacy fallback) stays on the widget's
     * private scroller through {@code super.computeScroll()}.</p>
     */
    @Override
    public void computeScroll() {
        if (mTabStripCoupled && mCoupledFlingActive) {
            final OverScroller scroller = mCoupledScroller;
            if (scroller != null && scroller.computeScrollOffset()) {
                final int oldX = getScrollX();
                final int oldY = getScrollY();
                final int x = scroller.getCurrX();
                final int y = scroller.getCurrY();
                final int range = coupledScrollRange();
                final int deltaX = x - oldX;
                final boolean moved = deltaX != 0 || oldY != y;
                if (moved) {
                    final int overfling = ViewConfiguration.get(getContext())
                            .getScaledOverflingDistance();
                    overScrollBy(deltaX, y - oldY, oldX, oldY, range, 0,
                            overfling, 0, false);
                }
                // OverScroller keeps running its own overfling/spring-back past the range.
                // Our elastic layer already owns that boundary bounce, and the scroll position
                // cannot move further. Release the strip's coupled drive here instead of holding
                // the pager's fake drag for the whole boundary animation: otherwise a pager
                // swipe during the bounce is ignored by the strip and only catches up later.
                if ((moved || x < 0 || x > range) && (x <= 0 || x >= range)) {
                    finishCoupledFling();
                    return;
                }
                if (!awakenScrollBars()) {
                    postInvalidateOnAnimation();
                }
                return;
            }
            finishCoupledFling();
            return;
        }
        super.computeScroll();
    }

    /** Scroll range the native HorizontalScrollView fling uses on this row. */
    private int coupledScrollRange() {
        if (getChildCount() <= 0) {
            return 0;
        }
        final View child = getChildAt(0);
        final int parentSpace = getWidth() - getPaddingLeft() - getPaddingRight();
        return Math.max(0, child.getWidth() - parentSpace);
    }

    /** Abort the strip fling silently at touch-down; the new touch gesture owns the drive. */
    private void abortCoupledFlingForTouch() {
        if (!mCoupledFlingActive) {
            return;
        }
        mCoupledFlingActive = false;
        if (mCoupledScroller != null) {
            mCoupledScroller.abortAnimation();
        }
    }

    /** The coupled scroller reached its end normally; tell the coupler to settle the pager. */
    private void finishCoupledFling() {
        if (!mCoupledFlingActive) {
            return;
        }
        mCoupledFlingActive = false;
        if (mCoupledScroller != null) {
            mCoupledScroller.abortAnimation();
        }
        if (mOnStripFlingEnd != null) {
            mOnStripFlingEnd.run();
        }
    }

    @Override
    protected void onScrollChanged(int l, int t, int oldl, int oldt) {
        super.onScrollChanged(l, t, oldl, oldt);
        if (l != oldl && !mSuppressStripScrollCallback && mOnStripScrollChanged != null) {
            mOnStripScrollChanged.run();
        }
    }

    /**
     * Keep {@link #mFlingArmed} true while a scroller produces frames and let it lapse
     * {@link #TermuxAppConstants.Overview.FLING_IDLE_MS} after the last one. Called on launch and every frame, so the timer
     * only fires for a scroller that has actually stopped.
     */
    private void armFlingLifetime() {
        removeCallbacks(mFlingDisarm);
        postOnAnimationDelayed(mFlingDisarm, TermuxAppConstants.Overview.FLING_IDLE_MS);
    }

    /**
     * {@inheritDoc}
     *
     * <p>A programmatic scroll repositions the strip for a reason unrelated to the finger
     * ({@code TermuxSessionTabsController} drives {@code scrollTo} from its own animations), so a
     * held pull is released into its spring rather than left hanging. Gated on the position
     * actually moving, because {@code HorizontalScrollView#onLayout} ends by calling this with
     * the current values — a no-op that must not be read as a reposition, or every layout pass
     * during a pull would spring the strip back under the finger. The widget's own scrolling does
     * not come through here, so this cannot fire mid-drag.
     */
    @Override
    public void scrollTo(int x, int y) {
        // A strip that fits is centered by translation and has no scroll range. Any queued
        // programmatic scroll (the tabs controller centres the active tab after a page switch)
        // must not shift that centered row to the left.
        if (mCenterContentWhenFits && mCenterTranslationPx != 0f) {
            x = 0;
        }
        final int before = getScrollX();
        super.scrollTo(x, y);
        if (getScrollX() != before && mTranslationPx != 0f) {
            mOverscroll.release();
        }
    }

    // ── lifecycle ──────────────────────────────────────────────────────────────────────────

    @Override
    protected void onDetachedFromWindow() {
        stopTabStripFling();
        if (mUserTouching) {
            mUserTouching = false;
        }
        if (mOnStripGesture != null) {
            // The listener is idempotent when no gesture is active; calling it unconditionally
            // also ends a pager fake drag whose gesture was already torn down by another path.
            mOnStripGesture.onEnd(true);
        }
        // A view pulled out of the window can no longer be sprung back, and whatever displacement
        // it was holding must not survive into the next attachment.
        reset();
        // Freeze a centring move at the offset that was last drawn. The next layout after
        // reattachment recomputes the real target instead of resuming a stale animation.
        clearHandoff();
        clearCoupledCloseTracking();
        cancelCenterAnimation();
        mCenterTargetPx = mCenterTranslationPx;
        mCenterTracksContentWidth = false;
        mHasLayout = false;
        mLastLiveViewportWidth = 0;
        super.onDetachedFromWindow();
    }

    // ── displacement ───────────────────────────────────────────────────────────────────────

    /**
     * The single writer of the content's {@code translationX}: must always be a finite, bounded
     * number — anything else is coerced to 0 rather than allowed to poison the view's transform
     * (an invalid RenderNode transform stops the whole subtree being drawn, and hit-testing
     * inverts a NaN matrix, turning every touch coordinate into NaN).
     */
    private void setTranslation(float px, float widthPx) {
        px = ElasticOverscrollMath.coerceTranslation(px, widthPx);
        // An unchanged displacement must not dirty the RenderNode. Every settle/reset ends here,
        // and most of them are writing a 0 that is already there.
        if (px == mTranslationPx) {
            return;
        }
        mTranslationPx = px;
        applyContentTranslation();
        if (mTabStripCoupled && mOnStripOverscroll != null) {
            mOnStripOverscroll.onTabStripOverscroll(px, ElasticOverdrag.maxPull(widthPx));
        }
    }

    /**
     * Write the centering offset, the fitted/overflow handoff, and the elastic displacement.
     * They are separate because layout may re-run at any time while the strip is settling, the
     * handoff is a temporary visual bridge, and only the centering part is a property of the
     * measured widths.
     */
    private void applyContentTranslation() {
        View content = getChildAt(0);
        if (content == null) {
            return;
        }
        final float target = mCenterTranslationPx + mHandoffTranslationPx
                + mTranslationPx + mPagerOverscrollPx;
        if (content.getTranslationX() == target) {
            return;
        }
        content.setTranslationX(target);
    }

    /**
     * Put the visual handoff at the given absolute offset and animate it back to zero.
     *
     * <p>Called only on a fitted/overflow mode switch. Continuous width changes already have
     * their own animation, so adding a handoff on every layout would make the row trail the
     * measured width instead of following it. The caller has already captured the old visual
     * anchor, so this value is absolute: adding it to the previous handoff would count that
     * offset twice when another discontinuity arrives while the first is settling.</p>
     */
    private void bridgeVisualGap(float handoffPx) {
        if (!FiniteMath.isFinite(handoffPx)) {
            return;
        }
        // A sub-pixel handoff with no offset already in flight is not visible. If one is in
        // flight, replace it even when the new absolute value is small: the captured old anchor
        // already contains that offset, so leaving it in place would double the displacement.
        if (Math.abs(handoffPx) < 0.5f && Math.abs(mHandoffTranslationPx) < 0.5f) {
            return;
        }
        cancelHandoffAnimation();
        mHandoffTranslationPx = handoffPx;
        applyContentTranslation();
        if (!isAttachedToWindow()) {
            clearHandoff();
            return;
        }
        ValueAnimator animator = ValueAnimator.ofFloat(mHandoffTranslationPx, 0f);
        animator.setDuration(CENTER_REFLOW_DURATION_MS);
        animator.setInterpolator(ACCELERATE_DECELERATE);
        animator.addUpdateListener(animation -> {
            mHandoffTranslationPx = (Float) animation.getAnimatedValue();
            applyContentTranslation();
        });
        animator.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                if (mHandoffAnimator != animation) {
                    return;
                }
                mHandoffAnimator = null;
                mHandoffTranslationPx = 0f;
                applyContentTranslation();
            }
        });
        mHandoffAnimator = animator;
        animator.start();
    }

    /** Stop a handoff at its current visual offset; the caller owns the replacement. */
    private void cancelHandoffAnimation() {
        ValueAnimator animator = mHandoffAnimator;
        mHandoffAnimator = null;
        if (animator == null) {
            return;
        }
        animator.removeAllUpdateListeners();
        animator.removeAllListeners();
        animator.cancel();
    }

    /** Drop the visual handoff immediately. Used for viewport changes and detach. */
    private void clearHandoff() {
        cancelHandoffAnimation();
        if (mHandoffTranslationPx == 0f) {
            return;
        }
        mHandoffTranslationPx = 0f;
        applyContentTranslation();
    }

    /**
     * Move the fitted strip's centring offset to {@code target}.
     *
     * <p>A selection that reveals or hides a tab's close button changes the row's measured
     * width. The row's children glide to their new bounds through LayoutTransition.CHANGING;
     * writing the new centring offset in one frame would slide the whole strip sideways under
     * them. In that case the offset follows the same duration and interpolator. Viewport
     * changes and transitions to/from an overflowing strip are passed with {@code animate=false}
     * because there is no matching row animation to follow (and, while overflowed, the scroll
     * position owns the strip).</p>
     */
    private void moveCenterTranslation(float target, boolean animate) {
        if (target == mCenterTargetPx) {
            // When the target itself did not change, a running glide should be allowed to
            // finish. The exception is a non-animated call (mode switch, viewport change): there
            // the current value may still be a stale rounding step from the old model, and
            // leaving it would keep a non-zero centring offset active in the overflow model.
            if (!animate && mCenterTranslationPx != target) {
                settleCenterTranslation(target);
            }
            return;
        }
        if (!animate || !isAttachedToWindow()) {
            settleCenterTranslation(target);
            return;
        }
        cancelCenterAnimation();
        mCenterTargetPx = target;
        ValueAnimator animator = ValueAnimator.ofFloat(mCenterTranslationPx, target);
        animator.setDuration(CENTER_REFLOW_DURATION_MS);
        animator.setInterpolator(ACCELERATE_DECELERATE);
        animator.addUpdateListener(animation -> {
            mCenterTranslationPx = (Float) animation.getAnimatedValue();
            applyContentTranslation();
        });
        animator.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                if (mCenterAnimator != animation) {
                    return;
                }
                mCenterAnimator = null;
                mCenterTranslationPx = target;
                applyContentTranslation();
            }
        });
        mCenterAnimator = animator;
        animator.start();
    }

    /** Land the centring offset on {@code target} now, aborting any move in flight. */
    private void settleCenterTranslation(float target) {
        cancelCenterAnimation();
        mCenterTargetPx = target;
        mCenterTranslationPx = target;
        applyContentTranslation();
    }

    /** Stop the centring move at its current offset; the caller owns the next target. */
    private void cancelCenterAnimation() {
        ValueAnimator animator = mCenterAnimator;
        mCenterAnimator = null;
        if (animator == null) {
            return;
        }
        animator.removeAllUpdateListeners();
        animator.removeAllListeners();
        animator.cancel();
    }

    /**
     * The strip's extent along the drag axis — the viewport width; every scale of the effect is
     * a fraction of it. Read on demand, not cached, so rotation / split-screen / tab-height
     * changes reflow the physics. The strip has no quantum to snap to (unlike the transcript's
     * glyph rows), so plain {@link ElasticOverdrag} entry points are used.
     */
    private float extentPx() {
        return Math.max(1f, getWidth());
    }

    /**
     * The display density, read on demand so a move to another display is picked up. Only the
     * impulse needs it — the band itself is scale-free.
     */
    private float density() {
        return getResources().getDisplayMetrics().density;
    }

    // ── the "never displaced while idle" invariant ─────────────────────────────────────────

    /**
     * Guarantee the strip is never left displaced once the gesture is over.
     *
     * <p>{@link ElasticOverscrollState#bleed(float)} strips animation listeners before cancelling (so the content
     * does not snap mid-gesture), which also removes the only guaranteed writer of a clean 0;
     * a fling can keep the bleed running long after the finger is gone. So after every fling
     * frame that gives the pull back we post a check for leftover displacement, re-posting while
     * frames keep arriving ({@link #mFlingFrameSeen}). The check <em>animates</em> what it finds
     * rather than zeroing it — a clean 0 would be a visible snap of up to the full cap. Worst
     * case stays a missing animation, never a broken strip.
     */
    private void ensureSettled() {
        removeCallbacks(mSettleRunnable);
        postOnAnimation(mSettleRunnable);
    }

    private void settleNow() {
        final boolean flingStillRunning = mFlingFrameSeen;
        mFlingFrameSeen = false;
        if (mOverscroll.isAnimating()) {
            return;
        }
        if (flingStillRunning) {
            // A fling frame arrived since the last check, so the scroll is still in flight and
            // may still be holding the displacement. Look again next frame instead of deciding now.
            ensureSettled();
            return;
        }
        mOverscroll.settleNow();
    }

    // ── spring back ────────────────────────────────────────────────────────────────────────

    /** Drop any held displacement right now, without animating. */
    private void reset() {
        mOverscroll.reset();
        clearPagerOverscroll();
        mPagerOverscrollSuppressed = false;
        removeCallbacks(mSettleRunnable);
        removeCallbacks(mFlingDisarm);
        mFlingFrameSeen = false;
    }

    /** Adapter from the shared elastic state to this strip's view. */
    private final class Surface implements ElasticOverscrollState.Surface {
        @Override
        public float extentPx() {
            return ElasticHorizontalScrollView.this.extentPx();
        }

        @Override
        public float density() {
            return ElasticHorizontalScrollView.this.density();
        }

        @Override
        public float translationPx() {
            return mTranslationPx;
        }

        @Override
        public void setTranslation(float px, float extentPx) {
            ElasticHorizontalScrollView.this.setTranslation(px, extentPx);
        }
        private Surface() {}
    }
}
