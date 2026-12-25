package com.termux.app.terminal.overview;

import android.animation.ValueAnimator;
import android.content.Context;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.ScrollView;

import androidx.annotation.Nullable;

import com.termux.app.TermuxAppConstants;
import com.termux.app.terminal.pager.ElasticFlingState;
import com.termux.app.terminal.pager.ElasticOverscrollState;
import com.termux.app.terminal.pager.OverscrollTranslation;
import com.termux.view.ElasticOverdrag;
import com.termux.view.FiniteMath;

/**
 * Scroll view for the overview grid.
 *
 * <p>A normal {@link ScrollView} measures its child with an unspecified height. The grid still
 * needs to know how tall the visible viewport is so it can size a 2x2 page of cards and then
 * append extra rows. This view passes that height down before measuring.</p>
 *
 * <p>The vertical over-drag is the same elastic ("rubber band") model as the session tab strip
 * and the terminal pager: {@link ElasticHorizontalScrollView} is the horizontal adapter and this
 * is the vertical one. They share {@link ElasticOverdrag} for the pull curve, cap, spring and
 * fling impulse; only the gesture plumbing and the axis differ.</p>
 *
 * <p>A structural change can leave the grid shorter than the current scroll offset. The platform
 * clamps the scroll during layout; {@link OnContentClampListener} reports that clamp to the
 * structural transition, which folds it into the same card/scroll animation. {@link
 * #settleScrollTo(int)} remains for an opening restore or an active-card reveal, using the same
 * 250 ms decelerating curve.</p>
 *
 * <p>A grid with four or fewer cards fills the viewport without needing to scroll, but it still
 * has the same two ends as a longer grid. Its drag is therefore fed to the elastic layer as well:
 * {@link #canScrollVertically(int)} reports the fitted grid as scrollable while a touch is down,
 * which is what makes {@link ScrollView} run its normal drag tracking and call {@link
 * #overScrollBy}; the zero scroll range then turns the whole delta into a pull.</p>
 */
public class SessionOverviewScrollView extends ScrollView implements ElasticOverscrollState.Surface {

    /** Receives real scroll-position changes (not the elastic translation). */
    public interface OnScrollListener {
        void onScrollChanged(int scrollY);
    }

    /** Receives scroll-position clamps caused by a layout, before any settle is started. */
    public interface OnContentClampListener {
        void onContentClamped(int scrollBefore, int scrollAfter);
    }

    /** Called before the first touch of a gesture is dispatched to the content. */
    public interface OnTouchDownListener {
        void onTouchDown();
    }

    @Nullable
    private OnScrollListener mOnScrollListener;
    @Nullable
    private OnContentClampListener mOnContentClampListener;
    @Nullable
    private OnTouchDownListener mOnTouchDownListener;

    /** The first (top) end: the content is pulled DOWN, so translationY > 0. */
    private static final int DIRECTION_TOP = -1;

    /** The last (bottom) end: the content is pulled UP, so translationY < 0. */
    private static final int DIRECTION_BOTTOM = 1;

    /** Touch slop for deciding a fitted grid's gesture is vertical before ScrollView takes it. */
    private final int mTouchSlop;

    /**
     * True from {@code ACTION_DOWN} until the matching up/cancel. A fitted grid is reported as
     * scrollable only while a touch is down; at rest it keeps the honest "nothing to scroll"
     * state.
     */
    private boolean mTouchGestureActive;

    /** Down position of the primary pointer; keeps horizontal card swipes from being stolen. */
    private float mTouchDownX;
    private float mTouchDownY;
    private int mTouchDownPointerId = MotionEvent.INVALID_POINTER_ID;

    /** The damped displacement currently applied as the content's {@code translationY}, in px. */
    private final OverscrollTranslation mTranslation = new OverscrollTranslation();

    /**
     * Extra content translation used while a programmatic scroll glides to a new position, in px.
     * Positive moves the grid down, negative up. The real scroll position is already at the
     * target, so this offset keeps the first frame exactly where the user was looking and then
     * eases to zero. Zero when idle.
     */
    private float mScrollSettlePx;

    /**
     * Structural offset owned by the layout-transition coordinator. Unlike the two settle fields
     * above, this one has no animator inside the scroll view: one external animator drives card
     * translations and this offset together.
     */
    private float mProgrammaticOffsetPx;

