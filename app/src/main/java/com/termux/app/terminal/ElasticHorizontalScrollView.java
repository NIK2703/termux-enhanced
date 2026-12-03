package com.termux.app.terminal;

import com.termux.app.TermuxAppConstants;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.Context;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.View;
import android.view.animation.AccelerateDecelerateInterpolator;
import android.widget.HorizontalScrollView;

import androidx.annotation.Nullable;

import com.termux.view.ElasticOverdrag;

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
 * This ships from {@code src/main}: no counters, dumps or test toggles. The release build is
 * {@code -dontoptimize -dontobfuscate}, so R8 strips an uncalled method but keeps a field that
 * is only ever incremented. Observation now lives in {@code TermuxDebugCommandReceiver}
 * ({@code tabs} / {@code tabs watch}) via public {@link android.view.View} API.
 */
public class ElasticHorizontalScrollView extends HorizontalScrollView {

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

    /** Accumulated (undamped) finger travel past the left / right end, in px. Never negative. */
    private float mLeftRawPx;
    private float mRightRawPx;

    /**
     * The damped displacement currently applied on top of the centering offset, in px. The
     * content's actual {@code translationX} is {@link #mCenterTranslationPx} plus this value.
     */
    private float mTranslationPx;

    @Nullable
    private ValueAnimator mSpring;

    /** The fly-out of a fling impact (the band being stretched); null unless one is running. */
    @Nullable
    private ValueAnimator mImpact;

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

