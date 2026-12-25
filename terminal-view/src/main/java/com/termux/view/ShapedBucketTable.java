package com.termux.view;

import androidx.annotation.Nullable;

/**
 * Bounded process-wide or per-renderer LRU bucket table used by the shaped glyph caches.
 *
 * <p>A table holds {@code bucketCount} buckets of up to {@code bucketSize} entries. Lookups
 * search the bucket from its newest to oldest entry and move a hit to the newest slot; inserts
 * append while the bucket has room and otherwise drop the oldest entry. Callers that share a
 * table across threads synchronize on {@link #lock()}; single-threaded caches call the
 * {@code *Locked} methods directly.</p>
 */
final class ShapedBucketTable<E extends ShapedBucketTable.Hashed> {

    /** Entry carrying the full hash it was inserted under. */
    interface Hashed {
        long cacheHash();
    }

    /** Full-key equality predicate checked after the hash matches. */
    interface Matcher<E> {
        boolean matches(E entry);
    }

    /** Notification for entries dropped by eviction or clearing. */
    interface Evicted<E> {
        void onEvicted(E entry);
    }

    private final int mBucketCount;
    private final int mBucketSize;
    private final int mSlotCount;
    private final Object mLock = new Object();
    private Object[] mBuckets;
    private byte[] mLengths;

    ShapedBucketTable(int bucketCount, int bucketSize) {
        mBucketCount = bucketCount;
        mBucketSize = bucketSize;
        mSlotCount = bucketCount * bucketSize;
    }

    Object lock() {
        return mLock;
    }

    int bucketFor(long hash) {
        final long mixed = hash ^ (hash >>> 32);
        return (int) mixed & (mBucketCount - 1);
    }

    @Nullable
    E findLocked(int bucket, long hash, Matcher<E> matcher) {
        if (mBuckets == null) {
            return null;
        }
        final int base = bucket * mBucketSize;
        final int length = mLengths[bucket];
        for (int i = length - 1; i >= 0; i--) {
            final int slot = base + i;
            final E entry = entryAt(slot);
            if (entry.cacheHash() != hash || !matcher.matches(entry)) {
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

    /**
     * Insert {@code entry} into the LRU head of its bucket, notifying {@code onEvicted} when a
     * full bucket drops its oldest entry.
     *
     * @return the evicted entry, or {@code null} when the bucket had room.
     */
    @Nullable
    E insertLocked(int bucket, E entry, @Nullable Evicted<E> onEvicted) {
        if (mBuckets == null) {
            mBuckets = new Object[mSlotCount];
            mLengths = new byte[mBucketCount];
        }
        final int base = bucket * mBucketSize;
        final int length = mLengths[bucket];
        if (length < mBucketSize) {
            mBuckets[base + length] = entry;
            mLengths[bucket] = (byte) (length + 1);
            return null;
        }
        final E evicted = entryAt(base);
        if (evicted != null && onEvicted != null) {
            onEvicted.onEvicted(evicted);
        }
        System.arraycopy(mBuckets, base + 1, mBuckets, base, mBucketSize - 1);
        mBuckets[base + mBucketSize - 1] = entry;
        return evicted;
    }

    /** Drop all buckets, optionally notifying every populated entry. */
    void clearLocked(@Nullable Evicted<E> onEvicted) {
        final Object[] buckets = mBuckets;
        if (buckets != null && onEvicted != null) {
            for (int i = 0; i < mSlotCount; i++) {
                final E entry = entryAt(i);
                if (entry != null) {
                    onEvicted.onEvicted(entry);
                }
            }
        }
        mBuckets = null;
        mLengths = null;
    }

    /** Character-array equality shared by cache entries holding a copied key text. */
    static boolean textMatches(char[] stored, char[] source, int start, int count) {
        for (int i = 0; i < count; i++) {
            if (stored[i] != source[start + i]) {
                return false;
            }
        }
        return true;
    }

    @SuppressWarnings("unchecked")
    @Nullable
    private E entryAt(int slot) {
        return (E) mBuckets[slot];
    }
}
