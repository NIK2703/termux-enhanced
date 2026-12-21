package com.termux.view;

import android.graphics.Bitmap;
import android.util.Log;
import android.util.SparseArray;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.terminal.KittyImagePayloadStore;
import com.termux.terminal.ScreenSnapshot;
import com.termux.terminal.TerminalSession;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * Session-scoped decoded-bitmap cache for Kitty images.
 *
 * <p>One instance per {@link TerminalSession} is shared by the live terminal and the overview
 * cards, so the same raw payload is never decoded twice for the same target size. Decoding always
 * runs on {@link KittyImageDecoder}'s pool; this class only owns state and is touched on the main
 * thread. Entries are keyed by image id, validated by the image generation, and hold a full-size
 * bitmap plus per-bucket thumbnails. Thumbnails are decoded directly at the requested size, which
 * is what keeps a large image on a card from allocating a full-size bitmap.</p>
 *
 * <p>All bitmaps of a session share one LRU budget. Eviction drops the cache's reference only and
 * never recycles a bitmap, because a frame or a background raster may still be sampling it. Entries
 * are kept when an image leaves the viewport so scrolling back does not re-decode; the LRU budget,
 * not visibility, decides when they go. A small synchronous preview covers the first frame of an
 * image that has never been decoded, so a newly visible placement is not drawn blank while the
 * full-size decode runs in the background. When an image changes generation (a Kitty animation
 * frame or a redraw), the bitmap of the previous generation stays as a fallback until the new one
 * is decoded.</p>
 */
public final class TerminalImageCache {

    /** Decoded-bitmap budget for one session, live view and overview combined. */
    public static final int DEFAULT_MAX_BYTES = 32 * 1024 * 1024;

    private static final String LOG_TAG = "TermuxGhostty";
    private static final int METRICS_LOG_INTERVAL = 120;

    /** Bucket size for thumbnail sizes; keeps adjacent card sizes on one decode. */
    private static final int THUMBNAIL_BUCKET_STEP = 64;

    /**
     * A tiny synchronous preview makes a newly visible image appear in the same frame instead of
     * leaving its cells blank until the background full-size decode lands. It is a placeholder
     * only: the real bitmap replaces it as soon as the decoder posts back.
     */
    private static final int PREVIEW_MAX_DIMENSION = 128;
    private static final int PREVIEW_MAX_PIXELS = PREVIEW_MAX_DIMENSION * PREVIEW_MAX_DIMENSION;

    /**
     * Images at or below this pixel count are decoded synchronously during the reconcile pass.
     * Programs that re-transmit their graphics on every redraw (termvisage sends one image per
     * text line, without an image id, so every scroll frame creates brand new images) would
     * otherwise be drawn blank until the background decode lands. A frame-sized strip is tens of
     * thousands of pixels, which costs well under a millisecond.
     */
    private static final int SYNC_DECODE_MAX_PIXELS = 256 * 1024;

    /**
     * Pixel allowance for synchronous full-size decodes in one reconcile pass. A full screen of
     * per-line strips (the termvisage case) is a few million pixels, the same work the pre-
     * optimization renderer did inline. Anything above the allowance still gets a preview.
     */
    private static final int MAX_SYNC_PIXELS_PER_UPDATE = 4 * 1024 * 1024;

    /** Upper bound on remembered decode failures for malformed payloads. */
    private static final int MAX_FAILED_ENTRIES = 256;
    /** Bound pending/request bookkeeping so a pathological image storm cannot grow them forever. */
    private static final int MAX_PENDING_ENTRIES = 1024;
    private static final int MAX_REQUESTED_PAYLOADS = 1024;

    private static final Map<TerminalSession, TerminalImageCache> SESSION_CACHES =
        new WeakHashMap<>();

    /** Stable provider passed to {@link KittyImageLayer#bind} without a per-frame lambda. */
    private final KittyImageLayer.BitmapProvider mBitmapProvider = this::bitmapFor;

