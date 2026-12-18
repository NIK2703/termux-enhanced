package com.termux.view;

import android.graphics.Canvas;
import android.graphics.Picture;

import com.termux.terminal.TerminalRenderSource;
import com.termux.terminal.TerminalRow;

import java.util.Arrays;

/**
 * Bounded live-view cache of one display list per unchanged terminal row.
 *
 * <p>The key is the row object identity: {@link TerminalRow} does not override equals/hashCode,
 * and a ring slot keeps its identity while the screen scrolls. A row that the buffer marked dirty
 * is never taken from this cache, so an entry only ever describes the content it was recorded
 * from. The table is a fixed array of small LRU buckets (the same layout as Ghostty's
 * {@code CacheTable} and the renderer's visual-run cache), so a frame's row lookups avoid
 * {@link java.util.LinkedHashMap} node unlink/relink work and the cache never grows with the
 * transcript.</p>
 *
 * <p>Frame-wide inputs (grid width/height, reverse video and palette hash) that change the
 * rendered pixels are tracked here. Selection bounds are not frame-wide: each record stores the
 * row-local {@code selx1/selx2} span it was recorded with, and {@link #matches} compares that
 * span per row. A selection drag therefore only re-records the rows whose own span changed
 * instead of wiping every clean row picture. {@code dirtyRect} and {@code pixelsValid} stay
 * inputs to the renderer: they decide whether a row may be read, not what the cached picture
 * contains.</p>
 */
final class RowPictureCache {

    private static final int BUCKET_COUNT = 32;
    private static final int BUCKET_SIZE = 8;
    private static final int BUCKET_MASK = BUCKET_COUNT - 1;
    private static final int SLOT_COUNT = BUCKET_COUNT * BUCKET_SIZE;

    /** One cached row picture plus the per-row state that is not part of the row's cells. */
    static final class Entry {
        Picture picture;
        int columns;
        int cursorX;
        int cursorStyle;
        int selectionX1;
        int selectionX2;
        long version;
        Entry() {}
    }

    /** Return a reusable row picture record, or allocate one when the small pool is empty. */
    Entry createEntry() {
        if (mFreeCount > 0) {
            final Entry recycled = mFreeEntries[--mFreeCount];
            mFreeEntries[mFreeCount] = null;
            return recycled;
        }
        return new Entry();
    }

    private void recycle(Entry entry) {
        if (entry == null) {
            return;
        }
        if (mFreeCount < mFreeEntries.length) {
            mFreeEntries[mFreeCount++] = entry;
        }
    }

    /** Paints one row into a picture; owned by the renderer, invoked by the cache. */
    @FunctionalInterface
    interface RowRenderer {
        void render(Canvas canvas, TerminalRenderSource source, TerminalRow lineObject,
                    int columns, int cursorX, int selx1, int selx2, int cursorShape,
                    boolean reverseVideo, int[] palette, int rawBgColor,
                    float heightOffset, boolean drawText);
    }

    /**
     * N1 record admission for one frame.
     *
     * <p>A dirty row must be recorded before it can be replayed, and a record costs roughly
     * 2.7&times; a direct draw in the measured profile (119.6 µs vs 44.8 µs). Recording every
     * dirty row is therefore a win for one changed line and a large loss for full-screen output,
     * where all 77 rows are dirty at once. The threshold keeps the current sparse-dirty
     * behaviour; above it, dirty rows are drawn directly and only clean rows may fill the cache.
     * The clean budget is separate so dirty records never consume it, and together they cap one
     * frame at 16 records. At 8 clean records per frame the 77-row viewport fills over about ten
     * frames, while a normal sparse-dirty frame (2.06 misses on average) still records exactly
     * what it used to.</p>
     */
    static final class RecordBudget {
        private static final int MAX_DIRTY_ROWS_TO_RECORD = 8;
        private static final int MAX_CLEAN_RECORDS_PER_FRAME = 8;

        private boolean mRecordDirtyRows;
        private int mCleanRecords;

        void begin(int dirtyVisible) {
            mRecordDirtyRows = dirtyVisible <= MAX_DIRTY_ROWS_TO_RECORD;
            mCleanRecords = 0;
        }

        boolean shouldRecord(boolean rowDirty) {
            return rowDirty ? mRecordDirtyRows
                    : mCleanRecords < MAX_CLEAN_RECORDS_PER_FRAME;
        }

        void recorded(boolean rowDirty) {
            if (!rowDirty) {
                mCleanRecords++;
            }
        }
        RecordBudget() {}
    }

    private final TerminalRow[] mKeys = new TerminalRow[SLOT_COUNT];
    private final Entry[] mValues = new Entry[SLOT_COUNT];
    private final byte[] mLengths = new byte[BUCKET_COUNT];
    /**
     * Small bounded pool of evicted records. A record keeps its recorded {@link Picture}; the
     * next miss re-records it instead of allocating another Entry and native display list.
     * The pool is capped so clearing / palette changes still release most memory.
     */
    private static final int FREE_ENTRY_LIMIT = 16;
    private final Entry[] mFreeEntries = new Entry[FREE_ENTRY_LIMIT];
    private int mFreeCount;
    private int mSize;

