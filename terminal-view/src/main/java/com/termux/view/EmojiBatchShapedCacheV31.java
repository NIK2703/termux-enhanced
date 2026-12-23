package com.termux.view;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.fonts.Font;
import android.graphics.text.PositionedGlyphs;
import android.graphics.text.TextRunShaper;
import android.os.Build;
import android.os.Process;

import androidx.annotation.RequiresApi;

import java.util.HashMap;
import java.util.concurrent.ArrayBlockingQueue;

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

    /**
     * Marker in a batch's scratch shape slots for fragments whose pending entry token was
     * reused from the row plan. It is never passed to replay because a pending fragment forces
     * the batch to return before replay.
     */
    private static final ShapedData PENDING_SHAPE = new ShapedData(false, 0, null, null, 0f, 0,
        null, null, null);

    /** Guards every mutation and lookup of the process-wide shaped fragment table. */
    private static final Object TABLE_LOCK = new Object();
    /** Guarded by {@link #TABLE_LOCK}; null until the first insertion after a trim. */
    private static Entry[] sBuckets;
    private static byte[] sLengths;

    private final ShapingProfile mShapeProfile;
    /** Batch-sized scratch arrays, reused by one renderer across lookups and replays. */
    private final Entry[] mLookupEntries = new Entry[MAX_FRAGMENTS];
    private final ShapedData[] mLookupShapes = new ShapedData[MAX_FRAGMENTS];
    private final long[] mLookupHashes = new long[MAX_FRAGMENTS];
    private final float[] mScratchPositions = new float[MAX_GLYPHS * 2];
    private final int[] mScratchGlyphIds = new int[MAX_GLYPHS];
    /**
     * Direct-mapped front cache for resolved fragment entries. Shared by the view's renderers;
     * matching the full key still serves immutable glyph data without taking
     * {@link #TABLE_LOCK}. Direct-mapped and bounded; a collision falls through to the shared
     * table.
     */
    private static final int FRONT_MASK = FrontCache.SIZE - 1;
    private final FrontCache mFrontCache;

    private static final int WORKER_QUEUE_LIMIT = 1024;
    private static final ArrayBlockingQueue<Entry> WORKER_QUEUE =
        new ArrayBlockingQueue<>(WORKER_QUEUE_LIMIT);
    private static volatile boolean sWorkerStarted;
    /**
     * Canonical Font instances, touched only by the single shaping worker. Equal fonts returned
     * as distinct objects by separate shaping calls are mapped to one instance so replay merges
     * adjacent segments with a reference check instead of a native equality call per fragment.
     * Bounded so a pathological stream of distinct runtime fonts cannot grow it without limit.
     */
    private static final int MAX_CANONICAL_FONTS = 64;
    private static final HashMap<Font, Font> sCanonicalFonts = new HashMap<>();

    EmojiBatchShapedCacheV31(long configHash, Paint shapingPaint, FrontCache frontCache) {
        super(configHash);
        mShapeProfile = new ShapingProfile(shapingPaint);
        mFrontCache = frontCache;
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
        for (;;) {
            final Entry entry;
            try {
                entry = WORKER_QUEUE.take();
            } catch (InterruptedException e) {
                continue;
            }
            if (entry.cancelled || entry.data != null) {
                continue;
            }
            final ShapedData data = shapeEntry(entry);
            publishShapeResult(entry, data);
        }
    }

    private static int bucketIndex(long hash) {
        final long mixed = hash ^ (hash >>> 32);
        return (int) mixed & BUCKET_MASK;
    }

    private static int frontIndex(long hash) {
        final long mixed = hash ^ (hash >>> 32);
        return (int) mixed & FRONT_MASK;
    }

    /** Return an equal shared Font instance when one is known, bounded by MAX_CANONICAL_FONTS. */
    private static Font canonicalFont(Font font) {
        final Font existing = sCanonicalFonts.get(font);
        if (existing != null) {
            return existing;
        }
        if (sCanonicalFonts.size() < MAX_CANONICAL_FONTS) {
            sCanonicalFonts.put(font, font);
        }
        return font;
    }

    /** Shape one fragment into immutable glyph data. Never reads or mutates cache state. */
    private static ShapedData shapeEntry(Entry entry) {
        final char[] text = entry.text;
        final int count = entry.textLength;
        final Paint paint = entry.profile.paint;

        final PositionedGlyphs shaped;
        try {
            shaped = TextRunShaper.shapeTextRun(
                text, 0, count, 0, count, 0f, 0f, false, paint);
        } catch (RuntimeException e) {
            return ShapedData.REJECTED;
        }
        final int glyphCount = shaped.glyphCount();
        if (glyphCount <= 0 || glyphCount > MAX_GLYPHS) {
            return ShapedData.REJECTED;
        }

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
                final Font canonical = canonicalFont(font);
                if (runFont == null || (runFont != canonical && !runFont.equals(canonical))) {
                    if (segmentCount >= MAX_SEGMENTS) {
                        rejected = true;
                        break;
                    }
                    segmentStarts[segmentCount] = i;
                    segmentCounts[segmentCount] = 1;
                    segmentFonts[segmentCount] = canonical;
                    segmentCount++;
                    runFont = canonical;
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
        if (rejected) {
            return ShapedData.REJECTED;
        }

        final float advance;
        try {
            // Same value measureRunWidth() returns for a zero-spacing shaping paint.
            advance = paint.getRunAdvance(text, 0, count, 0, count, false, count);
        } catch (RuntimeException e) {
            return ShapedData.REJECTED;
        }
        if (!Float.isFinite(advance)) {
            return ShapedData.REJECTED;
        }
        return new ShapedData(false, glyphCount, glyphIds, glyphPositions, advance, segmentCount,
            segmentStarts, segmentCounts, segmentFonts);
    }

    /** Publish the shaped data into its entry. */
    private static void publishShapeResult(Entry entry, ShapedData data) {
        if (entry.cancelled) {
            // Evicted or cleared while shaping: the work happened, but nothing should observe it.
            return;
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
        if (sBuckets == null) {
            return null;
        }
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
        final Entry created = new Entry(config, hash, mode, mShapeProfile, text, start, count);
        insertLocked(bucket, created);
        return created;
    }

    /**
     * Mark and enqueue pending entries for background shaping. The table lock is held only to
     * reserve each entry; the bounded queue offer happens outside it, so the queue's own lock can
     * never be acquired while the global table lock is held. A full queue leaves the entry
     * unrequested so a later frame can retry.
     */
    private static void requestPendingShapes(Entry[] pending, int count) {
        if (count == 0) {
            return;
        }
        // Fast path for a batch that is still waiting on an earlier request: skip the table lock
        // entirely when every pending entry is already requested or already shaped.
        boolean anyToRequest = false;
        for (int i = 0; i < count; i++) {
            final Entry entry = pending[i];
            if (!entry.cancelled && entry.data == null && !entry.requested) {
                anyToRequest = true;
                break;
            }
        }
        if (!anyToRequest) {
            for (int i = 0; i < count; i++) {
                pending[i] = null;
            }
            return;
        }
        ensureWorkerStarted();
        int accepted = 0;
        synchronized (TABLE_LOCK) {
            for (int i = 0; i < count; i++) {
                final Entry entry = pending[i];
                if (!entry.cancelled && entry.data == null && !entry.requested) {
                    entry.requested = true;
                    pending[accepted++] = entry;
                }
            }
        }
        for (int i = 0; i < accepted; i++) {
            final Entry entry = pending[i];
            pending[i] = null;
            if (entry.cancelled) {
                continue;
            }
            if (!WORKER_QUEUE.offer(entry)) {
                synchronized (TABLE_LOCK) {
                    entry.requested = false;
                }
            }
        }
        for (int i = accepted; i < count; i++) {
            pending[i] = null;
        }
    }

    /**
     * Drop every cached fragment and its bucket arrays under full memory pressure; the next
     * insertion reallocates the table lazily. Queued or in-progress entries are marked cancelled
     * so the shaping worker skips them; the queue is intentionally left for the worker to drain,
     * and the worker-owned canonical-font map is not touched from this thread.
     */
    static void trimSharedCache() {
        synchronized (TABLE_LOCK) {
            final Entry[] buckets = sBuckets;
            if (buckets != null) {
                for (int i = 0; i < SLOT_COUNT; i++) {
                    final Entry entry = buckets[i];
                    if (entry != null) {
                        entry.cancelled = true;
                    }
                }
            }
            sBuckets = null;
            sLengths = null;
        }
    }

    /** Insert into one bucket of the shared table. Caller must hold {@link #TABLE_LOCK}. */
    private static void insertLocked(int bucket, Entry entry) {
        if (sBuckets == null) {
            sBuckets = new Entry[SLOT_COUNT];
            sLengths = new byte[BUCKET_COUNT];
        }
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
        return drawOrShapeBatchInner(canvas, b, true);
    }

    @Override
    int drawOrShape(Canvas canvas, Batch b, boolean allowAdmission) {
        return drawOrShapeBatchInner(canvas, b, allowAdmission);
    }

    @Override
    int drawOrShape(Canvas canvas, PreparedBatch b) {
        return drawOrShapePrepared(canvas, b, true);
    }

    @Override
    int drawOrShape(Canvas canvas, PreparedBatch b, boolean allowAdmission) {
        return drawOrShapePrepared(canvas, b, allowAdmission);
    }

    @Override
    boolean replayPreparedVisual(Canvas canvas, Paint paint, float baselineY, int fragmentCount,
                                 Object[] resolvedFragments, int fragmentBase, float batchOriginX,
                                 float cellWidth, int[] fragments, int columnOffset,
                                 int columnStride, int[] spanColumns, int spanOffset,
                                 int spanStride, int totalGlyphs, int totalSegments) {
        if (resolvedFragments == null
                || resolvedFragments.length < fragmentBase + fragmentCount) {
            return false;
        }
        return replayVisual(canvas, paint, baselineY, fragmentCount, resolvedFragments,
            fragmentBase, batchOriginX, cellWidth, fragments, columnOffset, columnStride,
            spanColumns, spanOffset, spanStride, totalGlyphs, totalSegments);
    }

    private int drawOrShapePrepared(Canvas canvas, PreparedBatch b, boolean allowAdmission) {
        final int textCount = b.textCount;
        final int fragmentCount = b.fragmentCount;
        if (b.text == null || textCount <= 0 || fragmentCount <= 0 || b.fragments == null
                || b.fragmentHashes == null || b.fragmentOffset < 0
                || b.fragmentOffset % FRAGMENT_STRIDE != 0
                || b.fragments.length < b.fragmentOffset + fragmentCount * FRAGMENT_STRIDE
                || b.fragmentHashes.length < b.fragmentOffset / FRAGMENT_STRIDE + fragmentCount
                || textCount > MAX_CHARS || fragmentCount > MAX_FRAGMENTS
                || b.paint == null) {
            return RESULT_REJECTED;
        }
        if (!shapePropertiesMatch(b.skewBits, b.scaleXBits, b.textSizeBits, b.fakeBold)) {
            return RESULT_LEGACY;
        }
        final int[] fragments = b.fragments;
        final int fragmentOffset = b.fragmentOffset;
        final int fragmentBase = fragmentOffset / FRAGMENT_STRIDE;
        final Object[] resolvedFragments = b.resolvedFragments;
        final boolean hasResolved = resolvedFragments != null
            && resolvedFragments.length >= fragmentBase + fragmentCount;
        // Steady-state rows carry the aggregate computed when every fragment first resolved.
        // A ready batch can replay directly from the resolved tokens without rescanning them
        // for totals or rejected entries; a rejected batch keeps its legacy fallback decision.
        if (hasResolved && b.resolvedGlyphTotal >= 0) {
            final boolean drawn = replayVisual(canvas, b.paint, b.baselineY, fragmentCount,
                resolvedFragments, fragmentBase, b.batchOriginX, b.cellWidth,
                fragments, fragmentOffset + FRAGMENT_COLUMN, FRAGMENT_STRIDE,
                fragments, fragmentOffset + FRAGMENT_SPAN_COLUMNS, FRAGMENT_STRIDE,
                b.resolvedGlyphTotal, b.resolvedSegmentTotal);
            if (!drawn) {
                b.resolvedGlyphTotal = PREPARED_REJECTED;
                return RESULT_REJECTED;
            }
            return RESULT_HIT;
        }
        if (hasResolved && b.resolvedGlyphTotal == PREPARED_REJECTED) {
            return RESULT_REJECTED;
        }
        final Entry[] pendingEntries = mLookupEntries;
        final ShapedData[] shapes = mLookupShapes;
        int requestCount = 0;
        int totalGlyphs = 0;
        int totalSegments = 0;
        boolean anyRejected = false;
        boolean anyUnresolved = false;
        boolean anyPending = false;
        boolean anyUnavailable = false;
        // Fast path: the row plan remembers the immutable shaped data of every fragment it has
        // already resolved. A steady-state replay reads those references directly instead of
        // probing the process-wide table and comparing every fragment's text under its lock.
        // Glyph totals are accumulated in the same pass, so a hit needs no second walk over
        // the fragments; origins are resolved in order during replay.
        if (hasResolved) {
            for (int f = 0; f < fragmentCount; f++) {
                final int resolvedIndex = fragmentBase + f;
                final Object token = resolvedFragments[resolvedIndex];
                if (token instanceof ShapedData) {
                    final ShapedData data = (ShapedData) token;
                    if (data.rejected) {
                        anyRejected = true;
                    }
                    shapes[f] = data;
                    totalGlyphs += data.glyphCount;
                    totalSegments += data.segmentCount;
                    continue;
                }
                if (token instanceof Entry) {
                    // Keep the pending table entry in the row plan while the background worker
                    // shapes it. The token already carries the full key, so later frames do not
                    // re-enter the global table lock and compare every pending fragment's text
                    // again just to recover the same entry. A cancelled entry was evicted or
                    // trimmed and must be looked up fresh (its result will never be published).
                    final Entry pending = (Entry) token;
                    final ShapedData data = pending.data;
                    if (data != null) {
                        resolvedFragments[resolvedIndex] = data;
                        if (!pending.cancelled) {
                            mFrontCache.put(frontIndex(pending.hash), pending);
                        }
                        shapes[f] = data;
                        if (data.rejected) {
                            anyRejected = true;
                        }
                        totalGlyphs += data.glyphCount;
                        totalSegments += data.segmentCount;
                        continue;
                    }
                    if (pending.cancelled) {
                        resolvedFragments[resolvedIndex] = null;
                    } else {
                        shapes[f] = PENDING_SHAPE;
                        if (allowAdmission) {
                            anyPending = true;
                            if (!pending.requested) {
                                pendingEntries[requestCount++] = pending;
                            }
                        } else {
                            // A shape requested before the drag may still complete; do not
                            // enqueue a new request while admission is suppressed.
                            anyUnavailable = true;
                        }
                        continue;
                    }
                }
                // A rebuilt row has fresh null tokens for fragments it may already have shaped
                // and resolved in an earlier row. Check the lock-free front cache with the full
                // key before falling through to the shared table.
                final int offset = fragmentOffset + f * FRAGMENT_STRIDE;
                final int start = b.textStart + fragments[offset + FRAGMENT_START];
                final int count = fragments[offset + FRAGMENT_CHAR_COUNT];
                final long hash = b.fragmentHashes[fragmentBase + f];
                final Entry front = (Entry) mFrontCache.get(frontIndex(hash));
                if (front != null && front.hash == hash) {
                    final ShapedData data = front.data;
                    if (data != null
                            && matches(front, configHash, MODE_VISUAL, b.text, start, count)) {
                        shapes[f] = data;
                        if (data.rejected) {
                            anyRejected = true;
                        }
                        totalGlyphs += data.glyphCount;
                        totalSegments += data.segmentCount;
                        resolvedFragments[resolvedIndex] = data;
                        continue;
                    }
                }
                shapes[f] = null;
                anyUnresolved = true;
            }
        } else {
            for (int f = 0; f < fragmentCount; f++) {
                shapes[f] = null;
            }
            anyUnresolved = true;
        }
        if (anyUnresolved) {
            // One table lock covers the whole batch instead of one lock acquisition per
            // fragment; creating a missing entry happens under the same lock, without the
            // old unlock/allocate/relock double lookup. Reading the published result in
            // the same pass avoids a second walk over every hit fragment.
            synchronized (TABLE_LOCK) {
                for (int f = 0; f < fragmentCount; f++) {
                    if (shapes[f] != null) {
                        continue;
                    }
                    final int offset = fragmentOffset + f * FRAGMENT_STRIDE;
                    final int relativeStart = fragments[offset + FRAGMENT_START];
                    final int count = fragments[offset + FRAGMENT_CHAR_COUNT];
                    final int start = b.textStart + relativeStart;
                    final long hash = b.fragmentHashes[fragmentBase + f];
                    final Entry entry;
                    if (allowAdmission) {
                        entry = getOrCreateEntryLocked(bucketIndex(hash), hash,
                            MODE_VISUAL, b.text, start, count);
                    } else {
                        entry = findEntryLocked(bucketIndex(hash), hash, configHash,
                            MODE_VISUAL, b.text, start, count);
                    }
                    if (entry == null) {
                        anyUnavailable = true;
                        continue;
                    }
                    final ShapedData data = entry.data;
                    if (data == null) {
                        if (allowAdmission) {
                            anyPending = true;
                            if (!entry.requested) {
                                pendingEntries[requestCount++] = entry;
                            }
                            if (hasResolved) {
                                resolvedFragments[fragmentBase + f] = entry;
                            }
                        } else {
                            anyUnavailable = true;
                        }
                    } else {
                        mFrontCache.put(frontIndex(hash), entry);
                        if (data.rejected) {
                            anyRejected = true;
                        }
                        shapes[f] = data;
                        totalGlyphs += data.glyphCount;
                        totalSegments += data.segmentCount;
                        if (hasResolved) {
                            resolvedFragments[fragmentBase + f] = data;
                        }
                    }
                }
            }
        }
        if (requestCount > 0) {
            requestPendingShapes(pendingEntries, requestCount);
        }
        if (!anyPending && !anyUnavailable && hasResolved) {
            // Publish the aggregate back to the renderer so subsequent frames skip this walk.
            b.resolvedGlyphTotal = anyRejected ? PREPARED_REJECTED : totalGlyphs;
            b.resolvedSegmentTotal = totalSegments;
        }
        if (anyRejected) {
            return RESULT_REJECTED;
        }
        if (anyPending) {
            return RESULT_SEEN;
        }
        if (anyUnavailable) {
            // Admission is suppressed and at least one fragment is not cached yet. Leave the
            // row plan's aggregate unresolved instead of poisoning it with PREPARED_REJECTED.
            return RESULT_LEGACY;
        }
        final boolean drawn = replayVisual(canvas, b.paint, b.baselineY, fragmentCount,
            shapes, 0, b.batchOriginX, b.cellWidth,
            fragments, fragmentOffset + FRAGMENT_COLUMN, FRAGMENT_STRIDE,
            fragments, fragmentOffset + FRAGMENT_SPAN_COLUMNS, FRAGMENT_STRIDE,
            totalGlyphs, totalSegments);
        if (!drawn) {
            if (hasResolved) {
                b.resolvedGlyphTotal = PREPARED_REJECTED;
            }
            return RESULT_REJECTED;
        }
        return RESULT_HIT;
    }

    private int drawOrShapeBatchInner(Canvas canvas, Batch b, boolean allowAdmission) {
        final int textCount = b.textCount;
        final int fragmentCount = b.fragmentCount;
        if (b.text == null || textCount <= 0 || fragmentCount <= 0
                || textCount > MAX_CHARS || fragmentCount > MAX_FRAGMENTS
                || b.paint == null) {
            return RESULT_REJECTED;
        }
        if (!shapePropertiesMatch(b.skewBits, b.scaleXBits, b.textSizeBits, b.fakeBold)) {
            return RESULT_LEGACY;
        }
        final int mode = b.mode;
        // Hash outside the table lock so only lookup, LRU touch and insertion are serialized.
        final long[] hashes = mLookupHashes;
        final long hashBase = hashFragmentBase(configHash, mode, b.skewBits, b.scaleXBits,
            b.textSizeBits, b.fakeBold);
        for (int f = 0; f < fragmentCount; f++) {
            hashes[f] = hashFragmentFromBase(hashBase, b.text, b.fragmentStarts[f],
                b.fragmentCharCounts[f]);
        }
        final Entry[] pendingEntries = mLookupEntries;
        final ShapedData[] shapes = mLookupShapes;
        final boolean visualMode = mode == MODE_VISUAL;
        int pendingCount = 0;
        int totalGlyphs = 0;
        int totalSegments = 0;
        boolean anyRejected = false;
        boolean anyUnresolved = false;
        boolean anyUnavailable = false;
        // Probe the lock-free front cache before taking the shared table lock. A resolved batch
        // that repeats on later frames (natural emoji rows and legacy fallbacks) can replay
        // every fragment without global lock contention or a bucket search.
        for (int f = 0; f < fragmentCount; f++) {
            final int start = b.fragmentStarts[f];
            final int count = b.fragmentCharCounts[f];
            final long hash = hashes[f];
            final Entry front = (Entry) mFrontCache.get(frontIndex(hash));
            if (front != null && front.hash == hash) {
                final ShapedData data = front.data;
                if (data != null && matches(front, configHash, mode, b.text, start, count)) {
                    if (data.rejected) {
                        anyRejected = true;
                    }
                    shapes[f] = data;
                    if (visualMode) {
                        totalGlyphs += data.glyphCount;
                        totalSegments += data.segmentCount;
                    }
                    continue;
                }
            }
            shapes[f] = null;
            anyUnresolved = true;
        }
        if (anyUnresolved) {
            // One table lock covers the whole batch instead of one lock acquisition per
            // fragment; fragments already served by the front cache are skipped.
            synchronized (TABLE_LOCK) {
                for (int f = 0; f < fragmentCount; f++) {
                    if (shapes[f] != null) {
                        continue;
                    }
                    final int start = b.fragmentStarts[f];
                    final int count = b.fragmentCharCounts[f];
                    final long hash = hashes[f];
                    final Entry entry;
                    if (allowAdmission) {
                        entry = getOrCreateEntryLocked(bucketIndex(hash), hash, mode,
                            b.text, start, count);
                    } else {
                        entry = findEntryLocked(bucketIndex(hash), hash, configHash, mode,
                            b.text, start, count);
                    }
                    if (entry == null) {
                        anyUnavailable = true;
                        continue;
                    }
                    final ShapedData data = entry.data;
                    if (data == null) {
                        if (allowAdmission) {
                            pendingEntries[pendingCount++] = entry;
                        } else {
                            anyUnavailable = true;
                        }
                    } else {
                        mFrontCache.put(frontIndex(hash), entry);
                        if (data.rejected) {
                            anyRejected = true;
                        }
                        shapes[f] = data;
                        if (visualMode) {
                            totalGlyphs += data.glyphCount;
                            totalSegments += data.segmentCount;
                        }
                    }
                }
            }
        }
        if (pendingCount != 0) {
            requestPendingShapes(pendingEntries, pendingCount);
        }
        if (anyRejected) {
            return RESULT_REJECTED;
        }
        if (pendingCount != 0) {
            return RESULT_SEEN;
        }
        if (anyUnavailable) {
            return RESULT_LEGACY;
        }
        final boolean drawn;
        if (visualMode) {
            drawn = replayVisual(canvas, b.paint, b.baselineY, fragmentCount,
                mLookupShapes, 0, b.batchOriginX, b.cellWidth,
                b.fragmentColumns, 0, 1, b.fragmentSpanColumns, 0, 1,
                totalGlyphs, totalSegments);
        } else {
            drawn = replayNatural(canvas, b, fragmentCount);
        }
        if (!drawn) {
            return RESULT_REJECTED;
        }
        return RESULT_HIT;
    }

    private boolean replayVisual(Canvas canvas, Paint paint, float baselineY, int fragmentCount,
                                 Object[] shapes, int shapeBase, float batchOriginX,
                                 float cellWidth, int[] columns, int columnOffset,
                                 int columnStride, int[] spanColumns, int spanOffset,
                                 int spanStride, int totalGlyphs, int totalSegments) {
        if (totalGlyphs <= 0 || totalGlyphs > MAX_GLYPHS
                || totalSegments > MAX_SEGMENTS) {
            return false;
        }
        final float[] scratchPositions = mScratchPositions;
        final int[] scratchGlyphIds = mScratchGlyphIds;
        int glyphTotal = 0;
        int flushStart = 0;
        Font flushFont = null;
        int shapeIndex = shapeBase;
        int columnIndex = columnOffset;
        int spanIndex = spanOffset;
        for (int f = 0; f < fragmentCount; f++,
                shapeIndex++, columnIndex += columnStride, spanIndex += spanStride) {
            final ShapedData data = (ShapedData) shapes[shapeIndex];
            final float originX = visualFragmentOriginX(batchOriginX,
                columns[columnIndex], spanColumns[spanIndex], cellWidth, data.advance);
            final int[] glyphIds = data.glyphIds;
            final float[] glyphPositions = data.glyphPositions;
            if (data.segmentCount == 1) {
                // A single-font fragment is the common case and needs no segment-index
                // indirection; the glyph values and arithmetic stay exactly the same.
                final Font font = data.segmentFonts[0];
                if (flushFont == null) {
                    flushFont = font;
                    flushStart = glyphTotal;
                } else if (flushFont != font) {
                    // shapeEntry() canonicalizes fonts on the shaping worker, so equal fonts
                    // share one instance and a reference mismatch is a real font change. If the
                    // bounded canonical table was full, equal distinct instances only split the
                    // draw into an extra segment, keeping the same glyph order and pixels.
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
                if (glyphCount == 1) {
                    // Most single-font emoji fragments shape to one glyph; avoid loop setup.
                    scratchGlyphIds[glyph] = glyphIds[0];
                    scratchPositions[positionIndex] = originX + glyphPositions[0];
                    scratchPositions[positionIndex + 1] = baselineY + glyphPositions[1];
                    glyphTotal = glyph + 1;
                    continue;
                }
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
                } else if (flushFont != font) {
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
                int sourcePosition = segmentStart * 2;
                for (int g = 0, source = segmentStart; g < segmentCount; g++, source++) {
                    scratchGlyphIds[glyph++] = glyphIds[source];
                    scratchPositions[positionIndex++] = originX + glyphPositions[sourcePosition];
                    scratchPositions[positionIndex++] =
                        baselineY + glyphPositions[sourcePosition + 1];
                    sourcePosition += 2;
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
        canvas.drawGlyphs(glyphIds, glyphOffset, positions, positionOffset, glyphCount,
            font, paint);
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
            final float originX = naturalFragmentLeft(b.batchOriginX, b.fragmentColumns[f],
                b.cellWidth);
            final float fitScale = TerminalRenderer.runTextScale(b.cellWidth,
                b.fragmentSpanColumns[f], b.fragmentTextColumns[f], 0f, data.advance,
                false, true, b.cellFitted);
            final boolean scaled = fitScale != 1f;
            if (scaled) {
                canvas.save();
                canvas.translate(originX, 0f);
                canvas.scale(fitScale, 1f);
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
                canvas.drawGlyphs(data.glyphIds, segmentStart, scratch, 0, segmentCount,
                    data.segmentFonts[s], b.paint);
            }
            if (scaled) {
                canvas.restore();
            }
        }
        return true;
    }

}