    /** Shared cache for one session, created on first use on the main thread. */
    public static synchronized TerminalImageCache forSession(TerminalSession session) {
        if (session == null) {
            throw new IllegalArgumentException("session must not be null");
        }
        TerminalImageCache cache = SESSION_CACHES.get(session);
        if (cache == null) {
            cache = new TerminalImageCache(session);
            SESSION_CACHES.put(session, cache);
        }
        return cache;
    }

    static final class Entry {
        final long generation;
        @Nullable
        Bitmap full;
        /** Small placeholder shown until the full bitmap (or a requested thumbnail) is ready. */
        @Nullable
        Bitmap preview;
        /**
         * Bitmap of the previous generation of the same image. Animated Kitty images change their
         * generation every frame; keeping the last frame means the next frame is drawn sharp from
         * the cache instead of flashing a blank or a blurry preview while the new decode runs.
         */
        @Nullable
        Bitmap fallback;
        final SparseArray<Bitmap> thumbnails = new SparseArray<>(2);

        Entry(long generation) {
            this.generation = generation;
        }

        /** The exact bitmap decoded for this bucket, without any fallback. */
        @Nullable
        Bitmap exactBitmapFor(int bucket) {
            return bucket <= 0 ? full : thumbnails.get(bucket);
        }

        @Nullable
        Bitmap bitmapFor(int bucket) {
            Bitmap exact = exactBitmapFor(bucket);
            if (exact != null) {
                return exact;
            }
            return fallback != null ? fallback : preview;
        }

        int sizeBytes() {
            long total = 0;
            if (full != null) {
                total += full.getAllocationByteCount();
            }
            if (preview != null) {
                total += preview.getAllocationByteCount();
            }
            if (fallback != null) {
                total += fallback.getAllocationByteCount();
            }
            for (int i = 0; i < thumbnails.size(); i++) {
                total += thumbnails.valueAt(i).getAllocationByteCount();
            }
            return (int) Math.min(Integer.MAX_VALUE, Math.max(1, total));
        }
    }

    /**
     * Byte-budgeted LRU cache keyed by primitive {@code int} image ids.
     *
     * <p>Replaces {@code android.util.LruCache<Integer, Entry>} on the draw path: lookups avoid
     * {@link Integer} boxing and synchronized map/list mutation while preserving the same
     * access-order promotion and byte-budget eviction (least-recently-used tail first). The
     * cache is main-thread-only like its owner, and eviction only drops its reference to an
     * entry; bitmaps are never recycled while a frame may still be sampling them.</p>
     */
    private static final class IntKeyLruCache {
        private static final class Node {
            final int key;
            final Entry value;
            Node hashNext;
            Node prev;
            Node next;

            Node(int key, Entry value) {
                this.key = key;
                this.value = value;
            }
        }

        private Node[] mBuckets = new Node[16];
        private int mThreshold = 12;
        private Node mHead;
        private Node mTail;
        private long mSize;
        private int mCount;
        private final int mMaxSize;
        private final Runnable mOnRemoved;

        IntKeyLruCache(int maxSize, Runnable onRemoved) {
            mMaxSize = maxSize;
            mOnRemoved = onRemoved;
        }

        private static int spread(int key) {
            final int hash = key * 0x9E3779B9;
            return hash ^ (hash >>> 16);
        }

        @Nullable
        private Node findNode(int key) {
            final int bucket = spread(key) & (mBuckets.length - 1);
            for (Node node = mBuckets[bucket]; node != null; node = node.hashNext) {
                if (node.key == key) {
                    return node;
                }
            }
            return null;
        }

        @Nullable
        Entry get(int key) {
            final Node node = findNode(key);
            if (node == null) {
                return null;
            }
            moveToHead(node);
            return node.value;
        }

        void put(int key, Entry value) {
            final Node existing = findNode(key);
            if (existing != null) {
                removeNode(existing);
            }
            final Node node = new Node(key, value);
            final int bucket = spread(key) & (mBuckets.length - 1);
            node.hashNext = mBuckets[bucket];
            mBuckets[bucket] = node;
            linkHead(node);
            mSize += value.sizeBytes();
            mCount++;
            if (mCount > mThreshold) {
                rehash(mBuckets.length * 2);
            }
            trimToSize(mMaxSize);
        }

