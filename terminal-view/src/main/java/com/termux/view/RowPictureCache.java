package com.termux.view;

import android.graphics.Canvas;
import android.graphics.Picture;

import com.termux.terminal.TerminalRenderSource;
import com.termux.terminal.TerminalRow;

import java.util.Arrays;

/**
 * Bounded live-view cache of one display list per unchanged terminal row.
 *
 * <p>The key is {@link TerminalRow#getContentGeneration()}, a stable identity of the row's
 * content rather than its viewport slot: when a Ghostty snapshot row shifts to another screen
 * row during scrolling, the new {@link TerminalRow} carries the same generation, so its
 * recorded picture is reused instead of re-recorded. Local Java rows fall back to a unique
 * negative key per row object and mutation count. {@link #matches} checks the recorded
 * generation and row-local inputs, so an entry only ever describes the content it was recorded
 * from — including when a dirty bit marks a neighbouring row solely for repaint after another
 * row's glyph overflow. The table is a fixed array of small LRU
 * buckets (the same layout as Ghostty's {@code CacheTable} and the renderer's visual-run cache),
 * so a frame's row lookups avoid {@link java.util.LinkedHashMap} node unlink/relink work and the
 * cache never grows with the transcript.</p>
 *
 * <p>Frame-wide inputs (grid width, reverse video and base palette hash) that change the
 * rendered pixels are tracked here. Selection bounds, cursor style and the OSC 12 cursor-colour
 * override are not frame-wide: each record stores the row-local inputs it was recorded with,
 * and {@link #matches} compares them per row. A selection drag, DECSCUSR/focus change or
 * cursor-colour change therefore re-records only the row whose own inputs changed instead of
 * wiping every clean row picture. Viewport height is not a cache input either: a row picture
 * is row-local and replays at any row count. {@code dirtyRect} and {@code pixelsValid} stay
 * inputs to the renderer: they decide whether a row may be read, not what the cached picture
 * contains.</p>
 *
 * <p>Backgrounds and glyphs are recorded into two separate display lists. A single combined
 * picture cannot be replayed in a frame whose layer order is "all backgrounds, then all
 * glyphs": replaying the row's background together with its text would let the background of
 * row {@code r+1} cover the shaped-glyph overflow of row {@code r} painted earlier in the text
 * pass. The background picture is replayed in the background pass and the text picture in the
 * text pass, so both keep the same row-local geometry and vertical overflow envelope.</p>
 */
final class RowPictureCache {

    private static final int BUCKET_COUNT = 32;
    private static final int BUCKET_SIZE = 8;
    private static final int BUCKET_MASK = BUCKET_COUNT - 1;
    private static final int SLOT_COUNT = BUCKET_COUNT * BUCKET_SIZE;

    /** One cached row picture pair plus the per-row state that is not part of the row's cells. */
    static final class Entry {
        Picture backgroundPicture;
        Picture textPicture;
        int columns;
        int cursorX;
        int cursorStyle;
        int cursorOverrideColor;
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

    /** Paints one row layer into a picture; owned by the renderer, invoked by the cache. */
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

    private final long[] mKeys = new long[SLOT_COUNT];
    private final Entry[] mValues = new Entry[SLOT_COUNT];
    private final byte[] mLengths = new byte[BUCKET_COUNT];
    /**
     * Small bounded pool of evicted records. A record keeps its recorded {@link Picture}s; the
     * next miss re-records them instead of allocating another Entry and native display lists.
     * The pool is capped so clearing / palette changes still release most memory.
     */
    private static final int FREE_ENTRY_LIMIT = 16;
    private final Entry[] mFreeEntries = new Entry[FREE_ENTRY_LIMIT];
    private int mFreeCount;

    private static int bucketOf(long key) {
        long hash = key * 0x9E3779B97F4A7C15L;
        hash ^= hash >>> 32;
        return (int) hash & BUCKET_MASK;
    }

    /**
     * Composite key: content identity plus the row-local inputs the picture bakes in. Equal
     * content on two rows is now common because snapshot generations are content-addressed, and
     * a cursor/selection row must not displace an otherwise identical blank row's picture.
     * Cursor style and colour are normalized away when the row has no cursor, matching
     * {@link #matches}.
     */
    static long keyFor(TerminalRow row, int columns, int cursorX, int cursorStyle,
                       int cursorOverrideColor, int selectionX1, int selectionX2) {
        long hash = row.getContentGeneration();
        hash = mixKey(hash, columns);
        hash = mixKey(hash, cursorX);
        final boolean cursorRow = cursorX >= 0;
        hash = mixKey(hash, cursorRow ? cursorStyle : 0);
        hash = mixKey(hash, cursorRow ? cursorOverrideColor : 0);
        hash = mixKey(hash, selectionX1);
        hash = mixKey(hash, selectionX2);
        return hash;
    }