    private static int bucketOf(TerminalRow row) {
        final int hash = System.identityHashCode(row);
        return (hash ^ (hash >>> 16)) & BUCKET_MASK;
    }

    private boolean mInitialized;
    private int mColumns;
    private int mRows;
    private boolean mReverseVideo;
    private long mPaletteHash;
    private final RecordBudget mRecordBudget = new RecordBudget();

    /** Manual diagnostics only: hit/miss/record/evict totals since the renderer was created. */
    private long mHits;
    private long mMisses;
    private long mRecords;
    private long mEvictions;

    Entry get(TerminalRow row) {
        final int bucket = bucketOf(row);
        final int base = bucket * BUCKET_SIZE;
        final int length = mLengths[bucket];
        for (int i = length - 1; i >= 0; i--) {
            final int slot = base + i;
            if (mKeys[slot] != row) {
                continue;
            }
            final Entry value = mValues[slot];
            if (i != length - 1) {
                // Move the accessed entry to the newest slot; older entries shift down.
                final int moved = length - 1 - i;
                System.arraycopy(mKeys, slot + 1, mKeys, slot, moved);
                System.arraycopy(mValues, slot + 1, mValues, slot, moved);
                mKeys[base + length - 1] = row;
                mValues[base + length - 1] = value;
            }
            return value;
        }
        return null;
    }

    void put(TerminalRow row, Entry entry) {
        final int bucket = bucketOf(row);
        final int base = bucket * BUCKET_SIZE;
        final int length = mLengths[bucket];
        for (int i = length - 1; i >= 0; i--) {
            final int slot = base + i;
            if (mKeys[slot] != row) {
                continue;
            }
            final Entry previous = mValues[slot];
            if (i != length - 1) {
                final int moved = length - 1 - i;
                System.arraycopy(mKeys, slot + 1, mKeys, slot, moved);
                System.arraycopy(mValues, slot + 1, mValues, slot, moved);
                mKeys[base + length - 1] = row;
            }
            mValues[base + length - 1] = entry;
            if (previous != entry) {
                recycle(previous);
            }
            return;
        }
        if (length < BUCKET_SIZE) {
            mKeys[base + length] = row;
            mValues[base + length] = entry;
            mLengths[bucket] = (byte) (length + 1);
            mSize++;
            return;
        }
        // Full bucket: evict the least-recently-used entry and append the new one.
        final int last = BUCKET_SIZE - 1;
        final Entry evicted = mValues[base + last];
        System.arraycopy(mKeys, base + 1, mKeys, base, last);
        System.arraycopy(mValues, base + 1, mValues, base, last);
        mKeys[base + last] = row;
        mValues[base + last] = entry;
        recycle(evicted);
        mEvictions++;
    }

    void remove(TerminalRow row) {
        final int bucket = bucketOf(row);
        final int base = bucket * BUCKET_SIZE;
        final int length = mLengths[bucket];
        for (int i = length - 1; i >= 0; i--) {
            final int slot = base + i;
            if (mKeys[slot] != row) {
                continue;
            }
            final int moved = length - 1 - i;
            if (moved > 0) {
                System.arraycopy(mKeys, slot + 1, mKeys, slot, moved);
                System.arraycopy(mValues, slot + 1, mValues, slot, moved);
            }
            mKeys[base + length - 1] = null;
            final Entry removed = mValues[base + length - 1];
            mValues[base + length - 1] = null;
            mLengths[bucket] = (byte) (length - 1);
            mSize--;
            mEvictions++;
            recycle(removed);
            return;
        }
    }

    void onHit() {
        mHits++;
    }

    void onMiss() {
        mMisses++;
    }

    /**
     * Drop entries for dirty screen rows that a full frame does not draw.
     *
     * <p>The view calls {@link TerminalRenderSource#clearRowDirty(int)} wholesale after a
     * full-clip frame. Screen rows below the viewport can be dirty while the user is scrolled
     * into history; they are not drawn, so dropping their cache entries keeps the table from
     * retaining known-stale pictures. The row content version is the final correctness check for
     * dirty rows that moved into the transcript before the clear.</p>
     */
    void removeDirtyOffscreen(TerminalRenderSource source, int topRow, int endRow) {
        final int rows = source.getRows();
        // At the live bottom (the common case) every screen row is in the frame.
        if (topRow <= 0 && endRow >= rows) {
            return;
        }
        for (int row = 0; row < rows; row++) {
            if ((row < topRow || row >= endRow) && source.isRowDirty(row)) {
                remove(source.getLineOrBlank(row));
            }
        }
    }

    /** Drop every entry and force the next frame to reinitialise the frame-wide inputs. */
    void clear() {
        Arrays.fill(mKeys, null);
        Arrays.fill(mValues, null);
        Arrays.fill(mLengths, (byte) 0);
        Arrays.fill(mFreeEntries, null);
        mFreeCount = 0;
        mSize = 0;
        mInitialized = false;
    }