        @Nullable
        Entry remove(int key) {
            final Node node = findNode(key);
            if (node == null) {
                return null;
            }
            final Entry value = node.value;
            removeNode(node);
            return value;
        }

        void evictAll() {
            while (mTail != null) {
                removeNode(mTail);
            }
        }

        void trimToSize(int maxSize) {
            while (mSize > maxSize && mTail != null) {
                removeNode(mTail);
            }
        }

        int size() {
            return (int) Math.min(Integer.MAX_VALUE, mSize);
        }

        Map<Integer, Entry> snapshot() {
            final Map<Integer, Entry> result =
                new HashMap<>(Math.max(4, (int) (mCount / 0.75f) + 1));
            for (Node node = mHead; node != null; node = node.next) {
                result.put(node.key, node.value);
            }
            return result;
        }

        private void removeNode(Node node) {
            unlinkHash(node);
            unlinkLru(node);
            mSize -= node.value.sizeBytes();
            mCount--;
            node.hashNext = null;
            mOnRemoved.run();
        }

        private void unlinkHash(Node node) {
            final int bucket = spread(node.key) & (mBuckets.length - 1);
            Node current = mBuckets[bucket];
            if (current == node) {
                mBuckets[bucket] = node.hashNext;
                return;
            }
            while (current != null && current.hashNext != node) {
                current = current.hashNext;
            }
            if (current != null) {
                current.hashNext = node.hashNext;
            }
        }

        private void unlinkLru(Node node) {
            if (node.prev != null) {
                node.prev.next = node.next;
            } else {
                mHead = node.next;
            }
            if (node.next != null) {
                node.next.prev = node.prev;
            } else {
                mTail = node.prev;
            }
            node.prev = null;
            node.next = null;
        }

        private void linkHead(Node node) {
            node.prev = null;
            node.next = mHead;
            if (mHead != null) {
                mHead.prev = node;
            } else {
                mTail = node;
            }
            mHead = node;
        }

        private void moveToHead(Node node) {
            if (node == mHead) {
                return;
            }
            if (node.prev != null) {
                node.prev.next = node.next;
            } else {
                mHead = node.next;
            }
            if (node.next != null) {
                node.next.prev = node.prev;
            } else {
                mTail = node.prev;
            }
            linkHead(node);
        }

        private void rehash(int newCapacity) {
            // All nodes are threaded through the LRU list, so reinsertion never needs to walk
            // the old bucket table.
            mBuckets = new Node[newCapacity];
            mThreshold = newCapacity - (newCapacity >>> 2);
            for (Node node = mHead; node != null; node = node.next) {
                final int bucket = spread(node.key) & (newCapacity - 1);
                node.hashNext = mBuckets[bucket];
                mBuckets[bucket] = node;
            }
        }
    }

    private final IntKeyLruCache mEntries;
    private final int mMaxBytes;
    /** Set when an entry was evicted/inserted, so the generation-only fast path cannot miss it. */
    private boolean mNeedsRescan = true;
    private final Map<Long, Long> mPending = new LinkedHashMap<>(16, 0.75f, true);
    private final Map<Long, Long> mFailed = new LinkedHashMap<>(16, 0.75f, true);
    private final BucketGenerations mReconciledPlacements = new BucketGenerations();
    private final BucketGenerations mReconciledPayloads = new BucketGenerations();
    private final Map<Integer, Long> mRequestedPayloads = new LinkedHashMap<>(16, 0.75f, true);
    private final List<Runnable> mListeners = new ArrayList<>();
    private final WeakReference<TerminalSession> mSessionRef;
    private long mEpoch;
    private long mSessionImageStateEpoch;
    private long mAppliedImageInventoryGeneration = Long.MIN_VALUE;
    private int mLastImageCount = -1;
    private int mSyncPixelBudget;
    private int mMetricsEventsSinceLog;
    private long mLookupHits;
    private long mLookupMisses;
    private long mDecodeCount;
    private long mDecodeFailures;
    private long mDecodeTotalNanos;

