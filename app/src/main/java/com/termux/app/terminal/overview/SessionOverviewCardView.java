package com.termux.app.terminal.overview;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.drawable.GradientDrawable;
import android.util.AttributeSet;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.app.terminal.shared.FloatingShadow;
import com.termux.terminal.TerminalSession;
import com.termux.view.TerminalImageCache;

/**
 * One session card in the overview, with horizontal swipe-to-close.
 *
 * <p>The card follows the finger and fades as it moves away from its slot, then lifts above its
 * neighbours. Releasing past the distance or fling threshold flies it out and asks the controller
 * to close the session; otherwise it springs back. A vertical gesture is left to the surrounding
 * {@link SessionOverviewScrollView}, and touches that start on the close button are left alone
 * because that child consumes them before they reach this view.</p>
 */
public class SessionOverviewCardView extends FrameLayout {

    public interface OnSwipeDismissListener {
        /**
         * Called after the card has flown off screen.
         *
         * @return true when the session was handed off for closing; false to spring the card back
         *         (for example when the overview is already leaving).
         */
        boolean onSwipeDismiss(@NonNull SessionOverviewCardView card, int direction);
    }

    private static final long DISMISS_DURATION_MS = 160L;
    private static final long RETURN_DURATION_MS = 200L;

    private final int mTouchSlop;
    private final int mMinFlingVelocity;
    private final Paint mBorderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    /** System elevation used only while this card is the drop target of the opening gesture. */
    private float mHoverElevationPx;
    /** Full-opacity hover shadow colour; only its alpha is animated while the card lands. */
    private int mHoverShadowColor;
    /** Current fraction of {@link #mHoverShadowColor}, 1 at rest and 0 when fully faded. */
    private float mShadowAlphaFraction = 1f;
    private boolean mHoverHighlighted;
    @Nullable
    private ValueAnimator mHoverAnimator;
    private float mBorderWidth;
    private float mBorderRadius;
    private int mBorderColor;
    private float mBorderAlpha = 1f;
    private boolean mBorderSuppressed;
    /** Ring reserved around the preview so the stroke never leaves the view bounds. */
    private int mBorderInset;

    /**
     * OSC 9;4 progress strip state. The card owns the strip instead of a child view so it can be
     * painted after the preview and tab without adding another measured child to every card.
     */
    private final Paint mProgressPaint = new Paint();
    private final Path mProgressClip = new Path();
    private int mProgressState = TerminalSession.GHOSTTY_PROGRESS_STATE_NONE;
    private int mProgressValue = -1;
    private int mProgressColor;

    @Nullable
    private OnSwipeDismissListener mSwipeDismissListener;
    @Nullable
    private ValueAnimator mSettleAnimator;
    @Nullable
    private VelocityTracker mVelocityTracker;

    private float mDownX;
    private float mDownY;
    private boolean mTracking;
    private boolean mDragging;
    private boolean mSettling;
    /** True while the finger is beyond the distance that dismisses on release. */
    private boolean mDismissThresholdPassed;
    /** True once this gesture has moved too far to still count as a tap. */
    private boolean mMovedPastTapSlop;
    private int mActivePointerId = MotionEvent.INVALID_POINTER_ID;

    public SessionOverviewCardView(Context context) {
        this(context, null);
    }

    public SessionOverviewCardView(Context context, @Nullable AttributeSet attrs) {
        this(context, attrs, 0);
    }

    public SessionOverviewCardView(Context context, @Nullable AttributeSet attrs,
                                   int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        final ViewConfiguration configuration = ViewConfiguration.get(context);
        mTouchSlop = configuration.getScaledTouchSlop();
        mMinFlingVelocity = configuration.getScaledMinimumFlingVelocity();
        mBorderPaint.setStyle(Paint.Style.STROKE);
    }

