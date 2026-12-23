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
    /** The cache is disabled or the batch inputs are not eligible; keep the legacy path. */
    static final int RESULT_LEGACY = 4;

    static final int MAX_FRAGMENTS = 48;
    static final int MAX_CHARS = 1024;
    static final int MAX_GLYPHS = 256;
    static final int MAX_SEGMENTS = 96;

    /** PreparedBatch state before every fragment has resolved. */
    static final int PREPARED_UNKNOWN = -1;
    /** PreparedBatch state when at least one resolved fragment was rejected. */
    static final int PREPARED_REJECTED = -2;

    /** Flat visual batch fragment layout: relative start, char count, relative column, span
     * columns and text columns. */
    static final int FRAGMENT_STRIDE = 5;
    static final int FRAGMENT_START = 0;
    static final int FRAGMENT_CHAR_COUNT = 1;
    static final int FRAGMENT_COLUMN = 2;
    static final int FRAGMENT_SPAN_COLUMNS = 3;
    static final int FRAGMENT_TEXT_COLUMNS = 4;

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
        boolean cellFitted;
        int skewBits;
        int scaleXBits;
        int textSizeBits;
        boolean fakeBold;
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
        /**
         * Optional cache-owned tokens for fragments resolved for this plan, indexed like
         * {@link #fragmentHashes}: immutable shaped data once ready, or a pending cache entry
         * while its background shape is in flight. Implementations may fill this array so later
         * frames replay the batch or re-request the pending entry without probing their shared
         * cache table again.
         */
        Object[] resolvedFragments;
        /**
         * Renderer-cached aggregate of the resolved fragments: {@link #PREPARED_UNKNOWN} until
         * every fragment is ready, {@link #PREPARED_REJECTED} if any is rejected, or the exact
         * glyph total when the whole batch is replayable. The draw implementation updates these
         * fields as fragments resolve so the renderer can avoid rescanning resolved batches.
         */
        int resolvedGlyphTotal = PREPARED_UNKNOWN;
        int resolvedSegmentTotal;
        int fragmentOffset;
        float batchOriginX;
        float cellWidth;
        float baselineY;
        Paint paint;
        boolean cellFitted;
        int skewBits;
        int scaleXBits;
        int textSizeBits;
        boolean fakeBold;
    }

    /** Immutable shaping configuration shared by every draw of this renderer. */
    final long configHash;

    /**
     * API-neutral, lazily allocated array of recent shaped-fragment entries owned by a
     * {@link TerminalView} and shared by its renderers. Not thread-safe.
     */
    static final class FrontCache {
        static final int SIZE = 1024;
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

    EmojiBatchShapedCache(long configHash) {
        this.configHash = configHash;
    }

    abstract int drawOrShape(Canvas canvas, Batch batch);

    abstract int drawOrShape(Canvas canvas, PreparedBatch batch);

    /**
     * Admission-controlled variant of {@link #drawOrShape(Canvas, Batch)}. Implementations
     * that do not override it keep the historical behavior.
     */
    int drawOrShape(Canvas canvas, Batch batch, boolean allowAdmission) {
        return drawOrShape(canvas, batch);
    }

    /**
     * Admission-controlled variant of {@link #drawOrShape(Canvas, PreparedBatch)}.
     * Implementations that do not override it keep the historical behavior.
     */
    int drawOrShape(Canvas canvas, PreparedBatch batch, boolean allowAdmission) {
        return drawOrShape(canvas, batch);
    }

    /**
     * Replay a visual-grid batch whose fragments were already resolved and validated by an
     * earlier {@link #drawOrShape(Canvas, PreparedBatch)} call. Skips rebuilding the request and
     * re-running the admission checks; returns false when replay limits reject the batch.
     */
    abstract boolean replayPreparedVisual(Canvas canvas, Paint paint, float baselineY,
                                          int fragmentCount, Object[] resolvedFragments,
                                          int fragmentBase, float batchOriginX, float cellWidth,
                                          int[] fragments, int columnOffset, int columnStride,
                                          int[] spanColumns, int spanOffset, int spanStride,
                                          int totalGlyphs, int totalSegments);

    /**
     * Drop process-wide shaped-fragment entries under full memory pressure. API-neutral entry
     * so older releases never load the API 31 implementation.
     */
    static void trimSharedCache() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            EmojiBatchShapedCacheV31.trimSharedCache();
        }
    }

    /**
     * Create the cache only for renderer paints whose shaping is considered unambiguous, mirroring
     * {@link VisualShapedGlyphCache#createIfSupported}.
     */
    static EmojiBatchShapedCache createIfSupported(boolean customPaint, Typeface typeface,
                                                   Paint textPaint) {
        return createIfSupported(customPaint, typeface, textPaint, null);
    }

    static EmojiBatchShapedCache createIfSupported(boolean customPaint, Typeface typeface,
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
        final long configHash = VisualShapedGlyphCache.shapingConfigHash(typeface, textPaint);
        final Paint shapingPaint = new Paint(textPaint);
        shapingPaint.setLetterSpacing(0f);
        final FrontCache front = sharedFrontCache != null ? sharedFrontCache : new FrontCache();
        return new EmojiBatchShapedCacheV31(configHash, shapingPaint, front);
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
        return hashFragmentFromBase(hashFragmentBase(configHash, mode, skewBits, scaleXBits,
            textSizeBits, fakeBold), text, start, count);
    }

    /**
     * Hash prefix shared by every fragment of one batch: configuration, mode and paint shape.
     * Computing it once per batch or row plan avoids repeating the constant FNV mixes for each
     * fragment while keeping the exact same hash value as {@link #hashFragment}.
     */
    static long hashFragmentBase(long configHash, int mode, int skewBits, int scaleXBits,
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

    /** Complete a fragment hash started by {@link #hashFragmentBase}. */
    static long hashFragmentFromBase(long baseHash, char[] text, int start, int count) {
        long hash = mix(baseHash, count);
        for (int i = start, end = start + count; i < end; i++) {
            hash = mix(hash, text[i]);
        }
        return hash == 0 ? 1 : hash;
    }
}