    private TerminalImageCache(TerminalSession session) {
        this(session, DEFAULT_MAX_BYTES);
    }

    private TerminalImageCache(TerminalSession session, int maxBytes) {
        if (maxBytes <= 0) {
            throw new IllegalArgumentException("maxBytes must be positive");
        }
        // Weak, because this cache is the value of a WeakHashMap keyed by the session: a strong
        // reference here would keep the key alive and defeat the map.
        mSessionRef = new WeakReference<>(session);
        mSessionImageStateEpoch = session.getGhosttyImageStateEpoch();
        mMaxBytes = maxBytes;
        mEntries = new IntKeyLruCache(maxBytes, () -> mNeedsRescan = true);
    }

    /** Register a main-thread callback invoked after a decode inserted a bitmap. */
    public void addListener(Runnable listener) {
        if (listener != null && !mListeners.contains(listener)) {
            mListeners.add(listener);
        }
    }

    public void removeListener(Runnable listener) {
        mListeners.remove(listener);
    }

    KittyImageLayer.BitmapProvider bitmapProvider() {
        return mBitmapProvider;
    }

    /** Full-size bitmap for one placement, or {@code null} while its generation is not decoded. */
    @Nullable
    Bitmap bitmapFor(ScreenSnapshot.ImagePlacement placement) {
        Entry entry = mEntries.get(placement.imageId);
        Bitmap bitmap = entry != null && entry.generation == placement.imageGeneration
            ? entry.bitmapFor(0) : null;
        if (bitmap != null) {
            mLookupHits++;
        } else {
            mLookupMisses++;
        }
        maybeLogMetrics();
        return bitmap;
    }

    /**
     * Immutable frame for a background raster at the requested size, or {@code null} when there
     * is no placement. {@code maxDimensionPx <= 0} means the live, full-size variant.
     */
    @Nullable
    public KittyImageFrame snapshotFrame(@Nullable ScreenSnapshot snapshot) {
        return snapshotFrame(snapshot, 0);
    }

    @Nullable
    public KittyImageFrame snapshotFrame(@Nullable ScreenSnapshot snapshot, int maxDimensionPx) {
        if (snapshot == null || snapshot.getImageCount() == 0) {
            update(snapshot, maxDimensionPx);
            return null;
        }
        update(snapshot, maxDimensionPx);
        final int bucket = bucketFor(maxDimensionPx);
        final int count = snapshot.getImageCount();
        ScreenSnapshot.ImagePlacement[] placements = new ScreenSnapshot.ImagePlacement[count];
        Bitmap[] bitmaps = new Bitmap[count];
        for (int i = 0; i < count; i++) {
            ScreenSnapshot.ImagePlacement placement = snapshot.getImagePlacement(i);
            placements[i] = placement;
            Entry entry = mEntries.get(placement.imageId);
            if (entry != null && entry.generation == placement.imageGeneration) {
                bitmaps[i] = entry.bitmapFor(bucket);
            }
            if (bitmaps[i] != null) {
                mLookupHits++;
            } else {
                mLookupMisses++;
            }
        }
        maybeLogMetrics();
        return new KittyImageFrame(placements, bitmaps, count, snapshot.getTopRow());
    }

    /** Reconcile with the visible placements for full-size (live) bitmaps. */
    public void update(@Nullable ScreenSnapshot snapshot) {
        update(snapshot, 0);
    }