    /**
     * Restore the six visual properties every card gesture mutates. Shared by swipe, hover,
     * reorder drop and transition cleanup so none of them can leave a stale lift behind.
     */
    public static void resetVisual(@NonNull View view) {
        view.setTranslationX(0f);
        view.setTranslationY(0f);
        view.setScaleX(1f);
        view.setScaleY(1f);
        view.setAlpha(1f);
        view.setTranslationZ(0f);
        if (view instanceof SessionOverviewCardView) {
            // Z is already zero, so restoring the colour cannot make a shadow visible. It just
            // makes the next lift start from the full hover shadow instead of a faded one.
            ((SessionOverviewCardView) view).restoreShadowColor();
        }
    }

    /**
     * Set the outline drawn around the outside of the card's preview. The controller supplies the
     * overview card stroke width and the floating controls' colour.
     */
    public void setBorder(int widthPx, int color, float radiusPx) {
        mBorderWidth = Math.max(0, widthPx);
        mBorderRadius = Math.max(0f, radiusPx);
        mBorderColor = color;
        mBorderPaint.setStrokeWidth(mBorderWidth);
        updateBorderPaintColor();
        // Reserve the stroke ring inside the view. The grid expands the card slot by this inset
        // while the preview keeps its original size, so the stroke can scale and translate with
        // the card without ever being clipped at its bounds.
        final int inset = Math.round(mBorderWidth);
        if (mBorderInset != inset) {
            mBorderInset = inset;
            super.setPadding(inset, inset, inset, inset);
        }
        invalidate();
    }

    /** Width of the stroke ring the grid must add around the preview slot. */
    int getBorderInset() {
        return mBorderInset;
    }

    /** Continue alpha of the outline, driven by the overview opening/closing flights. */
    public void setBorderAlpha(float alpha) {
        alpha = Math.max(0f, Math.min(1f, alpha));
        if (mBorderAlpha == alpha) {
            return;
        }
        mBorderAlpha = alpha;
        updateBorderPaintColor();
        invalidate();
    }

    private void updateBorderPaintColor() {
        mBorderPaint.setColor((Math.round(Color.alpha(mBorderColor) * mBorderAlpha) << 24)
                | (mBorderColor & 0x00FFFFFF));
    }

    /** Hide the outline while a terminal snapshot owns the card's visual during a flight. */
    public void setBorderSuppressed(boolean suppressed) {
        if (mBorderSuppressed == suppressed) {
            return;
        }
        mBorderSuppressed = suppressed;
        invalidate();
    }

    /**
     * Set the OSC 9;4 strip. {@code color} is the scheme's progress ink; the card draws the same
     * muted track and filled portion as the live terminal. A {@code NONE} state hides the strip.
     */
    public void setProgress(int state, int value, int color) {
        if (mProgressState == state && mProgressValue == value && mProgressColor == color) {
            return;
        }
        mProgressState = state;
        mProgressValue = value;
        mProgressColor = color;
        invalidate();
    }

    @Override
    public void dispatchDraw(Canvas canvas) {
        super.dispatchDraw(canvas);
        drawBorder(canvas);
        drawProgress(canvas);
    }

    private void drawBorder(Canvas canvas) {
        if (mBorderSuppressed || mBorderWidth <= 0f
                || Color.alpha(mBorderPaint.getColor()) == 0
                || getWidth() <= mBorderWidth || getHeight() <= mBorderWidth) {
            return;
        }
        // The stroke is centred on the outer edge of the reserved ring, so its whole width stays
        // inside the view. The preview starts one full stroke-width further in, which leaves the
        // stroke entirely outside the preview while scale and translation can no longer clip it.
        final float outset = mBorderWidth / 2f;
        final float radius = mBorderRadius + outset;
        canvas.drawRoundRect(outset, outset, getWidth() - outset, getHeight() - outset,
                radius, radius, mBorderPaint);
    }

