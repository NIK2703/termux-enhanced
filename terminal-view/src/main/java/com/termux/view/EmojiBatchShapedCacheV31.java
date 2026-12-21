package com.termux.view;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.fonts.Font;
import android.graphics.text.PositionedGlyphs;
import android.graphics.text.TextRunShaper;
import android.os.Build;

import androidx.annotation.RequiresApi;

/**
 * Android 31+ implementation of {@link EmojiBatchShapedCache}.
 *
 * <p>Every fragment of a batch is shaped in its own {@link TextRunShaper#shapeTextRun} context,
 * exactly like the legacy per-cluster {@code drawTextRun} call, so cluster boundaries are never
 * widened. The resulting glyph IDs, per-fragment relative positions, shaped advances and
 * continuous {@link Font} segments are stored in a bounded LRU bucket table. A hit walks the
 * segments and issues one {@link Canvas#drawGlyphs} call per font segment, applying the
 * position-independent geometry formula at replay time.</p>
 */
@RequiresApi(Build.VERSION_CODES.S)
final class EmojiBatchShapedCacheV31 extends EmojiBatchShapedCache {

    private static final int BUCKET_COUNT = 256;
    private static final int BUCKET_SIZE = 8;
    private static final int BUCKET_MASK = BUCKET_COUNT - 1;
    private static final int SLOT_COUNT = BUCKET_COUNT * BUCKET_SIZE;
    private static final int FREE_ENTRY_LIMIT = 32;

    private static final class Entry {
        long hash;
        int mode;
        int fragmentCount;
        int textLength;
        char[] text;
        int[] fragmentStarts;
        int[] fragmentCharCounts;
        int[] fragmentColumns;
        int[] fragmentSpanColumns;
        int[] fragmentTextColumns;
        float[] fragmentAdvances;
        int[] fragmentGlyphStarts;
        int[] fragmentGlyphCounts;
        int glyphCount;
        int[] glyphIds;
        float[] glyphPositions;
        /** Fragment index of each glyph; used to place merged visual font segments. */
        int[] glyphFragments;
        int segmentCount;
        int[] segmentGlyphStarts;
        int[] segmentGlyphCounts;
        int[] segmentFragments;
        Font[] segmentFonts;
        boolean promoted;
        boolean rejected;
        int seenFrame;

