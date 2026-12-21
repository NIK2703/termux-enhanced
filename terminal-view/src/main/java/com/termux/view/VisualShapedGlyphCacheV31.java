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
 * <p>The bucket table is process-wide and shared by every renderer instance, so a run shaped in
 * one terminal session is reused by every other session that uses the same shaping
 * configuration. Entries are immutable once inserted; the short table lock only guards lookup,
 * LRU reordering and insertion, and the per-handle scratch array keeps replay independent between
 * threads that draw different renderers.</p>
 *
 * <p>Only the normal typeface style and unstyled/normal shifting runs reach this class, so Minikin
 * per-glyph fakery (which {@code drawGlyphs} cannot reproduce) is not expected; a multi-font run,
 * the most likely source of fallback fonts with different styles, is rejected explicitly.</p>
 */
@RequiresApi(Build.VERSION_CODES.S)
final class VisualShapedGlyphCacheV31 extends VisualShapedGlyphCache {

    /**
     * Bounded process-wide table: 128 buckets x 8 LRU slots = 1024 entries. Shared entries serve
     * every terminal session, so the table holds the combined working set of several tabs.
     */
    private static final int BUCKET_COUNT = 128;
    private static final int BUCKET_SIZE = 8;
    private static final int BUCKET_MASK = BUCKET_COUNT - 1;
    private static final int SLOT_COUNT = BUCKET_COUNT * BUCKET_SIZE;

    private static final class Entry {
        final long configHash;
        final long hash;
        final int skewBits;
        final int scaleXBits;
        final int textSizeBits;
        final int spacingBits;
        final boolean fakeBold;
        final boolean drawText;
        final char[] text;
        final int textLength;
        final int glyphCount;
        final int[] glyphIds;
        final float[] positions;
        final Font font;

        Entry(long configHash, long hash, char[] source, int start, int count,
              int skewBits, int scaleXBits, int textSizeBits, int spacingBits,
              boolean fakeBold, boolean drawText, int glyphCount, int[] glyphIds,
              float[] positions, Font font) {
            this.configHash = configHash;
            this.hash = hash;
            this.skewBits = skewBits;
            this.scaleXBits = scaleXBits;
            this.textSizeBits = textSizeBits;
            this.spacingBits = spacingBits;
            this.fakeBold = fakeBold;
            this.drawText = drawText;
            this.textLength = count;
            this.text = new char[count];
            System.arraycopy(source, start, this.text, 0, count);
            this.glyphCount = glyphCount;
            this.glyphIds = glyphIds;
            this.positions = positions;
            this.font = font;
        }

        boolean matches(long configHash, char[] source, int start, int count, int skewBits,
                        int scaleXBits, int textSizeBits, int spacingBits, boolean fakeBold,
                        boolean drawText) {
            if (this.configHash != configHash
                    || this.textLength != count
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

    /** Guards every mutation and lookup of the process-wide shaped run table. */
    private static final Object TABLE_LOCK = new Object();
    private static final Entry[] sBuckets = new Entry[SLOT_COUNT];
    private static final byte[] sLengths = new byte[BUCKET_COUNT];

    /** Replay scratch owned by one renderer; entries themselves are immutable. */
    private float[] mScratchPositions = new float[64];

    VisualShapedGlyphCacheV31(long configHash) {
        super(configHash);
    }

    private static int bucketIndex(long hash) {
        final long mixed = hash ^ (hash >>> 32);
        return (int) mixed & BUCKET_MASK;
    }

    /** Search and touch one shared bucket. Caller must hold {@link #TABLE_LOCK}. */
    private static Entry findLocked(int bucket, long hash, long configHash, char[] text,
                                    int start, int count, int skewBits, int scaleXBits,
                                    int textSizeBits, int spacingBits, boolean fakeBold,
                                    boolean drawText) {
        final int base = bucket * BUCKET_SIZE;
        final int length = sLengths[bucket];
        for (int i = length - 1; i >= 0; i--) {
            final int slot = base + i;
            final Entry entry = sBuckets[slot];
            if (entry.hash != hash
                    || !entry.matches(configHash, text, start, count, skewBits, scaleXBits,
                        textSizeBits, spacingBits, fakeBold, drawText)) {
                continue;
            }
            if (i != length - 1) {
                final int moved = length - 1 - i;
                System.arraycopy(sBuckets, slot + 1, sBuckets, slot, moved);
                sBuckets[base + length - 1] = entry;
            }
            return entry;
        }
        return null;
    }

    /** Insert one immutable entry into the LRU head. Caller must hold {@link #TABLE_LOCK}. */
    private static void insertLocked(int bucket, Entry entry) {
        final int base = bucket * BUCKET_SIZE;
        final int length = sLengths[bucket];
        if (length < BUCKET_SIZE) {
            sBuckets[base + length] = entry;
            sLengths[bucket] = (byte) (length + 1);
            return;
        }
        System.arraycopy(sBuckets, base + 1, sBuckets, base, BUCKET_SIZE - 1);
        sBuckets[base + BUCKET_SIZE - 1] = entry;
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
        final int bucket = bucketIndex(hash);
        final Entry hit;
        synchronized (TABLE_LOCK) {
            hit = findLocked(bucket, hash, configHash, text, start, count, skewBits,
                scaleXBits, textSizeBits, spacingBits, fakeBold, drawText);
        }
        if (hit != null) {
            drawEntry(canvas, hit, x, y, paint);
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
        final int[] glyphIds = new int[glyphCount];
        final float[] positions = new float[glyphCount * 2];
        Font font = null;
        for (int i = 0; i < glyphCount; i++) {
            final Font glyphFont = shaped.getFont(i);
            if (font == null) {
                font = glyphFont;
            } else if (!font.equals(glyphFont)) {
                return RESULT_REJECT_MULTI_FONT;
            }
            glyphIds[i] = shaped.getGlyphId(i);
            positions[i * 2] = shaped.getGlyphX(i);
            positions[i * 2 + 1] = shaped.getGlyphY(i);
        }
        if (font == null) {
            return RESULT_REJECT_EMPTY;
        }
        final Entry candidate = new Entry(configHash, hash, text, start, count,
            skewBits, scaleXBits, textSizeBits, spacingBits, fakeBold, drawText,
            glyphCount, glyphIds, positions, font);
        final Entry entry;
        final boolean stored;
        synchronized (TABLE_LOCK) {
            final Entry existing = findLocked(bucket, hash, configHash, text, start, count,
                skewBits, scaleXBits, textSizeBits, spacingBits, fakeBold, drawText);
            if (existing != null) {
                entry = existing;
                stored = false;
            } else {
                insertLocked(bucket, candidate);
                entry = candidate;
                stored = true;
            }
        }
        drawEntry(canvas, entry, x, y, paint);
        return stored ? RESULT_STORED : RESULT_HIT;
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

    @Override
    void clear() {
        synchronized (TABLE_LOCK) {
            for (int i = 0; i < SLOT_COUNT; i++) {
                sBuckets[i] = null;
            }
            for (int i = 0; i < BUCKET_COUNT; i++) {
                sLengths[i] = 0;
            }
        }
    }
}