    /**
     * Paint the OSC 9;4 strip along the bottom edge. dispatchDraw() runs after the preview and
     * tab children, so the strip stays visible over the snapshot without another measured child.
     * The rounded clip keeps it inside the card outline.
     */
    private void drawProgress(Canvas canvas) {
        if (mProgressState == TerminalSession.GHOSTTY_PROGRESS_STATE_NONE) {
            return;
        }
        final int width = getWidth();
        final int height = getHeight();
        if (width <= 0 || height <= 0) {
            return;
        }
        final float barHeight = Math.max(2f, 3f * getResources().getDisplayMetrics().density);
        final float inset = mBorderInset;
        final float left = inset;
        final float right = width - inset;
        final float top = height - inset - barHeight;
        final float bottom = height - inset;
        if (right <= left || bottom <= top) {
            return;
        }

        mProgressClip.reset();
        mProgressClip.addRoundRect(inset, inset, width - inset, height - inset,
                mBorderRadius, mBorderRadius, Path.Direction.CW);
        canvas.save();
        canvas.clipPath(mProgressClip);

        mProgressPaint.setColor((mProgressColor & 0x00FFFFFF) | 0x33000000);
        canvas.drawRect(left, top, right, bottom, mProgressPaint);

        float fillLeft = left;
        float fillRight = right;
        if (mProgressState == TerminalSession.GHOSTTY_PROGRESS_STATE_INDETERMINATE
                || mProgressValue < 0) {
            final float span = right - left;
            fillLeft = left + span * 0.15f;
            fillRight = left + span * 0.85f;
        } else {
            fillRight = left + (right - left) * Math.min(100, mProgressValue) / 100f;
        }
        mProgressPaint.setColor(mProgressColor);
        canvas.drawRect(fillLeft, top, fillRight, bottom, mProgressPaint);
        canvas.restore();
    }

    /**
     * Configure the system shadow used for hover. It mirrors the floating controls' shadow, but
     * is larger and less pronounced so the drop target reads as a soft lift, not a new layer.
     */
    public void setHoverShadow(int elevationPx, int color) {
        mHoverElevationPx = elevationPx;
        mHoverShadowColor = color;
        mShadowAlphaFraction = 1f;
        setShadowColor(color);
    }

    /** Change only the shadow colour, e.g. to fade a lift during a flight. */
    public void setShadowColor(int color) {
        FloatingShadow.setShadowColors(this, color);
    }

    /**
     * Fade the elevation shadow without touching the card's own alpha or the terminal preview.
     * On API 28+ the shadow colours carry an independent alpha; below that the platform ignores
     * the colour and the card still relies on the Z animation alone.
     */
    public void setShadowAlphaFraction(float fraction) {
        final float clamped = Math.max(0f, Math.min(1f, fraction));
        if (mShadowAlphaFraction == clamped) {
            return;
        }
        mShadowAlphaFraction = clamped;
        if (mHoverElevationPx <= 0f) {
            return;
        }
        setShadowColor(FloatingShadow.withAlphaFraction(mHoverShadowColor, clamped));
    }

    /** Current shadow-alpha fraction, used by the reorder controller to continue a fade. */
    public float getShadowAlphaFraction() {
        return mShadowAlphaFraction;
    }

    /**
     * Put the full hover colour back. Call only when Z is already zero; otherwise the shadow
     * would pop back at full strength.
     */
    public void restoreShadowColor() {
        mShadowAlphaFraction = 1f;
        if (mHoverElevationPx > 0f) {
            setShadowColor(mHoverShadowColor);
        }
    }

    public boolean isHoverHighlighted() {
        return mHoverHighlighted;
    }

    /** Let a drag take over the lift without animating the hover values back to rest first. */
    public void cancelHoverLift() {
        if (mHoverAnimator != null) {
            mHoverAnimator.cancel();
            mHoverAnimator = null;
        }
        mHoverHighlighted = false;
    }

