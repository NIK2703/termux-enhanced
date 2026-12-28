package com.termux.app.terminal.shared;

import android.animation.ValueAnimator;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.os.SystemClock;
import android.view.View;
import android.view.animation.AccelerateDecelerateInterpolator;
import android.view.animation.LinearInterpolator;
import android.view.animation.PathInterpolator;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.view.support.AnimatorUtils;
import com.termux.view.ColorBlend;
import com.termux.terminal.TerminalSession;
import com.termux.view.ProgressTransition;
import com.termux.terminal.TerminalColors;

/**
 * Rounded tab background that can carry an OSC 9;4 progress fill in the same layer.
 *
 * <p>The unfilled area is the tab's normal translucent fill. The filled slice uses the same rule
 * as the status-bar band: the progress ink is averaged 50/50 with the base colour and painted at
 * that base's alpha. Here the base is the tab's own fill, so the progress reads as half
 * transparent and tinted by the tab background instead of replacing it with an opaque block. The
 * two slices are composed inside one isolated layer; the fill replaces the tab tint underneath
 * instead of stacking on top of it, and the stroke is painted afterwards.</p>
 */
public final class TabProgressDrawable extends BaseColorDrawable {

    private static final PorterDuffXfermode SRC_XFERMODE =
        new PorterDuffXfermode(PorterDuff.Mode.SRC);

    /**
     * Fraction of the selected tab fill painted again over the progress slice. The slice replaces
     * the base fill to match the status bar; without this wash the selected tab would look
     * unselected in exactly the filled part. Half of the selected tint keeps the selection visible
     * without hiding the progress ink.
     */
    private static final float SELECTION_OVER_PROGRESS_SCALE = 0.5f;
    /**
     * Material's indeterminate circular spinner runs four grow/shrink cycles in 5.4 seconds.
     * These values mirror CircularIndeterminateAnimatorDelegate so the tab ink reads as the
     * platform spinner rather than a fixed arc rotating at a constant speed.
     */
    private static final long TAB_STATUS_SPIN_MS = 5400L;
    private static final int TAB_STATUS_CYCLES = 4;
    private static final int TAB_STATUS_SEGMENT_MS = 667;
    private static final float TAB_STATUS_ROTATION_DEGREES = 1520f;
    private static final float TAB_STATUS_TAIL_OFFSET_DEGREES = -20f;
    private static final float TAB_STATUS_GROWTH_DEGREES = 250f;
    private static final int[] TAB_STATUS_EXPAND_DELAY_MS = {0, 1350, 2700, 4050};
    private static final int[] TAB_STATUS_COLLAPSE_DELAY_MS = {667, 2017, 3367, 4717};
    /** Stroke width relative to the spinner radius, keeping the ink inside its 12dp slot. */
    private static final float TAB_STATUS_STROKE_SCALE = 0.34f;
    /**
     * Shared phase origin for every tab-status spinner. A live strip tab, its overview card and a
     * flight ghost are separate drawables that are hidden and shown independently during overview
     * transitions, so deriving the phase from one process-wide clock keeps the loading arc
     * continuous instead of restarting from zero on each hand-off.
     */
    private static final long TAB_STATUS_PHASE_ORIGIN_MS = SystemClock.uptimeMillis();

    private final Paint mPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path mClip = new Path();
    private boolean mClipValid;
    private int mClipLeft;
    private int mClipTop;
    private int mClipRight;
    private int mClipBottom;
    private float mClipRadius;

    private int mStrokeWidth;
    private int mStrokeColor = Color.TRANSPARENT;
    private float mCornerRadius;

    private int mProgressState = TerminalSession.GHOSTTY_PROGRESS_STATE_NONE;
    private int mProgressValue = -1;
    private int mProgressColor;
    private final ProgressTransition mTransition = new ProgressTransition(this::invalidateSelf);
    /** 0 = idle tab, 1 = selected tab. Used only to keep selection visible over the fill. */
    private float mSelectionRatio;