        boolean matches(Batch b) {
            if (mode != b.mode
                    || fragmentCount != b.fragmentCount
                    || textLength != b.textCount) {
                return false;
            }
            final char[] source = b.text;
            final int sourceStart = b.textStart;
            for (int i = 0; i < textLength; i++) {
                if (text[i] != source[sourceStart + i]) {
                    return false;
                }
            }
            for (int i = 0; i < fragmentCount; i++) {
                if (fragmentStarts[i] != b.fragmentStarts[i] - sourceStart
                        || fragmentCharCounts[i] != b.fragmentCharCounts[i]
                        || fragmentColumns[i] != b.fragmentColumns[i]
                        || fragmentSpanColumns[i] != b.fragmentSpanColumns[i]
                        || fragmentTextColumns[i] != b.fragmentTextColumns[i]) {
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
    private final float[] mScratchOrigins = new float[MAX_FRAGMENTS];
    private long mHits;
    private long mPromoted;
    private long mSeen;
    private long mRejected;
    private long mEvictions;
    private long mGlyphDrawCalls;
    private long mGlyphCount;

    @Override
    String debugStats() {
        return "seen=" + mSeen
            + " promoted=" + mPromoted
            + " hits=" + mHits
            + " rejected=" + mRejected
            + " evictions=" + mEvictions
            + " drawGlyphs=" + mGlyphDrawCalls
            + " glyphs=" + mGlyphCount;
    }

    EmojiBatchShapedCacheV31(long configHash, EmojiRenderProfiler profiler) {
        super(configHash, profiler);
    }

    @Override
    int drawOrShape(Canvas canvas, Batch b) {
        final int token = profiler.begin(EmojiRenderProfiler.CACHE_CALL);
        try {
            return drawOrShapeInner(canvas, b);
        } finally {
            profiler.end(token);
        }
    }

    private int drawOrShapeInner(Canvas canvas, Batch b) {
        final int textCount = b.textCount;
        final int fragmentCount = b.fragmentCount;
        if (b.text == null || textCount <= 0 || fragmentCount <= 0
                || textCount > MAX_CHARS || fragmentCount > MAX_FRAGMENTS
                || b.paint == null || b.measurer == null) {
            return RESULT_REJECTED;
        }
        final int lookupToken = profiler.begin(EmojiRenderProfiler.CACHE_LOOKUP);
        final long hash = EmojiBatchShapedCache.hash(b, configHash);
        final int bucket = bucket(hash);
        final int base = bucket * BUCKET_SIZE;
        final int length = mLengths[bucket];
        Entry found = null;
        int foundIndex = -1;
        for (int i = length - 1; i >= 0; i--) {
            final int slot = base + i;
            final Entry entry = mBuckets[slot];
            if (entry.hash != hash || !entry.matches(b)) {
                continue;
            }
            found = entry;
            foundIndex = i;
            break;
        }
        profiler.end(lookupToken);
        if (found != null) {
            final Entry entry = found;
            if (foundIndex != length - 1) {
                final int moved = length - 1 - foundIndex;
                System.arraycopy(mBuckets, base + foundIndex + 1, mBuckets, base + foundIndex,
                    moved);
                mBuckets[base + length - 1] = entry;
            }
            if (entry.rejected) {
                mRejected++;
                return RESULT_REJECTED;
            }
            if (!entry.promoted) {
                // Two-phase rule: a batch recorded on this very frame keeps the legacy path, so
                // the first appearance of new content never pays for shaping on the UI thread.
                if (entry.seenFrame == b.frameId) {
                    mSeen++;
                    return RESULT_SEEN;
                }
                if (!promote(entry, b)) {
                    return RESULT_REJECTED;
                }
                drawEntry(canvas, entry, b);
                mPromoted++;
                return RESULT_PROMOTED;
            }
            drawEntry(canvas, entry, b);
            mHits++;
            return RESULT_HIT;
        }

        final int recordToken = profiler.begin(EmojiRenderProfiler.CACHE_RECORD);
        final Entry entry = takeEntry(textCount, fragmentCount);
        entry.hash = hash;
        entry.mode = b.mode;
        entry.fragmentCount = fragmentCount;
        entry.textLength = textCount;
        System.arraycopy(b.text, b.textStart, entry.text, 0, textCount);
        final int sourceStart = b.textStart;
        for (int i = 0; i < fragmentCount; i++) {
            entry.fragmentStarts[i] = b.fragmentStarts[i] - sourceStart;
            entry.fragmentCharCounts[i] = b.fragmentCharCounts[i];
            entry.fragmentColumns[i] = b.fragmentColumns[i];
            entry.fragmentSpanColumns[i] = b.fragmentSpanColumns[i];
            entry.fragmentTextColumns[i] = b.fragmentTextColumns[i];
        }
        entry.seenFrame = b.frameId;
        entry.promoted = false;
        entry.rejected = false;
        entry.glyphCount = 0;
        entry.segmentCount = 0;
        insert(bucket, base, length, entry);
        profiler.end(recordToken);
        mSeen++;
        return RESULT_SEEN;
    }

    private boolean promote(Entry entry, Batch b) {
        final int token = profiler.begin(EmojiRenderProfiler.CACHE_PROMOTE);
        try {
            return promoteInner(entry, b);
        } finally {
            profiler.end(token);
        }
    }

    private boolean promoteInner(Entry entry, Batch b) {
        final char[] text = b.text;
        final int textStart = b.textStart;
        int totalGlyphs = 0;
        int totalSegments = 0;
        // Visual batches shape every fragment independently, but a continuous Font segment may
        // span fragment boundaries: drawGlyphs already places every glyph explicitly, so one
        // call per font across the whole batch is pixel-identical to one call per fragment.
        // Natural batches keep per-fragment segments because each fragment may carry its own
        // fit-scale canvas transform.
        final boolean mergeFragments = entry.mode == MODE_VISUAL;
        Font runFont = null;
        try {
            for (int f = 0; f < entry.fragmentCount; f++) {
                if (!mergeFragments) {
                    runFont = null;
                }
                final int start = textStart + entry.fragmentStarts[f];
                final int count = entry.fragmentCharCounts[f];
                final int shapeToken = profiler.begin(EmojiRenderProfiler.CACHE_SHAPE);
                final PositionedGlyphs shaped;
                try {
                    shaped = TextRunShaper.shapeTextRun(
                        text, start, count, start, count, 0f, 0f, false, b.paint);
                } finally {
                    profiler.end(shapeToken);
                }
                final int glyphCount = shaped.glyphCount();
                if (glyphCount <= 0) {
                    return reject(entry);
                }
                final int newTotal = totalGlyphs + glyphCount;
                if (newTotal > MAX_GLYPHS) {
                    return reject(entry);
                }
                final int extractToken =
                    profiler.begin(EmojiRenderProfiler.CACHE_SHAPE_EXTRACT);
                try {
                    entry.glyphIds = ensureInts(entry.glyphIds, newTotal);
                    entry.glyphPositions = ensureFloats(entry.glyphPositions, newTotal * 2);
                    entry.glyphFragments = ensureInts(entry.glyphFragments, newTotal);
                    entry.fragmentGlyphStarts[f] = totalGlyphs;
                    entry.fragmentGlyphCounts[f] = glyphCount;
                    for (int i = 0; i < glyphCount; i++) {
                        final Font font = shaped.getFont(i);
                        if (font == null) {
                            return reject(entry);
                        }
                        if (runFont == null || !runFont.equals(font)) {
                            if (totalSegments >= MAX_SEGMENTS) {
                                return reject(entry);
                            }
                            final int needed = totalSegments + 1;
                            entry.segmentGlyphStarts =
                                ensureInts(entry.segmentGlyphStarts, needed);
                            entry.segmentGlyphCounts =
                                ensureInts(entry.segmentGlyphCounts, needed);
                            entry.segmentFragments =
                                ensureInts(entry.segmentFragments, needed);
                            entry.segmentFonts = ensureFonts(entry.segmentFonts, needed);
                            entry.segmentGlyphStarts[totalSegments] = totalGlyphs + i;
                            entry.segmentGlyphCounts[totalSegments] = 1;
                            entry.segmentFragments[totalSegments] = f;
                            entry.segmentFonts[totalSegments] = font;
                            totalSegments++;
                            runFont = font;
                        } else {
                            entry.segmentGlyphCounts[totalSegments - 1]++;
                        }
                        final int glyph = totalGlyphs + i;
                        entry.glyphIds[glyph] = shaped.getGlyphId(i);
                        entry.glyphPositions[glyph * 2] = shaped.getGlyphX(i);
                        entry.glyphPositions[glyph * 2 + 1] = shaped.getGlyphY(i);
                        entry.glyphFragments[glyph] = f;
                    }
                } finally {
                    profiler.end(extractToken);
                }
                totalGlyphs = newTotal;
                // The advance comes from the same measurement the legacy path uses for this
                // fragment (getRunAdvance for natural, getRunAdvance with the styled paint for
                // the stretched grid); PositionedGlyphs.getAdvance() is deliberately not used.
                final int measureToken = profiler.begin(EmojiRenderProfiler.CACHE_MEASURE);
                try {
                    entry.fragmentAdvances[f] = b.measurer.measureAdvance(
                        text, start, count, b.paint, b.mode);
                } finally {
                    profiler.end(measureToken);
                }
            }
        } catch (RuntimeException e) {
            return reject(entry);
        }
        entry.glyphCount = totalGlyphs;
        entry.segmentCount = totalSegments;
        entry.promoted = true;
        entry.rejected = false;
        return true;
    }

    private void drawEntry(Canvas canvas, Entry entry, Batch b) {
        final int token = profiler.begin(EmojiRenderProfiler.CACHE_REPLAY);
        try {
            drawEntryInner(canvas, entry, b);
        } finally {
            profiler.end(token);
        }
    }

    private void drawEntryInner(Canvas canvas, Entry entry, Batch b) {
        if (entry.mode == MODE_VISUAL) {
            drawVisualEntry(canvas, entry, b);
            return;
        }
        float[] scratch = mScratchPositions;
        int segmentIndex = 0;
        final float[] relative = entry.glyphPositions;
        final int[] glyphIds = entry.glyphIds;
        for (int f = 0; f < entry.fragmentCount; f++) {
            final float advance = entry.fragmentAdvances[f];
            final int spanColumns = entry.fragmentSpanColumns[f];
            final int prepToken = profiler.begin(EmojiRenderProfiler.CACHE_REPLAY_PREP);
            final float originX;
            float fitScale = 1f;
            if (entry.mode == MODE_VISUAL) {
                originX = visualFragmentOriginX(b.batchOriginX, entry.fragmentColumns[f],
                    spanColumns, b.cellWidth, advance);
            } else {
                originX = naturalFragmentLeft(b.batchOriginX, entry.fragmentColumns[f],
                    b.cellWidth);
                fitScale = TerminalRenderer.runTextScale(b.cellWidth, spanColumns,
                    entry.fragmentTextColumns[f], 0f, advance, false, true, b.cellFitted);
            }
            profiler.end(prepToken);
            final boolean scaled = fitScale != 1f;
            if (scaled) {
                // Same transform the legacy natural path installs around its drawTextRun: the
                // translate keeps the origin exact and the glyphs keep their natural outlines.
                final int transformToken =
                    profiler.begin(EmojiRenderProfiler.CACHE_CANVAS_TRANSFORM);
                try {
                    canvas.save();
                    canvas.translate(originX, 0f);
                    canvas.scale(fitScale, 1f);
                } finally {
                    profiler.end(transformToken);
                }
            }
            final float baseX = scaled ? 0f : originX;
            final float baseY = b.baselineY;
            while (segmentIndex < entry.segmentCount
                    && entry.segmentFragments[segmentIndex] == f) {
                final int segmentStart = entry.segmentGlyphStarts[segmentIndex];
                final int segmentCount = entry.segmentGlyphCounts[segmentIndex];
                final int positionsToken =
                    profiler.begin(EmojiRenderProfiler.CACHE_REPLAY_PREP);
                try {
                    final int needed = segmentCount * 2;
                    if (scratch.length < needed) {
                        scratch = new float[needed];
                        mScratchPositions = scratch;
                    }
                    for (int g = 0, p = 0; g < segmentCount; g++) {
                        final int glyph = segmentStart + g;
                        scratch[p] = baseX + relative[glyph * 2];
                        scratch[p + 1] = baseY + relative[glyph * 2 + 1];
                        p += 2;
                    }
                } finally {
                    profiler.end(positionsToken);
                }
                final int drawToken = profiler.begin(EmojiRenderProfiler.CACHE_DRAW_GLYPHS);
                try {
                    canvas.drawGlyphs(glyphIds, segmentStart, scratch, 0, segmentCount,
                        entry.segmentFonts[segmentIndex], b.paint);
                } finally {
                    profiler.end(drawToken);
                }
                mGlyphDrawCalls++;
                mGlyphCount += segmentCount;
                segmentIndex++;
            }
            if (scaled) {
                final int transformToken =
                    profiler.begin(EmojiRenderProfiler.CACHE_CANVAS_TRANSFORM);
                try {
                    canvas.restore();
                } finally {
                    profiler.end(transformToken);
                }
            }
        }
    }

    /**
     * Replay a visual-grid batch. Fragment origins are computed once, then each continuous Font
     * segment is emitted as a single {@link Canvas#drawGlyphs} call whose positions mix the
     * fragment origins of the glyphs it covers.
     */
    private void drawVisualEntry(Canvas canvas, Entry entry, Batch b) {
        final float[] origins = mScratchOrigins;
        final int originToken = profiler.begin(EmojiRenderProfiler.CACHE_REPLAY_PREP);
        try {
            for (int f = 0; f < entry.fragmentCount; f++) {
                origins[f] = visualFragmentOriginX(b.batchOriginX, entry.fragmentColumns[f],
                    entry.fragmentSpanColumns[f], b.cellWidth, entry.fragmentAdvances[f]);
            }
        } finally {
            profiler.end(originToken);
        }
        float[] scratch = mScratchPositions;
        final float[] relative = entry.glyphPositions;
        final int[] glyphIds = entry.glyphIds;
        final int[] glyphFragments = entry.glyphFragments;
        final float baseY = b.baselineY;
        for (int segmentIndex = 0; segmentIndex < entry.segmentCount; segmentIndex++) {
            final int segmentStart = entry.segmentGlyphStarts[segmentIndex];
            final int segmentCount = entry.segmentGlyphCounts[segmentIndex];
            final int positionsToken = profiler.begin(EmojiRenderProfiler.CACHE_REPLAY_PREP);
            try {
                final int needed = segmentCount * 2;
                if (scratch.length < needed) {
                    scratch = new float[needed];
                    mScratchPositions = scratch;
                }
                for (int g = 0, p = 0; g < segmentCount; g++) {
                    final int glyph = segmentStart + g;
                    final int fragment = glyphFragments[glyph];
                    scratch[p] = origins[fragment] + relative[glyph * 2];
                    scratch[p + 1] = baseY + relative[glyph * 2 + 1];
                    p += 2;
                }
            } finally {
                profiler.end(positionsToken);
            }
            final int drawToken = profiler.begin(EmojiRenderProfiler.CACHE_DRAW_GLYPHS);
            try {
                canvas.drawGlyphs(glyphIds, segmentStart, scratch, 0, segmentCount,
                    entry.segmentFonts[segmentIndex], b.paint);
            } finally {
                profiler.end(drawToken);
            }
            mGlyphDrawCalls++;
            mGlyphCount += segmentCount;
        }
    }

    private boolean reject(Entry entry) {
        mRejected++;
        entry.promoted = false;
        entry.rejected = true;
        entry.glyphCount = 0;
        entry.segmentCount = 0;
        clearFonts(entry);
        return false;
    }

    private Entry takeEntry(int textCount, int fragmentCount) {
        final Entry entry;
        if (mFreeCount > 0) {
            entry = mFreeEntries[--mFreeCount];
            mFreeEntries[mFreeCount] = null;
        } else {
            entry = new Entry();
        }
        entry.text = ensureChars(entry.text, textCount);
        entry.fragmentStarts = ensureInts(entry.fragmentStarts, fragmentCount);
        entry.fragmentCharCounts = ensureInts(entry.fragmentCharCounts, fragmentCount);
        entry.fragmentColumns = ensureInts(entry.fragmentColumns, fragmentCount);
        entry.fragmentSpanColumns = ensureInts(entry.fragmentSpanColumns, fragmentCount);
        entry.fragmentTextColumns = ensureInts(entry.fragmentTextColumns, fragmentCount);
        entry.fragmentAdvances = ensureFloats(entry.fragmentAdvances, fragmentCount);
        entry.fragmentGlyphStarts = ensureInts(entry.fragmentGlyphStarts, fragmentCount);
        entry.fragmentGlyphCounts = ensureInts(entry.fragmentGlyphCounts, fragmentCount);
        entry.glyphCount = 0;
        entry.segmentCount = 0;
        entry.promoted = false;
        entry.rejected = false;
        clearFonts(entry);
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
        mEvictions++;
        recycle(evicted);
    }

    private void recycle(Entry entry) {
        if (entry == null) {
            return;
        }
        clearFonts(entry);
        entry.segmentCount = 0;
        if (mFreeCount < mFreeEntries.length) {
            mFreeEntries[mFreeCount++] = entry;
        }
    }

    private static void clearFonts(Entry entry) {
        final Font[] fonts = entry.segmentFonts;
        if (fonts == null) {
            return;
        }
        for (int i = 0; i < fonts.length; i++) {
            fonts[i] = null;
        }
    }

    private static char[] ensureChars(char[] array, int needed) {
        if (array != null && array.length >= needed) {
            return array;
        }
        return array == null ? new char[needed] : java.util.Arrays.copyOf(array, needed);
    }

    private static int[] ensureInts(int[] array, int needed) {
        if (array != null && array.length >= needed) {
            return array;
        }
        return array == null ? new int[needed] : java.util.Arrays.copyOf(array, needed);
    }

    private static float[] ensureFloats(float[] array, int needed) {
        if (array != null && array.length >= needed) {
            return array;
        }
        return array == null ? new float[needed] : java.util.Arrays.copyOf(array, needed);
    }

    private static Font[] ensureFonts(Font[] array, int needed) {
        if (array != null && array.length >= needed) {
            return array;
        }
        return array == null ? new Font[needed] : java.util.Arrays.copyOf(array, needed);
    }

    @Override
    void clear() {
        for (int i = 0; i < SLOT_COUNT; i++) {
            final Entry entry = mBuckets[i];
            if (entry != null) {
                clearFonts(entry);
            }
            mBuckets[i] = null;
        }
        for (int i = 0; i < BUCKET_COUNT; i++) {
            mLengths[i] = 0;
        }
        for (int i = 0; i < mFreeCount; i++) {
            final Entry entry = mFreeEntries[i];
            if (entry != null) {
                clearFonts(entry);
            }
            mFreeEntries[i] = null;
        }
        mFreeCount = 0;
    }
}
