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
 * entry across rows, scroll positions, renderer instances and terminal sessions.</p>
 *
 * <p>The shaped-entry table is process-wide and bounded. All cache decisions still live on the
 * calling render thread (the live terminal views all share the UI thread; background overview
 * rasterizers call their own renderers on worker threads), so the shared table is guarded by one
 * short lock while the glyph data itself is immutable and published through a volatile field. A
 * lookup is otherwise a plain read: a ready entry replays its glyphs through
 * {@link Canvas#drawGlyphs}, while a missing or not-yet-shaped fragment leaves the caller on the
 * legacy path for this frame and is placed on one bounded queue for the single background cache
 * thread. The background thread only shapes the requested fragment and publishes its immutable
 * glyph data into that entry; it never looks up cache presence, never draws and never touches
 * renderer state. There is no completion queue and no UI-thread install step: the next lookup
 * simply sees the published entry.</p>
 */
@RequiresApi(Build.VERSION_CODES.S)
final class EmojiBatchShapedCacheV31 extends EmojiBatchShapedCache {

    /**
     * Bounded shared fragment table: 4096 buckets x 8 LRU slots = 32768 entries. A dense emoji
     * screen holds thousands of distinct fragments, so a 4096-entry table thrashed (evicting
     * almost every shaped fragment before it could be reused). Only populated slots allocate
     * entries; the table itself is just a reference array. Because the table is shared by every
     * terminal session, the cached shaped fragments are warmed once for the whole process.
     */
    private static final int BUCKET_COUNT = 4096;
    private static final int BUCKET_SIZE = 8;
    private static final int BUCKET_MASK = BUCKET_COUNT - 1;
    private static final int SLOT_COUNT = BUCKET_COUNT * BUCKET_SIZE;

    /**
     * Immutable shaped fragment data, published through {@link Entry#data}. Once non-null it is
     * never mutated, so any calling thread can read it after the single volatile read that
     * observed its publication.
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
     * Shaping paint and its fixed shape properties for one renderer configuration. Entries keep
     * a reference to this small object instead of the cache handle or renderer, so a shared
     * table entry never pins renderer state or scratch buffers.
     */
    private static final class ShapingProfile {
        final Paint paint;
        final int scaleXBits;
        final int textSizeBits;

        ShapingProfile(Paint shapePaint) {
            this.paint = shapePaint;
            this.scaleXBits = Float.floatToRawIntBits(shapePaint.getTextScaleX());
            this.textSizeBits = Float.floatToRawIntBits(shapePaint.getTextSize());
        }
    }

    /**
     * One cache key plus its published result. Key fields are final and survive after eviction,
     * because a queued background job may still reference an entry the shared table already
     * dropped; that job sees {@link #cancelled} and skips publication, and the entry is reclaimed
     * by the garbage collector.
     */
    private static final class Entry {
        final long configHash;
        final long hash;
        final int mode;
        final int textLength;
        final char[] text;
        final ShapingProfile profile;
        /** Guarded by {@link #TABLE_LOCK}: a background shape request was accepted. */
        volatile boolean requested;
        /** Profiler that requested the current queued job; immutable while queued. */
        volatile EmojiRenderProfiler pendingProfiler;
        /** Set by the caller that evicts or clears the entry. */
        volatile boolean cancelled;
        /** Null until the background cache thread publishes a shaped result or rejection. */
        volatile ShapedData data;

        Entry(long configHash, long hash, int mode, ShapingProfile profile, char[] source,
              int start, int count) {
            this.configHash = configHash;
            this.hash = hash;
            this.mode = mode;
            this.textLength = count;
            this.text = new char[count];
            System.arraycopy(source, start, this.text, 0, count);
            this.profile = profile;
        }
    }

    /** Guards every mutation and lookup of the process-wide shaped fragment table. */
    private static final Object TABLE_LOCK = new Object();
    private static final Entry[] sBuckets = new Entry[SLOT_COUNT];
    private static final byte[] sLengths = new byte[BUCKET_COUNT];
    private static final AtomicLong sHits = new AtomicLong();
    private static final AtomicLong sSeen = new AtomicLong();
    private static final AtomicLong sPromoted = new AtomicLong();
    private static final AtomicLong sRejected = new AtomicLong();
    private static final AtomicLong sEvictions = new AtomicLong();
    private static final AtomicLong sGlyphDrawCalls = new AtomicLong();
    private static final AtomicLong sGlyphCount = new AtomicLong();

    private final ShapingProfile mShapeProfile;
    /** Batch-sized scratch arrays, reused by one renderer across lookups and replays. */
    private final Entry[] mLookupEntries = new Entry[MAX_FRAGMENTS];
    private final ShapedData[] mLookupShapes = new ShapedData[MAX_FRAGMENTS];
    private final float[] mScratchOrigins = new float[MAX_FRAGMENTS];
    private final float[] mScratchPositions = new float[MAX_GLYPHS * 2];
    private final int[] mScratchGlyphIds = new int[MAX_GLYPHS];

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
        return "seen=" + sSeen.get()
            + " promoted=" + sPromoted.get()
            + " hits=" + sHits.get()
            + " rejected=" + sRejected.get()
            + " evictions=" + sEvictions.get()
            + " drawGlyphs=" + sGlyphDrawCalls.get()
            + " glyphs=" + sGlyphCount.get();
    }

    EmojiBatchShapedCacheV31(long configHash, EmojiRenderProfiler profiler, Paint shapingPaint) {
        super(configHash, profiler);
        mShapeProfile = new ShapingProfile(shapingPaint);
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
            final EmojiRenderProfiler profiler = entry.pendingProfiler;
            if (entry.cancelled) {
                if (profiler != null) {
                    profiler.addAsyncCounter(
                        EmojiRenderProfiler.COUNTER_VISUAL_SHAPE_RESULTS_STALE, 1);
                }
                continue;
            }
            if (entry.data != null || profiler == null) {
                continue;
            }
            final long totalStart = System.nanoTime();
            timing.reset();
            final ShapedData data = shapeEntry(entry, timing);
            final long totalNanos = Math.max(0L, System.nanoTime() - totalStart);
            publishShapeResult(entry, data, timing, totalNanos, profiler);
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
        final Paint paint = entry.profile.paint;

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
                if (runFont == null || (runFont != font && !runFont.equals(font))) {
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
                                           long totalNanos, EmojiRenderProfiler profiler) {
        final long children = timing.shapeNanos + timing.extractNanos + timing.measureNanos;
        final long selfNanos = Math.max(0L, totalNanos - children);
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
            sRejected.incrementAndGet();
        } else {
            sPromoted.incrementAndGet();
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

    private static boolean matches(Entry entry, long configHash, int mode, char[] text,
                                   int start, int count) {
        if (entry.configHash != configHash || entry.mode != mode
                || entry.textLength != count) {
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

    /** Search and touch one bucket. Caller must hold {@link #TABLE_LOCK}. */
    private static Entry findEntryLocked(int bucket, long hash, long configHash, int mode,
                                         char[] text, int start, int count) {
        final int base = bucket * BUCKET_SIZE;
        final int length = sLengths[bucket];
        for (int i = length - 1; i >= 0; i--) {
            final int slot = base + i;
            final Entry entry = sBuckets[slot];
            if (entry.hash != hash || !matches(entry, configHash, mode, text, start, count)) {
                continue;
            }
            if (i != length - 1) {
                System.arraycopy(sBuckets, slot + 1, sBuckets, slot, length - 1 - i);
                sBuckets[base + length - 1] = entry;
            }
            return entry;
        }
        return null;
    }

    /**
     * Find or create an entry under a table lock the caller already holds. The caller has
     * already computed the bucket; the lookup is therefore never repeated for the same key.
     */
    private Entry getOrCreateEntryLocked(int bucket, long hash, int mode, char[] text,
                                         int start, int count) {
        final long config = configHash;
        final Entry existing = findEntryLocked(bucket, hash, config, mode, text, start, count);
        if (existing != null) {
            return existing;
        }
        final int token = profiler.begin(EmojiRenderProfiler.CACHE_RECORD);
        try {
            final Entry created =
                new Entry(config, hash, mode, mShapeProfile, text, start, count);
            insertLocked(bucket, created);
            return created;
        } finally {
            profiler.end(token);
        }
    }

    /** Get a shared entry, creating it on the first sight of this fragment key. */
    private Entry getOrCreateEntry(long hash, int mode, char[] text, int start, int count) {
        final long config = configHash;
        final int bucket = bucketIndex(hash);
        synchronized (TABLE_LOCK) {
            final Entry existing = findEntryLocked(bucket, hash, config, mode, text, start,
                count);
            if (existing != null) {
                return existing;
            }
        }
        final int token = profiler.begin(EmojiRenderProfiler.CACHE_RECORD);
        try {
            final Entry created =
                new Entry(config, hash, mode, mShapeProfile, text, start, count);
            synchronized (TABLE_LOCK) {
                final Entry existing = findEntryLocked(bucket, hash, config, mode, text, start,
                    count);
                if (existing != null) {
                    return existing;
                }
                insertLocked(bucket, created);
                return created;
            }
        } finally {
            profiler.end(token);
        }
    }

    /**
     * Hand one missing fragment to the shared background cache thread immediately. The entry
     * stays in the table as its pending marker, so the next lookup knows not to request it again.
     */
    private void requestShape(Entry entry) {
        ensureWorkerStarted();
        final boolean queued;
        synchronized (TABLE_LOCK) {
            if (entry.cancelled || entry.data != null || entry.requested) {
                return;
            }
            entry.requested = true;
            entry.pendingProfiler = profiler;
            queued = WORKER_QUEUE.offer(entry);
            if (!queued) {
                // Queue is full: keep the entry unrequested so a later frame can retry.
                entry.requested = false;
                entry.pendingProfiler = null;
            }
        }
        if (queued) {
            profiler.addCounter(EmojiRenderProfiler.COUNTER_VISUAL_SHAPE_JOBS_QUEUED, 1);
        } else {
            profiler.addCounter(EmojiRenderProfiler.COUNTER_VISUAL_SHAPE_JOBS_DROPPED, 1);
        }
    }

    /** Insert into one bucket of the shared table. Caller must hold {@link #TABLE_LOCK}. */
    private static void insertLocked(int bucket, Entry entry) {
        final int base = bucket * BUCKET_SIZE;
        final int length = sLengths[bucket];
        if (length < BUCKET_SIZE) {
            sBuckets[base + length] = entry;
            sLengths[bucket] = (byte) (length + 1);
            return;
        }
        final Entry evicted = sBuckets[base];
        if (evicted != null) {
            // A queued job for the evicted entry is no longer useful; the worker skips it.
            evicted.cancelled = true;
        }
        System.arraycopy(sBuckets, base + 1, sBuckets, base, BUCKET_SIZE - 1);
        sBuckets[base + BUCKET_SIZE - 1] = entry;
        sEvictions.incrementAndGet();
    }

    private boolean shapePropertiesMatch(int skewBits, int scaleXBits, int textSizeBits,
                                         boolean fakeBold) {
        // Batchable emoji use the neutral normal-style paint; the cache-owned shaping paint is
        // an exact clone of that renderer paint. Reject anything else to keep legacy parity.
        return skewBits == 0
            && !fakeBold
            && scaleXBits == mShapeProfile.scaleXBits
            && textSizeBits == mShapeProfile.textSizeBits;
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
            final Entry[] pendingEntries = mLookupEntries;
            int pendingCount = 0;
            boolean anyRejected = false;
            // One table lock covers the whole batch instead of one lock acquisition per
            // fragment; creating a missing entry happens under the same lock, without the
            // old unlock/allocate/relock double lookup. Reading the published result in
            // the same pass avoids a second walk over every hit fragment.
            synchronized (TABLE_LOCK) {
                for (int f = 0; f < fragmentCount; f++) {
                    final int offset = fragmentOffset + f * FRAGMENT_STRIDE;
                    final int relativeStart = fragments[offset + FRAGMENT_START];
                    final int count = fragments[offset + FRAGMENT_CHAR_COUNT];
                    final int start = b.textStart + relativeStart;
                    final long hash = b.fragmentHashes[fragmentBase + f];
                    final Entry entry = getOrCreateEntryLocked(bucketIndex(hash), hash,
                        MODE_VISUAL, b.text, start, count);
                    final ShapedData data = entry.data;
                    if (data == null) {
                        pendingEntries[pendingCount++] = entry;
                        mLookupShapes[f] = null;
                    } else {
                        if (data.rejected) {
                            anyRejected = true;
                        }
                        mLookupShapes[f] = data;
                    }
                }
            }
            for (int p = 0; p < pendingCount; p++) {
                final Entry entry = pendingEntries[p];
                if (!entry.requested) {
                    requestShape(entry);
                }
            }
            if (anyRejected) {
                return RESULT_REJECTED;
            }
            if (pendingCount != 0) {
                sSeen.incrementAndGet();
                return RESULT_SEEN;
            }
        } finally {
            profiler.end(lookupToken);
        }
        final int replayToken = profiler.begin(EmojiRenderProfiler.CACHE_REPLAY);
        final boolean drawn;
        try {
            final float[] origins = mScratchOrigins;
            int totalGlyphs = 0;
            int totalSegments = 0;
            final int prepToken = profiler.begin(EmojiRenderProfiler.CACHE_REPLAY_PREP);
            try {
                final int[] fragments = b.fragments;
                final int fragmentOffset = b.fragmentOffset;
                for (int f = 0; f < fragmentCount; f++) {
                    final int offset = fragmentOffset + f * FRAGMENT_STRIDE;
                    final ShapedData data = mLookupShapes[f];
                    totalGlyphs += data.glyphCount;
                    totalSegments += data.segmentCount;
                    origins[f] = visualFragmentOriginX(b.batchOriginX,
                        fragments[offset + FRAGMENT_COLUMN],
                        fragments[offset + FRAGMENT_SPAN_COLUMNS],
                        b.cellWidth, data.advance);
                }
            } finally {
                profiler.end(prepToken);
            }
            drawn = replayVisual(canvas, b.paint, b.baselineY, fragmentCount, origins,
                totalGlyphs, totalSegments);
        } finally {
            profiler.end(replayToken);
        }
        if (!drawn) {
            return RESULT_REJECTED;
        }
        sHits.incrementAndGet();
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
                Entry entry = getOrCreateEntry(hash, mode, b.text, start, count);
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
                sSeen.incrementAndGet();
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
                int totalGlyphs = 0;
                int totalSegments = 0;
                final int prepToken = profiler.begin(EmojiRenderProfiler.CACHE_REPLAY_PREP);
                try {
                    for (int f = 0; f < fragmentCount; f++) {
                        final ShapedData data = mLookupShapes[f];
                        totalGlyphs += data.glyphCount;
                        totalSegments += data.segmentCount;
                        origins[f] = visualFragmentOriginX(b.batchOriginX,
                            b.fragmentColumns[f], b.fragmentSpanColumns[f], b.cellWidth,
                            data.advance);
                    }
                } finally {
                    profiler.end(prepToken);
                }
                drawn = replayVisual(canvas, b.paint, b.baselineY, fragmentCount, origins,
                    totalGlyphs, totalSegments);
            } else {
                drawn = replayNatural(canvas, b, fragmentCount);
            }
        } finally {
            profiler.end(replayToken);
        }
        if (!drawn) {
            return RESULT_REJECTED;
        }
        sHits.incrementAndGet();
        return RESULT_HIT;
    }

    private boolean replayVisual(Canvas canvas, Paint paint, float baselineY, int fragmentCount,
                                 float[] origins, int totalGlyphs, int totalSegments) {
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
            final int[] glyphIds = data.glyphIds;
            final float[] glyphPositions = data.glyphPositions;
            if (data.segmentCount == 1) {
                // A single-font fragment is the common case and needs no segment-index
                // indirection; the glyph values and arithmetic stay exactly the same.
                final Font font = data.segmentFonts[0];
                if (flushFont == null) {
                    flushFont = font;
                    flushStart = glyphTotal;
                } else if (flushFont != font && !flushFont.equals(font)) {
                    if (glyphTotal > flushStart) {
                        drawVisualGlyphs(canvas, paint, scratchGlyphIds, scratchPositions,
                            flushStart, flushStart * 2, glyphTotal - flushStart, flushFont);
                    }
                    flushFont = font;
                    flushStart = glyphTotal;
                }
                final int glyphCount = data.glyphCount;
                int glyph = glyphTotal;
                int positionIndex = glyph * 2;
                for (int g = 0, source = 0; g < glyphCount; g++, source += 2) {
                    scratchGlyphIds[glyph++] = glyphIds[g];
                    scratchPositions[positionIndex++] = originX + glyphPositions[source];
                    scratchPositions[positionIndex++] = baselineY + glyphPositions[source + 1];
                }
                glyphTotal = glyph;
                continue;
            }
            for (int s = 0; s < data.segmentCount; s++) {
                final Font font = data.segmentFonts[s];
                if (flushFont == null) {
                    flushFont = font;
                    flushStart = glyphTotal;
                } else if (flushFont != font && !flushFont.equals(font)) {
                    if (glyphTotal > flushStart) {
                        drawVisualGlyphs(canvas, paint, scratchGlyphIds, scratchPositions,
                            flushStart, flushStart * 2, glyphTotal - flushStart, flushFont);
                    }
                    flushFont = font;
                    flushStart = glyphTotal;
                }
                final int segmentStart = data.segmentGlyphStarts[s];
                final int segmentCount = data.segmentGlyphCounts[s];
                int glyph = glyphTotal;
                int positionIndex = glyph * 2;
                for (int g = 0, source = segmentStart; g < segmentCount; g++, source++) {
                    scratchGlyphIds[glyph++] = glyphIds[source];
                    scratchPositions[positionIndex++] = originX + glyphPositions[source * 2];
                    scratchPositions[positionIndex++] =
                        baselineY + glyphPositions[source * 2 + 1];
                }
                glyphTotal = glyph;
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
        sGlyphDrawCalls.incrementAndGet();
        sGlyphCount.addAndGet(glyphCount);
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
                sGlyphDrawCalls.incrementAndGet();
                sGlyphCount.addAndGet(segmentCount);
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
        synchronized (TABLE_LOCK) {
            for (int i = 0; i < SLOT_COUNT; i++) {
                final Entry entry = sBuckets[i];
                if (entry != null) {
                    entry.cancelled = true;
                }
                sBuckets[i] = null;
            }
            for (int i = 0; i < BUCKET_COUNT; i++) {
                sLengths[i] = 0;
            }
        }
        for (int i = 0; i < mLookupEntries.length; i++) {
            mLookupEntries[i] = null;
            mLookupShapes[i] = null;
        }
    }
}