    private int mTabStatusColor = Color.TRANSPARENT;
    private float mTabStatusInset;
    private float mTabStatusRadius;
    private boolean mTabStatusRunning;
    private final PathInterpolator mTabStatusInterpolator =
        new PathInterpolator(0.4f, 0f, 0.2f, 1f);
    @Nullable
    private ValueAnimator mTabStatusAnimator;
    /** Fade-out multiplier for a dismissible status; 1 at rest, 0 once dismissed. */
    private float mTabStatusFadeAlpha = 1f;
    @Nullable
    private ValueAnimator mTabStatusFadeAnimator;
    @Nullable
    private Runnable mTabStatusFadeEndAction;

    @Nullable
    private ColorFilter mColorFilter;

    public TabProgressDrawable() {
    }

    public void setStroke(int width, int color) {
        if (mStrokeWidth == width && mStrokeColor == color) {
            return;
        }
        mStrokeWidth = Math.max(0, width);
        mStrokeColor = color;
        invalidateSelf();
    }

    public void setCornerRadius(float radius) {
        final float clamped = Math.max(0f, radius);
        if (Float.compare(mCornerRadius, clamped) == 0) {
            return;
        }
        mCornerRadius = clamped;
        invalidateSelf();
    }

    /**
     * Set the OSC 9;4 state for this tab. A {@code NONE} state fades the fill out and leaves only
     * the base fill.
     *
     * @param color palette progress ink; its RGB is averaged with the tab fill and painted at the
     *              tab fill's alpha, matching the status-bar band's colour rule.
     */
    public void setProgress(int state, int value, int color) {
        if (mProgressState == state && mProgressValue == value && mProgressColor == color) {
            return;
        }
        mProgressState = state;
        mProgressValue = value;
        mProgressColor = color;
        mTransition.setTarget(state, value, color,
            state != TerminalSession.GHOSTTY_PROGRESS_STATE_NONE);
        invalidateSelf();
    }

    /** Bind a session's OSC 9;4 progress, resolving its state, value and palette colour. */
    public void setProgress(@NonNull TerminalSession session) {
        final int state = session.getGhosttyProgressState();
        setProgress(state, session.getGhosttyProgressValue(),
            TerminalColors.getProgressColorForSession(state, session));
    }

    /**
     * Set how strongly the selected tab tint is re-applied over the progress slice. The active
     * selection ratio is already blended into the base fill; this second value only affects the
     * part where the status-bar fill replaces that base.
     */
    public void setSelectionRatio(float ratio) {
        final float clamped = Math.max(0f, Math.min(1f, ratio));
        if (Float.compare(mSelectionRatio, clamped) == 0) {
            return;
        }
        mSelectionRatio = clamped;
        refreshTabStatusAnimation();
    }

    @Override
    public boolean setVisible(boolean visible, boolean restart) {
        final boolean changed = super.setVisible(visible, restart);
        updateTabStatusAnimation();
        return changed;
    }

    /**
     * Spin only while the working ink can actually be seen. A selected tab fades the status to
     * transparent, so its animator stays parked until the tab is deselected.
     */
    private void refreshTabStatusAnimation() {
        updateTabStatusAnimation();
        invalidateSelf();
    }

    private void updateTabStatusAnimation() {
        final boolean shouldSpin = mTabStatusRunning
            && Color.alpha(mTabStatusColor) > 0
            && mTabStatusRadius > 0f
            && mSelectionRatio < 0.999f
            && mTabStatusFadeAlpha > 0f
            && isVisible();
        if (!shouldSpin) {
            stopTabStatusAnimation();
            return;
        }
        if (mTabStatusAnimator != null) {
            return;
        }
        final ValueAnimator animator = ValueAnimator.ofFloat(0f, 1f);
        animator.setDuration(TAB_STATUS_SPIN_MS);
        animator.setRepeatCount(ValueAnimator.INFINITE);
        animator.setRepeatMode(ValueAnimator.RESTART);
        animator.setInterpolator(new LinearInterpolator());
        animator.addUpdateListener(animation -> invalidateSelf());
        mTabStatusAnimator = animator;
        animator.start();
    }