    /**
     * Center the tab row inside the viewport while it fits. A requestLayout is enough: the
     * position is decided from the measured widths in {@link #onLayout}.
     *
     * <p>This is also the over-terminal mode. Unlike the ordinary fitted strip, the centered
     * strip stays elastic even when the tabs do not fill the viewport: see
     * {@link #overScrollBy}.
     */
    public void setCenterContentWhenFits(boolean center) {
        if (mCenterContentWhenFits == center) return;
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
        mEndPinned = pinned;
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
    void snapCenterOnNextLayout() {
        mSnapCenterOnNextLayout = true;
    }

    @Override
    protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        // Capture the last drawn frame before super.onLayout() re-lays out the row. The canonical
        // fitted/overflow positions have no common scroll coordinate, so a mode switch has to be
        // bridged; this is the only place that still has the old frame.
        final View oldContent = getChildCount() > 0 ? getChildAt(0) : null;
        final boolean hadLayout = mHasLayout;
        final boolean wasFits = mFits;
        final int oldScrollX = getScrollX();
        final int oldViewportWidth = getWidth() - getPaddingLeft() - getPaddingRight();
        final int oldContentWidth = oldContent != null ? oldContent.getWidth() : 0;
        final float oldVisualLeft = oldContent == null ? 0f
                : oldContent.getLeft() + oldContent.getTranslationX()
                    - mTranslationPx - oldScrollX;
        final boolean oldAtEnd = oldViewportWidth > 0
                && oldContentWidth >= oldViewportWidth
                && oldScrollX >= oldContentWidth - oldViewportWidth - 1;

        super.onLayout(changed, left, top, right, bottom);

        final View content = getChildCount() > 0 ? getChildAt(0) : null;
        final int viewportWidth = getWidth() - getPaddingLeft() - getPaddingRight();
        final int measuredContentWidth = content != null ? content.getMeasuredWidth() : 0;
        final int laidOutContentWidth = content != null ? content.getWidth() : 0;
        final boolean geometryValid = content != null && viewportWidth > 0;

        // LayoutTransition.CHANGING makes ViewGroup.layout() a no-op until its animator ends.
        // Measuring has already produced the eventual width, so measured != laid-out means the
        // row on screen is still the old one. Committing a mode change or a centring target from
        // the measured width here would move the strip before the reflow it is supposed to
        // accompany; the real landing frame would then see no mode change to bridge.
        final boolean layoutLive = geometryValid
                && measuredContentWidth == laidOutContentWidth;
        if (!layoutLive) return;

        // A CHANGING transition can resize the viewport while the container's layout is
        // suppressed. The ScrollView's own {@code changed} flag belongs to that suppressed pass,
        // so compare against the last live viewport instead of trusting it here.
        final boolean viewportChanged = hadLayout && viewportWidth != mLastLiveViewportWidth;
        final boolean fits = laidOutContentWidth < viewportWidth;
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
        final boolean snap = mSnapCenterOnNextLayout;
        mSnapCenterOnNextLayout = false;
        if (snap || viewportChanged) {
            settleCenterTranslation(centerTranslation);
        } else if (mCenterTracksContentWidth) {
            settleCenterTranslation(centerTranslation);
        } else {
            moveCenterTranslation(centerTranslation,
                !changed && centerTranslation != 0f && mCenterTranslationPx != 0f);
        }

        // Keep the trailing edge anchored while the controller owns an add. Applying it here,
        // before the bridged position is computed, makes the width layout, the centring change
        // and the pin part of one visual frame. Controller layout listeners must not duplicate
        // this: a second scroll write after this pass would invalidate the captured handoff.
        if (mEndPinned) {
            final int maxScroll = Math.max(0, laidOutContentWidth - viewportWidth);
            if (getScrollX() != maxScroll) scrollTo(maxScroll, 0);
        }

        // A centered strip has no scroll range. A stale scroll position (from a wider set of tabs
        // before they were closed) would shift the centered row to the left, so pin it back.
        if (mCenterTranslationPx != 0f && getScrollX() != 0) scrollTo(0, getScrollY());

        if (viewportChanged || snap) {
            // A viewport change is a new frame, not a width animation. A symmetric close's
            // removal layout is already the final answer too: its survivors' translations and
            // the removed slot cancel against the new centring offset, so that offset must land
            // immediately. In both cases drop any carried visual offset rather than finishing it
            // against unrelated geometry. Without the snap check a close that briefly overflowed
            // (an heir's close button can widen a nearly full row) would re-pin the old left edge
            // here and then glide the whole strip to the centre after the gap had closed.
            clearHandoff();
        } else if (hadLayout) {
            final boolean modeChanged = fits != wasFits;
            // A shrinking row lowers the scroll range, and HorizontalScrollView clamps scrollX
            // in one frame. At the trailing end that clamp is exactly what keeps the (+) button
            // in place; anywhere else it is a visible jump. Only the latter is bridged.
            final boolean scrollClamped = !mEndPinned && getScrollX() < oldScrollX;
            if (modeChanged || (scrollClamped && !oldAtEnd)) {
                final int anchor = modeChanged
                        ? handoffAnchor(wasFits, oldAtEnd)
                        : HANDOFF_ANCHOR_START;
                final float newVisualLeft =
                        content.getLeft() + mCenterTranslationPx - getScrollX();
                final float oldAnchor =
                        handoffAnchorPosition(anchor, oldVisualLeft, oldContentWidth);
                final float newAnchor =
                        handoffAnchorPosition(anchor, newVisualLeft, laidOutContentWidth);
                bridgeVisualGap(oldAnchor - newAnchor);
            }
        }

        mFits = fits;
        mHasLayout = true;
        mLastLiveViewportWidth = viewportWidth;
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
        if (mEndPinned) return HANDOFF_ANCHOR_END;
        if (wasFits) {
            return mCenterContentWhenFits ? HANDOFF_ANCHOR_CENTER : HANDOFF_ANCHOR_START;
        }
        if (oldAtEnd) return HANDOFF_ANCHOR_END;
        if (mCenterContentWhenFits) return HANDOFF_ANCHOR_CENTER;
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
        if (deltaX != 0 && (scrollRangeX > 0 || mCenterContentWhenFits)) {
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
                if (unconsumedPx > 0) onDragDelta(direction, consumedPx, unconsumedPx);
                else bleedIntoScroll(consumedPx);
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
        if (consumedPx > 0) bleedIntoScroll(consumedPx);
        if (unconsumedPx > 0) onEdgePull(direction, unconsumedPx);
    }

    /**
     * One fling frame: either still travelling (bleed + record speed) or left pinned to an end —
     * the impulse {@link #onEdgeAbsorb} wants. See class doc §3 for why "at an end" is the test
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
     * an end, which is already answered by {@link #onEdgeRelease}'s spring — stacking the impulse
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
            if (dtSeconds > 0f && isFinite(dtSeconds)) {
                mFlingArrivalPxPerSec = requestedPx / dtSeconds;
            }
            bleedIntoScroll(consumedPx);
            // It is a fling giving the pull back — nothing else will notice if this one stops
            // before the displacement reaches 0.
            ensureSettled();
        }

        if (mFlingImpactSpent || mDragPullAbsorbed || !mFlingArmed) return;
        // "At an end": the position is pinned to one of the two ends — landed exactly on one or
        // was clamped back onto one (class doc §3). Range 0 never arrives here: overScrollBy()
        // gates the elastic layer on scrollRangeX > 0.
        if (clampedPosition != 0 && clampedPosition != scrollRangeX) return;

        final float velocity = mFlingArrivalPxPerSec > 0f
                ? mFlingArrivalPxPerSec
                : Math.abs(mFlingLaunchVelocityPx);
        mFlingImpactSpent = true;
        onEdgeAbsorb(direction, velocity);
    }

    /**
     * {@inheritDoc}
     *
     * <p>Handled here rather than in {@link #onTouchEvent} because this is the only place that
     * sees the whole gesture: a tap on a child never reaches {@code onTouchEvent}, so a release
     * hooked there would leave the previous pull hanging. The user-interaction callback runs
     * before {@code super} so a touch releases the right-edge pin before the strip moves. The
     * rest runs <em>after</em> {@code super}, so the fling launched on ACTION_UP is registered
     * before the spring is armed and the held pull is recorded before {@link #onEdgeRelease}
     * consumes it. The first scrolling fling frame cancels the spring via
     * {@link #bleedIntoScroll}, so pull-then-flick is one motion; a fling with nowhere to go
     * produces no scroll frames and the spring runs alone.
     */
    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        final int action = ev.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN && mOnUserInteraction != null) {
            mOnUserInteraction.run();
        }
        final boolean handled = super.dispatchTouchEvent(ev);
        if (action == MotionEvent.ACTION_DOWN) {
            mDragPullAbsorbed = false;
        } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            if (action == MotionEvent.ACTION_CANCEL) {
                reset();
            } else {
                // Read before the release zeroes the accumulators: this release is already being
                // answered by the pull's own spring, so the fling it launched must not add an
                // impulse on top (see onFlingFrame).
                mDragPullAbsorbed = mTranslationPx != 0f;
                onEdgeRelease();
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
     * disarms it.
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
        super.fling(velocityX);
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
        if (mCenterContentWhenFits && mCenterTranslationPx != 0f) x = 0;
        final int before = getScrollX();
        super.scrollTo(x, y);
        if (getScrollX() != before && mTranslationPx != 0f) {
            mLeftRawPx = 0f;
            mRightRawPx = 0f;
            startSpring(mTranslationPx);
        }
    }

