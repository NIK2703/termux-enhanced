package com.termux.app.terminal.shared;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Rect;

import androidx.annotation.NonNull;

/**
 * Shared base for the tab and window progress drawables.
 *
 * <p>Both paint a base colour first and skip drawing when their bounds are empty. The base colour
 * setter is shared as well: an unchanged colour must not invalidate the host view's display list,
 * so the setter guards before invalidating.</p>
 */
public abstract class BaseColorDrawable extends BaseAlphaDrawable {

    protected int mBaseColor = Color.TRANSPARENT;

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

    @Override
    public final void draw(@NonNull Canvas canvas) {
        final Rect bounds = getBounds();
        if (bounds.isEmpty()) {
            return;
        }
        drawWithBounds(canvas, bounds);
    }

    /** Draws the drawable into non-empty {@code bounds}. */
    protected abstract void drawWithBounds(@NonNull Canvas canvas, @NonNull Rect bounds);
}
