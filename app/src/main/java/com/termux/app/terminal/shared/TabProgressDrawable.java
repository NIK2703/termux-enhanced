package com.termux.app.terminal.shared;

import android.animation.ValueAnimator;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.view.View;
import android.view.animation.LinearInterpolator;
import android.view.animation.PathInterpolator;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.terminal.TerminalSession;
import com.termux.view.ProgressTransition;

/**
 * Rounded tab background that can carry an OSC 9;4 progress fill in the same layer.
 *
 * <p>The unfilled area is the tab's normal translucent fill. The filled slice is the status-bar
 * band transplanted into the tab: the progress ink is averaged 50/50 with the window background
 * and painted at that background's alpha, so the colour and transparency match the real status
 * bar. The two slices are composed inside one isolated layer; the fill replaces the tab tint
 * underneath instead of stacking on top of it, and the stroke is painted afterwards.</p>
 */
public final class TabProgressDrawable extends Drawable {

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
    private static final long COMMAND_STATUS_SPIN_MS = 5400L;
    private static final int COMMAND_STATUS_CYCLES = 4;
    private static final int COMMAND_STATUS_SEGMENT_MS = 667;
    private static final float COMMAND_STATUS_ROTATION_DEGREES = 1520f;
    private static final float COMMAND_STATUS_TAIL_OFFSET_DEGREES = -20f;
    private static final float COMMAND_STATUS_GROWTH_DEGREES = 250f;
    private static final int[] COMMAND_STATUS_EXPAND_DELAY_MS = {0, 1350, 2700, 4050};
    private static final int[] COMMAND_STATUS_COLLAPSE_DELAY_MS = {667, 2017, 3367, 4717};
    /** Stroke width relative to the spinner radius, keeping the ink inside its 12dp slot. */
    private static final float COMMAND_STATUS_STROKE_SCALE = 0.34f;

    private final Paint mPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path mClip = new Path();

    private int mBaseColor = Color.TRANSPARENT;
    private int mStrokeWidth;
    private int mStrokeColor = Color.TRANSPARENT;
    private float mCornerRadius;

    private int mProgressState = TerminalSession.GHOSTTY_PROGRESS_STATE_NONE;
    private int mProgressValue = -1;
    private int mProgressColor;
    /** Status-bar surface colour: the fill's RGB is averaged with it and its alpha is used. */
    private int mProgressBaseColor = Color.TRANSPARENT;
    private final ProgressTransition mTransition = new ProgressTransition(this::invalidateSelf);
    /** 0 = idle tab, 1 = selected tab. Used only to keep selection visible over the fill. */
    private float mSelectionRatio;

    private int mCommandStatusColor = Color.TRANSPARENT;
    private float mCommandStatusInset;
    private float mCommandStatusRadius;
    private boolean mCommandStatusRunning;
    private float mCommandStatusAnimationFraction;
    private final PathInterpolator mCommandStatusInterpolator =
        new PathInterpolator(0.4f, 0f, 0.2f, 1f);
    @Nullable
    private ValueAnimator mCommandStatusAnimator;

    private int mAlpha = 255;
    @Nullable
    private ColorFilter mColorFilter;

    public TabProgressDrawable() {
    }