    /** The last {@code translationY} written to the grid, including all offsets above. */
    private float mContentTranslationPx;

    @Nullable
    private ValueAnimator mScrollSettle;

    /** Fly-out, spring-back and raw-accumulator state shared with the other elastic surfaces. */
    private final ElasticOverscrollState mOverscroll =
            new ElasticOverscrollState(this, getContext());
    /** Fling bookkeeping and the deferred settle check, shared with the other elastic surfaces. */
    private final ElasticFlingState mFling = new ElasticFlingState(this, mOverscroll);

    public SessionOverviewScrollView(Context context) {
        this(context, null);
    }

    public SessionOverviewScrollView(Context context, @Nullable AttributeSet attrs) {
        this(context, attrs, 0);
    }

    public SessionOverviewScrollView(Context context, @Nullable AttributeSet attrs, int defStyleAttr) {
        this(context, attrs, defStyleAttr, 0);
    }

    public SessionOverviewScrollView(Context context, @Nullable AttributeSet attrs, int defStyleAttr,
                                     int defStyleRes) {
        super(context, attrs, defStyleAttr, defStyleRes);
        // The platform's edge glow / stretch would stack on top of the elastic displacement.
        // OVER_SCROLL_NEVER also pins View#overScrollBy's clamp to exactly [0, scrollRange],
        // which makes the unconsumed-delta arithmetic in overScrollBy() exact.
        setOverScrollMode(View.OVER_SCROLL_NEVER);
        // The overview is a full-screen surface with no need for a scroll affordance; the card
        // grid itself is the content. Removing the bar also avoids a strip appearing over the
        // right-most card while the grid is pulled.
        setVerticalScrollBarEnabled(false);
        setHorizontalScrollBarEnabled(false);
        setVerticalFadingEdgeEnabled(false);
        setHorizontalFadingEdgeEnabled(false);
        mTouchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
    }

    /** Set the listener for real scroll changes; pass {@code null} to detach it. */
    public void setOnScrollListener(@Nullable OnScrollListener listener) {
        mOnScrollListener = listener;
    }

    /** Set the listener notified when a layout pass clamps the real scroll offset. */
    public void setOnContentClampListener(@Nullable OnContentClampListener listener) {
        mOnContentClampListener = listener;
    }

    /** Set the listener that lands a structural transition before a new touch gesture starts. */
    public void setOnTouchDownListener(@Nullable OnTouchDownListener listener) {
        mOnTouchDownListener = listener;
    }

    /**
     * Set the structural offset owned by the one layout-transition animator.
     *
     * <p>The real scroll offset is already at its target; this value only keeps the first frame
     * visually where it was and eases to zero. It is deliberately not animated here.</p>
     */
    public void setProgrammaticScrollOffsetPx(float px) {
        final float value = FiniteMath.isFinite(px) ? px : 0f;
        if (mProgrammaticOffsetPx == value) {
            return;
        }
        mProgrammaticOffsetPx = value;
        applyContentTranslation();
    }

    public float getProgrammaticScrollOffsetPx() {
        return mProgrammaticOffsetPx;
    }

    /** Visual displacement currently applied to the grid by every offset source. */
    public float getContentVisualOffsetPx() {
        return mTranslation.px() + mScrollSettlePx + mProgrammaticOffsetPx;
    }

    /**
     * Displacement from settle and structural sources only, excluding the elastic finger pull.
     * A layout transition folds this into its own offset when it takes ownership of the grid.
     */
    public float getSettleOffsetPx() {
        return mScrollSettlePx + mProgrammaticOffsetPx;
    }

    /** Drop all settle state and the structural offset without animating. */
    public void finishContentTransition() {
        clearContentDisplacement();
        applyContentTranslation();
    }

    private void clearContentDisplacement() {
        cancelScrollSettleAnimator();
        mScrollSettlePx = 0f;
        mProgrammaticOffsetPx = 0f;
    }