    private void stopTabStatusAnimation() {
        final ValueAnimator animator = mTabStatusAnimator;
        mTabStatusAnimator = null;
        if (animator != null) {
            animator.cancel();
        }
    }

    /** Current point in the shared spinner loop, 0…1. */
    private static float tabStatusAnimationFraction() {
        final long elapsed = Math.max(0L,
            SystemClock.uptimeMillis() - TAB_STATUS_PHASE_ORIGIN_MS);
        return (elapsed % TAB_STATUS_SPIN_MS) / (float) TAB_STATUS_SPIN_MS;
    }

    /**
     * Draw the leading status ink at the tab's edge. A working state is a rotating loading arc;
     * every finished state is a filled dot. All styles fade out with the selection tint, exactly
     * like the close button on the other side, so a selected tab hides its status until it is
     * deselected.
     *
     * @param color   palette ink for the current status
     * @param inset   distance from the tab's leading edge to the ink's leading edge
     * @param radius  ink radius in pixels
     * @param running true for the animated loading arc
     */
    public void setTabStatus(int color, float inset, float radius, boolean running) {
        final float clampedRadius = Math.max(0f, radius);
        final float clampedInset = Math.max(0f, inset);
        if (mTabStatusColor == color
            && Float.compare(mTabStatusInset, clampedInset) == 0
            && Float.compare(mTabStatusRadius, clampedRadius) == 0
            && mTabStatusRunning == running) {
            return;
        }
        cancelTabStatusFade();
        mTabStatusColor = color;
        mTabStatusInset = clampedInset;
        mTabStatusRadius = clampedRadius;
        mTabStatusRunning = running;
        refreshTabStatusAnimation();
    }

    /**
     * Fade the current status ink to transparent over {@code durationMs}, then run {@code onEnd}.
     * The fade is combined with the selection tint by taking the smaller visibility, so a tap
     * switch that already fades the ink through its selection ratio does not fade twice as fast.
     */
    public void fadeOutTabStatus(long durationMs, @NonNull Runnable onEnd) {
        cancelTabStatusFade();
        final ValueAnimator animator = ValueAnimator.ofFloat(1f, 0f);
        animator.setDuration(Math.max(0L, durationMs));
        animator.setInterpolator(new AccelerateDecelerateInterpolator());
        animator.addUpdateListener(animation -> {
            if (mTabStatusFadeAnimator != animation) {
                return;
            }
            mTabStatusFadeAlpha = (float) animation.getAnimatedValue();
            invalidateSelf();
        });
        AnimatorUtils.onEnd(animator, animation -> {
            if (mTabStatusFadeAnimator != animation) {
                return;
            }
            mTabStatusFadeAnimator = null;
            mTabStatusFadeAlpha = 0f;
            final Runnable action = mTabStatusFadeEndAction;
            mTabStatusFadeEndAction = null;
            refreshTabStatusAnimation();
            if (action != null) {
                action.run();
            }
        });
        mTabStatusFadeAnimator = animator;
        mTabStatusFadeEndAction = onEnd;
        animator.start();
    }

    /** Stop a pending status fade and restore the ink's normal opacity. */
    public void cancelTabStatusFade() {
        final ValueAnimator animator = mTabStatusFadeAnimator;
        mTabStatusFadeAnimator = null;
        mTabStatusFadeEndAction = null;
        if (animator != null) {
            animator.cancel();
        }
        if (Float.compare(mTabStatusFadeAlpha, 1f) != 0) {
            mTabStatusFadeAlpha = 1f;
            refreshTabStatusAnimation();
        }
    }

    /** Entry point for a finished status dot. */
    public void setTabStatus(int color, float inset, float radius) {
        setTabStatus(color, inset, radius, false);
    }

