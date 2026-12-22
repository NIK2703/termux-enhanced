package com.termux.view;

import android.graphics.Paint;

/**
 * Bounded LRU pool of configured vector-text paints for one {@link TerminalView}.
 *
 * <p>Every renderer configuration owns an identity tag; a paint found under a matching style key
 * is reinitialized from that renderer's measuring paint when the tag differs. The pool is not
 * thread-safe: a view uses its pool only from the UI thread, while public and preview renderers
 * create private pools.</p>
 */
final class VectorPaintPool {
    static final int BUCKET_COUNT = 32;
    static final int BUCKET_SIZE = 8;
    static final int BUCKET_MASK = BUCKET_COUNT - 1;
    static final int SLOT_COUNT = BUCKET_COUNT * BUCKET_SIZE;
    static final long SRC_ATOP_KEY_BIT = 1L << 36;

    private long[] mKeys;
    private TerminalRenderer.CachedVectorPaint[] mValues;
    private byte[] mLengths;

    private static int bucket(long key) {
        long hash = key * 0x9E3779B97F4A7C15L;
        hash ^= hash >>> 32;
        return (int) hash & BUCKET_MASK;
    }

    TerminalRenderer.CachedVectorPaint obtain(Paint basePaint, Object configTag, long key,
                                                int foreground, boolean bold, boolean underline,
                                                boolean italic, boolean strikeThrough,
                                                boolean srcAtop) {
        if (mKeys == null) {
            mKeys = new long[SLOT_COUNT];
            mValues = new TerminalRenderer.CachedVectorPaint[SLOT_COUNT];
            mLengths = new byte[BUCKET_COUNT];
        }
        final int bucket = bucket(key);
        final int base = bucket * BUCKET_SIZE;
        final int length = mLengths[bucket];
        for (int i = length - 1; i >= 0; i--) {
            final int slot = base + i;
            if (mKeys[slot] != key) {
                continue;
            }
            final TerminalRenderer.CachedVectorPaint paint = mValues[slot];
            if (paint.configTag != configTag || paint.paintKey != key) {
                resetAndStyle(paint, basePaint, configTag, key, foreground, bold, underline,
                        italic, strikeThrough, srcAtop);
            }
            if (i != length - 1) {
                final int moved = length - 1 - i;
                System.arraycopy(mKeys, slot + 1, mKeys, slot, moved);
                System.arraycopy(mValues, slot + 1, mValues, slot, moved);
                mKeys[base + length - 1] = key;
                mValues[base + length - 1] = paint;
            }
            return paint;
        }
        final TerminalRenderer.CachedVectorPaint paint;
        if (length < BUCKET_SIZE) {
            paint = new TerminalRenderer.CachedVectorPaint();
            resetAndStyle(paint, basePaint, configTag, key, foreground, bold, underline, italic,
                    strikeThrough, srcAtop);
            mKeys[base + length] = key;
            mValues[base + length] = paint;
            mLengths[bucket] = (byte) (length + 1);
            return paint;
        }
        final int last = BUCKET_SIZE - 1;
        paint = mValues[base];
        resetAndStyle(paint, basePaint, configTag, key, foreground, bold, underline, italic,
                strikeThrough, srcAtop);
        System.arraycopy(mKeys, base + 1, mKeys, base, last);
        System.arraycopy(mValues, base + 1, mValues, base, last);
        mKeys[base + last] = key;
        mValues[base + last] = paint;
        return paint;
    }

    private static void resetAndStyle(TerminalRenderer.CachedVectorPaint paint, Paint basePaint,
                                      Object configTag, long key, int foreground, boolean bold,
                                      boolean underline, boolean italic, boolean strikeThrough,
                                      boolean srcAtop) {
        paint.set(basePaint);
        paint.setLetterSpacing(0f);
        paint.setColor(foreground);
        paint.setFakeBoldText(bold);
        paint.setUnderlineText(underline);
        final float skewX = italic ? TerminalRenderer.CachedVectorPaint.ITALIC_SKEW_X : 0f;
        paint.setTextSkewX(skewX);
        paint.setStrikeThruText(strikeThrough);
        paint.setXfermode(srcAtop
                ? TerminalRenderer.SRC_ATOP_XFERMODE
                : basePaint.getXfermode());
        paint.configTag = configTag;
        paint.paintKey = key;
        paint.fakeBold = bold;
        paint.skewBits = Float.floatToRawIntBits(skewX);
        paint.scaleXBits = Float.floatToRawIntBits(paint.getTextScaleX());
        paint.textSizeBits = Float.floatToRawIntBits(paint.getTextSize());
        paint.letterSpacing = 0f;
    }

    /** Drop tables and pooled paints under memory pressure; obtain reallocates lazily. */
    void release() {
        mKeys = null;
        mValues = null;
        mLengths = null;
    }
}