    /**
     * Stop any running scroll settle without moving the grid. The reached displacement is kept as
     * a static structural offset so a caller can capture the exact visual bounds that are on
     * screen (selection) before the offset is dropped later.
     */
    public void freezeContentTransition() {
        cancelScrollSettleAnimator();
        mProgrammaticOffsetPx += mScrollSettlePx;
        mScrollSettlePx = 0f;
        applyContentTranslation();
    }

    /**
     * Glide the content to a new scroll offset with a 250 ms decelerating curve.
     *
     * <p>The platform's {@link #smoothScrollTo(int, int)} would use a different scroller and can
     * be interrupted by a layout-driven {@code scrollTo}. Here the real offset is moved to the
     * target in one step, then the grid is translated back by the same distance and eased to
     * zero. The first frame therefore shows exactly what was on screen before.</p>
     *
     * @param target requested scroll offset; clamped to the current scroll range
     * @return true when an animation was started
     */
    public boolean settleScrollTo(int target) {
        final int maxScroll = Math.max(0,
                computeVerticalScrollRange() - computeVerticalScrollExtent());
        final int clamped = Math.max(0, Math.min(maxScroll, target));
        final int current = getScrollY();
        // The real offset is already at the target while a scroll settle is running. Do not
        // restart its clock when the add path asks for the same position again a frame later.
        if (mScrollSettle != null && clamped == current) {
            return true;
        }

        // Keep whatever is currently on screen, including a structural offset, then hand the
        // combined displacement to the scroll settle.
        final float visualOffset = mScrollSettlePx + mProgrammaticOffsetPx;
        cancelScrollSettleAnimator();
        mProgrammaticOffsetPx = 0f;
        mScrollSettlePx = visualOffset + (clamped - current);
        scrollTo(0, clamped);
        if (mScrollSettlePx == 0f) {
            applyContentTranslation();
            return false;
        }
        applyContentTranslation();

        final ValueAnimator animator = ValueAnimator.ofFloat(mScrollSettlePx, 0f);
        animator.setDuration(TermuxAppConstants.Overview.SCROLL_DURATION_MS);
        animator.setInterpolator(SessionOverviewMotion.SCROLL);
        animator.addUpdateListener(animation -> {
            if (mScrollSettle != animation) {
                return;
            }
            mScrollSettlePx = (Float) animation.getAnimatedValue();
            applyContentTranslation();
        });
        SessionOverviewMotion.onEnd(animator, () -> {
            if (mScrollSettle != animator) {
                return;
            }
            mScrollSettle = null;
            mScrollSettlePx = 0f;
            applyContentTranslation();
        });
        mScrollSettle = animator;
        animator.start();
        return true;
    }

    /** True while any settle, including a structural transition, is moving the grid. */
    public boolean isContentSettling() {
        return mScrollSettle != null || mProgrammaticOffsetPx != 0f;
    }

