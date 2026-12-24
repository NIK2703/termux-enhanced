package com.termux.view;

import com.termux.terminal.TerminalConstants;

import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.os.Build;
import android.util.SparseArray;

import androidx.annotation.Nullable;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

import com.termux.terminal.EmojiWidth;
import com.termux.terminal.EmojiWidthData;
import com.termux.terminal.ScreenSnapshot;
import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalRenderSource;
import com.termux.terminal.TerminalRow;
import com.termux.terminal.TextStyle;
import com.termux.terminal.WcWidth;
import com.termux.view.graphics.Minifont;
import com.termux.view.graphics.MinifontGeometry;

/**
 * Renderer of a {@link TerminalEmulator} into a {@link Canvas}.
 * <p/>
 * Saves font metrics, so needs to be recreated each time the typeface or font size changes.
 */
public final class TerminalRenderer {

    /**
     * Final raster size in whole pixels. The app hands the dp preference to the dp constructor,
     * which converts it with {@link #pxFromDp} exactly once; every layer above the renderer
     * passes dp.
     */
    final int mTextSizePx;
    /** The dp size this renderer was built from, or {@code 0} for the legacy px constructors. */
    final int mTextSizeDp;
    /** Display density paired with {@link #mTextSizeDp}, or {@code 0} for legacy px renderers. */
    final float mDensity;
    /**
     * Dual-unit copy of the full-screen metrics. A legacy pixel renderer has no dp provenance,
     * so its {@code textSizeDp} and {@code density} are {@code 0}; an explicit-grid renderer has
     * no font-preference metrics at all and keeps this {@code null}.
     */
    private final TerminalMetrics mMetrics;
    final Typeface mTypeface;
    private final Paint mTextPaint;

    /** The width of a single mono spaced character obtained by {@link Paint#measureText(String)} on a single 'X'. */
    final float mFontWidth;
    /**
     * Natural advance rounded to whole pixels. Braille dots use this for their glyph box in
     * both the natural and the stretched pass; the visual cell width would stretch them.
     */
    private final int mNaturalFontWidthPx;
    /** The {@link Paint#getFontSpacing()}. See http://www.fampennings.nl/maarten/android/08numgrid/font.png */
    final int mFontLineSpacing;
    /** The {@link #mFontLineSpacing} + the font ascent. */
    final int mFontLineSpacingAndAscent;

    /**
     * Floating-point copies of the vertical metrics used by the drawing path.
     *
     * <p>A font-derived renderer initialises these from the integer fields above, so its geometry is
     * unchanged. A renderer created for an explicit grid uses the exact values it was given:
     * rounding the row pitch back to whole pixels would shift every row below the first.</p>
     */
    private final float mRenderLineSpacing;
    private final float mRenderAscent;
    private final float mRenderLineSpacingAndAscent;
    /** Renderer-constant decoration geometry shared by natural, visual and minifont text. */
    private final float mTextDecorationThickness;
    private final float mTextDecorationUnderlineGap;
    private final float mTextDecorationStrikeOffset;

    /**
     * Cache of {@link Paint#measureText} results per code point. BMP (0..0xFFFF) measurements
     * live in lazily allocated 256-code-point blocks; supplementary planes (rare) stay in
     * {@link #supplementaryMeasures}. This avoids calling the native Skia/FreeType measureText on
     * every non-ASCII character on every frame — previously the single hottest call in the
     * renderer. A value of 0.0f in a BMP block means "not yet measured" except for code point 0.
     *
     * B3: the block table is shared across {@link TerminalRenderer} instances via the static
     * {@link #BMP_MEASURES_CACHE}, keyed by (typeface, textSize). A new renderer is created on
     * every pinch-zoom step and per ViewPager page, so without sharing each one would allocate
     * fresh measurement storage and re-run the native measurements. The metrics depend only on
     * the typeface and text size (anti-alias is always on), so the table is safe to reuse across
     * instances. Preview renderers leave this null: their fractional paint size must not populate
     * the full-size table, so they measure ASCII locally and keep the remaining code points in
     * {@link #supplementaryMeasures}.
     */
    private static final int BMP_BLOCK_SHIFT = 8;
    private static final int BMP_BLOCK_SIZE = 1 << BMP_BLOCK_SHIFT;
    private static final int BMP_BLOCK_MASK = BMP_BLOCK_SIZE - 1;
    private static final int BMP_BLOCK_COUNT =
        (TerminalConstants.Unicode.BMP_LIMIT + BMP_BLOCK_SIZE - 1) >> BMP_BLOCK_SHIFT;

    /**
     * Block-lazy BMP measurement table. A full {@code float[0x10000]} costs 256 KiB per cached
     * font size even though real terminal text touches ASCII and only a few BMP blocks. Block 0
     * is allocated eagerly for pre-measured ASCII; every other block is allocated on first
     * measurement of a code point inside it.
     */
    private static final class BmpMeasures {
        private final float[][] mBlocks = new float[BMP_BLOCK_COUNT][];

        BmpMeasures() {
            mBlocks[0] = new float[BMP_BLOCK_SIZE];
        }

        float[] asciiBlock() {
            return mBlocks[0];
        }

        float[] blockFor(int codePoint) {
            final int blockIndex = codePoint >> BMP_BLOCK_SHIFT;
            float[] block = mBlocks[blockIndex];
            if (block == null) {
                block = new float[BMP_BLOCK_SIZE];
                mBlocks[blockIndex] = block;
            }
            return block;
        }

        /** Keep the pre-measured ASCII block but drop every lazily measured BMP block. */
        void releaseBlocks() {
            for (int i = 1; i < BMP_BLOCK_COUNT; i++) {
                mBlocks[i] = null;
            }
        }
    }

    private BmpMeasures bmpMeasures;
    private final SparseArray<Float> supplementaryMeasures = new SparseArray<>();

    /**
     * G1: flat per-ASCII tables derived once from {@link #bmpMeasures} and {@link WcWidth#width(int)}.
     *
     * <p>The hot column loop used to resolve every cell with a {@code WcWidth.width()} call — a read
     * from a static 64 KB {@code byte[]}, i.e. a near-guaranteed L1 miss — plus a
     * {@link #measureCodePoint} call (bounds check, branch, possible lazy fill). ASCII is the
     * overwhelming majority of the cells of a real frame, and for those the answer is a constant
     * per code point, so the loop now does three reads from 128-entry arrays instead. Measured on
     * the render scan stand (48&times;80, 55 % fill): 16.6 &rarr; 9.8 µs/frame for the scan loop.</p>
     *
     * <p>The tables are a pure function of (typeface, text size), both fixed for the lifetime of
     * the renderer, so they carry no per-row state.</p>
     */
    private final float[] asciiMeasure = new float[TerminalConstants.Unicode.ASCII_LIMIT];
    private final byte[] asciiWc = new byte[TerminalConstants.Unicode.ASCII_LIMIT];
    private final boolean[] asciiMismatch = new boolean[TerminalConstants.Unicode.ASCII_LIMIT];

    /**
     * G5: the font-width mismatch tolerance ({@code 0.01 * mFontWidth}) and the expected width of a
     * double-width cell, hoisted out of the per-cell loop.
     */
    private final float mFontWidthTolerance;
    private final float mFontWidth2;
    /**
     * True when the grid pitch was supplied by the caller instead of being derived from the paint.
     *
     * <p>Such a renderer can be used at any window size or scale. The paint is calibrated so one
     * 'X' advance equals one cell, but hinting, ligatures and shaping can still make the advance
     * that {@code drawTextRun()} actually uses differ from the measured cell pitch. Each run is
     * therefore fitted back to the cells it owns; see {@link #drawRunText}.</p>
     */
    private final boolean mCellFitted;

    /** B3: per-(typeface,textSize) cache of the BMP measure blocks, bounded via LRU eviction. */
    private static final int BMP_MEASURES_CACHE_CAPACITY = 2;
    private static final LinkedHashMap<RenderKey, BmpMeasures> BMP_MEASURES_CACHE =
        new LinkedHashMap<RenderKey, BmpMeasures>(
                BMP_MEASURES_CACHE_CAPACITY, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<RenderKey, BmpMeasures> eldest) {
                return size() > BMP_MEASURES_CACHE_CAPACITY;
            }
        };

    /**
     * Drop partially filled non-ASCII BMP blocks from the static size cache under memory
     * pressure. Active renderers keep their table object and re-measure blocks lazily on the
     * next lookup.
     */
    public static void trimBmpMeasuresCache() {
        synchronized (BMP_MEASURES_CACHE) {
            for (BmpMeasures measures : BMP_MEASURES_CACHE.values()) {
                measures.releaseBlocks();
            }
        }
    }

    /**
     * Drop process-wide glyph caches — shaped visual runs, emoji fragments and local-graphic
     * masks — under full memory pressure. Only for {@code TRIM_MEMORY_COMPLETE}: the next
     * foreground frames re-shape cold runs and rebuild masks lazily.
     */
    public static void trimSharedShapedCaches() {
        VisualShapedGlyphCache.trimSharedCache();
        EmojiBatchShapedCache.trimSharedCache();
        Minifont.trimSharedCache();
    }

    /** B3 cache key — identity of the typeface plus the font size (both determine glyph metrics). */
    private static final class RenderKey {
        final Typeface typeface;
        final int textSize;
        RenderKey(Typeface typeface, int textSize) {
            this.typeface = typeface;
            this.textSize = textSize;
        }
        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof RenderKey)) {
                return false;
            }
            RenderKey r = (RenderKey) o;
            return textSize == r.textSize && typeface == r.typeface;
        }
        @Override
        public int hashCode() {
            return 31 * textSize + (typeface == null ? 0 : System.identityHashCode(typeface));
        }
    }

    /**
     * The three full-screen measurements every renderer needs before it can lay out a grid.
     *
     * <p>Callers that only need geometry do not need a renderer, a 64K measurement table or a
     * 128-entry ASCII pass. Keeping the measurements in an immutable value lets them reuse the
     * result across cards and frames.</p>
     */
    static final class Metrics {
        final float fontWidth;
        final int lineSpacing;
        final int lineSpacingAndAscent;

        Metrics(float fontWidth, int lineSpacing, int lineSpacingAndAscent) {
            this.fontWidth = fontWidth;
            this.lineSpacing = lineSpacing;
            this.lineSpacingAndAscent = lineSpacingAndAscent;
        }

        int ascent() {
            return lineSpacingAndAscent - lineSpacing;
        }
    }

    /** B3/B5: per-(typeface,textSize) cache of the three full-screen metrics, bounded by LRU. */
    private static final LinkedHashMap<RenderKey, Metrics> METRICS_CACHE =
        new LinkedHashMap<RenderKey, Metrics>(4, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<RenderKey, Metrics> eldest) {
                return size() > 4;
            }
        };

    /**
     * Return the measurements for a full-screen font without constructing a renderer.
     *
     * <p>This is the same measurement path as the constructor below. The cache is process-wide,
     * so the small map lookup and measurement pass are synchronized; callers still run on their
     * own threads without blocking any guest dispatch.</p>
     */
    static Metrics metrics(int textSize, Typeface typeface) {
        final RenderKey key = new RenderKey(typeface, textSize);
        synchronized (METRICS_CACHE) {
            final Metrics cached = METRICS_CACHE.get(key);
            if (cached != null) {
                return cached;
            }
        }

        final Paint paint = new Paint();
        paint.setTypeface(typeface);
        paint.setAntiAlias(true);
        paint.setTextSize(textSize);
        final Metrics measured = measureMetrics(paint);

        synchronized (METRICS_CACHE) {
            final Metrics cached = METRICS_CACHE.get(key);
            if (cached != null) {
                return cached;
            }
            METRICS_CACHE.put(key, measured);
        }
        return measured;
    }

    /** The single definition of the font-derived metrics used by every renderer size. */
    private static Metrics measureMetrics(Paint paint) {
        final int lineSpacing = (int) Math.ceil(paint.getFontSpacing());
        final int ascent = (int) Math.ceil(paint.ascent());
        return new Metrics(paint.measureText("X"), lineSpacing, lineSpacing + ascent);
    }

    /**
     * Reusable per-frame run list. The renderer splits each row into "runs" of equal style; instead
     * of drawing every run immediately (which issues a separate background {@link Paint#drawRect}
     * per run), runs are collected into this interleaved array once per row and drawn in two passes: all
     * background rectangles, then all text. This avoids per-run allocation and collapses adjacent
     * same-color backgrounds into a single {@link Paint#drawRect} call.
     */
    /**
     * B2: one interleaved {@code int[]} holds every run's metadata with {@link #RUN_STRIDE}
     * integers per run. The previous representation used 19 parallel arrays; a run copy was 19
     * assignments and every consumer touched 19 cache lines per run. Here a run copy is one
     * {@link System#arraycopy}, and the fields a pass reads for one run sit in one or two cache
     * lines. Floats and longs are stored as raw bits; booleans as 0/1.
     *
     * <p>The same array layout is used by the builder, the natural draw passes, the visual
     * background pass and {@link VisualRunCacheEntry}. B5 can therefore lend the builder this one
     * array for a cache miss and swap it back, with no per-row copy at all.</p>
     */
    static final int RUN_START_COLUMN = 0;
    static final int RUN_WIDTH_COLUMNS = 1;
    /**
     * Number of columns occupied by the characters actually handed to {@code drawTextRun()}.
     *
     * <p>This is normally the run width, but F0 trims trailing blanks from the run's character
     * range. The glyphs that remain still occupy only their own cells, so cell fitting must use
     * this narrower span instead of stretching the visible text across the trimmed blanks.</p>
     */
    static final int RUN_TEXT_COLUMNS = 2;
    static final int RUN_START_CHAR = 3;
    static final int RUN_CHAR_COUNT = 4;
    static final int RUN_MEASURED_WIDTH = 5;
    static final int RUN_STYLE_LOW = 6;
    static final int RUN_STYLE_HIGH = 7;
    /** Decoded effect bits for the run, shared by resolve, merge and draw. */
    static final int RUN_EFFECT = 8;
    static final int RUN_CURSOR_COLOR = 9;
    static final int RUN_CURSOR_STYLE = 10;
    static final int RUN_REVERSE_VIDEO = 11;
    static final int RUN_FONT_WIDTH_MISMATCH = 12;
    /**
     * True when the run holds one complete emoji grapheme cluster. Such a run is
     * kept isolated and fitted to its exact cell slot: emoji fallback glyphs
     * routinely advance a fraction of a pixel past two cells, and merging them
     * with adjacent text makes that error accumulate across the row.
     */
    static final int RUN_EMOJI_CLUSTER = 13;
    /**
     * H1: true when every code point of the run is a block-element "area fill" (U+2580..U+259F,
     * i.e. {@code ▀▄█▌▐░▒▓} and the quadrant / eighth variants). Such a glyph does not read as
     * text — it paints a solid (or dithered) area and is visually a background — so it must
     * honour the configured background transparency exactly like pass A's rectangles do.
     */
    static final int RUN_BLOCK_FILL = 14;
    /**
     * P2b: true when every visible code point of the run is printable ASCII. Such a run can use
     * {@link Canvas#drawText} instead of {@link Canvas#drawTextRun}; for ASCII there is no bidi
     * context, no cluster shaping and no fallback run that the run API would add.
     */
    static final int RUN_ASCII_ONLY = 15;
    /**
     * True when every code point of the run is drawn procedurally by
     * {@link com.termux.view.graphics.Minifont}. Such a run must not be scaled by the font-width
     * mismatch path and must not be merged with normal text.
     */
    static final int RUN_MINIFONT = 16;
    /**
     * Non-zero when every character of this minifont run is the same shade or full-block code
     * point. 0 means the run needs the generic per-glyph path. Kept as a run property so
     * drawMinifontRun() never has to rescan the run's text on every frame.
     */
    static final int RUN_MINIFONT_UNIFORM = 17;
    /** Resolved ARGB foreground/background color of each run, computed once per row (see render). */
    static final int RUN_FORE_COLOR = 18;
    static final int RUN_BACK_COLOR = 19;
    /** Resolved ARGB underline colour (SGR 58), or 0 when the underline uses the foreground. */
    static final int RUN_UNDERLINE_COLOR = 20;
    /**
     * How this run paints its cell background: {@link #RUN_BG_NONE} leaves the base fill
     * showing (default cells), while {@link #RUN_BG_TRANSLUCENT} paints the resolved colour
     * with the configured background alpha. Painted cell backgrounds — selection, inverse and
     * explicit SGR backgrounds — always share that alpha.
     */
    static final int RUN_BACKGROUND_MODE = 21;
    /**
     * True when every visible cell of the run is an atomic one-column cluster. Such a run can be
     * drawn with one shaped call and visual letter spacing; a row-level flag would force the
     * cluster walk for every ASCII run merely because one other run on the row holds a wide or
     * emoji cluster. Ghostty shapes per run, not per row, so this stays a run property.
     */
    static final int RUN_ALL_SINGLE_COLUMN = 22;
    /** Emoji cluster already classified as an isolated visual batchable fragment. */
    static final int RUN_EMOJI_BATCHABLE = 23;
    static final int RUN_BG_NONE = 0;
    static final int RUN_BG_TRANSLUCENT = 1;
    static final int RUN_STRIDE = 24;

    private int[] mRunData;
    /**
     * True while the current frame is drawn into the view's stretched grid. Local graphics are
     * kept out of the scaled text pass and out of the cached row pictures; each row records their
     * columns, code points and resolved colours, and paints them afterwards in visual cell
     * coordinates. That keeps their integer masks crisp without rescanning the source rows.
     */
    private boolean mVisualGrid;
    private int mRunCount;
    /**
     * B3: true when the current row's run list contains at least one vector-text run. Computed
     * while the runs are built, so the frame no longer has to scan every stored run to find the
     * last row that still paints text after its minifont pass.
     */
    private boolean mRunHasVectorText;
    /**
     * B4: index of the first run covered by the cursor, or -1. A cursor is one cell (or one wide
     * cluster), so its runs are contiguous and merge into the first one when their paint state
     * matches. Keeping the index lets the background pass draw the cursor without scanning the
     * whole row.
     */
    private int mRunCursorIndex = -1;
    /** Number of runs covered by the cursor; >1 only if a style boundary splits the cursor. */
    private int mRunCursorCount;

    /**
     * Per-frame row references for the stretched-grid two-pass renderer.
     *
     * <p>The background pre-pass owns the finished run list in a cache entry. The text pass only
     * needs that entry and the row's text, so it stores references instead of copying every run
     * array into a second frame-wide buffer. Entries are cleared for every row at frame start; a
     * null entry means the row was skipped by a partial repaint.</p>
     */
    private VisualRunCacheEntry[] mVisualRowEntries = new VisualRunCacheEntry[0];
    private TerminalRow[] mVisualRowLines = new TerminalRow[0];
    /** Rounded top edge of every visual row, plus one sentinel at {@code rows}. */
    private int[] mVisualRowBoundaries = new int[0];
    private int mVisualRunRows;
    /**
     * B3: last drawn row that will paint vector text, computed by the background pre-pass. Rows
     * at or below it keep the immediate text-then-minifont order; rows below it can be batched.
     */
    private int mVisualLastTextRow = -1;

    /**
     * Clean-row run-metadata cache for the stretched grid. The row-picture cache cannot be used
     * there because it bakes rounded view coordinates into the record. Run metadata is
     * coordinate-independent, so it can be replayed at any scroll offset. Entries are bounded and
     * keyed by row content generation plus the per-row inputs that affect the run list; the
     * generation is preserved across viewport shifts and changes on cell/style mutations.
     * Allocated lazily on the first stretched-grid frame so natural-grid live and preview
     * renderers never pay for it.
     */
    private VisualRunCacheTable mVisualRunCache;

    /**
     * Fixed-bucket LRU cache keyed by {@link TerminalRow#getContentGeneration()}, mirroring
     * Ghostty's {@code CacheTable} (power-of-two buckets, a small LRU list per bucket). Every
     * bucket hit rotates the entry to the newest slot in plain arrays, avoiding the linked-list
     * node unlink/relink that an access-ordered {@link LinkedHashMap} performs for every visible
     * row on every frame. The content generation is preserved when a snapshot row shifts into a
     * different viewport slot during scrolling, so a shifted row reuses its recorded run metadata
     * instead of re-recording it under the slot's new {@link TerminalRow} object. The 64 buckets
     * of 8 entries keep active screen rows comfortably below the per-bucket capacity while
     * bounding memory to 512 entries; old rows are replaced instead of growing the table. Entry
     * validity is still verified by {@link VisualRunCacheEntry#matches}.
     */
    /**
     * Composite lookup key for a visual-row cache entry.
     *
     * <p>Content identity alone is no longer unique per screen row: two identical lines share
     * the same content-addressed generation. Including the row-local render inputs keeps rows
     * that differ only in cursor or selection in separate slots instead of evicting each other
     * every frame. Cursor shape and the OSC 12 override are normalized away for rows without the
     * cursor, matching {@link VisualRunCacheEntry#matches}, so DECSCUSR or a cursor-colour change
     * re-keys only the one row that owns the cursor. {@code matches()} remains the authoritative
     * check in case two different inputs mix to the same 64-bit key.</p>
     */
    private long visualRunCacheKey(TerminalRow line, int columns, int cursorX, int cursorShape,
                                   int cursorOverrideColor, int selectionX1, int selectionX2,
                                   boolean reverseVideo, long paletteHash) {
        long hash = line.getContentGeneration();
        hash = mixVisualRunKey(hash, columns);
        hash = mixVisualRunKey(hash, cursorX);
        final boolean cursorRow = cursorX >= 0;
        hash = mixVisualRunKey(hash, cursorRow ? cursorShape : 0);
        hash = mixVisualRunKey(hash, cursorRow ? cursorOverrideColor : 0);
        hash = mixVisualRunKey(hash, selectionX1);
        hash = mixVisualRunKey(hash, selectionX2);
        hash = mixVisualRunKey(hash, reverseVideo ? 1L : 0L);
        hash = mixVisualRunKey(hash, paletteHash);
        hash = mixVisualRunKey(hash, mTextSizePx);
        hash = mixVisualRunKey(hash, Float.floatToRawIntBits(mFontWidth));
        hash = mixVisualRunKey(hash, mTypeface == null ? 0L : System.identityHashCode(mTypeface));
        hash = mixVisualRunKey(hash, mCellFitted ? 1L : 0L);
        return hash;
    }

    private static long mixVisualRunKey(long hash, long value) {
        return hash ^ (value + 0x9E3779B97F4A7C15L + (hash << 6) + (hash >>> 2));
    }

    private static final class VisualRunCacheTable {
        private static final int BUCKET_COUNT = 64;
        private static final int BUCKET_SIZE = 8;
        private static final int BUCKET_MASK = BUCKET_COUNT - 1;
        private static final int SLOT_COUNT = BUCKET_COUNT * BUCKET_SIZE;

        private final long[] mKeys = new long[SLOT_COUNT];
        private final VisualRunCacheEntry[] mValues = new VisualRunCacheEntry[SLOT_COUNT];
        private final byte[] mLengths = new byte[BUCKET_COUNT];
        /**
         * Small pool of evicted entries, reusing their already-grown run/text/minifont arrays
         * instead of allocating a fresh VisualRunCacheEntry on the next miss.
         */
        private static final int FREE_ENTRY_LIMIT = 16;
        private final VisualRunCacheEntry[] mFreeEntries =
            new VisualRunCacheEntry[FREE_ENTRY_LIMIT];
        private int mFreeCount;

        VisualRunCacheEntry createEntry() {
            if (mFreeCount > 0) {
                final VisualRunCacheEntry recycled = mFreeEntries[--mFreeCount];
                mFreeEntries[mFreeCount] = null;
                return recycled;
            }
            return new VisualRunCacheEntry();
        }

        private void recycle(VisualRunCacheEntry entry) {
            // A row processed earlier in the current visual frame is still referenced by
            // mVisualRowEntries until the text pass finishes. Reusing an evicted entry now would
            // let the next miss overwrite that row's spans and decorations; only recycle entries
            // no current frame can still read.
            if (entry != null && !entry.pinned && mFreeCount < mFreeEntries.length) {
                mFreeEntries[mFreeCount++] = entry;
            }
        }

        private static int bucketOf(long key) {
            long hash = key * 0x9E3779B97F4A7C15L;
            hash ^= hash >>> 32;
            return (int) hash & BUCKET_MASK;
        }

        VisualRunCacheEntry get(long key) {
            final int bucket = bucketOf(key);
            final int base = bucket * BUCKET_SIZE;
            final int length = mLengths[bucket];
            for (int i = length - 1; i >= 0; i--) {
                final int slot = base + i;
                if (mKeys[slot] != key) {
                    continue;
                }
                final VisualRunCacheEntry value = mValues[slot];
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

        void put(long key, VisualRunCacheEntry value) {
            final int bucket = bucketOf(key);
            final int base = bucket * BUCKET_SIZE;
            final int length = mLengths[bucket];
            for (int i = length - 1; i >= 0; i--) {
                final int slot = base + i;
                if (mKeys[slot] != key) {
                    continue;
                }
                final VisualRunCacheEntry previous = mValues[slot];
                if (i != length - 1) {
                    final int moved = length - 1 - i;
                    System.arraycopy(mKeys, slot + 1, mKeys, slot, moved);
                    System.arraycopy(mValues, slot + 1, mValues, slot, moved);
                    mKeys[base + length - 1] = key;
                }
                mValues[base + length - 1] = value;
                if (previous != value) {
                    recycle(previous);
                }
                return;
            }
            if (length < BUCKET_SIZE) {
                mKeys[base + length] = key;
                mValues[base + length] = value;
                mLengths[bucket] = (byte) (length + 1);
                return;
            }
            // Full bucket: evict the least-recently-used entry and append the new one.
            final int last = BUCKET_SIZE - 1;
            final VisualRunCacheEntry evicted = mValues[base];
            System.arraycopy(mKeys, base + 1, mKeys, base, last);
            System.arraycopy(mValues, base + 1, mValues, base, last);
            mKeys[base + last] = key;
            mValues[base + last] = value;
            recycle(evicted);
        }

        void clear() {
            Arrays.fill(mKeys, 0L);
            Arrays.fill(mValues, null);
            Arrays.fill(mLengths, (byte) 0);
            Arrays.fill(mFreeEntries, null);
            mFreeCount = 0;
        }
    }

    /**
     * Frame-scoped minifont drawing state. The visual minifont pass used to acquire the
     * per-thread {@link Minifont.DrawState} and call {@code begin()} / {@code end()} for every
     * row, even when a row held one glyph. Hoisting it to the frame removes that fixed cost while
     * keeping the per-row background/text/minifont z-order unchanged.</p>
     */
    private Minifont.DrawState mVisualMinifontDrawState;
    /**
     * Reusable natural-grid minifont state. Keeping it on the renderer avoids a ThreadLocal
     * lookup for every local-graphic run (including runs handled by the shade/full-block fast
     * paths) while remaining isolated to this renderer and its thread of use.
     */
    private Minifont.DrawState mNaturalMinifontDrawState;
    private int mVisualMinifontColor;
    private boolean mVisualMinifontAtop;
    private boolean mVisualMinifontActive;
    /** Frame-wide visual metrics are finite and positive; checked once instead of per row. */
    private boolean mVisualMinifontMetricsValid;

    /**
     * Bounded live-view cache of one display list per unchanged row. Allocated lazily the first
     * time a frame enables the natural-grid row cache, so preview renderers and unused
     * configurations never allocate its tables.
     */
    private RowPictureCache mRowCache;
    private final RowPictureCache.RowRenderer mRowPictureRenderer = this::renderRow;

    /**
     * Frame-scoped switch set by {@link #renderForTerminalView} for the duration of one render
     * call. While false the row-picture, shaped-run and emoji-batch caches are bypassed
     * completely. Public render paths (previews, thumbnails) always run with it false; only
     * the live view enables it while finger scrolling or fling inertia is active.
     */
    private boolean mHeavyCachesEnabled;

    /**
     * One minifont span recorded by the visual-grid pass: first column, code point, resolved ARGB
     * colour, underline/strike-through flags, then the cell count. Consecutive identical glyphs
     * share one record, so a full-block row writes one span instead of one record per cell. Kept
     * as a flat int array per row so a row with no local graphics costs no allocation.
     */
    private static final int VISUAL_GLYPH_STRIDE = 6;
    private static final int VISUAL_GLYPH_UNDERLINE_COLOR = 5;
    private static final int VISUAL_GLYPH_UNDERLINE = 1;
    private static final int VISUAL_GLYPH_STRIKE = 1 << 1;
    private static final int VISUAL_GLYPH_OVERLINE = 1 << 2;
    /** Underline style (TextStyle.UNDERLINE_STYLE_*), stored in three bits above the flags. */
    private static final int VISUAL_GLYPH_UNDERLINE_STYLE_SHIFT = 3;
    private static final int VISUAL_GLYPH_DECORATION_MASK = VISUAL_GLYPH_UNDERLINE
        | VISUAL_GLYPH_STRIKE | VISUAL_GLYPH_OVERLINE | (0b111 << VISUAL_GLYPH_UNDERLINE_STYLE_SHIFT);
    /** Precomputed glyph category bits stored above the decoration mask. */
    private static final int VISUAL_GLYPH_BLOCK_FILL = 1 << 6;
    private static final int VISUAL_GLYPH_SOLID = 1 << 7;
    private static final int VISUAL_GLYPH_BRAILLE = 1 << 8;
    private static final int PAINTED_DECORATION_MASK = TextStyle.CHARACTER_ATTRIBUTE_UNDERLINE
        | TextStyle.CHARACTER_ATTRIBUTE_STRIKETHROUGH | TextStyle.CHARACTER_ATTRIBUTE_OVERLINE;
    /**
     * M3: draw a repeated, equally-wide minifont span as one tiled rectangle instead of one
     * drawBitmap per cell. Below this length the shader setup costs more than the saved draws.
     */
    private static final int MIN_TILED_MINIFONT_GLYPHS = 4;
    private static final int[] NO_VISUAL_GLYPHS = new int[0];
    private static final long[] NO_VISUAL_FRAGMENT_HASHES = new long[0];
    private static final int[] NO_VISUAL_BOUNDARIES = new int[0];

    /**
     * One clean row's run metadata. The same interleaved layout as the builder is stored; raw
     * style and reverse-video words are already resolved into colours by the run builder.
     */
    static final class VisualRunCacheEntry {
        int count;
        long generation;
        boolean hasVectorText;
        int cursorRunIndex = -1;
        int cursorRunCount;
        int columns;
        int cursorX;
        int cursorShape;
        /** OSC 12 override resolved into a cursor run; ignored on rows without the cursor. */
        int cursorOverrideColor;
        int selectionX1;
        int selectionX2;
        boolean reverseVideo;
        long paletteHash;
        int textSizePx;
        float fontWidth;
        Typeface typeface;
        boolean cellFitted;

        int[] data;
        /**
         * Decoded local-graphic spans for the visual text pass, in run order. The glyph data
         * does not depend on frame geometry, so it is decoded and grouped once when the entry
         * is stored instead of scanning the terminal row's characters on every cache hit.
         */
        int[] minifontGlyphs = NO_VISUAL_GLYPHS;
        int minifontGlyphCount;
        /**
         * Coalesced minifont decoration runs for the visual pass: quintuples of
         * {@code [startColumn, endColumn, color, underlineColor, flags]}. Built once from the
         * decoded glyph spans so a cache hit does not scan the row a second time merely to find
         * contiguous runs with the same decoration state.
         */
        int[] minifontDecorations = NO_VISUAL_GLYPHS;
        int minifontDecorationCount;
        /**
         * Pre-merged vector-text spans for the visual-grid text pass. Each span stores the
         * fields {@link #drawVisualSpan} needs, so a cache hit neither walks invisible or
         * background-only runs nor repeats the adjacent-run merge comparisons. Layout:
         * startColumn, widthColumns, startChar, charCount, effect, foreColor,
         * underlineColor, flags (mismatch/emoji/ascii/all-single-column), styledAdvanceBits,
         * slowOpOffset, slowOpCount.
         */
        int[] textSpans;
        int textSpanCount;
        /**
         * Precompiled draw operations for spans that take the visual cluster walk (wide,
         * emoji, fallback or non-atomic clusters). Built once when the entry is stored so a
         * frame replay does not repeat the cluster classification, advance measurement and
         * shaped-run width probes for an unchanged row.
         */
        int[] slowTextOps = NO_VISUAL_GLYPHS;
        /**
         * Pre-coalesced background rectangles for the visual-grid background pass: triples of
         * {@code [startColumn, endColumn, color]}. Runs that share a painted background colour
         * are merged once when the entry is stored, so a cache hit neither walks default
         * background runs nor repeats the mode/colour comparisons and column arithmetic.
         */
        int[] backgroundRects;
        int backgroundRectCount;
        /**
         * Precomputed visual emoji batch plan. Each batch descriptor stores span range, the
         * flat fragment slice, text range and fragment hashes, so a frame replay does not group
         * spans, copy fragment metadata or rehash the text.
         */
        int[] emojiFragments = NO_VISUAL_GLYPHS;
        long[] emojiFragmentHashes = NO_VISUAL_FRAGMENT_HASHES;
        /**
         * Resolved shaped fragment tokens for the emoji batch plan, indexed by the flat fragment
         * index. Filled on first replay with either pending cache entries or immutable shaped
         * data and reused by later frames so an unchanged row replays its emoji batches (or
         * keeps requesting pending shapes) without probing the shared shaped-fragment cache or
         * taking its lock again.
         */
        Object[] emojiFragmentData;
        int[] emojiBatches = NO_VISUAL_GLYPHS;
        int emojiBatchCount;
        /**
         * True when the row has batchable emoji spans but its plan was skipped because the
         * emoji cache was disabled for that frame. The plan is built once when a later frame
         * enables the cache instead of waiting for the row to be built again.
         */
        boolean emojiPlanDeferred;
        /**
         * True once every slow-path span has compiled draw operations for a disabled frame.
         * Batchable spans built while the emoji cache was active omit those operations; they
         * are restored once on the first disabled frame rather than rescanning every frame.
         */
        boolean slowOpsReadyForDisabledEmoji;
        /** Set while the current visual frame still references this entry from its row list. */
        boolean pinned;

        void ensureCapacity(int columns) {
            final int needed = Math.max(1, columns) * RUN_STRIDE;
            if (data != null && data.length >= needed) {
                return;
            }
            data = new int[needed];
        }

        boolean matches(TerminalRow line, int columns, int cursorX, int cursorShape,
                        int cursorOverrideColor, int selectionX1, int selectionX2,
                        boolean reverseVideo, long paletteHash, int textSizePx,
                        float fontWidth, Typeface typeface, boolean cellFitted) {
            return lineAndCursorMatch(line, columns, cursorX, cursorShape, cursorOverrideColor,
                    selectionX1, selectionX2)
                && modeAndFontMatch(reverseVideo, paletteHash, textSizePx, fontWidth, typeface,
                        cellFitted);
        }

        private boolean lineAndCursorMatch(TerminalRow line, int columns, int cursorX,
                                           int cursorShape, int cursorOverrideColor,
                                           int selectionX1, int selectionX2) {
            final boolean lineMatches = generation == line.getContentGeneration()
                && this.columns == columns
                && this.cursorX == cursorX;
            // Cursor-only inputs never invalidate the other rows: the shape and OSC 12 colour
            // are baked into a cursor run only when the row owns the cursor, so a DECSCUSR,
            // focus or cursor-colour change re-records just the one row that draws it.
            final boolean cursorMatches = (cursorX < 0
                    || (this.cursorShape == cursorShape
                        && this.cursorOverrideColor == cursorOverrideColor))
                && this.selectionX1 == selectionX1
                && this.selectionX2 == selectionX2;
            return lineMatches && cursorMatches;
        }

        private boolean modeAndFontMatch(boolean reverseVideo, long paletteHash, int textSizePx,
                                         float fontWidth, Typeface typeface, boolean cellFitted) {
            final boolean modeMatches = this.reverseVideo == reverseVideo
                && this.paletteHash == paletteHash;
            final boolean fontMatches = this.textSizePx == textSizePx
                && this.fontWidth == fontWidth
                && this.typeface == typeface
                && this.cellFitted == cellFitted;
            return modeMatches && fontMatches;
        }
        VisualRunCacheEntry() {}
    }
    /** Paint for the background rectangles - never carries text attributes. */
    private final Paint mBgPaint = new Paint();
    /**
     * C2: identical to {@link #mBgPaint} but with {@link PorterDuff.Mode#SRC} permanently attached.
     * Every translucent background fill (base fill, pass A, mismatch runs, cursor) needs SRC and
     * every opaque one needs the default SRC_OVER, which used to cost two native paint mutations
     * per rectangle on every frame. Neither paint's mode is ever mutated at draw time.
     */
    private final Paint mBgSrcPaint = new Paint();
    /**
     * Last colour applied to each shared fill paint. Panels that span rows and repeated runs
     * request the same colour again, so remembering it here avoids a native setColor() call on
     * every rectangle. All writes to these two paints' colours go through
     * {@link #setBgPaintColor(Paint, int)}.
     */
    private final int[] mBgPaintColors = new int[2];
    private final boolean[] mBgPaintColorSet = new boolean[2];
    /**
     * Dedicated base-fill paints, one per xfermode. The base fill used to share
     * {@link #mBgPaint}/{@link #mBgSrcPaint} with pass A, the cursor fill and the mismatch-run
     * fill, all of which mutate the paint's colour on every run. With the E2 hoist of the per-row
     * base fill, that meant the colour set in pass A (or by the cursor rect) leaked into the base
     * fill of the *next* row — a coloured block visually continued downward through the following
     * rows' backgrounds until the next block rebased the colour. Splitting the base fill into its
     * own paints, which no other code touches, is the only way to make the colour set once before
     * the loop hold for every row.
     */
    private final Paint mBaseFillPaint = new Paint();
    private final Paint mBaseFillSrcPaint = new Paint();
    /** Decoration lines for minifont runs, which never go through the text paint. */
    private final Paint mMinifontDecoPaint = new Paint();
    private int mMinifontDecoColor;
    private boolean mMinifontDecoColorSet;
    /**
     * Dedicated paints for the two decoration styles whose paint state differs from the shared
     * fill/butt/non-AA rect paint: dotted always draws anti-aliased circles, curly is a stroked
     * round-cap path. Keeping fixed styles avoids toggling anti-alias/stroke/cap flags (two to
     * six native setters) around every decorated run.
     */
    private final Paint mDottedUnderlinePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private int mDottedUnderlineColor;
    private boolean mDottedUnderlineColorSet;
    private final Paint mCurlyUnderlinePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private int mCurlyUnderlineColor;
    private boolean mCurlyUnderlineColorSet;
    private float mCurlyUnderlineThickness;
    private boolean mCurlyUnderlineThicknessSet;
    /**
     * Caller transform captured before the stretched-grid scale/translate, so integer masks can be
     * painted without going through that scale a second time.
     */
    private final Matrix mVisualCanvasMatrix = new Matrix();
    /**
     * Caller transform captured before this frame's scale/translate. The image-underlay callback
     * runs between the background and glyph passes but must draw in view coordinates, so the
     * renderer temporarily restores this matrix around it.
     */
    private final Matrix mEntryCanvasMatrix = new Matrix();
    /**
     * False only during the text half of a natural-grid image-underlay split. Pass A and the
     * cursor/mismatch fills belong to the background half and must not repaint over images.
     */
    private boolean mDrawRowBackgrounds = true;
    /**
     * Frame-scoped vertical coalescing of visual background rectangles. Consecutive rows often
     * repeat the same background span (selection, status bars, full-width fills); buffering the
     * active bands merges them into one drawRect per run of rows instead of one per row. Every
     * band is the same axis-aligned, non-anti-aliased fill at adjacent integer row boundaries, so
     * the merged rectangle is pixel-identical to the per-row rectangles. Created lazily and
     * reused across frames; the stride is {startColumn, endColumn, color, top, bottom}.
     */
    private static final int VISUAL_BG_BAND_STRIDE = 5;
    private int[] mPendingVisualBgBands = new int[0];
    private int[] mPendingVisualBgScratch = new int[0];
    private int mPendingVisualBgCount;
    /** Scratch for {@link KittyImageLayer#computeUnderlayBand}: {firstRow, endRow}. */
    private final int[] mUnderlayBand = new int[2];
    /** Reused per-frame image geometry; only populated on frames that pass a Kitty layer. */
    private final KittyImageGeometry mImageGeometry = new KittyImageGeometry();
    /**
     * Visual-grid text pass. It uses the same view transform as the cell layer and draws every
     * glyph at its natural outline size; only letter spacing changes the horizontal pitch. A
     * preview whose cells are smaller than the preferred font fits the font size before this
     * pass instead of scaling the finished glyphs.
     */
    private float mVisualTextCellWidth;
    /** Frame-constant letter spacing and origin compensation for ordinary one-column spans. */
    private float mVisualTextUnstyledSpacing;
    private float mVisualTextUnstyledExtra;
    /** Half the extra visual row height above the natural line box, used for overlines. */
    private float mVisualTextOverlineShift;
    private float mVisualTextGridLeft;
    private float mVisualTextGridTop;
    private float mVisualTextRowHeight;
    private float mVisualTextBaseline;
    /** Frame-constant minifont decoration geometry, derived with the visual row pitch. */
    private float mVisualMinifontThickness;
    private float mVisualMinifontAscentOffset;
    private float mVisualMinifontUnderlineGap;
    private float mVisualMinifontStrikeOffset;
    /**
     * Visual bounds of the row currently being rendered. The grid origin and cell width are
     * frame-wide; the row top and bottom are set once per row, before any background or glyph is
     * painted, so every rectangle and mask in that row uses the same rounded vertical edge.
     */
    private float mVisualPassGridLeft;
    private float mVisualPassCellWidth;
    /**
     * Frame-wide rounded x boundary of every visual column, indexed {@code 0..columns}.
     * Backgrounds, minifont spans and decorations share the same frame metrics, so they can
     * reuse these integers instead of multiplying and rounding the same edge per cell. The
     * metrics are stored with the array so a frame with unchanged width reuses it without
     * recomputing every edge.
     */
    private int[] mVisualColumnBoundaries = NO_VISUAL_BOUNDARIES;
    private int mVisualBoundaryCount;
    private float mVisualBoundaryGridLeft = Float.NaN;
    private float mVisualBoundaryCellWidth = Float.NaN;
    private int mVisualLineWidthPx = 1;
    /**
     * Natural-grid rounded x boundary of every column. {@link MinifontGeometry#cellLeft} rounds
     * {@code column * mFontWidth}, which depends only on the font advance, so minifont runs in
     * the natural pass can reuse the same integers across runs and frames instead of repeating
     * the multiply and round for every span/cell edge (the natural counterpart of the visual
     * boundary table).
     */
    private int[] mNaturalColumnBoundaries = NO_VISUAL_BOUNDARIES;
    private int mNaturalBoundaryCount;
    private int mNaturalBoundaryFontWidthBits;
    private boolean mNaturalBoundaryValid;
    /**
     * Cached vertical boundary table of the stretched grid. Rows, origin and row pitch are
     * constant across consecutive frames in steady state, so the rounded top edge of every row
     * is computed once when geometry changes instead of once per row per frame.
     */
    private int mVisualRowBoundaryRows = -1;
    private float mVisualRowBoundaryGridTop = Float.NaN;
    private float mVisualRowBoundaryRowHeight = Float.NaN;
    /** {foreground, background, resolved background-flags} for one cell. */
    private final int[] mColorOut = new int[3];
    /** Reused walk position for one visual text run; avoids a per-run allocation on slow rows. */
    private final VisualRun mVisualRunScratch = new VisualRun();

    /**
     * Alpha used for the *default* background fill: 255 = fully opaque, which is also the
     * "wallpaper behind the terminal" feature being off. Anything below 255 lets the real
     * device wallpaper (drawn by SurfaceFlinger below our translucent window) show through.
     */
    private int mBackgroundAlpha = 255;
    /**
     * Whether the window that owns this renderer has focus. Ghostty's unfocused cursor is always
     * a visible hollow block, regardless of the requested cursor style and blink phase; previews
     * and standalone callers default to focused.
     */
    private boolean mFocused = true;

    /**
     * Font features applied to every terminal draw so programming fonts (Fira Code, JetBrains
     * Mono, Cascadia Code, Iosevka, ...) shape their ligatures. Ghostty enables {@code liga}
     * on top of HarfBuzz's defaults; Android's Minikin does not turn contextual alternates on
     * without an explicit list, so {@code liga}, {@code calt} and {@code clig} are all named.
     */
    private static final String LIGATURE_FONT_FEATURES = "'liga' 1, 'calt' 1, 'clig' 1";

    /**
     * Reusable {@link PorterDuff.Mode#SRC} xfermode for the base background fill. The canvas
     * retains the previous frame's pixels (both with Surface.lockCanvas() and with HWUI), so a
     * partially repainted region filled with a translucent colour in SRC_OVER would accumulate
     * alpha frame after frame and creep towards opaque. SRC ignores the destination and resets
     * the region to exactly (colour, alpha) instead.
     */
    private static final PorterDuffXfermode SRC_XFERMODE = new PorterDuffXfermode(PorterDuff.Mode.SRC);
    /**
     * H1: {@link PorterDuff.Mode#SRC_ATOP}, the single mode that makes a block-element glyph
     * honour the background transparency without touching its geometry.
     *
     * <p>A block element ({@code ▀▄█▌▐░▒▓} and friends) paints an <em>area</em>, so semantically it
     * is the cell's background, not its text: where the glyph covers a fraction {@code m} of a
     * pixel, the cell's background colour {@code A} must be replaced by {@code m·C + (1-m)·A}, and
     * the whole cell must then be handed to the compositor at the background alpha {@code a}. The
     * renderer has already painted the cell as {@code (a·A, a)} (premultiplied), so the target is
     * {@code (a·(m·C + (1-m)·A), a)} — the alpha has to stay put while the colour changes.</p>
     *
     * <p>SRC_ATOP is exactly "replace the colour, keep the destination alpha": with source
     * {@code (m·C, m)} — an <em>opaque</em> paint, the coverage is the only alpha — and destination
     * {@code (a·A, a)} it yields {@code (m·C·a + (1-m)·a·A, a)}. Correct for every {@code m},
     * including the anti-aliased rim. Alternatives all lose:</p>
     * <ul>
     *   <li>{@code SRC_OVER} with {@code (C, a)}: composes to {@code 2a-a²} — 0.96 at the 20 %
     *       setting, i.e. still nearly opaque. That was the original defect.</li>
     *   <li>{@code SRC}: erases the rest of the cell, because a text paint's coverage is 0 there.</li>
     *   <li>{@code DST_OUT} + {@code SRC_OVER(C, a)} (the first attempt): correct at {@code m=1},
     *       but it cuts the base with the glyph's own coverage <em>and</em> then re-stamps with the
     *       glyph's alpha, so the two partial-coverage factors multiply. At the rim the cell ends up
     *       at {@code a·m + a·(1-m)·(1-a·m) < a} — too transparent — and where two neighbouring
     *       block glyphs overlap by a pixel
     *       the pair is applied twice, so every cell boundary of a block-art run got a visible
     *       light/dark seam. Measured ripple: std 0.00 before, 6.45 after.</li>
     * </ul>
     *
     * <p>SRC_ATOP is additionally <em>idempotent</em>: drawing the same full-coverage glyph twice
     * yields {@code (C·a, a)} both times, so overlapping neighbours cannot produce a seam — which
     * is precisely what the double-draw could not guarantee.</p>
     */
    static final PorterDuffXfermode SRC_ATOP_XFERMODE = new PorterDuffXfermode(PorterDuff.Mode.SRC_ATOP);

    /**
     * How far a font-width-mismatched run may be scaled horizontally, at either end.
     *
     * <p>A legitimate mismatch is a glyph the font draws at a different advance than the cell
     * gives it: a fallback glyph at 18 px inside a 16 px cell, a CJK glyph. Those land within a
     * small factor of 1, and compensating by it is the whole point of the scale block.</p>
     *
     * <p>Past a factor of 8 the measurement is no longer describing a glyph: it is what a
     * zero-advance code point measures. A factor below 1/8 means the same thing from the other
     * side — the run is 8&times; too wide for its cells, and squeezing it that hard leaves
     * nothing legible. Either way the run is drawn unscaled inside the row clip, which is a
     * wrong-looking cell rather than a wrong canvas.</p>
     */
    public static final float MAX_MISMATCH_SCALE = 8f;
    public static final float MIN_MISMATCH_SCALE = 0.125f;

    /**
     * B4/P2b: bounded cache of fully configured vector-text {@link Paint} objects, keyed by the
     * resolved ink colour and the four style bits. Alternating colours and styles in colored
     * output otherwise re-run the native Paint setters on every run; a cache hit skips all of
     * them. The base {@link #mTextPaint} remains the measuring paint and is never mutated by the
     * draw path.
     *
     * <p>The colour part of the key is a {@code long} holding the colour's <em>unsigned</em>
     * 32-bit value, so opaque white ({@code 0xFFFFFFFF}) does not collide with a negative
     * sentinel.</p>
     *
     * <p>Port of Ghostty's {@code CacheTable(u64, ...)}: the table is a fixed array of small
     * LRU buckets (the same layout as the visual-run and row-picture caches), so a run draw does
     * not box the key into a {@link Long} and the cache cannot grow without bound. Unlike the
     * earlier open-addressed table, a full cache evicts only the least-recently-used paint in
     * the target bucket; a truecolor frame with more than 256 distinct styles no longer wipes
     * every live paint and re-clones them on the next run.</p>
     */
    /**
     * P2b: use {@link Canvas#drawText} for runs whose visible code points are printable ASCII.
     * The instrumented A/B test flips this to compare against the historical drawTextRun path.
     */
    private boolean mAsciiDrawText = true;
    /** Identity of this renderer's paint configuration inside {@link VectorPaintPool}. */
    private final Object mPaintConfigTag = new Object();
    private final VectorPaintPool mVectorPaintPool;
    /**
     * Last paint returned by {@link #visualTextPaint}: monochrome visual text repeats the same
     * style for every span, so this skips the vector-paint table probe in the common case.
     */
    private CachedVectorPaint mLastVisualTextPaint;
    private long mLastVisualTextPaintKey;
    private int mLastVisualTextEffect;
    private int mLastVisualTextForeColor;
    private boolean mLastVisualTextAtop;
    private boolean mLastVisualTextPaintSet;
    /**
     * Last paint returned by {@link #vectorTextPaint}. The natural path repeats one style for
     * consecutive runs, so this skips the bucket probe for the same style just like the visual
     * path's single-entry memo does.
     */
    private CachedVectorPaint mLastVectorTextPaint;
    private long mLastVectorTextPaintKey;
    private boolean mLastVectorTextPaintSet;
    /** Immutable shaping properties of the neutral measuring paint, set in the constructor. */
    private int mTextPaintScaleXBits;
    private int mTextPaintSizeBits;
    /**
     * Cached vector paint carrying the last letter spacing applied to it plus the shaping
     * properties that decide its measurement-cache key. Every runtime spacing change goes through
     * {@link #setPaintLetterSpacing}, and no shaping property changes while the paint belongs to
     * one renderer configuration, so {@link #measureRunWidth} can build its key without native
     * Paint getters for skew, horizontal scale, size or fake bold. The pool may reinitialize the
     * object for another renderer, so the last-memo fields validate {@link #configTag} and
     * {@link #paintKey} before reuse.
     */
    static final class CachedVectorPaint extends Paint {
        static final float ITALIC_SKEW_X = -0.35f;

        Object configTag;
        long paintKey;
        int skewBits;
        int scaleXBits;
        int textSizeBits;
        boolean fakeBold;
        float letterSpacing;

        CachedVectorPaint() {
            super();
        }
    }
    /**
     * Fallback shadow for non-cached paints such as the measuring paint, which all runtime
     * spacing changes also route through.
     */
    private Paint mLetterSpacingPaint;
    private float mLetterSpacingValue;

    private final RunAdvanceCache mRunAdvanceCache;
    private final long mShapingConfigHash;

    /**
     * Guarded cache of shaped visual-text runs drawn through {@link Canvas#drawGlyphs}. Null when
     * the platform or renderer paint does not meet the safe subset; every such run keeps the
     * legacy drawText/drawTextRun path.
     */
    private final VisualShapedGlyphCache mVisualShapedGlyphCache;

    /**
     * Guarded cache of shaped emoji-cluster batches replayed through {@link Canvas#drawGlyphs}.
     * Null when the platform or renderer paint does not meet the safe subset; every such batch
     * keeps the legacy per-cluster drawTextRun path.
     */
    private final EmojiBatchShapedCache mEmojiBatchShapedCache;
    /** Reused per-batch request, so a cache hit allocates nothing. */
    private final EmojiBatchShapedCache.Batch mEmojiBatch = new EmojiBatchShapedCache.Batch();
    private final EmojiBatchShapedCache.PreparedBatch mEmojiPreparedBatch =
        new EmojiBatchShapedCache.PreparedBatch();
    /** Set when a batch was recorded on this row during this frame; blocks row-picture caching. */
    private boolean mEmojiBatchSeenInRow;
    private boolean mEmojiBatchShaping = true;

    /**
     * Create a renderer from a pixel size.
     *
     * <p>This is the legacy API kept for Termux:Float and external consumers. Termux itself uses
     * {@link #TerminalRenderer(int, float, Typeface)}, which keeps the size in dp until this
     * renderer converts it once for {@link Paint}.</p>
     */
    public TerminalRenderer(int textSize, Typeface typeface) {
        this((float) textSize, 0, 0f, typeface, 0f, 0f, 0f, false, null, null);
    }

    TerminalRenderer(int textSize, Typeface typeface, RendererCacheSet sharedCaches) {
        this((float) textSize, 0, 0f, typeface, 0f, 0f, 0f, false, null,
                sharedCaches);
    }

    /**
     * Create a renderer from a density-independent size.
     *
     * @param textSizeDp the font size in dp
     * @param density    the current display density; the only dp-to-px conversion happens here
     */
    public TerminalRenderer(int textSizeDp, float density, Typeface typeface) {
        this(pxFromDp(textSizeDp, density), textSizeDp, density,
                typeface, 0f, 0f, 0f, false, null, null);
    }

    TerminalRenderer(int textSizeDp, float density, Typeface typeface,
                     RendererCacheSet sharedCaches) {
        this(pxFromDp(textSizeDp, density), textSizeDp, density,
                typeface, 0f, 0f, 0f, false, null, sharedCaches);
    }

    /**
     * Convert a dp size to the integer pixel size used for glyph rasterisation.
     *
     * <p>The app deliberately rasterises at whole pixels. The previous pipeline rounded in the
     * preference getter and then carried the result through several layers; this method is the
     * single conversion point for the dp path.</p>
     */
    static int pxFromDp(int textSizeDp, float density) {
        if (!(density > 0f) || !FiniteMath.isFinite(density)) {
            return Math.max(1, textSizeDp);
        }
        return Math.max(1, Math.round(textSizeDp * density));
    }

    /** True when this renderer was built from a dp size rather than the legacy px API. */
    boolean isDpTextSize() {
        return mTextSizeDp > 0;
    }

    /** True when this renderer already carries the same dp size at the same density. */
    boolean hasTextSizeDp(int textSizeDp, float density) {
        return mTextSizeDp == textSizeDp && Float.compare(mDensity, density) == 0;
    }

    /** True when this renderer already carries the same legacy pixel size. */
    boolean hasTextSizePx(int textSizePx) {
        return mTextSizeDp == 0 && mTextSizePx == textSizePx;
    }

    /**
     * Create a renderer for an explicit grid geometry in any pixel space.
     *
     * <p>This is the same renderer as the full-screen one; only the measurements differ. A caller
     * that draws into a bitmap, a scaled canvas or a view of any size supplies the cell pitch and
     * baseline it wants. The paint is rasterised at {@code textSize} and calibrated so one 'X'
     * advance occupies one cell, then every shaped run is fitted back to the cells it owns so
     * hinting and shaping cannot accumulate visible gaps between neighbouring glyphs.</p>
     *
     * @param textSize    paint size in the target pixel space
     * @param typeface    terminal typeface
     * @param cellWidth   width of one cell in the target pixel space
     * @param lineSpacing row pitch in the target pixel space
     * @param ascent      font ascent in the target pixel space
     */
    public TerminalRenderer(float textSize, Typeface typeface,
                            float cellWidth, float lineSpacing, float ascent) {
        this(textSize, 0, 0f, typeface, cellWidth, lineSpacing, ascent, true, null, null);
    }

    /**
     * Package-private seam for the host-side rendering-system test.
     *
     * <p>The test supplies a {@link Paint} whose measurement methods are deterministic, so the
     * renderer's run layout, cell calibration and per-run fitting can be exercised on the JVM
     * without a device rasteriser. Production callers use the constructors above and keep the
     * platform Paint.</p>
     */
    TerminalRenderer(float textSize, Typeface typeface,
                     float cellWidth, float lineSpacing, float ascent, Paint textPaint) {
        this(textSize, 0, 0f, typeface, cellWidth, lineSpacing, ascent, true, textPaint,
                null);
    }

    /**
     * Calibrate the paint's horizontal advance so one 'X' occupies exactly one cell.
     *
     * <p>The requested cell width and the paint's natural advance can differ by a fraction of a
     * pixel because of hinting. Applying that fraction through {@link Paint#setTextScaleX} keeps
     * the measured cell grid aligned. The remaining difference between a shaped run and the grid
     * is removed per run in {@link #drawRunText}.</p>
     */
    static float textScaleXForCell(float cellWidth, float naturalAdvance) {
        if (!(cellWidth > 0f) || !(naturalAdvance > 0f)) {
            return 1f;
        }
        final float scale = cellWidth / naturalAdvance;
        return (scale > 0f && !Float.isInfinite(scale) && !Float.isNaN(scale)) ? scale : 1f;
    }

    /** Letter spacing in ems that turns a natural advance into a visual cell width. */
    static float visualLetterSpacing(float cellWidth, float fontWidth, float textSizePx) {
        if (!(cellWidth > 0f) || !(fontWidth > 0f) || !(textSizePx > 0f)) {
            return 0f;
        }
        final float spacing = (cellWidth - fontWidth) / textSizePx;
        return FiniteMath.isFinite(spacing) ? spacing : 0f;
    }

    /** Baseline that centres the natural line box in a visual row. */
    static float visualBaseline(float rowTop, float rowHeight, float lineSpacing, float ascent) {
        return rowTop + (rowHeight - lineSpacing) * 0.5f - ascent;
    }

    private TerminalRenderer(float textSizePx, int textSizeDp, float density,
                             Typeface typeface, float cellWidth, float lineSpacing, float ascent,
                             boolean explicitGrid, Paint textPaint,
                             RendererCacheSet sharedCaches) {
        final boolean customPaint = textPaint != null;
        final RendererCacheSet shared = customPaint ? null : sharedCaches;
        mRunAdvanceCache = shared != null ? shared.runAdvances : new RunAdvanceCache();
        mVectorPaintPool = shared != null ? shared.vectorPaints : new VectorPaintPool();
        mTextPaint = customPaint ? textPaint : new Paint();
        mCellFitted = explicitGrid;
        mTextSizePx = explicitGrid ? Math.round(textSizePx) : (int) textSizePx;
        mTextSizeDp = textSizeDp;
        mDensity = density;
        mTypeface = typeface;

        mTextPaint.setTypeface(typeface);
        mTextPaint.setAntiAlias(true);
        // The draw path clones this paint into CachedVectorPaint entries and never mutates it, so
        // strip any style bits carried in by the caller once here instead of every frame.
        mTextPaint.setFakeBoldText(false);
        mTextPaint.setUnderlineText(false);
        mTextPaint.setTextSkewX(0f);
        mTextPaint.setStrikeThruText(false);
        // Programming ligatures are always enabled, matching Ghostty's defaults. The cached
        // vector paints clone this paint, so both the natural and the stretched-grid text
        // passes inherit the feature list.
        mTextPaint.setFontFeatureSettings(LIGATURE_FONT_FEATURES);
        if (explicitGrid) {
            // Subpixel positioning keeps glyph origins fractional when the cell pitch is not an
            // integer. Hinting and linear metrics deliberately stay at the full-screen defaults:
            // grid-fitted outlines are what makes full-screen glyphs fill their cells, while an
            // unhinted raster at thumbnail size shrinks the ink inside the same cell and reads as
            // a gap between neighbouring glyphs and their backgrounds. The integer layout size
            // Minikin truncates to, and the hinted advances that come with it, are compensated per
            // run by the shaped-run fit in drawRunText(), which measures exactly the run the
            // canvas draws, so layout and raster size may differ without drifting off the grid.
            mTextPaint.setSubpixelText(true);
        }
        mTextPaint.setTextSize(textSizePx);
        // Measurement must stay in natural advances. The visual text pass applies letter spacing
        // to its cached drawing paints only, never to the shared measuring paint.
        mTextPaint.setLetterSpacing(0f);

        mBgPaint.setStyle(Paint.Style.FILL);
        mBgSrcPaint.setStyle(Paint.Style.FILL);
        mBgSrcPaint.setXfermode(SRC_XFERMODE);
        mBaseFillPaint.setStyle(Paint.Style.FILL);
        mBaseFillSrcPaint.setStyle(Paint.Style.FILL);
        mBaseFillSrcPaint.setXfermode(SRC_XFERMODE);
        mCurlyUnderlinePaint.setStyle(Paint.Style.STROKE);
        mCurlyUnderlinePaint.setStrokeCap(Paint.Cap.ROUND);

        if (!explicitGrid) {
            final Metrics metrics = measureMetrics(mTextPaint);
            mFontLineSpacing = metrics.lineSpacing;
            mFontLineSpacingAndAscent = metrics.lineSpacingAndAscent;
            mFontWidth = metrics.fontWidth;
            mRenderLineSpacing = metrics.lineSpacing;
            mRenderAscent = metrics.ascent();
            mRenderLineSpacingAndAscent = metrics.lineSpacingAndAscent;
            mMetrics = TerminalMetrics.fromRaw(textSizeDp, density, mTextSizePx,
                    metrics.fontWidth, metrics.lineSpacing, metrics.lineSpacingAndAscent);
        } else {
            mTextPaint.setTextScaleX(textScaleXForCell(cellWidth,
                    mTextPaint.measureText("X")));
            mFontWidth = cellWidth;
            mFontLineSpacing = (int) Math.ceil(lineSpacing);
            final int fontAscent = (int) Math.ceil(ascent);
            mFontLineSpacingAndAscent = mFontLineSpacing + fontAscent;
            mRenderLineSpacing = lineSpacing;
            mRenderAscent = ascent;
            mRenderLineSpacingAndAscent = lineSpacing + ascent;
            mMetrics = null;
        }
        mTextPaintScaleXBits = Float.floatToRawIntBits(mTextPaint.getTextScaleX());
        mTextPaintSizeBits = Float.floatToRawIntBits(mTextPaint.getTextSize());
        mShapingConfigHash = typeface == null ? 0L
                : VisualShapedGlyphCache.shapingConfigHash(typeface, mTextPaint);
        mFontWidthTolerance = 0.01f * mFontWidth;
        mFontWidth2 = 2.f * mFontWidth;
        mNaturalFontWidthPx = MinifontGeometry.fontWidthForLines(mFontWidth);
        mTextDecorationThickness = Math.max(1f, mTextSizePx / 16f);
        mTextDecorationUnderlineGap = Math.max(mTextDecorationThickness,
            mRenderLineSpacing * 0.125f);
        mTextDecorationStrikeOffset = mRenderLineSpacing * 0.2f;
        mVisualShapedGlyphCache = VisualShapedGlyphCache.createIfSupported(
            customPaint, typeface, mTextPaint,
            shared != null ? shared.visualFront : null);
        mEmojiBatchShapedCache = EmojiBatchShapedCache.createIfSupported(
            customPaint, typeface, mTextPaint,
            shared != null ? shared.emojiFront : null);

        premeasureAscii(explicitGrid, typeface);
    }

    /**
     * Fill the ASCII measure tables, reusing the shared BMP table for full-size paints.
     */
    private void premeasureAscii(boolean explicitGrid, Typeface typeface) {
        float[] sharedAscii = null;
        if (!explicitGrid) {
            // B3: reuse cached BMP measure blocks for this (typeface, textSize) if present,
            // otherwise create and pre-measure ASCII, then store it for later renderers.
            final BmpMeasures shared = sharedBmpMeasures(typeface);
            bmpMeasures = shared;
            sharedAscii = shared.asciiBlock();
        } else {
            // An explicit-grid paint can have a fractional size and a calibrated text scale. Its
            // measurements must not enter the full-size shared table; ASCII is measured below and
            // the rest is cached per renderer in supplementaryMeasures.
            bmpMeasures = null;
        }

        // G1: pre-measure ASCII so the per-cell path never calls measureText. Full-screen
        // renderers reuse the shared block; explicit-grid renderers measure at their own paint size.
        final StringBuilder localAscii = (sharedAscii == null) ? new StringBuilder(" ") : null;
        for (int i = 0; i < TerminalConstants.Unicode.ASCII_LIMIT; i++) {
            final float measured;
            if (sharedAscii != null) {
                measured = sharedAscii[i];
            } else {
                localAscii.setCharAt(0, (char) i);
                measured = mTextPaint.measureText(localAscii, 0, 1);
            }
            final int wc = WcWidth.width(i);
            asciiMeasure[i] = measured;
            asciiWc[i] = (byte) wc;
            asciiMismatch[i] = Math.abs(measured - wc * mFontWidth) > mFontWidthTolerance;
        }
    }

    private BmpMeasures sharedBmpMeasures(Typeface typeface) {
        final RenderKey key = new RenderKey(typeface, mTextSizePx);
        BmpMeasures shared;
        synchronized (BMP_MEASURES_CACHE) {
            shared = BMP_MEASURES_CACHE.get(key);
        }
        if (shared == null) {
            final BmpMeasures candidate = new BmpMeasures();
            final float[] ascii = candidate.asciiBlock();
            // Pre-measure ASCII so the first paint does not pay for it; other blocks are filled
            // lazily as code points are encountered.
            final StringBuilder sb = new StringBuilder(" ");
            for (int i = 0; i < TerminalConstants.Unicode.ASCII_LIMIT; i++) {
                sb.setCharAt(0, (char) i);
                ascii[i] = mTextPaint.measureText(sb, 0, 1);
            }
            synchronized (BMP_MEASURES_CACHE) {
                final BmpMeasures existing = BMP_MEASURES_CACHE.get(key);
                if (existing != null) {
                    shared = existing;
                } else {
                    BMP_MEASURES_CACHE.put(key, candidate);
                    shared = candidate;
                }
            }
        }
        return shared;
    }

    /** Instrumented-test hook for the P2b ASCII drawText/drawTextRun parity comparison. */
    void setAsciiDrawTextForTest(boolean enabled) {
        if (mAsciiDrawText == enabled) {
            return;
        }
        mAsciiDrawText = enabled;
        // Drop every cached display list when the test switches between drawText and drawTextRun.
        clearRowCache();
    }

    /**
     * Test/comparison hook for the batched emoji shaped-glyph path. When disabled the renderer
     * keeps the legacy per-cluster measure + drawTextRun path; disabling also drops cached row
     * pictures so a picture can never carry glyphs from the other path.
     */
    void setEmojiBatchShapingEnabledForTest(boolean enabled) {
        if (mEmojiBatchShaping == enabled) {
            return;
        }
        mEmojiBatchShaping = enabled;
        clearRowCache();
    }

    boolean isEmojiBatchShapingEnabled() {
        return mEmojiBatchShaping && mEmojiBatchShapedCache != null;
    }

    private VisualShapedGlyphCache visualShapedGlyphCacheForFrame() {
        return mHeavyCachesEnabled ? mVisualShapedGlyphCache : null;
    }

    private EmojiBatchShapedCache emojiBatchShapedCacheForFrame() {
        return mHeavyCachesEnabled ? mEmojiBatchShapedCache : null;
    }

    private boolean isEmojiBatchCacheActiveForFrame() {
        return mEmojiBatchShaping && emojiBatchShapedCacheForFrame() != null;
    }

    /**
     * Set how transparent the terminal background is, so the real device wallpaper shows
     * through it.
     *
     * @param percent 0 = opaque (feature disabled, the default and the historical behaviour),
     *                50 = maximum transparency (background alpha 128).
     */
    public void setBackgroundTransparencyPercent(int percent) {
        if (percent < 0) {
            percent = 0;
        }
        if (percent > 100) {
            percent = 100;
        }
        final int alpha = Math.round(255f * (100 - percent) / 100f);
        if (alpha == mBackgroundAlpha) {
            return;
        }
        mBackgroundAlpha = alpha;
        clearRowCache();
    }

    /**
     * Set whether the owning window has focus. The live view updates this when its window focus
     * changes and invalidates the cursor cell. Focus only changes the cursor shape/visibility,
     * which both caches validate per row for the row that owns the cursor; clean rows keep their
     * recorded pictures and runs instead of being dropped on every focus flip.
     */
    public void setFocused(boolean focused) {
        if (mFocused == focused) {
            return;
        }
        mFocused = focused;
    }

    /**
     * Drop every cached row picture. Called on lifecycle/theme transitions that can change the
     * pixels without touching the buffer's dirty bits.
     */
    public void clearRowCache() {
        if (mRowCache != null) {
            mRowCache.clear();
        }
        if (mVisualRunCache != null) {
            mVisualRunCache.clear();
        }
        // Shaped glyph caches are position-independent and shared process-wide. Dropping them
        // here would make every other session re-warm the same glyphs on tab switches, theme
        // changes and page recycling.
    }

    /**
     * Clear and release the row and visual-run tables under memory pressure or on view detach.
     * Unlike {@link #clearRowCache()}, which keeps the allocated tables for immediate reuse, this
     * also drops the table objects; the next cacheable frame recreates them lazily.
     */
    public void trimRendererCaches() {
        if (mRowCache != null) {
            mRowCache.clear();
            mRowCache = null;
        }
        if (mVisualRunCache != null) {
            mVisualRunCache.clear();
            mVisualRunCache = null;
        }
        if (supplementaryMeasures.size() > 0) {
            supplementaryMeasures.clear();
        }
        mLastVisualTextPaint = null;
        mLastVisualTextPaintSet = false;
        mLastVectorTextPaint = null;
        mLastVectorTextPaintSet = false;
    }

    /**
     * Measure text with the shared measuring Paint, which is guaranteed style-neutral.
     *
     * <p>The per-code-point advance cache is keyed by (typeface, text size) and is shared by every
     * renderer of that font, so a value stored in it must not depend on the style the Paint happens
     * to carry at the moment of the first measurement. All style bits are cleared once in the
     * constructor and the draw path clones the paint into cached vector paints instead of mutating
     * it, so the shared measuring paint stays neutral without per-measurement getter/setter calls.</p>
     */
    private float measureNeutral(char[] line, int index, int count) {
        return mTextPaint.measureText(line, index, count);
    }

    /**
     * Advance of the exact shaped run that {@link #drawRunText} is about to draw.
     *
     * <p>{@link Paint#measureText(char[], int, int)} measures the font advances, not the shaped
     * run: ligatures, kerning and context-dependent glyph substitution can change the result. The
     * cell grid is defined by shaped output, so the fitting scale must be derived from the same
     * shaped run the canvas will draw. The API used here is available from Android 6; on older
     * releases the paint has no run-advance query and the font advance is the best available
     * approximation.</p>
     */
    private float measureShapedRunWidth(char[] text, int start, int count) {
        return measureRunWidth(mTextPaint, text, start, count, false);
    }

    /**
     * Width of a run measured with the exact paint and draw API the caller will use. Cached
     * paints keep the letter spacing of the previous run, so the spacing is cleared only on a
     * cache miss, just before the native measurement; a hit returns the stored width without
     * mutating Paint state, letting the caller's own spacing update avoid a reset-then-restore
     * pair of native setter calls.
     */
    private float measureRunWidth(Paint paint, char[] text, int start, int count,
                                  boolean asciiOnly) {
        if (count <= 0) {
            return 0f;
        }
        final boolean drawText = usesDrawText(asciiOnly);
        final int skewBits;
        final int scaleXBits;
        final int textSizeBits;
        final boolean fakeBold;
        if (paint == mTextPaint) {
            skewBits = 0;
            scaleXBits = mTextPaintScaleXBits;
            textSizeBits = mTextPaintSizeBits;
            fakeBold = false;
        } else if (paint instanceof CachedVectorPaint) {
            final CachedVectorPaint cachedPaint = (CachedVectorPaint) paint;
            skewBits = cachedPaint.skewBits;
            scaleXBits = cachedPaint.scaleXBits;
            textSizeBits = cachedPaint.textSizeBits;
            fakeBold = cachedPaint.fakeBold;
        } else {
            skewBits = Float.floatToRawIntBits(paint.getTextSkewX());
            scaleXBits = Float.floatToRawIntBits(paint.getTextScaleX());
            textSizeBits = Float.floatToRawIntBits(paint.getTextSize());
            fakeBold = paint.isFakeBoldText();
        }
        // Ghostty hashes a text run by its content and style, not by its row position, so
        // identical runs at different columns or on different rows share one shaping entry.
        // Hash once: the previous get()/put() pair hashed every character twice on a miss.
        final long hash = RunAdvanceCache.hash(text, start, count, mShapingConfigHash,
            skewBits, scaleXBits, textSizeBits, fakeBold, drawText);
        final RunAdvanceCache.Entry cached = mRunAdvanceCache.get(hash, text, start, count,
            mShapingConfigHash, mTypeface, skewBits, scaleXBits, textSizeBits, fakeBold,
            drawText);
        if (cached != null) {
            return cached.width;
        }
        setPaintLetterSpacing(paint, 0f);
        final float width;
        if (drawText) {
            width = paint.measureText(text, start, count);
        } else {
            final int end = start + count;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                width = paint.getRunAdvance(text, start, end, start, end, false, end);
            } else {
                width = paint.measureText(text, start, count);
            }
        }
        mRunAdvanceCache.put(hash, text, start, count, width, mShapingConfigHash, mTypeface,
            skewBits, scaleXBits, textSizeBits, fakeBold, drawText);
        return width;
    }

    private float measureCodePoint(int codePoint, char[] line, int index, int count) {
        // ASCII is pre-measured in the constructor for both grid modes, so the common path never
        // reaches the native shaper.
        if (codePoint < TerminalConstants.Unicode.ASCII_LIMIT) {
            return asciiMeasure[codePoint];
        }

        if (bmpMeasures != null && codePoint < TerminalConstants.Unicode.BMP_LIMIT) {
            final float[] block = bmpMeasures.blockFor(codePoint);
            final int offset = codePoint & BMP_BLOCK_MASK;
            float cached = block[offset];
            if (cached == 0f && codePoint != 0) {
                cached = measureNeutral(line, index, count);
                block[offset] = cached;
            }
            return cached;
        }

        // An explicit-grid renderer has no BMP table: measuring at its fractional paint size must
        // not enter the full-size shared cache, so every remaining code point is kept per instance.
        Float cached = supplementaryMeasures.get(codePoint);
        if (cached == null) {
            cached = measureNeutral(line, index, count);
            supplementaryMeasures.put(codePoint, cached);
        }
        return cached;
    }

    /**
     * Render the terminal to a canvas, with an explicit "pixels valid" flag.
     *
     * <p>{@code pixelsValid} tells the renderer whether the surface region outside {@code dirtyRect}
     * already holds the correct terminal content. The E2 optimisation skips non-dirty rows on a
     * partial repaint because the canvas supposedly still shows their previous-frame pixels; that
     * invariant is broken whenever the canvas may have lost pixels (first frame after a surface
     * recreate, a view attach/resize, a transparent scheme change, the first frame on a newly
     * paged-in pager page, etc.). In that case the view passes {@code false} so the renderer draws
     * every visible row instead of trusting stale or absent pixels.</p>
     *
     * @param viewWidth width of the view in pixels, i.e. how far the row bands have to reach to
     *                  the right of the glyph grid. It is deliberately <em>not</em>
     *                  {@code columns * mFontWidth}: a partial repaint has to repaint the whole
     *                  band, margins included, or anything ever painted outside the grid stays
     *                  there forever. See the per-row base fill.
     */
    public final void render(TerminalRenderSource source, Canvas canvas, int topRow,
                             float xOffset, float yOffset, int viewWidth,
                             Rect dirtyRect, boolean pixelsValid) {
        render(source, canvas, topRow, xOffset, yOffset, viewWidth, dirtyRect, pixelsValid,
                false);
    }

    /**
     * Render with an explicit row-cache switch.
     *
     * <p>The live view passes {@code true}; the preview rasterizer keeps the historical overload
     * above, which passes {@code false}. Preview renderers are thread-local and reused across
     * different snapshots, so a row picture from one snapshot must never be replayed for another.</p>
     */
    public final void render(TerminalRenderSource source, Canvas canvas, int topRow,
                             float xOffset, float yOffset, int viewWidth,
                             Rect dirtyRect, boolean pixelsValid, boolean allowRowCache) {
        render(source, canvas, topRow, xOffset, yOffset, viewWidth, dirtyRect, pixelsValid,
                allowRowCache, 1f, 1f, false);
    }

    /**
     * Render with an explicit stretched-grid transform.
     *
     * <p>{@code contentScaleX}/{@code contentScaleY} map the renderer's natural cell metrics onto
     * the view's visual grid. {@code xOffset}, {@code yOffset} and {@code viewWidth} stay in
     * natural space, which is what the row cache and the row/pixel arithmetic use;
     * {@code dirtyRect} stays in view space so a partial repaint selects the rows the user can
     * actually see. {@code visualGrid} additionally tells the text pass to leave local graphics
     * alone: their cells are recorded and painted after the transform has been applied, at whole
     * visual cell boundaries.</p>
     */
    public final void render(TerminalRenderSource source, Canvas canvas, int topRow,
                             float xOffset, float yOffset, int viewWidth,
                             Rect dirtyRect, boolean pixelsValid, boolean allowRowCache,
                             float contentScaleX, float contentScaleY, boolean visualGrid) {
        render(source, canvas, topRow, xOffset, yOffset, viewWidth, dirtyRect, pixelsValid,
                allowRowCache, contentScaleX, contentScaleY, visualGrid, null);
    }

    /**
     * Render with an optional Kitty image layer.
     *
     * <p>Follows the reference renderer's layer order: base fill, {@code below_background}
     * images, cell backgrounds/selection, {@code below_text} images, cursor/glyphs/decorations,
     * and finally {@code above_text} images. The layer draws in the caller's view coordinates,
     * so the live view and the overview rasterizer share one placement pass and one geometry.</p>
     */
    public final void render(TerminalRenderSource source, Canvas canvas, int topRow,
                             float xOffset, float yOffset, int viewWidth,
                             Rect dirtyRect, boolean pixelsValid, boolean allowRowCache,
                             float contentScaleX, float contentScaleY, boolean visualGrid,
                             KittyImageLayer images) {
        render(source, canvas, topRow, xOffset, yOffset, viewWidth, dirtyRect, pixelsValid,
                allowRowCache, contentScaleX, contentScaleY, visualGrid, images, true);
    }

    /**
     * Live-view entry point carrying the per-frame heavy-cache switch. When enabled the row
     * picture, shaped-run and emoji-batch caches behave normally; when disabled every one of
     * them is bypassed for the frame.
     */
    final void renderForTerminalView(TerminalRenderSource source, Canvas canvas, int topRow,
                                     float xOffset, float yOffset, int viewWidth,
                                     Rect dirtyRect, boolean pixelsValid, boolean allowRowCache,
                                     float contentScaleX, float contentScaleY, boolean visualGrid,
                                     KittyImageLayer images, boolean drawSelection,
                                     boolean heavyCachesEnabled) {
        final boolean previous = mHeavyCachesEnabled;
        mHeavyCachesEnabled = heavyCachesEnabled;
        try {
            render(source, canvas, topRow, xOffset, yOffset, viewWidth, dirtyRect, pixelsValid,
                allowRowCache, contentScaleX, contentScaleY, visualGrid, images, drawSelection);
        } finally {
            mHeavyCachesEnabled = previous;
        }
    }

    /** Render with an optional selection switch for thumbnail/preview rasterizers. */
    public final void render(TerminalRenderSource source, Canvas canvas, int topRow,
                             float xOffset, float yOffset, int viewWidth,
                             Rect dirtyRect, boolean pixelsValid, boolean allowRowCache,
                             float contentScaleX, float contentScaleY, boolean visualGrid,
                             KittyImageLayer images, boolean drawSelection) {
        allowRowCache = allowRowCache && mHeavyCachesEnabled;
        if (!(contentScaleX > 0f) || !FiniteMath.isFinite(contentScaleX)) {
            contentScaleX = 1f;
        }
        if (!(contentScaleY > 0f) || !FiniteMath.isFinite(contentScaleY)) {
            contentScaleY = 1f;
        }
        final boolean hasBelowBackground = images != null && images.hasBelowBackground();
        final boolean hasBelowText = images != null && images.hasBelowText();
        final boolean hasImageUnderlay = hasBelowBackground || hasBelowText;
        final float imageCellWidth = mFontWidth * contentScaleX;
        final float imageCellHeight = mRenderLineSpacing * contentScaleY;
        final float imageGridLeft = xOffset * contentScaleX;
        final float imageGridTop = (mRenderLineSpacingAndAscent + yOffset) * contentScaleY;
        final KittyImageGeometry imageGeometry;
        if (images != null) {
            mImageGeometry.set(imageGridLeft, imageGridTop,
                imageGridLeft + source.getColumns() * imageCellWidth,
                imageGridTop + source.getRows() * imageCellHeight,
                imageCellWidth, imageCellHeight,
                source.getCellWidthPixels(), source.getCellHeightPixels());
            imageGeometry = mImageGeometry;
        } else {
            imageGeometry = null;
        }
        mVisualGrid = visualGrid;
        mDrawRowBackgrounds = true;
        if (hasImageUnderlay) {
            // drawImageBand() restores this entry matrix around each underlay image pass; only
            // underlay frames need the native matrix copy.
            canvas.getMatrix(mEntryCanvasMatrix);
        }
        final boolean reverseVideo = source.isReverseVideo();
        // C1: the view's scroll position can transiently point deeper than the buffer's real
        // history: the emulator switches to/from the alternate screen or clears the transcript
        // during input processing, and a draw can run before the next onScreenUpdated() clamp
        // catches up. getLineOrBlank() throws for external rows < -activeTranscriptRows (crash:
        // "extRow=-243, mScreenRows=48, mActiveTranscriptRows=0"), so clamp the requested scroll
        // offset to the live buffer before deriving the row window from it.
        final int minTopRow = -source.getActiveTranscriptRows();
        if (topRow < minTopRow) {
            topRow = minTopRow;
        }
        final int endRow = topRow + source.getRows();
        final int columns = source.getColumns();
        final int cursorCol = source.getCursorCol();
        final int cursorRow = source.getCursorRow();
        // Ghostty cursor.style priority: a disabled cursor is hidden; an unfocused window shows a
        // hollow block whenever the mode allows the cursor, even while a blink phase would hide
        // it; otherwise the requested terminal style follows the blink state as before.
        final boolean cursorEnabled = source.isCursorEnabled();
        final boolean cursorVisible;
        final int cursorShape;
        if (!cursorEnabled) {
            cursorVisible = false;
            cursorShape = source.getCursorStyle();
        } else if (!mFocused) {
            cursorVisible = true;
            cursorShape = TerminalConstants.TERMINAL_CURSOR_STYLE_BLOCK_HOLLOW;
        } else {
            cursorVisible = source.shouldCursorBeVisible();
            cursorShape = source.getCursorStyle();
        }
        final int[] palette = source.getPalette();

        // Underlay placements only cover a band of rows. Rows outside it keep the normal cached
        // row picture; only the band needs the background/image/text split. When the band covers
        // the whole viewport there is nothing left to cache, so the split path is used as-is.
        final boolean bandedUnderlay;
        if (hasImageUnderlay) {
            bandedUnderlay = images.computeUnderlayBand(imageGeometry, topRow, endRow - topRow,
                    mUnderlayBand)
                && (mUnderlayBand[0] > 0 || mUnderlayBand[1] < endRow - topRow);
        } else {
            bandedUnderlay = false;
        }
        final boolean splitForOverlay = hasImageUnderlay;
        final boolean splitNatural = splitForOverlay && !visualGrid && !bandedUnderlay;

        if (allowRowCache) {
            // A visual-grid row picture would bake rounded view coordinates into a record that is
            // reused at other scroll offsets. Keep the cache for the natural grid, where those
            // coordinates are offset-independent, and draw the stretched grid directly. Drop the
            // flag before mRowCache.prepare() so a visual frame does not hash the palette and
            // reset a row-picture cache that it will not use.
            // A row picture bakes backgrounds and glyphs into one display list, which cannot be
            // replayed on both sides of the underlay. A banded frame caches every row outside the
            // underlay band and draws only the band itself split.
            allowRowCache = !visualGrid && (!splitForOverlay || bandedUnderlay);
            if (allowRowCache) {
                if (mRowCache == null) {
                    mRowCache = new RowPictureCache();
                }
                // The palette hash is the palette alone; the cursor colour is checked per row
                // below so an OSC 12 change only re-records the row that owns the cursor.
                mRowCache.prepare(columns, reverseVideo, source.getPaletteHash(0));
            }
        }

        int renderStartRow = topRow;
        int renderEndRow = endRow; // exclusive
        if (dirtyRect != null) {
            // dirtyRect is in view coordinates. In the natural grid the row pitch is the font
            // line spacing; in the visual grid it is the scaled row height, and the grid top
            // includes the scale transform. Keep the same outward row selection in both modes.
            final float rowPitch = mVisualGrid
                ? mRenderLineSpacing * contentScaleY : mRenderLineSpacing;
            final float rowBase = mVisualGrid
                ? (mRenderLineSpacingAndAscent + yOffset) * contentScaleY
                : yOffset + mRenderLineSpacingAndAscent;
            int r0 = topRow + (int) Math.floor((dirtyRect.top - rowBase) / rowPitch);
            int r1 = topRow + (int) Math.floor((dirtyRect.bottom - 1 - rowBase) / rowPitch);
            renderStartRow = Math.max(r0, topRow);
            renderEndRow = Math.min(r1 + 1, endRow);
        }

        // N1/E3: count dirty rows once, before the row loop, because the admission decision has to
        // be the same for every row in the frame. The scan only covers the clip that will actually
        // be drawn; on a full frame that is the whole viewport. The visual grid needs the same
        // count to detect a scrollbar-only repaint, where no row is dirty but every row in the
        // clip still has to be redrawn over the old thumb.
        final boolean needsDirtyScan = allowRowCache || dirtyRect != null && pixelsValid;
        final int dirtyVisible = needsDirtyScan
            ? countDirtyRows(source, renderStartRow, renderEndRow) : 0;
        if (allowRowCache) {
            mRowCache.beginRecordBudget(dirtyVisible);
        }

        // Background. A full repaint clears the entire canvas — this is what keeps theme /
        // OSC color-scheme swaps correct. A partial repaint clears only the dirty region; the
        // framework has already clipped the canvas to it, and we bound the fill explicitly so
        // clean rows are never erased.
        final int rawBgColor = reverseVideo
            ? palette[TextStyle.COLOR_INDEX_FOREGROUND]
            : palette[TextStyle.COLOR_INDEX_BACKGROUND];
        // Only the *default* background is made translucent. Cells that explicitly set a
        // background colour (ls --color, htop, syntax highlighting) keep their own colour —
        // it is part of the program's layout and must stay readable — but it is drawn with
        // the same alpha as the default fill so that every kind of background honours the
        // configured transparency uniformly.
        final int bgColor = withBackgroundAlpha(rawBgColor);
        // E2: on a partial repaint the base fill moves into the row loop, so that only the rows
        // whose content actually changed are cleared and redrawn. Filling the whole band here would
        // erase the untouched rows in it — the canvas keeps the previous frame's pixels (the same
        // invariant the translucent SRC fill relies on), so leaving them alone is both correct and
        // cheaper.
        if (dirtyRect == null) {
            canvas.drawColor(bgColor, PorterDuff.Mode.SRC);
        }

        // Translate the whole grid so the leftover space (from glyphs that do not fit the
        // view) is split symmetrically around it. The per-run fit in drawVectorText() first
        // translates to the run's cell origin and only then scales, so it composes with this
        // translate and lands exactly on the shifted cells without any manual left/right
        // compensation.
        if (mVisualGrid) {
            canvas.getMatrix(mVisualCanvasMatrix);
        }
        canvas.save();
        if (contentScaleX != 1f || contentScaleY != 1f) {
            canvas.scale(contentScaleX, contentScaleY);
        }
        canvas.translate(xOffset, yOffset);

        ensureRunCapacity(columns);
        if (mVisualGrid) {
            ensureVisualRunCapacity(endRow - topRow);
        }

        // Right edge of the glyph grid, and the two edges of the *view*, both in post-translate
        // coordinates. The per-row base fill spans the view, not the grid.
        final float gridRight = columns * mFontWidth;
        // The canvas has been shifted by xOffset, so the view's own x = 0 and x = viewWidth sit
        // at -xOffset and viewWidth - xOffset here.
        final float viewLeft = -xOffset;
        final float viewRight = viewWidth - xOffset;
        // In the stretched grid the natural grid edge and the view edge are the same line, but
        // their float round-trip through contentScaleX can land a hair short of the framebuffer.
        // Clip to the wider natural edge so the last visual pixel column is never shaved off.
        final float clipRight = mVisualGrid ? Math.max(gridRight, viewRight) : gridRight;
        final Paint baseFillPaint = (mBackgroundAlpha >= 255) ? mBaseFillPaint : mBaseFillSrcPaint;
        // A full visual frame already received drawColor() above and never reaches a per-row
        // base-fill path, so the paint colour only needs to be installed for partial repaints.
        if (dirtyRect != null) {
            baseFillPaint.setColor(bgColor);
        }
        // E3: a partial repaint in which *no* row of the clip is dirty cannot be a content change
        // — it is the scrollbar thumb having moved (or the framework clipping a full invalidate
        // below the view bounds). Skipping every row would leave whatever was painted on top of
        // them last frame (the old thumb) on the canvas, and covering the band with the background
        // colour instead would erase the glyphs that live under the thumb — the grid spans the
        // full view width. The only correct answer is to re-render the rows. The up-front scan
        // above already answers this, so no second pass over the rows is needed.
        final boolean forceDraw = dirtyRect != null && pixelsValid && dirtyVisible == 0;

        // Vertical extent of the glyph grid in post-translate coordinates, with one line of slack at
        // each end so a glyph that overhangs its cell — every box-drawing and block-element run —
        // is still inside the clip. The slack is what keeps a frame of █ or ┏━ looking like one
        // piece instead of a stack of separate cells.
        final float gridTop = mRenderLineSpacingAndAscent - mRenderLineSpacing;
        final float gridBottom = mRenderLineSpacingAndAscent
            + (endRow - topRow) * mRenderLineSpacing + mRenderLineSpacing;

        // Visual metrics for the local-graphics pass. The renderer works in natural coordinates;
        // these map a recorded cell to the view after the caller's scale transform.
        final float visualCellWidth = mFontWidth * contentScaleX;
        final float visualRowHeight = mRenderLineSpacing * contentScaleY;
        final float visualGridLeft = xOffset * contentScaleX;
        final float visualGridTop = (mRenderLineSpacingAndAscent + yOffset) * contentScaleY;

        // The text layer uses natural glyph outlines and only borrows the visual grid's origin
        // and pitch. No axis scales the font: extra horizontal room becomes letter spacing and
        // extra vertical room becomes leading around the line box. A preview whose cells are
        // smaller than the preferred font fits the font size before calling the renderer.
        mVisualTextCellWidth = visualCellWidth;
        mVisualTextUnstyledSpacing = visualLetterSpacing(visualCellWidth, mFontWidth,
            mTextSizePx);
        mVisualTextUnstyledExtra = visualCellWidth - mFontWidth;
        mVisualTextOverlineShift = (visualRowHeight - mRenderLineSpacing) * 0.5f;
        mVisualTextGridLeft = visualGridLeft;
        mVisualTextGridTop = visualGridTop;
        mVisualTextRowHeight = visualRowHeight;
        // The visual text pass installs its own matrix, so it cannot reuse the natural-coordinate
        // row clip. These are the same extents as gridTop/gridBottom, expressed in view pixels:
        // one line of slack at each end keeps tall glyphs and block art inside the clip.
        final int visualClipTop = Math.round(visualGridTop - visualRowHeight);
        final int visualClipBottom = Math.round(visualGridTop
            + Math.max(0, endRow - topRow) * visualRowHeight + visualRowHeight);
        final int visualClipRight = Math.round(Math.max(
            visualGridLeft + columns * visualCellWidth, viewWidth * contentScaleX));

        // P0: the clip is constant for the whole frame. On a full repaint the base fill is
        // drawColor() above, so it is safe to install the clip once instead of once per row.
        // A partial repaint must keep the base fill outside the clip (it has to reach the view
        // margins), so those rows still install their own clip around the direct path.
        final boolean fullFrame = dirtyRect == null;
        if (fullFrame) {
            canvas.save();
            canvas.clipRect(0f, gridTop, clipRight, gridBottom);
        }

        // Local image layers in the reference order: base fill, below_background images,
        // explicit cell backgrounds/selection, below_text images, cursor/glyphs, above_text.
        // A partial repaint fills its dirty row bands first; that base fill must happen before
        // the below_background image, otherwise it would erase the image in the repainted rows.
        if (mVisualGrid) {
            prepareVisualColumnBoundaries(columns, visualGridLeft, visualCellWidth);
            prepareVisualRowBoundaries(endRow - topRow, visualGridTop, visualRowHeight,
                visualCellWidth);
            if (dirtyRect != null) {
                renderVisualBaseFill(source, canvas, topRow, endRow, renderStartRow,
                    renderEndRow, dirtyRect, pixelsValid, forceDraw, baseFillPaint);
            }
        } else if (splitNatural || bandedUnderlay) {
            final int bandFirstRow = bandedUnderlay ? topRow + mUnderlayBand[0] : topRow;
            final int bandLastRow = bandedUnderlay ? topRow + mUnderlayBand[1] : endRow;
            renderNaturalBaseFill(canvas, topRow, endRow, bandFirstRow, bandLastRow,
                renderStartRow, renderEndRow, dirtyRect, baseFillPaint, viewLeft, viewRight);
        }

        // Ghostty draws images below cell backgrounds right after the base fill. The explicit
        // cell backgrounds and selection in the pre-pass below then cover them; default-background
        // cells leave the base visible and let the image show. The cursor is painted later,
        // after below_text, together with the glyph pass.
        if (hasBelowBackground) {
            drawImageBand(canvas, images, imageGeometry, topRow,
                ScreenSnapshot.ImagePlacement.LAYER_BELOW_BACKGROUND);
        }

        // VTE paints all cell backgrounds before any glyph. Do the same for the stretched grid:
        // this pre-pass owns the explicit cell colours and selection; cursor rectangles and text
        // are drawn later, after below_text images.
        if (mVisualGrid) {
            mVisualLastTextRow = -1;
            renderVisualBackgrounds(source, canvas, topRow, endRow, renderStartRow,
                renderEndRow, columns, cursorRow, cursorVisible, cursorCol, cursorShape,
                drawSelection, reverseVideo, palette, rawBgColor, dirtyRect, pixelsValid,
                forceDraw);
        } else if (splitNatural || bandedUnderlay) {
            // The natural grid normally interleaves background and glyphs per row. Split it so
            // negative-z images can sit between the two layers, matching the reference renderer.
            // A banded frame pre-paints only the rows the underlay covers.
            final int bandFirstRow = bandedUnderlay ? topRow + mUnderlayBand[0] : topRow;
            final int bandLastRow = bandedUnderlay ? topRow + mUnderlayBand[1] : endRow;
            renderNaturalBackgrounds(source, canvas, topRow, endRow, bandFirstRow, bandLastRow,
                renderStartRow, renderEndRow, columns, cursorRow, cursorVisible, cursorCol,
                cursorShape, drawSelection, reverseVideo, palette, rawBgColor);
        }

        if (hasBelowText) {
            drawImageBand(canvas, images, imageGeometry, topRow,
                ScreenSnapshot.ImagePlacement.LAYER_BELOW_TEXT);
        }

        // Ghostty paints the cursor in the cell_text pipeline, so it covers below_text images
        // and stays below the glyphs. The stretched-grid background pass deferred it here.
        // Rows at or below the last vector-text row have no text drawn after their minifont in
        // this frame. Their cached minifont spans are replayed at frame end instead of switching
        // the matrix per row; rows above it keep the immediate text-then-minifont sequence. B3:
        // the background pre-pass already recorded the last such row while it stored the runs.
        // Every visual text, cursor and minifont draw uses the same visual matrix, and the grid
        // clip is constant for the frame, so install both once for the whole text pass instead
        // of save/setMatrix/clip/restore per row. The cursor stays outside the clip so a bar at
        // column 0 keeps the half of its stroke that spills left of the grid; minifonts lie
        // inside the row slack, so the shared clip is equivalent for them.
        final int lastVisualTextRow = mVisualGrid ? mVisualLastTextRow : -1;
        final int visualBatchStartIndex = Math.max(0, lastVisualTextRow - topRow);
        if (mVisualGrid) {
            canvas.save();
            canvas.setMatrix(mVisualCanvasMatrix);
            if (cursorVisible
                    && cursorShape != TerminalConstants.TERMINAL_CURSOR_STYLE_BLOCK_HOLLOW
                    && cursorRow >= topRow && cursorRow < endRow
                    && cursorRow >= renderStartRow && cursorRow < renderEndRow) {
                drawVisualFrameCursor(canvas, cursorRow - topRow);
            }
            if (dirtyRect != null) {
                canvas.clipRect(0, visualClipTop, visualClipRight, visualClipBottom);
            }
            beginVisualMinifontFrame();
        }

        // The split background pass already painted every row band and cell fill; the text half
        // must not draw them again over the underlay.
        mDrawRowBackgrounds = !splitNatural;
        if (mVisualGrid) {
            // Dedicated visual text loop: the background pre-pass already stored each row's
            // entry and the row range is already clipped to the dirty region, so there is no
            // need to compute natural row offsets, underlay bands, cursor/selection state or
            // row-picture cache keys for skipped rows.
            for (int row = renderStartRow; row < renderEndRow; row++) {
                final int visualRowIndex = row - topRow;
                final VisualRunCacheEntry entry = mVisualRowEntries[visualRowIndex];
                if (entry == null) {
                    continue;
                }
                if (entry.hasVectorText) {
                    mVisualTextBaseline = visualBaseline(
                        mVisualTextGridTop + visualRowIndex * mVisualTextRowHeight,
                        mVisualTextRowHeight, mRenderLineSpacing, mRenderAscent);
                    drawStoredVisualTextRuns(canvas, mVisualRowLines[visualRowIndex], entry);
                }
                if (entry.minifontGlyphCount > 0 && row < lastVisualTextRow) {
                    drawVisualMinifontRow(canvas, entry,
                        mVisualRowBoundaries[visualRowIndex],
                        mVisualRowBoundaries[visualRowIndex + 1]);
                }
            }
        } else {
            // Partial repaint: visit only rows that intersect the dirty render window.
            // heightOffset starts from the absolute row position so the y-coordinate stays
            // identical to the whole-viewport loop.
            final int startRow = Math.max(topRow, renderStartRow);
            final int stopRow = Math.min(endRow, renderEndRow);
            float heightOffset = mRenderLineSpacingAndAscent
                + (startRow - topRow) * mRenderLineSpacing;
            // Cached row pictures replay at a fixed offset from rowTop. Consecutive cache hits
            // share one save/restore and translate only by the pitch advance between pictures,
            // avoiding two canvas state calls per cached row on a full or sparse frame.
            boolean cachedBatchOpen = false;
            float cachedBatchTop = 0f;
            final int cursorOverrideColor = allowRowCache ? source.getCursorOverrideColor() : 0;
            for (int row = startRow; row < stopRow; row++) {
                heightOffset += mRenderLineSpacing;
                final int viewportRow = row - topRow;
                final boolean rowInUnderlayBand = bandedUnderlay
                    && viewportRow >= mUnderlayBand[0] && viewportRow < mUnderlayBand[1];

                // E2: skip rows whose content did not change. The pixels they show are still the
                // ones from the previous frame, so neither the base fill nor any glyph is needed.
                // The cursor is not part of the row's content, so the view marks the old and new
                // cursor rows dirty itself when the cursor moves. A full frame without the
                // row-picture cache never consults the dirty bit: every visible row is drawn.
                final boolean rowDirty = (allowRowCache || dirtyRect != null)
                    && source.isRowDirty(row);
                if (!splitNatural && dirtyRect != null && pixelsValid && !forceDraw
                        && !rowDirty) {
                    continue;
                }

                final float rowTop = heightOffset - mRenderLineSpacing;
                // F1/F4: full repaints are covered by drawColor(); partial repaints must fill the
                // whole view band, margins included, before the glyph grid is clipped. The banded
                // underlay pre-pass already filled its own rows.
                if (dirtyRect != null && !splitNatural && !rowInUnderlayBand) {
                    if (cachedBatchOpen) {
                        canvas.restore();
                        cachedBatchOpen = false;
                    }
                    canvas.drawRect(viewLeft, rowTop, viewRight, heightOffset, baseFillPaint);
                }

                final int cursorX = (row == cursorRow && cursorVisible) ? cursorCol : -1;
                int selx1 = drawSelection ? source.getSelectionStartCol(row) : -1;
                int selx2 = drawSelection ? source.getSelectionEndCol(row) : -1;
                if (selx1 < 0 || selx2 < 0) {
                    selx1 = -1;
                    selx2 = -1;
                }

                final TerminalRow lineObject = source.getLineOrBlank(row);
                final boolean blankRow = lineObject.isBlankAndUniform();
                final long rowCacheKey = allowRowCache && !blankRow && !rowInUnderlayBand
                    ? RowPictureCache.keyFor(lineObject, columns, cursorX, cursorShape,
                        cursorOverrideColor, selx1, selx2)
                    : 0L;

                RowPictureCache.Entry cached = null;
                if (allowRowCache && !blankRow && !rowDirty && !rowInUnderlayBand) {
                    cached = mRowCache.get(rowCacheKey);
                    if (cached != null && mRowCache.matches(cached, lineObject, columns, cursorX,
                            cursorShape, selx1, selx2, cursorOverrideColor)) {
                        final float pictureTop = rowTop - mRenderLineSpacing;
                        if (!cachedBatchOpen) {
                            // record() shifts the row down by one line so the picture's clip
                            // starts at y=0 and still leaves a full line of overhang above it.
                            canvas.save();
                            canvas.translate(0f, pictureTop);
                            cachedBatchOpen = true;
                        } else {
                            canvas.translate(0f, pictureTop - cachedBatchTop);
                        }
                        cachedBatchTop = pictureTop;
                        mRowCache.drawTranslated(canvas, cached);
                        continue;
                    }
                }
                if (cachedBatchOpen) {
                    canvas.restore();
                    cachedBatchOpen = false;
                }

                // E2: the dirty bit is dropped only after the row is known to be rendered. On a
                // full frame the view clears the whole pending set after a successful frame.
                if (dirtyRect != null) {
                    source.clearRowDirty(row);
                }

                // N1 cache admission. A dirty row is recorded only while the frame is sparse; when
                // many rows changed at once, recording all of them would cost more than the direct
                // draw and would recreate the full-screen cache-fill spike. Clean rows may still
                // fill the cache, but only up to the per-frame budget. Dirty records are bounded
                // by the dirty gate, clean records by the budget; together they cap the frame at
                // 16. A row inside the underlay band is never recorded: its picture would bake the
                // layer order this frame is drawing around the image.
                final boolean cacheableRow = allowRowCache && !blankRow && !rowInUnderlayBand;
                final boolean recordThisRow = cacheableRow && mRowCache.shouldRecordRow(rowDirty);

                // The banded pre-pass painted the band's fills; the text half must not repeat
                // them.
                mDrawRowBackgrounds = !splitNatural && !rowInUnderlayBand;
                if (recordThisRow) {
                    if (cached == null) {
                        cached = mRowCache.createEntry();
                    }
                    mRowCache.record(cached, source, lineObject, columns, cursorX,
                            selx1, selx2, cursorShape, cursorOverrideColor, reverseVideo,
                            palette, rawBgColor, mRenderLineSpacing, mFontWidth,
                            mRowPictureRenderer);
                    if (mEmojiBatchSeenInRow) {
                        // The row holds a pending emoji batch recorded on this frame. Replaying
                        // its recorded picture once is pixel-equivalent to drawing the row
                        // again, but the picture must not enter the cache: it froze the legacy
                        // drawTextRun call and the batch would never promote. Draw it, drop the
                        // entry, and let the next frame promote the batch before recording.
                        mRowCache.draw(canvas, cached, rowTop, mRenderLineSpacing);
                        mRowCache.remove(rowCacheKey, cached);
                    } else {
                        mRowCache.put(rowCacheKey, cached);
                        mRowCache.draw(canvas, cached, rowTop, mRenderLineSpacing);
                        mRowCache.onRowRecorded(rowDirty);
                    }
                } else {
                    if (dirtyRect != null) {
                        canvas.save();
                        canvas.clipRect(0f, gridTop, clipRight, gridBottom);
                    }
                    renderRow(canvas, source, lineObject, columns, cursorX, selx1, selx2,
                            cursorShape, reverseVideo, palette, rawBgColor, heightOffset, true);
                    if (dirtyRect != null) {
                        canvas.restore();
                    }
                }
            }
            if (cachedBatchOpen) {
                canvas.restore();
            }
        }

        mDrawRowBackgrounds = true;
        if (mVisualGrid) {
            flushVisualMinifontBatch(canvas, visualBatchStartIndex);
            releaseVisualFrameEntries();
            endVisualMinifontFrame();
            if (cursorVisible && cursorShape == TerminalConstants.TERMINAL_CURSOR_STYLE_BLOCK_HOLLOW
                    && cursorRow >= topRow && cursorRow < endRow
                    && cursorRow >= renderStartRow && cursorRow < renderEndRow) {
                drawVisualHollowCursor(canvas, cursorRow - topRow);
            }
            canvas.restore();
        }

        if (fullFrame) {
            canvas.restore();
        }

        canvas.restore();

        if (images != null) {
            images.drawOverlay(canvas, imageGeometry, topRow);
        }

        // E2: the per-row dirty set is dropped incrementally as each visible row is drawn.
        // Rows that were dirty but outside the clip keep their bit and are redrawn when they
        // scroll back into view; dropping the whole pending set up-front would lose those bits if
        // the view forced a full draw into a partial clip while the surface was still "unknown",
        // so the global clearDirtyState() lives in the view, called only after a real
        // full-frame draw.
    }

    /**
     * Natural-grid half of the image-underlay split: paints explicit cell backgrounds and
     * selection, but no cursor or glyphs. The main loop then draws the cursor and text.
     * Base fills ran earlier, before {@code below_background} images.
     *
     * <p>Only rows in {@code [bandFirstRow, bandLastRow)} are painted. A band that covers the
     * whole viewport passes the full range (the unsplit-underlay frame); a narrower band lets the
     * other rows keep their cached row pictures.</p>
     */
    private void renderNaturalBackgrounds(TerminalRenderSource source, Canvas canvas, int topRow,
                                          int endRow, int bandFirstRow, int bandLastRow,
                                          int renderStartRow, int renderEndRow,
                                          int columns, int cursorRow, boolean cursorVisible,
                                          int cursorCol, int cursorShape, boolean drawSelection,
                                          boolean reverseVideo, int[] palette, int rawBgColor) {
        mDrawRowBackgrounds = true;
        // Only the intersection of the dirty render window and the underlay band is
        // painted. Starting there also keeps the partial-repaint cost proportional to
        // the damaged rows instead of the viewport height.
        final int startRow = Math.max(topRow, Math.max(renderStartRow, bandFirstRow));
        final int stopRow = Math.min(endRow, Math.min(renderEndRow, bandLastRow));
        float heightOffset = mRenderLineSpacingAndAscent
            + (startRow - topRow) * mRenderLineSpacing;
        for (int row = startRow; row < stopRow; row++) {
            heightOffset += mRenderLineSpacing;
            final int cursorX = (row == cursorRow && cursorVisible) ? cursorCol : -1;
            int selx1 = drawSelection ? source.getSelectionStartCol(row) : -1;
            int selx2 = drawSelection ? source.getSelectionEndCol(row) : -1;
            if (selx1 < 0 || selx2 < 0) {
                selx1 = -1;
                selx2 = -1;
            }
            final TerminalRow lineObject = source.getLineOrBlank(row);
            renderRow(canvas, source, lineObject, columns, cursorX, selx1, selx2, cursorShape,
                reverseVideo, palette, rawBgColor, heightOffset, false);
        }
    }

    private void drawImageBand(Canvas canvas, KittyImageLayer images,
                               KittyImageGeometry geometry, int renderTopRow, int layer) {
        canvas.save();
        canvas.setMatrix(mEntryCanvasMatrix);
        try {
            if (layer == ScreenSnapshot.ImagePlacement.LAYER_BELOW_BACKGROUND) {
                images.drawBelowBackground(canvas, geometry, renderTopRow);
            } else if (layer == ScreenSnapshot.ImagePlacement.LAYER_BELOW_TEXT) {
                images.drawBelowText(canvas, geometry, renderTopRow);
            }
        } finally {
            canvas.restore();
        }
    }

    /**
     * Whether a full-width row damage rectangle was cut down by an ancestor before this frame.
     *
     * <p>Row damage is always invalidated across the whole width, but an ancestor (the session
     * pager translates its pages while a swipe settles, and its elastic spring can leave a page
     * a few pixels off-centre) may clip the canvas horizontally. Drawing such a frame updates
     * only the visible part of the dirty rows; treating it as complete would clear their dirty
     * bits and strand the clipped-off strips with the previous frame's pixels. Overlay damage
     * (scrollbar band, cursor cell) is intentionally narrower and must not trigger recovery.</p>
     */
    static boolean fullWidthDamageWasClipped(boolean fullClip, boolean pendingFullWidthDamage,
                                             int clipLeft, int clipRight, int viewWidth) {
        return !fullClip && pendingFullWidthDamage
            && (clipLeft > 0 || clipRight < viewWidth);
    }

    /** N1: count dirty rows in the clip that this frame will actually draw. */
    private static int countDirtyRows(TerminalRenderSource source, int startRow, int endRow) {
        int count = 0;
        for (int row = startRow; row < endRow; row++) {
            if (source.isRowDirty(row)) {
                count++;
            }
        }
        return count;
    }

    /**
     * Draw one terminal row at {@code heightOffset}, without installing a clip.
     *
     * <p>The frame loop owns the full-frame clip; a partial repaint installs the grid clip
     * around this call, and the row-picture path records the row into its own clipped
     * picture.</p>
     */
    private void renderRow(Canvas canvas, TerminalRenderSource source, TerminalRow lineObject,
                           int columns, int cursorX, int selx1, int selx2, int cursorShape,
                           boolean reverseVideo, int[] palette, int rawBgColor,
                           float heightOffset, boolean drawText) {
        // Reset before the blank-row fast path below: that path returns without building runs, and
        // the visual pre-pass still records this row's (empty) run list from these fields.
        mRunCount = 0;
        mRunHasVectorText = false;
        mRunCursorIndex = -1;
        mRunCursorCount = 0;
        mEmojiBatchSeenInRow = false;
        // Cell metrics are frame-constant; keep them in locals across the per-cell scan so the
        // hot loop does not reload the renderer fields on every cell.
        final float fontWidth = mFontWidth;
        final float fontWidth2 = mFontWidth2;
        final float fontWidthTolerance = mFontWidthTolerance;
        // The stretched-grid background pre-pass calls renderRow() with drawText=false: it needs
        // the same complete run list the text pass will replay, while still painting no glyphs.
        // The natural direct path and the row-picture recorder pass drawText=true.
        final char[] line = lineObject.mText;
        // This is a Java-char count, not a column count: a BMP-wide character
        // uses two columns but one char. The column loop still finishes exactly
        // at `columns` for a well-formed row; the tail guard below is defensive
        // in case a malformed row runs out of text first.
        final int charsUsedInLine = lineObject.getSpaceUsed();
        // G2: the row-wide flag the tail pre-scan and the combining-char eater both consult.
        final boolean rowHasComplexChars = lineObject.hasNonOneWidthOrSurrogateChars();
        // Snapshot-backed rows carry the backend's own cell boundaries and display widths. The
        // Java width tables cannot reproduce UAX #29 / Ghostty's two-cell grapheme cap (for
        // example a Devanagari base plus a spacing matra is one wide native cell), so complex
        // rows must render from that layout instead of re-segmenting the packed text.
        final boolean rowHasCellLayout = rowHasComplexChars && lineObject.hasCellLayout();
        // Cached once so the per-run emoji geometry check below does not call into the row for
        // every emoji cell of a dense emoji line.
        final int rowNativeColumns = rowHasCellLayout ? lineObject.getColumns() : 0;

        // T8 ("tail-run"): for plain rows, find the first column of the blank tail before the
        // main column loop, so the loop can run in a cheaper "tail mode" from that column on.
        // Every cell in the tail is ' ' with WcWidth 1, which skips the WcWidth table
        // lookup, the isHighSurrogate branch, the code-point decode and the per-cell
        // measureText — the four biggest per-cell costs in the hot loop. The pre-scan is a true
        // char compare only when one char == one column (no wide, no surrogate, no
        // combining), so the fast path is gated on `!mHasNonOneWidthOrSurrogateChars`;
        // other rows walk all `columns` cells the same as today.
        int tailStartCol = columns;
        boolean spaceMismatch = false;
        if (!rowHasComplexChars) {
            int c = columns - 1;
            while (c >= 0 && line[c] == ' ') {
                c--;
            }
            tailStartCol = c + 1;
            if (tailStartCol < columns) {
                // The tail-mode assumption "measured(' ') == mFontWidth" must hold, otherwise
                // the tail run's measured width would be wrong. The ASCII table already stores
                // that exact comparison for every one-column ASCII cell, including ' '.
                spaceMismatch = asciiMismatch[' '];
                if (spaceMismatch) {
                    tailStartCol = columns;
                } // disable tail mode this row
            }
        }

        // A2 fast path: a row that is nothing but spaces under a single uniform style, with no
        // cursor and no selection, has no glyph to draw — the only thing it can contribute to
        // the frame is a background rectangle when that style paints a non-default background.
        // Skipping the run split saves the per-column wcwidth + measure work and the
        // drawTextRun() of `columns` blanks. This is the common case for the empty rows below
        // the prompt, for cleared regions and for the tail of the alternate screen.
        if (cursorX < 0 && selx1 < 0 && selx2 < 0 && lineObject.isBlankAndUniform()) {
            final long uniformStyle = lineObject.getStyle(0);
            {
                // Underline and strike-through are text decorations: drawTextRun() paints them
                // across blank cells too, so a decorated row of spaces is *not* blank on screen
                // and must go through the normal path.
                final int effect = TextStyle.decodeEffect(uniformStyle);
                if ((effect & PAINTED_DECORATION_MASK) == 0) {
                    resolveRunColors(uniformStyle, effect, reverseVideo, palette, mColorOut);
                    final int backColor = mColorOut[1];
                    final int backgroundMode = backColor == rawBgColor
                        ? RUN_BG_NONE : RUN_BG_TRANSLUCENT;
                    if (backgroundMode != RUN_BG_NONE) {
                        if (!mVisualGrid) {
                            if (mDrawRowBackgrounds) {
                                canvas.drawRect(0f,
                                    heightOffset - mRenderLineSpacingAndAscent + mRenderAscent,
                                    columns * fontWidth, heightOffset,
                                    bgFillPaint(backColor));
                            }
                            return;
                        }
                        // Visual grid: fall through to the run builder. The cached run list must
                        // carry this background, otherwise a cache hit replays zero runs and the
                        // next full or partial frame drops the colour back to the base fill.
                    } else {
                        return;
                    }
                }
            }
        }

        // G3's maintained uniform-suffix bound also gives the common fully uniform row a
        // constant style and underline colour: read them once instead of per cell.
        final int styleUniformFrom = lineObject.getStyleUniformFromColumn();
        final boolean rowUniformStyle = columns > 0 && styleUniformFrom == 0;
        final long rowUniformStyleValue = rowUniformStyle ? lineObject.getStyle(0) : 0L;
        final int rowUniformUnderlineColor = rowUniformStyle
            ? resolveUnderlineColor(lineObject, 0, rowUniformStyleValue, palette) : 0;

        // G3: everything from `g3Start` to the right edge is provably
        //   · a blank (' ') cell — the T8 pre-scan above,
        //   · one char wide — the row has no wide/surrogate/combining char,
        //   · under one single style — TerminalRow's maintained uniform-suffix bound,
        //   · and outside the cursor and the selection.
        // So it is exactly one run and the loop can stop there: emitting it directly replaces
        // `columns - g3Start` iterations of getStyle/cursor/selection/run-break bookkeeping
        // with two addRun() calls. This is the difference between "the tail is cheap" (T8) and
        // "the tail is free". Measured on the render scan stand: 16.6 -> 5.6 µs/frame with the
        // ASCII path. The bound is only ever an over-estimate, so when in doubt the whole
        // optimisation simply does not fire and the row is walked as before.
        int g3Start = columns;
        if (tailStartCol < columns) {
            final int candidate = (styleUniformFrom > tailStartCol)
                ? styleUniformFrom : tailStartCol;
            // A cursor or a selection inside the tail would have to split it, so bail out
            // instead — correctness before speed, and both are rare. selx2 is the inclusive
            // end column of this row's selection, so selx2 < candidate means the tail is clear.
            if (candidate < columns && cursorX < candidate && selx2 < candidate) {
                g3Start = candidate;
            }
        }
        final int lastColumn = (g3Start < columns) ? g3Start : columns;

        // Nothing drawn for this row may paint outside the glyph grid's columns.
        //
        // The metrics the renderer works from are a per-code-point sum (see measureCodePoint),
        // but canvas.drawTextRun() runs the real shaper: Devanagari conjuncts, emoji ZWJ
        // sequences and the dotted circle substituted for a mark with no base all make the
        // shaped advance differ from that sum, and a run that ends at the last column is then
        // free to paint past gridRight. Because the view's damage rects are row bands, such a
        // pixel is never in any of them, so a partial repaint replaces it never and the glyph
        // stays on screen until the next full repaint — or, when the rows below it are skipped
        // as clean, not even that. The caller installs exactly one clip for the row: the frame
        // clip on a full repaint, a per-row clip on a partial direct draw, or the local clip
        // inside a cached Picture. That makes the guarantee unconditional for every draw,
        // including the ones with no metrics at all.
        //
        // The vertical extent is deliberately wider than the row's own band. Box-drawing and
        // block-element glyphs (█ ▀ ▄ █ ┃ ┏) are drawn by the font tall enough to reach slightly
        // into the rows above and below, and that overhang is what makes a frame or a filled bar
        // look continuous instead of striped: a full block covers the baseline area of its cell
        // and a little past it, so consecutive cells meet. Clipping to [rowTop, heightOffset]
        // shaved that overhang off and left a 1 px line of background between every pair of
        // rows — measured at exactly one pixel, repeating at the row pitch, across every frame
        // in the terminal. Horizontal containment is what the damage model needs; vertical
        // containment is not, and rows legitimately overlap.
        // The run state was already reset before the blank-row fast path; reaching this point
        // means that path did not return, so the fields are still zero.
        // A real encoded style is never negative, so this forces the first column to start a run
        // even for an all-default row. Without it a style word of 0 would leave lastRunStartColumn
        // at -1 and the final addRun() below would emit a bogus run starting one column left.
        long lastRunStyle = -1L;
        int lastRunEffect = 0;
        int lastRunUnderlineColor = 0;
        boolean lastRunInsideCursor = false;
        boolean lastRunInsideSelection = false;
        int lastRunStartColumn = -1;
        int lastRunStartIndex = 0;
        boolean lastRunFontWidthMismatch = false;
        boolean lastRunBlockFill = false;
        boolean lastRunEmojiCluster = false;
        // Geometry guard replacing the old markBatchableVisualEmojiSpans() cluster walk:
        // true while the current emoji run is known to be exactly one native/Java cluster,
        // matching what visualClusterSpan() would return for the run's range.
        boolean lastRunEmojiGeometry = false;
        boolean lastRunAsciiOnly = true;
        boolean lastRunAllSingleColumn = true;
        boolean lastRunMinifont = false;
        // Non-zero while the current minifont run consists of one shade/full-block code point.
        int lastRunMinifontUniform = 0;
        // A3: scale factor (measured / expected) of the current run's mismatched glyphs, -1 = none.
        float lastRunMismatchRatio = -1.f;
        int currentCharIndex = 0;
        float measuredWidthForRun = 0.f;
        // F0: char index just past the last non-space code point seen in the current run, and
        // the two reasons a run must keep its trailing blanks.
        int runContentEnd = 0;
        int runContentColumn = 0;
        boolean runHasCombining = false;
        boolean lastRunNoTrim = false;
        // Previous cell's code point, used to split the "bad" fl/fi/st pairs exactly like
        // Ghostty's run iterator does so ordinary word ligatures never form inside the text.
        int previousCodePoint = 0;
        final boolean hasCursor = cursorX >= 0;
        // selx1/selx2 are the per-row inclusive selection range from the terminal snapshot;
        // selx2 >= 0 is the reliable "row is selected" marker.
        final boolean hasSelection = selx2 >= 0;

        for (int column = 0; column < lastColumn; ) {
            final boolean inTail = column >= tailStartCol;
            // Defensive tail for a malformed row whose Java-char text ends
            // before its columns do. Without this, clusterEnd()/clusterWidth()
            // would be called at the limit and make zero progress, spinning on
            // the last cell forever.
            final boolean textExhausted = currentCharIndex >= charsUsedInLine;
            final boolean tailCell = inTail || textExhausted;
            char charAtIndex;
            int charsForCodePoint;
            final int codePoint;
            int codePointWcWidth;
            final float measuredCodePointWidth;
            // Resolved once per cell and reused for the minifont decision below. The old path
            // asked Minifont.handles() again after already using it to skip text measurement.
            boolean localGraphic = false;
            // Only the complex-row branch can produce a cluster longer than its base code point.
            // ASCII, BMP non-surrogate and surrogate-pair cells are known to be exact here, so
            // the hot loop no longer calls Character.charCount() again after decoding.
            boolean clusterHasContinuation = false;
            // For complex rows this is resolved once per cell below; the visual-grid width
            // branch and the run builder both need it, so neither re-queries the emoji tables.
            boolean emojiCluster = false;
            if (tailCell) {
                charAtIndex = ' ';
                charsForCodePoint = 1;
                codePoint = ' ';
                codePointWcWidth = 1;
                measuredCodePointWidth = fontWidth;
            } else {
                charAtIndex = line[currentCharIndex];
                if (rowHasCellLayout) {
                    final int cellLayout = lineObject.getCellLayout(column);
                    final int cellLength = cellLayout >>> 16;
                    final int cellWidth = cellLayout & 0xFF;
                    if (cellWidth <= 0 || cellLength <= 0) {
                        // Spacer cell with no packed text: paint one blank column without
                        // consuming the next cell's characters.
                        charAtIndex = ' ';
                        charsForCodePoint = 0;
                        codePoint = ' ';
                        codePointWcWidth = 1;
                        measuredCodePointWidth = fontWidth;
                    } else {
                        // Compare the already loaded first char first: wide CJK and emoji cells
                        // have cellLength > 1 too, and only all-space cells need the full walk.
                        final boolean wideBlankCell = cellLength > 1 && charAtIndex == ' '
                            && isAllSpaces(line, currentCharIndex, cellLength);
                        final boolean isHighSurrogate =
                            !wideBlankCell && Character.isHighSurrogate(charAtIndex);
                        codePoint = isHighSurrogate
                            ? Character.toCodePoint(charAtIndex, line[currentCharIndex + 1])
                            : charAtIndex;
                        charsForCodePoint = cellLength;
                        codePointWcWidth = cellWidth;
                        // Wide blank cells carry only spaces, which are neither Emoji nor
                        // Extended_Pictographic; skip the Unicode table probes for them.
                        emojiCluster = !wideBlankCell
                            && isEmojiCluster(codePoint, codePointWcWidth);
                        if (wideBlankCell) {
                            // A wide blank/placeholder cell carries one space per display
                            // column. It is trailing blank content, not a multi-char cluster:
                            // skip neutral measurement and keep it off the combining path.
                            clusterHasContinuation = false;
                            measuredCodePointWidth = cellWidth * fontWidth;
                        } else {
                            clusterHasContinuation = charsForCodePoint > (isHighSurrogate ? 2 : 1);
                            if (clusterHasContinuation) {
                                if (mVisualGrid && emojiCluster) {
                                    // The visual cluster walk measures the exact shaped run only
                                    // when it draws; classification needs no native measurement.
                                    measuredCodePointWidth = fontWidth2;
                                } else {
                                    measuredCodePointWidth =
                                        measureNeutral(line, currentCharIndex, charsForCodePoint);
                                }
                            } else if (charAtIndex < TerminalConstants.Unicode.ASCII_LIMIT) {
                                measuredCodePointWidth = asciiMeasure[charAtIndex];
                            } else {
                                localGraphic = Minifont.handles(codePoint);
                                if (localGraphic) {
                                    measuredCodePointWidth = 0f;
                                } else if (mVisualGrid && emojiCluster) {
                                    measuredCodePointWidth = fontWidth2;
                                } else {
                                    measuredCodePointWidth = measureCodePoint(codePoint, line,
                                        currentCharIndex, charsForCodePoint);
                                }
                            }
                        }
                    }
                } else if (rowHasComplexChars) {
                    // A row with any wide/zero-width/surrogate code point may
                    // hold emoji sequences. Measure the whole grapheme cluster
                    // as one cell slot instead of walking its code points and
                    // letting the combining-char eater hide the mismatch.
                    // A printable ASCII cell followed by printable ASCII or the end of the text is
                    // provably the exact one-char cluster clusterEndAndWidth() reports, without a
                    // helper call or code-point/width table probe.
                    if (charAtIndex >= ' ' && charAtIndex < 0x7f
                            && (currentCharIndex + 1 >= charsUsedInLine
                                || (line[currentCharIndex + 1] >= ' '
                                    && line[currentCharIndex + 1] < 0x7f))) {
                        codePoint = charAtIndex;
                        charsForCodePoint = 1;
                        codePointWcWidth = 1;
                        clusterHasContinuation = false;
                    } else {
                        final boolean isHighSurrogate = Character.isHighSurrogate(charAtIndex);
                        codePoint = isHighSurrogate
                            ? Character.toCodePoint(charAtIndex, line[currentCharIndex + 1])
                            : charAtIndex;
                        final long cluster = EmojiWidth.clusterEndAndWidth(line,
                            currentCharIndex, charsUsedInLine);
                        final int clusterEnd = (int) (cluster >>> 32);
                        charsForCodePoint = clusterEnd - currentCharIndex;
                        codePointWcWidth = (int) cluster;
                        clusterHasContinuation = charsForCodePoint > (isHighSurrogate ? 2 : 1);
                        emojiCluster = isEmojiCluster(codePoint, codePointWcWidth);
                    }
                    if (clusterHasContinuation) {
                        if (mVisualGrid && emojiCluster) {
                            measuredCodePointWidth = fontWidth2;
                        } else {
                            measuredCodePointWidth =
                                measureNeutral(line, currentCharIndex, charsForCodePoint);
                        }
                    } else if (charAtIndex < TerminalConstants.Unicode.ASCII_LIMIT) {
                        measuredCodePointWidth = asciiMeasure[charAtIndex];
                    } else {
                        localGraphic = Minifont.handles(codePoint);
                        // A pure minifont glyph never uses the fallback advance. Keeping the
                        // measurement out of this branch also avoids a native text measurement
                        // for every box-drawing or block cell in a full-screen bitmap.
                        if (localGraphic) {
                            measuredCodePointWidth = 0f;
                        } else if (mVisualGrid && emojiCluster) {
                            measuredCodePointWidth = fontWidth2;
                        } else {
                            measuredCodePointWidth = measureCodePoint(codePoint, line,
                                currentCharIndex, charsForCodePoint);
                        }
                    }
                } else if (charAtIndex < TerminalConstants.Unicode.ASCII_LIMIT) {
                    // G1: ASCII needs no WcWidth table lookup, no surrogate branch and no
                    // measureCodePoint() call — three array reads instead.
                    charsForCodePoint = 1;
                    codePoint = charAtIndex;
                    codePointWcWidth = asciiWc[charAtIndex];
                    measuredCodePointWidth = asciiMeasure[charAtIndex];
                } else {
                    final boolean isHighSurrogate = Character.isHighSurrogate(charAtIndex);
                    charsForCodePoint = isHighSurrogate ? 2 : 1;
                    codePoint = isHighSurrogate ? Character.toCodePoint(charAtIndex, line[currentCharIndex + 1]) : charAtIndex;
                    codePointWcWidth = WcWidth.width(codePoint);
                    // Supplementary local graphics (Symbols for Legacy Computing) arrive as a
                    // surrogate pair; Minifont takes the decoded code point directly.
                    localGraphic = Minifont.handles(codePoint);
                    measuredCodePointWidth = localGraphic ? 0f
                        : measureCodePoint(codePoint, line, currentCharIndex, charsForCodePoint);
                }
            }
            final long style = rowUniformStyle
                ? rowUniformStyleValue : lineObject.getStyle(column);
            final int underlineColor = rowUniformStyle
                ? rowUniformUnderlineColor
                : resolveUnderlineColor(lineObject, column, style, palette);

            // Local graphics are drawn from integer cell geometry, never from the fallback font's
            // advance or ink box. Forcing the mismatch flag off here also keeps the old
            // per-code-point canvas scale and the shaped-run fit from touching their coordinates.
            // A cluster with a continuation (a combining mark, a variation selector or a ZWJ
            // sequence) must stay on the fallback path: the minifont rasteriser can only draw the
            // base glyph, and advancing a continuation as a full cell would shift the rest of the
            // run. Keeping the whole cluster in drawTextRun() also preserves the combining mark.
            // localGraphic is only ever assigned in the non-tail, non-continuation branches above.
            final boolean minifont = localGraphic;
            // A glyph whose measured width differs from what wcwidth() predicts — a font that is not
            // truly monospace, or an exotic character like a smiley that android's font
            // renders wide — is drawn scaled to the width wcwidth() expects.
            // F5: same test as before, expressed as a multiply — one float division per code
            // point of every frame removed from the hottest loop in the renderer.
            // T8: the tail's ' ' is already known to match (the row was disqualified above when
            // it didn't), so this collapses to false with no multiply.
            // G5: the expected cell width is only needed for a non-ASCII mismatch test or
            // ratio; the ASCII table already answers the common case without the arithmetic.
            final boolean fontWidthMismatch;
            if (minifont || tailCell) {
                fontWidthMismatch = false;
            } else if (charAtIndex < TerminalConstants.Unicode.ASCII_LIMIT) {
                fontWidthMismatch = asciiMismatch[charAtIndex];
            } else {
                final float expected = (codePointWcWidth == 1) ? fontWidth
                    : (codePointWcWidth == 2) ? fontWidth2 : codePointWcWidth * fontWidth;
                fontWidthMismatch =
                    Math.abs(measuredCodePointWidth - expected) > fontWidthTolerance;
            }

            // A3: how much this code point's measured width deviates from the cell width it is
            // supposed to occupy. A run is drawn with a single canvas scale derived from its
            // totals (see drawRunText), so a run may only hold mismatched code points that need
            // the *same* scale — mixing different factors is what makes an emoji get clipped
            // (glyph wider than its cell) or squeezed (glyph narrower than its cell).
            //
            // Adjacent mismatched glyphs with a bit-identical factor (a row of the same emoji or
            // fallback-font glyphs) are therefore merged into one run:
            // one save/scale/restore + one drawTextRun + one background rect instead of one of
            // each per glyph. The result is pixel-identical — every glyph in the run is scaled
            // by exactly the factor it would have had on its own. Anything less than exact
            // equality goes back to the old one-run-per-glyph behaviour.
            final float mismatchRatio;
            if (fontWidthMismatch && codePointWcWidth > 0) {
                final float expected = (codePointWcWidth == 1) ? fontWidth
                    : (codePointWcWidth == 2) ? fontWidth2 : codePointWcWidth * fontWidth;
                mismatchRatio = measuredCodePointWidth / expected;
            } else {
                mismatchRatio = -1.f;
            }
            final boolean scaleChanged = fontWidthMismatch && lastRunFontWidthMismatch
                && (mismatchRatio < 0.f || lastRunMismatchRatio < 0.f || mismatchRatio != lastRunMismatchRatio);

            // H1: a block element (U+2580..U+259F) paints an area, not a glyph outline — the cell
            // it sits in reads as a background, not as text. Such a run has to honour the
            // configured background transparency (see drawRunText), so it may not share a run
            // with neighbouring text: break on the flag. The tail's ' ' and every ASCII cell
            // fall outside the range, so the hot path only pays one compare.
            final boolean blockFill = codePoint >= 0x2580 && codePoint <= 0x259F;
            // Full blocks and shades have a single-run fast path. They may only share a run
            // with the same code point; every other block element is drawn per glyph and can
            // share a run with its neighbours.
            final boolean uniformBlockFill = blockFill && minifont
                && (codePoint == 0x2588 || MinifontGeometry.isShade(codePoint));
            final boolean asciiCell = codePoint >= 0x20 && codePoint < 0x7F;

            // Run-level fast-path gate for the visual text pass. Local graphics are ignored
            // because they are painted by the minifont pass. Everything else must be an atomic
            // one-column cluster: wide, emoji, combining and fallback clusters go through the
            // cluster walk, where their own span and advance determine the spacing. A plain row
            // (no non-one-width/surrogate cells) guarantees one-column atomic cells, so the
            // continuation/width/emoji checks collapse to the mismatch/block flags alone.
            final boolean nonAtomicCluster;
            final boolean singleColumnCell;
            if (rowHasComplexChars) {
                nonAtomicCluster = clusterHasContinuation || codePointWcWidth != 1
                        || emojiCluster || fontWidthMismatch || blockFill;
                singleColumnCell = minifont
                        || (!nonAtomicCluster && charsForCodePoint == 1);
            } else {
                nonAtomicCluster = fontWidthMismatch || blockFill;
                singleColumnCell = minifont || !nonAtomicCluster;
            }

            // Ghostty breaks a run between f+l/f+i and s+t before shaping so fonts with
            // standard text ligatures do not merge ordinary words in terminal text.
            // previousCodePoint is only ever 0, 'f' or 's', so a single zero test rejects the
            // common case before loading the tail/width/ligature conditions.
            // On a plain row every cell is one char wide without continuations, and only ASCII
            // f/s can start a split pair, so the width/count tests collapse away.
            final boolean badLigaturePair = previousCodePoint != 0
                    && (rowHasComplexChars
                        ? codePointWcWidth == 1 && charsForCodePoint == 1
                        : true)
                    && (previousCodePoint == 'f'
                        ? (codePoint == 'l' || codePoint == 'i')
                        : codePoint == 't');
            // The very first cell must open a run even on a uniform row, where style
            // changes are impossible by construction and the comparison is skipped.
            final boolean styleBoundary = lastRunStartColumn < 0
                    || (!rowUniformStyle
                        && (style != lastRunStyle || underlineColor != lastRunUnderlineColor));
            final boolean emojiBoundary = rowHasComplexChars
                    && (emojiCluster || lastRunEmojiCluster);
            final boolean runStyleBoundary = emojiBoundary
                    || blockFill != lastRunBlockFill
                    || minifont != lastRunMinifont
                    || styleBoundary
                    || badLigaturePair;
            final boolean insideCursor;
            final boolean insideSelection;
            final boolean runRangeBoundary;
            if (hasCursor || hasSelection) {
                insideCursor = hasCursor && (cursorX == column
                    || (rowHasComplexChars && codePointWcWidth == 2
                        && cursorX == column + 1));
                insideSelection = hasSelection && column >= selx1 && column <= selx2;
                runRangeBoundary = insideCursor != lastRunInsideCursor
                    || insideSelection != lastRunInsideSelection
                    || fontWidthMismatch != lastRunFontWidthMismatch || scaleChanged;
            } else {
                insideCursor = false;
                insideSelection = false;
                runRangeBoundary = fontWidthMismatch != lastRunFontWidthMismatch
                    || scaleChanged;
            }
            final boolean minifontUniformBoundary = blockFill && minifont
                    && (uniformBlockFill || lastRunMinifontUniform != 0)
                    && codePoint != lastRunMinifontUniform;
            if (runStyleBoundary || runRangeBoundary || minifontUniformBoundary) {
                if (column != 0) {
                    final int columnWidthSinceLastRun = column - lastRunStartColumn;
                    int charsSinceLastRun = currentCharIndex - lastRunStartIndex;
                    int textColumnsSinceLastRun = columnWidthSinceLastRun;
                    // F0: hand drawTextRun() only up to the last non-blank code point of
                    // the run. The text span is trimmed with it, so cell fitting still uses
                    // the cells the visible glyphs actually occupy.
                    if (!lastRunNoTrim && !runHasCombining && runContentEnd < currentCharIndex) {
                        charsSinceLastRun = runContentEnd - lastRunStartIndex;
                        textColumnsSinceLastRun = runContentColumn - lastRunStartColumn;
                    }
                    addRun(source, lastRunStartColumn, columnWidthSinceLastRun, textColumnsSinceLastRun, lastRunStartIndex, charsSinceLastRun, measuredWidthForRun,
                        lastRunStyle, lastRunEffect, lastRunUnderlineColor, lastRunInsideCursor, cursorShape, reverseVideo, lastRunInsideSelection, lastRunFontWidthMismatch,
                        lastRunBlockFill, lastRunEmojiCluster, lastRunEmojiGeometry, lastRunAsciiOnly, lastRunMinifont, lastRunMinifontUniform, lastRunAllSingleColumn);
                }
                measuredWidthForRun = 0.f;
                lastRunStyle = style;
                lastRunEffect = TextStyle.decodeEffect(style);
                lastRunUnderlineColor = underlineColor;
                lastRunInsideCursor = insideCursor;
                lastRunInsideSelection = insideSelection;
                lastRunStartColumn = column;
                lastRunStartIndex = currentCharIndex;
                lastRunFontWidthMismatch = fontWidthMismatch;
                lastRunBlockFill = blockFill;
                lastRunEmojiCluster = emojiCluster;
                // Cell-layout rows reuse the same getCellTextLength/getCellDisplayWidth values
                // that visualClusterSpan() reads, so the cluster always exactly covers the run
                // as long as the column is native. In the Java cluster path the run range is
                // charsForCodePoint unless the combining-char eater below appends extra
                // zero-width characters; that case clears the flag so the legacy path stays in
                // use, exactly as the old markBatchableVisualEmojiSpans() verification did.
                lastRunEmojiGeometry = emojiCluster
                    && (rowHasCellLayout
                        ? column < rowNativeColumns
                        : true);
                lastRunAsciiOnly = true;
                lastRunAllSingleColumn = true;
                lastRunMinifont = minifont;
                lastRunMinifontUniform = uniformBlockFill ? codePoint : 0;
                lastRunMismatchRatio = mismatchRatio;
                // F0: whether the run may be trimmed at all is decided by what the run *is*:
                //  · underline / strike-through are text decorations that drawTextRun() paints
                //    across blank cells as well, so trimming would shorten the line;
                //  · a mismatched run is drawn with a single canvas scale derived from the
                //    measured width of all its code points, so dropping some would rescale it.
                lastRunNoTrim = fontWidthMismatch
                    || (lastRunEffect & PAINTED_DECORATION_MASK) != 0;
                runContentEnd = currentCharIndex;
                runContentColumn = column;
                runHasCombining = false;
            }
            lastRunAsciiOnly &= asciiCell;
            lastRunAllSingleColumn &= singleColumnCell;
            // Only f/s can start a split ligature pair, so no other code point needs to be
            // carried to the next cell (0 behaves identically in badLigaturePair).
            previousCodePoint = (codePoint == 'f' || codePoint == 's')
                && (rowHasComplexChars
                    ? !clusterHasContinuation && codePointWcWidth == 1
                        && charsForCodePoint == 1
                    : true)
                ? codePoint : 0;
            measuredWidthForRun += measuredCodePointWidth;
            column += codePointWcWidth;
            currentCharIndex += charsForCodePoint;
            // F0: remember how far the run's real content reaches. A trailing blank is a
            // genuine ' ' that has gone through clear(), or one of the blank cells supplied
            // after the row's Java-char text is exhausted; the loop walks all `columns`
            // cells of every row and every one of those blanks used to be shaped and drawn.
            if (codePoint != ' ' || clusterHasContinuation) {
                runContentEnd = currentCharIndex;
                runContentColumn = column;
            }
            // A combining mark over a space is visible, and a sequence is one
            // run of characters; either way the run must keep its full text.
            if (clusterHasContinuation) {
                runHasCombining = true;
            }
            // G2: the combining-char eater called WcWidth.width(line, i) for *every* cell of
            // every row — a 64 KB static table read per cell, on the hot path, to almost always
            // conclude "nothing to eat". `hasNonOneWidthOrSurrogateChars()` is a maintained
            // per-row flag that is exactly "this row contains a code point whose display width
            // is not 1, or a surrogate pair": a zero-width (combining) char sets it, so a row
            // without it provably has no combining mark here and the loop can be skipped
            // wholesale. Measured on the render scan stand: 16.6 -> 14.3 µs/frame on its own.
            //
            // The cluster scan already consumed every trailing zero-width code point behind a
            // positive-width base. Only a zero-width cluster (leading combining mark), a
            // regional-indicator cluster (whose pair scan stops after the pair) or a cluster
            // ending at a dangling ZWJ can still be followed by uneaten combining marks, so
            // dense wide/surrogate rows skip the next-code-point width lookup. The test is
            // evaluated only inside the complex non-layout branch so plain rows keep their
            // single flag check per cell.
            if (rowHasComplexChars && !rowHasCellLayout) {
                final boolean clusterEndedAtPositiveWidth = codePointWcWidth > 0
                    && !EmojiWidthData.isRegionalIndicator(codePoint)
                    && currentCharIndex > 0 && currentCharIndex <= charsUsedInLine
                    && line[currentCharIndex - 1] != '\u200D';
                if (!clusterEndedAtPositiveWidth) {
                    while (currentCharIndex < charsUsedInLine) {
                        // A cluster's width is zero exactly when its base code point has
                        // zero width, so the whole-cluster scan is unnecessary here.
                        final int nextCodePoint =
                            Character.codePointAt(line, currentCharIndex, charsUsedInLine);
                        if (WcWidth.width(nextCodePoint) > 0) {
                            break;
                        }
                        // Eat combining chars so that they are treated as part of the last non-combining code point,
                        // instead of e.g. being considered inside the cursor in the next run.
                        currentCharIndex += Character.charCount(nextCodePoint);
                        // F0: a combining mark over a *space* is visible, and a mark belongs to the
                        // code point before it, so a run that swallowed any must keep its full text.
                        runHasCombining = true;
                        lastRunEmojiGeometry = false;
                    }
                }
            }
        }

        int columnWidthSinceLastRun = columns - lastRunStartColumn;
        int charsSinceLastRun = currentCharIndex - lastRunStartIndex;
        int textColumnsSinceLastRun = columnWidthSinceLastRun;
        // G3: g3Start == 0 means the loop never ran and there is no run in
        // progress; `lastRunStartColumn == -1` would otherwise produce a bogus one.
        final boolean g3 = g3Start < columns;
        if (g3) {
            columnWidthSinceLastRun = g3Start - lastRunStartColumn;
        }
        // F0: trim the final run too — it is the one that holds the whole tail of the row,
        // which is where essentially all the wasted blanks live.
        //
        // Safe because everything that is visible on a blank cell is drawn from *columns*,
        // never from the run's char count: the base fill, pass A (background / selection),
        // the cursor rectangle and the scale of a mismatch run are all derived from
        // startColumn/runWidthColumns. Only drawTextRun() itself consumes the char count, and
        // a trailing space contributes no glyph. Underlined and mismatched runs are excluded
        // above (decorations and scale), runs with combining marks just above (a mark over a
        // space is visible).
        if (!lastRunNoTrim && !runHasCombining && runContentEnd < currentCharIndex) {
            charsSinceLastRun = runContentEnd - lastRunStartIndex;
            textColumnsSinceLastRun = runContentColumn - lastRunStartColumn;
        } else {
            textColumnsSinceLastRun = columnWidthSinceLastRun;
        }
        // When g3Start == 0 there is nothing to the left of the tail. A zero-column render (or a
        // malformed row) must not emit the sentinel -1 run.
        if ((!g3 || g3Start > 0) && lastRunStartColumn >= 0) {
            addRun(source, lastRunStartColumn, columnWidthSinceLastRun, textColumnsSinceLastRun, lastRunStartIndex, charsSinceLastRun, measuredWidthForRun,
                lastRunStyle, lastRunEffect, lastRunUnderlineColor, lastRunInsideCursor, cursorShape, reverseVideo, lastRunInsideSelection, lastRunFontWidthMismatch,
                lastRunBlockFill, lastRunEmojiCluster, lastRunEmojiGeometry, lastRunAsciiOnly, lastRunMinifont, lastRunMinifontUniform, lastRunAllSingleColumn);
        }
        if (g3) {
            // The tail run's char count is 0 unless the style carries a text
            // decoration — underline and strike-through are painted by drawTextRun() across
            // blank cells too, so those runs keep their blanks (F0's `lastRunNoTrim` rule).
            final int tailColumns = columns - g3Start;
            final long tailStyle = rowUniformStyle
                ? rowUniformStyleValue : lineObject.getStyle(g3Start);
            final int tailEffect = TextStyle.decodeEffect(tailStyle);
            final int tailUnderlineColor = rowUniformStyle
                ? rowUniformUnderlineColor
                : resolveUnderlineColor(lineObject, g3Start, tailStyle, palette);
            final boolean tailNoTrim = (tailEffect & PAINTED_DECORATION_MASK) != 0;
            addRun(source, g3Start, tailColumns, tailNoTrim ? tailColumns : 0, currentCharIndex, tailNoTrim ? tailColumns : 0,
                tailColumns * fontWidth, tailStyle, tailEffect, tailUnderlineColor, false, cursorShape, reverseVideo, false,
                false, false, false, false, true, false, 0, true);
        }

        // Resolve each run's colors once here so that pass A (backgrounds) and pass B (text)
        // below do not each re-run the palette lookup + reverse-video swap per run per frame.
        // The merge decision only needs resolved colours and style bits, so compacting happens
        // in the same pass instead of walking the run array twice.
        int mergeWrite = 0;
        // Adjacent runs split only by an emoji boundary or a non-mergeable flag usually share the
        // exact same style, so reuse the previous palette resolution instead of decoding and
        // looking up the same colours for every run.
        long lastColorStyle = Long.MIN_VALUE;
        int lastColorEffect = 0;
        boolean lastColorReverse = false;
        int lastForeground = 0;
        int lastBackground = 0;
        for (int i = 0; i < mRunCount; i++) {
            final int base = i * RUN_STRIDE;
            final long style = ((long) mRunData[base + RUN_STYLE_HIGH] << 32)
                | (mRunData[base + RUN_STYLE_LOW] & 0xFFFFFFFFL);
            final int effect = mRunData[base + RUN_EFFECT];
            final boolean reverse = mRunData[base + RUN_REVERSE_VIDEO] != 0;
            int foreground;
            final int background;
            if (style == lastColorStyle && effect == lastColorEffect
                    && reverse == lastColorReverse) {
                foreground = lastForeground;
                background = lastBackground;
            } else {
                resolveRunColors(style, effect, reverse, palette, mColorOut);
                foreground = mColorOut[0];
                background = mColorOut[1];
                lastColorStyle = style;
                lastColorEffect = effect;
                lastColorReverse = reverse;
                lastForeground = foreground;
                lastBackground = background;
            }
            final int backgroundMode = background == rawBgColor
                ? RUN_BG_NONE : RUN_BG_TRANSLUCENT;
            int underlineColor = mRunData[base + RUN_UNDERLINE_COLOR];
            final boolean insideCursor = mRunData[base + RUN_CURSOR_COLOR] != 0;
            if (insideCursor) {
                mRunData[base + RUN_CURSOR_COLOR] = resolveCursorColor(source, palette);
            }
            if ((effect & TextStyle.CHARACTER_ATTRIBUTE_DIM) != 0) {
                foreground = dimForeColor(foreground);
                if (underlineColor != 0) {
                    underlineColor = dimForeColor(underlineColor);
                }
            }
            mRunData[base + RUN_FORE_COLOR] = foreground;
            mRunData[base + RUN_BACK_COLOR] = background;
            mRunData[base + RUN_BACKGROUND_MODE] = backgroundMode;
            mRunData[base + RUN_UNDERLINE_COLOR] = underlineColor;
            if (i > 0) {
                if (runsMerge(mergeWrite, i)) {
                    mergeRunInto(mergeWrite, i);
                    if (mRunCursorIndex == i) {
                        mRunCursorIndex = mergeWrite;
                    }
                    if (mRunCursorCount > 0
                            && mRunData[i * RUN_STRIDE + RUN_CURSOR_COLOR] != 0) {
                        mRunCursorCount--;
                    }
                } else {
                    mergeWrite++;
                    if (mergeWrite != i) {
                        copyRun(i, mergeWrite);
                        if (mRunCursorIndex == i) {
                            mRunCursorIndex = mergeWrite;
                        }
                    }
                }
            }
        }
        if (mRunCount > 0) {
            mRunCount = mergeWrite + 1;
        }

        // Pass A: natural-grid background rectangles, drawn immediately with drawRect() at the
        // historical fractional cell edges. Stretched-grid backgrounds are painted once for the
        // whole frame by renderVisualBackgrounds() before any glyph. Note: no Path batching -
        // drawPath() records the path into the display list and replays it after onDraw()
        // returns, which is fragile (e.g. rewinding or reusing the path too early yields garbage
        // primitives on some GPU drivers), so plain drawRect() calls are used.
        if (mDrawRowBackgrounds && !mVisualGrid) {
            for (int i = 0; i < mRunCount; i++) {
                final int base = i * RUN_STRIDE;
                if (mRunData[base + RUN_FONT_WIDTH_MISMATCH] != 0) {
                    continue;
                }
                final int backgroundMode = mRunData[base + RUN_BACKGROUND_MODE];
                // Ghostty's alpha rule already decided which cells paint their own background;
                // a default cell (including reverse-video cells whose effective background is
                // the base fill) leaves the already-drawn base visible either way. An explicit
                // background that happens to match the base fill is still distinct and must
                // paint, including when it is opaque.
                if (backgroundMode == RUN_BG_NONE) {
                    continue;
                }
                final int backColor = mRunData[base + RUN_BACK_COLOR];

                int endRun = i + 1;
                while (endRun < mRunCount) {
                    final int endBase = endRun * RUN_STRIDE;
                    if (mRunData[endBase + RUN_FONT_WIDTH_MISMATCH] != 0) {
                        break;
                    }
                    if (mRunData[endBase + RUN_BACK_COLOR] != backColor
                            || mRunData[endBase + RUN_BACKGROUND_MODE] != backgroundMode) {
                        break;
                    }
                    endRun++;
                }

                final float left = mRunData[base + RUN_START_COLUMN] * fontWidth;
                final int lastBase = (endRun - 1) * RUN_STRIDE;
                final float right = (mRunData[lastBase + RUN_START_COLUMN]
                    + mRunData[lastBase + RUN_WIDTH_COLUMNS]) * fontWidth;
                // Painted backgrounds (selection, inverse and explicit cell backgrounds)
                // always get the configured background alpha so the wallpaper shows through
                // them at the same rate as through the default background. The fill must use
                // SRC: it replaces the base fill instead of stacking on it — an SRC_OVER
                // translucent layer over the translucent base would compose to a higher alpha
                // (2A−A²), leaving painted cells more opaque than (and tinted by) their
                // neighbours. bgFillPaint() picks SRC_OVER or SRC accordingly.
                canvas.drawRect(left, heightOffset - mRenderLineSpacingAndAscent + mRenderAscent, right, heightOffset,
                    bgFillPaint(backColor));

                i = endRun - 1;
            }

            // The split background pass owns mismatch fills: they are cell backgrounds and must
            // stay below negative-z images. The cursor is a separate effect layer in the
            // reference, so it is painted by the text half, above the underlay and before the
            // glyphs.
            if (!drawText) {
                for (int i = 0; i < mRunCount; i++) {
                    final int base = i * RUN_STRIDE;
                    final float left = mRunData[base + RUN_START_COLUMN] * fontWidth;
                    final float right = left + mRunData[base + RUN_WIDTH_COLUMNS] * fontWidth;
                    drawMismatchBackground(canvas,
                        mRunData[base + RUN_FONT_WIDTH_MISMATCH] != 0,
                        mRunData[base + RUN_BACK_COLOR],
                        mRunData[base + RUN_BACKGROUND_MODE], left, right, heightOffset);
                }
            }
        }

        // Pass B: text (and cursor, and any scaled background) drawn on top of the backgrounds.
        // The stretched-grid background pre-pass calls this method with drawText=false: all cell
        // backgrounds in the frame must be laid down before the first glyph, so a glyph that
        // overflows its cell cannot be clipped by a later row's background.
        if (drawText) {
            int i = 0;
            while (i < mRunCount) {
                final int base = i * RUN_STRIDE;
                if (isBatchableNaturalEmojiRun(i)) {
                    final int effect = mRunData[base + RUN_EFFECT];
                    final int foreColor = mRunData[base + RUN_FORE_COLOR];
                    final int underlineColor = mRunData[base + RUN_UNDERLINE_COLOR];
                    int end = i + 1;
                    int endColumn = mRunData[base + RUN_START_COLUMN]
                        + mRunData[base + RUN_WIDTH_COLUMNS];
                    int endChar = mRunData[base + RUN_START_CHAR]
                        + mRunData[base + RUN_CHAR_COUNT];
                    while (end < mRunCount && end - i < EmojiBatchShapedCache.MAX_FRAGMENTS) {
                        final int eb = end * RUN_STRIDE;
                        if (!isBatchableNaturalEmojiRun(end)
                                || mRunData[eb + RUN_EFFECT] != effect
                                || mRunData[eb + RUN_FORE_COLOR] != foreColor
                                || mRunData[eb + RUN_UNDERLINE_COLOR] != underlineColor
                                || mRunData[eb + RUN_START_COLUMN] != endColumn
                                || mRunData[eb + RUN_START_CHAR] != endChar) {
                            break;
                        }
                        endColumn = mRunData[eb + RUN_START_COLUMN]
                            + mRunData[eb + RUN_WIDTH_COLUMNS];
                        endChar = mRunData[eb + RUN_START_CHAR]
                            + mRunData[eb + RUN_CHAR_COUNT];
                        end++;
                    }
                    if (drawNaturalEmojiBatch(canvas, line, i, end, heightOffset)) {
                        i = end;
                        continue;
                    }
                    for (int k = i; k < end; k++) {
                        drawNaturalRunText(canvas, line, heightOffset, k);
                    }
                    i = end;
                    continue;
                }
                drawNaturalRunText(canvas, line, heightOffset, i);
                i++;
            }
            if (!mVisualGrid) {
                // Ghostty paints the cursor above glyphs; a hollow outline must not be covered
                // by the very character it surrounds (for example a full block cell).
                drawNaturalHollowCursor(canvas, heightOffset);
            }
        }
    }

    private void drawNaturalRunText(Canvas canvas, char[] text, float heightOffset, int index) {
        final int base = index * RUN_STRIDE;
        drawRunText(canvas, text, heightOffset,
            mRunData[base + RUN_START_COLUMN],
            mRunData[base + RUN_WIDTH_COLUMNS],
            mRunData[base + RUN_TEXT_COLUMNS],
            mRunData[base + RUN_START_CHAR],
            mRunData[base + RUN_CHAR_COUNT],
            Float.intBitsToFloat(mRunData[base + RUN_MEASURED_WIDTH]),
            mRunData[base + RUN_CURSOR_COLOR],
            mRunData[base + RUN_CURSOR_STYLE],
            mRunData[base + RUN_EFFECT],
            mRunData[base + RUN_FORE_COLOR],
            mRunData[base + RUN_BACK_COLOR],
            mRunData[base + RUN_UNDERLINE_COLOR],
            mRunData[base + RUN_FONT_WIDTH_MISMATCH] != 0,
            mRunData[base + RUN_BACKGROUND_MODE],
            mRunData[base + RUN_BLOCK_FILL] != 0,
            mRunData[base + RUN_EMOJI_CLUSTER] != 0,
            mRunData[base + RUN_ASCII_ONLY] != 0,
            mRunData[base + RUN_MINIFONT] != 0,
            mRunData[base + RUN_MINIFONT_UNIFORM]);
    }

    /**
     * True when a natural run can join a shaped emoji batch. The batch draws glyphs only, so a run
     * that paints a cursor or mismatch background inside pass B, carries text decorations,
     * synthetic bold/italic, invisible text or local graphics stays on the per-run path.
     */
    private boolean isBatchableNaturalEmojiRun(int index) {
        final int base = index * RUN_STRIDE;
        if (mRunData[base + RUN_EMOJI_CLUSTER] == 0
                || mRunData[base + RUN_FONT_WIDTH_MISMATCH] != 0
                || mRunData[base + RUN_BLOCK_FILL] != 0
                || mRunData[base + RUN_MINIFONT] != 0
                || mRunData[base + RUN_ASCII_ONLY] != 0) {
            return false;
        }
        if (mRunCursorIndex >= 0) {
            final int cursorEnd = Math.min(mRunCount,
                mRunCursorIndex + Math.max(1, mRunCursorCount));
            if (index >= mRunCursorIndex && index < cursorEnd) {
                return false;
            }
        }
        final int effect = mRunData[base + RUN_EFFECT];
        if ((effect & (TextStyle.CHARACTER_ATTRIBUTE_BOLD | TextStyle.CHARACTER_ATTRIBUTE_BLINK
                | TextStyle.CHARACTER_ATTRIBUTE_ITALIC
                | TextStyle.CHARACTER_ATTRIBUTE_INVISIBLE
                | PAINTED_DECORATION_MASK)) != 0) {
            return false;
        }
        return mRunData[base + RUN_CHAR_COUNT] > 0
            && mRunData[base + RUN_WIDTH_COLUMNS] > 0
            && mRunData[base + RUN_TEXT_COLUMNS] > 0;
    }

    /**
     * Replay a run of adjacent natural emoji runs as one shaped batch. Returns true when the
     * batch was promoted or served from the cache and already drawn; false when the caller must
     * draw every run in the range through {@link #drawRunText}.
     */
    private boolean drawNaturalEmojiBatch(Canvas canvas, char[] text, int firstRun, int endRun,
                                          float heightOffset) {
        final EmojiBatchShapedCache cache = emojiBatchShapedCacheForFrame();
        if (!mEmojiBatchShaping || cache == null) {
            return false;
        }
        final int firstBase = firstRun * RUN_STRIDE;
        final int batchColumn = mRunData[firstBase + RUN_START_COLUMN];
        final int batchStartChar = mRunData[firstBase + RUN_START_CHAR];
        final Paint paint = vectorTextPaintForEffect(mRunData[firstBase + RUN_EFFECT],
            mRunData[firstBase + RUN_FORE_COLOR],
            mRunData[firstBase + RUN_UNDERLINE_COLOR] != 0, false);
        if (!(paint instanceof CachedVectorPaint)) {
            return false;
        }
        final CachedVectorPaint cachedPaint = (CachedVectorPaint) paint;
        if (cachedPaint.fakeBold || cachedPaint.skewBits != 0) {
            return false;
        }
        final EmojiBatchShapedCache.Batch batch = mEmojiBatch;
        int fragmentCount = 0;
        for (int i = firstRun; i < endRun
                && fragmentCount < EmojiBatchShapedCache.MAX_FRAGMENTS; i++) {
            final int base = i * RUN_STRIDE;
            batch.fragmentStarts[fragmentCount] = mRunData[base + RUN_START_CHAR];
            batch.fragmentCharCounts[fragmentCount] = mRunData[base + RUN_CHAR_COUNT];
            batch.fragmentColumns[fragmentCount] =
                mRunData[base + RUN_START_COLUMN] - batchColumn;
            batch.fragmentSpanColumns[fragmentCount] = mRunData[base + RUN_WIDTH_COLUMNS];
            batch.fragmentTextColumns[fragmentCount] = mRunData[base + RUN_TEXT_COLUMNS];
            fragmentCount++;
        }
        final int lastBase = (endRun - 1) * RUN_STRIDE;
        batch.text = text;
        batch.textStart = batchStartChar;
        batch.textCount = mRunData[lastBase + RUN_START_CHAR]
            + mRunData[lastBase + RUN_CHAR_COUNT] - batchStartChar;
        batch.fragmentCount = fragmentCount;
        batch.batchOriginX = batchColumn * mFontWidth;
        batch.cellWidth = mFontWidth;
        batch.baselineY = heightOffset - mRenderLineSpacingAndAscent;
        batch.paint = paint;
        batch.mode = EmojiBatchShapedCache.MODE_NATURAL;
        batch.cellFitted = mCellFitted;
        batch.skewBits = cachedPaint.skewBits;
        batch.scaleXBits = cachedPaint.scaleXBits;
        batch.textSizeBits = cachedPaint.textSizeBits;
        batch.fakeBold = cachedPaint.fakeBold;
        setPaintLetterSpacing(paint, 0f);
        final int result = cache.drawOrShape(canvas, batch);
        if (result == EmojiBatchShapedCache.RESULT_SEEN) {
            mEmojiBatchSeenInRow = true;
        }
        return result == EmojiBatchShapedCache.RESULT_HIT;
    }

    /**
     * Base-fill the dirty natural rows in the underlay band before {@code below_background}
     * images are drawn. Full frames already received their base fill from {@code drawColor()}.
     */
    private void renderNaturalBaseFill(Canvas canvas, int topRow, int endRow,
                                       int bandFirstRow, int bandLastRow,
                                       int renderStartRow, int renderEndRow,
                                       Rect dirtyRect, Paint baseFillPaint,
                                       float viewLeft, float viewRight) {
        if (dirtyRect == null) {
            return;
        }
        final int startRow = Math.max(topRow, Math.max(renderStartRow, bandFirstRow));
        final int stopRow = Math.min(endRow, Math.min(renderEndRow, bandLastRow));
        float heightOffset = mRenderLineSpacingAndAscent
            + (startRow - topRow) * mRenderLineSpacing;
        for (int row = startRow; row < stopRow; row++) {
            heightOffset += mRenderLineSpacing;
            final float rowTop = heightOffset - mRenderLineSpacing;
            canvas.drawRect(viewLeft, rowTop, viewRight, heightOffset, baseFillPaint);
        }
    }

    /**
     * Base-fill the dirty visual rows before {@code below_background} images are drawn. The
     * background pre-pass later paints only explicit cell backgrounds/selection/cursor over the
     * base, so the image stays underneath them; on a full frame {@code drawColor()} already
     * supplied this fill and no per-row band is needed.
     */
    private void renderVisualBaseFill(TerminalRenderSource source, Canvas canvas,
                                      int topRow, int endRow, int renderStartRow,
                                      int renderEndRow, Rect dirtyRect, boolean pixelsValid,
                                      boolean forceDraw, Paint baseFillPaint) {
        canvas.save();
        canvas.setMatrix(mVisualCanvasMatrix);
        try {
            // Only rows inside the dirty render window can be painted; starting there avoids
            // walking the skipped viewport rows on a small partial repaint.
            final int startRow = Math.max(topRow, renderStartRow);
            final int stopRow = Math.min(endRow, renderEndRow);
            // Dirty-gating inputs are frame-wide; test them once instead of per row.
            final boolean skipCleanRows = dirtyRect != null && pixelsValid && !forceDraw;
            final int[] rowBoundaries = mVisualRowBoundaries;
            for (int row = startRow; row < stopRow; row++) {
                if (skipCleanRows && !source.isRowDirty(row)) {
                    continue;
                }
                final int visualRowIndex = row - topRow;
                drawVisualRowBand(canvas, baseFillPaint, rowBoundaries[visualRowIndex],
                    rowBoundaries[visualRowIndex + 1]);
            }
        } finally {
            canvas.restore();
        }
    }

    /**
     * Draw every stretched-grid background for the frame before any glyph.
     *
     * <p>This is the Android equivalent of VTE's two loops in {@code draw_rows()}: first all cell
     * backgrounds, then all text. The natural renderer draws one row's background and text
     * together, which is fine at integer cell metrics but lets the next row's background clip a
     * glyph that overflows its own cell. The stretched grid changes the row pitch, so that
     * overhang can become a visible stripe. The pre-pass deliberately rebuilds the run boundaries
     * instead of caching them: visual mode already disables the row-picture cache because its
     * rounded coordinates depend on the current scroll offset. It calls the builder with text
     * painting off, so the builder skips native glyph measurement and only resolves the colours
     * and selection needed for the background pass. Cursor rectangles are deferred until after
     * {@code below_text} images.</p>
     */
    private void renderVisualBackgrounds(TerminalRenderSource source, Canvas canvas,
                                         int topRow, int endRow, int renderStartRow,
                                         int renderEndRow, int columns, int cursorRow,
                                         boolean cursorVisible, int cursorCol, int cursorShape,
                                         boolean drawSelection, boolean reverseVideo, int[] palette,
                                         int rawBgColor, Rect dirtyRect, boolean pixelsValid,
                                         boolean forceDraw) {
        // The whole pre-pass runs in view coordinates. Installing the caller's pre-scale matrix
        // once avoids a save/setMatrix/restore pair for every row's background and selection.
        if (mVisualRunCache == null) {
            mVisualRunCache = new VisualRunCacheTable();
        }
        final VisualRunCacheTable visualRunCache = mVisualRunCache;
        final long paletteHash = source.getPaletteHash(0);
        final int cursorOverrideColor = source.getCursorOverrideColor();
        canvas.save();
        canvas.setMatrix(mVisualCanvasMatrix);
        mPendingVisualBgCount = 0;
        try {
            final int startRow = Math.max(topRow, renderStartRow);
            final int stopRow = Math.min(endRow, renderEndRow);
            // Dirty-gating inputs are frame-wide; test them once instead of per row. On a full
            // frame dirtyRect is null, so every row reaches the short-circuit immediately.
            final boolean skipCleanRows = dirtyRect != null && pixelsValid && !forceDraw;
            final boolean clearDirty = dirtyRect != null;
            // The frame arrays are sized before the pre-pass and cannot be reallocated inside
            // this loop; keep them in locals so each row does not reload the renderer fields.
            final int[] rowBoundaries = mVisualRowBoundaries;
            final VisualRunCacheEntry[] rowEntries = mVisualRowEntries;
            final TerminalRow[] rowLines = mVisualRowLines;
            for (int row = startRow; row < stopRow; row++) {
                if (skipCleanRows && !source.isRowDirty(row)) {
                    // A skipped row is a vertical gap: pending bands above it cannot continue
                    // into the next painted row, so flush before leaving the gap.
                    flushPendingVisualBackgrounds(canvas);
                    continue;
                }

                final int visualRowIndex = row - topRow;
                final int rowTop = rowBoundaries[visualRowIndex];
                final int rowBottom = rowBoundaries[visualRowIndex + 1];

                final int cursorX = (row == cursorRow && cursorVisible) ? cursorCol : -1;
                int selx1 = drawSelection ? source.getSelectionStartCol(row) : -1;
                int selx2 = drawSelection ? source.getSelectionEndCol(row) : -1;
                if (selx1 < 0 || selx2 < 0) {
                    selx1 = -1;
                    selx2 = -1;
                }

                final TerminalRow lineObject = source.getLineOrBlank(row);
                final long cacheKey = visualRunCacheKey(lineObject, columns, cursorX,
                    cursorShape, cursorOverrideColor, selx1, selx2, reverseVideo, paletteHash);
                final VisualRunCacheEntry painted = paintRowBackgrounds(canvas, source,
                    lineObject, visualRunCache, visualRunCache.get(cacheKey), cacheKey, columns,
                    cursorX, cursorShape, cursorOverrideColor, selx1, selx2, reverseVideo,
                    palette, rawBgColor, paletteHash);
                painted.pinned = true;
                rowEntries[visualRowIndex] = painted;
                rowLines[visualRowIndex] = lineObject;
                if (painted.hasVectorText) {
                    mVisualLastTextRow = row;
                }
                // Paint the row's cached background rectangles through the vertical coalescer.
                // It runs in this pre-pass before any glyph, so deferring a band that continues
                // into the next row does not change layer order. Rows without rectangles only
                // need the call when a band from the row above has to be flushed before a gap.
                if (painted.backgroundRectCount > 0 || mPendingVisualBgCount > 0) {
                    coalesceVisualBackgrounds(canvas, painted, rowTop, rowBottom);
                }
                // E2: this row has now been painted, from the cache or directly. On a partial
                // frame its dirty bit can be dropped; rows outside the clip keep theirs. The
                // visual text pass below reads mVisualRowEntries, not the dirty set, so clearing
                // here cannot make it skip the text it still has to draw.
                if (clearDirty) {
                    source.clearRowDirty(row);
                }
            }
            flushPendingVisualBackgrounds(canvas);
        } finally {
            mPendingVisualBgCount = 0;
            canvas.restore();
        }
    }

    private VisualRunCacheEntry paintRowBackgrounds(Canvas canvas, TerminalRenderSource source,
                                                    TerminalRow lineObject,
                                                    VisualRunCacheTable visualRunCache,
                                                    VisualRunCacheEntry cachedRuns,
                                                    long cacheKey, int columns,
                                                    int cursorX, int cursorShape,
                                                    int cursorOverrideColor, int selx1,
                                                    int selx2, boolean reverseVideo,
                                                    int[] palette, int rawBgColor,
                                                    long paletteHash) {
        if (cachedRuns != null && cachedRuns.matches(lineObject, columns, cursorX,
                cursorShape, cursorOverrideColor, selx1, selx2, reverseVideo, paletteHash,
                mTextSizePx, mFontWidth, mTypeface, mCellFitted)) {
            // B1/B5: expose the cache entry to the background coalescer and the text pass
            // without copying any run data.
            return cachedRuns;
        }
        if (cachedRuns == null || cachedRuns.pinned) {
            // A pinned entry is still referenced by the text pass for a row already painted in
            // this frame; recording over it in place would replace that row's runs.
            cachedRuns = visualRunCache.createEntry();
        }
        cachedRuns.ensureCapacity(columns);
        // B2/B5: renderRow() writes through the builder array. Lend it the entry's
        // interleaved array for the miss, then swap back so the cache owns the run list.
        // No heightOffset is needed with drawText=false in the visual grid: backgrounds use
        // the precomputed row boundaries.
        swapRunDataWithCacheEntry(cachedRuns);
        try {
            renderRow(canvas, source, lineObject, columns, cursorX, selx1, selx2,
                cursorShape, reverseVideo, palette, rawBgColor, 0f, false);
        } finally {
            swapRunDataWithCacheEntry(cachedRuns);
        }
        saveVisualRunCache(cachedRuns, lineObject, columns, cursorX, cursorShape,
            cursorOverrideColor, selx1, selx2, reverseVideo, paletteHash);
        visualRunCache.put(cacheKey, cachedRuns);
        return cachedRuns;
    }

    /**
     * Compute the rounded x boundary of every visual column once per frame. The grid origin and
     * pitch are constant for the whole frame, so backgrounds, minifont spans and decorations can
     * share these integers instead of repeating the same multiply/round per cell edge.
     */
    private void prepareVisualColumnBoundaries(int columns, float gridLeft, float cellWidth) {
        final int needed = columns + 1;
        if (mVisualBoundaryCount == needed
                && mVisualBoundaryGridLeft == gridLeft
                && mVisualBoundaryCellWidth == cellWidth) {
            mVisualPassGridLeft = gridLeft;
            mVisualPassCellWidth = cellWidth;
            return;
        }
        if (mVisualColumnBoundaries.length < needed) {
            int capacity = Math.max(64, mVisualColumnBoundaries.length);
            while (capacity < needed) {
                capacity <<= 1;
            }
            mVisualColumnBoundaries = new int[capacity];
        }
        for (int column = 0; column < needed; column++) {
            mVisualColumnBoundaries[column] =
                TerminalGridGeometry.visualBoundary(gridLeft, cellWidth, column);
        }
        mVisualBoundaryCount = needed;
        mVisualBoundaryGridLeft = gridLeft;
        mVisualBoundaryCellWidth = cellWidth;
        mVisualLineWidthPx = MinifontGeometry.fontWidthForLines(cellWidth);
        mVisualPassGridLeft = gridLeft;
        mVisualPassCellWidth = cellWidth;
    }

    /**
     * Round every natural column edge up to {@code needed - 1} once per font advance. The table
     * grows on demand and is rebuilt only when {@link #mFontWidth} changes, so consecutive rows
     * and frames reuse the same integer boundaries.
     */
    private int[] prepareNaturalColumnBoundaries(int needed) {
        final int widthBits = Float.floatToIntBits(mFontWidth);
        if (!mNaturalBoundaryValid || mNaturalBoundaryFontWidthBits != widthBits) {
            if (mNaturalColumnBoundaries.length < needed) {
                int capacity = Math.max(64, mNaturalColumnBoundaries.length);
                while (capacity < needed) {
                    capacity <<= 1;
                }
                mNaturalColumnBoundaries = new int[capacity];
            }
            for (int i = 0; i < needed; i++) {
                mNaturalColumnBoundaries[i] = MinifontGeometry.cellLeft(i, mFontWidth);
            }
            mNaturalBoundaryCount = needed;
            mNaturalBoundaryFontWidthBits = widthBits;
            mNaturalBoundaryValid = true;
            return mNaturalColumnBoundaries;
        }
        if (mNaturalBoundaryCount < needed) {
            if (mNaturalColumnBoundaries.length < needed) {
                int capacity = Math.max(64, mNaturalColumnBoundaries.length);
                while (capacity < needed) {
                    capacity <<= 1;
                }
                final int[] grown = new int[capacity];
                System.arraycopy(mNaturalColumnBoundaries, 0, grown, 0,
                    mNaturalBoundaryCount);
                mNaturalColumnBoundaries = grown;
            }
            for (int i = mNaturalBoundaryCount; i < needed; i++) {
                mNaturalColumnBoundaries[i] = MinifontGeometry.cellLeft(i, mFontWidth);
            }
            mNaturalBoundaryCount = needed;
        }
        return mNaturalColumnBoundaries;
    }

    /**
     * Compute the rounded top edge of every visual row once per frame. Backgrounds, minifont
     * spans and the row band all share these integers, so adjacent rows cannot disagree about a
     * shared edge and the per-row path does not repeat {@link Math#round(float)}.
     */
    private void prepareVisualRowBoundaries(int rows, float gridTop, float rowHeight,
                                            float cellWidth) {
        if (mVisualRowBoundaryRows != rows
                || mVisualRowBoundaryGridTop != gridTop
                || mVisualRowBoundaryRowHeight != rowHeight) {
            if (mVisualRowBoundaries.length < rows + 1) {
                mVisualRowBoundaries = new int[rows + 1];
            }
            for (int row = 0; row <= rows; row++) {
                mVisualRowBoundaries[row] = Math.round(gridTop + row * rowHeight);
            }
            final float rowScaleY = rowHeight / mRenderLineSpacing;
            mVisualMinifontAscentOffset = mRenderAscent * rowScaleY;
            mVisualMinifontThickness = Math.max(1f, (mTextSizePx / 16f) * rowScaleY);
            mVisualMinifontUnderlineGap = Math.max(mVisualMinifontThickness,
                rowHeight * 0.125f);
            mVisualMinifontStrikeOffset = rowHeight * 0.2f;
            mVisualRowBoundaryRows = rows;
            mVisualRowBoundaryGridTop = gridTop;
            mVisualRowBoundaryRowHeight = rowHeight;
        }
        mVisualMinifontMetricsValid = cellWidth > 0f && FiniteMath.isFinite(cellWidth)
            && rowHeight > 0f && FiniteMath.isFinite(rowHeight);
    }

    /** Left edge of a cell in the stretched grid, shared by every background that touches it. */
    private int visualColumnX(int column) {
        if (column >= 0 && column < mVisualBoundaryCount) {
            return mVisualColumnBoundaries[column];
        }
        return TerminalGridGeometry.visualBoundary(
                mVisualPassGridLeft, mVisualPassCellWidth, column);
    }

    /**
     * Queue one row's cached background rectangles, extending bands that continue from the
     * previous row and flushing any band that does not. Rects within a row are sorted by
     * start column and disjoint, so the pending bands stay sorted and merge horizontally and
     * vertically in one linear pass.
     */
    private void coalesceVisualBackgrounds(Canvas canvas, VisualRunCacheEntry entry,
                                           int top, int bottom) {
        final int rectCount = entry.backgroundRectCount;
        if (rectCount <= 0 || bottom <= top) {
            flushPendingVisualBackgrounds(canvas);
            return;
        }
        final int pendingCount = mPendingVisualBgCount;
        ensurePendingVisualBackgroundCapacity(pendingCount + rectCount);
        final int[] in = mPendingVisualBgBands;
        final int[] out = mPendingVisualBgScratch;
        final int[] rects = entry.backgroundRects;
        int pi = 0;
        int ci = 0;
        int outCount = 0;
        while (pi < pendingCount && ci < rectCount) {
            final int pBase = pi * VISUAL_BG_BAND_STRIDE;
            final int cBase = ci * 3;
            final int pStart = in[pBase];
            final int cStart = rects[cBase];
            if (pStart == cStart) {
                final int pEnd = in[pBase + 1];
                final int pColor = in[pBase + 2];
                if (pEnd == rects[cBase + 1] && pColor == rects[cBase + 2]
                        && in[pBase + 4] == top) {
                    final int outBase = outCount * VISUAL_BG_BAND_STRIDE;
                    out[outBase] = pStart;
                    out[outBase + 1] = pEnd;
                    out[outBase + 2] = pColor;
                    out[outBase + 3] = in[pBase + 3];
                    out[outBase + 4] = bottom;
                    outCount++;
                    pi++;
                    ci++;
                } else {
                    drawVisualBackgroundBand(canvas, pStart, pEnd, pColor,
                        in[pBase + 3], in[pBase + 4]);
                    pi++;
                }
            } else if (pStart < cStart) {
                drawVisualBackgroundBand(canvas, pStart, in[pBase + 1], in[pBase + 2],
                    in[pBase + 3], in[pBase + 4]);
                pi++;
            } else {
                final int outBase = outCount * VISUAL_BG_BAND_STRIDE;
                out[outBase] = cStart;
                out[outBase + 1] = rects[cBase + 1];
                out[outBase + 2] = rects[cBase + 2];
                out[outBase + 3] = top;
                out[outBase + 4] = bottom;
                outCount++;
                ci++;
            }
        }
        while (pi < pendingCount) {
            final int pBase = pi * VISUAL_BG_BAND_STRIDE;
            drawVisualBackgroundBand(canvas, in[pBase], in[pBase + 1], in[pBase + 2],
                in[pBase + 3], in[pBase + 4]);
            pi++;
        }
        while (ci < rectCount) {
            final int cBase = ci * 3;
            final int outBase = outCount * VISUAL_BG_BAND_STRIDE;
            out[outBase] = rects[cBase];
            out[outBase + 1] = rects[cBase + 1];
            out[outBase + 2] = rects[cBase + 2];
            out[outBase + 3] = top;
            out[outBase + 4] = bottom;
            outCount++;
            ci++;
        }
        mPendingVisualBgBands = out;
        mPendingVisualBgScratch = in;
        mPendingVisualBgCount = outCount;
    }

    private void ensurePendingVisualBackgroundCapacity(int bands) {
        final int needed = bands * VISUAL_BG_BAND_STRIDE;
        if (mPendingVisualBgBands.length < needed) {
            int capacity = Math.max(64, mPendingVisualBgBands.length);
            while (capacity < needed) {
                capacity <<= 1;
            }
            mPendingVisualBgBands = new int[capacity];
        }
        if (mPendingVisualBgScratch.length < needed) {
            int capacity = Math.max(64, mPendingVisualBgScratch.length);
            while (capacity < needed) {
                capacity <<= 1;
            }
            mPendingVisualBgScratch = new int[capacity];
        }
    }

    private void flushPendingVisualBackgrounds(Canvas canvas) {
        final int count = mPendingVisualBgCount;
        if (count <= 0) {
            return;
        }
        final int[] bands = mPendingVisualBgBands;
        for (int i = 0, base = 0; i < count; i++, base += VISUAL_BG_BAND_STRIDE) {
            drawVisualBackgroundBand(canvas, bands[base], bands[base + 1], bands[base + 2],
                bands[base + 3], bands[base + 4]);
        }
        mPendingVisualBgCount = 0;
    }

    private void drawVisualBackgroundBand(Canvas canvas, int startColumn, int endColumn,
                                          int color, int top, int bottom) {
        if (bottom <= top) {
            return;
        }
        final int[] boundaries = mVisualColumnBoundaries;
        final int boundaryCount = mVisualBoundaryCount;
        final int left = startColumn >= 0 && startColumn < boundaryCount
            ? boundaries[startColumn] : visualColumnX(startColumn);
        final int right = endColumn >= 0 && endColumn < boundaryCount
            ? boundaries[endColumn] : visualColumnX(endColumn);
        if (right <= left) {
            return;
        }
        // buildVisualDrawLists() stored the colour with mBackgroundAlpha already applied; the
        // visual-run cache is cleared whenever transparency changes.
        final boolean translucent = mBackgroundAlpha < 255;
        final Paint paint = translucent ? mBgSrcPaint : mBgPaint;
        setBgPaintColor(paint, color);
        canvas.drawRect(left, top, right, bottom, paint);
    }

    /**
     * Paint the cursor cell after the {@code below_text} image layer. Cursors are
     * cell-background rectangles like any other, but Ghostty draws them in the cell_text pipeline
     * after below_text graphics and before the glyphs. The blocks are deferred from the background
     * prepass so an underlay image cannot cover the cursor; hollow outlines still run after glyphs.
     * Only the cursor row can carry cursor runs, so no other entry is visited.
     */
    private void drawVisualFrameCursor(Canvas canvas, int visualRowIndex) {
        if (visualRowIndex < 0 || visualRowIndex >= mVisualRunRows
                || visualRowIndex >= mVisualRowEntries.length) {
            return;
        }
        final VisualRunCacheEntry entry = mVisualRowEntries[visualRowIndex];
        if (entry == null || entry.count <= 0) {
            return;
        }
        drawVisualCursors(canvas, entry.data, entry.count,
            mVisualRowBoundaries[visualRowIndex], mVisualRowBoundaries[visualRowIndex + 1],
            entry.cursorRunIndex, entry.cursorRunCount);
    }

    private void drawVisualCursors(Canvas canvas, int[] runs, int runCount, int top, int bottom,
                                   int cursorRunIndex, int cursorRunCount) {
        if (cursorRunIndex < 0 || cursorRunIndex >= runCount) {
            return;
        }
        if (cursorRunCount <= 1) {
            final int base = cursorRunIndex * RUN_STRIDE;
            drawVisualCursor(canvas, top, bottom, runs[base + RUN_START_COLUMN],
                runs[base + RUN_WIDTH_COLUMNS], runs[base + RUN_CURSOR_COLOR],
                runs[base + RUN_CURSOR_STYLE]);
            return;
        }
        // Cursor runs are contiguous: buildRuns() only marks cells of the one cursor and the
        // merge pass keeps the range compact. Visit just that range instead of rescanning the
        // whole row's runs, matching Ghostty's cursor cell list.
        final int end = Math.min(runCount, cursorRunIndex + cursorRunCount);
        for (int i = cursorRunIndex; i < end; i++) {
            final int base = i * RUN_STRIDE;
            if (runs[base + RUN_CURSOR_COLOR] == 0) {
                continue;
            }
            drawVisualCursor(canvas, top, bottom, runs[base + RUN_START_COLUMN],
                runs[base + RUN_WIDTH_COLUMNS], runs[base + RUN_CURSOR_COLOR],
                runs[base + RUN_CURSOR_STYLE]);
        }
    }

    private void drawVisualCursor(Canvas canvas, int top, int bottom, int startColumn,
                                  int widthColumns, int cursorColor, int cursorStyle) {
        if (cursorColor == 0) {
            return;
        }
        final int left = visualColumnX(startColumn);
        final int right = visualColumnX(startColumn + widthColumns);
        if (right <= left) {
            return;
        }

        int cursorTop = top;
        int cursorRight = right;
        if (cursorStyle == TerminalConstants.TERMINAL_CURSOR_STYLE_BLOCK_HOLLOW) {
            // Painted after the row's text by drawVisualHollowCursor(), matching Ghostty's
            // cursor layer on top of glyphs.
            return;
        }
        if (cursorStyle == TerminalEmulator.TERMINAL_CURSOR_STYLE_UNDERLINE) {
            // Same underline position as drawTextDecorations(), so the cursor line sits on the
            // glyph underline when both are present, matching Ghostty's shared underline sprite.
            final float thickness = cursorThickness();
            final float baseline = visualBaseline(top, bottom - top, mRenderLineSpacing,
                mRenderAscent);
            final float underlineY = baseline
                + Math.max(thickness, mRenderLineSpacing * 0.125f);
            if (bottom > top) {
                canvas.drawRect(left, underlineY, right, underlineY + thickness,
                    bgFillPaint(cursorColor));
            }
            return;
        }
        if (cursorStyle == TerminalEmulator.TERMINAL_CURSOR_STYLE_BAR) {
            // Ghostty special.zig cursor_bar: a bar half its thickness over the left cell edge,
            // rounded up so a 1px bar shifts left by one pixel instead of sitting inside the cell.
            final float colScale = mFontWidth > 0f
                ? mVisualPassCellWidth / mFontWidth : 1f;
            final float thickness = cursorThickness(colScale);
            final float barLeft = left - (thickness + 1f) / 2f;
            if (bottom > top) {
                canvas.drawRect(barLeft, top, barLeft + thickness, bottom,
                    bgFillPaint(cursorColor));
            }
            return;
        }
        if (cursorRight > left && bottom > cursorTop) {
            canvas.drawRect(left, cursorTop, cursorRight, bottom, bgFillPaint(cursorColor));
        }
    }

    /**
     * Ghostty's cursor sprite thickness ({@code metrics.cursor_thickness}, adjustable through
     * {@code adjust-cursor-thickness}). Android has no such preference, so the hollow cursor
     * stroke's text-size-derived weight is reused for the bar and underline cursors too.
     */
    private float cursorThickness() {
        return Math.max(1f, mTextSizePx / 16f);
    }

    private float cursorThickness(float scale) {
        return Math.max(1f, (mTextSizePx / 16f) * scale);
    }

    /** Fill one visual row band across the view during a partial repaint. */
    private static void drawVisualRowBand(Canvas canvas, Paint paint, int top, int bottom) {
        if (bottom <= top) {
            return;
        }
        // Use the physical canvas width rather than viewWidth * contentScaleX: the latter can be a
        // fraction of a pixel short of the framebuffer and leave a hairline at the right edge.
        canvas.drawRect(0, top, canvas.getWidth(), bottom, paint);
    }

    private void ensureRunCapacity(int columns) {
        final int needed = Math.max(1, columns) * RUN_STRIDE;
        if (mRunData == null || mRunData.length < needed) {
            mRunData = new int[needed];
        }
    }

    /**
     * Prepare the per-frame row references. The run, text and minifont payloads live in each
     * row's cache entry; only the reference arrays are frame-scoped.
     */
    private void ensureVisualRunCapacity(int rows) {
        if (mVisualRowEntries.length < rows) {
            mVisualRowEntries = new VisualRunCacheEntry[rows];
            mVisualRowLines = new TerminalRow[rows];
        }
        if (mVisualRowBoundaries.length < rows + 1) {
            mVisualRowBoundaries = new int[rows + 1];
        }
        mVisualRunRows = rows;
        Arrays.fill(mVisualRowEntries, 0, rows, null);
        Arrays.fill(mVisualRowLines, 0, rows, null);
    }

    /** Unpin this frame's row entries once the visual text/minifont passes are done reading them. */
    private void releaseVisualFrameEntries() {
        for (int i = 0; i < mVisualRunRows; i++) {
            final VisualRunCacheEntry entry = mVisualRowEntries[i];
            if (entry != null) {
                entry.pinned = false;
            }
        }
    }

    /**
     * B2/B5: lend the cache entry's interleaved run array to the builder for one miss.
     *
     * <p>The builder writes through {@link #mRunData}, the same array the natural path uses.
     * Swapping the one array before {@code renderRow()} and swapping it back in a {@code finally}
     * lets the miss fill the cache entry in place, with no builder-to-entry or entry-to-frame
     * copy. The entry temporarily holds the builder's scratch array, so this method must always
     * be called twice and never while another thread can read the entry. Rendering is
     * single-threaded per view; the second call runs from a {@code finally} block.</p>
     */
    private void swapRunDataWithCacheEntry(VisualRunCacheEntry entry) {
        final int[] data = mRunData;
        mRunData = entry.data;
        entry.data = data;
    }

    /**
     * Store the inputs that produced the current row's runs in the bounded cache. The run data
     * was already filled in place by {@link #swapRunDataWithCacheEntry}; this method only
     * records the metadata that decides whether the entry can be replayed.
     */
    private void saveVisualRunCache(VisualRunCacheEntry entry, TerminalRow line, int columns,
                                    int cursorX, int cursorShape, int cursorOverrideColor,
                                    int selectionX1, int selectionX2, boolean reverseVideo,
                                    long paletteHash) {
        entry.count = mRunCount;
        entry.generation = line.getContentGeneration();
        entry.hasVectorText = mRunHasVectorText;
        entry.cursorRunIndex = mRunCursorIndex;
        entry.cursorRunCount = mRunCursorCount;
        entry.columns = columns;
        entry.cursorX = cursorX;
        entry.cursorShape = cursorShape;
        entry.cursorOverrideColor = cursorOverrideColor;
        entry.selectionX1 = selectionX1;
        entry.selectionX2 = selectionX2;
        entry.reverseVideo = reverseVideo;
        entry.paletteHash = paletteHash;
        entry.textSizePx = mTextSizePx;
        entry.fontWidth = mFontWidth;
        entry.typeface = mTypeface;
        entry.cellFitted = mCellFitted;
        final int runCount = mRunCount;
        final int[] runs = entry.data;
        buildVisualDrawLists(entry, runs, runCount, line, line.mText, mBackgroundAlpha);
    }

    /** Span layout for {@link VisualRunCacheEntry#textSpans}. */
    private static final int VISUAL_SPAN_START_COLUMN = 0;
    private static final int VISUAL_SPAN_WIDTH_COLUMNS = 1;
    private static final int VISUAL_SPAN_START_CHAR = 2;
    private static final int VISUAL_SPAN_CHAR_COUNT = 3;
    private static final int VISUAL_SPAN_EFFECT = 4;
    private static final int VISUAL_SPAN_FORE_COLOR = 5;
    private static final int VISUAL_SPAN_UNDERLINE_COLOR = 6;
    private static final int VISUAL_SPAN_FLAGS = 7;
    /**
     * Precomputed average advance of a styled all-single-column span, stored as raw float bits.
     * The natural advance depends only on the span text and style, which are fixed for the cache
     * entry, so a frame hit avoids hashing the text and probing the run-advance cache again.
     * NaN marks spans that still measure on demand (slow cluster walk or unstyled).
     */
    private static final int VISUAL_SPAN_STYLED_ADVANCE = 8;
    /**
     * Slice of {@link VisualRunCacheEntry#slowTextOps} for a span that takes the slow cluster
     * walk. All-single-column spans store a zero count and never read the slice.
     */
    private static final int VISUAL_SPAN_SLOW_OFFSET = 9;
    private static final int VISUAL_SPAN_SLOW_COUNT = 10;
    /**
     * Lazily computed shaped-run cache hash for an all-single-column ASCII span, stored as two
     * 32-bit halves. Zero means not computed yet; the hash only depends on the span text and the
     * renderer shaping configuration, so a frame hit avoids hashing every character again.
     */
    private static final int VISUAL_SPAN_SHAPED_HASH_LOW = 11;
    private static final int VISUAL_SPAN_SHAPED_HASH_HIGH = 12;
    private static final int VISUAL_SPAN_STRIDE = 13;

    /**
     * Draw-operation layout for {@link VisualRunCacheEntry#slowTextOps}. A uniform op maps to
     * {@link #drawVisualTextUniform}; a cluster op maps to {@link #drawVisualTextCluster} with
     * its natural width already measured. Flags hold {@link #VISUAL_OP_CLUSTER} and
     * {@link #VISUAL_OP_ASCII}.
     */
    private static final int VISUAL_OP_FLAGS = 0;
    private static final int VISUAL_OP_START_COLUMN = 1;
    private static final int VISUAL_OP_START_CHAR = 2;
    private static final int VISUAL_OP_CHAR_COUNT = 3;
    private static final int VISUAL_OP_SPAN_COLUMNS = 4;
    /** Uniform: natural advance bits. Cluster: measured shaped-run width bits. */
    private static final int VISUAL_OP_VALUE = 5;
    /** Uniform styled average advance bits; NaN when on-demand or unused. */
    private static final int VISUAL_OP_STYLED_ADVANCE = 6;
    /** Lazily computed shaped-run cache hash for an ASCII uniform op (two 32-bit halves). */
    private static final int VISUAL_OP_SHAPED_HASH_LOW = 7;
    private static final int VISUAL_OP_SHAPED_HASH_HIGH = 8;
    private static final int VISUAL_OP_STRIDE = 9;
    private static final int VISUAL_OP_CLUSTER = 1;
    private static final int VISUAL_OP_ASCII = 1 << 1;
    private static final int VISUAL_STYLED_MASK = TextStyle.CHARACTER_ATTRIBUTE_BOLD
        | TextStyle.CHARACTER_ATTRIBUTE_BLINK
        | TextStyle.CHARACTER_ATTRIBUTE_ITALIC;
    private static final int VISUAL_SPAN_MISMATCH = 1;
    private static final int VISUAL_SPAN_EMOJI = 1 << 1;
    private static final int VISUAL_SPAN_ASCII = 1 << 2;
    private static final int VISUAL_SPAN_ALL_SINGLE_COLUMN = 1 << 3;
    private static final int VISUAL_SPAN_DECORATION = 1 << 4;
    /**
     * Set once when the span was validated as an isolated emoji cluster whose geometry the batch
     * replay reproduces exactly. The per-frame text pass then only tests this bit instead of
     * re-running the predicate and the native/Java cluster lookup for every fragment.
     */
    private static final int VISUAL_SPAN_BATCHABLE = 1 << 5;
    /** Span is a block-fill run, drawn with SRC_ATOP on a translucent terminal. */
    private static final int VISUAL_SPAN_BLOCK_FILL = 1 << 6;
    /** Batch descriptor layout in {@link VisualRunCacheEntry#emojiBatches}. */
    private static final int VISUAL_BATCH_FIRST_SPAN = 0;
    private static final int VISUAL_BATCH_SPAN_END = 1;
    private static final int VISUAL_BATCH_FRAGMENT_OFFSET = 2;
    private static final int VISUAL_BATCH_FRAGMENT_COUNT = 3;
    private static final int VISUAL_BATCH_TEXT_START = 4;
    private static final int VISUAL_BATCH_TEXT_COUNT = 5;
    /**
     * Per-batch aggregate of the resolved fragment shapes: glyph total (negative for unknown or
     * permanently rejected) and segment total. Persisted in the row cache entry so steady frames
     * replay a ready batch without rescanning every fragment token.
     */
    private static final int VISUAL_BATCH_RESOLVED_GLYPHS = 6;
    private static final int VISUAL_BATCH_RESOLVED_SEGMENTS = 7;
    private static final int VISUAL_BATCH_STRIDE = 8;

    /**
     * Precompute the decoded local-graphic spans and the merged vector-text spans once per
     * cache miss. The merge rules are exactly those of {@link #canMergeVisualTextInto}; doing
     * them here keeps the per-frame text pass to field reads and one draw call per span.
     */
    private void buildVisualDrawLists(VisualRunCacheEntry entry, int[] runs,
                                      int runCount, TerminalRow line, char[] text,
                                      int backgroundAlpha) {
        int[] spans = entry.textSpans;
        final int spanCapacity = Math.max(0, runCount) * VISUAL_SPAN_STRIDE;
        if (spans == null || spans.length < spanCapacity) {
            spans = new int[spanCapacity];
            entry.textSpans = spans;
        }
        int[] backgroundRects = entry.backgroundRects;
        final int rectCapacity = Math.max(0, runCount) * 3;
        if (backgroundRects == null || backgroundRects.length < rectCapacity) {
            backgroundRects = new int[rectCapacity];
            entry.backgroundRects = backgroundRects;
        }
        int backgroundRectCount = 0;
        boolean backgroundActive = false;
        // The configured background alpha is frame-wide; apply it to cached rect colours once.
        final boolean opaqueBackground = backgroundAlpha >= 255;
        int activeBackgroundColor = 0;
        int activeBackgroundStart = 0;
        int activeBackgroundEnd = 0;
        int spanCount = 0;
        int minifontGlyphCount = 0;
        int activeSpan = -1;
        int activeFirstBase = -1;
        int activeEndChar = 0;
        int activeEndColumn = 0;
        boolean activeCanExtend = false;
        boolean anyMinifontDecoration = false;
        boolean anyStyledUniformSpan = false;
        boolean anyCompiledSlowSpan = false;
        boolean anyBatchableSpan = false;
        final boolean emojiBatchActive = isEmojiBatchCacheActiveForFrame();
        for (int i = 0; i < runCount; i++) {
            final int base = i * RUN_STRIDE;
            // Coalesce painted backgrounds in the same run pass that builds the text and
            // minifont lists. This used to be a second full scan (buildBackgroundRects), and
            // the visual background miss used to merge the runs once more just to draw them.
            final int backgroundMode = runs[base + RUN_BACKGROUND_MODE];
            if (backgroundMode == RUN_BG_NONE) {
                if (backgroundActive) {
                    final int out = backgroundRectCount * 3;
                    backgroundRects[out] = activeBackgroundStart;
                    backgroundRects[out + 1] = activeBackgroundEnd;
                    backgroundRects[out + 2] = opaqueBackground
                        ? activeBackgroundColor
                        : (activeBackgroundColor & 0x00FFFFFF) | (backgroundAlpha << 24);
                    backgroundRectCount++;
                    backgroundActive = false;
                }
            } else {
                final int backgroundColor = runs[base + RUN_BACK_COLOR];
                // RUN_BG_NONE was handled above, so every drawn run has the same non-none mode;
                // only the resolved colour decides whether it extends the active rectangle.
                if (backgroundActive && backgroundColor == activeBackgroundColor) {
                    activeBackgroundEnd = runs[base + RUN_START_COLUMN]
                        + runs[base + RUN_WIDTH_COLUMNS];
                } else {
                    if (backgroundActive) {
                        final int out = backgroundRectCount * 3;
                        backgroundRects[out] = activeBackgroundStart;
                        backgroundRects[out + 1] = activeBackgroundEnd;
                        backgroundRects[out + 2] = opaqueBackground
                            ? activeBackgroundColor
                            : (activeBackgroundColor & 0x00FFFFFF) | (backgroundAlpha << 24);
                        backgroundRectCount++;
                    }
                    backgroundActive = true;
                    activeBackgroundColor = backgroundColor;
                    activeBackgroundStart = runs[base + RUN_START_COLUMN];
                    activeBackgroundEnd = activeBackgroundStart + runs[base + RUN_WIDTH_COLUMNS];
                }
            }
            final int charCount = runs[base + RUN_CHAR_COUNT];
            final int effect = runs[base + RUN_EFFECT];
            if (charCount <= 0
                    || (effect & TextStyle.CHARACTER_ATTRIBUTE_INVISIBLE) != 0) {
                continue;
            }
            if (runs[base + RUN_MINIFONT] != 0) {
                final int foreColor = runs[base + RUN_FORE_COLOR];
                final int underlineColor = runs[base + RUN_UNDERLINE_COLOR];
                final int decorationFlags = visualDecorationFlags(effect);
                if ((decorationFlags & VISUAL_GLYPH_DECORATION_MASK) != 0) {
                    anyMinifontDecoration = true;
                }
                entry.minifontGlyphs = ensureGlyphArrayCapacity(entry.minifontGlyphs,
                    minifontGlyphCount, charCount);
                minifontGlyphCount = appendMinifontGlyphSpans(entry.minifontGlyphs,
                    minifontGlyphCount, text, runs[base + RUN_START_COLUMN],
                    runs[base + RUN_START_CHAR], charCount, foreColor,
                    decorationFlags,
                    underlineColor == 0 ? foreColor : underlineColor);
                // The previous loop stopped merging at a non-plain minifont run.
                activeSpan = -1;
                activeFirstBase = -1;
                activeCanExtend = false;
                continue;
            }
            final int startColumn = runs[base + RUN_START_COLUMN];
            final int startChar = runs[base + RUN_START_CHAR];
            final int endChar = startChar + charCount;
            final int endColumn = startColumn + runs[base + RUN_WIDTH_COLUMNS];
            if (activeSpan >= 0 && activeCanExtend
                    && canMergeVisualTextInto(runs, activeFirstBase, base,
                        activeEndChar, activeEndColumn)) {
                final int offset = activeSpan;
                spans[offset + VISUAL_SPAN_WIDTH_COLUMNS] =
                    endColumn - spans[offset + VISUAL_SPAN_START_COLUMN];
                spans[offset + VISUAL_SPAN_CHAR_COUNT] =
                    endChar - spans[offset + VISUAL_SPAN_START_CHAR];
                int flags = spans[offset + VISUAL_SPAN_FLAGS];
                if (runs[base + RUN_ASCII_ONLY] == 0) {
                    flags &= ~VISUAL_SPAN_ASCII;
                }
                if (runs[base + RUN_ALL_SINGLE_COLUMN] == 0) {
                    flags &= ~VISUAL_SPAN_ALL_SINGLE_COLUMN;
                }
                spans[offset + VISUAL_SPAN_FLAGS] = flags;
                // The merged span covers more text; drop any hash cached for the old range.
                spans[offset + VISUAL_SPAN_SHAPED_HASH_LOW] = 0;
                spans[offset + VISUAL_SPAN_SHAPED_HASH_HIGH] = 0;
                if ((flags & VISUAL_SPAN_ALL_SINGLE_COLUMN) == 0) {
                    if ((flags & VISUAL_SPAN_BATCHABLE) != 0 && emojiBatchActive) {
                        spans[offset + VISUAL_SPAN_SLOW_OFFSET] = 0;
                        spans[offset + VISUAL_SPAN_SLOW_COUNT] = 0;
                    } else {
                        anyCompiledSlowSpan = true;
                    }
                } else if ((effect & VISUAL_STYLED_MASK) != 0) {
                    anyStyledUniformSpan = true;
                }
                if ((flags & VISUAL_SPAN_BATCHABLE) != 0) {
                    anyBatchableSpan = true;
                }
                activeEndChar = endChar;
                activeEndColumn = endColumn;
                continue;
            }
            final int offset = spanCount * VISUAL_SPAN_STRIDE;
            spans[offset + VISUAL_SPAN_START_COLUMN] = startColumn;
            spans[offset + VISUAL_SPAN_WIDTH_COLUMNS] = runs[base + RUN_WIDTH_COLUMNS];
            spans[offset + VISUAL_SPAN_START_CHAR] = startChar;
            spans[offset + VISUAL_SPAN_CHAR_COUNT] = charCount;
            spans[offset + VISUAL_SPAN_EFFECT] = effect;
            spans[offset + VISUAL_SPAN_FORE_COLOR] = runs[base + RUN_FORE_COLOR];
            spans[offset + VISUAL_SPAN_UNDERLINE_COLOR] = runs[base + RUN_UNDERLINE_COLOR];
            int flags = 0;
            if (runs[base + RUN_FONT_WIDTH_MISMATCH] != 0) {
                flags |= VISUAL_SPAN_MISMATCH;
            }
            if (runs[base + RUN_EMOJI_CLUSTER] != 0) {
                flags |= VISUAL_SPAN_EMOJI;
            }
            if (runs[base + RUN_ASCII_ONLY] != 0) {
                flags |= VISUAL_SPAN_ASCII;
            }
            if (runs[base + RUN_ALL_SINGLE_COLUMN] != 0) {
                flags |= VISUAL_SPAN_ALL_SINGLE_COLUMN;
            }
            if ((effect & PAINTED_DECORATION_MASK) != 0) {
                flags |= VISUAL_SPAN_DECORATION;
            }
            if (runs[base + RUN_EMOJI_BATCHABLE] != 0) {
                flags |= VISUAL_SPAN_BATCHABLE;
            }
            if (runs[base + RUN_BLOCK_FILL] != 0) {
                flags |= VISUAL_SPAN_BLOCK_FILL;
            }
            spans[offset + VISUAL_SPAN_FLAGS] = flags;
            spans[offset + VISUAL_SPAN_SHAPED_HASH_LOW] = 0;
            spans[offset + VISUAL_SPAN_SHAPED_HASH_HIGH] = 0;
            if ((flags & VISUAL_SPAN_ALL_SINGLE_COLUMN) == 0) {
                if ((flags & VISUAL_SPAN_BATCHABLE) != 0 && emojiBatchActive) {
                    spans[offset + VISUAL_SPAN_SLOW_OFFSET] = 0;
                    spans[offset + VISUAL_SPAN_SLOW_COUNT] = 0;
                } else {
                    anyCompiledSlowSpan = true;
                }
            } else if ((effect & VISUAL_STYLED_MASK) != 0) {
                anyStyledUniformSpan = true;
            }
            if ((flags & VISUAL_SPAN_BATCHABLE) != 0) {
                anyBatchableSpan = true;
            }
            spanCount++;
            activeSpan = offset;
            activeFirstBase = base;
            activeEndChar = endChar;
            activeEndColumn = endColumn;
            activeCanExtend = runs[base + RUN_BLOCK_FILL] == 0
                && runs[base + RUN_EMOJI_CLUSTER] == 0
                && runs[base + RUN_FONT_WIDTH_MISMATCH] == 0;
        }
        if (backgroundActive) {
            final int out = backgroundRectCount * 3;
            backgroundRects[out] = activeBackgroundStart;
            backgroundRects[out + 1] = activeBackgroundEnd;
            backgroundRects[out + 2] = opaqueBackground
                ? activeBackgroundColor
                : (activeBackgroundColor & 0x00FFFFFF) | (backgroundAlpha << 24);
            backgroundRectCount++;
        }
        entry.backgroundRectCount = backgroundRectCount;
        entry.textSpanCount = spanCount;
        if (anyStyledUniformSpan) {
            buildVisualSpanStyledAdvances(spans, spanCount, text);
        }
        if (anyCompiledSlowSpan) {
            buildVisualSlowTextOps(entry, spans, spanCount, line, text);
        }
        buildVisualEmojiBatchPlan(entry, spans, spanCount, text, anyBatchableSpan);
        entry.slowOpsReadyForDisabledEmoji = !emojiBatchActive;
        entry.minifontGlyphCount = minifontGlyphCount;
        if (anyMinifontDecoration) {
            buildMinifontDecorations(entry);
        } else {
            entry.minifontDecorationCount = 0;
        }
    }

    /**
     * Precompute the styled advance for spans that will take the uniform visual draw path.
     * {@link #drawVisualTextUniform} otherwise hashes the whole span and probes the run-advance
     * cache on every frame just to recover a value fixed by the cached span's text and paint.
     * Slow-path spans keep the on-demand measurement because their cluster walk can split them.
     */
    private void buildVisualSpanStyledAdvances(int[] spans, int spanCount, char[] text) {
        for (int i = 0; i < spanCount; i++) {
            final int offset = i * VISUAL_SPAN_STRIDE;
            final int effect = spans[offset + VISUAL_SPAN_EFFECT];
            final int flags = spans[offset + VISUAL_SPAN_FLAGS];
            final int advanceOffset = offset + VISUAL_SPAN_STYLED_ADVANCE;
            if ((flags & VISUAL_SPAN_ALL_SINGLE_COLUMN) == 0
                    || (effect & VISUAL_STYLED_MASK) == 0) {
                spans[advanceOffset] = Float.floatToRawIntBits(Float.NaN);
                continue;
            }
            final Paint paint = visualTextPaint(effect, spans[offset + VISUAL_SPAN_FORE_COLOR]);
            final float advance = measureVisualRunAdvance(paint, text,
                spans[offset + VISUAL_SPAN_START_CHAR],
                spans[offset + VISUAL_SPAN_CHAR_COUNT],
                (flags & VISUAL_SPAN_ASCII) != 0);
            spans[advanceOffset] = Float.floatToRawIntBits(advance);
        }
    }

    /**
     * Compile the cluster walk for every slow-path span into flat draw operations. The
     * decomposition into uniform segments, atomic groups and centre-drawn clusters, together
     * with their measured advances and shaped-run widths, depends only on the row text and the
     * cached font inputs. Replaying the compiled slice avoids re-walking clusters, probing cell
     * layout and hashing every cluster in the run-advance cache on each frame.
     */
    private void buildVisualSlowTextOps(VisualRunCacheEntry entry, int[] spans, int spanCount,
                                        TerminalRow line, char[] text) {
        final int nativeColumns =
            line != null && line.hasCellLayout() ? line.getColumns() : 0;
        int opCount = 0;
        for (int i = 0; i < spanCount; i++) {
            final int offset = i * VISUAL_SPAN_STRIDE;
            final int flags = spans[offset + VISUAL_SPAN_FLAGS];
            final int charCount = spans[offset + VISUAL_SPAN_CHAR_COUNT];
            // Batchable emoji spans are normally drawn from the precomputed emoji batch plan
            // and never reach this slow path; compiling their cluster walk would measure every
            // emoji during row build for a plan a batch hit skips entirely. On a batch miss or
            // rejection they keep the original on-demand cluster walk.
            if ((flags & VISUAL_SPAN_ALL_SINGLE_COLUMN) != 0 || charCount <= 0
                    || ((flags & VISUAL_SPAN_BATCHABLE) != 0
                        && isEmojiBatchCacheActiveForFrame())) {
                spans[offset + VISUAL_SPAN_SLOW_OFFSET] = 0;
                spans[offset + VISUAL_SPAN_SLOW_COUNT] = 0;
                continue;
            }
            final int effect = spans[offset + VISUAL_SPAN_EFFECT];
            final int foreColor = spans[offset + VISUAL_SPAN_FORE_COLOR];
            final boolean fontWidthMismatch = (flags & VISUAL_SPAN_MISMATCH) != 0;
            final boolean emojiCluster = (flags & VISUAL_SPAN_EMOJI) != 0;
            final boolean styled = (effect & VISUAL_STYLED_MASK) != 0;
            final int startOp = opCount;
            int index = spans[offset + VISUAL_SPAN_START_CHAR];
            final int end = index + charCount;
            int column = spans[offset + VISUAL_SPAN_START_COLUMN];
            int segmentStart = -1;
            int segmentColumn = 0;
            int segmentChars = 0;
            boolean segmentAscii = false;
            while (index < end) {
                final long cluster = visualClusterSpan(line, nativeColumns, text, index,
                    column, end);
                final int clusterEnd = (int) (cluster >>> 32);
                final int clusterWidth = (int) (cluster & 0xFFFFFFFFL);
                final boolean atomic = clusterEnd - index == 1;
                if (!(fontWidthMismatch || emojiCluster || clusterWidth != 1 || !atomic)) {
                    if (segmentStart < 0) {
                        segmentStart = index;
                        segmentColumn = column;
                        segmentChars = 0;
                        segmentAscii = true;
                    }
                    segmentChars++;
                    segmentAscii &= text[index] >= 0x20 && text[index] < 0x7F;
                    column++;
                    index = clusterEnd;
                    continue;
                }
                if (segmentStart >= 0) {
                    opCount = appendVisualSlowOp(entry, opCount, 0, segmentColumn,
                        segmentStart, segmentChars, 1,
                        Float.floatToRawIntBits(mFontWidth),
                        styledAdvanceBits(effect, foreColor, styled, text, segmentStart,
                            segmentChars, segmentAscii));
                    segmentStart = -1;
                }
                if (atomic && clusterWidth > 0) {
                    final float advance = measureCodePoint(text[index], text, index, 1);
                    if (advance > 0f) {
                        final int groupEnd = scanAtomicGroupEnd(line, nativeColumns, text,
                            index, column, end, clusterWidth, advance);
                        final boolean ascii = segmentAsciiOf(text, index, groupEnd);
                        opCount = appendVisualSlowOp(entry, opCount,
                            ascii ? VISUAL_OP_ASCII : 0, column, index, groupEnd - index,
                            clusterWidth, Float.floatToRawIntBits(advance),
                            styledAdvanceBits(effect, foreColor, styled, text, index,
                                groupEnd - index, ascii));
                        column += (groupEnd - index) * clusterWidth;
                        index = groupEnd;
                        continue;
                    }
                }
                final int spanColumns = clusterWidth > 0 ? clusterWidth : 1;
                final Paint paint = visualTextPaint(effect, foreColor);
                final float naturalWidth = measureRunWidth(paint, text, index,
                    clusterEnd - index, false);
                opCount = appendVisualSlowOp(entry, opCount, VISUAL_OP_CLUSTER, column,
                    index, clusterEnd - index, spanColumns,
                    Float.floatToRawIntBits(naturalWidth),
                    Float.floatToRawIntBits(Float.NaN));
                if (clusterWidth > 0) {
                    column += clusterWidth;
                }
                index = clusterEnd;
            }
            if (segmentStart >= 0) {
                opCount = appendVisualSlowOp(entry, opCount, 0, segmentColumn,
                    segmentStart, segmentChars, 1,
                    Float.floatToRawIntBits(mFontWidth),
                    styledAdvanceBits(effect, foreColor, styled, text, segmentStart,
                        segmentChars, segmentAscii));
            }
            spans[offset + VISUAL_SPAN_SLOW_OFFSET] = startOp;
            spans[offset + VISUAL_SPAN_SLOW_COUNT] = opCount - startOp;
        }
    }

    private int styledAdvanceBits(int effect, int foreColor, boolean styled, char[] text,
                                  int startChar, int charCount, boolean asciiOnly) {
        if (!styled) {
            return Float.floatToRawIntBits(Float.NaN);
        }
        final Paint paint = visualTextPaint(effect, foreColor);
        return Float.floatToRawIntBits(measureVisualRunAdvance(paint, text, startChar,
            charCount, asciiOnly));
    }

    private static int appendVisualSlowOp(VisualRunCacheEntry entry, int count, int flags,
                                          int startColumn, int startChar, int charCount,
                                          int spanColumns, int valueBits,
                                          int styledAdvanceBits) {
        final int base = count * VISUAL_OP_STRIDE;
        int[] ops = entry.slowTextOps;
        if (ops == null || base + VISUAL_OP_STRIDE > ops.length) {
            int capacity = ops == null ? 16 * VISUAL_OP_STRIDE : ops.length * 2;
            if (capacity < base + VISUAL_OP_STRIDE) {
                capacity = base + VISUAL_OP_STRIDE;
            }
            final int[] grown = new int[capacity];
            if (ops != null && base > 0) {
                System.arraycopy(ops, 0, grown, 0, base);
            }
            entry.slowTextOps = ops = grown;
        }
        ops[base + VISUAL_OP_FLAGS] = flags;
        ops[base + VISUAL_OP_START_COLUMN] = startColumn;
        ops[base + VISUAL_OP_START_CHAR] = startChar;
        ops[base + VISUAL_OP_CHAR_COUNT] = charCount;
        ops[base + VISUAL_OP_SPAN_COLUMNS] = spanColumns;
        ops[base + VISUAL_OP_VALUE] = valueBits;
        ops[base + VISUAL_OP_STYLED_ADVANCE] = styledAdvanceBits;
        ops[base + VISUAL_OP_SHAPED_HASH_LOW] = 0;
        ops[base + VISUAL_OP_SHAPED_HASH_HIGH] = 0;
        return count + 1;
    }

    private static final int VISUAL_DECORATION_START_COLUMN = 0;
    private static final int VISUAL_DECORATION_END_COLUMN = 1;
    private static final int VISUAL_DECORATION_COLOR = 2;
    private static final int VISUAL_DECORATION_UNDERLINE_COLOR = 3;
    private static final int VISUAL_DECORATION_FLAGS = 4;
    private static final int VISUAL_DECORATION_STRIDE = 5;

    /** Coalesce the decoded minifont spans into contiguous decoration runs once per miss. */
    private static void buildMinifontDecorations(VisualRunCacheEntry entry) {
        final int glyphCount = entry.minifontGlyphCount;
        if (glyphCount <= 0) {
            entry.minifontDecorationCount = 0;
            return;
        }
        int[] decorations = entry.minifontDecorations;
        final int needed = glyphCount * VISUAL_DECORATION_STRIDE;
        if (decorations == null || decorations.length < needed) {
            decorations = new int[needed];
            entry.minifontDecorations = decorations;
        }
        final int[] glyphs = entry.minifontGlyphs;
        int decorationCount = 0;
        int runStartColumn = -1;
        int runEndColumn = -1;
        int runColor = 0;
        int runUnderlineColor = 0;
        int runFlags = 0;
        for (int i = 0, base = 0; i < glyphCount; i++, base += VISUAL_GLYPH_STRIDE) {
            final int column = glyphs[base];
            final int color = glyphs[base + 2];
            final int flags = glyphs[base + 3] & VISUAL_GLYPH_DECORATION_MASK;
            final int count = glyphs[base + 4];
            final int underlineColor = glyphs[base + VISUAL_GLYPH_UNDERLINE_COLOR];
            if (count <= 0) {
                continue;
            }
            final int lastColumn = column + count - 1;
            if (flags == 0) {
                if (runStartColumn >= 0) {
                    decorations = writeMinifontDecorationRun(decorations, decorationCount++,
                        runStartColumn, runEndColumn, runColor, runUnderlineColor, runFlags);
                    runStartColumn = -1;
                }
                continue;
            }
            if (isSameDecorationRun(runStartColumn, flags, runFlags, color, runColor,
                    underlineColor, runUnderlineColor, column, runEndColumn)) {
                runEndColumn = lastColumn;
                continue;
            }
            if (runStartColumn >= 0) {
                decorations = writeMinifontDecorationRun(decorations, decorationCount++,
                    runStartColumn, runEndColumn, runColor, runUnderlineColor, runFlags);
            }
            runStartColumn = column;
            runEndColumn = lastColumn;
            runColor = color;
            runUnderlineColor = underlineColor;
            runFlags = flags;
        }
        if (runStartColumn >= 0) {
            decorations = writeMinifontDecorationRun(decorations, decorationCount++,
                runStartColumn, runEndColumn, runColor, runUnderlineColor, runFlags);
        }
        entry.minifontDecorations = decorations;
        entry.minifontDecorationCount = decorationCount;
    }

    private static int[] writeMinifontDecorationRun(int[] decorations, int index,
                                                    int startColumn, int endColumn,
                                                    int color, int underlineColor,
                                                    int flags) {
        final int offset = index * VISUAL_DECORATION_STRIDE;
        decorations[offset + VISUAL_DECORATION_START_COLUMN] = startColumn;
        decorations[offset + VISUAL_DECORATION_END_COLUMN] = endColumn;
        decorations[offset + VISUAL_DECORATION_COLOR] = color;
        decorations[offset + VISUAL_DECORATION_UNDERLINE_COLOR] = underlineColor;
        decorations[offset + VISUAL_DECORATION_FLAGS] = flags;
        return decorations;
    }

    /**
     * Build the row's visual emoji batch plan once per cache miss. Spans are still produced in
     * draw order; this pass only groups isolated batchable emoji fragments, optionally looking
     * through invisible ASCII-space spans that paint no ink, and computes each batch's
     * position-independent cache hash. Nothing here changes how an individual fragment is
     * shaped, measured or placed.
     */
    private void buildVisualEmojiBatchPlan(VisualRunCacheEntry entry, int[] spans, int spanCount,
                                           char[] text, boolean anyBatchableSpan) {
        final boolean hadEmojiBatches = entry.emojiBatchCount > 0;
        entry.emojiBatchCount = 0;
        entry.emojiPlanDeferred = false;
        if (hadEmojiBatches && entry.emojiFragmentData != null) {
            // The plan is rebuilt only when the row content or its cached inputs changed, so any
            // resolved fragments from the previous plan are stale and must not stay reachable.
            // A row that had no batches already left the array clear, so avoid refilling it on
            // every rebuild of an ordinary text row.
            Arrays.fill(entry.emojiFragmentData, null);
        }
        final EmojiBatchShapedCache cache = emojiBatchShapedCacheForFrame();
        if (!anyBatchableSpan || spanCount <= 0 || !mEmojiBatchShaping || cache == null) {
            entry.emojiPlanDeferred = anyBatchableSpan && spanCount > 0
                && mEmojiBatchShaping && mEmojiBatchShapedCache != null;
            return;
        }
        final int fragmentCapacity = spanCount * EmojiBatchShapedCache.FRAGMENT_STRIDE;
        int[] fragments = entry.emojiFragments;
        long[] fragmentHashes = entry.emojiFragmentHashes;
        int[] batches = entry.emojiBatches;
        final long configHash = cache.configHash;
        final long fragmentHashBase = EmojiBatchShapedCache.hashFragmentBase(configHash,
            EmojiBatchShapedCache.MODE_VISUAL, 0, mTextPaintScaleXBits, mTextPaintSizeBits,
            false);
        int fragmentTotal = 0;
        int batchCount = 0;
        for (int i = 0; i < spanCount; ) {
            final int offset = i * VISUAL_SPAN_STRIDE;
            if ((spans[offset + VISUAL_SPAN_FLAGS] & VISUAL_SPAN_BATCHABLE) == 0) {
                i++;
                continue;
            }
            if (fragmentTotal == 0) {
                // Allocate the batch scratch arrays only when the row actually has a
                // batchable emoji fragment; ordinary text rows keep them empty.
                if (fragments == null || fragments.length < fragmentCapacity) {
                    fragments = new int[fragmentCapacity];
                    entry.emojiFragments = fragments;
                }
                if (fragmentHashes == null || fragmentHashes.length < spanCount) {
                    fragmentHashes = new long[spanCount];
                    entry.emojiFragmentHashes = fragmentHashes;
                }
            }
            final int firstSpan = i;
            final int foreColor = spans[offset + VISUAL_SPAN_FORE_COLOR];
            final int batchColumn = spans[offset + VISUAL_SPAN_START_COLUMN];
            final int batchStartChar = spans[offset + VISUAL_SPAN_START_CHAR];
            final int firstSpanColumns = spans[offset + VISUAL_SPAN_WIDTH_COLUMNS];
            final int firstCharCount = spans[offset + VISUAL_SPAN_CHAR_COUNT];
            int curColumn = batchColumn + firstSpanColumns;
            int curChar = batchStartChar + firstCharCount;
            final int fragmentOffset = fragmentTotal;
            int fragmentCount = 1;
            int f = fragmentTotal;
            fragments[f + EmojiBatchShapedCache.FRAGMENT_START] = 0;
            fragments[f + EmojiBatchShapedCache.FRAGMENT_CHAR_COUNT] = firstCharCount;
            fragments[f + EmojiBatchShapedCache.FRAGMENT_COLUMN] = 0;
            fragments[f + EmojiBatchShapedCache.FRAGMENT_SPAN_COLUMNS] = firstSpanColumns;
            fragments[f + EmojiBatchShapedCache.FRAGMENT_TEXT_COLUMNS] = firstSpanColumns;
            fragmentHashes[fragmentOffset / EmojiBatchShapedCache.FRAGMENT_STRIDE] =
                EmojiBatchShapedCache.hashFragmentFromBase(fragmentHashBase, text,
                    batchStartChar, firstCharCount);
            fragmentTotal += EmojiBatchShapedCache.FRAGMENT_STRIDE;
            int lastSpan = i;
            int j = i + 1;
            while (j < spanCount) {
                final int nextOffset = j * VISUAL_SPAN_STRIDE;
                final int nextFlags = spans[nextOffset + VISUAL_SPAN_FLAGS];
                if ((nextFlags & VISUAL_SPAN_BATCHABLE) != 0) {
                    // Batchable spans exclude styled, invisible and decorated effects, so the
                    // only per-span paint input that changes their ink is the resolved foreground
                    // colour; effect/underline metadata must not split a replay batch.
                    if (spans[nextOffset + VISUAL_SPAN_FORE_COLOR] != foreColor) {
                        break;
                    }
                    if (spans[nextOffset + VISUAL_SPAN_START_COLUMN] != curColumn
                            || spans[nextOffset + VISUAL_SPAN_START_CHAR] != curChar) {
                        break;
                    }
                    if (fragmentCount >= EmojiBatchShapedCache.MAX_FRAGMENTS) {
                        break;
                    }
                    final int nextCharCount = spans[nextOffset + VISUAL_SPAN_CHAR_COUNT];
                    final int nextEndChar = curChar + nextCharCount;
                    if (nextEndChar - batchStartChar > EmojiBatchShapedCache.MAX_CHARS) {
                        break;
                    }
                    final int nextSpanColumns = spans[nextOffset + VISUAL_SPAN_WIDTH_COLUMNS];
                    f = fragmentTotal;
                    fragments[f + EmojiBatchShapedCache.FRAGMENT_START] =
                        curChar - batchStartChar;
                    fragments[f + EmojiBatchShapedCache.FRAGMENT_CHAR_COUNT] = nextCharCount;
                    fragments[f + EmojiBatchShapedCache.FRAGMENT_COLUMN] =
                        curColumn - batchColumn;
                    fragments[f + EmojiBatchShapedCache.FRAGMENT_SPAN_COLUMNS] =
                        nextSpanColumns;
                    fragments[f + EmojiBatchShapedCache.FRAGMENT_TEXT_COLUMNS] =
                        nextSpanColumns;
                    fragmentHashes[fragmentTotal / EmojiBatchShapedCache.FRAGMENT_STRIDE] =
                        EmojiBatchShapedCache.hashFragmentFromBase(fragmentHashBase, text,
                            curChar, nextCharCount);
                    fragmentTotal += EmojiBatchShapedCache.FRAGMENT_STRIDE;
                    fragmentCount++;
                    curColumn += nextSpanColumns;
                    curChar = nextEndChar;
                    lastSpan = j;
                    j++;
                    continue;
                }
                // Between adjacent emoji fragments a painted span that is only ASCII spaces
                // draws no ink and has no decoration; it can be crossed without changing
                // z-order, so the next matching emoji fragment stays in the same batch. The
                // gap walk below validates the first span too, so no separate pre-check is
                // needed here.
                int gapSpan = j;
                int gapColumn = curColumn;
                int gapChar = curChar;
                boolean gapStopped = false;
                while (gapSpan < spanCount) {
                    final int gapOffset = gapSpan * VISUAL_SPAN_STRIDE;
                    final int gapFlags = spans[gapOffset + VISUAL_SPAN_FLAGS];
                    if ((gapFlags & VISUAL_SPAN_BATCHABLE) != 0) {
                        break;
                    }
                    if (spans[gapOffset + VISUAL_SPAN_START_COLUMN] != gapColumn
                            || spans[gapOffset + VISUAL_SPAN_START_CHAR] != gapChar) {
                        gapStopped = true;
                        break;
                    }
                    if (!isVisualSpaceGapSpan(spans, gapSpan, text)) {
                        gapStopped = true;
                        break;
                    }
                    gapColumn += spans[gapOffset + VISUAL_SPAN_WIDTH_COLUMNS];
                    gapChar += spans[gapOffset + VISUAL_SPAN_CHAR_COUNT];
                    gapSpan++;
                }
                if (gapStopped || gapSpan >= spanCount) {
                    break;
                }
                final int nextOffset2 = gapSpan * VISUAL_SPAN_STRIDE;
                final int nextFlags2 = spans[nextOffset2 + VISUAL_SPAN_FLAGS];
                if ((nextFlags2 & VISUAL_SPAN_BATCHABLE) == 0) {
                    break;
                }
                if (spans[nextOffset2 + VISUAL_SPAN_FORE_COLOR] != foreColor) {
                    break;
                }
                if (spans[nextOffset2 + VISUAL_SPAN_START_COLUMN] != gapColumn
                        || spans[nextOffset2 + VISUAL_SPAN_START_CHAR] != gapChar) {
                    break;
                }
                if (fragmentCount >= EmojiBatchShapedCache.MAX_FRAGMENTS) {
                    break;
                }
                final int nextEndChar = gapChar + spans[nextOffset2 + VISUAL_SPAN_CHAR_COUNT];
                if (nextEndChar - batchStartChar > EmojiBatchShapedCache.MAX_CHARS) {
                    break;
                }
                curColumn = gapColumn;
                curChar = gapChar;
                j = gapSpan;
            }
            final int textCount = curChar - batchStartChar;
            if (fragmentCount > 0 && textCount > 0) {
                final int needed = (batchCount + 1) * VISUAL_BATCH_STRIDE;
                if (batches == null || batches.length < needed) {
                    batches = batches == null ? new int[needed]
                        : java.util.Arrays.copyOf(batches, Math.max(needed,
                            batches.length * 2));
                    entry.emojiBatches = batches;
                }
                final int b = batchCount * VISUAL_BATCH_STRIDE;
                batches[b + VISUAL_BATCH_FIRST_SPAN] = firstSpan;
                batches[b + VISUAL_BATCH_SPAN_END] = lastSpan + 1;
                batches[b + VISUAL_BATCH_FRAGMENT_OFFSET] = fragmentOffset;
                batches[b + VISUAL_BATCH_FRAGMENT_COUNT] = fragmentCount;
                batches[b + VISUAL_BATCH_TEXT_START] = batchStartChar;
                batches[b + VISUAL_BATCH_TEXT_COUNT] = textCount;
                batches[b + VISUAL_BATCH_RESOLVED_GLYPHS] =
                    EmojiBatchShapedCache.PREPARED_UNKNOWN;
                batches[b + VISUAL_BATCH_RESOLVED_SEGMENTS] = 0;
                batchCount++;
            }
            i = lastSpan + 1;
        }
        entry.emojiBatches = batches;
        entry.emojiBatchCount = batchCount;
        final int fragmentCount = fragmentTotal / EmojiBatchShapedCache.FRAGMENT_STRIDE;
        if (fragmentCount > 0) {
            Object[] fragmentData = entry.emojiFragmentData;
            if (fragmentData == null || fragmentData.length < fragmentCount) {
                fragmentData = new Object[fragmentCount];
                entry.emojiFragmentData = fragmentData;
            }
        }
    }

    private static boolean isVisualSpaceGapSpan(int[] spans, int index, char[] text) {
        final int offset = index * VISUAL_SPAN_STRIDE;
        final int flags = spans[offset + VISUAL_SPAN_FLAGS];
        // A plain all-space span with no transform, emoji or decoration paints no ink at any
        // colour or effect, so its style metadata cannot affect the surrounding emoji replay.
        if ((flags & (VISUAL_SPAN_MISMATCH | VISUAL_SPAN_EMOJI | VISUAL_SPAN_DECORATION
                | VISUAL_SPAN_BATCHABLE)) != 0) {
            return false;
        }
        final int startChar = spans[offset + VISUAL_SPAN_START_CHAR];
        final int charCount = spans[offset + VISUAL_SPAN_CHAR_COUNT];
        if (charCount <= 0 || startChar < 0 || startChar + charCount > text.length) {
            return false;
        }
        for (int i = 0; i < charCount; i++) {
            if (text[startChar + i] != ' ') {
                return false;
            }
        }
        return true;
    }

    /**
     * Replay the bottom rows' cached minifont spans; the visual matrix is already installed for
     * the pass, so the entries are read directly without copying their glyph records.
     */
    private void flushVisualMinifontBatch(Canvas canvas, int firstRowIndex) {
        for (int rowIndex = firstRowIndex; rowIndex < mVisualRunRows; rowIndex++) {
            final VisualRunCacheEntry entry = mVisualRowEntries[rowIndex];
            if (entry == null || entry.minifontGlyphCount <= 0) {
                continue;
            }
            drawVisualMinifontRow(canvas, entry,
                mVisualRowBoundaries[rowIndex], mVisualRowBoundaries[rowIndex + 1]);
        }
    }

    /**
     * Draw one row's text from the runs captured by the visual background pre-pass. Backgrounds
     * and the cursor were already painted there, so empty and invisible runs need no second
     * visit; skipping them is pixel-identical and avoids a method call per trimmed tail.
     *
     * <p>Adjacent ordinary vector runs may be drawn as one shaped run even when their
     * backgrounds differ. The background pass has already painted every cell, so a text merge
     * only has to preserve the ink colour, effect bits and cursor colour. Runs that need their
     * own canvas transform (width mismatch, cell-fitted emoji clusters) or their own xfermode
     * (block fill) stay separate. The same predicate is unit-tested directly.</p>
     */
    /** Draw the row's precomputed merged vector-text spans, preserving run order. */
    private void drawStoredVisualTextRuns(Canvas canvas, TerminalRow line,
                                          VisualRunCacheEntry entry) {
        final char[] text = line.mText;
        final int count = entry.textSpanCount;
        final int[] spans = entry.textSpans;
        final boolean emojiBatchActive = isEmojiBatchCacheActiveForFrame();
        if (emojiBatchActive && entry.emojiBatchCount == 0 && entry.emojiPlanDeferred) {
            // The row was built with the cache disabled; promote its batchable spans once
            // now that an active frame can replay them.
            buildVisualEmojiBatchPlan(entry, spans, count, text, true);
        }
        final int[] batches = entry.emojiBatches;
        final int batchCount = entry.emojiBatchCount;
        if (batchCount == 0 || !emojiBatchActive) {
            if (batchCount > 0) {
                // The row was built while the emoji cache was active, so its batchable spans
                // skipped compiled slow ops. With the cache bypassed for this frame, restore
                // those ops once instead of re-measuring their clusters on every frame. The
                // stale batch plan is then ignored entirely.
                ensureVisualSlowOpsForDisabledEmoji(entry, line, text);
            }
            // Ordinary text rows have no emoji batch plan; skip the per-span batch-index
            // check and keep the loop to the single span call.
            for (int k = 0; k < count; k++) {
                drawVisualSpan(canvas, line, text, spans, k, entry);
            }
            return;
        }
        int i = 0;
        for (int batchIndex = 0; batchIndex < batchCount; batchIndex++) {
            final int base = batchIndex * VISUAL_BATCH_STRIDE;
            final int firstSpan = batches[base + VISUAL_BATCH_FIRST_SPAN];
            while (i < firstSpan) {
                drawVisualSpan(canvas, line, text, spans, i++, entry);
            }
            drawVisualEmojiBatchPlan(canvas, line, text, spans, entry, batchIndex);
            i = batches[base + VISUAL_BATCH_SPAN_END];
        }
        while (i < count) {
            drawVisualSpan(canvas, line, text, spans, i++, entry);
        }
    }

    /**
     * Compile missing slow-path draw operations for a cached row whose batchable emoji spans were
     * built while the emoji batch cache was enabled. Once compiled, later disabled frames replay
     * the spans directly without paying the legacy cluster walk again.
     */
    private void ensureVisualSlowOpsForDisabledEmoji(VisualRunCacheEntry entry,
                                                       TerminalRow line, char[] text) {
        if (entry.slowOpsReadyForDisabledEmoji) {
            return;
        }
        final int[] spans = entry.textSpans;
        final int count = entry.textSpanCount;
        for (int i = 0; i < count; i++) {
            final int offset = i * VISUAL_SPAN_STRIDE;
            final int flags = spans[offset + VISUAL_SPAN_FLAGS];
            final int charCount = spans[offset + VISUAL_SPAN_CHAR_COUNT];
            if ((flags & VISUAL_SPAN_ALL_SINGLE_COLUMN) == 0 && charCount > 0
                    && spans[offset + VISUAL_SPAN_SLOW_COUNT] == 0) {
                buildVisualSlowTextOps(entry, spans, count, line, text);
                break;
            }
        }
        entry.slowOpsReadyForDisabledEmoji = true;
    }

    /**
     * Replay one precomputed visual emoji batch. The fragments, text range and shaping hash were
     * computed when the row was built, so a frame only binds live geometry/paint and asks the
     * cache to replay; on the first appearance or a fallback the legacy span walk draws the
     * same range. A rejected batch keeps the legacy renderer correct and retries batchable
     * fragments individually (rare, cold path).
     */
    private void drawVisualEmojiBatchPlan(Canvas canvas, TerminalRow line, char[] text,
                                          int[] spans, VisualRunCacheEntry entry, int batchIndex) {
        final int bbase = batchIndex * VISUAL_BATCH_STRIDE;
        final int firstSpan = entry.emojiBatches[bbase + VISUAL_BATCH_FIRST_SPAN];
        final int spanEnd = entry.emojiBatches[bbase + VISUAL_BATCH_SPAN_END];
        final EmojiBatchShapedCache cache = emojiBatchShapedCacheForFrame();
        if (!mEmojiBatchShaping || cache == null) {
            for (int k = firstSpan; k < spanEnd; k++) {
                drawVisualSpan(canvas, line, text, spans, k, entry);
            }
            return;
        }
        final int firstOffset = firstSpan * VISUAL_SPAN_STRIDE;
        // Batchable spans are never bold/italic/styled, and visualTextPaint always returns a
        // cache-owned CachedVectorPaint, so the replay paint needs no redundant admission probe.
        final Paint paint = visualTextPaint(spans[firstOffset + VISUAL_SPAN_EFFECT],
            spans[firstOffset + VISUAL_SPAN_FORE_COLOR]);
        final CachedVectorPaint cachedPaint = (CachedVectorPaint) paint;
        final int[] batches = entry.emojiBatches;
        final int resolvedGlyphTotal = batches[bbase + VISUAL_BATCH_RESOLVED_GLYPHS];
        final int fragmentOffset = batches[bbase + VISUAL_BATCH_FRAGMENT_OFFSET];
        final int fragmentCount = batches[bbase + VISUAL_BATCH_FRAGMENT_COUNT];
        final float batchOriginX = visualTextColumnX(
            spans[firstOffset + VISUAL_SPAN_START_COLUMN]);
        final float cellWidth = mVisualTextCellWidth;
        // The legacy cluster draw forces zero letter spacing on the shared cached paint; a hit
        // must draw with the same paint state.
        setPaintLetterSpacing(paint, 0f);
        if (resolvedGlyphTotal >= 0) {
            // Steady-state plan: every fragment is already resolved and validated, so replay
            // directly without rebuilding the request or repeating admission checks.
            if (cache.replayPreparedVisual(canvas, paint, mVisualTextBaseline, fragmentCount,
                    entry.emojiFragmentData, fragmentOffset / EmojiBatchShapedCache.FRAGMENT_STRIDE,
                    batchOriginX, cellWidth, entry.emojiFragments,
                    fragmentOffset + EmojiBatchShapedCache.FRAGMENT_COLUMN,
                    EmojiBatchShapedCache.FRAGMENT_STRIDE, entry.emojiFragments,
                    fragmentOffset + EmojiBatchShapedCache.FRAGMENT_SPAN_COLUMNS,
                    EmojiBatchShapedCache.FRAGMENT_STRIDE, resolvedGlyphTotal,
                    batches[bbase + VISUAL_BATCH_RESOLVED_SEGMENTS])) {
                return;
            }
            batches[bbase + VISUAL_BATCH_RESOLVED_GLYPHS] = EmojiBatchShapedCache.PREPARED_REJECTED;
            drawRejectedVisualEmojiBatch(canvas, line, text, spans, entry, firstSpan, spanEnd);
            return;
        }
        final EmojiBatchShapedCache.PreparedBatch batch = mEmojiPreparedBatch;
        batch.text = text;
        batch.textStart = batches[bbase + VISUAL_BATCH_TEXT_START];
        batch.textCount = batches[bbase + VISUAL_BATCH_TEXT_COUNT];
        batch.fragmentCount = fragmentCount;
        batch.fragments = entry.emojiFragments;
        batch.fragmentHashes = entry.emojiFragmentHashes;
        batch.resolvedFragments = entry.emojiFragmentData;
        batch.fragmentOffset = fragmentOffset;
        batch.resolvedGlyphTotal = resolvedGlyphTotal;
        batch.resolvedSegmentTotal = batches[bbase + VISUAL_BATCH_RESOLVED_SEGMENTS];
        batch.batchOriginX = batchOriginX;
        batch.cellWidth = cellWidth;
        batch.baselineY = mVisualTextBaseline;
        batch.paint = paint;
        batch.cellFitted = mCellFitted;
        batch.skewBits = cachedPaint.skewBits;
        batch.scaleXBits = cachedPaint.scaleXBits;
        batch.textSizeBits = cachedPaint.textSizeBits;
        batch.fakeBold = cachedPaint.fakeBold;
        final int result = cache.drawOrShape(canvas, batch);
        if (batch.resolvedGlyphTotal != resolvedGlyphTotal) {
            batches[bbase + VISUAL_BATCH_RESOLVED_GLYPHS] = batch.resolvedGlyphTotal;
            batches[bbase + VISUAL_BATCH_RESOLVED_SEGMENTS] = batch.resolvedSegmentTotal;
        }
        if (result == EmojiBatchShapedCache.RESULT_HIT) {
            return;
        }
        if (result == EmojiBatchShapedCache.RESULT_REJECTED) {
            drawRejectedVisualEmojiBatch(canvas, line, text, spans, entry, firstSpan, spanEnd);
            return;
        }
        for (int k = firstSpan; k < spanEnd; k++) {
            drawVisualSpan(canvas, line, text, spans, k, entry);
        }
    }

    private void drawRejectedVisualEmojiBatch(Canvas canvas, TerminalRow line, char[] text,
                                              int[] spans, VisualRunCacheEntry entry,
                                              int firstSpan, int spanEnd) {
        for (int k = firstSpan; k < spanEnd; k++) {
            final int offset = k * VISUAL_SPAN_STRIDE;
            if ((spans[offset + VISUAL_SPAN_FLAGS] & VISUAL_SPAN_BATCHABLE) != 0) {
                final int single = drawVisualEmojiBatch(canvas, text, spans, k, k + 1);
                if (single == EmojiBatchShapedCache.RESULT_HIT) {
                    continue;
                }
            }
            drawVisualSpan(canvas, line, text, spans, k, entry);
        }
    }

    private void drawVisualSpan(Canvas canvas, TerminalRow line, char[] text, int[] spans,
                                int index, VisualRunCacheEntry entry) {
        final int offset = index * VISUAL_SPAN_STRIDE;
        final int flags = spans[offset + VISUAL_SPAN_FLAGS];
        final int effect = spans[offset + VISUAL_SPAN_EFFECT];
        final int foreColor = spans[offset + VISUAL_SPAN_FORE_COLOR];
        final int startColumn = spans[offset + VISUAL_SPAN_START_COLUMN];
        final int charCount = spans[offset + VISUAL_SPAN_CHAR_COUNT];
        final boolean blockFill = (flags & VISUAL_SPAN_BLOCK_FILL) != 0;
        if (charCount > 0) {
            if ((flags & VISUAL_SPAN_ALL_SINGLE_COLUMN) != 0) {
                drawVisualTextUniform(canvas, text, startColumn,
                    spans[offset + VISUAL_SPAN_START_CHAR], charCount, 1, mFontWidth,
                    effect, foreColor, (flags & VISUAL_SPAN_ASCII) != 0,
                    Float.intBitsToFloat(spans[offset + VISUAL_SPAN_STYLED_ADVANCE]),
                    spans, offset + VISUAL_SPAN_SHAPED_HASH_LOW, blockFill);
            } else {
                final int slowOffset = spans[offset + VISUAL_SPAN_SLOW_OFFSET];
                final int slowCount = spans[offset + VISUAL_SPAN_SLOW_COUNT];
                if (slowCount > 0) {
                    drawVisualTextSlowOps(canvas, text, effect, foreColor, entry, slowOffset,
                        slowCount, blockFill);
                } else {
                    drawVisualTextSlow(canvas, line, text, startColumn,
                        spans[offset + VISUAL_SPAN_START_CHAR], charCount, effect, foreColor,
                        (flags & VISUAL_SPAN_MISMATCH) != 0,
                        (flags & VISUAL_SPAN_EMOJI) != 0, blockFill);
                }
            }
        }
        if ((flags & VISUAL_SPAN_DECORATION) != 0) {
            drawVisualTextDecorations(canvas, startColumn,
                spans[offset + VISUAL_SPAN_WIDTH_COLUMNS], effect, foreColor,
                spans[offset + VISUAL_SPAN_UNDERLINE_COLOR]);
        }
    }

    /**
     * Return the shaped-run cache hash cached in a visual span, computing it on first use. The
     * span array is owned by the renderer's row cache and only read/written on the render thread,
     * so filling the idle pair in place is safe and survives later frames.
     */
    private long cachedShapedRunHash(int[] data, int hashOffset, char[] text, int startChar,
                                     int charCount, Paint paint, int spacingBits) {
        final VisualShapedGlyphCache shapedCache = visualShapedGlyphCacheForFrame();
        if (shapedCache == null) {
            return 0L;
        }
        final int low = data[hashOffset];
        final int high = data[hashOffset + 1];
        if (low != 0 || high != 0) {
            return (((long) high) << 32) | (low & 0xFFFFFFFFL);
        }
        if (!(paint instanceof CachedVectorPaint)) {
            return 0L;
        }
        final CachedVectorPaint cachedPaint = (CachedVectorPaint) paint;
        final long hash = VisualShapedGlyphCache.hash(text, startChar, charCount,
            shapedCache.configHash, cachedPaint.skewBits, cachedPaint.scaleXBits,
            cachedPaint.textSizeBits, spacingBits, cachedPaint.fakeBold, usesDrawText(true));
        data[hashOffset] = (int) hash;
        data[hashOffset + 1] = (int) (hash >>> 32);
        return hash;
    }

    /** Replay the compiled slow-path draw operations of one span. */
    private void drawVisualTextSlowOps(Canvas canvas, char[] text, int effect, int foreColor,
                                       VisualRunCacheEntry entry, int opStart, int opCount,
                                       boolean blockFill) {
        final int[] ops = entry.slowTextOps;
        final int end = (opStart + opCount) * VISUAL_OP_STRIDE;
        for (int base = opStart * VISUAL_OP_STRIDE; base < end; base += VISUAL_OP_STRIDE) {
            final int flags = ops[base + VISUAL_OP_FLAGS];
            final int startColumn = ops[base + VISUAL_OP_START_COLUMN];
            final int startChar = ops[base + VISUAL_OP_START_CHAR];
            final int charCount = ops[base + VISUAL_OP_CHAR_COUNT];
            final int spanColumns = ops[base + VISUAL_OP_SPAN_COLUMNS];
            final float value = Float.intBitsToFloat(ops[base + VISUAL_OP_VALUE]);
            if ((flags & VISUAL_OP_CLUSTER) == 0) {
                drawVisualTextUniform(canvas, text, startColumn, startChar, charCount,
                    spanColumns, value, effect, foreColor, (flags & VISUAL_OP_ASCII) != 0,
                    Float.intBitsToFloat(ops[base + VISUAL_OP_STYLED_ADVANCE]),
                    ops, base + VISUAL_OP_SHAPED_HASH_LOW, blockFill);
            } else {
                drawVisualTextCluster(canvas, text, startChar, startChar + charCount,
                    startColumn, spanColumns, effect, foreColor, value, blockFill);
            }
        }
    }

    /**
     * Replay a run of adjacent emoji spans as one shaped batch. Returns
     * {@link EmojiBatchShapedCache#RESULT_HIT} when the range was already drawn, otherwise the
     * cache result so the caller can decide between the legacy path and splitting a rejected
     * batch.
     */
    private int drawVisualEmojiBatch(Canvas canvas, char[] text, int[] spans,
                                     int firstSpan, int spanEnd) {
        final EmojiBatchShapedCache cache = emojiBatchShapedCacheForFrame();
        if (!mEmojiBatchShaping || cache == null) {
            return EmojiBatchShapedCache.RESULT_LEGACY;
        }
        final int firstOffset = firstSpan * VISUAL_SPAN_STRIDE;
        final int batchColumn = spans[firstOffset + VISUAL_SPAN_START_COLUMN];
        final Paint paint = visualTextPaint(spans[firstOffset + VISUAL_SPAN_EFFECT],
            spans[firstOffset + VISUAL_SPAN_FORE_COLOR]);
        final CachedVectorPaint cachedPaint = (CachedVectorPaint) paint;
        final EmojiBatchShapedCache.Batch batch = mEmojiBatch;
        final int batchStartChar = spans[firstOffset + VISUAL_SPAN_START_CHAR];
        int fragmentCount = 0;
        for (int i = firstSpan; i < spanEnd
                && fragmentCount < EmojiBatchShapedCache.MAX_FRAGMENTS; i++) {
            final int offset = i * VISUAL_SPAN_STRIDE;
            final int startChar = spans[offset + VISUAL_SPAN_START_CHAR];
            final int charCount = spans[offset + VISUAL_SPAN_CHAR_COUNT];
            final int column = spans[offset + VISUAL_SPAN_START_COLUMN];
            final int spanColumns = spans[offset + VISUAL_SPAN_WIDTH_COLUMNS];
            // The row entry already classified these fragments as batchable, so a replay
            // does not re-run the cluster-geometry walk.
            batch.fragmentStarts[fragmentCount] = startChar;
            batch.fragmentCharCounts[fragmentCount] = charCount;
            batch.fragmentColumns[fragmentCount] = column - batchColumn;
            batch.fragmentSpanColumns[fragmentCount] = spanColumns;
            batch.fragmentTextColumns[fragmentCount] = spanColumns;
            fragmentCount++;
        }
        final int lastOffset = (spanEnd - 1) * VISUAL_SPAN_STRIDE;
        batch.text = text;
        batch.textStart = batchStartChar;
        batch.textCount = spans[lastOffset + VISUAL_SPAN_START_CHAR]
            + spans[lastOffset + VISUAL_SPAN_CHAR_COUNT] - batchStartChar;
        batch.fragmentCount = fragmentCount;
        batch.batchOriginX = visualTextColumnX(batchColumn);
        batch.cellWidth = mVisualTextCellWidth;
        batch.baselineY = mVisualTextBaseline;
        batch.paint = paint;
        batch.mode = EmojiBatchShapedCache.MODE_VISUAL;
        batch.cellFitted = mCellFitted;
        batch.skewBits = cachedPaint.skewBits;
        batch.scaleXBits = cachedPaint.scaleXBits;
        batch.textSizeBits = cachedPaint.textSizeBits;
        batch.fakeBold = cachedPaint.fakeBold;
        // The legacy cluster draw forces zero letter spacing on the shared cached paint; a hit
        // must draw with the same paint state.
        setPaintLetterSpacing(paint, 0f);
        final int result = cache.drawOrShape(canvas, batch);
        return result;
    }

    /**
     * Predicate for merging two visual-grid text runs. The caller guarantees the first run
     * is visible, non-minifont and not transform-special. Different backgrounds are deliberately
     * allowed: the background pass has already painted both cells.
     */
    static boolean canMergeVisualText(VisualRunCacheEntry entry, int first, int next,
                                      int endChar, int endColumn) {
        final int[] runs = entry.data;
        final int firstBase = first * RUN_STRIDE;
        final int nextBase = next * RUN_STRIDE;
        return isPlainVisualRun(runs, firstBase)
            && isPlainVisualRun(runs, nextBase)
            && canMergeVisualTextInto(runs, firstBase, nextBase, endChar, endColumn);
    }

    /**
     * Field-only half of {@link #canMergeVisualText} for the next run in the compact drawable
     * list. The caller has already established that the first run is plain.
     */
    private static boolean canMergeVisualTextInto(int[] runs, int firstBase, int nextBase,
                                                  int endChar, int endColumn) {
        if (!isPlainVisualRun(runs, nextBase)) {
            return false;
        }
        final boolean jointMatches = runs[nextBase + RUN_START_CHAR] == endChar
            && runs[nextBase + RUN_START_COLUMN] == endColumn
            && runs[nextBase + RUN_CHAR_COUNT] > 0
            && runs[nextBase + RUN_WIDTH_COLUMNS] > 0;
        final boolean effectMatches = runs[nextBase + RUN_EFFECT] == runs[firstBase + RUN_EFFECT]
            && (runs[nextBase + RUN_EFFECT] & TextStyle.CHARACTER_ATTRIBUTE_INVISIBLE) == 0;
        final boolean colorsMatch = runs[nextBase + RUN_FORE_COLOR] == runs[firstBase + RUN_FORE_COLOR]
            && runs[nextBase + RUN_UNDERLINE_COLOR] == runs[firstBase + RUN_UNDERLINE_COLOR]
            && runs[nextBase + RUN_CURSOR_COLOR] == runs[firstBase + RUN_CURSOR_COLOR];
        return jointMatches && effectMatches && colorsMatch;
    }

    /** True when a run carries no per-cell drawing mode that would block a text merge. */
    static boolean isPlainVisualRun(int[] runs, int base) {
        return runs[base + RUN_MINIFONT] == 0
            && runs[base + RUN_BLOCK_FILL] == 0
            && runs[base + RUN_EMOJI_CLUSTER] == 0
            && runs[base + RUN_FONT_WIDTH_MISMATCH] == 0;
    }

    private void beginVisualMinifontFrame() {
        mVisualMinifontDrawState = Minifont.acquireDrawState();
        mVisualMinifontActive = false;
        mVisualMinifontColor = 0;
        mVisualMinifontAtop = false;
    }

    private void endVisualMinifontFrame() {
        // The thread-local DrawState keeps the configured tint between frames: begin() tracks
        // the applied colour filter and xfermode, so a steady frame skips both native setters.
        mVisualMinifontDrawState = null;
    }

    /**
     * G4: can runs {@code a} and {@code b} be drawn as one run?
     *
     * <p>Resolved colours are compared rather than the raw style words — that is the whole point —
     * together with the full effect bits, because {@link #drawRunText} reads bold / underline /
     * italic / strike / dim / invisible straight out of the style. The cursor colour must match as
     * well so a merged run never widens the cursor rectangle onto a cell that is not part of the
     * cursor. Scaled runs are excluded: a run is drawn with one canvas scale derived from its own
     * measured width, and two adjacent mismatch runs by construction have different ratios (A3
     * merged the ones that do not).</p>
     */
    private boolean runsMerge(int a, int b) {
        final int ab = a * RUN_STRIDE;
        final int bb = b * RUN_STRIDE;
        // Reject emoji/mismatch runs before reading the colour/style words: a visual emoji row
        // splits every emoji into its own run, and those never merge.
        return plainCells(ab, bb) && colorsMatch(ab, bb) && styleMatches(ab, bb)
            && mRunData[ab + RUN_EFFECT] == mRunData[bb + RUN_EFFECT];
    }

    private boolean colorsMatch(int ab, int bb) {
        return mRunData[ab + RUN_FORE_COLOR] == mRunData[bb + RUN_FORE_COLOR]
            && mRunData[ab + RUN_BACK_COLOR] == mRunData[bb + RUN_BACK_COLOR]
            && mRunData[ab + RUN_BACKGROUND_MODE] == mRunData[bb + RUN_BACKGROUND_MODE]
            && mRunData[ab + RUN_UNDERLINE_COLOR] == mRunData[bb + RUN_UNDERLINE_COLOR]
            && mRunData[ab + RUN_REVERSE_VIDEO] == mRunData[bb + RUN_REVERSE_VIDEO]
            && mRunData[ab + RUN_CURSOR_COLOR] == mRunData[bb + RUN_CURSOR_COLOR];
    }

    private boolean styleMatches(int ab, int bb) {
        return mRunData[ab + RUN_BLOCK_FILL] == mRunData[bb + RUN_BLOCK_FILL]
            && mRunData[ab + RUN_MINIFONT] == mRunData[bb + RUN_MINIFONT]
            && mRunData[ab + RUN_MINIFONT_UNIFORM] == mRunData[bb + RUN_MINIFONT_UNIFORM];
    }

    private boolean plainCells(int ab, int bb) {
        return mRunData[ab + RUN_EMOJI_CLUSTER] == 0
            && mRunData[bb + RUN_EMOJI_CLUSTER] == 0
            && mRunData[ab + RUN_FONT_WIDTH_MISMATCH] == 0
            && mRunData[bb + RUN_FONT_WIDTH_MISMATCH] == 0;
    }

    /**
     * G4: append run {@code b} to run {@code a}.
     *
     * <p>A run's char range ends exactly where the next one begins, so the merged run is one
     * contiguous range starting at {@code a}'s start char — which is why the text still lines up
     * with the columns. Two cases: when {@code b} carries no glyph (F0 trimmed it to trailing
     * blanks) {@code a}'s text is untouched and only the column span grows; otherwise the range is
     * extended to the end of {@code b}'s text, picking {@code a}'s own trimmed blanks back up on
     * the way. Those blanks are spaces of a non-mismatch run, so they advance by exactly one cell
     * and place {@code b}'s glyphs where they belong.</p>
     */
    private void mergeRunInto(int a, int b) {
        final int ab = a * RUN_STRIDE;
        final int bb = b * RUN_STRIDE;
        mRunData[ab + RUN_WIDTH_COLUMNS] += mRunData[bb + RUN_WIDTH_COLUMNS];
        final float mergedWidth = Float.intBitsToFloat(mRunData[ab + RUN_MEASURED_WIDTH])
            + Float.intBitsToFloat(mRunData[bb + RUN_MEASURED_WIDTH]);
        mRunData[ab + RUN_MEASURED_WIDTH] = Float.floatToRawIntBits(mergedWidth);
        mRunData[ab + RUN_ASCII_ONLY] &= mRunData[bb + RUN_ASCII_ONLY];
        mRunData[ab + RUN_ALL_SINGLE_COLUMN] &= mRunData[bb + RUN_ALL_SINGLE_COLUMN];
        if (mRunData[bb + RUN_CHAR_COUNT] > 0) {
            mRunData[ab + RUN_CHAR_COUNT] =
                (mRunData[bb + RUN_START_CHAR] + mRunData[bb + RUN_CHAR_COUNT])
                    - mRunData[ab + RUN_START_CHAR];
            // The merged character range picks up run a's trimmed blanks on the way to b's
            // glyphs, so the fitted text span reaches b's last text column.
            mRunData[ab + RUN_TEXT_COLUMNS] =
                (mRunData[bb + RUN_START_COLUMN] + mRunData[bb + RUN_TEXT_COLUMNS])
                    - mRunData[ab + RUN_START_COLUMN];
        }
    }

    private void copyRun(int from, int to) {
        System.arraycopy(mRunData, from * RUN_STRIDE, mRunData, to * RUN_STRIDE, RUN_STRIDE);
    }

    private void addRun(TerminalRenderSource source, int startColumn, int runWidthColumns, int runTextColumns,
                        int startCharIndex, int runWidthChars, float measuredWidth,
                        long style, int effect, int underlineColor, boolean insideCursor, int cursorStyle, boolean reverseVideo, boolean insideSelection,
                        boolean fontWidthMismatch, boolean blockFill,
                        boolean emojiCluster, boolean emojiGeometry, boolean asciiOnly, boolean minifont,
                        int minifontUniform, boolean allSingleColumn) {
        // Cursor cells carry a non-zero sentinel until the color pass resolves the actual body
        // colour from the OSC 12 override and the theme cursor palette slot.
        final int cursorColor = insideCursor ? 1 : 0;
        final boolean invertCursorTextColor = insideCursor
            && cursorStyle == TerminalEmulator.TERMINAL_CURSOR_STYLE_BLOCK;
        final boolean reverse = reverseVideo || invertCursorTextColor || insideSelection;
        final int base = mRunCount * RUN_STRIDE;
        writeRunGeometry(base, startColumn, runWidthColumns, runTextColumns, startCharIndex,
            runWidthChars, measuredWidth);
        writeRunStyle(base, style, effect, cursorStyle, cursorColor, reverse);
        mRunData[base + RUN_UNDERLINE_COLOR] = underlineColor;
        writeRunFlags(base, fontWidthMismatch, emojiCluster, blockFill,
            asciiOnly, minifont, minifontUniform, allSingleColumn);
        final boolean emojiBatchable = emojiCluster && emojiGeometry
            && !minifont && !blockFill
            && runWidthColumns > 0 && runWidthChars > 1 && !allSingleColumn
            && (effect & (TextStyle.CHARACTER_ATTRIBUTE_BOLD
                | TextStyle.CHARACTER_ATTRIBUTE_BLINK
                | TextStyle.CHARACTER_ATTRIBUTE_ITALIC
                | TextStyle.CHARACTER_ATTRIBUTE_INVISIBLE
                | PAINTED_DECORATION_MASK)) == 0;
        mRunData[base + RUN_EMOJI_BATCHABLE] = emojiBatchable ? 1 : 0;
        if (hasVisibleVectorText(runWidthChars, effect, minifont)) {
            mRunHasVectorText = true;
        }
        updateCursorRun(insideCursor);
        mRunCount++;
    }

    private void writeRunGeometry(int base, int startColumn, int runWidthColumns,
                                  int runTextColumns, int startCharIndex, int runWidthChars,
                                  float measuredWidth) {
        mRunData[base + RUN_START_COLUMN] = startColumn;
        mRunData[base + RUN_WIDTH_COLUMNS] = runWidthColumns;
        mRunData[base + RUN_TEXT_COLUMNS] = runTextColumns;
        mRunData[base + RUN_START_CHAR] = startCharIndex;
        mRunData[base + RUN_CHAR_COUNT] = runWidthChars;
        mRunData[base + RUN_MEASURED_WIDTH] = Float.floatToRawIntBits(measuredWidth);
    }

    private void writeRunStyle(int base, long style, int effect, int cursorStyle, int cursorColor,
                               boolean reverse) {
        mRunData[base + RUN_STYLE_LOW] = (int) style;
        mRunData[base + RUN_STYLE_HIGH] = (int) (style >>> 32);
        mRunData[base + RUN_EFFECT] = effect;
        mRunData[base + RUN_CURSOR_COLOR] = cursorColor;
        mRunData[base + RUN_CURSOR_STYLE] = cursorStyle;
        mRunData[base + RUN_REVERSE_VIDEO] = reverse ? 1 : 0;
    }

    private void writeRunFlags(int base, boolean fontWidthMismatch, boolean emojiCluster,
                               boolean blockFill, boolean asciiOnly,
                               boolean minifont, int minifontUniform, boolean allSingleColumn) {
        mRunData[base + RUN_FONT_WIDTH_MISMATCH] = fontWidthMismatch ? 1 : 0;
        mRunData[base + RUN_EMOJI_CLUSTER] = emojiCluster ? 1 : 0;
        mRunData[base + RUN_BLOCK_FILL] = blockFill ? 1 : 0;
        mRunData[base + RUN_ASCII_ONLY] = asciiOnly ? 1 : 0;
        mRunData[base + RUN_MINIFONT] = minifont ? 1 : 0;
        mRunData[base + RUN_MINIFONT_UNIFORM] = minifontUniform;
        mRunData[base + RUN_ALL_SINGLE_COLUMN] = allSingleColumn ? 1 : 0;
    }

    private static boolean hasVisibleVectorText(int runWidthChars, int effect, boolean minifont) {
        return runWidthChars > 0
                && (effect & TextStyle.CHARACTER_ATTRIBUTE_INVISIBLE) == 0
                && !minifont;
    }

    private void updateCursorRun(boolean insideCursor) {
        if (!insideCursor) {
            return;
        }
        if (mRunCursorIndex < 0) {
            mRunCursorIndex = mRunCount;
        }
        mRunCursorCount++;
    }

    /** The colour {@code color} with {@link #mBackgroundAlpha} applied when below opaque. */
    private int withBackgroundAlpha(int color) {
        if (mBackgroundAlpha >= 255) {
            return color;
        }
        return (color & 0x00FFFFFF) | (mBackgroundAlpha << 24);
    }

    /**
     * Selects {@link #mBgPaint} or {@link #mBgSrcPaint} for a background fill of {@code color},
     * applying {@link #mBackgroundAlpha} to the colour on the translucent path. The chosen paint
     * already carries the correct xfermode (C2); neither mode is mutated at draw time.
     */
    private Paint bgFillPaint(int color) {
        if (mBackgroundAlpha >= 255) {
            setBgPaintColor(mBgPaint, color);
            return mBgPaint;
        }
        setBgPaintColor(mBgSrcPaint, withBackgroundAlpha(color));
        return mBgSrcPaint;
    }

    /** Apply {@code color} to one of the two shared fill paints, skipping redundant setColor(). */
    private void setBgPaintColor(Paint paint, int color) {
        final int slot = paint == mBgPaint ? 0 : 1;
        if (mBgPaintColorSet[slot] && mBgPaintColors[slot] == color) {
            return;
        }
        mBgPaintColors[slot] = color;
        mBgPaintColorSet[slot] = true;
        paint.setColor(color);
    }

    /**
     * Resolve the explicit SGR 58 underline colour of a cell, or {@code 0} when the cell has none
     * or no underline to colour. Matches Ghostty: the underline colour is used as-is (no bold
     * brightening and no reverse-video swap); the resolved ARGB value is stored in the run list.
     */
    private static int resolveUnderlineColor(TerminalRow line, int column, long style,
                                             int[] palette) {
        if ((style & TextStyle.CHARACTER_ATTRIBUTE_UNDERLINE_COLOR) == 0
                || (style & TextStyle.CHARACTER_ATTRIBUTE_UNDERLINE) == 0) {
            return 0;
        }
        final int encoded = line.getUnderlineColor(column);
        if ((encoded & TerminalConstants.TRUECOLOR_ALPHA_MASK)
                == TerminalConstants.TRUECOLOR_ALPHA_MASK) {
            return encoded;
        }
        return palette[encoded & 0xFF];
    }

    /** Resolve a run's style into foreground/background colors (with bold + reverse-video handling). */
    private void resolveRunColors(long textStyle, int effect, boolean reverseVideo, int[] palette, int[] out) {
        int foreColor = TextStyle.decodeForeColor(textStyle);
        int backColor = TextStyle.decodeBackColor(textStyle);
        final boolean bold = (effect & (TextStyle.CHARACTER_ATTRIBUTE_BOLD | TextStyle.CHARACTER_ATTRIBUTE_BLINK)) != 0;

        if ((foreColor & TerminalConstants.TRUECOLOR_ALPHA_MASK) != TerminalConstants.TRUECOLOR_ALPHA_MASK) {
            // Let bold have bright colors if applicable (one of the first 8):
            if (bold && foreColor >= 0 && foreColor < 8) {
                foreColor += 8;
            }
            foreColor = palette[foreColor];
        }
        if ((backColor & TerminalConstants.TRUECOLOR_ALPHA_MASK) != TerminalConstants.TRUECOLOR_ALPHA_MASK) {
            backColor = palette[backColor];
        }

        // Reverse video here if _one and only one_ of the reverse flags are set:
        final boolean reverseVideoHere = reverseVideo
            != ((effect & TextStyle.CHARACTER_ATTRIBUTE_INVERSE) != 0);
        if (reverseVideoHere) {
            int tmp = foreColor;
            foreColor = backColor;
            backColor = tmp;
        }
        out[0] = foreColor;
        out[1] = backColor;
    }

    /**
     * Resolve the cursor body colour: an explicit OSC 12 override when active, otherwise the
     * theme cursor palette slot.
     */
    private static int resolveCursorColor(TerminalRenderSource source, int[] palette) {
        final int override = source.getCursorOverrideColor();
        if (override != 0) {
            return override | 0xFF000000;
        }
        return palette[TextStyle.COLOR_INDEX_CURSOR] | 0xFF000000;
    }

    /**
     * The unsigned 32-bit ARGB value of a colour, used as the colour half of a paint-cache key.
     *
     * <p>Widening an {@code int} colour straight into a {@code long} would sign-extend it, so
     * opaque white ({@code 0xFFFFFFFF}, i.e. {@code -1}) would collide with a negative sentinel.</p>
     */
    static long foreColorKey(int foreColor) {
        return foreColor & 0xFFFFFFFFL;
    }

    /**
     * xterm DIM: scale each colour channel by two thirds. Kept in one place because the vector
     * text path and the visual minifont fast path must produce the same ink.
     */
    static int dimForeColor(int foreColor) {
        int red = (0xFF & (foreColor >> 16)) * 2 / 3;
        int green = (0xFF & (foreColor >> 8)) * 2 / 3;
        int blue = (0xFF & foreColor) * 2 / 3;
        return 0xFF000000 | (red << 16) | (green << 8) | blue;
    }

    /**
     * Does this cell own a two-column emoji glyph that should be isolated and fitted to its slot?
     *
     * <p>Sequence width, not merely the presence of a continuation, decides this. A text
     * presentation sequence such as U+231A U+FE0E is one column; treating it as an emoji cluster
     * makes the renderer scale its ordinary text glyph across two columns, which stretches the
     * glyph and clips its right edge. A bare emoji-presentation symbol, an emoji variation
     * sequence, a flag and a keycap remain two-column emoji clusters.</p>
     */
    static boolean isEmojiCluster(int codePoint, int clusterWidth) {
        if (clusterWidth != 2) {
            return false;
        }
        // The Emoji property already covers regional indicators and keycap
        // bases; Extended_Pictographic adds pictographs that are not Emoji.
        return EmojiWidthData.isEmoji(codePoint)
            || EmojiWidthData.isExtendedPictographic(codePoint);
    }

    /**
     * May a font-width-mismatched run be rescaled to fit its cells, or is the measurement degenerate
     * and the run has to be drawn as it is?
     *
     * <p>{@code runWidthColumns / mes} is the factor {@link #drawVectorText} hands to
     * {@code canvas.scale()}, and for {@code mes == 0} it is {@code Infinity} — a non-finite
     * canvas matrix, which is what used to smear a Devanagari vowel sign into the margin of every
     * row that contained one. The bounds at either end are what keeps the factor describing a
     * glyph rather than the absence of one.</p>
     *
     * @param runWidthColumns width of the run's cells, in columns.
     * @param mes             the run's measured width in <em>cells</em>, i.e. already divided by
     *                        {@link #mFontWidth}. Zero for a run of zero-advance code points.
     */
    static boolean isMismatchScaleUsable(int runWidthColumns, float mes) {
        if (runWidthColumns <= 0 || !(mes > 0f)) {
            return false;
        }   // also rejects NaN
        return isScaleUsable(runWidthColumns / mes);
    }

    /** The one bound check shared by the shaped fit and the measured-width mismatch fit. */
    private static boolean isScaleUsable(float scale) {
        return scale <= MAX_MISMATCH_SCALE && scale >= MIN_MISMATCH_SCALE;
    }

    /**
     * Pick the single horizontal scale that maps a run's glyphs onto its cells.
     *
     * <p>Exactly one correction may be applied to a run. The shaped-run fit is exact for an
     * explicit-grid paint and for an emoji cluster: both are defined by the shaped output the
     * canvas is about to draw. The per-code-point mismatch fit is the historical fallback for
     * ordinary runs of a font-derived renderer, where measuring every shaped run is too costly.
     * Applying both scales the glyph twice — an emoji whose fallback advance is already two
     * cells is squeezed below two cells, and its origin moves by the same factor. That is the
     * regression that made emoji and fallback symbols look wrong in the stretched grid, where
     * the visual text pass used to install the mismatch matrix with the factor inverted and then
     * also install the cell fit.</p>
     *
     * @param fontWidth         natural cell pitch in pixels
     * @param runWidthColumns   width of the run's whole cell span
     * @param runTextColumns    cells occupied by the run's visible text (the trimmed span)
     * @param measuredWidth     sum of the cached per-code-point advances
     * @param shapedWidth       advance of the exact run the canvas will draw, or 0 when not measured
     * @param fontWidthMismatch whether the cached advances differ from the run's cells
     * @param emojiCluster      whether the run is one isolated two-column emoji cluster
     * @param cellFitted        whether the paint was calibrated to the supplied cell pitch
     * @return a finite scale, or {@code 1} when the run needs no correction
     */
    static float runTextScale(float fontWidth, int runWidthColumns, int runTextColumns,
                              float measuredWidth, float shapedWidth,
                              boolean fontWidthMismatch, boolean emojiCluster,
                              boolean cellFitted) {
        if (!(fontWidth > 0f)) {
            return 1f;
        }

        if (cellFitted || emojiCluster) {
            final float calibratedScale = calibratedTextScale(runTextColumns, fontWidth, shapedWidth, cellFitted);
            if (!Float.isNaN(calibratedScale)) {
                return calibratedScale;
            }
        }

        if (fontWidthMismatch && runWidthColumns > 0) {
            return mismatchTextScale(fontWidth, runWidthColumns, measuredWidth);
        }
        return 1f;
    }

    /**
     * Scale for a run whose paint was calibrated to the explicit grid, or one emoji cluster.
     *
     * @return the scale to apply, or {@link Float#NaN} when an emoji cluster must fall back to the
     *         cached per-code-point width instead.
     */
    private static float calibratedTextScale(int runTextColumns, float fontWidth,
                                             float shapedWidth, boolean cellFitted) {
        if (runTextColumns <= 0) {
            return 1f;
        }
        final float expectedWidth = runTextColumns * fontWidth;
        final float scale = expectedWidth / shapedWidth;
        if (isScaleUsable(scale)) {
            return Math.abs(shapedWidth - expectedWidth) <= 0.01f ? 1f : scale;
        }
        // A calibrated explicit-grid paint has no second, less exact measurement to fall back
        // to. An emoji cluster in a font-derived renderer may still use the cached
        // per-code-point width when the shaper returned nothing usable.
        return cellFitted ? 1f : Float.NaN;
    }

    private static float mismatchTextScale(float fontWidth, int runWidthColumns, float measuredWidth) {
        final float mesCells = measuredWidth / fontWidth;
        if (!isMismatchScaleUsable(runWidthColumns, mesCells)) {
            return 1f;
        }
        if (Math.abs(mesCells - runWidthColumns) <= 0.01f) {
            return 1f;
        }
        return runWidthColumns / mesCells;
    }

    private void drawRunText(Canvas canvas, char[] text, float y, int startColumn, int runWidthColumns,
                             int runTextColumns, int startCharIndex, int runWidthChars, float mes,
                             int cursor, int cursorStyle, int effect, int foreColor, int backColor,
                             int underlineColor, boolean fontWidthMismatch, int backgroundMode,
                             boolean blockFill, boolean emojiCluster, boolean asciiOnly,
                             boolean minifont, int minifontUniform) {
        // The stretched-grid background pre-pass already painted every cell background and the
        // cursor. A run with no glyphs (trimmed tail) or invisible text therefore has nothing left
        // to do; leave before decoding the effect bits and computing the run's cell rectangle.
        if (mVisualGrid && isInvisibleRun(runWidthChars, effect)) {
            return;
        }
        // foreColor/backColor are pre-resolved ARGB colors (palette lookup + reverse-video swap done
        // once per run in render()); DIM is already baked into the resolved foreground color.
        final int underlineStyle = TextStyle.decodeUnderlineStyle(effect);
        final boolean strikeThrough = (effect & TextStyle.CHARACTER_ATTRIBUTE_STRIKETHROUGH) != 0;
        final boolean overline = (effect & TextStyle.CHARACTER_ATTRIBUTE_OVERLINE) != 0;

        final float left = startColumn * mFontWidth;
        final float right = left + runWidthColumns * mFontWidth;

        if (mDrawRowBackgrounds) {
            drawMismatchBackground(canvas, fontWidthMismatch, backColor, backgroundMode,
                left, right, y);
        }
        drawCursorBackground(canvas, cursor, cursorStyle, left, right, y);

        // F0: runWidthChars == 0 after trimming means the run holds nothing but trailing blanks —
        // there is no glyph to shape or draw. The cursor/background rectangles above are still
        // drawn, which is the whole point of keeping the run around. Invisible text likewise
        // contributes no glyph. Both can leave before the paint state and shaping work below.
        if (isInvisibleRun(runWidthChars, effect)) {
            return;
        }

        if (minifont) {
            final int minifontColor = foreColor;
            final int minifontUnderlineColor = underlineColor != 0
                ? underlineColor : minifontColor;
            drawMinifontRun(canvas, text, y, startColumn, runWidthColumns,
                startCharIndex, runWidthChars, minifontColor, minifontUnderlineColor,
                blockFill, underlineStyle, strikeThrough, overline, minifontUniform);
            return;
        }

        drawVectorText(canvas, text, y, left, runWidthColumns, runTextColumns,
            startCharIndex, runWidthChars, mes, effect, foreColor, underlineColor,
            fontWidthMismatch, blockFill, emojiCluster, asciiOnly);
    }

    private static boolean isInvisibleRun(int runWidthChars, int effect) {
        return runWidthChars <= 0
            || (effect & TextStyle.CHARACTER_ATTRIBUTE_INVISIBLE) != 0;
    }

    /**
     * Background for mismatch runs only; non-mismatch backgrounds are batched in pass A.
     * {@code backgroundMode} distinguishes the base fill ({@link #RUN_BG_NONE}) from a painted
     * cell background ({@link #RUN_BG_TRANSLUCENT}, which applies the configured background
     * alpha).
     *
     * <p>The fill must go through mBgPaint in SRC mode, exactly like pass A — NOT through the text
     * paint: it has no xfermode by default, so a translucent cell colour laid down in SRC_OVER
     * over the translucent base fill composes to 2A-A^2 (0x80 over 0x80 = 0xC0) and picks up a
     * (1-A)/(2-A) share of the base colour. In stretched-grid mode these fills were already
     * painted by the background pre-pass at shared whole-pixel cell edges.
     */
    private void drawMismatchBackground(Canvas canvas, boolean fontWidthMismatch, int backColor,
                                        int backgroundMode, float left, float right, float y) {
        if (mVisualGrid || !fontWidthMismatch || backgroundMode == RUN_BG_NONE) {
            return;
        }
        canvas.drawRect(left, y - mRenderLineSpacingAndAscent + mRenderAscent, right, y,
            bgFillPaint(backColor));
    }

    /**
     * Cursor fill. The cursor is a background fill too, so it honours the configured transparency
     * exactly like pass A and the mismatch-run fill: same alpha, laid down in SRC.
     */
    private void drawCursorBackground(Canvas canvas, int cursor, int cursorStyle, float left,
                                      float right, float y) {
        if (mVisualGrid || cursor == 0) {
            return;
        }
        final float rowTop = y - (mRenderLineSpacingAndAscent - mRenderAscent);
        if (cursorStyle == TerminalConstants.TERMINAL_CURSOR_STYLE_BLOCK_HOLLOW) {
            // Painted after the row's glyphs by drawNaturalHollowCursor() so block elements
            // and full-cell fills cannot cover the outline.
            return;
        }
        if (cursorStyle == TerminalEmulator.TERMINAL_CURSOR_STYLE_UNDERLINE) {
            // Same underline position as drawTextDecorations(), so the cursor line sits on the
            // glyph underline when both are present, matching Ghostty's shared underline sprite.
            final float baseline = y - mRenderLineSpacingAndAscent;
            final float thickness = cursorThickness();
            final float underlineY = baseline
                + Math.max(thickness, mRenderLineSpacing * 0.125f);
            canvas.drawRect(left, underlineY, right, underlineY + thickness,
                bgFillPaint(cursor));
            return;
        }
        if (cursorStyle == TerminalEmulator.TERMINAL_CURSOR_STYLE_BAR) {
            // Ghostty special.zig cursor_bar: a bar half its thickness over the left cell edge,
            // rounded up so a 1px bar shifts left by one pixel instead of sitting inside the cell.
            final float thickness = cursorThickness();
            final float barLeft = left - (thickness + 1f) / 2f;
            canvas.drawRect(barLeft, rowTop, barLeft + thickness, y, bgFillPaint(cursor));
            return;
        }
        canvas.drawRect(left, rowTop, right, y, bgFillPaint(cursor));
    }

    /**
     * Paint Ghostty's unfocused {@code block_hollow} cursor above the row's glyphs.
     *
     * <p>The cursor is a separate effect layer in Ghostty: drawing the outline as a background
     * fill before the text lets a full block, shade or wide glyph cover it completely. This runs
     * at the end of the row's text pass, after vector text, local graphics and decorations, and
     * is recorded inside the row picture like any other row paint.</p>
     */
    private void drawNaturalHollowCursor(Canvas canvas, float heightOffset) {
        if (mRunCursorIndex < 0) {
            return;
        }
        final int firstBase = mRunCursorIndex * RUN_STRIDE;
        if (mRunData[firstBase + RUN_CURSOR_STYLE]
                != TerminalConstants.TERMINAL_CURSOR_STYLE_BLOCK_HOLLOW) {
            return;
        }
        final int color = withBackgroundAlpha(mRunData[firstBase + RUN_CURSOR_COLOR]);
        if (mRunData[firstBase + RUN_CURSOR_COLOR] == 0) {
            return;
        }
        int minColumn = Integer.MAX_VALUE;
        int maxColumn = Integer.MIN_VALUE;
        // Cursor runs form one contiguous range starting at mRunCursorIndex, so only the
        // cursor cells need to be measured for the outline bounds.
        final int cursorEnd = Math.min(mRunCount, mRunCursorIndex + Math.max(1, mRunCursorCount));
        for (int i = mRunCursorIndex; i < cursorEnd; i++) {
            final int base = i * RUN_STRIDE;
            if (mRunData[base + RUN_CURSOR_COLOR] == 0
                    || mRunData[base + RUN_CURSOR_STYLE]
                        != TerminalConstants.TERMINAL_CURSOR_STYLE_BLOCK_HOLLOW) {
                continue;
            }
            final int start = mRunData[base + RUN_START_COLUMN];
            final int end = start + mRunData[base + RUN_WIDTH_COLUMNS];
            if (start < minColumn) {
                minColumn = start;
            }
            if (end > maxColumn) {
                maxColumn = end;
            }
        }
        if (maxColumn <= minColumn) {
            return;
        }
        final float left = minColumn * mFontWidth;
        final float right = maxColumn * mFontWidth;
        final float bottom = heightOffset;
        final float top = bottom - (mRenderLineSpacingAndAscent - mRenderAscent);
        drawHollowCursorBorder(canvas, color, left, top, right, bottom, cursorThickness());
    }

    /**
     * Paint the stretched-grid hollow cursor after all vector text and batched local graphics.
     * The row entry already carries the cursor run list, so wide characters get their full
     * two-column outline without rescanning the terminal row.
     */
    private void drawVisualHollowCursor(Canvas canvas, int visualRowIndex) {
        if (visualRowIndex < 0 || visualRowIndex >= mVisualRunRows
                || visualRowIndex >= mVisualRowEntries.length) {
            return;
        }
        final VisualRunCacheEntry entry = mVisualRowEntries[visualRowIndex];
        if (entry == null || entry.data == null || entry.cursorRunIndex < 0
                || entry.cursorRunIndex >= entry.count) {
            return;
        }
        final int[] runs = entry.data;
        final int firstBase = entry.cursorRunIndex * RUN_STRIDE;
        if (runs[firstBase + RUN_CURSOR_STYLE]
                != TerminalConstants.TERMINAL_CURSOR_STYLE_BLOCK_HOLLOW) {
            return;
        }
        final int color = withBackgroundAlpha(runs[firstBase + RUN_CURSOR_COLOR]);
        if (runs[firstBase + RUN_CURSOR_COLOR] == 0) {
            return;
        }
        int minColumn = Integer.MAX_VALUE;
        int maxColumn = Integer.MIN_VALUE;
        // The entry stores the contiguous cursor run range; scanning the whole row's runs
        // would repeat work proportional to the text runs for one cursor cell.
        final int cursorEnd = Math.min(entry.count,
            entry.cursorRunIndex + Math.max(1, entry.cursorRunCount));
        for (int i = entry.cursorRunIndex; i < cursorEnd; i++) {
            final int base = i * RUN_STRIDE;
            if (runs[base + RUN_CURSOR_COLOR] == 0
                    || runs[base + RUN_CURSOR_STYLE]
                        != TerminalConstants.TERMINAL_CURSOR_STYLE_BLOCK_HOLLOW) {
                continue;
            }
            final int start = runs[base + RUN_START_COLUMN];
            final int end = start + runs[base + RUN_WIDTH_COLUMNS];
            if (start < minColumn) {
                minColumn = start;
            }
            if (end > maxColumn) {
                maxColumn = end;
            }
        }
        if (maxColumn <= minColumn) {
            return;
        }
        final int left = visualColumnX(minColumn);
        final int right = visualColumnX(maxColumn);
        final int top = mVisualRowBoundaries[visualRowIndex];
        final int bottom = mVisualRowBoundaries[visualRowIndex + 1];
        if (right <= left || bottom <= top) {
            return;
        }
        final float rowScale = mRenderLineSpacing > 0f
            ? (bottom - top) / mRenderLineSpacing : 1f;
        final float thickness = cursorThickness(rowScale);
        drawHollowCursorBorder(canvas, color, left, top, right, bottom, thickness);
    }

    /**
     * Draw the outline of Ghostty's {@code block_hollow} cursor. The four rectangles neither
     * overlap nor share corners: with a translucent cursor colour, overlapping rects would
     * compose their alpha twice and brighten the corners.
     */
    private void drawHollowCursorBorder(Canvas canvas, int color, float left, float top,
                                        float right, float bottom, float thickness) {
        final float width = right - left;
        final float height = bottom - top;
        if (!(width > 0f) || !(height > 0f)) {
            return;
        }
        final float t = Math.min(thickness, Math.min(width, height) * 0.5f);
        if (!(t > 0f)) {
            return;
        }
        // This outline is an overlay above glyphs, never a base fill: SRC_OVER keeps the glyph
        // ink visible through a translucent cursor colour instead of replacing the destination
        // with a half-transparent rectangle the way bgFillPaint()'s SRC path would. Callers
        // already folded cursor opacity and the background alpha into {@code color}.
        setBgPaintColor(mBgPaint, color);
        final Paint paint = mBgPaint;
        canvas.drawRect(left, top, right, top + t, paint);
        canvas.drawRect(left, bottom - t, right, bottom, paint);
        final float innerTop = top + t;
        final float innerBottom = bottom - t;
        if (innerBottom > innerTop) {
            canvas.drawRect(left, innerTop, left + t, innerBottom, paint);
            canvas.drawRect(right - t, innerTop, right, innerBottom, paint);
        }
    }

    /**
     * Draw the glyphs of one vector run at the single scale chosen by {@link #runTextScale}.
     *
     * <p>The transform is installed only around the text draw. Cell backgrounds, the cursor and
     * decorations stay in natural cell coordinates, so no caller has to compensate its own
     * left/right arithmetic for a scale that is about to be applied. This is also the one place
     * both the natural and the stretched-grid text passes draw vector glyphs, so the two paths
     * cannot disagree about the transform again.</p>
     */
    private void drawVectorText(Canvas canvas, char[] text, float y, float left,
                                int runWidthColumns, int runTextColumns, int startCharIndex,
                                int runWidthChars, float measuredWidth, int effect,
                                int foreColor, int underlineColor, boolean fontWidthMismatch,
                                boolean blockFill, boolean emojiCluster, boolean asciiOnly) {
        if (runWidthChars <= 0) {
            return;
        }

        // H1: a block element (U+2580..U+259F) paints a solid or dithered *area*, so on a
        // translucent terminal it is a background in everything but name. Leaving it opaque
        // punches a fully saturated hole through the wallpaper — the visible symptom was an
        // opencode input-box border drawn as a row of U+2580, 16 px of flat (245,245,245)
        // with row std 0.00 while every neighbouring row sat at 10..39. SRC_ATOP is the mode
        // that does it in one draw; see SRC_ATOP_XFERMODE for the arithmetic and for why the
        // alternatives lose.
        //
        // The paint keeps its normal *opaque* colour: the transparency is contributed by the
        // destination alpha, not by the ink. Adding mBackgroundAlpha here would re-introduce
        // the doubled-alpha error at the rim.
        //
        // At a fully transparent background (alpha 0) SRC_ATOP would multiply the glyph by
        // a zero destination alpha and erase block art. Flight snapshots use that mode to
        // let the ghost view supply the terminal background, so keep blocks opaque there.
        final boolean blockTranslucent = isBlockTranslucent(blockFill);
        final Paint textPaint = vectorTextPaintForEffect(effect, foreColor,
            underlineColor != 0, blockTranslucent);
        // The paint cache is shared with the visual text pass, which applies letter spacing to
        // the same style entries. Natural text must always draw at the font's own advance.
        setPaintLetterSpacing(textPaint, 0f);

        // The division is intentionally inside the branches that need it: ordinary monospace
        // runs never measure the shaped run and never pay for the cell-relative ratio.
        final float shapedWidth = (mCellFitted || emojiCluster)
            ? measureShapedRunWidth(text, startCharIndex, runWidthChars) : 0f;
        final float fitScale = runTextScale(mFontWidth, runWidthColumns, runTextColumns,
            measuredWidth, shapedWidth, fontWidthMismatch, emojiCluster, mCellFitted);

        // Keep the origin exact by translating to the cell start before scaling. The old
        // mismatch path scaled around the canvas origin and compensated left/right by hand;
        // that is where the stretched text pass inverted the factor and moved the run.
        float textX = left;
        boolean fitMatrix = false;
        if (fitScale != 1f) {
            canvas.save();
            canvas.translate(left, 0f);
            canvas.scale(fitScale, 1f);
            textX = 0f;
            fitMatrix = true;
        }

        // The text alignment is the default Paint.Align.LEFT.
        final float textY = y - mRenderLineSpacingAndAscent;
        drawShapedRun(canvas, text, startCharIndex, runWidthChars, textX, textY,
            textPaint, asciiOnly);
        if (fitMatrix) {
            canvas.restore();
        }
        final int underlineStyle = TextStyle.decodeUnderlineStyle(effect);
        final boolean overline = (effect & TextStyle.CHARACTER_ATTRIBUTE_OVERLINE) != 0;
        // Single underline and strikethrough are drawn by the cached Paint; an explicit
        // underline colour and the styles Paint cannot express are painted explicitly over the
        // full run span.
        final int customUnderline = underlineStyle == TextStyle.UNDERLINE_STYLE_SINGLE
            && underlineColor == 0
            ? TextStyle.UNDERLINE_STYLE_NONE : underlineStyle;
        if (customUnderline != TextStyle.UNDERLINE_STYLE_NONE || overline) {
            final float baseline = y - mRenderLineSpacingAndAscent;
            final int decorationColor = foreColor;
            final int underlineDecorationColor = underlineColor == 0 ? decorationColor
                : underlineColor;
            drawTextDecorations(canvas, left, left + runWidthColumns * mFontWidth,
                baseline, baseline + mRenderAscent, mFontWidth, decorationColor,
                underlineDecorationColor, customUnderline, false, overline);
        }
    }

    private boolean isBlockTranslucent(boolean blockFill) {
        return blockFill && mBackgroundAlpha > 0 && mBackgroundAlpha < 255;
    }

    private Paint vectorTextPaintForEffect(int effect, int foreColor,
                                           boolean customUnderlineColor,
                                           boolean srcAtop) {
        final boolean bold = (effect & (TextStyle.CHARACTER_ATTRIBUTE_BOLD
                | TextStyle.CHARACTER_ATTRIBUTE_BLINK)) != 0;
        // Paint can only draw a plain single underline in the text colour. Styled underlines,
        // explicit SGR 58 underline colours and overlines are drawn as cell-spanning decorations
        // by drawVectorText(), like Ghostty's sprite pass.
        final boolean underline = !customUnderlineColor
            && TextStyle.decodeUnderlineStyle(effect) == TextStyle.UNDERLINE_STYLE_SINGLE;
        final boolean italic = (effect & TextStyle.CHARACTER_ATTRIBUTE_ITALIC) != 0;
        final boolean strikeThrough = (effect & TextStyle.CHARACTER_ATTRIBUTE_STRIKETHROUGH) != 0;
        return vectorTextPaint(bold, underline, italic, strikeThrough, foreColor, srcAtop);
    }

    /**
     * B4/P2b: return a fully configured vector-text paint. Cache hits avoid all native Paint
     * setters and key boxing; misses clone the measuring paint once and apply the complete style.
     * The open-addressed table is bounded, so a pathological truecolor frame cannot grow it
     * without limit. The translucent-block xfermode is part of the key, so a block run never
     * mutates a cached paint's mode on every draw.
     */
    private Paint vectorTextPaint(boolean bold, boolean underline, boolean italic,
                                  boolean strikeThrough, int foreColor, boolean srcAtop) {
        long key = vectorPaintKey(foreColor, bold, underline, italic, strikeThrough);
        if (srcAtop) {
            key |= VectorPaintPool.SRC_ATOP_KEY_BIT;
        }
        if (mLastVectorTextPaintSet && mLastVectorTextPaintKey == key
                && mLastVectorTextPaint.configTag == mPaintConfigTag
                && mLastVectorTextPaint.paintKey == key) {
            return mLastVectorTextPaint;
        }
        final CachedVectorPaint paint = mVectorPaintPool.obtain(mTextPaint, mPaintConfigTag, key,
            foreColor, bold, underline, italic, strikeThrough, srcAtop);
        mLastVectorTextPaint = paint;
        mLastVectorTextPaintKey = key;
        mLastVectorTextPaintSet = true;
        return paint;
    }

    static long vectorPaintKey(int foreColor, boolean bold, boolean underline, boolean italic,
                               boolean strikeThrough) {
        long key = foreColorKey(foreColor);
        if (bold) {
            key |= 1L << 32;
        }
        if (underline) {
            key |= 1L << 33;
        }
        if (italic) {
            key |= 1L << 34;
        }
        if (strikeThrough) {
            key |= 1L << 35;
        }
        return key;
    }

    /**
     * One shaped draw for a run of one-character clusters with the same span and natural advance.
     * Letter spacing moves their cell origins apart; the glyph outlines keep their natural size.
     * The ordinary all-single-column path and batched wide/fallback runs both use this method.
     */
    private void drawVisualTextUniform(Canvas canvas, char[] text, int startColumn,
                                       int startCharIndex, int charCount, int spanColumns,
                                       float naturalAdvance, int effect, int foreColor,
                                       boolean asciiOnly) {
        drawVisualTextUniform(canvas, text, startColumn, startCharIndex, charCount,
            spanColumns, naturalAdvance, effect, foreColor, asciiOnly, Float.NaN, null, 0,
            false);
    }

    private void drawVisualTextUniform(Canvas canvas, char[] text, int startColumn,
                                       int startCharIndex, int charCount, int spanColumns,
                                       float naturalAdvance, int effect, int foreColor,
                                       boolean asciiOnly, float precomputedStyledAdvance,
                                       boolean srcAtop) {
        drawVisualTextUniform(canvas, text, startColumn, startCharIndex, charCount, spanColumns,
            naturalAdvance, effect, foreColor, asciiOnly, precomputedStyledAdvance, null, 0,
            srcAtop);
    }

    private void drawVisualTextUniform(Canvas canvas, char[] text, int startColumn,
                                       int startCharIndex, int charCount, int spanColumns,
                                       float naturalAdvance, int effect, int foreColor,
                                       boolean asciiOnly, float precomputedStyledAdvance,
                                       int[] hashData, int hashOffset, boolean srcAtop) {
        final Paint paint = visualTextPaint(effect, foreColor, srcAtop);
        // Synthetic italic (and fake bold) changes the hinted advance: at the preview's fitted
        // 16 px the italic paint advances 9.65 px while the neutral monospace cell is 10 px.
        // Feeding the neutral advance back into letter spacing leaves that 0.35 px deficit in
        // every glyph, so a 39-cell italic line visibly shrinks to the left. Measure the exact
        // run this paint will draw instead of assuming the neutral cell width. The effect bits
        // already choose the paint's skew/fake-bold state, so this avoids two native Paint
        // getters on every ordinary upright run.
        final boolean styled = (effect & (TextStyle.CHARACTER_ATTRIBUTE_BOLD
            | TextStyle.CHARACTER_ATTRIBUTE_BLINK
            | TextStyle.CHARACTER_ATTRIBUTE_ITALIC)) != 0;
        final float spacing;
        final float extra;
        if (!styled && spanColumns == 1 && naturalAdvance == mFontWidth) {
            // Ordinary monospace cells repeat the same spacing and compensation for every run
            // in the frame; skip the division and tolerance branch on this hot path.
            spacing = mVisualTextUnstyledSpacing;
            extra = mVisualTextUnstyledExtra;
        } else {
            final float styledAdvance;
            if (styled) {
                styledAdvance = Float.isNaN(precomputedStyledAdvance)
                    ? measureVisualRunAdvance(paint, text, startCharIndex,
                        charCount, asciiOnly)
                    : precomputedStyledAdvance;
            } else {
                styledAdvance = naturalAdvance;
            }
            final float cellSpan = spanColumns * mVisualTextCellWidth;
            spacing = visualLetterSpacing(cellSpan, styledAdvance, mTextSizePx);
            extra = cellSpan - styledAdvance;
        }
        setPaintLetterSpacing(paint, spacing);
        // Skia applies half of the letter gap on each side of a shaped drawTextRun() glyph,
        // while drawText() advances from the passed origin. The device probe in
        // VisualLetterSpacingProbeTest pins this difference. Compensate only on the drawText()
        // path; adding the half-gap to a shaped run would shift every glyph right by extra/2.
        final boolean drawText = usesDrawText(asciiOnly);
        final float x = visualTextColumnX(startColumn)
            + (drawText ? extra * 0.5f : 0f);
        if (!asciiOnly) {
            // Non-ASCII runs never reach the shaped glyph cache; go straight to the shaper path.
            drawShapedRun(canvas, text, startCharIndex, charCount, x,
                mVisualTextBaseline, paint, asciiOnly, drawText);
            return;
        }
        if (visualShapedGlyphCacheForFrame() != null) {
            final int spacingBits = Float.floatToRawIntBits(spacing);
            final long shapedHash = hashData != null
                ? cachedShapedRunHash(hashData, hashOffset, text, startCharIndex, charCount,
                    paint, spacingBits)
                : 0L;
            if (tryDrawWithShapedGlyphCache(canvas, text, startCharIndex, charCount, x,
                    paint, spacingBits, drawText, shapedHash)) {
                return;
            }
        }
        drawShapedRun(canvas, text, startCharIndex, charCount, x, mVisualTextBaseline, paint,
            asciiOnly, drawText);
    }

    /**
     * Replay a cached shaped run or shape and store it once. API 31+, printable ASCII and a
     * single shaped font are required; synthetic paint style (fake bold, skew) and letter
     * spacing are part of the cache key. Every rejected case returns false so the caller keeps
     * the original drawText/drawTextRun path.
     */
    private boolean tryDrawWithShapedGlyphCache(Canvas canvas, char[] text, int start, int count,
                                                float x, Paint paint, int spacingBits,
                                                boolean drawText, long precomputedShapedHash) {
        // The caller admits only printable-ASCII runs: non-ASCII runs can shape to multiple
        // fallback fonts, which stay on the proven path.
        final VisualShapedGlyphCache shapedCache = visualShapedGlyphCacheForFrame();
        if (shapedCache == null) {
            return false;
        }
        final CachedVectorPaint cachedPaint;
        if (precomputedShapedHash != 0L) {
            // cachedShapedRunHash() already includes the paint style, spacing and draw API.
            cachedPaint = (CachedVectorPaint) paint;
        } else {
            if (!(paint instanceof CachedVectorPaint)) {
                return false;
            }
            cachedPaint = (CachedVectorPaint) paint;
        }
        final int result = shapedCache.drawOrShapeWithHash(canvas, text, start,
            count, x, mVisualTextBaseline, paint, cachedPaint.skewBits, cachedPaint.scaleXBits,
            cachedPaint.textSizeBits, cachedPaint.fakeBold, spacingBits, drawText,
            precomputedShapedHash);
        return result == VisualShapedGlyphCache.RESULT_HIT
            || result == VisualShapedGlyphCache.RESULT_STORED;
    }

    /**
     * Average natural advance of one character in the run, measured with the exact paint and
     * draw API the visual pass will use.
     */
    private float measureVisualRunAdvance(Paint paint, char[] text, int start, int count,
                                          boolean asciiOnly) {
        if (count <= 0) {
            return 0f;
        }
        return measureRunWidth(paint, text, start, count, asciiOnly) / count;
    }

    /**
     * Cluster walk for rows with a wide, emoji, fallback or non-atomic cluster.
     *
     * <p>Atomic one-character clusters with the same span and natural advance are batched into
     * one draw, so runs of wide CJK, fallback glyphs and BMP emoji do not pay one canvas draw per
     * character. Combining marks are never split from their base: a non-atomic cluster is centred
     * and drawn once, with no letter spacing inside it.</p>
     */
    private void drawVisualTextSlow(Canvas canvas, TerminalRow line, char[] text, int startColumn,
                                    int startCharIndex, int charCount, int effect,
                                    int foreColor, boolean fontWidthMismatch,
                                    boolean emojiCluster, boolean srcAtop) {
        final int end = startCharIndex + charCount;
        final VisualRun run = mVisualRunScratch;
        run.reset(startColumn, startCharIndex);
        final int nativeColumns =
            line != null && line.hasCellLayout() ? line.getColumns() : 0;

        while (run.index < end) {
            advanceVisualRun(canvas, line, nativeColumns, text, end, run, effect, foreColor,
                fontWidthMismatch, emojiCluster, srcAtop);
        }
        flushVisualSegment(canvas, text, run, effect, foreColor, srcAtop);
    }

    /** Consume one cluster, extending the pending uniform run or drawing the special cluster. */
    private void advanceVisualRun(Canvas canvas, TerminalRow line, int nativeColumns,
                                  char[] text, int end, VisualRun run, int effect,
                                  int foreColor, boolean fontWidthMismatch,
                                  boolean emojiCluster, boolean srcAtop) {
        final long span = visualClusterSpan(line, nativeColumns, text, run.index, run.column,
            end);
        final int clusterEnd = (int) (span >>> 32);
        final int clusterWidth = (int) (span & 0xFFFFFFFFL);
        final boolean atomic = clusterEnd - run.index == 1;
        final boolean special = fontWidthMismatch || emojiCluster || clusterWidth != 1 || !atomic;

        if (!special) {
            appendVisualSegment(text, run, clusterEnd);
            return;
        }

        flushVisualSegment(canvas, text, run, effect, foreColor, srcAtop);

        if (atomic && drawAtomicGroupIfPossible(canvas, line, nativeColumns, text, end, run,
                clusterWidth, effect, foreColor, srcAtop)) {
            return;
        }
        drawVisualClusterAt(canvas, text, clusterEnd, run, clusterWidth, effect, foreColor,
            srcAtop);
    }

    private static boolean isAllSpaces(char[] text, int start, int count) {
        if (count <= 0 || start < 0 || start > text.length - count) {
            return false;
        }
        for (int i = start; i < start + count; i++) {
            if (text[i] != ' ') {
                return false;
            }
        }
        return true;
    }

    /**
     * Cluster end (high 32 bits) and display width (low 32 bits) for a visual-grid cluster.
     * Native cell layout supplies both in one lookup when present; otherwise both fall back
     * to the Java cluster measurement.
     */
    private long visualClusterSpan(TerminalRow line, int nativeColumns, char[] text,
                                   int charIndex, int column, int end) {
        if (column >= 0 && column < nativeColumns) {
            final int layout = line.getCellLayout(column);
            final int length = layout >>> 16;
            if (length > 0 && charIndex + length <= end) {
                final int clusterEnd = charIndex + length;
                final int cellWidth = layout & 0xFF;
                final int width = cellWidth > 0
                    ? cellWidth : EmojiWidth.clusterWidthAtEnd(text, charIndex, clusterEnd);
                return ((long) clusterEnd << 32) | (width & 0xFFFFFFFFL);
            }
        }
        final long combined = EmojiWidth.clusterEndAndWidth(text, charIndex, end);
        int clusterEnd = (int) (combined >>> 32);
        int width = (int) combined;
        if (clusterEnd <= charIndex) {
            clusterEnd = charIndex + 1;
            width = EmojiWidth.clusterWidthAtEnd(text, charIndex, clusterEnd);
        }
        return (((long) clusterEnd) << 32) | (width & 0xFFFFFFFFL);
    }

    private static void appendVisualSegment(char[] text, VisualRun run, int clusterEnd) {
        if (run.segmentStart < 0) {
            run.segmentStart = run.index;
            run.segmentColumn = run.column;
            run.segmentChars = 0;
            run.segmentAscii = true;
        }
        run.segmentChars++;
        run.segmentAscii &= text[run.index] >= 0x20 && text[run.index] < 0x7F;
        run.column++;
        run.index = clusterEnd;
    }

    private void flushVisualSegment(Canvas canvas, char[] text, VisualRun run, int effect,
                                    int foreColor, boolean srcAtop) {
        if (run.segmentStart < 0) {
            return;
        }
        drawVisualTextUniform(canvas, text, run.segmentColumn, run.segmentStart, run.segmentChars,
            1, mFontWidth, effect, foreColor, run.segmentAscii, Float.NaN, srcAtop);
        run.segmentStart = -1;
    }

    /**
     * Batches a run of atomic one-character clusters with the same width and natural advance
     * into one draw, so runs of wide CJK, fallback glyphs and BMP emoji do not pay one canvas
     * draw per character.
     */
    private boolean drawAtomicGroupIfPossible(Canvas canvas, TerminalRow line,
                                              int nativeColumns, char[] text,
                                              int end, VisualRun run, int clusterWidth,
                                              int effect, int foreColor, boolean srcAtop) {
        if (clusterWidth <= 0) {
            return false;
        }
        final float advance = measureCodePoint(text[run.index], text, run.index, 1);
        if (advance <= 0f) {
            return false;
        }
        final int groupEnd = scanAtomicGroupEnd(line, nativeColumns, text, run.index, run.column,
            end, clusterWidth, advance);
        drawVisualTextUniform(canvas, text, run.column, run.index, groupEnd - run.index,
            clusterWidth, advance, effect, foreColor,
            segmentAsciiOf(text, run.index, groupEnd), Float.NaN, srcAtop);
        run.column += (groupEnd - run.index) * clusterWidth;
        run.index = groupEnd;
        return true;
    }

    /** End index of the following single-character clusters matching this width and advance. */
    private int scanAtomicGroupEnd(TerminalRow line, int nativeColumns, char[] text,
                                   int start, int startColumn, int end, int clusterWidth,
                                   float advance) {
        int groupEnd = start + 1;
        int column = startColumn + clusterWidth;
        while (groupEnd < end) {
            final long span = visualClusterSpan(line, nativeColumns, text, groupEnd, column, end);
            final int nextEnd = (int) (span >>> 32);
            if (nextEnd - groupEnd != 1) {
                break;
            }
            final int nextWidth = (int) (span & 0xFFFFFFFFL);
            if (nextWidth != clusterWidth) {
                break;
            }
            final float nextAdvance = measureCodePoint(text[groupEnd], text, groupEnd, 1);
            if (nextAdvance <= 0f
                    || Math.abs(nextAdvance - advance) > mFontWidthTolerance) {
                break;
            }
            groupEnd = nextEnd;
            column += nextWidth;
        }
        return groupEnd;
    }

    private static boolean segmentAsciiOf(char[] text, int from, int to) {
        boolean allAscii = true;
        for (int i = from; i < to; i++) {
            allAscii &= text[i] >= 0x20 && text[i] < 0x7F;
        }
        return allAscii;
    }

    /** Combining marks are never split from their base: centre and draw the cluster once. */
    private void drawVisualClusterAt(Canvas canvas, char[] text, int clusterEnd, VisualRun run,
                                     int clusterWidth, int effect, int foreColor,
                                     boolean srcAtop) {
        final int spanColumns = clusterWidth > 0 ? clusterWidth : 1;
        drawVisualTextCluster(canvas, text, run.index, clusterEnd, run.column, spanColumns,
            effect, foreColor, srcAtop);
        if (clusterWidth > 0) {
            run.column += clusterWidth;
        }
        run.index = clusterEnd;
    }

    /** Mutable walk position of one visual text line. */
    private static final class VisualRun {
        int index;
        int column;
        int segmentStart = -1;
        int segmentColumn;
        int segmentChars;
        boolean segmentAscii;

        private void reset(int column, int index) {
            this.column = column;
            this.index = index;
            this.segmentStart = -1;
            this.segmentColumn = 0;
            this.segmentChars = 0;
            this.segmentAscii = false;
        }
    }

    /**
     * Draw one non-atomic or zero-advance cluster with its natural outlines. The cluster is
     * centred in its cell span and never scaled; a preview whose span is too small fits the font
     * size before this pass.
     */
    private void drawVisualTextCluster(Canvas canvas, char[] text, int startChar, int endChar,
                                       int column, int spanColumns, int effect, int foreColor,
                                       boolean srcAtop) {
        final Paint paint = visualTextPaint(effect, foreColor, srcAtop);
        // Centre the exact styled run: synthetic italic and fake bold change the hinted advance
        // just as they do for ordinary runs, so a neutral measurement would shift the cluster.
        final float naturalWidth = measureRunWidth(paint, text, startChar, endChar - startChar,
            false);
        drawVisualTextCluster(canvas, text, startChar, endChar, column, spanColumns, effect,
            foreColor, naturalWidth, srcAtop);
    }

    private void drawVisualTextCluster(Canvas canvas, char[] text, int startChar, int endChar,
                                       int column, int spanColumns, int effect, int foreColor,
                                       float naturalWidth, boolean srcAtop) {
        final int chars = endChar - startChar;
        final Paint paint = visualTextPaint(effect, foreColor, srcAtop);
        final float span = spanColumns * mVisualTextCellWidth;
        final float x = visualTextColumnX(column) + (span - naturalWidth) * 0.5f;
        // A measurement-cache hit leaves the paint's previous letter spacing in place, but a
        // cluster is always drawn at the font's natural advance.
        setPaintLetterSpacing(paint, 0f);
        drawShapedRun(canvas, text, startChar, chars, x, mVisualTextBaseline, paint, false);
    }

    private void drawVisualTextDecorations(Canvas canvas, int startColumn,
                                           int runWidthColumns, int effect, int foreColor,
                                           int underlineColor) {
        if (runWidthColumns <= 0
                || (effect & PAINTED_DECORATION_MASK) == 0) {
            return;
        }
        final int underlineStyle = TextStyle.decodeUnderlineStyle(effect);
        final boolean strikeThrough = (effect & TextStyle.CHARACTER_ATTRIBUTE_STRIKETHROUGH) != 0;
        final boolean overline = (effect & TextStyle.CHARACTER_ATTRIBUTE_OVERLINE) != 0;
        if (underlineStyle == TextStyle.UNDERLINE_STYLE_NONE && !strikeThrough && !overline) {
            return;
        }
        final int color = foreColor;
        final int underlineDecorationColor = underlineColor == 0 ? color
            : underlineColor;
        final float overlineY = mVisualTextBaseline + mRenderAscent - mVisualTextOverlineShift;
        drawTextDecorations(canvas, visualTextColumnX(startColumn),
            visualTextColumnX(startColumn + runWidthColumns), mVisualTextBaseline,
            overlineY, mVisualTextCellWidth, color, underlineDecorationColor, underlineStyle,
            strikeThrough, overline);
    }

    private Paint visualTextPaint(int effect, int foreColor) {
        return visualTextPaint(effect, foreColor, false);
    }

    private Paint visualTextPaint(int effect, int foreColor, boolean srcAtop) {
        final boolean atop = srcAtop && mBackgroundAlpha > 0 && mBackgroundAlpha < 255;
        if (mLastVisualTextPaintSet
                && mLastVisualTextEffect == effect
                && mLastVisualTextForeColor == foreColor
                && mLastVisualTextAtop == atop
                && mLastVisualTextPaint.configTag == mPaintConfigTag
                && mLastVisualTextPaint.paintKey == mLastVisualTextPaintKey) {
            return mLastVisualTextPaint;
        }
        final boolean bold = (effect & (TextStyle.CHARACTER_ATTRIBUTE_BOLD
            | TextStyle.CHARACTER_ATTRIBUTE_BLINK)) != 0;
        final boolean italic = (effect & TextStyle.CHARACTER_ATTRIBUTE_ITALIC) != 0;
        long key = vectorPaintKey(foreColor, bold, false, italic, false);
        if (atop) {
            key |= VectorPaintPool.SRC_ATOP_KEY_BIT;
        }
        if (mLastVisualTextPaintSet && mLastVisualTextPaintKey == key
                && mLastVisualTextPaint.configTag == mPaintConfigTag
                && mLastVisualTextPaint.paintKey == key) {
            mLastVisualTextEffect = effect;
            mLastVisualTextForeColor = foreColor;
            mLastVisualTextAtop = atop;
            return mLastVisualTextPaint;
        }
        final CachedVectorPaint paint = (CachedVectorPaint) vectorTextPaint(
            bold, false, italic, false, foreColor, atop);
        mLastVisualTextPaint = paint;
        mLastVisualTextPaintKey = key;
        mLastVisualTextEffect = effect;
        mLastVisualTextForeColor = foreColor;
        mLastVisualTextAtop = atop;
        mLastVisualTextPaintSet = true;
        return paint;
    }

    /**
     * Printable ASCII has no bidi context or cluster shaping for drawTextRun() to resolve, so
     * drawText() can skip that machinery. Below Android 6 drawTextRun() does not exist at all.
     */
    private boolean usesDrawText(boolean asciiOnly) {
        return mAsciiDrawText && asciiOnly
            || Build.VERSION.SDK_INT < Build.VERSION_CODES.M;
    }

    /**
     * Draw a run with the API selected by {@link #usesDrawText}. Both the natural and visual text
     * passes use this method so their glyph output cannot diverge.
     */
    private void drawShapedRun(Canvas canvas, char[] text, int start, int count,
                               float x, float y, Paint paint, boolean asciiOnly) {
        drawShapedRun(canvas, text, start, count, x, y, paint, asciiOnly,
            usesDrawText(asciiOnly));
    }

    private static void drawShapedRun(Canvas canvas, char[] text, int start, int count,
                                      float x, float y, Paint paint, boolean asciiOnly,
                                      boolean drawText) {
        if (count <= 0) {
            return;
        }
        if (drawText) {
            canvas.drawText(text, start, count, x, y, paint);
        } else {
            canvas.drawTextRun(text, start, count, start, count, x, y, false, paint);
        }
    }

    private float visualTextColumnX(int column) {
        return mVisualTextGridLeft + column * mVisualTextCellWidth;
    }

    private void setPaintLetterSpacing(Paint paint, float spacing) {
        // The measuring paint always stays at zero spacing; the draw path only uses cached clones.
        if (paint == mTextPaint && spacing == 0f) {
            return;
        }
        if (paint instanceof CachedVectorPaint) {
            final CachedVectorPaint cached = (CachedVectorPaint) paint;
            if (cached.letterSpacing != spacing) {
                paint.setLetterSpacing(spacing);
                cached.letterSpacing = spacing;
            }
            return;
        }
        if (paint == mLetterSpacingPaint && mLetterSpacingValue == spacing) {
            return;
        }
        paint.setLetterSpacing(spacing);
        mLetterSpacingPaint = paint;
        mLetterSpacingValue = spacing;
    }

    private static boolean isUniformShadeRun(boolean blockFill, int codePoint,
                                            int runWidthColumns, int minifontUniform) {
        return blockFill && MinifontGeometry.isShade(codePoint)
                && (runWidthColumns == 1 || minifontUniform == codePoint);
    }

    private static boolean isUniformFullBlockRun(boolean blockFill, int codePoint,
                                                 int runWidthColumns, int minifontUniform) {
        return blockFill && codePoint == 0x2588
                && (runWidthColumns == 1 || minifontUniform == codePoint);
    }

    /**
     * Draw a run whose code points are all local graphics. The glyphs use exact integer cell
     * boundaries and never touch {@link #mTextPaint}, so the shaped-run fit and font fallback
     * cannot move or clip them.
     */
    private Minifont.DrawState naturalMinifontDrawState() {
        Minifont.DrawState state = mNaturalMinifontDrawState;
        if (state == null) {
            state = Minifont.acquireDrawState();
            mNaturalMinifontDrawState = state;
        }
        return state;
    }

    private void drawMinifontRun(Canvas canvas, char[] text, float y, int startColumn,
                                 int runWidthColumns, int startChar, int charCount,
                                 int color, int underlineColor, boolean blockFill,
                                 int underlineStyle, boolean strikeThrough, boolean overline,
                                 int minifontUniform) {
        final int top = MinifontGeometry.cellTop(y, mRenderLineSpacing);
        final int bottom = MinifontGeometry.cellBottom(y);
        final boolean translucent = mBackgroundAlpha > 0 && mBackgroundAlpha < 255;
        final int end = startChar + charCount;
        final int[] boundaries =
            prepareNaturalColumnBoundaries(startColumn + runWidthColumns + 1);
        final int left = boundaries[startColumn];
        final int right = boundaries[startColumn + runWidthColumns];
        // Every local graphic is one cell wide; the run builder already rejected clusters with
        // continuations. BMP glyphs take one char, supplementary Symbols for Legacy Computing
        // glyphs a surrogate pair, so decode the first code point for the uniform fast paths.
        final int firstCodePoint = Character.codePointAt(text, startChar, end);
        final Minifont.DrawState drawState = naturalMinifontDrawState();

        if (isUniformShadeRun(blockFill, firstCodePoint, runWidthColumns, minifontUniform)) {
            drawState.drawShade(canvas, firstCodePoint, left, top, right, bottom,
                color, translucent);
        } else if (isUniformFullBlockRun(blockFill, firstCodePoint, runWidthColumns, minifontUniform)) {
            // A run that does not start with a full block cannot be entirely full blocks.
            drawState.drawFullBlock(canvas, left, top, right, bottom, color, translucent);
        } else {
            // A minifont run is built only from code points accepted by Minifont.handles() and
            // rejected when a cluster has a continuation, so every code point here occupies one
            // cell. Re-checking that per glyph would duplicate the run builder's work and could
            // turn a stray zero-width continuation into a full cell that shifts the rest of the
            // run. Configure the tint lazily and keep it across glyphs that need it: the static
            // Minifont.draw() path begins and ends the tint for every call. Solid blocks and
            // shades use their own paint and repeated glyphs can tile through the shader paint,
            // so those paths skip the color-filter lookup and tint reset.
            final int fontWidthPx = mNaturalFontWidthPx;
            final boolean atop = blockFill && translucent;
            boolean tintActive = false;
            int column = startColumn;
            int index = startChar;
            while (index < end) {
                // Decode the first unit directly and compare following code units raw, the
                // same fast path appendMinifontGlyphSpans() uses for the visual cache: a
                // run of 80 repeated shade/box cells no longer pays codePointAt() twice per
                // cell while it only wants the repeated-glyph count.
                final char first = text[index];
                final int codePoint;
                final char low;
                final int step;
                if (Character.isHighSurrogate(first) && index + 1 < end
                        && Character.isLowSurrogate(text[index + 1])) {
                    low = text[index + 1];
                    codePoint = Character.toCodePoint(first, low);
                    step = 2;
                } else {
                    low = 0;
                    codePoint = first;
                    step = 1;
                }
                int nextIndex = index + step;
                int count = 1;
                if (step == 1) {
                    while (nextIndex < end && text[nextIndex] == first) {
                        nextIndex++;
                        count++;
                    }
                } else {
                    while (nextIndex + 1 < end && text[nextIndex] == first
                            && text[nextIndex + 1] == low) {
                        nextIndex += 2;
                        count++;
                    }
                }
                final int groupLeft = boundaries[column];
                final int groupRight = boundaries[column + count];
                boolean drawn = false;
                if (blockFill
                        && (codePoint == 0x2588 || MinifontGeometry.isShade(codePoint))) {
                    // M3/visual parity: consecutive identical solid cells share one rect.
                    if (codePoint == 0x2588) {
                        drawState.drawFullBlock(canvas, groupLeft, top, groupRight, bottom,
                            color, atop);
                    } else {
                        drawState.drawShade(canvas, codePoint, groupLeft, top, groupRight,
                            bottom, color, atop);
                    }
                    drawn = true;
                } else if (count >= MIN_TILED_MINIFONT_GLYPHS
                        && !MinifontGeometry.isBraille(codePoint)) {
                    // M3 natural parity: a repeated equally wide glyph tiles through one
                    // BitmapShader rect instead of one drawBitmap per cell, as in the
                    // stretched-grid minifont pass. Rounded linear boundaries take only the
                    // floor/ceil of the cell pitch, so matching the span's total width with
                    // count * firstCellWidth proves all cells have that width without
                    // rescanning every cell.
                    final int cellWidth = boundaries[column + 1] - groupLeft;
                    final boolean uniform = cellWidth > 0
                        && groupRight - groupLeft == count * cellWidth;
                    if (uniform) {
                        drawn = drawState.drawTiledGlyph(canvas, codePoint, groupLeft, top,
                            groupRight, bottom, cellWidth, fontWidthPx, color, atop);
                    }
                }
                if (!drawn) {
                    if (!tintActive) {
                        drawState.begin(color, atop);
                        tintActive = true;
                    }
                    if (!MinifontGeometry.isBraille(codePoint)) {
                        if (count == 1) {
                            drawState.drawCellGlyph(canvas, codePoint, groupLeft, top,
                                groupRight, bottom, fontWidthPx);
                        } else {
                            drawState.drawRepeatedCellGlyph(canvas, codePoint, boundaries,
                                column, count, top, bottom, fontWidthPx);
                        }
                    } else {
                        int cellLeft = groupLeft;
                        for (int cell = 0; cell < count; cell++) {
                            final int cellRight = cell == count - 1 ? groupRight
                                : boundaries[column + cell + 1];
                            drawState.drawGlyph(canvas, codePoint, cellLeft, top, cellRight,
                                bottom, fontWidthPx);
                            cellLeft = cellRight;
                        }
                    }
                }
                column += count;
                index = nextIndex;
            }
            // Do not end the shared DrawState here: the next minifont run or frame keeps the
            // tint configured, and begin() only issues native setters when colour/mode change.
            // A standalone Minifont.draw() still calls end() and invalidates this cache.
        }

        if (underlineStyle != TextStyle.UNDERLINE_STYLE_NONE || strikeThrough || overline) {
            drawMinifontDecorations(canvas, left, right, y, color, underlineColor,
                underlineStyle, strikeThrough, overline);
        }
    }

    private void drawMinifontDecorations(Canvas canvas, int left, int right,
                                         float y, int color, int underlineColor,
                                         int underlineStyle, boolean strikeThrough,
                                         boolean overline) {
        final float baseline = y - mRenderLineSpacingAndAscent;
        drawTextDecorations(canvas, left, right, baseline, baseline + mRenderAscent,
            mFontWidth, color, underlineColor, underlineStyle, strikeThrough, overline);
    }

    /**
     * Shared decoration geometry for natural text, visual text and minifonts. All three use the
     * same line height and stroke thickness; only the baseline differs. Underline styles mirror
     * Ghostty's sprite pass: double is a "negative" underline around the single position, curly
     * is a one-cycle wave per cell, dotted uses round dots and dashed uses one-third-cell dashes.
     */
    private void drawTextDecorations(Canvas canvas, float left, float right, float baseline,
                                     float overlineY, float cellWidth, int color,
                                     int underlineColor, int underlineStyle,
                                     boolean strikeThrough, boolean overline) {
        if (underlineStyle == TextStyle.UNDERLINE_STYLE_NONE && !strikeThrough && !overline) {
            return;
        }
        final float thickness = mTextDecorationThickness;
        final float underlineY = baseline + mTextDecorationUnderlineGap;
        final float strikeY = baseline - mTextDecorationStrikeOffset;
        drawMinifontDecorationRects(canvas, left, right, underlineY, strikeY, overlineY,
            thickness, cellWidth, color, underlineColor, underlineStyle, strikeThrough,
            overline);
    }

    /**
     * Shared rectangle/curve pass for text and minifont decorations. Text decoration edges follow
     * the exact cell pitch, like the text origins themselves; rounding them would reintroduce a
     * visible step.
     */
    private void drawMinifontDecorationRects(Canvas canvas, float left, float right,
                                             float underlineY, float strikeY, float overlineY,
                                             float thickness, float cellWidth, int color,
                                             int underlineColor, int underlineStyle,
                                             boolean strikeThrough, boolean overline) {
        if (underlineStyle == TextStyle.UNDERLINE_STYLE_NONE && !strikeThrough && !overline) {
            return;
        }
        // Paint's default style is FILL; setting it here was a redundant native call per run.
        // Most underlines share the text colour, so reuse that paint and never select the text
        // colour at all when only a differently-coloured underline is present (avoids two
        // native setColor() toggles back and forth on the shared decoration paint).
        final boolean sameColor = underlineColor == color;
        final boolean hasTextLine = overline || strikeThrough;
        Paint textPaint = null;
        if (hasTextLine || (underlineStyle != TextStyle.UNDERLINE_STYLE_NONE && sameColor)) {
            textPaint = minifontDecorationPaint(color);
        }
        if (overline) {
            canvas.drawRect(left, overlineY, right, overlineY + thickness, textPaint);
        }
        if (strikeThrough) {
            canvas.drawRect(left, strikeY, right, strikeY + thickness, textPaint);
        }
        if (underlineStyle == TextStyle.UNDERLINE_STYLE_NONE) {
            return;
        }
        switch (underlineStyle) {
            case TextStyle.UNDERLINE_STYLE_NONE:
                break;
            case TextStyle.UNDERLINE_STYLE_SINGLE:
                canvas.drawRect(left, underlineY, right, underlineY + thickness,
                    underlineRectPaint(underlineColor, sameColor, textPaint));
                break;
            case TextStyle.UNDERLINE_STYLE_DOUBLE:
                // Ghostty places one line on each side of the single-underline position.
                final Paint doublePaint = underlineRectPaint(underlineColor, sameColor, textPaint);
                canvas.drawRect(left, underlineY - thickness, right, underlineY, doublePaint);
                canvas.drawRect(left, underlineY + thickness, right, underlineY + 2f * thickness,
                    doublePaint);
                break;
            case TextStyle.UNDERLINE_STYLE_DOTTED:
                drawDottedUnderline(canvas, left, right, underlineY, thickness, cellWidth,
                    dottedUnderlinePaint(underlineColor));
                break;
            case TextStyle.UNDERLINE_STYLE_DASHED:
                drawDashedUnderline(canvas, left, right, underlineY, thickness, cellWidth,
                    underlineRectPaint(underlineColor, sameColor, textPaint));
                break;
            case TextStyle.UNDERLINE_STYLE_CURLY:
                drawCurlyUnderline(canvas, left, right, underlineY, thickness, cellWidth,
                    curlyUnderlinePaint(underlineColor, thickness));
                break;
            default:
                canvas.drawRect(left, underlineY, right, underlineY + thickness,
                    underlineRectPaint(underlineColor, sameColor, textPaint));
                break;
        }
    }

    private Paint underlineRectPaint(int underlineColor, boolean sameColor, @Nullable Paint textPaint) {
        return sameColor ? textPaint : minifontDecorationPaint(underlineColor);
    }

    /** Select the cached decoration paint with {@code color}, updating the cached colour only on change. */
    private Paint minifontDecorationPaint(int color) {
        if (!mMinifontDecoColorSet || mMinifontDecoColor != color) {
            mMinifontDecoPaint.setColor(color);
            mMinifontDecoColor = color;
            mMinifontDecoColorSet = true;
        }
        return mMinifontDecoPaint;
    }

    private Paint dottedUnderlinePaint(int color) {
        if (!mDottedUnderlineColorSet || mDottedUnderlineColor != color) {
            mDottedUnderlinePaint.setColor(color);
            mDottedUnderlineColor = color;
            mDottedUnderlineColorSet = true;
        }
        return mDottedUnderlinePaint;
    }

    private Paint curlyUnderlinePaint(int color, float thickness) {
        if (!mCurlyUnderlineColorSet || mCurlyUnderlineColor != color) {
            mCurlyUnderlinePaint.setColor(color);
            mCurlyUnderlineColor = color;
            mCurlyUnderlineColorSet = true;
        }
        if (!mCurlyUnderlineThicknessSet || mCurlyUnderlineThickness != thickness) {
            mCurlyUnderlinePaint.setStrokeWidth(thickness);
            mCurlyUnderlineThickness = thickness;
            mCurlyUnderlineThicknessSet = true;
        }
        return mCurlyUnderlinePaint;
    }

    private static void drawDottedUnderline(Canvas canvas, float left, float right,
                                            float underlineY, float thickness, float cellWidth,
                                            Paint paint) {
        final float radius = Math.max(0.7f * thickness, 0.5f);
        final float spacing = Math.max(cellWidth / Math.max(1f, Math.round(cellWidth
            / (4f * radius))), 2f * radius);
        final float centerY = underlineY + thickness * 0.5f;
        // One fresh Path per run: a reused Path would be replayed after being rewritten by the
        // next frame. Batches every dot into one draw command like the curly underline.
        final Path path = new Path();
        for (float x = left + spacing * 0.5f; x < right; x += spacing) {
            path.addCircle(x, centerY, radius, Path.Direction.CW);
        }
        canvas.drawPath(path, paint);
    }

    private static void drawDashedUnderline(Canvas canvas, float left, float right,
                                            float underlineY, float thickness, float cellWidth,
                                            Paint paint) {
        final float dash = Math.max(1f, cellWidth / 3f);
        final float bottom = underlineY + thickness;
        final Path path = new Path();
        for (float x = left; x < right; x += dash * 2f) {
            path.addRect(x, underlineY, Math.min(right, x + dash), bottom, Path.Direction.CW);
        }
        canvas.drawPath(path, paint);
    }

    private static void drawCurlyUnderline(Canvas canvas, float left, float right,
                                           float underlineY, float thickness, float cellWidth,
                                           Paint paint) {
        final float amplitude = Math.max(thickness, cellWidth / (float) Math.PI * 0.5f);
        final float top = underlineY;
        final float bottom = top + amplitude;
        final float width = Math.max(1f, cellWidth);
        // A fresh Path per run: a reused Path would be replayed later from the display
        // list after this method has already rewritten it. One Path covers every cell of
        // the run, so a long curly underline still records one draw command.
        final Path path = new Path();
        for (float x = left; x < right; x += width) {
            final float w = Math.min(width, right - x);
            final float half = w * 0.5f;
            final float r = 0.4f;
            path.moveTo(x, bottom);
            path.cubicTo(x + half * r, bottom, x + half - half * r, top, x + half, top);
            path.cubicTo(x + half + half * r, top, x + w - half * r, bottom, x + w, bottom);
        }
        canvas.drawPath(path, paint);
    }

    private static int visualDecorationFlags(int effect) {
        int flags = 0;
        final int underlineStyle = TextStyle.decodeUnderlineStyle(effect);
        if (underlineStyle != TextStyle.UNDERLINE_STYLE_NONE) {
            flags |= VISUAL_GLYPH_UNDERLINE
                | (underlineStyle << VISUAL_GLYPH_UNDERLINE_STYLE_SHIFT);
        }
        if ((effect & TextStyle.CHARACTER_ATTRIBUTE_STRIKETHROUGH) != 0) {
            flags |= VISUAL_GLYPH_STRIKE;
        }
        if ((effect & TextStyle.CHARACTER_ATTRIBUTE_OVERLINE) != 0) {
            flags |= VISUAL_GLYPH_OVERLINE;
        }
        return flags;
    }

    private static int visualUnderlineStyle(int flags) {
        if ((flags & VISUAL_GLYPH_UNDERLINE) == 0) {
            return TextStyle.UNDERLINE_STYLE_NONE;
        }
        final int style = (flags >>> VISUAL_GLYPH_UNDERLINE_STYLE_SHIFT) & 0b111;
        return style == TextStyle.UNDERLINE_STYLE_NONE
            ? TextStyle.UNDERLINE_STYLE_SINGLE : style;
    }

    /**
     * Decode one minifont run and append its repeated-glyph spans to {@code glyphs}, returning
     * the new span count. The visual pass precomputes these once per cached row.
     */
    private static int appendMinifontGlyphSpans(int[] glyphs, int glyphCount, char[] text,
                                                int startColumn, int startChar, int charCount,
                                                int color, int flags,
                                                int underlineDecorationColor) {
        final int end = startChar + charCount;
        int column = startColumn;
        int visualIndex = glyphCount * VISUAL_GLYPH_STRIDE;
        int index = startChar;
        while (index < end) {
            final char first = text[index];
            final int codePoint;
            final char low;
            final int step;
            // Decode the first unit directly instead of paying codePointAt() and charCount()
            // for every box-drawing/shade cell; a high surrogate only joins a low one.
            if (Character.isHighSurrogate(first) && index + 1 < end
                    && Character.isLowSurrogate(text[index + 1])) {
                low = text[index + 1];
                codePoint = Character.toCodePoint(first, low);
                step = 2;
            } else {
                low = 0;
                codePoint = first;
                step = 1;
            }
            index += step;
            int count = 1;
            // Compare the following code units directly instead of decoding every repeated
            // glyph again; box-drawing/shade rows are long runs of one BMP code point.
            if (step == 1) {
                final char target = first;
                while (index < end && text[index] == target) {
                    index++;
                    count++;
                }
            } else {
                final char high = first;
                while (index + 1 < end && text[index] == high && text[index + 1] == low) {
                    index += 2;
                    count++;
                }
            }
            glyphs[visualIndex] = column;
            glyphs[visualIndex + 1] = codePoint;
            glyphs[visualIndex + 2] = color;
            glyphs[visualIndex + 3] = flags | minifontGlyphCategory(codePoint);
            glyphs[visualIndex + 4] = count;
            glyphs[visualIndex + VISUAL_GLYPH_UNDERLINE_COLOR] = underlineDecorationColor;
            visualIndex += VISUAL_GLYPH_STRIDE;
            column += count;
            glyphCount++;
        }
        return glyphCount;
    }

    /** Classify a local-graphic code point once when its glyph span is decoded. */
    private static int minifontGlyphCategory(int codePoint) {
        int category = 0;
        if (codePoint >= 0x2580 && codePoint <= 0x259F) {
            category = VISUAL_GLYPH_BLOCK_FILL;
            if (codePoint == 0x2588 || MinifontGeometry.isShade(codePoint)) {
                category |= VISUAL_GLYPH_SOLID;
            }
        }
        if (MinifontGeometry.isBraille(codePoint)) {
            category |= VISUAL_GLYPH_BRAILLE;
        }
        return category;
    }

    private static int[] ensureGlyphArrayCapacity(int[] glyphs, int glyphCount,
                                                  int additional) {
        final int needed = (glyphCount + additional) * VISUAL_GLYPH_STRIDE;
        if (glyphs != null && glyphs.length >= needed) {
            return glyphs;
        }
        int capacity = glyphs == null ? 64 : Math.max(64, glyphs.length);
        while (capacity < needed) {
            capacity <<= 1;
        }
        final int[] grown = new int[capacity];
        if (glyphs != null) {
            System.arraycopy(glyphs, 0, grown, 0, glyphCount * VISUAL_GLYPH_STRIDE);
        }
        return grown;
    }

    /**
     * Paint one row's recorded local graphics at the view's visual cell boundaries.
     *
     * <p>The normal text pass runs under the canvas scale, which is right for vector glyphs but
     * wrong for the integer masks produced by {@link Minifont}: scaling an alpha mask resamples
     * its edges and brings back the hairline seams the masks exist to remove. This pass runs
     * after the row's scaled background/text content, in view coordinates, with one rounded
     * boundary per shared cell edge so neighbouring cells still meet exactly. It uses the spans
     * precomputed per cache entry, so it never rescans the terminal row.</p>
     */
    private void drawVisualMinifontRow(Canvas canvas, VisualRunCacheEntry entry,
                                       int top, int bottom) {
        final int glyphCount = entry.minifontGlyphCount;
        if (!mVisualGrid || glyphCount <= 0 || !mVisualMinifontMetricsValid) {
            return;
        }
        if (bottom <= top) {
            return;
        }
        final int[] glyphs = entry.minifontGlyphs;

        // Line thickness follows the visual cell width, not the natural advance: otherwise a
        // horizontally stretched grid would keep hairline-thin box borders while the cells grow.
        // It is cached with the column boundaries, so a frame with unchanged width does not
        // repeat the rounding for every row.
        final int fontWidthPx = mVisualLineWidthPx;
        final boolean translucent = mBackgroundAlpha > 0 && mBackgroundAlpha < 255;
        // The integer masks must not be resampled by the stretched-grid scale. Draw in the
        // caller's coordinate space, which is the space the rounded visual cell bounds above use.
        // The whole visual text pass installs that matrix once, including batched rows.
        final Minifont.DrawState drawState = mVisualMinifontDrawState;
        int activeColor = mVisualMinifontColor;
        boolean activeAtop = mVisualMinifontAtop;
        boolean active = mVisualMinifontActive;
        // M6: the frame-wide boundary table is guaranteed to cover 0..columns for a visual
        // frame. Keep it in locals so the per-cell path does not repeat a field load and a
        // bounds-checking helper call for every edge.
        final int[] boundaries = mVisualColumnBoundaries;
        final int boundaryCount = mVisualBoundaryCount;
        // A single-cell glyph row (the common local-graphic shape on box-drawing screens) needs
        // no loop, previous-edge state or tiled/solid/braille dispatch. Keep the same geometry
        // and paint-state transitions as the generic non-tiled branch below.
        if (glyphCount == 1 && entry.minifontDecorationCount == 0) {
            final int flags = glyphs[3];
            final int column = glyphs[0];
            if (glyphs[4] == 1 && column >= 0 && column + 1 < boundaryCount
                    && (flags & (VISUAL_GLYPH_SOLID | VISUAL_GLYPH_BRAILLE)) == 0) {
                final int left = boundaries[column];
                final int right = boundaries[column + 1];
                if (right > left) {
                    final int color = glyphs[2];
                    final boolean atop =
                        (flags & VISUAL_GLYPH_BLOCK_FILL) != 0 && translucent;
                    if (!active || color != activeColor || atop != activeAtop) {
                        drawState.begin(color, atop);
                        mVisualMinifontColor = color;
                        mVisualMinifontAtop = atop;
                        mVisualMinifontActive = true;
                    }
                    drawState.drawCellGlyph(canvas, glyphs[1], left, top, right, bottom,
                        fontWidthPx);
                }
                return;
            }
        }
        // Consecutive records are contiguous cells; reusing the previous rounded right edge as
        // the next left edge keeps the shared edge exact and saves a boundary-cache lookup.
        int previousColumn = -2;
        int previousRight = 0;
        int i = 0;
        while (i < glyphCount) {
            final int base = i * VISUAL_GLYPH_STRIDE;
            final int column = glyphs[base];
            final int codePoint = glyphs[base + 1];
            final int color = glyphs[base + 2];
            final int flags = glyphs[base + 3];
            final int count = glyphs[base + 4];
            if (count <= 0) {
                i++;
                continue;
            }
            final int lastColumn = column + count - 1;
            final int left = column == previousColumn + 1
                ? previousRight
                : (column >= 0 && column < boundaryCount
                    ? boundaries[column] : visualColumnX(column));
            final int lastBoundary = lastColumn + 1;
            final int right = lastBoundary >= 0 && lastBoundary < boundaryCount
                ? boundaries[lastBoundary] : visualColumnX(lastBoundary);
            previousColumn = lastColumn;
            previousRight = right;
            if (right <= left) {
                i++;
                continue;
            }

            final boolean blockFill = (flags & VISUAL_GLYPH_BLOCK_FILL) != 0;
            final boolean atop = blockFill && translucent;
            if ((flags & VISUAL_GLYPH_SOLID) != 0) {
                // Full blocks and shades are solid rectangles. Merge adjacent spans with the
                // same glyph/color into one rect, exactly like the natural minifont run fast
                // path, instead of paying a draw and a paint update per cell. Underline and
                // strike-through are batched separately, so they must not split this group.
                int last = i;
                int groupEndColumn = lastColumn;
                while (last + 1 < glyphCount) {
                    final int nextBase = (last + 1) * VISUAL_GLYPH_STRIDE;
                    final int nextColumn = glyphs[nextBase];
                    final int nextCount = glyphs[nextBase + 4];
                    if (nextCount <= 0 || nextColumn != groupEndColumn + 1
                            || glyphs[nextBase + 1] != codePoint
                            || glyphs[nextBase + 2] != color) {
                        break;
                    }
                    last++;
                    groupEndColumn += nextCount;
                }
                final int groupBoundary = groupEndColumn + 1;
                final int groupRight = groupBoundary >= 0 && groupBoundary < boundaryCount
                    ? boundaries[groupBoundary] : visualColumnX(groupBoundary);
                if (codePoint == 0x2588) {
                    drawState.drawFullBlock(canvas, left, top, groupRight, bottom,
                        color, atop);
                } else {
                    drawState.drawShade(canvas, codePoint, left, top, groupRight, bottom,
                        color, atop);
                }
                previousColumn = groupEndColumn;
                previousRight = groupRight;
                i = last + 1;
                continue;
            }

            // M3: a repeated glyph over equally-wide cells can be painted as one tiled
            // rectangle. The shader setup only pays off for a span longer than a few cells;
            // unequal rounded widths keep the exact per-cell path. Braille is text: it never
            // tiles, because its box is natural-sized and centred rather than cell-sized.
            //
            // Rounded column boundaries along a linear grid can only take two adjacent integer
            // widths (floor and ceil of the cell pitch), so equality of the span's total width
            // with count * firstCellWidth proves every cell in between has that width. This
            // replaces a per-cell scan of long spans on every frame.
            final boolean braille = (flags & VISUAL_GLYPH_BRAILLE) != 0;
            boolean tiled = false;
            if (!braille && count >= MIN_TILED_MINIFONT_GLYPHS) {
                final int firstBoundary = column + 1 < boundaryCount
                    ? boundaries[column + 1] : visualColumnX(column + 1);
                final int cellWidth = firstBoundary - left;
                final boolean uniform = cellWidth > 0 && right - left == count * cellWidth;
                if (uniform) {
                    tiled = drawState.drawTiledGlyph(canvas, codePoint, left, top, right,
                        bottom, cellWidth, fontWidthPx, color, atop);
                }
            }
            if (!tiled) {
                // Tiled spans paint through their own stroke-free shader paint, so the tint
                // (and its colour-filter lookup) is configured only for glyphs that need it.
                if (!active || color != activeColor || atop != activeAtop) {
                    drawState.begin(color, atop);
                    activeColor = color;
                    activeAtop = atop;
                    active = true;
                    mVisualMinifontColor = color;
                    mVisualMinifontAtop = atop;
                    mVisualMinifontActive = true;
                }
                if (!braille && column >= 0 && lastBoundary < boundaryCount) {
                    if (count == 1) {
                        drawState.drawCellGlyph(canvas, codePoint, left, top, right, bottom,
                            fontWidthPx);
                    } else {
                        drawState.drawRepeatedCellGlyph(canvas, codePoint, boundaries,
                            column, count, top, bottom, fontWidthPx);
                    }
                } else {
                    int cellLeft = left;
                    for (int cell = 0; cell < count; cell++) {
                        final int cellRight = cell == count - 1 ? right
                            : (column + cell + 1 < boundaryCount
                                ? boundaries[column + cell + 1]
                                : visualColumnX(column + cell + 1));
                        if (braille) {
                            // Braille is text, not a cell-filling decoration: keep its natural
                            // dot box centred instead of stretching it to the visual cell.
                            drawState.drawBrailleGlyph(canvas, codePoint, cellLeft, top,
                                cellRight, bottom, mNaturalFontWidthPx);
                        } else {
                            drawState.drawCellGlyph(canvas, codePoint, cellLeft, top, cellRight,
                                bottom, fontWidthPx);
                        }
                        cellLeft = cellRight;
                    }
                }
            }
            i++;
        }
        if (entry.minifontDecorationCount > 0) {
            // Decorations are independent of the glyph shape. The coalesced contiguous runs
            // were built once with the glyph spans, including mixed box/shade cells, so each
            // line is drawn from cached columns without a second per-glyph scan. The row scale,
            // thickness and gaps were derived once per frame with the row pitch.
            final float baseline = top - mVisualMinifontAscentOffset;
            final float underlineY = baseline + mVisualMinifontUnderlineGap;
            final float strikeY = baseline - mVisualMinifontStrikeOffset;
            drawVisualMinifontDecorations(canvas, entry, underlineY, strikeY, top,
                mVisualMinifontThickness, fontWidthPx, boundaries, boundaryCount);
        }
    }

    private static boolean isSameDecorationRun(int runStartColumn, int flags, int runFlags,
                                               int color, int runColor, int underlineColor,
                                               int runUnderlineColor, int column,
                                               int runEndColumn) {
        return runStartColumn >= 0 && flags == runFlags && color == runColor
                && underlineColor == runUnderlineColor
                && column == runEndColumn + 1;
    }

    private void drawVisualMinifontDecorations(Canvas canvas, VisualRunCacheEntry entry,
                                               float underlineY, float strikeY, float overlineY,
                                               float thickness, float cellWidth,
                                               int[] boundaries, int boundaryCount) {
        final int count = entry.minifontDecorationCount;
        final int[] decorations = entry.minifontDecorations;
        for (int i = 0, offset = 0; i < count; i++, offset += VISUAL_DECORATION_STRIDE) {
            drawVisualMinifontDecorationRun(canvas,
                decorations[offset + VISUAL_DECORATION_START_COLUMN],
                decorations[offset + VISUAL_DECORATION_END_COLUMN],
                underlineY, strikeY, overlineY, thickness, cellWidth,
                decorations[offset + VISUAL_DECORATION_COLOR],
                decorations[offset + VISUAL_DECORATION_UNDERLINE_COLOR],
                decorations[offset + VISUAL_DECORATION_FLAGS],
                boundaries, boundaryCount);
        }
    }

    private void drawVisualMinifontDecorationRun(Canvas canvas, int startColumn, int endColumn,
                                                  float underlineY, float strikeY,
                                                  float overlineY, float thickness,
                                                  float cellWidth, int color,
                                                  int underlineColor, int flags,
                                                  int[] boundaries, int boundaryCount) {
        final int left = startColumn >= 0 && startColumn < boundaryCount
            ? boundaries[startColumn] : visualColumnX(startColumn);
        final int endBoundary = endColumn + 1;
        final int right = endBoundary >= 0 && endBoundary < boundaryCount
            ? boundaries[endBoundary] : visualColumnX(endBoundary);
        if (right <= left) {
            return;
        }
        drawMinifontDecorationRects(canvas, left, right, underlineY, strikeY, overlineY,
            thickness, cellWidth, color, underlineColor, visualUnderlineStyle(flags),
            (flags & VISUAL_GLYPH_STRIKE) != 0,
            (flags & VISUAL_GLYPH_OVERLINE) != 0);
    }

    public float getFontWidth() {
        return mFontWidth;
    }

    public int getFontLineSpacing() {
        return mFontLineSpacing;
    }

    /** The font size in dp, or {@code 0} when this renderer was built through the legacy px API. */
    public int getTextSizeDp() {
        return mTextSizeDp;
    }

    /**
     * One cell's width in dp, derived from the pixel advance and the current density.
     * For a legacy pixel renderer there is no density, so the pixel value is returned.
     */
    public float getFontWidthDp() {
        return mMetrics != null ? mMetrics.fontWidthDp() : mFontWidth;
    }

    /**
     * One row's pitch in dp, derived from the whole-pixel row pitch and the current density.
     * For a legacy pixel renderer there is no density, so the pixel value is returned.
     */
    public float getFontLineSpacingDp() {
        return mMetrics != null ? mMetrics.lineSpacingDp() : mFontLineSpacing;
    }

    /**
     * The dual-unit metrics for a full-screen renderer.
     *
     * <p>Returns {@code null} for an explicit-grid renderer: its cell pitch is a caller-supplied
     * target-space value, not a font preference, so it has no dp provenance.</p>
     */
    TerminalMetrics getMetrics() {
        return mMetrics;
    }
}
