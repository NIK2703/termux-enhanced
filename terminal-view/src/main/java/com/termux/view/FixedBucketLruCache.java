package com.termux.view;

import java.util.Arrays;

/**
 * Fixed-bucket LRU table with a small pool of recycled entries.
 *
 * <p>Lookup hashes the key to a bucket, scans the small newest-first LRU list in plain arrays
 * and rotates a hit to the newest slot without linked-list node churn. Entry validity and key
 * mixing stay with the owner; this class only stores and evicts values.</p>
 */
final class FixedBucketLruCache<V> {

    interface EntryPolicy<V> {
        V create();
        boolean canRecycle(V entry);
    }

    private final int mBucketCount;
    private final int mBucketSize;
    private final int mBucketMask;
    private final EntryPolicy<V> mPolicy;
    private final long[] mKeys;
    private final Object[] mValues;
    private final byte[] mLengths;
    private final Object[] mFreeEntries;
    private int mFreeCount;

    FixedBucketLruCache(int bucketCount, int bucketSize, int freeEntryLimit,
                        EntryPolicy<V> policy) {
        if (Integer.bitCount(bucketCount) != 1) {
            throw new IllegalArgumentException("bucketCount must be a power of two");
        }
        mBucketCount = bucketCount;
        mBucketSize = bucketSize;
        mBucketMask = bucketCount - 1;
        mPolicy = policy;
        mKeys = new long[bucketCount * bucketSize];
        mValues = new Object[bucketCount * bucketSize];
        mLengths = new byte[bucketCount];
        mFreeEntries = new Object[freeEntryLimit];
    }

    V createEntry() {
        if (mFreeCount > 0) {
            final V recycled = valueOf(mFreeEntries[--mFreeCount]);
            mFreeEntries[mFreeCount] = null;
            return recycled;
        }
        return mPolicy.create();
    }

    private void recycle(V entry) {
        if (entry != null && mPolicy.canRecycle(entry) && mFreeCount < mFreeEntries.length) {
            mFreeEntries[mFreeCount++] = entry;
        }
    }

    private static int bucketOf(long key, int mask) {
        long hash = key * 0x9E3779B97F4A7C15L;
        hash ^= hash >>> 32;
        return (int) hash & mask;
    }

    V get(long key) {
        final int bucket = bucketOf(key, mBucketMask);
        final int base = bucket * mBucketSize;
        final int length = mLengths[bucket];
        final int slot = findSlot(key, base, length);
        if (slot < 0) {
            return null;
        }
        promoteToNewest(base, slot, length);
        return valueAt(base + length - 1);
    }

    void put(long key, V value) {
        final int bucket = bucketOf(key, mBucketMask);
        final int base = bucket * mBucketSize;
        final int length = mLengths[bucket];
        final int slot = findSlot(key, base, length);
        if (slot >= 0) {
            final V previous = valueAt(slot);
            promoteToNewest(base, slot, length);
            mValues[base + length - 1] = value;
            if (previous != value) {
                recycle(previous);
            }
            return;
        }
        if (length < mBucketSize) {
            mKeys[base + length] = key;
            mValues[base + length] = value;
            mLengths[bucket] = (byte) (length + 1);
            return;
        }
        // Full bucket: evict the least-recently-used entry and append the new one.
        final int last = mBucketSize - 1;
        final V evicted = valueAt(base);
        System.arraycopy(mKeys, base + 1, mKeys, base, last);
        System.arraycopy(mValues, base + 1, mValues, base, last);
        mKeys[base + last] = key;
        mValues[base + last] = value;
        recycle(evicted);
    }

    private int findSlot(long key, int base, int length) {
        for (int i = length - 1; i >= 0; i--) {
            final int slot = base + i;
            if (mKeys[slot] == key) {
                return slot;
            }
        }
        return -1;
    }

    private void promoteToNewest(int base, int slot, int length) {
        final int newest = base + length - 1;
        if (slot == newest) {
            return;
        }
        // Move the accessed entry to the newest slot; older entries shift down.
        final long key = mKeys[slot];
        final Object value = mValues[slot];
        final int moved = newest - slot;
        System.arraycopy(mKeys, slot + 1, mKeys, slot, moved);
        System.arraycopy(mValues, slot + 1, mValues, slot, moved);
        mKeys[newest] = key;
        mValues[newest] = value;
    }

    void remove(long key, V entry) {
        final int bucket = bucketOf(key, mBucketMask);
        final int base = bucket * mBucketSize;
        final int length = mLengths[bucket];
        for (int i = length - 1; i >= 0; i--) {
            final int slot = base + i;
            if (mKeys[slot] != key || valueAt(slot) != entry) {
                continue;
            }
            final int moved = length - 1 - i;
            if (moved > 0) {
                System.arraycopy(mKeys, slot + 1, mKeys, slot, moved);
                System.arraycopy(mValues, slot + 1, mValues, slot, moved);
            }
            mKeys[base + length - 1] = 0L;
            mValues[base + length - 1] = null;
            mLengths[bucket] = (byte) (length - 1);
            recycle(entry);
            return;
        }
        recycle(entry);
    }

    /** Drop every entry but keep the free-entry pool for reuse. */
    void clearEntries() {
        Arrays.fill(mKeys, 0L);
        Arrays.fill(mValues, null);
        Arrays.fill(mLengths, (byte) 0);
    }

    /** Drop every entry and the pooled entries. */
    void clear() {
        clearEntries();
        Arrays.fill(mFreeEntries, null);
        mFreeCount = 0;
    }

    private V valueAt(int slot) {
        return valueOf(mValues[slot]);
    }

    @SuppressWarnings("unchecked")
    private static <T> T valueOf(Object value) {
        return (T) value;
    }
}
