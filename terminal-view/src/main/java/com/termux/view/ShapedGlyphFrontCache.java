package com.termux.view;

/**
 * Lazily allocated direct-mapped front cache of recent shaped-glyph entries owned by a
 * {@link TerminalView} and shared by its renderers. Not thread-safe.
 */
final class ShapedGlyphFrontCache {
    private final int mSize;
    private Object[] mEntries;

    ShapedGlyphFrontCache(int size) {
        mSize = size;
    }

    int indexFor(long hash) {
        final long mixed = hash ^ (hash >>> 32);
        return (int) mixed & (mSize - 1);
    }

    Object get(int index) {
        return mEntries == null ? null : mEntries[index];
    }

    void put(int index, Object entry) {
        if (mEntries == null) {
            mEntries = new Object[mSize];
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
