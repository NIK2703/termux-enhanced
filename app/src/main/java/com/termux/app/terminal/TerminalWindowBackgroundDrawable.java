package com.termux.app.terminal;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.terminal.TerminalSession;
import com.termux.view.ProgressTransition;

/**
 * The activity window surface, with the OSC 9;4 progress bar painted into the visible status-bar
 * band instead of as a separate strip under it.
 *
 * <p>The drawable is the decor background itself, so it is not an overlay: the unfilled band is
 * exactly the base window colour, and the filled band <em>replaces</em> the base colour in the
 * same layer. Both are drawn with {@link PorterDuff.Mode#SRC} and use the base colour's alpha.
 * That keeps the wallpaper contribution identical across the whole bar when terminal background
 * transparency is enabled — the fill does not stack a second translucent layer on top of the
 * status bar and does not change the effective alpha in the filled part.</p>
 *
 * <p>When the status bar is not visible (fullscreen in the current orientation), the activity
 * passes a zero height and the terminal keeps its own top-edge strip.</p>
 */
public final class TerminalWindowBackgroundDrawable extends Drawable {

    private static final PorterDuffXfermode SRC_XFERMODE =
        new PorterDuffXfermode(PorterDuff.Mode.SRC);

    private final Paint mPaint = new Paint();

    private int mBaseColor;

    private ProgressTransition mProgress = new ProgressTransition(this::invalidateSelf);
    private ProgressTransition mNextProgress = new ProgressTransition(this::invalidateSelf);
    private float mProgressOffset;
    private int mStatusBarHeight;

    /**
     * Whether the last update was a pager scroll pair. On the first pair frame each slot is
     * snapped to its own page: the hidden slot is normally kept on the active page's state for a
     * backward swipe, and fading that clone into a different page is the old progress flashing on
     * the page being swiped to.
     */
    private boolean mProgressPairActive;
    private int mPairLeftState = TerminalSession.GHOSTTY_PROGRESS_STATE_NONE;
    private int mPairLeftValue = -1;
    private int mPairLeftColor;
    private int mPairRightState = TerminalSession.GHOSTTY_PROGRESS_STATE_NONE;
    private int mPairRightValue = -1;
    private int mPairRightColor;

    public TerminalWindowBackgroundDrawable(int baseColor) {
        mBaseColor = baseColor;
        mPaint.setAntiAlias(false);
        mPaint.setStyle(Paint.Style.FILL);
        mPaint.setXfermode(SRC_XFERMODE);
    }

    public void setBaseColor(int color) {
        if (mBaseColor == color) {
            return;
        }
        mBaseColor = color;
        invalidateSelf();
    }

    public int getBaseColor() {
        return mBaseColor;
    }

    /**
     * @param state           one of the {@code TerminalSession.GHOSTTY_PROGRESS_STATE_*} values.
     * @param value           percent for a determinate state, negative for indeterminate.
     * @param color           RGB of the progress ink; it is averaged with the base colour and
     *                        keeps the base's alpha so the visible transparency stays uniform.
     * @param statusBarHeight height of the visible status bar in pixels, or zero when the status
     *                        bar is hidden and the terminal should keep its own strip.
     */
    public void setStatusBarProgress(int state, int value, int color, int statusBarHeight) {
        // The pair's right slot is the page at x=0 once a swipe has settled past the midpoint.
        // Promote it so the resting band never cross-fades from the page that just left.
        setStatusBarProgress(state, value, color, statusBarHeight,
            mProgressOffset > 0.5f, ProgressTransition.DURATION_MS);
    }

    /**
     * Set the resting band with an explicit fade duration. The overview uses this to cover
     * exactly one half of its 300 ms flight instead of the normal progress transition.
     */
    public void setStatusBarProgress(int state, int value, int color, int statusBarHeight,
                                     long durationMs) {
        setStatusBarProgress(state, value, color, statusBarHeight,
            mProgressOffset > 0.5f, durationMs);
    }

    /**
     * Set the resting band, choosing the slot that visually owns the settled page.
     *
     * <p>When the pager reports the right page as current, the right slot has been animating
     * that page for the whole swipe, even if the final offset did not cross the midpoint.</p>
     */
    public void setStatusBarProgress(int state, int value, int color, int statusBarHeight,
                                     boolean promoteNext) {
        setStatusBarProgress(state, value, color, statusBarHeight, promoteNext,
            ProgressTransition.DURATION_MS);
    }

