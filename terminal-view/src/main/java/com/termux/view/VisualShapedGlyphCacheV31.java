package com.termux.view;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.fonts.Font;
import android.graphics.text.PositionedGlyphs;
import android.graphics.text.TextRunShaper;
import android.os.Build;

import androidx.annotation.RequiresApi;

/**
 * Android 31+ implementation of {@link VisualShapedGlyphCache}.
 *
 * <p>A hit skips Minikin layout entirely and replays the cached glyph IDs and relative positions
 * through {@link Canvas#drawGlyphs}. On a miss the run is shaped once with the same paint and
 * copied into a bounded LRU bucket table; a run that shapes to multiple fonts, no glyphs or an
 * unexpected failure is rejected so the caller falls back to the original text draw.</p>
 *
 * <p>Only the normal typeface style and unstyled/normal shifting runs reach this class, so Minikin
 * per-glyph fakery (which {@code drawGlyphs} cannot reproduce) is not expected; a multi-font run,
 * the most likely source of fallback fonts with different styles, is rejected explicitly.</p>
 */
@RequiresApi(Build.VERSION_CODES.S)
final class VisualShapedGlyphCacheV31 extends VisualShapedGlyphCache {

    private static final int BUCKET_COUNT = 32;
    private static final int BUCKET_SIZE = 8;
    private static final int BUCKET_MASK = BUCKET_COUNT - 1;
    private static final int SLOT_COUNT = BUCKET_COUNT * BUCKET_SIZE;
    private static final int FREE_ENTRY_LIMIT = 32;

    private static final class Entry {
        long hash;
        int skewBits;
        int scaleXBits;
        int textSizeBits;
        int spacingBits;
        boolean fakeBold;
        boolean drawText;
        char[] text;
        int textLength;
        int glyphCount;
        int[] glyphIds;
        float[] positions;
        Font font;