    /** Bind the leading status ink using the strip's running/finished geometry. */
    public void setTabStatus(int color, boolean running, @NonNull TabStripMetrics metrics) {
        setTabStatus(color, metrics.statusInsetPx(running), metrics.statusRadiusPx(running),
            running);
    }

    /**
     * Copy the progress slice from another tab/card background. Base fill, stroke and corner
     * radius stay untouched, so a flight ghost can keep its animated surface while carrying the
     * exact status-bar band of the view it is leaving or landing on.
     */
    public void copyProgressFrom(@Nullable Drawable source) {
        if (source instanceof TabProgressDrawable) {
            final TabProgressDrawable progress = (TabProgressDrawable) source;
            setProgress(progress.mProgressState, progress.mProgressValue,
                progress.mProgressColor);
            setSelectionRatio(progress.mSelectionRatio);
            setTabStatus(progress.mTabStatusColor, progress.mTabStatusInset,
                progress.mTabStatusRadius, progress.mTabStatusRunning);
            mTransition.copyFrom(progress.mTransition);
        } else {
            setProgress(TerminalSession.GHOSTTY_PROGRESS_STATE_NONE, -1, 0);
            setSelectionRatio(0f);
            setTabStatus(Color.TRANSPARENT, 0f, 0f, false);
        }
    }

    /**
     * Mirror another drawable's progress without restarting its transition. Flight ghosts call
     * this every animation frame so an OSC 9;4 update that arrives mid-flight continues on the
     * visible copy instead of freezing at the state captured at take-off.
     */
    public void syncProgressFrom(@Nullable Drawable source) {
        if (!(source instanceof TabProgressDrawable)) {
            return;
        }
        final TabProgressDrawable progress = (TabProgressDrawable) source;
        boolean changed = mProgressState != progress.mProgressState
            || mProgressValue != progress.mProgressValue
            || mProgressColor != progress.mProgressColor
            || Float.compare(mSelectionRatio, progress.mSelectionRatio) != 0
            || mTabStatusColor != progress.mTabStatusColor
            || Float.compare(mTabStatusInset, progress.mTabStatusInset) != 0
            || Float.compare(mTabStatusRadius, progress.mTabStatusRadius) != 0
            || mTabStatusRunning != progress.mTabStatusRunning;
        if (changed) {
            mProgressState = progress.mProgressState;
            mProgressValue = progress.mProgressValue;
            mProgressColor = progress.mProgressColor;
            mSelectionRatio = progress.mSelectionRatio;
            mTabStatusColor = progress.mTabStatusColor;
            mTabStatusInset = progress.mTabStatusInset;
            mTabStatusRadius = progress.mTabStatusRadius;
            mTabStatusRunning = progress.mTabStatusRunning;
            updateTabStatusAnimation();
        }
        if (mTransition.syncFrom(progress.mTransition)) {
            changed = true;
        }
        if (changed) {
            invalidateSelf();
        }
    }