    public void setStatusBarProgress(int state, int value, int color, int statusBarHeight,
                                     boolean promoteNext, long durationMs) {
        if (promoteNext) {
            final ProgressTransition previous = mProgress;
            mProgress = mNextProgress;
            mNextProgress = previous;
        }
        final boolean surfaceChanged = promoteNext || mProgressOffset != 0f
            || mStatusBarHeight != statusBarHeight;
        mProgressOffset = 0f;
        mStatusBarHeight = statusBarHeight;
        mProgressPairActive = false;

        mProgress.setTarget(state, value, color,
            state != TerminalSession.GHOSTTY_PROGRESS_STATE_NONE, durationMs);
        // Keep the hidden right slot on the same state as the active page. At rest only the left
        // slot is drawn, but the first frame of a backward swipe exposes the right slot at x=0;
        // without this copy it would have to fade in from NONE.
        mNextProgress.setTarget(state, value, color,
            state != TerminalSession.GHOSTTY_PROGRESS_STATE_NONE, durationMs);
        if (surfaceChanged) {
            invalidateSelf();
        }
    }

    /**
     * Replace both slots with a settled page's state without animating from the previous page.
     * Used for an instant page change where no pager scroll pair exists, so the old progress must
     * not fade out on top of the incoming page.
     */
    public void setStatusBarProgressImmediate(int state, int value, int color,
                                              int statusBarHeight) {
        mProgressOffset = 0f;
        mStatusBarHeight = statusBarHeight;
        mProgressPairActive = false;
        final boolean visible = state != TerminalSession.GHOSTTY_PROGRESS_STATE_NONE;
        mProgress.snapTo(state, value, color, visible);
        mNextProgress.snapTo(state, value, color, visible);
        invalidateSelf();
    }

    /**
     * Set two adjacent pages' progress for a pager swipe.
     *
     * <p>{@code left} is the page at the pager's left edge and {@code right} is the page entering
     * from the right. {@code offset} is ViewPager2's position offset, so the left page moves out
     * by {@code offset * width} and the right page moves in by the same amount. The status bar
     * therefore scrolls with the terminals instead of snapping to the landing session. At offset
     * zero only the left page is drawn.</p>
     */
    public void setStatusBarProgressPair(int leftState, int leftValue, int leftColor,
                                         int rightState, int rightValue, int rightColor,
                                         float offset, int statusBarHeight) {
        final float clampedOffset = Math.max(0f, Math.min(1f, offset));
        final boolean surfaceChanged = Float.compare(mProgressOffset, clampedOffset) != 0
            || mStatusBarHeight != statusBarHeight;
        final boolean firstPairFrame = !mProgressPairActive;
        final boolean pairChanged = firstPairFrame
            || mPairLeftState != leftState || mPairLeftValue != leftValue
            || mPairLeftColor != leftColor
            || mPairRightState != rightState || mPairRightValue != rightValue
            || mPairRightColor != rightColor;
        mProgressOffset = clampedOffset;
        mStatusBarHeight = statusBarHeight;
        mProgressPairActive = true;
        mPairLeftState = leftState;
        mPairLeftValue = leftValue;
        mPairLeftColor = leftColor;
        mPairRightState = rightState;
        mPairRightValue = rightValue;
        mPairRightColor = rightColor;

        final boolean leftVisible =
            leftState != TerminalSession.GHOSTTY_PROGRESS_STATE_NONE;
        final boolean rightVisible =
            rightState != TerminalSession.GHOSTTY_PROGRESS_STATE_NONE;
        if (firstPairFrame && clampedOffset < 0.5f) {
            // Forward swipe: the left slot is the page still on screen, so keep its transition.
            // The hidden right slot was holding the left page's state; snap it to the page that
            // is about to enter instead of fading the previous progress onto it.
            mProgress.setTarget(leftState, leftValue, leftColor, leftVisible);
            mNextProgress.snapTo(rightState, rightValue, rightColor, rightVisible);
        } else if (firstPairFrame && clampedOffset > 0.5f) {
            // Backward swipe: the right slot is the page still on screen.
            mProgress.snapTo(leftState, leftValue, leftColor, leftVisible);
            mNextProgress.setTarget(rightState, rightValue, rightColor, rightVisible);
        } else if (pairChanged) {
            // A new pair at the midpoint, or the pair's pages changed during the gesture.
            mProgress.snapTo(leftState, leftValue, leftColor, leftVisible);
            mNextProgress.snapTo(rightState, rightValue, rightColor, rightVisible);
        } else {
            mProgress.setTarget(leftState, leftValue, leftColor, leftVisible);
            mNextProgress.setTarget(rightState, rightValue, rightColor, rightVisible);
        }
        if (surfaceChanged) {
            invalidateSelf();
        }
    }

