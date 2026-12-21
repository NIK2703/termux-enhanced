package com.termux.terminal;

import androidx.annotation.Nullable;

import java.nio.ByteBuffer;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Session-scoped store of raw Kitty image payloads.
 *
 * <p>Native ships pixels only once per {@code (imageId, generation)} pair; after that a snapshot
 * may describe placements without repeating the bytes. This store keeps recently received bytes
 * so the view can decode them without asking native again when an image scrolls back into view.
 * It is owned and mutated on the UI thread.</p>
 *
 * <p>Entries are keyed by image id and validated by generation. A generation change replaces the
 * entry in place. Entries are <em>not</em> dropped just because an image left the viewport: that
 * used to force a request round-trip plus a fresh decode on the next scroll, which showed as a
 * blank frame. The store is bounded by bytes and entry count and evicts the least recently used
 * payload instead. The working set therefore follows scroll history, while one oversized payload
 * is still kept so it can be decoded and downscaled.</p>
 */
public final class KittyImagePayloadStore {

    /** Raw-payload budget for one session. Decoded bitmaps have their own budget. */
    public static final int DEFAULT_MAX_BYTES = 32 * 1024 * 1024;

    /**
     * Raw-payload record bound for one session. Small payloads are bounded by count as well as
     * bytes so a stream of tiny images cannot grow the map and object overhead without limit.
     */
    public static final int DEFAULT_MAX_ENTRIES = 128;

    /** Immutable decoded-byte payload for one image generation. */
    public static final class Payload {
        public final int imageId;
        public final long generation;
        public final int transportFormat;
        public final int width;
        public final int height;
        public final byte[] data;

        Payload(int imageId, long generation, int transportFormat, int width, int height,
                byte[] data) {
            this.imageId = imageId;
            this.generation = generation;
            this.transportFormat = transportFormat;
            this.width = width;
            this.height = height;
            this.data = data;
        }
    }

    private final LinkedHashMap<Integer, Payload> mPayloads;
    private final int mMaxBytes;
    private final int mMaxEntries;
    private long mPayloadBytes;
    private long mChangeGeneration;
    private long mInventoryGeneration = Long.MIN_VALUE;

    public KittyImagePayloadStore() {
        this(DEFAULT_MAX_BYTES, DEFAULT_MAX_ENTRIES);
    }

    public KittyImagePayloadStore(int maxBytes) {
        this(maxBytes, DEFAULT_MAX_ENTRIES);
    }

    KittyImagePayloadStore(int maxBytes, int maxEntries) {
        if (maxBytes <= 0) {
            throw new IllegalArgumentException("maxBytes must be positive");
        }
        if (maxEntries <= 0) {
            throw new IllegalArgumentException("maxEntries must be positive");
        }
        mMaxBytes = maxBytes;
        mMaxEntries = maxEntries;
        // Access order makes the eldest entry the least recently decoded/requested payload.
        mPayloads = new LinkedHashMap<>(16, 0.75f, true);
    }