    private static long mixKey(long hash, long value) {
        return hash ^ (value + 0x9E3779B97F4A7C15L + (hash << 6) + (hash >>> 2));
    }

    private boolean mInitialized;
    private int mColumns;
    private boolean mReverseVideo;
    private long mPaletteHash;
    private final RecordBudget mRecordBudget = new RecordBudget();

    Entry get(long key) {
        final int bucket = bucketOf(key);
        final int base = bucket * BUCKET_SIZE;
        final int length = mLengths[bucket];
        for (int i = length - 1; i >= 0; i--) {
            final int slot = base + i;
            if (mKeys[slot] != key) {
                continue;
            }
            final Entry value = mValues[slot];
            if (i != length - 1) {
                // Move the accessed entry to the newest slot; older entries shift down.
                final int moved = length - 1 - i;
                System.arraycopy(mKeys, slot + 1, mKeys, slot, moved);
                System.arraycopy(mValues, slot + 1, mValues, slot, moved);
                mKeys[base + length - 1] = key;
                mValues[base + length - 1] = value;
            }
            return value;
        }
        return null;
    }

    void put(long key, Entry entry) {
        final int bucket = bucketOf(key);
        final int base = bucket * BUCKET_SIZE;
        final int length = mLengths[bucket];
        for (int i = length - 1; i >= 0; i--) {
            final int slot = base + i;
            if (mKeys[slot] != key) {
                continue;
            }
            final Entry previous = mValues[slot];
            if (i != length - 1) {
                final int moved = length - 1 - i;
                System.arraycopy(mKeys, slot + 1, mKeys, slot, moved);
                System.arraycopy(mValues, slot + 1, mValues, slot, moved);
                mKeys[base + length - 1] = key;
            }
            mValues[base + length - 1] = entry;
            if (previous != entry) {
                recycle(previous);
            }
            return;
        }
        if (length < BUCKET_SIZE) {
            mKeys[base + length] = key;
            mValues[base + length] = entry;
            mLengths[bucket] = (byte) (length + 1);
            return;
        }
        // Full bucket: evict the least-recently-used entry and append the new one.
        final int last = BUCKET_SIZE - 1;
        final Entry evicted = mValues[base];
        System.arraycopy(mKeys, base + 1, mKeys, base, last);
        System.arraycopy(mValues, base + 1, mValues, base, last);
        mKeys[base + last] = key;
        mValues[base + last] = entry;
        recycle(evicted);
    }