    @Override
    public void draw(@NonNull Canvas canvas) {
        final Rect bounds = getBounds();
        if (bounds.isEmpty()) {
            return;
        }

        // SRC replaces the surface instead of compositing onto it. The decor background is the
        // first layer of the window, and the terminal renderer uses SRC for its own base fill for
        // the same reason: a translucent colour drawn with SRC_OVER would accumulate alpha.
        mPaint.setColor(mBaseColor);
        canvas.drawRect(bounds, mPaint);

        if (mStatusBarHeight <= 0) {
            return;
        }
        final float top = bounds.top;
        final float bottom = Math.min(bounds.bottom, bounds.top + mStatusBarHeight);
        if (bottom <= top) {
            return;
        }

        final float width = bounds.width();
        final int save = canvas.save();
        canvas.clipRect(bounds.left, top, bounds.right, bottom);
        if (mProgressOffset > 0f) {
            drawProgressPage(canvas, bounds, mProgress, -mProgressOffset * width,
                top, bottom, width);
            drawProgressPage(canvas, bounds, mNextProgress, (1f - mProgressOffset) * width,
                top, bottom, width);
        } else {
            drawProgressPage(canvas, bounds, mProgress, 0f, top, bottom, width);
        }
        canvas.restoreToCount(save);
    }

    /**
     * Draw one page's fill at a horizontal offset from the window's left edge. The status bar has
     * no separate track: the base colour is the unfilled band, so only the filled part is painted.
     * During a fade the fill blends toward the base colour at the base's alpha, which keeps the
     * wallpaper contribution stable instead of making the band translucent.
     */
    private void drawProgressPage(Canvas canvas, Rect bounds, ProgressTransition progress,
                                  float dx, float top, float bottom, float width) {
        final float visibility = progress.visibility();
        if (visibility <= 0f) {
            return;
        }
        final float left = bounds.left + dx + width * progress.startFraction();
        final float right = bounds.left + dx + width * progress.endFraction();
        if (right <= left) {
            return;
        }

        // Same alpha as the base: the fill replaces the base colour in this band, so the
        // wallpaper still shows through at exactly the same rate as in the unfilled band.
        final int alpha = Color.alpha(mBaseColor);
        final int target = progressFillColor(progress.color());
        final int color = blendColor(mBaseColor, target, visibility);
        mPaint.setColor((color & 0x00FFFFFF) | (alpha << 24));
        canvas.drawRect(left, top, right, bottom, mPaint);
    }

    private static int blendColor(int from, int to, float t) {
        final int r = Math.round(Color.red(from) + (Color.red(to) - Color.red(from)) * t);
        final int g = Math.round(Color.green(from) + (Color.green(to) - Color.green(from)) * t);
        final int b = Math.round(Color.blue(from) + (Color.blue(to) - Color.blue(from)) * t);
        return (r << 16) | (g << 8) | b;
    }

    /**
     * Mute the progress ink by averaging it with the terminal background.
     *
     * <p>The status bar is window chrome, not part of the terminal grid. A fully saturated
     * foreground, error red or pause grey reads there as a concentrated block, especially at
     * full bar height. A 50/50 RGB mix keeps the state recognisable while staying in the
     * terminal's own colour family. Alpha is handled by the caller so the fill keeps exactly
     * the same wallpaper transparency as the unfilled band.</p>
     */
    private int progressFillColor(int color) {
        final int r = (Color.red(color) + Color.red(mBaseColor)) / 2;
        final int g = (Color.green(color) + Color.green(mBaseColor)) / 2;
        final int b = (Color.blue(color) + Color.blue(mBaseColor)) / 2;
        return 0xFF000000 | (r << 16) | (g << 8) | b;
    }

    @Override
    public void setAlpha(int alpha) {
        // The window surface alpha is carried by the base colour; the activity animates it
        // through setBaseColor() so both the base and the fill stay in step.
    }

    @Override
    public void setColorFilter(@Nullable ColorFilter colorFilter) {
        // No colour filter is used for the window surface.
    }

    @Override
    public int getOpacity() {
        return PixelFormat.TRANSLUCENT;
    }
}
