package com.termux.view;

import android.graphics.Paint;
import android.graphics.Typeface;

import androidx.annotation.Nullable;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Renderer-independent font metrics and drawing math shared by the Canvas scene replayer,
 * overlays, preview and layout code.
 *
 * <p>These helpers used to live on the legacy Java renderer. They depend only on font
 * measurements and geometry, so the native scene pipeline can keep using them after the legacy
 * renderer is removed.</p>
 */
final class TerminalRenderMetrics {

    /** Vertical glyph-overflow envelope, in rows, used to expand damage and clips. */
    static final int GLYPH_OVERFLOW_ROWS = 1;

    static final float MAX_MISMATCH_SCALE = 8f;
    static final float MIN_MISMATCH_SCALE = 0.125f;

    /**
     * The three full-screen measurements every renderer needs before it can lay out a grid.
     */
    static final class Metrics {
        final float fontWidth;
        final int lineSpacing;
        final int lineSpacingAndAscent;

        Metrics(float fontWidth, int lineSpacing, int lineSpacingAndAscent) {
            this.fontWidth = fontWidth;
            this.lineSpacing = lineSpacing;
            this.lineSpacingAndAscent = lineSpacingAndAscent;
        }

        int ascent() {
            return lineSpacingAndAscent - lineSpacing;
        }
    }

    private static final class RenderKey {
        final Typeface typeface;
        final int textSize;

        RenderKey(Typeface typeface, int textSize) {
            this.typeface = typeface;
            this.textSize = textSize;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof RenderKey)) {
                return false;
            }
            RenderKey r = (RenderKey) o;
            return textSize == r.textSize && typeface == r.typeface;
        }

        @Override
        public int hashCode() {
            return 31 * textSize + (typeface == null ? 0 : System.identityHashCode(typeface));
        }
    }

    private static final LinkedHashMap<RenderKey, Metrics> METRICS_CACHE =
        new LinkedHashMap<RenderKey, Metrics>(4, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<RenderKey, Metrics> eldest) {
                return size() > 4;
            }
        };

    private TerminalRenderMetrics() {
    }

    /**
     * Return the measurements for a full-screen font without constructing a renderer.
     */
    @Nullable
    static Metrics metrics(int textSize, Typeface typeface) {
        final RenderKey key = new RenderKey(typeface, textSize);
        final Metrics cached = cachedMetrics(key);
        if (cached != null) {
            return cached;
        }

        final Paint paint = new Paint();
        paint.setTypeface(typeface);
        paint.setAntiAlias(true);
        paint.setTextSize(textSize);
        return cacheMetrics(key, measureMetrics(paint));
    }

    @Nullable
    private static Metrics cachedMetrics(RenderKey key) {
        synchronized (METRICS_CACHE) {
            return METRICS_CACHE.get(key);
        }
    }

    private static Metrics cacheMetrics(RenderKey key, Metrics measured) {
        synchronized (METRICS_CACHE) {
            final Metrics cached = METRICS_CACHE.get(key);
            if (cached != null) {
                return cached;
            }
            METRICS_CACHE.put(key, measured);
        }
        return measured;
    }

    static Metrics measureMetrics(Paint paint) {
        final int lineSpacing = (int) Math.ceil(paint.getFontSpacing());
        final int ascent = (int) Math.ceil(paint.ascent());
        return new Metrics(paint.measureText("X"), lineSpacing, lineSpacing + ascent);
    }

    /** Convert a dp size to the integer pixel size used for glyph rasterisation. */
    static int pxFromDp(int textSizeDp, float density) {
        if (!(density > 0f) || !FiniteMath.isFinite(density)) {
            return Math.max(1, textSizeDp);
        }
        return Math.max(1, Math.round(textSizeDp * density));
    }

    static float textScaleXForCell(float cellWidth, float naturalAdvance) {
        if (!(cellWidth > 0f) || !(naturalAdvance > 0f)) {
            return 1f;
        }
        final float scale = cellWidth / naturalAdvance;
        return (scale > 0f && FiniteMath.isFinite(scale)) ? scale : 1f;
    }

    /** Letter spacing in ems that turns a natural advance into a visual cell width. */
    static float visualLetterSpacing(float cellWidth, float fontWidth, float textSizePx) {
        if (!(cellWidth > 0f) || !(fontWidth > 0f) || !(textSizePx > 0f)) {
            return 0f;
        }
        final float spacing = (cellWidth - fontWidth) / textSizePx;
        return FiniteMath.isFinite(spacing) ? spacing : 0f;
    }

    /** Baseline that centres the natural line box in a visual row. */
    static float visualBaseline(float rowTop, float rowHeight, float lineSpacing, float ascent) {
        return rowTop + (rowHeight - lineSpacing) * 0.5f - ascent;
    }

    static int clampBackgroundTransparencyPercent(int percent) {
        if (percent < 0) {
            return 0;
        }
        if (percent > 100) {
            return 100;
        }
        return percent;
    }

    static boolean fullWidthDamageWasClipped(boolean fullClip, boolean pendingFullWidthDamage,
                                             int clipLeft, int clipRight, int viewWidth) {
        return !fullClip && pendingFullWidthDamage
            && (clipLeft > 0 || clipRight < viewWidth);
    }

    static boolean isMismatchScaleUsable(int runWidthColumns, float mes) {
        if (runWidthColumns <= 0 || !(mes > 0f)) {
            return false;
        }
        return isScaleUsable(runWidthColumns / mes);
    }

    private static boolean isScaleUsable(float scale) {
        return scale <= MAX_MISMATCH_SCALE && scale >= MIN_MISMATCH_SCALE;
    }

    static float runTextScale(float fontWidth, int runWidthColumns, int runTextColumns,
                              float measuredWidth, float shapedWidth,
                              boolean fontWidthMismatch, boolean emojiCluster,
                              boolean cellFitted) {
        if (!(fontWidth > 0f)) {
            return 1f;
        }

        if (cellFitted || emojiCluster) {
            final float calibratedScale = calibratedTextScale(runTextColumns, fontWidth, shapedWidth, cellFitted);
            if (!Float.isNaN(calibratedScale)) {
                return calibratedScale;
            }
        }

        if (fontWidthMismatch && runWidthColumns > 0) {
            return mismatchTextScale(fontWidth, runWidthColumns, measuredWidth);
        }
        return 1f;
    }

    private static float calibratedTextScale(int runTextColumns, float fontWidth,
                                             float shapedWidth, boolean cellFitted) {
        if (runTextColumns <= 0) {
            return 1f;
        }
        final float expectedWidth = runTextColumns * fontWidth;
        final float scale = expectedWidth / shapedWidth;
        if (isScaleUsable(scale)) {
            return Math.abs(shapedWidth - expectedWidth) <= 0.01f ? 1f : scale;
        }
        return cellFitted ? 1f : Float.NaN;
    }

    private static float mismatchTextScale(float fontWidth, int runWidthColumns, float measuredWidth) {
        final float mesCells = measuredWidth / fontWidth;
        if (!isMismatchScaleUsable(runWidthColumns, mesCells)) {
            return 1f;
        }
        if (Math.abs(mesCells - runWidthColumns) <= 0.01f) {
            return 1f;
        }
        return runWidthColumns / mesCells;
    }
}
