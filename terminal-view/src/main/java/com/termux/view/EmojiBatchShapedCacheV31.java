package com.termux.view;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.fonts.Font;
import android.graphics.text.PositionedGlyphs;
import android.graphics.text.TextRunShaper;
import android.os.Build;
import android.os.Process;

import androidx.annotation.RequiresApi;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Android 31+ implementation of {@link EmojiBatchShapedCache}.
 *
 * <p>The cache is keyed by a single shaped fragment (one emoji cluster), never by a whole row or
 * batch layout. Shaping a fragment is position-independent: only its characters and shaping paint
 * state decide the glyph ids, relative positions, font segments and advance. Row layout, columns,
 * colours and frame position are applied at replay time. Identical emoji therefore share a cache
 * entry across rows, scroll positions and batch groupings.</p>
 *
 * <p>All cache decisions live on the main render thread. A lookup is a plain read of the cache
 * table: a ready entry replays its glyphs through {@link Canvas#drawGlyphs}, while a missing or
 * not-yet-shaped fragment leaves the caller on the legacy path for this frame and is placed on a
 * bounded queue for the background cache thread immediately. The background thread only shapes
 * the requested fragment and publishes its immutable glyph data into that entry; it never looks
 * up cache presence, never draws and never touches renderer state. There is no completion queue
 * and no UI-thread install step: the next render-thread lookup simply sees the published entry.</p>
 */
@RequiresApi(Build.VERSION_CODES.S)
final class EmojiBatchShapedCacheV31 extends EmojiBatchShapedCache {

    /**
     * Bounded fragment table: 4096 buckets x 8 LRU slots = 32768 entries. A dense emoji screen
     * holds thousands of distinct fragments, so a 4096-entry table thrashed (evicting almost
     * every shaped fragment before it could be reused). Only populated slots allocate entries;
     * the table itself is just a reference array.
     */
    private static final int BUCKET_COUNT = 4096;
    private static final int BUCKET_SIZE = 8;
    private static final int BUCKET_MASK = BUCKET_COUNT - 1;
    private static final int SLOT_COUNT = BUCKET_COUNT * BUCKET_SIZE;

    /**
     * Immutable shaped fragment data, published through {@link Entry#data}. Once non-null it is
     * never mutated, so the UI thread can read it after the single volatile read that observed
     * its publication.
     */
    private static final class ShapedData {
        static final ShapedData REJECTED = new ShapedData(true, 0, null, null, 0f, 0, null,
            null, null);

        final boolean rejected;
        final int glyphCount;
        final int[] glyphIds;
        /** Glyph positions relative to the fragment origin, x/y pairs. */
        final float[] glyphPositions;
        final float advance;
        final int segmentCount;
        final int[] segmentGlyphStarts;
        final int[] segmentGlyphCounts;
        final Font[] segmentFonts;

        ShapedData(boolean rejected, int glyphCount, int[] glyphIds, float[] glyphPositions,
                   float advance, int segmentCount, int[] segmentGlyphStarts,
                   int[] segmentGlyphCounts, Font[] segmentFonts) {
            this.rejected = rejected;
            this.glyphCount = glyphCount;
            this.glyphIds = glyphIds;
            this.glyphPositions = glyphPositions;
            this.advance = advance;
            this.segmentCount = segmentCount;
            this.segmentGlyphStarts = segmentGlyphStarts;
            this.segmentGlyphCounts = segmentGlyphCounts;
            this.segmentFonts = segmentFonts;
        }
    }

    /**
     * One cache key plus its published result. Key fields are final and survive after eviction,
     * because a queued background job may still complete into an entry the table already
     * dropped; that write is harmless and the entry is reclaimed by the garbage collector.
     */
    private static final class Entry {
        final EmojiBatchShapedCacheV31 owner;
        final long hash;
        final int mode;
        final int textLength;
        final char[] text;
        /** UI-thread-only flag: a background shape request for this entry was accepted. */
        boolean requested;
        /** Set by the UI thread when the entry leaves the table or the cache is cleared. */
        volatile boolean cancelled;
        /** Null until the background cache thread publishes a shaped result or rejection. */
        volatile ShapedData data;

        Entry(EmojiBatchShapedCacheV31 owner, long hash, int mode, char[] source, int start,
              int count) {
            this.owner = owner;
            this.hash = hash;
            this.mode = mode;
            this.textLength = count;
            this.text = new char[count];
            System.arraycopy(source, start, this.text, 0, count);
        }
    }

    private final Entry[] mBuckets = new Entry[SLOT_COUNT];
    private final byte[] mLengths = new byte[BUCKET_COUNT];
    /** Private shaping paint owned by the cache and read only by the cache worker thread. */
    private final Paint mShapePaint;
    private final int mShapeScaleXBits;
    private final int mShapeTextSizeBits;
    /** Batch-sized scratch arrays, reused on the UI thread across lookups and replays. */
    private final ShapedData[] mLookupShapes = new ShapedData[MAX_FRAGMENTS];
    private final float[] mScratchOrigins = new float[MAX_FRAGMENTS];
    private final float[] mScratchPositions = new float[MAX_GLYPHS * 2];
    private final int[] mScratchGlyphIds = new int[MAX_GLYPHS];
    private long mHits;
    private long mSeen;
    private final AtomicLong mPromoted = new AtomicLong();
    private final AtomicLong mRejected = new AtomicLong();
    private long mEvictions;
    private long mGlyphDrawCalls;
    private long mGlyphCount;

    private static final int WORKER_QUEUE_LIMIT = 1024;
    private static final ArrayBlockingQueue<Entry> WORKER_QUEUE =
        new ArrayBlockingQueue<>(WORKER_QUEUE_LIMIT);
    private static volatile boolean sWorkerStarted;

    /** Reused by the worker loop to carry per-fragment timings to the profiler. */
    private static final class ShapeTiming {
        long shapeNanos;
        long shapeMaxNanos;
        int shapeCalls;
        long extractNanos;
        long extractMaxNanos;
        int extractCalls;
        long measureNanos;
        long measureMaxNanos;
        int measureCalls;
        int fontChangesInside;

        void reset() {
            shapeNanos = 0L;
            shapeMaxNanos = 0L;
            shapeCalls = 0;
            extractNanos = 0L;
            extractMaxNanos = 0L;
            extractCalls = 0;
            measureNanos = 0L;
            measureMaxNanos = 0L;
            measureCalls = 0;
            fontChangesInside = 0;
        }
    }

    @Override
    String debugStats() {
        return "seen=" + mSeen
            + " promoted=" + mPromoted.get()
            + " hits=" + mHits
            + " rejected=" + mRejected.get()
            + " evictions=" + mEvictions
            + " drawGlyphs=" + mGlyphDrawCalls
            + " glyphs=" + mGlyphCount;
    }

    EmojiBatchShapedCacheV31(long configHash, EmojiRenderProfiler profiler, Paint shapingPaint) {
        super(configHash, profiler);
        mShapePaint = shapingPaint;
        mShapeScaleXBits = Float.floatToRawIntBits(shapingPaint.getTextScaleX());
        mShapeTextSizeBits = Float.floatToRawIntBits(shapingPaint.getTextSize());
    }

    private static void ensureWorkerStarted() {
        if (sWorkerStarted) {
            return;
        }
        synchronized (EmojiBatchShapedCacheV31.class) {
            if (sWorkerStarted) {
                return;
            }
            final Thread worker = new Thread(EmojiBatchShapedCacheV31::workerLoop,
                "emoji-shape-cache");
            worker.setDaemon(true);
            worker.start();
            sWorkerStarted = true;
        }
    }

    /**
     * The only background loop. It takes requested cache entries, shapes their fragment and
     * publishes the result into the entry. It performs no cache lookup, no rendering and no
     * renderer interaction.
     */
    private static void workerLoop() {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
        } catch (RuntimeException ignored) {
            // Priority is only a scheduling hint.
        }
        final ShapeTiming timing = new ShapeTiming();
        for (;;) {
            final Entry entry;
            try {
                entry = WORKER_QUEUE.take();
            } catch (InterruptedException e) {
                continue;
            }
            if (entry.cancelled) {
                entry.owner.profiler.addAsyncCounter(
                    EmojiRenderProfiler.COUNTER_VISUAL_SHAPE_RESULTS_STALE, 1);
                continue;
            }
            final long totalStart = System.nanoTime();
            timing.reset();
            final ShapedData data = shapeEntry(entry, timing);
            final long totalNanos = Math.max(0L, System.nanoTime() - totalStart);
            publishShapeResult(entry, data, timing, totalNanos);
        }
    }

    private static int bucketIndex(long hash) {
        final long mixed = hash ^ (hash >>> 32);
        return (int) mixed & BUCKET_MASK;
    }

    /** Shape one fragment into immutable glyph data. Never reads or mutates cache state. */
    private static ShapedData shapeEntry(Entry entry, ShapeTiming timing) {
        final char[] text = entry.text;
        final int count = entry.textLength;
        final Paint paint = entry.owner.mShapePaint;

        final long shapeStart = System.nanoTime();
        final PositionedGlyphs shaped;
        try {
            shaped = TextRunShaper.shapeTextRun(
                text, 0, count, 0, count, 0f, 0f, false, paint);
        } catch (RuntimeException e) {
            return ShapedData.REJECTED;
        }
        final long shapeElapsed = Math.max(0L, System.nanoTime() - shapeStart);
        timing.shapeCalls++;
        timing.shapeNanos += shapeElapsed;
        if (shapeElapsed > timing.shapeMaxNanos) {
            timing.shapeMaxNanos = shapeElapsed;
        }
        final int glyphCount = shaped.glyphCount();
        if (glyphCount <= 0 || glyphCount > MAX_GLYPHS) {
            return ShapedData.REJECTED;
        }

        final long extractStart = System.nanoTime();
        timing.extractCalls++;
        final int[] glyphIds = new int[glyphCount];
        final float[] glyphPositions = new float[glyphCount * 2];
        final int segmentCapacity = Math.min(glyphCount, MAX_SEGMENTS);
        final int[] segmentStarts = new int[segmentCapacity];
        final int[] segmentCounts = new int[segmentCapacity];
        final Font[] segmentFonts = new Font[segmentCapacity];
        int segmentCount = 0;
        Font runFont = null;
        boolean rejected = false;
        try {
            for (int i = 0; i < glyphCount; i++) {
                final Font font = shaped.getFont(i);
                if (font == null) {
                    rejected = true;
                    break;
                }
                if (runFont == null || !runFont.equals(font)) {
                    if (runFont != null) {
                        timing.fontChangesInside++;
                    }
                    if (segmentCount >= MAX_SEGMENTS) {
                        rejected = true;
                        break;
                    }
                    segmentStarts[segmentCount] = i;
                    segmentCounts[segmentCount] = 1;
                    segmentFonts[segmentCount] = font;
                    segmentCount++;
                    runFont = font;
                } else {
                    segmentCounts[segmentCount - 1]++;
                }
                glyphIds[i] = shaped.getGlyphId(i);
                glyphPositions[i * 2] = shaped.getGlyphX(i);
                glyphPositions[i * 2 + 1] = shaped.getGlyphY(i);
            }
        } catch (RuntimeException e) {
            rejected = true;
        }
        final long extractElapsed = Math.max(0L, System.nanoTime() - extractStart);
        timing.extractNanos += extractElapsed;
        if (extractElapsed > timing.extractMaxNanos) {
            timing.extractMaxNanos = extractElapsed;
        }
        if (rejected) {
            return ShapedData.REJECTED;
        }

        final long measureStart = System.nanoTime();
        timing.measureCalls++;
        final float advance;
        try {
            // Same value measureRunWidth() returns for a zero-spacing shaping paint.
            advance = paint.getRunAdvance(text, 0, count, 0, count, false, count);
        } catch (RuntimeException e) {
            return ShapedData.REJECTED;
        }
        final long measureElapsed = Math.max(0L, System.nanoTime() - measureStart);
        timing.measureNanos += measureElapsed;
        if (measureElapsed > timing.measureMaxNanos) {
            timing.measureMaxNanos = measureElapsed;
        }
        if (!Float.isFinite(advance)) {
            return ShapedData.REJECTED;
        }
        return new ShapedData(false, glyphCount, glyphIds, glyphPositions, advance, segmentCount,
            segmentStarts, segmentCounts, segmentFonts);
    }

    /** Publish the shaped data into its entry and account for the off-thread work. */
    private static void publishShapeResult(Entry entry, ShapedData data, ShapeTiming timing,
                                           long totalNanos) {
        final EmojiBatchShapedCacheV31 owner = entry.owner;
        final long children = timing.shapeNanos + timing.extractNanos + timing.measureNanos;
        final long selfNanos = Math.max(0L, totalNanos - children);
        final EmojiRenderProfiler profiler = owner.profiler;
        profiler.addAsync(EmojiRenderProfiler.CACHE_PROMOTE, 1, totalNanos, selfNanos,
            totalNanos);
        if (timing.shapeCalls > 0) {
            profiler.addAsync(EmojiRenderProfiler.CACHE_SHAPE, timing.shapeCalls,
                timing.shapeNanos, timing.shapeNanos, timing.shapeMaxNanos);
        }
        if (timing.extractCalls > 0) {
            profiler.addAsync(EmojiRenderProfiler.CACHE_SHAPE_EXTRACT, timing.extractCalls,
                timing.extractNanos, timing.extractNanos, timing.extractMaxNanos);
        }
        if (timing.measureCalls > 0) {
            profiler.addAsync(EmojiRenderProfiler.CACHE_MEASURE, timing.measureCalls,
                timing.measureNanos, timing.measureNanos, timing.measureMaxNanos);
        }
        if (entry.cancelled) {
            // Evicted or cleared while shaping: the work happened, but nothing should observe it.
            profiler.addAsyncCounter(
                EmojiRenderProfiler.COUNTER_VISUAL_SHAPE_RESULTS_STALE, 1);
            return;
        }
        if (data.rejected) {
            owner.mRejected.incrementAndGet();
        } else {
            owner.mPromoted.incrementAndGet();
        }
        profiler.addAsyncCounter(EmojiRenderProfiler.COUNTER_VISUAL_SHAPE_JOBS_COMPLETED, 1);
        if (timing.fontChangesInside > 0) {
            profiler.addAsyncCounter(EmojiRenderProfiler.COUNTER_FONT_CHANGES_INSIDE_FRAGMENT,
                timing.fontChangesInside);
        }
        if (entry.mode == MODE_VISUAL && !data.rejected) {
            profiler.addAsyncCounter(EmojiRenderProfiler.COUNTER_VISUAL_PROMOTIONS, 1);
            profiler.addAsyncCounter(EmojiRenderProfiler.COUNTER_VISUAL_SEGMENTS,
                data.segmentCount);
        }
        // Volatile publication: the next render-thread lookup observes the ready data.
        entry.data = data;
    }

    private static boolean matches(Entry entry, char[] text, int start, int count) {
        if (entry.textLength != count) {
            return false;
        }
        final char[] cached = entry.text;
        for (int i = 0; i < count; i++) {
            if (cached[i] != text[start + i]) {
                return false;
            }
        }
        return true;
    }

    private Entry findEntry(long hash, int mode, char[] text, int start, int count) {
        final int bucket = bucketIndex(hash);
        final int base = bucket * BUCKET_SIZE;
        final int length = mLengths[bucket];
        for (int i = length - 1; i >= 0; i--) {
            final int slot = base + i;
            final Entry entry = mBuckets[slot];
            if (entry.hash != hash || entry.mode != mode || !matches(entry, text, start, count)) {
                continue;
            }
            if (i != length - 1) {
                System.arraycopy(mBuckets, slot + 1, mBuckets, slot, length - 1 - i);
                mBuckets[base + length - 1] = entry;
            }
            return entry;
        }
        return null;
    }

    private Entry createEntry(long hash, int mode, char[] text, int start, int count) {
        final int bucket = bucketIndex(hash);
        final int base = bucket * BUCKET_SIZE;
        final int length = mLengths[bucket];
        final int token = profiler.begin(EmojiRenderProfiler.CACHE_RECORD);
        try {
            final Entry entry = new Entry(this, hash, mode, text, start, count);
            insert(bucket, base, length, entry);
            return entry;
        } finally {
            profiler.end(token);
        }
    }

    /**
     * Hand one missing fragment to the background cache thread immediately. The entry stays in
     * the table as its pending marker, so the next lookup knows not to request it again.
     */
    private void requestShape(Entry entry) {
        ensureWorkerStarted();
        entry.requested = true;
        if (WORKER_QUEUE.offer(entry)) {
            profiler.addCounter(EmojiRenderProfiler.COUNTER_VISUAL_SHAPE_JOBS_QUEUED, 1);
        } else {
            // Queue is full: keep the entry unrequested so a later frame can retry.
            entry.requested = false;
            profiler.addCounter(EmojiRenderProfiler.COUNTER_VISUAL_SHAPE_JOBS_DROPPED, 1);
        }
    }

    private void insert(int bucket, int base, int length, Entry entry) {
        if (length < BUCKET_SIZE) {
            mBuckets[base + length] = entry;
            mLengths[bucket] = (byte) (length + 1);
            return;
        }
        final Entry evicted = mBuckets[base];
        if (evicted != null) {
            // A queued job for the evicted entry is no longer useful; the worker skips it.
            evicted.cancelled = true;
        }
        System.arraycopy(mBuckets, base + 1, mBuckets, base, BUCKET_SIZE - 1);
        mBuckets[base + BUCKET_SIZE - 1] = entry;
        mEvictions++;
    }

    private boolean shapePropertiesMatch(int skewBits, int scaleXBits, int textSizeBits,
                                         boolean fakeBold) {
        // Batchable emoji use the neutral normal-style paint; the cache-owned shaping paint is
        // an exact clone of that renderer paint. Reject anything else to keep legacy parity.
        return skewBits == 0
            && !fakeBold
            && scaleXBits == mShapeScaleXBits
            && textSizeBits == mShapeTextSizeBits;
    }

    @Override
    int drawOrShape(Canvas canvas, Batch b) {
        final int token = profiler.begin(EmojiRenderProfiler.CACHE_CALL);
        try {
            return drawOrShapeBatchInner(canvas, b);
        } finally {
            profiler.end(token);
        }
    }

    @Override
    int drawOrShape(Canvas canvas, PreparedBatch b) {
        final int token = profiler.begin(EmojiRenderProfiler.CACHE_CALL);
        try {
            return drawOrShapePrepared(canvas, b);
        } finally {
            profiler.end(token);
        }
    }

    private int drawOrShapePrepared(Canvas canvas, PreparedBatch b) {
        final int textCount = b.textCount;
        final int fragmentCount = b.fragmentCount;
        if (b.text == null || textCount <= 0 || fragmentCount <= 0 || b.fragments == null
                || b.fragmentHashes == null || b.fragmentOffset < 0
                || b.fragmentOffset % FRAGMENT_STRIDE != 0
                || b.fragments.length < b.fragmentOffset + fragmentCount * FRAGMENT_STRIDE
                || b.fragmentHashes.length < b.fragmentOffset / FRAGMENT_STRIDE + fragmentCount
                || textCount > MAX_CHARS || fragmentCount > MAX_FRAGMENTS
                || b.paint == null || b.measurer == null) {
            return RESULT_REJECTED;
        }
        if (!shapePropertiesMatch(b.skewBits, b.scaleXBits, b.textSizeBits, b.fakeBold)) {
            return RESULT_LEGACY;
        }
        final int lookupToken = profiler.begin(EmojiRenderProfiler.CACHE_LOOKUP);
        try {
            final int[] fragments = b.fragments;
            final int fragmentOffset = b.fragmentOffset;
            final int fragmentBase = fragmentOffset / FRAGMENT_STRIDE;
            boolean allReady = true;
            boolean anyRejected = false;
            for (int f = 0; f < fragmentCount; f++) {
                final int offset = fragmentOffset + f * FRAGMENT_STRIDE;
                final int relativeStart = fragments[offset + FRAGMENT_START];
                final int count = fragments[offset + FRAGMENT_CHAR_COUNT];
                final int start = b.textStart + relativeStart;
                final long hash = b.fragmentHashes[fragmentBase + f];
                Entry entry = findEntry(hash, MODE_VISUAL, b.text, start, count);
                if (entry == null) {
                    entry = createEntry(hash, MODE_VISUAL, b.text, start, count);
                    requestShape(entry);
                    allReady = false;
                    mLookupShapes[f] = null;
                    continue;
                }
                final ShapedData data = entry.data;
                if (data == null) {
                    if (!entry.requested) {
                        requestShape(entry);
                    }
                    allReady = false;
                    mLookupShapes[f] = null;
                    continue;
                }
                if (data.rejected) {
                    anyRejected = true;
                }
                mLookupShapes[f] = data;
            }
            if (anyRejected) {
                return RESULT_REJECTED;
            }
            if (!allReady) {
                mSeen++;
                return RESULT_SEEN;
            }
        } finally {
            profiler.end(lookupToken);
        }
        final int replayToken = profiler.begin(EmojiRenderProfiler.CACHE_REPLAY);
        final boolean drawn;
        try {
            final float[] origins = mScratchOrigins;
            final int prepToken = profiler.begin(EmojiRenderProfiler.CACHE_REPLAY_PREP);
            try {
                final int[] fragments = b.fragments;
                final int fragmentOffset = b.fragmentOffset;
                for (int f = 0; f < fragmentCount; f++) {
                    final int offset = fragmentOffset + f * FRAGMENT_STRIDE;
                    origins[f] = visualFragmentOriginX(b.batchOriginX,
                        fragments[offset + FRAGMENT_COLUMN],
                        fragments[offset + FRAGMENT_SPAN_COLUMNS],
                        b.cellWidth, mLookupShapes[f].advance);
                }
            } finally {
                profiler.end(prepToken);
            }
            drawn = replayVisual(canvas, b.paint, b.baselineY, fragmentCount, origins);
        } finally {
            profiler.end(replayToken);
        }
        if (!drawn) {
            return RESULT_REJECTED;
        }
        mHits++;
        return RESULT_HIT;
    }

    private int drawOrShapeBatchInner(Canvas canvas, Batch b) {
        final int textCount = b.textCount;
        final int fragmentCount = b.fragmentCount;
        if (b.text == null || textCount <= 0 || fragmentCount <= 0
                || textCount > MAX_CHARS || fragmentCount > MAX_FRAGMENTS
                || b.paint == null || b.measurer == null) {
            return RESULT_REJECTED;
        }
        if (!shapePropertiesMatch(b.skewBits, b.scaleXBits, b.textSizeBits, b.fakeBold)) {
            return RESULT_LEGACY;
        }
        final int mode = b.mode;
        final int lookupToken = profiler.begin(EmojiRenderProfiler.CACHE_LOOKUP);
        try {
            boolean allReady = true;
            boolean anyRejected = false;
            for (int f = 0; f < fragmentCount; f++) {
                final int start = b.fragmentStarts[f];
                final int count = b.fragmentCharCounts[f];
                final long hash = hashFragment(mode, b.skewBits, b.scaleXBits, b.textSizeBits,
                    b.fakeBold, configHash, b.text, start, count);
                Entry entry = findEntry(hash, mode, b.text, start, count);
                if (entry == null) {
                    entry = createEntry(hash, mode, b.text, start, count);
                    requestShape(entry);
                    allReady = false;
                    mLookupShapes[f] = null;
                    continue;
                }
                final ShapedData data = entry.data;
                if (data == null) {
                    if (!entry.requested) {
                        requestShape(entry);
                    }
                    allReady = false;
                    mLookupShapes[f] = null;
                    continue;
                }
                if (data.rejected) {
                    anyRejected = true;
                }
                mLookupShapes[f] = data;
            }
            if (anyRejected) {
                return RESULT_REJECTED;
            }
            if (!allReady) {
                mSeen++;
                return RESULT_SEEN;
            }
        } finally {
            profiler.end(lookupToken);
        }
        final int replayToken = profiler.begin(EmojiRenderProfiler.CACHE_REPLAY);
        final boolean drawn;
        try {
            if (mode == MODE_VISUAL) {
                final float[] origins = mScratchOrigins;
                final int prepToken = profiler.begin(EmojiRenderProfiler.CACHE_REPLAY_PREP);
                try {
                    for (int f = 0; f < fragmentCount; f++) {
                        origins[f] = visualFragmentOriginX(b.batchOriginX,
                            b.fragmentColumns[f], b.fragmentSpanColumns[f], b.cellWidth,
                            mLookupShapes[f].advance);
                    }
                } finally {
                    profiler.end(prepToken);
                }
                drawn = replayVisual(canvas, b.paint, b.baselineY, fragmentCount, origins);
            } else {
                drawn = replayNatural(canvas, b, fragmentCount);
            }
        } finally {
            profiler.end(replayToken);
        }
        if (!drawn) {
            return RESULT_REJECTED;
        }
        mHits++;
        return RESULT_HIT;
    }

    private boolean replayVisual(Canvas canvas, Paint paint, float baselineY, int fragmentCount,
                                 float[] origins) {
        int totalGlyphs = 0;
        int totalSegments = 0;
        for (int f = 0; f < fragmentCount; f++) {
            final ShapedData data = mLookupShapes[f];
            totalGlyphs += data.glyphCount;
            totalSegments += data.segmentCount;
        }
        if (totalGlyphs <= 0 || totalGlyphs > MAX_GLYPHS
                || totalSegments > MAX_SEGMENTS) {
            return false;
        }
        final float[] scratchPositions = mScratchPositions;
        final int[] scratchGlyphIds = mScratchGlyphIds;
        int glyphTotal = 0;
        int flushStart = 0;
        Font flushFont = null;
        for (int f = 0; f < fragmentCount; f++) {
            final ShapedData data = mLookupShapes[f];
            final float originX = origins[f];
            for (int s = 0; s < data.segmentCount; s++) {
                final Font font = data.segmentFonts[s];
                if (flushFont == null) {
                    flushFont = font;
                    flushStart = glyphTotal;
                } else if (!flushFont.equals(font)) {
                    if (glyphTotal > flushStart) {
                        drawVisualGlyphs(canvas, paint, scratchGlyphIds, scratchPositions,
                            flushStart, flushStart * 2, glyphTotal - flushStart, flushFont);
                    }
                    flushFont = font;
                    flushStart = glyphTotal;
                }
                final int segmentStart = data.segmentGlyphStarts[s];
                final int segmentCount = data.segmentGlyphCounts[s];
                for (int g = 0; g < segmentCount; g++) {
                    final int source = segmentStart + g;
                    final int glyph = glyphTotal++;
                    scratchGlyphIds[glyph] = data.glyphIds[source];
                    scratchPositions[glyph * 2] =
                        originX + data.glyphPositions[source * 2];
                    scratchPositions[glyph * 2 + 1] =
                        baselineY + data.glyphPositions[source * 2 + 1];
                }
            }
        }
        if (flushFont != null && glyphTotal > flushStart) {
            drawVisualGlyphs(canvas, paint, scratchGlyphIds, scratchPositions, flushStart,
                flushStart * 2, glyphTotal - flushStart, flushFont);
        }
        return true;
    }

    private void drawVisualGlyphs(Canvas canvas, Paint paint, int[] glyphIds,
                                  float[] positions, int glyphOffset, int positionOffset,
                                  int glyphCount, Font font) {
        final int token = profiler.begin(EmojiRenderProfiler.CACHE_DRAW_GLYPHS);
        try {
            canvas.drawGlyphs(glyphIds, glyphOffset, positions, positionOffset, glyphCount,
                font, paint);
        } finally {
            profiler.end(token);
        }
        mGlyphDrawCalls++;
        mGlyphCount += glyphCount;
        profiler.increment(EmojiRenderProfiler.COUNTER_VISUAL_DRAW_CALLS);
        profiler.addCounter(EmojiRenderProfiler.COUNTER_VISUAL_DRAW_GLYPHS, glyphCount);
    }

    private boolean replayNatural(Canvas canvas, Batch b, int fragmentCount) {
        int totalGlyphs = 0;
        int totalSegments = 0;
        for (int f = 0; f < fragmentCount; f++) {
            final ShapedData data = mLookupShapes[f];
            totalGlyphs += data.glyphCount;
            totalSegments += data.segmentCount;
        }
        if (totalGlyphs <= 0 || totalGlyphs > MAX_GLYPHS || totalSegments > MAX_SEGMENTS) {
            return false;
        }
        final float[] scratch = mScratchPositions;
        for (int f = 0; f < fragmentCount; f++) {
            final ShapedData data = mLookupShapes[f];
            final int prepToken = profiler.begin(EmojiRenderProfiler.CACHE_REPLAY_PREP);
            final float originX;
            final float fitScale;
            try {
                originX = naturalFragmentLeft(b.batchOriginX, b.fragmentColumns[f],
                    b.cellWidth);
                fitScale = TerminalRenderer.runTextScale(b.cellWidth,
                    b.fragmentSpanColumns[f], b.fragmentTextColumns[f], 0f, data.advance,
                    false, true, b.cellFitted);
            } finally {
                profiler.end(prepToken);
            }
            final boolean scaled = fitScale != 1f;
            if (scaled) {
                final int transformToken =
                    profiler.begin(EmojiRenderProfiler.CACHE_CANVAS_TRANSFORM);
                try {
                    canvas.save();
                    canvas.translate(originX, 0f);
                    canvas.scale(fitScale, 1f);
                } finally {
                    profiler.end(transformToken);
                }
            }
            final float baseX = scaled ? 0f : originX;
            for (int s = 0; s < data.segmentCount; s++) {
                final int segmentStart = data.segmentGlyphStarts[s];
                final int segmentCount = data.segmentGlyphCounts[s];
                for (int g = 0, p = 0; g < segmentCount; g++) {
                    final int glyph = segmentStart + g;
                    scratch[p] = baseX + data.glyphPositions[glyph * 2];
                    scratch[p + 1] = b.baselineY + data.glyphPositions[glyph * 2 + 1];
                    p += 2;
                }
                final int drawToken = profiler.begin(EmojiRenderProfiler.CACHE_DRAW_GLYPHS);
                try {
                    canvas.drawGlyphs(data.glyphIds, segmentStart, scratch, 0, segmentCount,
                        data.segmentFonts[s], b.paint);
                } finally {
                    profiler.end(drawToken);
                }
                mGlyphDrawCalls++;
                mGlyphCount += segmentCount;
            }
            if (scaled) {
                final int transformToken =
                    profiler.begin(EmojiRenderProfiler.CACHE_CANVAS_TRANSFORM);
                try {
                    canvas.restore();
                } finally {
                    profiler.end(transformToken);
                }
            }
        }
        return true;
    }

    @Override
    void clear() {
        for (int i = 0; i < SLOT_COUNT; i++) {
            final Entry entry = mBuckets[i];
            if (entry != null) {
                entry.cancelled = true;
            }
            mBuckets[i] = null;
        }
        for (int i = 0; i < BUCKET_COUNT; i++) {
            mLengths[i] = 0;
        }
        for (int i = 0; i < mLookupShapes.length; i++) {
            mLookupShapes[i] = null;
        }
    }
}
