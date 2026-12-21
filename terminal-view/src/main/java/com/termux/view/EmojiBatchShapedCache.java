package com.termux.view;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.os.Build;

/**
 * Bounded cache of shaped emoji-cluster fragments replayed through {@link Canvas#drawGlyphs}.
 *
 * <p>Unlike {@link VisualShapedGlyphCache}, which caches a single run, this cache keys each
 * individual emoji fragment and replays a whole contiguous batch when every fragment is ready.
 * Every fragment is shaped in its own context, so ligatures, regional-indicator pairs and ZWJ
 * sequences keep the exact output of the legacy per-cluster {@code drawTextRun} path. The key
 * contains only shaping inputs (fragment text plus paint/configuration state), never row,
 * column, batch layout, frame position or colour; output colour is applied through the live
 * paint at replay time. Because shaping is position-independent, identical emoji share entries
 * across rows and scroll positions.</p>
 *
 * <p>The cache follows the two-phase rule of the renderer: the main render thread performs every
 * cache-presence check. A missing or not-yet-shaped fragment returns {@link #RESULT_SEEN} so the
 * caller keeps drawing the legacy path in that frame, while a background cache thread shapes the
 * fragment and stores its immutable glyph data into the entry. On a later frame the render thread
 * observes the stored entry and replays it through {@link Canvas#drawGlyphs}. A fragment that
 * cannot be represented (empty output, shaping failure or over the limits) is marked rejected
 * and keeps the legacy path.</p>
 *
 * <p>The Android 31+ implementation lives in {@link EmojiBatchShapedCacheV31}; this class
 * contains no API 31 type references so older devices load and verify it unchanged and simply
 * disable the cache.</p>
 */
abstract class EmojiBatchShapedCache {

    static final int MODE_NATURAL = 0;
    static final int MODE_VISUAL = 1;

    /** Legacy draw; the batch was rejected or is over the limits. */
    static final int RESULT_REJECTED = 0;
    /** Cached glyphs were replayed through drawGlyphs. */
    static final int RESULT_HIT = 1;
    /** The batch was recorded on this frame; the caller must draw it with the legacy path. */
    static final int RESULT_SEEN = 2;
    /** The batch was shaped and stored on this frame and replayed through drawGlyphs. */
    static final int RESULT_PROMOTED = 3;
    /** The cache is disabled or the batch inputs are not eligible; keep the legacy path. */
    static final int RESULT_LEGACY = 4;

    static final int MAX_FRAGMENTS = 48;
    static final int MAX_CHARS = 1024;
    static final int MAX_GLYPHS = 256;
    static final int MAX_SEGMENTS = 96;

    /** Flat visual batch fragment layout: relative start, char count, relative column, span
     * columns and text columns. */
    static final int FRAGMENT_STRIDE = 5;
    static final int FRAGMENT_START = 0;
    static final int FRAGMENT_CHAR_COUNT = 1;
    static final int FRAGMENT_COLUMN = 2;
    static final int FRAGMENT_SPAN_COLUMNS = 3;
    static final int FRAGMENT_TEXT_COLUMNS = 4;

    /** Measures the shaped advance of one fragment exactly like the legacy path would. */
    interface AdvanceMeasurer {
        float measureAdvance(char[] text, int start, int count, Paint paint, int mode);
    }

    /**
     * Reusable request passed to {@link #drawOrShape}. The renderer owns one instance and
     * overwrites its fields per batch, so a hit allocates nothing.
     */
    static final class Batch {
        char[] text;
        int textStart;
        int textCount;
        final int[] fragmentStarts = new int[MAX_FRAGMENTS];
        final int[] fragmentCharCounts = new int[MAX_FRAGMENTS];
        final int[] fragmentColumns = new int[MAX_FRAGMENTS];
        final int[] fragmentSpanColumns = new int[MAX_FRAGMENTS];
        final int[] fragmentTextColumns = new int[MAX_FRAGMENTS];
        int fragmentCount;
        float batchOriginX;
        float cellWidth;
        float baselineY;
        Paint paint;
        int mode;
        int frameId;
        boolean cellFitted;
        int skewBits;
        int scaleXBits;
        int textSizeBits;
        boolean fakeBold;
        AdvanceMeasurer measurer;
    }