    // ── lifecycle ──────────────────────────────────────────────────────────────────────────

    @Override
    protected void onDetachedFromWindow() {
        // A view pulled out of the window can no longer be sprung back, and whatever displacement
        // it was holding must not survive into the next attachment.
        reset();
        // Freeze a centring move at the offset that was last drawn. The next layout after
        // reattachment recomputes the real target instead of resuming a stale animation.
        clearHandoff();
        cancelCenterAnimation();
        mCenterTargetPx = mCenterTranslationPx;
        mCenterTracksContentWidth = false;
        mHasLayout = false;
        mLastLiveViewportWidth = 0;
        super.onDetachedFromWindow();
    }

    // ── gesture input, physics side ────────────────────────────────────────────────────────

    /**
     * The finger travelled {@code deltaPx} further past one end. Always positive — an increasing
     * pull; {@code direction} is {@link #DIRECTION_LEFT} (content moves right) or
     * {@link #DIRECTION_RIGHT} (content moves left).
     */
    private void onEdgePull(int direction, float deltaPx) {
        if (!(deltaPx > 0f) || !isFinite(deltaPx)) return;
        cancelAnimators();
        // A new pull first pays off whatever the opposite end still holds, so "at most one end
        // is ever displaced" holds by construction (the bleed below would get there anyway).
        if (direction == DIRECTION_LEFT) {
            float returned = Math.min(mRightRawPx, deltaPx);
            mRightRawPx = clampRaw(mRightRawPx - returned);
            mLeftRawPx = clampRaw(mLeftRawPx + deltaPx - returned);
        } else {
            float returned = Math.min(mLeftRawPx, deltaPx);
            mLeftRawPx = clampRaw(mLeftRawPx - returned);
            mRightRawPx = clampRaw(mRightRawPx + deltaPx - returned);
        }
        apply();
    }

