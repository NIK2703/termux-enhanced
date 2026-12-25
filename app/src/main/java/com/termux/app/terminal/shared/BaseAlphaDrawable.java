package com.termux.app.terminal.shared;

import android.graphics.ColorFilter;
import android.graphics.PixelFormat;
import android.graphics.drawable.Drawable;

import androidx.annotation.Nullable;

/**
 * Shared base for drawables whose alpha is a plain clamped 0..255 channel.
 *
 * <p>The setter skips invalidation for an unchanged alpha and lets subclasses hook
 * {@link #onAlphaChanged()} for extra work. Colour filters are ignored by default and the opacity
 * is translucent unless a subclass reports otherwise.</p>
 */
public abstract class BaseAlphaDrawable extends Drawable {

    protected int mAlpha = 255;

    @Override
    public void setAlpha(int alpha) {
        final int clamped = Math.max(0, Math.min(255, alpha));
        if (mAlpha == clamped) {
            return;
        }
        mAlpha = clamped;
        onAlphaChanged();
    }

    /** Called after the alpha value actually changed. */
    protected void onAlphaChanged() {
        invalidateSelf();
    }

    @Override
    public int getAlpha() {
        return mAlpha;
    }

    @Override
    public void setColorFilter(@Nullable ColorFilter colorFilter) {
        // No colour filter is used by default.
    }

    @Override
    public int getOpacity() {
        return PixelFormat.TRANSLUCENT;
    }
}
