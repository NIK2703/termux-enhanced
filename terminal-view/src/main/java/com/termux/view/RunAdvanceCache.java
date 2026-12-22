package com.termux.view;

import android.graphics.Typeface;

/**
 * Bounded width cache for the shaped run the text pass is about to draw.
 *
 * <p>Port of Ghostty's position-independent shaping cache idea: a run is identified by its
 * text, shaping configuration and paint shape, not by its row or column, so identical runs share
 * a measurement even when they move between rows, scroll, repeat on another line, or are drawn
 * by another renderer with the same typography. The expensive Android calls
 * ({@link android.graphics.Paint#getRunAdvance} and shaped
 * {@link android.graphics.Paint#measureText}) run once per distinct run instead of once per
 * draw; this is used by the calibrated/emoji fit and by italic or fake-bold visual runs. The
 * table is a fixed array of small LRU buckets (Ghostty's {@code CacheTable}), so a screen of
 * unique truecolor runs cannot grow it without bound and a new run evicts only one
 * least-recently-used entry instead of clearing every cached width.</p>
 *
 * <p>A cache instance is not thread-safe. A {@link TerminalView} owns one and shares it between
 * renderers that live on the UI thread; public and preview renderers keep private instances.
 * Entries contain no pictures, rows, sessions or geometry, so they are safe to reuse across
 * sessions once the full typographic key matches.</p>
 */
final class RunAdvanceCache {
    static final int BUCKET_COUNT = 128;
    static final int BUCKET_SIZE = 8;
    static final int BUCKET_MASK = BUCKET_COUNT - 1;
    static final int SLOT_COUNT = BUCKET_COUNT * BUCKET_SIZE;
    static final int FREE_ENTRY_LIMIT = 32;
    private static final long FNV_OFFSET = 0xcbf29ce484222325L;
    private static final long FNV_PRIME = 0x100000001b3L;

    static final class Entry {
        long hash;
        long configHash;
        Typeface typeface;
        char[] text;
        int length;
        float width;
        int skewBits;
        int scaleXBits;
        int textSizeBits;
        boolean fakeBold;
        boolean drawText;

        boolean matches(char[] source, int start, int count, long configHash, Typeface typeface,
                        int skewBits, int scaleXBits, int textSizeBits, boolean fakeBold,
                        boolean drawText) {
            if (this.length != count
                    || this.configHash != configHash
                    || this.typeface != typeface
                    || this.skewBits != skewBits || this.scaleXBits != scaleXBits
                    || this.textSizeBits != textSizeBits
                    || this.fakeBold != fakeBold || this.drawText != drawText) {
                return false;
            }
            final char[] stored = this.text;
            for (int i = 0; i < count; i++) {
                if (stored[i] != source[start + i]) {
                    return false;
                }
            }
            return true;
        }
    }

    private Entry[] mBuckets;
    private byte[] mLengths;
    /**
     * Bounded pool of evicted records. Scrolling or full-screen output introduces new runs
     * every frame, and reusing the record and its char[] keeps the bounded cache from
     * allocating a fresh copy for every miss.
     */
    private Entry[] mFreeEntries;
    private int mFreeCount;

    private static int bucket(long hash) {
        final long mixed = hash ^ (hash >>> 32);
        return (int) mixed & BUCKET_MASK;
    }

    static long hash(char[] text, int start, int count, long configHash, int skewBits,
                     int scaleXBits, int textSizeBits, boolean fakeBold, boolean drawText) {
        long hash = FNV_OFFSET;
        hash = (hash ^ configHash) * FNV_PRIME;
        hash = (hash ^ count) * FNV_PRIME;
        hash = (hash ^ skewBits) * FNV_PRIME;
        hash = (hash ^ scaleXBits) * FNV_PRIME;
        hash = (hash ^ textSizeBits) * FNV_PRIME;
        hash = (hash ^ (fakeBold ? 1 : 0)) * FNV_PRIME;
        hash = (hash ^ (drawText ? 1 : 0)) * FNV_PRIME;
        for (int i = start, end = start + count; i < end; i++) {
            hash = (hash ^ text[i]) * FNV_PRIME;
        }
        return hash == 0 ? 1 : hash;
    }

    Entry get(long hash, char[] text, int start, int count, long configHash, Typeface typeface,
              int skewBits, int scaleXBits, int textSizeBits, boolean fakeBold,
              boolean drawText) {
        if (mBuckets == null) {
            return null;
        }
        final int bucket = bucket(hash);
        final int base = bucket * BUCKET_SIZE;
        final int length = mLengths[bucket];
        for (int i = length - 1; i >= 0; i--) {
            final int slot = base + i;
            final Entry entry = mBuckets[slot];
            if (entry.hash != hash || !entry.matches(text, start, count, configHash, typeface,
                    skewBits, scaleXBits, textSizeBits, fakeBold, drawText)) {
                continue;
            }
            if (i != length - 1) {
                final int moved = length - 1 - i;
                System.arraycopy(mBuckets, slot + 1, mBuckets, slot, moved);
                mBuckets[base + length - 1] = entry;
            }
            return entry;
        }
        return null;
    }

    void put(long hash, char[] text, int start, int count, float width, long configHash,
             Typeface typeface, int skewBits, int scaleXBits, int textSizeBits,
             boolean fakeBold, boolean drawText) {
        if (mBuckets == null) {
            mBuckets = new Entry[SLOT_COUNT];
            mLengths = new byte[BUCKET_COUNT];
            mFreeEntries = new Entry[FREE_ENTRY_LIMIT];
            mFreeCount = 0;
        }
        final int bucket = bucket(hash);
        final int base = bucket * BUCKET_SIZE;
        final int length = mLengths[bucket];
        final Entry entry = takeEntry(count);
        entry.hash = hash;
        entry.configHash = configHash;
        entry.typeface = typeface;
        entry.width = width;
        entry.skewBits = skewBits;
        entry.scaleXBits = scaleXBits;
        entry.textSizeBits = textSizeBits;
        entry.fakeBold = fakeBold;
        entry.drawText = drawText;
        entry.length = count;
        System.arraycopy(text, start, entry.text, 0, count);
        if (length < BUCKET_SIZE) {
            mBuckets[base + length] = entry;
            mLengths[bucket] = (byte) (length + 1);
            return;
        }
        final int last = BUCKET_SIZE - 1;
        final Entry evicted = mBuckets[base];
        System.arraycopy(mBuckets, base + 1, mBuckets, base, last);
        mBuckets[base + last] = entry;
        recycle(evicted);
    }

    /** Drop the tables themselves under memory pressure; a later put reallocates lazily. */
    void release() {
        mBuckets = null;
        mLengths = null;
        mFreeEntries = null;
        mFreeCount = 0;
    }

    private Entry takeEntry(int count) {
        final Entry entry;
        if (mFreeCount > 0) {
            entry = mFreeEntries[--mFreeCount];
            mFreeEntries[mFreeCount] = null;
        } else {
            entry = new Entry();
        }
        if (entry.text == null || entry.text.length < count) {
            entry.text = new char[count];
        }
        return entry;
    }

    private void recycle(Entry entry) {
        if (entry != null && mFreeCount < mFreeEntries.length) {
            mFreeEntries[mFreeCount++] = entry;
        }
    }
}