    /**
     * Animate the selection lift: scale, translation Z and shadow fade, with a single 254/255
     * alpha step for transparency. Horizontal swipe and long-press reorder keep the full 0.82
     * lift dimming; hover-to-select is effectively opaque so the card that opens a terminal
     * starts the flight without a visible fade.
     */
    public void setHoverHighlight(boolean highlighted) {
        if (mHoverHighlighted == highlighted) {
            return;
        }
        mHoverHighlighted = highlighted;
        if (mHoverAnimator != null) {
            mHoverAnimator.cancel();
            mHoverAnimator = null;
        }
        final float targetZ = highlighted ? mHoverElevationPx : 0f;
        final float targetScale = highlighted
                ? FloatingShadow.OVERVIEW_CARD_LIFT_SCALE : 1f;
        final float targetAlpha = highlighted
                ? FloatingShadow.OVERVIEW_CARD_HOVER_ALPHA : 1f;
        final float targetShadow = highlighted ? 1f : 0f;
        if (highlighted) {
            restoreShadowColor();
        }
        final float fromZ = getTranslationZ();
        final float fromScale = getScaleX();
        final float fromAlpha = getAlpha();
        final float fromShadow = mShadowAlphaFraction;
        mHoverAnimator = ValueAnimator.ofFloat(0f, 1f);
        mHoverAnimator.setDuration(FloatingShadow.OVERVIEW_SHADOW_ANIM_MS);
        mHoverAnimator.setInterpolator(SessionOverviewMotion.DECELERATE);
        mHoverAnimator.addUpdateListener(animation -> {
            final float fraction = (float) animation.getAnimatedValue();
            setTranslationZ(fromZ + (targetZ - fromZ) * fraction);
            final float scale = fromScale + (targetScale - fromScale) * fraction;
            setScaleX(scale);
            setScaleY(scale);
            setAlpha(fromAlpha + (targetAlpha - fromAlpha) * fraction);
            setShadowAlphaFraction(
                    fromShadow + (targetShadow - fromShadow) * fraction);
        });
        mHoverAnimator.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                mHoverAnimator = null;
                setTranslationZ(targetZ);
                setScaleX(targetScale);
                setScaleY(targetScale);
                setAlpha(targetAlpha);
                // Z is zero on the way out, so restoring the full colour here cannot pop the
                // shadow back into view; it only prepares the next lift.
                restoreShadowColor();
            }
        });
        mHoverAnimator.start();
    }

    public void setOnSwipeDismissListener(@Nullable OnSwipeDismissListener listener) {
        mSwipeDismissListener = listener;
    }

    /** Cancel any drag or settle animation and put the card back in its resting state. */
    public void resetSwipeState() {
        clearSettleAnimator();
        mTracking = false;
        mDragging = false;
        mSettling = false;
        mDismissThresholdPassed = false;
        mMovedPastTapSlop = false;
        mActivePointerId = MotionEvent.INVALID_POINTER_ID;
        releaseVelocityTracker();
        setPressed(false);
        resetVisual(this);
        final android.view.ViewParent parent = getParent();
        if (parent != null) {
            parent.requestDisallowInterceptTouchEvent(false);
        }
    }

    /**
     * Drop any in-flight swipe tracking when a long-press reorder takes over the touch stream.
     * The visual properties are deliberately left alone: the reorder controller sets the lift
     * transform immediately afterwards.
     */
    public void cancelSwipeGesture() {
        mTracking = false;
        mDragging = false;
        mDismissThresholdPassed = false;
        mMovedPastTapSlop = false;
        mActivePointerId = MotionEvent.INVALID_POINTER_ID;
        releaseVelocityTracker();
        setPressed(false);
    }

    /** @return true while the card is flying out or springing back from a swipe. */
    public boolean isSettling() {
        return mSettling;
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (mSettling) {
            return true;
        }
        return handleTouchEvent(event);
    }

    private boolean handleTouchEvent(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                return handleTouchDown(event);
            case MotionEvent.ACTION_MOVE:
                return handleTouchMove(event);
            case MotionEvent.ACTION_POINTER_UP:
                onSecondaryPointerUp(event);
                return true;
            case MotionEvent.ACTION_UP:
                handleTouchUp(event);
                return true;
            case MotionEvent.ACTION_CANCEL:
                handleTouchCancel(event);
                return true;
            default:
                return super.onTouchEvent(event);
        }
    }

    private boolean handleTouchDown(MotionEvent event) {
        // MotionEvent coordinates are transformed into this view's local space. Because
        // the card itself moves with setTranslationX(), using getX() directly would feed
        // the card's own translation back into the next dx (and make it oscillate between
        // the finger and its slot). Add the current translation so the delta is measured
        // in the parent's coordinate space and follows the finger exactly.
        mDownX = event.getX() + getTranslationX();
        mDownY = event.getY() + getTranslationY();
        mActivePointerId = event.getPointerId(0);
        mTracking = true;
        mDragging = false;
        mDismissThresholdPassed = false;
        mMovedPastTapSlop = false;
        obtainVelocityTracker();
        addMovementToTracker(event);
        // Let the normal click handling arm itself. A drag cancels it below.
        return super.onTouchEvent(event);
    }

    private boolean handleTouchMove(MotionEvent event) {
        if (!mTracking) {
            return super.onTouchEvent(event);
        }
        final int index = event.findPointerIndex(mActivePointerId);
        if (index < 0) {
            return true;
        }
        final float x = event.getX(index) + getTranslationX();
        final float y = event.getY(index) + getTranslationY();
        final float dx = x - mDownX;
        final float dy = y - mDownY;
        markMovedPastTapSlop(dx, dy);
        if (!mDragging) {
            if (!isHorizontalDrag(dx, dy)) {
                addMovementToTracker(event);
                return super.onTouchEvent(event);
            }
            startDrag();
        }
        addMovementToTracker(event);
        updateDrag(x - mDownX);
        return true;
    }

    private void markMovedPastTapSlop(float dx, float dy) {
        if (mMovedPastTapSlop || Math.hypot(dx, dy) <= mTouchSlop) {
            return;
        }
        // A tap selects a session; any real drag must not. This matters most when
        // the grid fits without scrolling, because then the scroll view never
        // intercepts and the card would otherwise receive the matching UP and
        // perform its click.
        mMovedPastTapSlop = true;
        setPressed(false);
        cancelLongPress();
    }

    private boolean isHorizontalDrag(float dx, float dy) {
        return Math.abs(dx) > mTouchSlop && Math.abs(dx) > Math.abs(dy) * 1.2f;
    }

    private void addMovementToTracker(MotionEvent event) {
        if (mVelocityTracker != null) {
            mVelocityTracker.addMovement(event);
        }
    }

    private void handleTouchUp(MotionEvent event) {
        addMovementToTracker(event);
        if (mDragging) {
            finishDrag();
            return;
        }
        if (mMovedPastTapSlop) {
            setPressed(false);
        } else {
            super.onTouchEvent(event);
        }
        resetTracking();
    }

    private void handleTouchCancel(MotionEvent event) {
        addMovementToTracker(event);
        if (mDragging) {
            animateBack();
            return;
        }
        super.onTouchEvent(event);
        resetTracking();
    }

    private void startDrag() {
        mDragging = true;
        setPressed(false);
        cancelLongPress();
        // A hover from the opening gesture may still own the lift animator. Release it so the
        // drag below is the single owner of scale, alpha and Z.
        cancelHoverLift();
        final float liftZ = mHoverElevationPx > 0f
                ? mHoverElevationPx
                : FloatingShadow.overviewCardElevationPx(getResources());
        animate().cancel();
        // The drag owns alpha from the first movement: updateDrag() maps horizontal distance
        // to opacity. Animating alpha here as well would keep overwriting that value until the
        // lift finished, so the card only started fading after the full lift.
        setAlpha(FloatingShadow.OVERVIEW_CARD_LIFT_ALPHA);
        restoreShadowColor();
        animate()
                .scaleX(FloatingShadow.OVERVIEW_CARD_LIFT_SCALE)
                .scaleY(FloatingShadow.OVERVIEW_CARD_LIFT_SCALE)
                .translationZ(liftZ)
                .setDuration(FloatingShadow.OVERVIEW_SHADOW_ANIM_MS)
                .setInterpolator(SessionOverviewMotion.DECELERATE)
                .start();
        final android.view.ViewParent parent = getParent();
        if (parent != null) {
            parent.requestDisallowInterceptTouchEvent(true);
        }
    }

    private void updateDrag(float dx) {
        setTranslationX(dx);
        // Stay at the shared lift alpha while the card is back in its slot: a fully opaque card
        // would hide the shadow behind it and show a hard rectangle around the translucent preview.
        setAlpha(Math.min(FloatingShadow.OVERVIEW_CARD_LIFT_ALPHA,
                SwipeMath.dragAlpha(dx, getWidth())));

        final boolean passed = SwipeMath.isPastDismissThreshold(dx, getWidth());
        if (passed != mDismissThresholdPassed) {
            mDismissThresholdPassed = passed;
            if (passed) {
                // One tick as the card enters the dismiss zone, matching the reorder and
                // tab-strip threshold feedback. Returning under the threshold and crossing
                // again ticks again.
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            }
        }
    }

    private void finishDrag() {
        final float dx = getTranslationX();
        float velocityX = 0f;
        if (mVelocityTracker != null) {
            mVelocityTracker.computeCurrentVelocity(1000);
            velocityX = mVelocityTracker.getXVelocity(mActivePointerId);
        }
        final boolean dismiss = SwipeMath.shouldDismiss(
                dx, velocityX, getWidth(), mMinFlingVelocity);
        resetTracking();
        if (dismiss) {
            animateOut(SwipeMath.dismissDirection(dx));
        } else {
            animateBack();
        }
    }

    private void animateOut(int direction) {
        final float fromTranslation = getTranslationX();
        // Same 32dp fly-out distance as before, now derived from the shared shadow size.
        final float toTranslation = direction
                * (getWidth() + FloatingShadow.overviewCardElevationPx(getResources()) * 2f);
        final float fromAlpha = getAlpha();
        final float fromShadow = mShadowAlphaFraction;
        final ValueAnimator animator = ValueAnimator.ofFloat(0f, 1f);
        animator.setDuration(DISMISS_DURATION_MS);
        animator.setInterpolator(SessionOverviewMotion.DECELERATE);
        animator.addUpdateListener(animation -> {
            final float progress = (float) animation.getAnimatedValue();
            setTranslationX(fromTranslation + (toTranslation - fromTranslation) * progress);
            setAlpha(fromAlpha + (0f - fromAlpha) * progress);
            // The card leaves instead of landing, but its shadow must not stay behind at full
            // strength while the card itself becomes transparent.
            setShadowAlphaFraction(fromShadow * (1f - progress));
        });
        animator.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                mSettleAnimator = null;
                if (mSwipeDismissListener != null
                        && mSwipeDismissListener.onSwipeDismiss(
                        SessionOverviewCardView.this, direction)) {
                    return;
                }
                if (isAttachedToWindow()) {
                    animateBack();
                } else {
                    resetSwipeState();
                }
            }
        });
        mSettleAnimator = animator;
        mSettling = true;
        animator.start();
    }

    private void animateBack() {
        final float fromTranslation = getTranslationX();
        final float fromAlpha = getAlpha();
        final float fromZ = getTranslationZ();
        final float fromScale = getScaleX();
        final float fromShadow = mShadowAlphaFraction;
        final ValueAnimator animator = ValueAnimator.ofFloat(0f, 1f);
        animator.setDuration(RETURN_DURATION_MS);
        animator.setInterpolator(SessionOverviewMotion.DECELERATE);
        animator.addUpdateListener(animation -> {
            final float progress = (float) animation.getAnimatedValue();
            setTranslationX(fromTranslation * (1f - progress));
            setAlpha(fromAlpha + (1f - fromAlpha) * progress);
            // Fade the lift out with the same curve as the hover highlight, not in one frame.
            setTranslationZ(fromZ * (1f - progress));
            setShadowAlphaFraction(fromShadow * (1f - progress));
            final float scale = 1f + (fromScale - 1f) * (1f - progress);
            setScaleX(scale);
            setScaleY(scale);
        });
        animator.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                mSettleAnimator = null;
                mSettling = false;
                resetVisual(SessionOverviewCardView.this);
                final android.view.ViewParent parent = getParent();
                if (parent != null) {
                    parent.requestDisallowInterceptTouchEvent(false);
                }
            }
        });
        mSettleAnimator = animator;
        mSettling = true;
        animator.start();
    }

    private void clearSettleAnimator() {
        if (mSettleAnimator != null) {
            final ValueAnimator animator = mSettleAnimator;
            mSettleAnimator = null;
            animator.removeAllListeners();
            animator.cancel();
        }
    }

    private void resetTracking() {
        mTracking = false;
        mDragging = false;
        mMovedPastTapSlop = false;
        mActivePointerId = MotionEvent.INVALID_POINTER_ID;
        releaseVelocityTracker();
    }

    private void obtainVelocityTracker() {
        releaseVelocityTracker();
        mVelocityTracker = VelocityTracker.obtain();
    }

    private void releaseVelocityTracker() {
        if (mVelocityTracker != null) {
            mVelocityTracker.recycle();
            mVelocityTracker = null;
        }
    }

    private void onSecondaryPointerUp(MotionEvent event) {
        final int pointerIndex = event.getActionIndex();
        if (event.getPointerId(pointerIndex) != mActivePointerId) {
            return;
        }
        final int newIndex = pointerIndex == 0 ? 1 : 0;
        mActivePointerId = event.getPointerId(newIndex);
        // Both pointers share the same view translation; use parent-space coordinates for the
        // rebase so a subsequent move remains continuous.
        final float oldX = event.getX(pointerIndex) + getTranslationX();
        final float oldY = event.getY(pointerIndex) + getTranslationY();
        final float newX = event.getX(newIndex) + getTranslationX();
        final float newY = event.getY(newIndex) + getTranslationY();
        mDownX += newX - oldX;
        mDownY += newY - oldY;
    }

    @Override
    protected void onDetachedFromWindow() {
        resetSwipeState();
        super.onDetachedFromWindow();
    }

    /**
     * One overview card: its view references, the session it shows and the render state the
     * preview scheduler keeps per card.
     */
    public static final class Card {

        /** Session and its derived presentation state, refreshed together by the title/state pass. */
        public static final class Model {
            public final TerminalSession session;
            public String fullTitle = "";
            public boolean selected;
            public boolean stateValid;
            public boolean running;
            public int exitStatus;
            public int textColor;
            /** OSC 7501 root summary currently shown under the tab, or empty when there is none. */
            public String programStatusText = "";
            public String programStatusState = "";
            public int programStatusColor;
            public boolean programStatusValid;

            public Model(TerminalSession session) {
                this.session = session;
            }
        }

        /** Everything the preview scheduler and the card animations keep per card. */
        public static final class RenderState {
            public Bitmap bitmap;
            /** True while {@link Views#preview} holds a drawable created from {@link #bitmap}. */
            public boolean bitmapAttached;
            public GradientDrawable tabBackground;
            public int tabBackgroundColor;
            /** Effective radius of the compact tab, reused by the thumbnail and its outline. */
            public float thumbnailCornerRadius;
            /** True while the terminal frame owns the visual during an opening/closing flight. */
            public boolean outlineSuppressed;
            public boolean closing;
            /** True while the card is fading and growing into a newly appended slot. */
            public boolean appearing;
            /** True until a snapshot for the latest content has been submitted. */
            public boolean previewDirty = true;
            /** True while a snapshot is being rasterized on the preview thread. */
            public boolean previewInFlight;
            /** New output arrived while the current snapshot was in flight. */
            public boolean previewPending;
            /** A per-card throttle retry is already posted. */
            public boolean previewRetryPosted;
            @Nullable public Runnable previewRetryRunnable;
            /** Submission time used by the per-card FPS cap. */
            public long previewLastSubmitMs;
            /** Invalidates completions after a release or a newer snapshot. */
            public int previewGeneration;
            /** Target for the next background render; never the bitmap on screen. */
            @Nullable public Bitmap previewBack;
            /** Third buffer, rotated so a detached front is not reused for at least one render. */
            @Nullable public Bitmap previewSpare;
            /** Per-session Kitty bitmap cache; image ids are not globally unique. */
            public final TerminalImageCache images =
                new TerminalImageCache(TerminalImageCache.OVERVIEW_MAX_BYTES);
            public RenderState() {}
        }

        /** The five views one card owns. */
        public static final class Views {
            public final SessionOverviewCardView root;
            public final ImageView preview;
            public final SessionOverviewTabTitleView tab;
            public final ImageButton close;
            /** OSC 7501 root summary under the tab pill; gone when the terminal has no records. */
            public final TextView status;

            public Views(SessionOverviewCardView root, ImageView preview,
                         SessionOverviewTabTitleView tab, ImageButton close,
                         TextView status) {
                this.root = root;
                this.preview = preview;
                this.tab = tab;
                this.close = close;
                this.status = status;
            }
        }

        public final Views views;
        public final Model model;
        public final RenderState render = new RenderState();

        public Card(SessionOverviewCardView root, ImageView preview,
                    SessionOverviewTabTitleView tab, ImageButton close,
                    TextView status, TerminalSession session) {
            this.views = new Views(root, preview, tab, close, status);
            this.model = new Model(session);
        }
    }

    /**
     * Pure decisions for the overview's horizontal swipe-to-close gesture.
     *
     * <p>The card view owns touch tracking and animation; these functions only answer "is this a
     * dismiss?", "how much should the card fade while dragged?" and "which way is it going?". Keeping
     * them here makes the thresholds testable without a running view hierarchy.</p>
     */
    public static final class SwipeMath {

        /** Fraction of the card width that commits a dismiss even without a fling. */
        public static final float DISMISS_FRACTION = 0.28f;

        /** Maximum opacity lost while dragging. The card is fully faded at one card width. */
        public static final float MAX_DRAG_ALPHA = 1f;

        private SwipeMath() {}

        /**
         * Whether releasing at {@code dx} with horizontal velocity {@code velocityX} should close the
         * session. A fling must point the same way as the drag; a fast flick back toward the centre
         * should not dismiss the card it is returning from.
         */
        public static boolean shouldDismiss(float dx, float velocityX, int width,
                                            int minFlingVelocity) {
            if (!com.termux.view.FiniteMath.isFinite(dx)
                    || !com.termux.view.FiniteMath.isFinite(velocityX) || width <= 0) {
                return false;
            }
            if (isPastDismissThreshold(dx, width)) {
                return true;
            }
            if (dx == 0f) {
                return false;
            }
            return Math.abs(velocityX) > minFlingVelocity
                    && Math.signum(velocityX) == Math.signum(dx);
        }

        /**
         * Whether the drag has reached the distance that dismisses on release, in either direction.
         * The card uses this to fire one haptic tick as the finger enters the dismiss zone.
         */
        public static boolean isPastDismissThreshold(float dx, int width) {
            return com.termux.view.FiniteMath.isFinite(dx) && width > 0
                    && Math.abs(dx) >= width * DISMISS_FRACTION;
        }

        /** Opacity of the card while it is dragged horizontally. */
        public static float dragAlpha(float dx, int width) {
            if (!com.termux.view.FiniteMath.isFinite(dx) || width <= 0) {
                return 1f;
            }
            final float fraction = Math.min(1f, Math.abs(dx) / width);
            return 1f - fraction * MAX_DRAG_ALPHA;
        }

        /** The side the card leaves toward: -1 for left, +1 for right. */
        public static int dismissDirection(float dx) {
            return dx < 0f ? -1 : 1;
        }
    }
}