    /**
     * Reusable request for a visual-grid batch whose fragment metadata and per-fragment hashes
     * were computed once when the row's visual plan was built. A frame hit only fills the scalar
     * draw state, never copies the fragment arrays or hashes the text again.
     */
    static final class PreparedBatch {
        char[] text;
        int textStart;
        int textCount;
        int fragmentCount;
        int[] fragments;
        /** Hash per fragment, indexed by {@code fragmentOffset / FRAGMENT_STRIDE} plus fragment. */
        long[] fragmentHashes;
        int fragmentOffset;
        float batchOriginX;
        float cellWidth;
        float baselineY;
        Paint paint;
        int frameId;
        boolean cellFitted;
        int skewBits;
        int scaleXBits;
        int textSizeBits;
        boolean fakeBold;
        AdvanceMeasurer measurer;
    }

    /** Immutable shaping configuration shared by every draw of this renderer. */
    final long configHash;
    /** Optional opt-in profiler shared with the renderer; never null. */
    final EmojiRenderProfiler profiler;

    EmojiBatchShapedCache(long configHash, EmojiRenderProfiler profiler) {
        this.configHash = configHash;
        this.profiler = profiler != null ? profiler : new EmojiRenderProfiler();
    }

    abstract int drawOrShape(Canvas canvas, Batch batch);

    abstract int drawOrShape(Canvas canvas, PreparedBatch batch);

    abstract void clear();

    /** Manual diagnostics only; not part of the rendering path. */
    String debugStats() {
        return "disabled";
    }

    /**
     * Create the cache only for renderer paints whose shaping is considered unambiguous, mirroring
     * {@link VisualShapedGlyphCache#createIfSupported}.
     */
    static EmojiBatchShapedCache createIfSupported(boolean customPaint, Typeface typeface,
                                                   Paint textPaint,
                                                   EmojiRenderProfiler profiler) {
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
        final long configHash = VisualShapedGlyphCache.shapingConfigHash(typeface, textPaint);
        final Paint shapingPaint = new Paint(textPaint);
        shapingPaint.setLetterSpacing(0f);
        return new EmojiBatchShapedCacheV31(configHash, profiler, shapingPaint);
    }

    /**
     * Left edge of a visual-grid fragment centred inside its cell span. Mirrors the legacy
     * {@code drawVisualTextCluster} centring formula.
     */
    static float visualFragmentOriginX(float batchOriginX, int relativeColumn, int spanColumns,
                                       float cellWidth, float advance) {
        return batchOriginX + relativeColumn * cellWidth
            + (spanColumns * cellWidth - advance) * 0.5f;
    }

    /** Left edge of a natural-grid fragment. */
    static float naturalFragmentLeft(float batchOriginX, int relativeColumn, float cellWidth) {
        return batchOriginX + relativeColumn * cellWidth;
    }

    private static final long FNV_OFFSET = 0xcbf29ce484222325L;
    private static final long FNV_PRIME = 0x100000001b3L;

    static long mix(long hash, long value) {
        return (hash ^ value) * FNV_PRIME;
    }

    /**
     * Position-independent hash of one shaped fragment: shaping configuration, mode, paint shape
     * and the fragment characters. Row, column, colour and batch grouping are excluded so
     * identical emoji share one cache entry.
     */
    static long hashFragment(int mode, int skewBits, int scaleXBits, int textSizeBits,
                             boolean fakeBold, long configHash, char[] text, int start,
                             int count) {
        long hash = FNV_OFFSET;
        hash = mix(hash, configHash);
        hash = mix(hash, mode);
        hash = mix(hash, skewBits);
        hash = mix(hash, scaleXBits);
        hash = mix(hash, textSizeBits);
        hash = mix(hash, fakeBold ? 1 : 0);
        hash = mix(hash, count);
        for (int i = start, end = start + count; i < end; i++) {
            hash = mix(hash, text[i]);
        }
        return hash == 0 ? 1 : hash;
    }
}