    /** Finger lifted (or the gesture was cancelled): spring back to the end. */
    private void onEdgeRelease() {
        if (mTranslationPx == 0f) {
            mLeftRawPx = 0f;
            mRightRawPx = 0f;
            return;
        }
        mLeftRawPx = 0f;
        mRightRawPx = 0f;
        startSpring(mTranslationPx);
    }

    /**
     * A fling ran into the end: convert a slice of its arrival speed into extra pull on the end
     * that was actually hit, then spring back — so a hard flick slams the strip against its limit
     * instead of being swallowed. Same {@link ElasticOverdrag#impact} call as the pager, so both
     * surfaces threshold and cap a given gesture identically on any density. {@code direction}
     * must be passed in (the displacement is 0 here, so its sign says nothing about the impact);
     * {@code velocityPxPerSec} is always positive.
     */
    private void onEdgeAbsorb(int direction, float velocityPxPerSec) {
        if (!(velocityPxPerSec > 0f) || !isFinite(velocityPxPerSec)) {
            onEdgeRelease();
            return;
        }
        cancelAnimators();
        final ElasticOverdrag.Impact impact =
                ElasticOverdrag.impact(velocityPxPerSec, extentPx(), 0f, density());
        final float base = (direction == DIRECTION_LEFT) ? mLeftRawPx : mRightRawPx;
        startImpact(direction, base, impact);
    }