    /**
     * Reconcile the cache with the visible placements and schedule decodes for the requested
     * size. Cheap in the common case: the scan is skipped while the placement list and the raw
     * payload store are unchanged for this size bucket.
     */
    private void update(@Nullable ScreenSnapshot snapshot, int maxDimensionPx) {
        syncSessionImageState();
        maybeLogMetrics();
        if (snapshot == null) {
            // A missing snapshot means "no new information", not "drop everything". The session
            // cache is shared with overview cards and with the next visible frame; clearing it
            // here made images blink out for a decode whenever a consumer briefly had no frame.
            return;
        }
        if (snapshot.hasImageInventory()) {
            applyImageInventory(snapshot);
        }

        final int bucket = bucketFor(maxDimensionPx);
        final int count = snapshot.getImageCount();
        final long placementsGeneration = snapshot.getPlacementsGeneration();
        final long payloadGeneration = snapshot.getImagePayloadGeneration();
        if (!mNeedsRescan
            && count == mLastImageCount
            && mReconciledPlacements.matches(bucket, placementsGeneration)
            && mReconciledPayloads.matches(bucket, payloadGeneration)) {
            return;
        }
        mNeedsRescan = false;
        mLastImageCount = count;

        if (count == 0) {
            // Images left the viewport. Keep their decoded bitmaps and payloads: scrolling back
            // must be instant, and the LRU budgets bound the memory.
            mReconciledPlacements.put(bucket, placementsGeneration);
            mReconciledPayloads.put(bucket, payloadGeneration);
            return;
        }

        mSyncPixelBudget = MAX_SYNC_PIXELS_PER_UPDATE;
        for (int i = 0; i < count; i++) {
            ScreenSnapshot.ImagePlacement placement = snapshot.getImagePlacement(i);
            final int imageId = placement.imageId;
            final long generation = placement.imageGeneration;

            Entry entry = mEntries.get(imageId);
            if (entry != null && entry.generation != generation) {
                entry = carryPreviousGeneration(imageId, entry, generation, bucket);
            }
            if (entry != null && entry.exactBitmapFor(bucket) != null) {
                continue;
            }
            if (isFailed(imageId, bucket, generation)) {
                continue;
            }
            decodeOrSchedule(snapshot, placement, bucket);
        }

        mReconciledPlacements.put(bucket, placementsGeneration);
        mReconciledPayloads.put(bucket, payloadGeneration);
    }

    /**
     * Replace an entry whose generation changed, carrying the best bitmap of the previous
     * generation as a fallback. Animated images then advance frame by frame from cache instead of
     * blanking or dropping back to a blurry preview until the next decode lands.
     */
    private Entry carryPreviousGeneration(int imageId, Entry previous, long generation, int bucket) {
        Bitmap carry = previous.exactBitmapFor(bucket);
        if (carry == null) {
            carry = previous.full;
        }
        if (carry == null) {
            carry = previous.fallback;
        }
        if (carry == null && previous.thumbnails.size() > 0) {
            carry = previous.thumbnails.valueAt(0);
        }
        if (carry == null) {
            carry = previous.preview;
        }
        Entry next = new Entry(generation);
        next.fallback = carry;
        mEntries.remove(imageId);
        mEntries.put(imageId, next);
        return next;
    }

    private void decodeOrSchedule(ScreenSnapshot snapshot,
                                  ScreenSnapshot.ImagePlacement placement, int bucket) {
        final int imageId = placement.imageId;
        final long generation = placement.imageGeneration;
        final long key = key(imageId, bucket);
        Long pendingGeneration = mPending.get(key);
        if (pendingGeneration != null && pendingGeneration == generation) {
            return;
        }

        final KittyImagePayloadStore.Payload payload =
            snapshot.getImagePayload(imageId, generation);
        if (payload == null) {
            requestPayloadOnce(imageId, generation);
            return;
        }
        // The bytes are local now; allow a later re-request if both the payload and the decoded
        // bitmap are evicted and this image scrolls into view again.
        Long requestedGeneration = mRequestedPayloads.get(imageId);
        if (requestedGeneration != null && requestedGeneration == generation) {
            mRequestedPayloads.remove(imageId);
        }

        // Cheap images are decoded right here, so the frame that first shows them is complete.
        // Programs like termvisage re-transmit every line of their graphics as a new image on
        // each redraw; waiting for the pool would leave those cells blank every scroll step.
        final long pixels = (long) payload.width * payload.height;
        if (pixels <= SYNC_DECODE_MAX_PIXELS && mSyncPixelBudget >= pixels) {
            final Bitmap exact = decodeSafely(payload, Math.max(1, mMaxBytes / 4), bucket);
            if (exact != null) {
                mSyncPixelBudget -= (int) pixels;
                insertDecoded(imageId, generation, bucket, exact, false);
                return;
            }
        }

        // Everything larger gets a placeholder now and the full bitmap from the pool.
        ensurePreview(imageId, generation, payload);

        putBoundedLru(mPending, key, generation, MAX_PENDING_ENTRIES);
        final long epoch = mEpoch;
        final int maxPixels = Math.max(1, mMaxBytes / 4);
        KittyImageDecoder.submit(() -> {
            final Bitmap bitmap = decodeSafely(payload, maxPixels, bucket);
            KittyImageDecoder.postToMain(
                () -> onDecoded(key, imageId, generation, bucket, bitmap, epoch));
        });
    }