    public void setBaseColor(int color) {
        if (mBaseColor == color) {
            return;
        }
        mBaseColor = color;
        invalidateSelf();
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
     * @param color            palette progress ink; its RGB is averaged with the status-bar base
     * @param progressBaseColor window/terminal background including the transparency alpha. The
     *                          fill uses this alpha so it matches the status-bar band exactly,
     *                          while the unfilled part keeps the tab's own translucent fill.
     */
    public void setProgress(int state, int value, int color, int progressBaseColor) {
        if (mProgressState == state && mProgressValue == value && mProgressColor == color
            && mProgressBaseColor == progressBaseColor) {
            return;
        }
        mProgressState = state;
        mProgressValue = value;
        mProgressColor = color;
        mProgressBaseColor = progressBaseColor;
        mTransition.setTarget(state, value, color,
            state != TerminalSession.GHOSTTY_PROGRESS_STATE_NONE);
        invalidateSelf();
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
        updateCommandStatusAnimation();
        invalidateSelf();
    }

    @Override
    public boolean setVisible(boolean visible, boolean restart) {
        final boolean changed = super.setVisible(visible, restart);
        updateCommandStatusAnimation();
        return changed;
    }

    /**
     * Spin only while the running ink can actually be seen. A selected tab already fades the
     * status to transparent, so its animator can stay parked until the tab is deselected.
     */
    private void updateCommandStatusAnimation() {
        final boolean shouldSpin = mCommandStatusRunning
            && Color.alpha(mCommandStatusColor) > 0
            && mCommandStatusRadius > 0f
            && mSelectionRatio < 0.999f
            && isVisible();
        if (!shouldSpin) {
            stopCommandStatusAnimation();
            return;
        }
        if (mCommandStatusAnimator != null) {
            return;
        }
        final ValueAnimator animator = ValueAnimator.ofFloat(0f, 1f);
        animator.setDuration(COMMAND_STATUS_SPIN_MS);
        animator.setRepeatCount(ValueAnimator.INFINITE);
        animator.setRepeatMode(ValueAnimator.RESTART);
        animator.setInterpolator(new LinearInterpolator());
        animator.addUpdateListener(animation -> {
            mCommandStatusAnimationFraction = (float) animation.getAnimatedValue();
            invalidateSelf();
        });
        mCommandStatusAnimator = animator;
        animator.start();
    }

    private void stopCommandStatusAnimation() {
        final ValueAnimator animator = mCommandStatusAnimator;
        mCommandStatusAnimator = null;
        if (animator != null) {
            animator.cancel();
        }
        mCommandStatusAnimationFraction = 0f;
    }

    /**
     * Draw the OSC 133 command-status ink at the tab's leading edge. A running command is a
     * rotating loading arc; a finished status is a smaller filled dot. Both fade out with the
     * selection tint, exactly like the close button on the other side, so a selected tab never
     * shows a finished status.
     *
     * @param color   palette ink for the current command status
     * @param inset   distance from the tab's leading edge to the ink's leading edge
     * @param radius  ink radius in pixels
     * @param running true for the animated loading arc, false for a finished dot
     */
    public void setCommandStatus(int color, float inset, float radius, boolean running) {
        final float clampedRadius = Math.max(0f, radius);
        final float clampedInset = Math.max(0f, inset);
        if (mCommandStatusColor == color
            && Float.compare(mCommandStatusInset, clampedInset) == 0
            && Float.compare(mCommandStatusRadius, clampedRadius) == 0
            && mCommandStatusRunning == running) {
            return;
        }
        mCommandStatusColor = color;
        mCommandStatusInset = clampedInset;
        mCommandStatusRadius = clampedRadius;
        mCommandStatusRunning = running;
        if (!running) {
            mCommandStatusAnimationFraction = 0f;
        }
        updateCommandStatusAnimation();
        invalidateSelf();
    }

    /** Backward-compatible entry point for a finished status dot. */
    public void setCommandStatus(int color, float inset, float radius) {
        setCommandStatus(color, inset, radius, false);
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
                progress.mProgressColor, progress.mProgressBaseColor);
            setSelectionRatio(progress.mSelectionRatio);
            setCommandStatus(progress.mCommandStatusColor, progress.mCommandStatusInset,
                progress.mCommandStatusRadius, progress.mCommandStatusRunning);
            mTransition.copyFrom(progress.mTransition);
        } else {
            setProgress(TerminalSession.GHOSTTY_PROGRESS_STATE_NONE, -1, 0, Color.TRANSPARENT);
            setSelectionRatio(0f);
            setCommandStatus(Color.TRANSPARENT, 0f, 0f, false);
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
        mProgressState = progress.mProgressState;
        mProgressValue = progress.mProgressValue;
        mProgressColor = progress.mProgressColor;
        mProgressBaseColor = progress.mProgressBaseColor;
        mSelectionRatio = progress.mSelectionRatio;
        mCommandStatusColor = progress.mCommandStatusColor;
        mCommandStatusInset = progress.mCommandStatusInset;
        mCommandStatusRadius = progress.mCommandStatusRadius;
        mCommandStatusRunning = progress.mCommandStatusRunning;
        updateCommandStatusAnimation();
        mTransition.copyFrom(progress.mTransition);
        invalidateSelf();
    }