        boolean matches(char[] source, int start, int count, int skewBits, int scaleXBits,
                        int textSizeBits, int spacingBits, boolean fakeBold, boolean drawText) {
            if (this.textLength != count
                    || this.skewBits != skewBits
                    || this.scaleXBits != scaleXBits
                    || this.textSizeBits != textSizeBits
                    || this.spacingBits != spacingBits
                    || this.fakeBold != fakeBold
                    || this.drawText != drawText) {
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

    private final Entry[] mBuckets = new Entry[SLOT_COUNT];
    private final byte[] mLengths = new byte[BUCKET_COUNT];
    private final Entry[] mFreeEntries = new Entry[FREE_ENTRY_LIMIT];
    private int mFreeCount;
    private float[] mScratchPositions = new float[64];

    VisualShapedGlyphCacheV31(long configHash) {
        super(configHash);
    }

    @Override
    int drawOrShape(Canvas canvas, char[] text, int start, int count, float x, float y,
                    Paint paint, int skewBits, int scaleXBits, int textSizeBits,
                    boolean fakeBold, int spacingBits, boolean drawText) {
        if (count <= 0) {
            return RESULT_REJECT_EMPTY;
        }
        final long hash = VisualShapedGlyphCache.hash(text, start, count, configHash,
            skewBits, scaleXBits, textSizeBits, spacingBits, fakeBold, drawText);
        final int bucket = bucket(hash);
        final int base = bucket * BUCKET_SIZE;
        final int length = mLengths[bucket];
        for (int i = length - 1; i >= 0; i--) {
            final int slot = base + i;
            final Entry entry = mBuckets[slot];
            if (entry.hash != hash
                    || !entry.matches(text, start, count, skewBits, scaleXBits, textSizeBits,
                        spacingBits, fakeBold, drawText)) {
                continue;
            }
            if (i != length - 1) {
                final int moved = length - 1 - i;
                System.arraycopy(mBuckets, slot + 1, mBuckets, slot, moved);
                mBuckets[base + length - 1] = entry;
            }
            drawEntry(canvas, entry, x, y, paint);
            return RESULT_HIT;
        }

        final PositionedGlyphs shaped;
        try {
            shaped = TextRunShaper.shapeTextRun(text, start, count, start, count,
                0f, 0f, false, paint);
        } catch (RuntimeException e) {
            return RESULT_REJECT_ERROR;
        }
        final int glyphCount = shaped.glyphCount();
        if (glyphCount <= 0) {
            return RESULT_REJECT_EMPTY;
        }
        final Entry entry = takeEntry(count, glyphCount);
        entry.hash = hash;
        entry.skewBits = skewBits;
        entry.scaleXBits = scaleXBits;
        entry.textSizeBits = textSizeBits;
        entry.spacingBits = spacingBits;
        entry.fakeBold = fakeBold;
        entry.drawText = drawText;
        entry.textLength = count;
        System.arraycopy(text, start, entry.text, 0, count);
        entry.glyphCount = glyphCount;
        Font font = null;
        for (int i = 0; i < glyphCount; i++) {
            final Font glyphFont = shaped.getFont(i);
            if (font == null) {
                font = glyphFont;
            } else if (!font.equals(glyphFont)) {
                recycle(entry);
                return RESULT_REJECT_MULTI_FONT;
            }
            entry.glyphIds[i] = shaped.getGlyphId(i);
            entry.positions[i * 2] = shaped.getGlyphX(i);
            entry.positions[i * 2 + 1] = shaped.getGlyphY(i);
        }
        if (font == null) {
            recycle(entry);
            return RESULT_REJECT_EMPTY;
        }
        entry.font = font;
        insert(bucket, base, length, entry);
        drawEntry(canvas, entry, x, y, paint);
        return RESULT_STORED;
    }

    private void drawEntry(Canvas canvas, Entry entry, float x, float y, Paint paint) {
        final int glyphCount = entry.glyphCount;
        final int needed = glyphCount * 2;
        if (mScratchPositions.length < needed) {
            mScratchPositions = new float[needed];
        }
        final float[] relative = entry.positions;
        final float[] absolute = mScratchPositions;
        for (int i = 0, p = 0; i < glyphCount; i++, p += 2) {
            absolute[p] = x + relative[p];
            absolute[p + 1] = y + relative[p + 1];
        }
        canvas.drawGlyphs(entry.glyphIds, 0, absolute, 0, glyphCount, entry.font, paint);
    }

    private Entry takeEntry(int textCount, int glyphCount) {
        final Entry entry;
        if (mFreeCount > 0) {
            entry = mFreeEntries[--mFreeCount];
            mFreeEntries[mFreeCount] = null;
        } else {
            entry = new Entry();
        }
        if (entry.text == null || entry.text.length < textCount) {
            entry.text = new char[textCount];
        }
        if (entry.glyphIds == null || entry.glyphIds.length < glyphCount) {
            entry.glyphIds = new int[glyphCount];
        }
        final int positionCount = glyphCount * 2;
        if (entry.positions == null || entry.positions.length < positionCount) {
            entry.positions = new float[positionCount];
        }
        entry.font = null;
        return entry;
    }

    private void insert(int bucket, int base, int length, Entry entry) {
        if (length < BUCKET_SIZE) {
            mBuckets[base + length] = entry;
            mLengths[bucket] = (byte) (length + 1);
            return;
        }
        final Entry evicted = mBuckets[base];
        System.arraycopy(mBuckets, base + 1, mBuckets, base, BUCKET_SIZE - 1);
        mBuckets[base + BUCKET_SIZE - 1] = entry;
        recycle(evicted);
    }

    private void recycle(Entry entry) {
        if (entry == null) {
            return;
        }
        entry.font = null;
        if (mFreeCount < mFreeEntries.length) {
            mFreeEntries[mFreeCount++] = entry;
        }
    }

    @Override
    void clear() {
        for (int i = 0; i < SLOT_COUNT; i++) {
            mBuckets[i] = null;
        }
        for (int i = 0; i < BUCKET_COUNT; i++) {
            mLengths[i] = 0;
        }
        for (int i = 0; i < mFreeCount; i++) {
            final Entry entry = mFreeEntries[i];
            if (entry != null) {
                entry.font = null;
            }
            mFreeEntries[i] = null;
        }
        mFreeCount = 0;
    }
}