    /**
     * Decode a tiny placeholder synchronously so the placement is never drawn as blank while the
     * real decode runs on the pool. The work is at most {@link #PREVIEW_MAX_PIXELS} samples, so
     * every visible image that has raw bytes gets a bitmap in the very frame it appears.
     */
    private void ensurePreview(int imageId, long generation,
                               KittyImagePayloadStore.Payload payload) {
        Entry entry = mEntries.get(imageId);
        if (entry != null) {
            if (entry.generation != generation || entry.preview != null || entry.fallback != null) {
                // A different generation or an existing placeholder already covers this image.
                return;
            }
        }
        Bitmap preview = decodeSafely(payload, PREVIEW_MAX_PIXELS, PREVIEW_MAX_DIMENSION);
        if (preview == null) {
            return;
        }
        if (entry != null) {
            mEntries.remove(imageId);
        } else {
            entry = new Entry(generation);
        }
        entry.preview = preview;
        mEntries.put(imageId, entry);
    }

    /** Ask the backend to resend one image generation the local payload store lost. */
    private void requestPayloadOnce(int imageId, long generation) {
        Long requested = mRequestedPayloads.get(imageId);
        if (requested != null && requested == generation) {
            return;
        }
        TerminalSession session = mSessionRef.get();
        if (session == null) {
            return;
        }
        putBoundedLru(mRequestedPayloads, imageId, generation, MAX_REQUESTED_PAYLOADS);
        session.invalidateGhosttyImagePayload(imageId, generation);
    }

    @Nullable
    private Bitmap decodeSafely(KittyImagePayloadStore.Payload payload, int maxPixels,
                                 int maxDimensionPx) {
        final long startNanos = System.nanoTime();
        Bitmap bitmap;
        try {
            bitmap = KittyImageDecoder.decode(payload, maxPixels, maxDimensionPx);
        } catch (OutOfMemoryError | RuntimeException error) {
            bitmap = null;
        }
        mDecodeCount++;
        mDecodeTotalNanos += System.nanoTime() - startNanos;
        if (bitmap == null) {
            mDecodeFailures++;
        }
        maybeLogMetrics();
        return bitmap;
    }

    private void onDecoded(long key, int imageId, long generation, int bucket,
                           @Nullable Bitmap bitmap, long epoch) {
        if (epoch != mEpoch) {
            return;
        }
        Long pendingGeneration = mPending.get(key);
        if (pendingGeneration == null || pendingGeneration != generation) {
            // A newer decode for this image/size is already in flight; leave its marker alone.
            return;
        }
        mPending.remove(key);
        if (bitmap == null) {
            // Malformed payloads are rare; bound the bookkeeping by evicting the least recently
            // used failed entry instead of dropping every remembered failure at once.
            putBoundedLru(mFailed, key, generation, MAX_FAILED_ENTRIES);
            return;
        }
        // The caller's frame is already being drawn from this bitmap, so no extra repaint is
        // needed when the insertion came from the synchronous path.
        insertDecoded(imageId, generation, bucket, bitmap, true);
    }