    @Override
    protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        final int before = getScrollY();
        super.onLayout(changed, left, top, right, bottom);
        final int after = getScrollY();
        if (mOnContentClampListener != null && before != after) {
            mOnContentClampListener.onContentClamped(before, after);
        }
    }

    @Override
    protected void onScrollChanged(int left, int top, int oldLeft, int oldTop) {
        super.onScrollChanged(left, top, oldLeft, oldTop);
        if (mOnScrollListener != null) {
            mOnScrollListener.onScrollChanged(top);
        }
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        final View child = getChildAt(0);
        if (child instanceof SessionOverviewGridView) {
            ((SessionOverviewGridView) child).setViewportHeight(
                    MeasureSpec.getSize(heightMeasureSpec));
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec);
    }

    // ── gesture input ──────────────────────────────────────────────────────────────────────

    /**
     * {@inheritDoc}
     *
     * <p>{@link ScrollView} refuses to start a drag when it has nowhere to scroll. A grid that
     * fits the viewport is exactly that case, but it still needs the drag for its elastic pull.
     * Reporting it as scrollable only for the duration of a touch lets ScrollView keep owning the
     * gesture plumbing; {@link #overScrollBy} then sees a zero range and treats the whole delta as
     * an end pull. At rest the view keeps reporting the truth, so accessibility and focus code see
     * a grid with nothing to scroll.</p>
     */
    @Override
    public boolean canScrollVertically(int direction) {
        if (super.canScrollVertically(direction)) {
            return true;
        }
        return direction != 0 && mTouchGestureActive && !hasScrollableContent();
    }

    /**
     * {@inheritDoc}
     *
     * <p>On a fitted grid the vertical drag belongs to the elastic layer, but a horizontal card
     * swipe must still reach the card. ScrollView's own interception test looks only at vertical
     * distance, so a diagonal swipe would be stolen before the card could start its drag. Track
     * the primary pointer and refuse interception until vertical movement dominates; once it
     * does, ScrollView runs its normal path with the zero-range delta handled by
     * {@link #overScrollBy}.</p>
     */
    @Override
    public boolean onInterceptTouchEvent(MotionEvent ev) {
        if (!hasScrollableContent()) {
            final int action = ev.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                mTouchDownX = ev.getX();
                mTouchDownY = ev.getY();
                mTouchDownPointerId = ev.getPointerId(0);
            } else if (action == MotionEvent.ACTION_MOVE) {
                final int index = ev.findPointerIndex(mTouchDownPointerId);
                if (index >= 0) {
                    final float dx = Math.abs(ev.getX(index) - mTouchDownX);
                    final float dy = Math.abs(ev.getY(index) - mTouchDownY);
                    if (dy <= mTouchSlop || dx > dy) {
                        return false;
                    }
                }
            } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                mTouchDownPointerId = MotionEvent.INVALID_POINTER_ID;
            }
        }
        return super.onInterceptTouchEvent(ev);
    }

    /** True when the grid is taller than the viewport, i.e. the scroll range is non-zero. */
    private boolean hasScrollableContent() {
        final View child = getChildAt(0);
        if (child == null) {
            return false;
        }
        return child.getHeight() > getHeight() - getPaddingTop() - getPaddingBottom();
    }

    /**
     * The single hook into the grid's own scrolling. Called with the delta the widget is about to
     * apply, before it is clamped — the only moment the unconsumed part is still visible.
     * {@code maxOverScrollY} is ignored: with {@link #OVER_SCROLL_NEVER} the framework forces it
     * to 0, so honouring a non-zero margin here would let the framework scroll past the end and
     * count it as finger travel as well.
     *
     * <p>A grid with four or fewer cards fits the viewport, so {@code scrollRangeY} is 0. A touch
     * frame then has no real scroll offset to consume and the whole delta is finger travel past
     * an end, which feeds the same pull curve as a longer grid. Non-touch frames (a fling) stay
     * off in that case: with no range there is no arrival speed to absorb. Runtime rather than
     * one-off at attach time because the range changes as sessions come and go.</p>
     */
    @Override
    public boolean overScrollBy(int deltaX, int deltaY, int scrollX, int scrollY,
                                   int scrollRangeX, int scrollRangeY,
                                   int maxOverScrollX, int maxOverScrollY, boolean isTouchEvent) {
        if (deltaY != 0) {
            if (scrollRangeY > 0) {
                mOverscroll.overScrollFrame(deltaY < 0, deltaY, scrollY, scrollRangeY,
                    isTouchEvent, mFling);
            } else if (isTouchEvent && scrollY == 0) {
                // The grid fits the viewport: there is no real scroll offset to consume, so every
                // pixel of the frame is finger travel past an end. Feed it to the same pull curve.
                mOverscroll.pull(deltaY < 0, Math.abs(deltaY));
            }
        }
        final boolean handled = super.overScrollBy(deltaX, deltaY, scrollX, scrollY,
                scrollRangeX, scrollRangeY, maxOverScrollX, maxOverScrollY, isTouchEvent);
        return handled;
    }

    /**
     * {@inheritDoc}
     *
     * <p>Handled here rather than in {@link #onTouchEvent} because this is the only place that
     * sees the whole gesture: a tap on a card never reaches {@code onTouchEvent}, so a release
     * hooked there would leave the previous pull hanging. The rest runs after {@code super}, so
     * the fling launched on ACTION_UP is registered before the spring is armed and the held pull
     * is recorded before {@link ElasticOverscrollState#release()} consumes it.</p>
     */
    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        final int action = ev.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            mTouchGestureActive = true;
            if (mOnTouchDownListener != null) {
                // A tap on a card never reaches onTouchEvent, so finish the structural transition
                // here before the card/drag controller sees the gesture.
                mOnTouchDownListener.onTouchDown();
            }
        }
        final boolean handled = super.dispatchTouchEvent(ev);
        if (action == MotionEvent.ACTION_DOWN) {
            mFling.onTouchDown();
        } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            mTouchGestureActive = false;
            mTouchDownPointerId = MotionEvent.INVALID_POINTER_ID;
            if (action == MotionEvent.ACTION_CANCEL) {
                reset();
            } else {
                // Read before the release zeroes the accumulators: this release is already being
                // answered by the pull's own spring, so the fling it launched must not add an
                // impulse on top.
                mFling.release(mTranslation.px());
            }
        }
        return handled;
    }

    /** {@inheritDoc} */
    @Override
    public void fling(int velocityY) {
        mFling.startFling(velocityY);
        super.fling(velocityY);
    }

    /**
     * {@inheritDoc}
     *
     * <p>A programmatic scroll repositions the grid for a reason unrelated to the finger
     * ({@code SessionOverviewController} drives {@code scrollTo} to reveal the active card), so a
     * held pull is released into its spring rather than left hanging. Gated on the position
     * actually moving, because {@code ScrollView#onLayout} ends by calling this with the current
     * values — a no-op that must not be read as a reposition.</p>
     */
    @Override
    public void scrollTo(int x, int y) {
        final int before = getScrollY();
        super.scrollTo(x, y);
        if (getScrollY() != before && mTranslation.px() != 0f) {
            mOverscroll.release();
        }
    }

    // ── lifecycle ──────────────────────────────────────────────────────────────────────────

    @Override
    protected void onDetachedFromWindow() {
        // A view pulled out of the window can no longer be sprung back, and whatever displacement
        // it was holding must not survive into the next attachment.
        clearContentDisplacement();
        mTouchGestureActive = false;
        mTouchDownPointerId = MotionEvent.INVALID_POINTER_ID;
        reset();
        super.onDetachedFromWindow();
    }

    // ── displacement ───────────────────────────────────────────────────────────────────────

    /**
     * Write the elastic component of the content's translation. It is finite and bounded by the
     * pull cap; the shrink settle is applied on top in {@link #applyContentTranslation()}.
     */
    @Override
    public void setTranslation(float px, float heightPx) {
        mTranslation.set(px, heightPx);
        applyContentTranslation();
    }

    /**
     * Write the single {@code translationY} the grid can have: the elastic pull, the programmatic
     * reveal settle and the structural offset. Routing every writer through one place keeps a
     * settle that is still running from being overwritten by a pull, or the other way round.
     */
    private void applyContentTranslation() {
        float px = mTranslation.px() + mScrollSettlePx + mProgrammaticOffsetPx;
        if (!FiniteMath.isFinite(px)) {
            // Every input is individually finite; this is belt and braces against a bad animator
            // sample poisoning the view's transform.
            mTranslation.clear();
            mScrollSettlePx = 0f;
            mProgrammaticOffsetPx = 0f;
            px = 0f;
        }
        // An unchanged translation must not dirty the RenderNode. Every settle/reset ends here,
        // and most of them are writing a value that is already on screen.
        if (px == mContentTranslationPx) {
            return;
        }
        mContentTranslationPx = px;
        View content = getChildAt(0);
        if (content != null) {
            content.setTranslationY(px);
        }
    }

    /**
     * The grid's extent along the drag axis — the viewport height; every scale of the effect is a
     * fraction of it. Read on demand, not cached, so rotation / split-screen / density changes
     * reflow the physics instead of keeping a stale pixel value.
     */
    @Override
    public float extentPx() {
        return Math.max(1f, getHeight());
    }

    @Override
    public float translationPx() {
        return mTranslation.px();
    }

    /** Stop the programmatic-scroll animator without touching the offset it has reached. */
    private void cancelScrollSettleAnimator() {
        final ValueAnimator settle = mScrollSettle;
        mScrollSettle = null;
        SessionOverviewMotion.cancel(settle);
    }

    // ── spring back ────────────────────────────────────────────────────────────────────────

    /** Drop any held displacement right now, without animating. */
    private void reset() {
        mOverscroll.reset();
        mFling.reset();
    }

}
