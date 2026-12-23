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
    /** Admission is suppressed for this call and no cached entry exists; use the legacy path. */
    static final int RESULT_ADMISSION_SUPPRESSED = -4;

    private static final long FNV_OFFSET = 0xcbf29ce484222325L;
    private static final long FNV_PRIME = 0x100000001b3L;

    /** Immutable shaping configuration shared by every run of this renderer. */
    final long configHash;

    /**
     * API-neutral, lazily allocated array of recent shaped-run entries owned by a
     * {@link TerminalView} and shared by its renderers. Not thread-safe: only the owner's UI
     * thread may touch it.
     */
    static final class FrontCache {
        static final int SIZE = 512;
        private Object[] mEntries;

        Object get(int index) {
            return mEntries == null ? null : mEntries[index];
        }

        void put(int index, Object entry) {
            if (mEntries == null) {
                mEntries = new Object[SIZE];
            }
            mEntries[index] = entry;
        }

        void clear() {
            if (mEntries != null) {
                java.util.Arrays.fill(mEntries, null);
            }
        }

        /** Drop the table itself under memory pressure; a later put reallocates it lazily. */
        void release() {
            mEntries = null;
        }
    }

    VisualShapedGlyphCache(long configHash) {
        this.configHash = configHash;
    }

    abstract int drawOrShape(Canvas canvas, char[] text, int start, int count, float x, float y,
                             Paint paint, int skewBits, int scaleXBits, int textSizeBits,
                             boolean fakeBold, int spacingBits, boolean drawText);

    /**
     * Like {@link #drawOrShape} but reuses a caller-computed run hash when it is non-zero.
     * The hash must have been produced by {@link #hash} from the same shaping inputs; zero
     * falls back to hashing here. Collisions are still resolved by the full entry match.
     */
    int drawOrShapeWithHash(Canvas canvas, char[] text, int start, int count, float x, float y,
                            Paint paint, int skewBits, int scaleXBits, int textSizeBits,
                            boolean fakeBold, int spacingBits, boolean drawText,
                            long precomputedHash) {
        return drawOrShapeWithHash(canvas, text, start, count, x, y, paint, skewBits, scaleXBits,
            textSizeBits, fakeBold, spacingBits, drawText, precomputedHash, true);
    }

    /**
     * Like {@link #drawOrShapeWithHash} with an explicit admission switch. When
     * {@code allowAdmission} is false a hit is still replayed and promoted to the front cache,
     * but a miss returns {@link #RESULT_ADMISSION_SUPPRESSED} without shaping, allocating an
     * entry or inserting into the shared table, so the caller falls back to the legacy run
     * draw. This is a per-call switch: the shared table remains writable for other sessions.
     */
    abstract int drawOrShapeWithHash(Canvas canvas, char[] text, int start, int count, float x,
                                     float y, Paint paint, int skewBits, int scaleXBits,
                                     int textSizeBits, boolean fakeBold, int spacingBits,
                                     boolean drawText, long precomputedHash,
                                     boolean allowAdmission);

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
                                                    Paint textPaint, FrontCache sharedFrontCache) {
        if (customPaint || textPaint == null || typeface == null) {
            return null;
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            return null;
        }
        if (typeface.getStyle() != Typeface.NORMAL) {
            return null;
        }
        if (textPaint.isLinearText()) {
            return null;
        }
        if (textPaint.getTextAlign() != Paint.Align.LEFT) {
            return null;
        }
        final long configHash = shapingConfigHash(typeface, textPaint);
        final FrontCache front = sharedFrontCache != null ? sharedFrontCache : new FrontCache();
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
        hash = mix(hash, Float.floatToRawIntBits(paint.getWordSpacing()));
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
        for (int i = start, end = start + count; i < end; i++) {
            hash = mix(hash, text[i]);
        }
        return hash == 0 ? 1 : hash;
    }
}