    @Override
    public void draw(@NonNull Canvas canvas) {
        final Rect bounds = getBounds();
        if (bounds.isEmpty()) {
            return;
        }

        final float radius = effectiveRadius(bounds);
        final int baseAlpha = (Color.alpha(mBaseColor) * mAlpha + 127) / 255;
        final int progressAlpha = (Color.alpha(mProgressBaseColor) * mAlpha + 127) / 255;
        if (progressAlpha == 0) {
            drawBase(canvas, bounds, radius, baseAlpha);
            drawCommandStatus(canvas, bounds);
            drawStroke(canvas, bounds, radius);
            return;
        }

        final float visibility = mTransition.visibility();
        final float width = bounds.width();
        final float left = bounds.left + width * mTransition.startFraction();
        final float right = bounds.left + width * mTransition.endFraction();
        if (visibility <= 0f || right <= left) {
            drawBase(canvas, bounds, radius, baseAlpha);
            drawCommandStatus(canvas, bounds);
            drawStroke(canvas, bounds, radius);
            return;
        }

        // Keep the tab background and the status-bar fill in one isolated layer. Drawing the
        // filled slice with SRC replaces the tab tint underneath, so a translucent status-bar
        // fill does not stack alpha on top of it; the layer keeps SRC away from the parent view.
        final int layer = canvas.saveLayer(
            bounds.left, bounds.top, bounds.right, bounds.bottom, null);
        drawBase(canvas, bounds, radius, baseAlpha);

        mClip.reset();
        mClip.addRoundRect(bounds.left, bounds.top, bounds.right, bounds.bottom,
            radius, radius, Path.Direction.CW);
        final int clipSave = canvas.save();
        canvas.clipPath(mClip);
        canvas.clipRect(left, bounds.top, right, bounds.bottom);
        mPaint.setStyle(Paint.Style.FILL);
        mPaint.setColorFilter(mColorFilter);
        mPaint.setXfermode(SRC_XFERMODE);
        // At the start of a fade the slice is the tab's own fill; at the end it is the status
        // band. Interpolating both the colour and the alpha keeps the wallpaper contribution
        // stable instead of turning the slice translucent on the way out.
        final int fillAlpha = Math.round(baseAlpha + (progressAlpha - baseAlpha) * visibility);
        final int target = progressFillColor(mTransition.color(), mProgressBaseColor);
        final int fillColor = blendColor(mBaseColor, target, visibility);
        mPaint.setColor((fillColor & 0x00FFFFFF) | (fillAlpha << 24));
        canvas.drawRect(left, bounds.top, right, bounds.bottom, mPaint);

        // Re-apply part of the selected tint over the replaced slice. The tab's selected state is
        // otherwise indistinguishable from an idle tab exactly where the status fill wins.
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

        drawCommandStatus(canvas, bounds);
        drawStroke(canvas, bounds, radius);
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

    /** Draw the command-status ink after the fill layer but before the border. */
    private void drawCommandStatus(Canvas canvas, Rect bounds) {
        final int baseAlpha = (Color.alpha(mCommandStatusColor) * mAlpha + 127) / 255;
        final int alpha = Math.round(baseAlpha * Math.max(0f, 1f - mSelectionRatio));
        if (alpha == 0 || mCommandStatusRadius <= 0f) {
            return;
        }
        final float left = getLayoutDirection() == View.LAYOUT_DIRECTION_RTL
            ? bounds.right - mCommandStatusInset - 2f * mCommandStatusRadius
            : bounds.left + mCommandStatusInset;
        final float centerX = left + mCommandStatusRadius;
        final float centerY = bounds.centerY();
        mPaint.setColorFilter(mColorFilter);
        mPaint.setXfermode(null);
        mPaint.setColor((mCommandStatusColor & 0x00FFFFFF) | (alpha << 24));
        if (mCommandStatusRunning) {
            drawCommandStatusSpinner(canvas, centerX, centerY);
        } else {
            mPaint.setStyle(Paint.Style.FILL);
            canvas.drawCircle(centerX, centerY, mCommandStatusRadius, mPaint);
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
    private void drawCommandStatusSpinner(Canvas canvas, float centerX, float centerY) {
        final float stroke = Math.max(1f, mCommandStatusRadius * COMMAND_STATUS_STROKE_SCALE);
        final float ringRadius = Math.max(0f, mCommandStatusRadius - stroke / 2f);
        final int playtime = Math.round(mCommandStatusAnimationFraction * COMMAND_STATUS_SPIN_MS);
        final float baseDegrees =
            COMMAND_STATUS_ROTATION_DEGREES * mCommandStatusAnimationFraction;
        float startDegrees = baseDegrees + COMMAND_STATUS_TAIL_OFFSET_DEGREES;
        float endDegrees = baseDegrees;
        for (int cycle = 0; cycle < COMMAND_STATUS_CYCLES; cycle++) {
            final float expand = mCommandStatusInterpolator.getInterpolation(
                (playtime - COMMAND_STATUS_EXPAND_DELAY_MS[cycle])
                    / (float) COMMAND_STATUS_SEGMENT_MS);
            endDegrees += expand * COMMAND_STATUS_GROWTH_DEGREES;
            final float collapse = mCommandStatusInterpolator.getInterpolation(
                (playtime - COMMAND_STATUS_COLLAPSE_DELAY_MS[cycle])
                    / (float) COMMAND_STATUS_SEGMENT_MS);
            startDegrees += collapse * COMMAND_STATUS_GROWTH_DEGREES;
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

    /** Mute the progress ink by averaging it with the status-bar base, matching the status bar. */
    private static int progressFillColor(int color, int baseColor) {
        final int r = (Color.red(color) + Color.red(baseColor)) / 2;
        final int g = (Color.green(color) + Color.green(baseColor)) / 2;
        final int b = (Color.blue(color) + Color.blue(baseColor)) / 2;
        return (r << 16) | (g << 8) | b;
    }

    private static int blendColor(int from, int to, float t) {
        final int r = Math.round(Color.red(from) + (Color.red(to) - Color.red(from)) * t);
        final int g = Math.round(Color.green(from) + (Color.green(to) - Color.green(from)) * t);
        final int b = Math.round(Color.blue(from) + (Color.blue(to) - Color.blue(from)) * t);
        return (r << 16) | (g << 8) | b;
    }

    @Override
    public void setAlpha(int alpha) {
        final int clamped = Math.max(0, Math.min(255, alpha));
        if (mAlpha == clamped) {
            return;
        }
        mAlpha = clamped;
        updateCommandStatusAnimation();
        invalidateSelf();
    }

    @Override
    public void setColorFilter(@Nullable ColorFilter colorFilter) {
        if (mColorFilter == colorFilter) {
            return;
        }
        mColorFilter = colorFilter;
        invalidateSelf();
    }

    @Override
    public int getOpacity() {
        return PixelFormat.TRANSLUCENT;
    }
}
