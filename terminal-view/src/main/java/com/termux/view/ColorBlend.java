package com.termux.view;

import android.graphics.Color;

/** Shared RGB-channel interpolation used by view and app drawables. */
public final class ColorBlend {

    private ColorBlend() {}

    /** Interpolate the RGB channels from {@code from} to {@code to}; alpha is not included. */
    public static int blend(int from, int to, float t) {
        final int r = Math.round(Color.red(from) + (Color.red(to) - Color.red(from)) * t);
        final int g = Math.round(Color.green(from) + (Color.green(to) - Color.green(from)) * t);
        final int b = Math.round(Color.blue(from) + (Color.blue(to) - Color.blue(from)) * t);
        return (r << 16) | (g << 8) | b;
    }

    /** Average the RGB channels of two colours; alpha is not included. */
    public static int averageRgb(int first, int second) {
        final int r = (Color.red(first) + Color.red(second)) / 2;
        final int g = (Color.green(first) + Color.green(second)) / 2;
        final int b = (Color.blue(first) + Color.blue(second)) / 2;
        return (r << 16) | (g << 8) | b;
    }

    /**
     * Composite {@code overlay} at {@code alpha} (0..255) over {@code base}, ignoring the
     * overlay's own alpha channel. The result is opaque.
     */
    public static int composite(int base, int overlay, int alpha) {
        final int inv = 255 - alpha;
        final int r = (Color.red(base) * inv + Color.red(overlay) * alpha) / 255;
        final int g = (Color.green(base) * inv + Color.green(overlay) * alpha) / 255;
        final int b = (Color.blue(base) * inv + Color.blue(overlay) * alpha) / 255;
        return Color.rgb(r, g, b);
    }
}