    @Override
    protected void drawWithBounds(@NonNull Canvas canvas, @NonNull Rect bounds) {
        final float radius = effectiveRadius(bounds);
        final int baseAlpha = (Color.alpha(mBaseColor) * mAlpha + 127) / 255;

        mTransition.updateNow();
        final float visibility = mTransition.currentVisibility();
        final float width = bounds.width();
        final float left = bounds.left + width * mTransition.currentStartFraction();
        final float right = bounds.left + width * mTransition.currentEndFraction();
        if (visibility <= 0f || right <= left) {
            drawBase(canvas, bounds, radius, baseAlpha);
            drawTabStatus(canvas, bounds);
            drawStroke(canvas, bounds, radius);
            return;
        }

        // Keep the tab background and the progress fill in one isolated layer. Drawing the
        // filled slice with SRC replaces the tab tint underneath, so a translucent progress
        // fill does not stack alpha on top of it; the layer keeps SRC away from the parent view.
        final int layer = canvas.saveLayer(
            bounds.left, bounds.top, bounds.right, bounds.bottom, null);
        drawBase(canvas, bounds, radius, baseAlpha);

        if (!mClipValid
                || mClipLeft != bounds.left || mClipTop != bounds.top
                || mClipRight != bounds.right || mClipBottom != bounds.bottom
                || Float.compare(mClipRadius, radius) != 0) {
            mClip.reset();
            mClip.addRoundRect(bounds.left, bounds.top, bounds.right, bounds.bottom,
                radius, radius, Path.Direction.CW);
            mClipValid = true;
            mClipLeft = bounds.left;
            mClipTop = bounds.top;
            mClipRight = bounds.right;
            mClipBottom = bounds.bottom;
            mClipRadius = radius;
        }
        final int clipSave = canvas.save();
        canvas.clipPath(mClip);
        canvas.clipRect(left, bounds.top, right, bounds.bottom);
        mPaint.setStyle(Paint.Style.FILL);
        mPaint.setColorFilter(mColorFilter);
        mPaint.setXfermode(SRC_XFERMODE);
        // At the start of a fade the slice is the tab's own fill; at the end it is the progress
        // ink averaged with that same fill. Only the RGB moves — the alpha stays at the tab
        // fill's value, exactly like the status-bar band keeps its surface alpha.
        final int target = ColorBlend.averageRgb(mTransition.currentColor(), mBaseColor);
        final int fillColor = ColorBlend.blend(mBaseColor, target, visibility);
        mPaint.setColor((fillColor & 0x00FFFFFF) | (baseAlpha << 24));
        canvas.drawRect(left, bounds.top, right, bounds.bottom, mPaint);

        // Re-apply part of the selected tint over the replaced slice. The tab's selected state is
        // otherwise indistinguishable from an idle tab exactly where the progress fill wins.
        final int selectionAlpha = Math.round(baseAlpha * mSelectionRatio
            * SELECTION_OVER_PROGRESS_SCALE * visibility);
        if (selectionAlpha > 0) {
            mPaint.setXfermode(null);
            mPaint.setColor((mBaseColor & 0x00FFFFFF) | (selectionAlpha << 24));
            canvas.drawRect(left, bounds.top, right, bounds.bottom, mPaint);
        }
        mPaint.setXfermode(null);
        canvas.restoreToCount(clipSave);
        canvas.restoreToCount(layer);

        drawTabStatus(canvas, bounds);
        drawStroke(canvas, bounds, radius);
    }

    private boolean isRtl() {
        final Drawable.Callback callback = getCallback();
        if (callback instanceof View) {
            return ((View) callback).getLayoutDirection() == View.LAYOUT_DIRECTION_RTL;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            return getLayoutDirection() == View.LAYOUT_DIRECTION_RTL;
        }
        return false;
    }

    private float effectiveRadius(Rect bounds) {
        return Math.min(mCornerRadius, Math.min(bounds.width(), bounds.height()) / 2f);
    }

    private void drawBase(Canvas canvas, Rect bounds, float radius, int alpha) {
        if (alpha == 0) {
            return;
        }
        mPaint.setStyle(Paint.Style.FILL);
        mPaint.setColorFilter(mColorFilter);
        mPaint.setColor((mBaseColor & 0x00FFFFFF) | (alpha << 24));
        canvas.drawRoundRect(bounds.left, bounds.top, bounds.right, bounds.bottom,
            radius, radius, mPaint);
    }

    /** Draw the tab-status ink after the fill layer but before the border. */
    private void drawTabStatus(Canvas canvas, Rect bounds) {
        final int baseAlpha = (Color.alpha(mTabStatusColor) * mAlpha + 127) / 255;
        final float selectionVisibility = Math.max(0f, 1f - mSelectionRatio);
        final float visibility = Math.min(selectionVisibility,
            Math.max(0f, mTabStatusFadeAlpha));
        final int alpha = Math.round(baseAlpha * visibility);
        if (alpha == 0 || mTabStatusRadius <= 0f) {
            return;
        }
        final float left = isRtl()
            ? bounds.right - mTabStatusInset - 2f * mTabStatusRadius
            : bounds.left + mTabStatusInset;
        final float centerX = left + mTabStatusRadius;
        final float centerY = bounds.centerY();
        mPaint.setColorFilter(mColorFilter);
        mPaint.setXfermode(null);
        mPaint.setColor((mTabStatusColor & 0x00FFFFFF) | (alpha << 24));
        if (mTabStatusRunning) {
            drawTabStatusSpinner(canvas, centerX, centerY);
        } else {
            mPaint.setStyle(Paint.Style.FILL);
            canvas.drawCircle(centerX, centerY, mTabStatusRadius, mPaint);
        }
    }