    /**
     * Play the fly-out half of an impact: the band being stretched by the impulse. Samples are
     * raw travel integrated in displacement, so the content follows the band being loaded and
     * starts at the impulse's own speed (a harder flick flies out faster as well as further).
     * The last sample hands the stretch to {@link #onEdgeRelease()}.
     */
    private void startImpact(int direction, float baseRaw,
                             @Nullable ElasticOverdrag.Impact impact) {
        cancelAnimators();
        if (impact == null || impact.durationMs <= 0L || !(impact.peakTravelPx() > 0f)) {
            onEdgeRelease();
            return;
        }
        ValueAnimator animator = ValueAnimator.ofFloat(0f, 1f);
        animator.setDuration(impact.durationMs);
        // Linear: the samples ARE the timing. Shared instance — allocating one per fling for an
        // interpolator that is, by definition, stateless is pointless.
        animator.setInterpolator(ElasticOverdrag.LINEAR);
        animator.addUpdateListener(animation -> {
            float progress = (Float) animation.getAnimatedValue();
            if (!isFinite(progress)) return;
            float raw = clampRaw(baseRaw + impact.travelAt(progress));
            if (direction == DIRECTION_LEFT) mLeftRawPx = raw;
            else mRightRawPx = raw;
            apply();
        });
        animator.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                mImpact = null;
                onEdgeRelease();
            }
        });
        mImpact = animator;
        animator.start();
    }

    /**
     * The strip scrolled for real by {@code giveBackPx}: hand the held pull back one pixel of
     * finger travel per pixel of scroll, so a pull-then-return gesture stays continuous. Payback
     * goes to the raw accumulator, never the damped value — the pull curve is concave, so
     * subtracting from the displacement would pay back at ~2.4x the rate the finger bought it at
     * and a single large scroll frame could zero the whole pull in one frame. See
     * {@code PagerOverscrollController#bleedIntoScroll} for the arithmetic.
     */
    private void bleedIntoScroll(float giveBackPx) {
        if (mTranslationPx == 0f) return;
        cancelAnimators();
        // Only the side that currently holds the displacement can be giving anything back: the
        // scroll moved the content away from that end and toward the other, and the accumulator
        // on the other end is necessarily 0 (a pull on one end pays the other off, and only the
        // held end is ever bled).
        if (mTranslationPx > 0f) mLeftRawPx = clampRaw(mLeftRawPx - giveBackPx);
        else mRightRawPx = clampRaw(mRightRawPx - giveBackPx);
        // The damped value follows from the raw, so it is re-derived rather than decremented: the
        // raw accumulator stays the single source of truth, and the displacement can never be
        // driven past the cap.
        apply();
    }

    // ── displacement ───────────────────────────────────────────────────────────────────────

    private void apply() {
        // One width read for the whole frame: damp() would otherwise call extentPx() twice and
        // setTranslation() a third time.
        final float w = extentPx();
        setTranslation(damp(mLeftRawPx, w) - damp(mRightRawPx, w), w);
    }

    /** {@link #setTranslation(float, float)} with the width read fresh. */
    private void setTranslation(float px) {
        setTranslation(px, extentPx());
    }

    /**
     * The single writer of the content's {@code translationX}: must always be a finite, bounded
     * number — anything else is coerced to 0 rather than allowed to poison the view's transform
     * (an invalid RenderNode transform stops the whole subtree being drawn, and hit-testing
     * inverts a NaN matrix, turning every touch coordinate into NaN).
     */
    private void setTranslation(float px, float widthPx) {
        px = PagerOverscrollController.coerceTranslation(px, widthPx);
        // An unchanged displacement must not dirty the RenderNode. Every settle/reset ends here,
        // and most of them are writing a 0 that is already there.
        if (px == mTranslationPx) return;
        mTranslationPx = px;
        applyContentTranslation();
    }

    /**
     * Write the centering offset, the fitted/overflow handoff, and the elastic displacement.
     * They are separate because layout may re-run at any time while the strip is settling, the
     * handoff is a temporary visual bridge, and only the centering part is a property of the
     * measured widths.
     */
    private void applyContentTranslation() {
        View content = getChildAt(0);
        if (content == null) return;
        final float target = mCenterTranslationPx + mHandoffTranslationPx + mTranslationPx;
        if (content.getTranslationX() == target) return;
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
        if (!isFinite(handoffPx)) return;
        // A sub-pixel handoff with no offset already in flight is not visible. If one is in
        // flight, replace it even when the new absolute value is small: the captured old anchor
        // already contains that offset, so leaving it in place would double the displacement.
        if (Math.abs(handoffPx) < 0.5f && Math.abs(mHandoffTranslationPx) < 0.5f) return;
        cancelHandoffAnimation();
        mHandoffTranslationPx = handoffPx;
        applyContentTranslation();
        if (!isAttachedToWindow()) {
            clearHandoff();
            return;
        }
        ValueAnimator animator = ValueAnimator.ofFloat(mHandoffTranslationPx, 0f);
        animator.setDuration(CENTER_REFLOW_DURATION_MS);
        animator.setInterpolator(new AccelerateDecelerateInterpolator());
        animator.addUpdateListener(animation -> {
            mHandoffTranslationPx = (Float) animation.getAnimatedValue();
            applyContentTranslation();
        });
        animator.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                if (mHandoffAnimator != animation) return;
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
        if (animator == null) return;
        animator.removeAllUpdateListeners();
        animator.removeAllListeners();
        animator.cancel();
    }

    /** Drop the visual handoff immediately. Used for viewport changes and detach. */
    private void clearHandoff() {
        cancelHandoffAnimation();
        if (mHandoffTranslationPx == 0f) return;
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
        animator.setInterpolator(new AccelerateDecelerateInterpolator());
        animator.addUpdateListener(animation -> {
            mCenterTranslationPx = (Float) animation.getAnimatedValue();
            applyContentTranslation();
        });
        animator.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                if (mCenterAnimator != animation) return;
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
        if (animator == null) return;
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

    private float maxPullPx() {
        return ElasticOverdrag.maxPull(extentPx());
    }

    /**
     * The display density, read on demand so a move to another display is picked up. Only the
     * impulse needs it — the band itself is scale-free.
     */
    private float density() {
        return getResources().getDisplayMetrics().density;
    }

    /** {@link #damp(float)} against an extent the caller already has — see {@link #apply()}. */
    private float damp(float rawPx, float widthPx) {
        return PagerOverscrollController.dampStatic(rawPx, widthPx);
    }

    /** Inverse of {@link #damp(float)}: the raw travel that produces {@code dampedPx}. */
    private float inverseDamp(float dampedPx) {
        return PagerOverscrollController.inverseDampStatic(dampedPx, extentPx());
    }

    /** Keep the raw accumulator finite and bounded: positive, never NaN/Infinity, never > cap. */
    private float clampRaw(float rawPx) {
        return PagerOverscrollController.clampRawStatic(rawPx, extentPx());
    }

    private static boolean isFinite(float v) {
        return PagerOverscrollController.isFinite(v);
    }

    // ── the "never displaced while idle" invariant ─────────────────────────────────────────

    /**
     * Guarantee the strip is never left displaced once the gesture is over.
     *
     * <p>{@link #bleedIntoScroll} strips animation listeners before cancelling (so the content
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
        if (mSpring != null || mImpact != null) return;
        if (flingStillRunning) {
            // A fling frame arrived since the last check, so the scroll is still in flight and
            // may still be holding the displacement. Look again next frame instead of deciding now.
            ensureSettled();
            return;
        }
        if (mTranslationPx != 0f) {
            // Displaced with no animator: the return was cancelled mid-flight. Hand the leftover
            // to the spring instead of zeroing it — an instant reset here is a visible snap of up
            // to the full cap. The invariant is still absolute (startSpring() coerces anything
            // non-finite to 0, clamps to the cap, and its onAnimationEnd writes a clean 0), it
            // just gets there by animating.
            mLeftRawPx = 0f;
            mRightRawPx = 0f;
            startSpring(mTranslationPx);
            return;
        }
        // A raw accumulator on its own can never be on screen (a non-zero raw always damps to a
        // non-zero displacement), so there is nothing to animate — just drop it.
        if (mLeftRawPx != 0f || mRightRawPx != 0f) reset();
    }

    // ── spring back ────────────────────────────────────────────────────────────────────────

    private void startSpring(float from) {
        cancelAnimators();
        if (!isFinite(from) || from == 0f) {
            // Nothing sane to animate from: drop the displacement instead of animating NaN.
            mLeftRawPx = 0f;
            mRightRawPx = 0f;
            setTranslation(0f);
            return;
        }
        float max = maxPullPx();
        from = Math.max(-max, Math.min(max, from));
        ValueAnimator animator = ValueAnimator.ofFloat(from, 0f);
        animator.setDuration(ElasticOverdrag.SPRING_DURATION_MS);
        animator.setInterpolator(ElasticOverdrag.SPRING);
        animator.addUpdateListener(animation ->
                setTranslation((Float) animation.getAnimatedValue()));
        animator.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                mSpring = null;
                mLeftRawPx = 0f;
                mRightRawPx = 0f;
                setTranslation(0f);
            }
        });
        mSpring = animator;
        animator.start();
    }

    /** Drop any held displacement right now, without animating. */
    private void reset() {
        cancelAnimators();
        removeCallbacks(mSettleRunnable);
        removeCallbacks(mFlingDisarm);
        mFlingFrameSeen = false;
        mLeftRawPx = 0f;
        mRightRawPx = 0f;
        setTranslation(0f);
    }

    /** Stop both the fly-out and the return, leaving the displacement exactly where it is. */
    private void cancelAnimators() {
        cancelImpact();
        cancelSpring();
    }

    private void cancelImpact() {
        ValueAnimator impact = mImpact;
        mImpact = null;
        if (impact == null) return;
        // Same reasoning as the spring: cancel() would deliver onAnimationEnd, which releases
        // into the spring and would fight whatever is taking over.
        impact.removeAllUpdateListeners();
        impact.removeAllListeners();
        impact.cancel();
    }

    private void cancelSpring() {
        ValueAnimator spring = mSpring;
        mSpring = null;
        if (spring == null) return;
        // Unhook before cancelling: cancel() fires onAnimationEnd too, which would snap the
        // content to the boundary mid-gesture.
        spring.removeAllUpdateListeners();
        spring.removeAllListeners();
        spring.cancel();
        // The spring drove translationX directly, so the accumulators are stale — re-seed them so
        // a pull that interrupts the bounce continues from the position on screen.
        if (mLeftRawPx == 0f && mRightRawPx == 0f && mTranslationPx != 0f) {
            if (mTranslationPx > 0f) mLeftRawPx = inverseDamp(mTranslationPx);
            else mRightRawPx = inverseDamp(-mTranslationPx);
        }
    }
}