    /**
     * Attach a decoded bitmap to its entry.
     *
     * @param notify whether to wake the listeners (a background result needs a repaint, a
     *               synchronous result is already part of the frame being built).
     */
    private void insertDecoded(int imageId, long generation, int bucket, Bitmap bitmap,
                               boolean notify) {
        Entry entry = mEntries.get(imageId);
        if (entry != null) {
            if (entry.generation != generation) {
                // Another version of this image is cached; the placement list already moved on
                // and this result belongs to a superseded generation.
                return;
            }
            if (entry.exactBitmapFor(bucket) != null) {
                return;
            }
            // Re-put so the LRU re-measures the entry after the new bitmap is attached. The
            // preview (and other size variants) stay on the same entry.
            mEntries.remove(imageId);
        } else {
            entry = new Entry(generation);
        }
        if (bucket <= 0) {
            entry.full = bitmap;
        } else {
            entry.thumbnails.put(bucket, bitmap);
        }
        // The exact bitmap supersedes the placeholder from the previous generation.
        entry.fallback = null;
        mEntries.put(imageId, entry);
        if (notify) {
            notifyListeners();
        }
    }

    private void notifyListeners() {
        if (mListeners.isEmpty()) {
            return;
        }
        for (Runnable listener : new ArrayList<>(mListeners)) {
            try {
                listener.run();
            } catch (RuntimeException ignored) {
                // A listener must not break the decode pipeline for the other consumers.
            }
        }
    }

    private boolean isFailed(int imageId, int bucket, long generation) {
        Long failed = mFailed.get(key(imageId, bucket));
        return failed != null && failed == generation;
    }

    /**
     * Drop decoded entries for image ids that native storage no longer holds. The inventory
     * includes images kept in scrollback, so a placement scrolling out of the viewport does not
     * evict its bitmap; only an explicit delete, replacement or eviction does.
     */
    private void applyImageInventory(ScreenSnapshot snapshot) {
        final long inventoryGeneration = snapshot.getImageInventoryGeneration();
        if (inventoryGeneration == mAppliedImageInventoryGeneration) {
            return;
        }
        mAppliedImageInventoryGeneration = inventoryGeneration;
        Map<Integer, Entry> entries = mEntries.snapshot();
        for (Integer imageId : entries.keySet()) {
            if (!snapshot.isLiveImage(imageId)) {
                mEntries.remove(imageId);
            }
        }
        prunePendingByLiveInventory(mPending, snapshot);
        prunePendingByLiveInventory(mFailed, snapshot);
        Iterator<Integer> requested = mRequestedPayloads.keySet().iterator();
        while (requested.hasNext()) {
            if (!snapshot.isLiveImage(requested.next())) {
                requested.remove();
            }
        }
    }

    /**
     * Insert into an access-ordered bookkeeping map, evicting its least recently used entry
     * when the bound is reached. Re-putting an existing key refreshes its position in one
     * lookup; an existing key never changes the size.
     */
    private static <K, V> void putBoundedLru(@NonNull Map<K, V> map, K key, V value,
                                             int maxEntries) {
        map.put(key, value);
        if (map.size() > maxEntries) {
            final Iterator<K> iterator = map.keySet().iterator();
            if (iterator.hasNext()) {
                iterator.remove();
            }
        }
    }

    private static void prunePendingByLiveInventory(Map<Long, Long> pending,
                                                    ScreenSnapshot snapshot) {
        Iterator<Map.Entry<Long, Long>> iterator = pending.entrySet().iterator();
        while (iterator.hasNext()) {
            long key = iterator.next().getKey();
            if (!snapshot.isLiveImage((int) (key >> 32))) {
                iterator.remove();
            }
        }
    }

    /**
     * Drop decoded entries when the native image state was replaced (reset, state restore or an
     * alternate-screen switch). Image ids are screen-local, so entries from the previous screen
     * must not be reused even if a new image reuses the same id.
     */
    private void syncSessionImageState() {
        TerminalSession session = mSessionRef.get();
        if (session == null) {
            return;
        }
        final long epoch = session.getGhosttyImageStateEpoch();
        if (epoch == mSessionImageStateEpoch) {
            return;
        }
        mSessionImageStateEpoch = epoch;
        clear();
    }

