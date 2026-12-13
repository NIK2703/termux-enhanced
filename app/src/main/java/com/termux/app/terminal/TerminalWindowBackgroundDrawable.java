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

    private int mProgressState = TerminalSession.GHOSTTY_PROGRESS_STATE_NONE;
    private int mProgressValue = -1;
    private int mProgressColor;
    private int mNextProgressState = TerminalSession.GHOSTTY_PROGRESS_STATE_NONE;
    private int mNextProgressValue = -1;
    private int mNextProgressColor;
    private float mProgressOffset;
    private int mStatusBarHeight;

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
     * @param color           RGB of the fill; its alpha is taken from the base colour so the
     *                        visible transparency stays uniform across the bar.
     * @param statusBarHeight height of the visible status bar in pixels, or zero when the status
     *                        bar is hidden and the terminal should keep its own strip.
     */
    public void setStatusBarProgress(int state, int value, int color, int statusBarHeight) {
        setStatusBarProgressPair(state, value, color,
            TerminalSession.GHOSTTY_PROGRESS_STATE_NONE, -1, 0, 0f, statusBarHeight);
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
        if (mProgressState == leftState && mProgressValue == leftValue
            && mProgressColor == leftColor
            && mNextProgressState == rightState && mNextProgressValue == rightValue
            && mNextProgressColor == rightColor
            && Float.compare(mProgressOffset, clampedOffset) == 0
            && mStatusBarHeight == statusBarHeight) {
            return;
        }
        mProgressState = leftState;
        mProgressValue = leftValue;
        mProgressColor = leftColor;
        mNextProgressState = rightState;
        mNextProgressValue = rightValue;
        mNextProgressColor = rightColor;
        mProgressOffset = clampedOffset;
        mStatusBarHeight = statusBarHeight;
        invalidateSelf();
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

        if (mStatusBarHeight <= 0
            || (mProgressState == TerminalSession.GHOSTTY_PROGRESS_STATE_NONE
                && mNextProgressState == TerminalSession.GHOSTTY_PROGRESS_STATE_NONE)) {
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
            drawProgressPage(canvas, bounds, mProgressState, mProgressValue, mProgressColor,
                -mProgressOffset * width, top, bottom, width);
            drawProgressPage(canvas, bounds, mNextProgressState, mNextProgressValue,
                mNextProgressColor, (1f - mProgressOffset) * width, top, bottom, width);
        } else {
            drawProgressPage(canvas, bounds, mProgressState, mProgressValue, mProgressColor,
                0f, top, bottom, width);
        }
        canvas.restoreToCount(save);
    }

    /**
     * Draw one page's fill at a horizontal offset from the window's left edge. The status bar has
     * no separate track: the base colour is the unfilled band, so only the filled part is painted.
     */
    private void drawProgressPage(Canvas canvas, Rect bounds, int state, int value, int color,
                                  float dx, float top, float bottom, float width) {
        if (state == TerminalSession.GHOSTTY_PROGRESS_STATE_NONE) {
            return;
        }
        float left = bounds.left + dx;
        final float right;
        if (state == TerminalSession.GHOSTTY_PROGRESS_STATE_INDETERMINATE || value < 0) {
            left += width * 0.15f;
            right = bounds.left + dx + width * 0.85f;
        } else {
            right = bounds.left + dx + width * Math.min(100, value) / 100f;
        }
        if (right <= left) {
            return;
        }

        // Same alpha as the base: the fill replaces the base colour in this band, so the
        // wallpaper still shows through at exactly the same rate as in the unfilled band.
        final int alpha = Color.alpha(mBaseColor);
        mPaint.setColor((progressFillColor(color) & 0x00FFFFFF) | (alpha << 24));
        canvas.drawRect(left, top, right, bottom, mPaint);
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
