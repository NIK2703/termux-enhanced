package com.termux.view;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.os.Build;

/**
 * Guarded cache of shaped visual-text runs drawn through {@link Canvas#drawGlyphs}.
 *
 * <p>The Android 31+ implementation lives in {@link VisualShapedGlyphCacheV31}; this class
 * contains no API 31 type references so older devices load and verify it unchanged and simply
 * disable the cache. The cache is only created for an immutable renderer paint whose shaping
 * inputs match the supported configuration: non-linear metrics, left alignment and the normal
 * typeface style. Per-run synthetic style, skew and spacing are part of the cache key, and a
 * multi-font run keeps the original draw path.</p>
 */
abstract class VisualShapedGlyphCache {

    static final int RESULT_HIT = 1;
    static final int RESULT_STORED = 2;
    static final int RESULT_REJECT_EMPTY = -1;
    static final int RESULT_REJECT_MULTI_FONT = -2;
    static final int RESULT_REJECT_ERROR = -3;

    private static final long FNV_OFFSET = 0xcbf29ce484222325L;
    private static final long FNV_PRIME = 0x100000001b3L;

    /** Immutable shaping configuration shared by every run of this renderer. */
    final long configHash;

    VisualShapedGlyphCache(long configHash) {
        this.configHash = configHash;
    }

    /**
     * Draw or shape a run, reusing a caller-computed run hash when it is non-zero. The hash must
     * have been produced by {@link #hash} from the same shaping inputs; zero falls back to
     * hashing here. Collisions are still resolved by the full entry match.
     */
    abstract int drawOrShapeWithHash(Canvas canvas, char[] text, int start, int count, float x,
                                     float y, Paint paint, int skewBits, int scaleXBits,
                                     int textSizeBits, boolean fakeBold, int spacingBits,
                                     boolean drawText, long precomputedHash);

    /**
     * Shared admission rule for the shaped glyph caches: an immutable renderer paint whose
     * shaping is unambiguous. Custom test paints and non-normal typefaces keep the legacy path.
     */
    static boolean isShapingSupported(boolean customPaint, Typeface typeface, Paint textPaint) {
        if (customPaint || textPaint == null || typeface == null) {
            return false;
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            return false;
        }
        if (typeface.getStyle() != Typeface.NORMAL) {
            return false;
        }
        if (textPaint.isLinearText()) {
            return false;
        }
        return textPaint.getTextAlign() == Paint.Align.LEFT;
    }

    /**
     * Create the cache only for renderer paints whose shaping is considered unambiguous. The
     * caller passes the renderer's immutable measuring paint; custom test paints and typefaces
     * with a non-normal style keep the legacy path.
     */
    static VisualShapedGlyphCache createIfSupported(boolean customPaint, Typeface typeface,
                                                    Paint textPaint) {
        return createIfSupported(customPaint, typeface, textPaint, null);
    }

    static VisualShapedGlyphCache createIfSupported(boolean customPaint, Typeface typeface,
                                                    Paint textPaint, ShapedGlyphFrontCache sharedFrontCache) {
        if (!isShapingSupported(customPaint, typeface, textPaint)) {
            return null;
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            return null;
        }
        final long configHash = shapingConfigHash(typeface, textPaint);
        final ShapedGlyphFrontCache front = sharedFrontCache != null
            ? sharedFrontCache : new ShapedGlyphFrontCache(512);
        return new VisualShapedGlyphCacheV31(configHash, front);
    }

    /**
     * Drop process-wide shaped-run entries under full memory pressure. API-neutral entry so
     * older releases never load the API 31 implementation.
     */
    static void trimSharedCache() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            VisualShapedGlyphCacheV31.trimSharedCache();
        }
    }

    /**
     * Fingerprint every paint property that can change Minikin shaping but is fixed for the
     * renderer lifetime. Colour, underline/strike and xfermode are deliberately absent: they do
     * not change glyph IDs or positions and the current paint is passed to drawGlyphs at draw
     * time.
     */
    static long shapingConfigHash(Typeface typeface, Paint paint) {
        long hash = FNV_OFFSET;
        hash = mix(hash, System.identityHashCode(typeface));
        hash = mix(hash, typeface.getStyle());
        hash = mix(hash, paint.getFlags());
        hash = mix(hash, paint.getHinting());
        hash = mix(hash, Float.floatToRawIntBits(paint.getTextSize()));
        hash = mix(hash, Float.floatToRawIntBits(paint.getTextScaleX()));
        hash = mix(hash, Float.floatToRawIntBits(paint.getTextSkewX()));
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            hash = mix(hash, Float.floatToRawIntBits(paint.getWordSpacing()));
        }
        hash = mix(hash, Float.floatToRawIntBits(paint.getLetterSpacing()));
        hash = mix(hash, paint.isFakeBoldText() ? 1 : 0);
        hash = mix(hash, paint.getTextAlign().ordinal());
        final String features = paint.getFontFeatureSettings();
        if (features != null) {
            hash = mix(hash, features.hashCode());
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            final String variations = paint.getFontVariationSettings();
            if (variations != null) {
                hash = mix(hash, variations.hashCode());
            }
        }
        hash = mix(hash, String.valueOf(paint.getTextLocale()).hashCode());
        return hash == 0 ? 1 : hash;
    }

    static long mix(long hash, long value) {
        return (hash ^ value) * FNV_PRIME;
    }

    static int bucket(long hash) {
        final long mixed = hash ^ (hash >>> 32);
        return (int) mixed & 31;
    }

    static long hash(char[] text, int start, int count, long configHash, int skewBits,
                     int scaleXBits, int textSizeBits, int spacingBits, boolean fakeBold,
                     boolean drawText) {
        long hash = FNV_OFFSET;
        hash = mix(hash, configHash);
        hash = mix(hash, count);
        hash = mix(hash, skewBits);
        hash = mix(hash, scaleXBits);
        hash = mix(hash, textSizeBits);
        hash = mix(hash, spacingBits);
        hash = mix(hash, fakeBold ? 1 : 0);
        hash = mix(hash, drawText ? 1 : 0);
        return mixChars(hash, text, start, count);
    }

    /** Shared prefix of a shaped-fragment hash: configuration, mode and paint shape. */
    static long startFragmentHash(long configHash, int mode, int skewBits, int scaleXBits,
                                  int textSizeBits, boolean fakeBold) {
        long hash = FNV_OFFSET;
        hash = mix(hash, configHash);
        hash = mix(hash, mode);
        hash = mix(hash, skewBits);
        hash = mix(hash, scaleXBits);
        hash = mix(hash, textSizeBits);
        hash = mix(hash, fakeBold ? 1 : 0);
        return hash;
    }

    /** Complete a fragment hash started by {@link #startFragmentHash}. */
    static long finishFragmentHash(long baseHash, char[] text, int start, int count) {
        return mixChars(mix(baseHash, count), text, start, count);
    }

    private static long mixChars(long hash, char[] text, int start, int count) {
        for (int i = start, end = start + count; i < end; i++) {
            hash = mix(hash, text[i]);
        }
        return hash == 0 ? 1 : hash;
    }
}