    /**
     * Drop entries when a frame-wide input changes. Row content itself is invalidated by the
     * buffer's dirty bits, and selection is validated per row by {@link #matches}, not here.
     */
    void prepare(int columns, int rows, boolean reverseVideo, long paletteHash) {
        if (!mInitialized) {
            mInitialized = true;
            mColumns = columns;
            mRows = rows;
            mReverseVideo = reverseVideo;
            mPaletteHash = paletteHash;
            return;
        }
        if (columns == mColumns
                && rows == mRows
                && reverseVideo == mReverseVideo
                && paletteHash == mPaletteHash) {
            return;
        }
        Arrays.fill(mKeys, null);
        Arrays.fill(mValues, null);
        Arrays.fill(mLengths, (byte) 0);
        mSize = 0;
        mColumns = columns;
        mRows = rows;
        mReverseVideo = reverseVideo;
        mPaletteHash = paletteHash;
    }

    void beginRecordBudget(int dirtyVisible) {
        mRecordBudget.begin(dirtyVisible);
    }

    boolean shouldRecordRow(boolean rowDirty) {
        return mRecordBudget.shouldRecord(rowDirty);
    }

    void onRowRecorded(boolean rowDirty) {
        mRecordBudget.recorded(rowDirty);
    }

    /** Manual diagnostics only; not part of the rendering path. */
    String debugStats() {
        return "hits=" + mHits
                + " misses=" + mMisses
                + " records=" + mRecords
                + " evictions=" + mEvictions
                + " size=" + mSize;
    }

    /** Whether a cached picture still describes this row's current inputs. */
    boolean matches(Entry cached, TerminalRow lineObject, int columns, int cursorX,
                    int cursorStyle, int selectionX1, int selectionX2) {
        final boolean pictureMatches = cached.picture != null
                && cached.version == lineObject.getContentVersion()
                && cached.columns == columns;
        // The cursor style only affects the row that actually owns the cursor. A style change
        // (DECSCUSR or focus switching to the hollow block) must not invalidate every cached row
        // whose cursorX is -1 and whose picture has no cursor in it.
        final boolean cursorMatches = cached.cursorX == cursorX
                && (cursorX < 0 || cached.cursorStyle == cursorStyle);
        final boolean selectionMatches = cached.selectionX1 == selectionX1
                && cached.selectionX2 == selectionX2;
        return pictureMatches && cursorMatches && selectionMatches;
    }

    /** Draw a row picture recorded in row-local coordinates. */
    void draw(Canvas canvas, Entry cached, float rowTop, float lineSpacing) {
        canvas.save();
        // record() shifts the row down by one line so the picture's clip can start at y=0 and
        // still leave a full line of vertical overhang above the row. Undo that shift.
        canvas.translate(0f, rowTop - lineSpacing);
        canvas.drawPicture(cached.picture);
        canvas.restore();
    }

    /**
     * Draw a picture after the caller installed its vertical translation. A contiguous run of
     * cached rows shares one canvas save/restore and advances the translation by the row pitch,
     * removing two canvas state calls per cached row compared with {@link #draw}.
     */
    void drawTranslated(Canvas canvas, Entry cached) {
        canvas.drawPicture(cached.picture);
    }

    /**
     * Record one row into a local-coordinate display list.
     *
     * <p>The picture is drawn in a coordinate system shifted down by one line: the row itself
     * starts at y = lineSpacing, so the picture clip [0, 3 * lineSpacing] leaves a full line of
     * vertical overhang above and below the row. {@link #draw} removes the shift. That keeps the
     * existing block/box-drawing overhang while making the picture independent of the view's
     * scroll position.</p>
     */
    void record(Entry cached, TerminalRenderSource source, TerminalRow lineObject, int columns,
                int cursorX, int selx1, int selx2, int cursorShape, boolean reverseVideo,
                int[] palette, int rawBgColor, float lineSpacing, float fontWidth,
                RowRenderer renderer) {
        final float gridRight = columns * fontWidth;
        final int width = Math.max(1, (int) Math.ceil(gridRight));
        final int height = Math.max(1, (int) Math.ceil(3f * lineSpacing));
        mRecords++;
        if (cached.picture == null) {
            cached.picture = new Picture();
        }
        final Canvas pictureCanvas = cached.picture.beginRecording(width, height);
        try {
            // Clip in picture coordinates first: translating before the clip would shift the
            // clip down with the row and leave no overhang above it.
            pictureCanvas.clipRect(0f, 0f, gridRight, 3f * lineSpacing);
            pictureCanvas.translate(0f, lineSpacing);
            renderer.render(pictureCanvas, source, lineObject, columns, cursorX, selx1, selx2,
                    cursorShape, reverseVideo, palette, rawBgColor, lineSpacing, true);
        } finally {
            cached.picture.endRecording();
            cached.columns = columns;
            cached.cursorX = cursorX;
            cached.cursorStyle = cursorShape;
            cached.selectionX1 = selx1;
            cached.selectionX2 = selx2;
            cached.version = lineObject.getContentVersion();
        }
    }
    RowPictureCache() {}
}