    private void maybeLogMetrics() {
        if (++mMetricsEventsSinceLog < METRICS_LOG_INTERVAL) {
            return;
        }
        mMetricsEventsSinceLog = 0;
        if (!Log.isLoggable(LOG_TAG, Log.DEBUG)) {
            return;
        }
        logMetrics("periodic");
    }

    private void logMetrics(@Nullable String reason) {
        if (!Log.isLoggable(LOG_TAG, Log.DEBUG)) {
            return;
        }
        int bitmaps = 0;
        Map<Integer, Entry> entries = mEntries.snapshot();
        for (Entry entry : entries.values()) {
            if (entry.full != null) {
                bitmaps++;
            }
            if (entry.preview != null) {
                bitmaps++;
            }
            if (entry.fallback != null) {
                bitmaps++;
            }
            bitmaps += entry.thumbnails.size();
        }
        TerminalSession session = mSessionRef.get();
        long avgDecodeUs = mDecodeCount == 0 ? 0 : (mDecodeTotalNanos / mDecodeCount) / 1_000;
        Log.d(LOG_TAG, "KittyImageCache"
            + " session=" + (session == null ? "?" : session.mHandle)
            + " reason=" + reason
            + " entries=" + entries.size()
            + " bitmaps=" + bitmaps
            + " bytes=" + mEntries.size()
            + " hits=" + mLookupHits
            + " misses=" + mLookupMisses
            + " decodes=" + mDecodeCount
            + " decodeFailures=" + mDecodeFailures
            + " avgDecodeUs=" + avgDecodeUs);
    }

    /** Drop every decoded bitmap and pending decode. */
    public void clear() {
        mEntries.evictAll();
        mPending.clear();
        mFailed.clear();
        mReconciledPlacements.clear();
        mReconciledPayloads.clear();
        mRequestedPayloads.clear();
        mEpoch++;
        mAppliedImageInventoryGeneration = Long.MIN_VALUE;
        mLastImageCount = -1;
        mSyncPixelBudget = 0;
        mNeedsRescan = true;
    }

    /** Drop least-recently-used bitmaps until the cache is within {@code maxBytes}. */
    public void trimToSize(int maxBytes) {
        mEntries.trimToSize(Math.max(0, maxBytes));
        logMetrics("trim");
    }

    /**
     * Primitive bucket -> generation table for the per-frame reconciliation fast path. The live
     * view checks one bucket on every draw; replacing a boxed HashMap keeps that check allocation
     * free. Only a handful of thumbnail buckets are ever used, so a small linear table avoids
     * hashing and boxing overhead.
     */
    private static final class BucketGenerations {
        private int[] mBuckets = new int[4];
        private long[] mGenerations = new long[4];
        private int mCount;

        boolean matches(int bucket, long generation) {
            for (int i = 0; i < mCount; i++) {
                if (mBuckets[i] == bucket) {
                    return mGenerations[i] == generation;
                }
            }
            return false;
        }

        void put(int bucket, long generation) {
            for (int i = 0; i < mCount; i++) {
                if (mBuckets[i] == bucket) {
                    mGenerations[i] = generation;
                    return;
                }
            }
            if (mCount == mBuckets.length) {
                final int[] buckets = new int[mCount << 1];
                final long[] generations = new long[mCount << 1];
                System.arraycopy(mBuckets, 0, buckets, 0, mCount);
                System.arraycopy(mGenerations, 0, generations, 0, mCount);
                mBuckets = buckets;
                mGenerations = generations;
            }
            mBuckets[mCount] = bucket;
            mGenerations[mCount] = generation;
            mCount++;
        }

        void clear() {
            mCount = 0;
        }
    }

    private static int bucketFor(int maxDimensionPx) {
        if (maxDimensionPx <= 0) {
            return 0;
        }
        return ((maxDimensionPx + THUMBNAIL_BUCKET_STEP - 1) / THUMBNAIL_BUCKET_STEP)
            * THUMBNAIL_BUCKET_STEP;
    }

    private static long key(int imageId, int bucket) {
        return ((long) imageId << 32) | (bucket & 0xFFFFFFFFL);
    }
}
