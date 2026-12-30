package com.termux.view;

import android.graphics.Typeface;

import androidx.annotation.Nullable;

/**
 * Dual-unit font metrics for the terminal glyph grid.
 *
 * <p>The pixel fields are authoritative for rasterisation and for the pty. The dp accessors are
 * the app-facing contract: a preference, a controller or a preview request carries dp, while the
 * renderer still needs the exact integer ppem, integer row pitch and float advance that keep the
 * existing glyph grid crisp. Keeping both representations in one value makes the conversion
 * explicit and prevents a bare {@code float} from silently changing units.</p>
 *
 * <p>{@link #fromDp(int, float, Typeface)} is the single dp-to-px conversion for full-screen
 * metrics. Preview code may use {@link #fromPx(int, Typeface)} because a bitmap is a pixel
 * surface by definition.</p>
 */
final class TerminalMetrics {

    /** The user-facing font size, or {@code 0} for a legacy pixel renderer. */
    final int textSizeDp;
    /** Density paired with {@link #textSizeDp}, or {@code 0} for a legacy pixel renderer. */
    final float density;
    /** Integer ppem used by {@link android.graphics.Paint}. */
    final int textSizePx;
    /** Natural advance of one monospace cell at {@link #textSizePx}. */
    final float fontWidthPx;
    /** Whole-pixel row pitch reported to the pty and used by the renderer. */
    final int lineSpacingPx;
    /** {@link #lineSpacingPx} plus the ceiled font ascent. */
    final int lineSpacingAndAscentPx;

    private TerminalMetrics(int textSizeDp, float density, int textSizePx,
                            float fontWidthPx, int lineSpacingPx,
                            int lineSpacingAndAscentPx) {
        this.textSizeDp = textSizeDp;
        this.density = density;
        this.textSizePx = textSizePx;
        this.fontWidthPx = fontWidthPx;
        this.lineSpacingPx = lineSpacingPx;
        this.lineSpacingAndAscentPx = lineSpacingAndAscentPx;
    }

    /**
     * Measure a dp font size at the current density.
     *
     * <p>The dp value is rounded to a whole pixel before {@link android.graphics.Paint} sees it.
     * That is deliberate: fractional ppem changes hinting and can change the number of columns
     * that fit in the same view.</p>
     */
    @Nullable
    static TerminalMetrics fromDp(int textSizeDp, float density, Typeface typeface) {
        return fromPx(TerminalRenderMetrics.pxFromDp(textSizeDp, density),
                textSizeDp, density, typeface);
    }

    /** Measure a legacy pixel font size. */
    @Nullable
    static TerminalMetrics fromPx(int textSizePx, Typeface typeface) {
        return fromPx(textSizePx, 0, 0f, typeface);
    }

    @Nullable
    private static TerminalMetrics fromPx(int textSizePx, int textSizeDp, float density,
                                          Typeface typeface) {
        final TerminalRenderMetrics.Metrics measured = TerminalRenderMetrics.metrics(textSizePx, typeface);
        if (measured == null) {
            return null;
        }
        return new TerminalMetrics(textSizeDp, density, textSizePx,
                measured.fontWidth, measured.lineSpacing, measured.lineSpacingAndAscent);
    }

    /**
     * Package-private seam for callers that already measured the font, and for host-side tests
     * that cannot construct an Android {@link android.graphics.Paint}.
     */
    static TerminalMetrics fromRaw(int textSizeDp, float density, int textSizePx,
                                   float fontWidthPx, int lineSpacingPx,
                                   int lineSpacingAndAscentPx) {
        return new TerminalMetrics(textSizeDp, density, textSizePx,
                fontWidthPx, lineSpacingPx, lineSpacingAndAscentPx);
    }

    /** True when this value came from a dp preference rather than the legacy px API. */
    boolean isDp() {
        return textSizeDp > 0;
    }

    /** Integer cell width used by the pty, matching the historical truncation. */
    int cellWidthPx() {
        return (int) fontWidthPx;
    }

    /** Font advance in dp. Falls back to the pixel value for legacy px renderers. */
    float fontWidthDp() {
        return density > 0f && FiniteMath.isFinite(density) ? fontWidthPx / density : fontWidthPx;
    }

    /** Row pitch in dp. Falls back to the pixel value for legacy px renderers. */
    float lineSpacingDp() {
        return density > 0f && FiniteMath.isFinite(density)
                ? lineSpacingPx / density : lineSpacingPx;
    }

    /** Ceiled ascent in pixels (negative for fonts whose ascent points above the baseline). */
    int ascentPx() {
        return lineSpacingAndAscentPx - lineSpacingPx;
    }

    /** Ceiled ascent in dp. Falls back to the pixel value for legacy px renderers. */
    float ascentDp() {
        return density > 0f && FiniteMath.isFinite(density)
                ? ascentPx() / density : ascentPx();
    }
}