    /**
     * Drop a record that was filled but must not stay cached: it is removed from the table when
     * present and recycled. Used when a row with a still-unpromoted emoji batch was recorded.
     */
    void remove(long key, Entry entry) {
        final int bucket = bucketOf(key);
        final int base = bucket * BUCKET_SIZE;
        final int length = mLengths[bucket];
        for (int i = length - 1; i >= 0; i--) {
            final int slot = base + i;
            if (mKeys[slot] != key || mValues[slot] != entry) {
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

    /** Drop every entry and force the next frame to reinitialise the frame-wide inputs. */
    void clear() {
        Arrays.fill(mKeys, 0L);
        Arrays.fill(mValues, null);
        Arrays.fill(mLengths, (byte) 0);
        Arrays.fill(mFreeEntries, null);
        mFreeCount = 0;
        mInitialized = false;
    }

    /**
     * Drop entries when a frame-wide input changes. Row content itself is invalidated by the
     * buffer's dirty bits, and selection is validated per row by {@link #matches}, not here.
     */
    void prepare(int columns, boolean reverseVideo, long paletteHash) {
        if (!mInitialized) {
            mInitialized = true;
            mColumns = columns;
            mReverseVideo = reverseVideo;
            mPaletteHash = paletteHash;
            return;
        }
        if (columns == mColumns
                && reverseVideo == mReverseVideo
                && paletteHash == mPaletteHash) {
            return;
        }
        Arrays.fill(mKeys, 0L);
        Arrays.fill(mValues, null);
        Arrays.fill(mLengths, (byte) 0);
        mColumns = columns;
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

    /** Whether a cached picture pair still describes this row's current inputs. */
    boolean matches(Entry cached, TerminalRow lineObject, int columns, int cursorX,
                    int cursorStyle, int selectionX1, int selectionX2,
                    int cursorOverrideColor) {
        final boolean pictureMatches = cached.backgroundPicture != null
                && cached.textPicture != null
                && cached.version == lineObject.getContentGeneration()
                && cached.columns == columns;
        // Cursor-only inputs affect the row that actually owns the cursor. A style change
        // (DECSCUSR or focus switching to the hollow block) or an OSC 12 colour change must not
        // invalidate every cached row whose cursorX is -1 and whose picture has no cursor in it.
        final boolean cursorMatches = cached.cursorX == cursorX
                && (cursorX < 0
                    || (cached.cursorStyle == cursorStyle
                        && cached.cursorOverrideColor == cursorOverrideColor));
        final boolean selectionMatches = cached.selectionX1 == selectionX1
                && cached.selectionX2 == selectionX2;
        return pictureMatches && cursorMatches && selectionMatches;
    }

    /** Draw the background half of a cached row at {@code rowTop}. */
    void drawBackground(Canvas canvas, Entry cached, float rowTop, float overflowTop) {
        drawPicture(canvas, cached.backgroundPicture, rowTop, overflowTop);
    }

    /** Draw the text half of a cached row at {@code rowTop}. */
    void drawText(Canvas canvas, Entry cached, float rowTop, float overflowTop) {
        drawPicture(canvas, cached.textPicture, rowTop, overflowTop);
    }

    private static void drawPicture(Canvas canvas, Picture picture, float rowTop,
                                    float overflowTop) {
        if (picture == null) {
            return;
        }
        canvas.save();
        // record() shifts the row down by overflowTop so the picture's clip can start at y=0
        // and still leave the same overflow above the row. Undo that shift.
        canvas.translate(0f, rowTop - overflowTop);
        canvas.drawPicture(picture);
        canvas.restore();
    }

    /**
     * Record one row into two local-coordinate display lists.
     *
     * <p>The pictures are drawn in a coordinate system shifted down by {@code overflowTop}: the
     * row itself starts at {@code y = overflowTop}, so the picture clip
     * {@code [0, overflowTop + lineSpacing + overflowBottom]} leaves the shared vertical
     * overflow envelope above and below the row. The {@code drawText == false} recording paints
     * cell backgrounds/selection/mismatch fills only; the {@code drawText == true} recording
     * paints cursor and glyphs with the renderer's background pass switched off.</p>
     */
    void record(Entry cached, TerminalRenderSource source, TerminalRow lineObject, int columns,
                int cursorX, int selx1, int selx2, int cursorShape, int cursorOverrideColor,
                boolean reverseVideo, int[] palette, int rawBgColor, float lineSpacing,
                float fontWidth, float overflowTop, float overflowBottom,
                RowRenderer renderer) {
        if (cached.backgroundPicture == null) {
            cached.backgroundPicture = new Picture();
        }
        recordPicture(cached.backgroundPicture, false, source, lineObject, columns, cursorX,
            selx1, selx2, cursorShape, reverseVideo, palette, rawBgColor, lineSpacing,
            fontWidth, overflowTop, overflowBottom, renderer);
        if (cached.textPicture == null) {
            cached.textPicture = new Picture();
        }
        recordPicture(cached.textPicture, true, source, lineObject, columns, cursorX,
            selx1, selx2, cursorShape, reverseVideo, palette, rawBgColor, lineSpacing,
            fontWidth, overflowTop, overflowBottom, renderer);
        cached.columns = columns;
        cached.cursorX = cursorX;
        cached.cursorStyle = cursorShape;
        cached.cursorOverrideColor = cursorOverrideColor;
        cached.selectionX1 = selx1;
        cached.selectionX2 = selx2;
        cached.version = lineObject.getContentGeneration();
    }

    private static void recordPicture(Picture picture, boolean drawText,
                                      TerminalRenderSource source, TerminalRow lineObject,
                                      int columns, int cursorX, int selx1, int selx2,
                                      int cursorShape, boolean reverseVideo, int[] palette,
                                      int rawBgColor, float lineSpacing, float fontWidth,
                                      float overflowTop, float overflowBottom,
                                      RowRenderer renderer) {
        final float gridRight = columns * fontWidth;
        final float clipBottom = overflowTop + lineSpacing + overflowBottom;
        final int width = Math.max(1, (int) Math.ceil(gridRight));
        final int height = Math.max(1, (int) Math.ceil(clipBottom));
        final Canvas pictureCanvas = picture.beginRecording(width, height);
        try {
            // Clip in picture coordinates first: translating before the clip would shift the
            // clip down with the row and leave no overhang above it.
            pictureCanvas.clipRect(0f, 0f, gridRight, clipBottom);
            pictureCanvas.translate(0f, overflowTop);
            renderer.render(pictureCanvas, source, lineObject, columns, cursorX, selx1, selx2,
                    cursorShape, reverseVideo, palette, rawBgColor, lineSpacing, drawText);
        } finally {
            picture.endRecording();
        }
    }
    RowPictureCache() {}
}