    /**
     * One frame of the running-command loading arc. The stroke is inset by half its width so the
     * outer edge stays inside the same radius as the finished dot.
     *
     * <p>The geometry follows Material's indeterminate circular progress: a 20-degree tail grows
     * by 250 degrees while it rotates, then the leading edge catches up. Four cycles fill the
     * 5.4-second loop.</p>
     */
    private void drawTabStatusSpinner(Canvas canvas, float centerX, float centerY) {
        final float stroke = Math.max(1f, mTabStatusRadius * TAB_STATUS_STROKE_SCALE);
        final float ringRadius = Math.max(0f, mTabStatusRadius - stroke / 2f);
        final float fraction = tabStatusAnimationFraction();
        final int playtime = Math.round(fraction * TAB_STATUS_SPIN_MS);
        final float baseDegrees = TAB_STATUS_ROTATION_DEGREES * fraction;
        float startDegrees = baseDegrees + TAB_STATUS_TAIL_OFFSET_DEGREES;
        float endDegrees = baseDegrees;
        for (int cycle = 0; cycle < TAB_STATUS_CYCLES; cycle++) {
            final float expand = mTabStatusInterpolator.getInterpolation(
                (playtime - TAB_STATUS_EXPAND_DELAY_MS[cycle])
                    / (float) TAB_STATUS_SEGMENT_MS);
            endDegrees += expand * TAB_STATUS_GROWTH_DEGREES;
            final float collapse = mTabStatusInterpolator.getInterpolation(
                (playtime - TAB_STATUS_COLLAPSE_DELAY_MS[cycle])
                    / (float) TAB_STATUS_SEGMENT_MS);
            startDegrees += collapse * TAB_STATUS_GROWTH_DEGREES;
        }
        final float sweepDegrees = Math.max(0f, endDegrees - startDegrees);
        mPaint.setStyle(Paint.Style.STROKE);
        mPaint.setStrokeWidth(stroke);
        mPaint.setStrokeCap(Paint.Cap.ROUND);
        canvas.drawArc(centerX - ringRadius, centerY - ringRadius,
            centerX + ringRadius, centerY + ringRadius,
            startDegrees - 90f, sweepDegrees, false, mPaint);
        mPaint.setStrokeCap(Paint.Cap.BUTT);
    }

    private void drawStroke(Canvas canvas, Rect bounds, float radius) {
        final int alpha = (Color.alpha(mStrokeColor) * mAlpha + 127) / 255;
        if (mStrokeWidth <= 0 || alpha == 0) {
            return;
        }
        mPaint.setStyle(Paint.Style.STROKE);
        mPaint.setStrokeWidth(mStrokeWidth);
        mPaint.setColorFilter(mColorFilter);
        mPaint.setColor((mStrokeColor & 0x00FFFFFF) | (alpha << 24));
        final float inset = mStrokeWidth / 2f;
        canvas.drawRoundRect(bounds.left + inset, bounds.top + inset,
            bounds.right - inset, bounds.bottom - inset,
            Math.max(0f, radius - inset), Math.max(0f, radius - inset), mPaint);
    }

    @Override
    protected void onAlphaChanged() {
        refreshTabStatusAnimation();
    }

    @Override
    public void setColorFilter(@Nullable ColorFilter colorFilter) {
        if (mColorFilter == colorFilter) {
            return;
        }
        mColorFilter = colorFilter;
        invalidateSelf();
    }
}