    /**
     * Merge the payload records carried by {@code snapshot}. Entries for images that are no longer
     * visible are kept until the byte budget evicts them, so scrolling back can reuse them.
     *
     * @return true when the stored payload set changed.
     */
    boolean accept(@Nullable ScreenSnapshot snapshot) {
        if (snapshot == null || !snapshot.hasImageSection()) {
            return false;
        }

        boolean changed = false;
        final long inventoryGeneration = snapshot.getImageInventoryGeneration();
        if (mInventoryGeneration != inventoryGeneration) {
            mInventoryGeneration = inventoryGeneration;
            if (!mPayloads.isEmpty()) {
                Iterator<Map.Entry<Integer, Payload>> it = mPayloads.entrySet().iterator();
                while (it.hasNext()) {
                    Map.Entry<Integer, Payload> entry = it.next();
                    if (!snapshot.isLiveImage(entry.getKey())) {
                        mPayloadBytes -= entry.getValue().data.length;
                        it.remove();
                        changed = true;
                    }
                }
            }
        }
        Set<Integer> fresh = new HashSet<>();
        ByteBuffer section = snapshot.getImagePayloadSection();
        int payloadCount = snapshot.getImagePayloadCount();
        for (int i = 0; i < payloadCount; i++) {
            ScreenSnapshot.ImagePayload record = snapshot.getImagePayload(i);
            if (record.length <= 0 || section == null) {
                continue;
            }
            Payload existing = mPayloads.get(record.imageId);
            if (existing != null && existing.generation == record.imageGeneration) {
                fresh.add(record.imageId);
                continue;
            }
            ByteBuffer dup = section.duplicate();
            dup.position(record.offsetInSection);
            dup.limit(record.offsetInSection + record.length);
            byte[] data = new byte[record.length];
            dup.get(data);
            if (existing != null) {
                mPayloadBytes -= existing.data.length;
                mPayloads.remove(record.imageId);
            }
            mPayloads.put(record.imageId, new Payload(record.imageId, record.imageGeneration,
                record.transportFormat, record.width, record.height, data));
            mPayloadBytes += data.length;
            fresh.add(record.imageId);
            changed = true;
        }

        if (evictToLimits(fresh)) {
            changed = true;
        }
        if (changed) {
            mChangeGeneration++;
        }
        return changed;
    }

    private boolean overLimits() {
        return mPayloadBytes > mMaxBytes || mPayloads.size() > mMaxEntries;
    }

    /**
     * Enforce the byte and entry budgets. Non-fresh payloads are evicted least-recently-used
     * first; if the fresh frame alone still exceeds a budget, its oldest payloads are evicted
     * too. One payload is always retained so a single oversized image can still be decoded and
     * downscaled, and entries just delivered by the current frame are evicted last.
     */
    private boolean evictToLimits(Set<Integer> fresh) {
        boolean changed = false;
        // First pass: drop non-fresh payloads in least-recently-used order. Iterating the
        // access-ordered map once avoids rescanning from the head after every removal.
        Iterator<Map.Entry<Integer, Payload>> iterator = mPayloads.entrySet().iterator();
        while (iterator.hasNext() && overLimits() && mPayloads.size() > 1) {
            Map.Entry<Integer, Payload> entry = iterator.next();
            if (fresh.contains(entry.getKey())) {
                continue;
            }
            mPayloadBytes -= entry.getValue().data.length;
            iterator.remove();
            changed = true;
        }
        // Second pass: if the fresh frame alone still exceeds a limit, evict its oldest
        // payloads too, always retaining one entry.
        if (overLimits()) {
            Iterator<Map.Entry<Integer, Payload>> oldest = mPayloads.entrySet().iterator();
            while (oldest.hasNext() && overLimits() && mPayloads.size() > 1) {
                Payload payload = oldest.next().getValue();
                mPayloadBytes -= payload.data.length;
                oldest.remove();
                changed = true;
            }
        }
        return changed;
    }

    /** Payload for the exact generation, or {@code null} when it has not been received/kept. */
    @Nullable
    public Payload get(int imageId, long generation) {
        Payload payload = mPayloads.get(imageId);
        return payload != null && payload.generation == generation ? payload : null;
    }

    /** Drop every raw payload. Native is asked to resend through a full snapshot refresh. */
    public void clear() {
        mInventoryGeneration = Long.MIN_VALUE;
        if (mPayloads.isEmpty()) {
            return;
        }
        mPayloads.clear();
        mPayloadBytes = 0;
        mChangeGeneration++;
    }

    public boolean isEmpty() {
        return mPayloads.isEmpty();
    }

    public int size() {
        return mPayloads.size();
    }

    /** Monotonic counter bumped whenever the stored payload set changes. */
    public long getChangeGeneration() {
        return mChangeGeneration;
    }
}
