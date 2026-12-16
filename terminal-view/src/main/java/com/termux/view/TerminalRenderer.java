package com.termux.view;

import com.termux.terminal.TerminalConstants;

import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.os.Build;
import android.util.SparseArray;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

import com.termux.terminal.EmojiWidth;
import com.termux.terminal.EmojiWidthData;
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

    /**
     * Cache of {@link Paint#measureText} results per code point. {@code bmpMeasures} covers the
     * BMP (0..0xFFFF) and is lazily filled; {@code supplementaryMeasures} covers the supplementary
     * planes (rare). This avoids calling the native Skia/FreeType measureText on every non-ASCII
     * character on every frame — previously the single hottest call in the renderer.
     * A value of 0.0f in {@code bmpMeasures} means "not yet measured" except for code point 0.
     *
     * B3: {@code bmpMeasures} is shared across {@link TerminalRenderer} instances via the static
     * {@link #BMP_MEASURES_CACHE}, keyed by (typeface, textSize). A new renderer is created on
     * every pinch-zoom step and per ViewPager page, so without sharing each one would allocate a
     * fresh 256 KB array and re-run 128 native {@code measureText} calls — a guaranteed GC on
     * every zoom step. The metrics depend only on the typeface and text size (anti-alias is always
     * on), so the array is safe to reuse across instances. Preview renderers leave this null: their
     * fractional paint size must not populate the full-size table, so they measure ASCII locally
     * and keep the remaining code points in {@link #supplementaryMeasures}.
     */
    private float[] bmpMeasures;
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

    /** B3: per-(typeface,textSize) cache of the BMP measure table, bounded via LRU eviction. */
    private static final LinkedHashMap<RenderKey, float[]> BMP_MEASURES_CACHE =
        new LinkedHashMap<RenderKey, float[]>(4, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<RenderKey, float[]> eldest) {
                return size() > 4;
            }
        };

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
    static final int RUN_STRIDE = 20;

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
     * True when every visible vector cluster in the current row occupies exactly one column and
     * can be drawn as one shaped run with visual letter spacing. Local graphics are exempt: they
     * are painted by the minifont pass, not by the text pass.
     */
    private boolean mRunAllSingleColumn;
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
     * Minifont spans collected for the bottom of the frame.
     *
     * <p>Drawing every row's minifont immediately after that row's text preserves the exact
     * text-over-background z-order but costs one {@code save/setMatrix/restore} per row. A row
     * at or below the last row that contains vector text has no text drawn after it, so its
     * minifont can be delayed until the end of the frame without changing a single pixel: all
     * text that used to be painted after it is already above it, and minifont spans never
     * overlap across row bands. The collected spans are replayed under one matrix, which removes
     * the per-row save/setMatrix for exactly the rows where that reordering is provably safe.
     * Rows above the last text row still use the immediate path.</p>
     */
    private int[] mVisualBatchGlyphs = NO_VISUAL_GLYPHS;
    private int mVisualBatchGlyphCount;
    private int[] mVisualBatchRowStarts;
    private int[] mVisualBatchRowCounts;

    /**
     * Clean-row run-metadata cache for the stretched grid. The row-picture cache cannot be used
     * there because it bakes rounded view coordinates into the record. Run metadata is
     * coordinate-independent, so it can be replayed at any scroll offset. Entries are bounded and
     * keyed by row identity plus the per-row inputs that affect the run list; the row's monotonic
     * content version catches cell/style mutations.
     */
    private static final int VISUAL_RUN_CACHE_MAX_ROWS = 128;
    private final LinkedHashMap<TerminalRow, VisualRunCacheEntry> mVisualRunCache =
        new LinkedHashMap<TerminalRow, VisualRunCacheEntry>(
            VISUAL_RUN_CACHE_MAX_ROWS, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(
                    Map.Entry<TerminalRow, VisualRunCacheEntry> eldest) {
                return size() > VISUAL_RUN_CACHE_MAX_ROWS;
            }
        };

    /**
     * Frame-scoped minifont drawing state. The visual minifont pass used to acquire the
     * per-thread {@link Minifont.DrawState} and call {@code begin()} / {@code end()} for every
     * row, even when a row held one glyph. Hoisting it to the frame removes that fixed cost while
     * keeping the per-row background/text/minifont z-order unchanged.</p>
     */
    private Minifont.DrawState mVisualMinifontDrawState;
    private int mVisualMinifontColor;
    private boolean mVisualMinifontAtop;
    private boolean mVisualMinifontActive;
    /** Frame-wide visual metrics are finite and positive; checked once instead of per row. */
    private boolean mVisualMinifontMetricsValid;

    /** Bounded live-view cache of one display list per unchanged row. */
    private final RowPictureCache mRowCache = new RowPictureCache();
    private final RowPictureCache.RowRenderer mRowPictureRenderer = this::renderRow;

    /**
     * One minifont span recorded by the visual-grid pass: first column, code point, resolved ARGB
     * colour, underline/strike-through flags, then the cell count. Consecutive identical glyphs
     * share one record, so a full-block row writes one span instead of one record per cell. Kept
     * as a flat int array per row so a row with no local graphics costs no allocation.
     */
    private static final int VISUAL_GLYPH_STRIDE = 5;
    private static final int VISUAL_GLYPH_UNDERLINE = 1;
    private static final int VISUAL_GLYPH_STRIKE = 1 << 1;
    /**
     * M3: draw a repeated, equally-wide minifont span as one tiled rectangle instead of one
     * drawBitmap per cell. Below this length the shader setup costs more than the saved draws.
     */
    private static final int MIN_TILED_MINIFONT_GLYPHS = 4;
    private static final int[] NO_VISUAL_GLYPHS = new int[0];
    private static final int[] NO_VISUAL_BOUNDARIES = new int[0];

    /**
     * One clean row's run metadata. The same interleaved layout as the builder is stored; raw
     * style and reverse-video words are already resolved into colours by the run builder.
     */
    static final class VisualRunCacheEntry {
        int count;
        long version;
        boolean hasVectorText;
        boolean allSingleColumn;
        int cursorRunIndex = -1;
        int cursorRunCount;
        int columns;
        int cursorX;
        int cursorShape;
        int selectionX1;
        int selectionX2;
        boolean reverseVideo;
        long paletteHash;
        int textSizePx;
        float fontWidth;
        Typeface typeface;
        boolean cellFitted;

        int[] data;

        void ensureCapacity(int columns) {
            final int needed = Math.max(1, columns) * RUN_STRIDE;
            if (data != null && data.length >= needed) {
                return;
            }
            data = new int[needed];
        }

        boolean matches(TerminalRow line, int columns, int cursorX, int cursorShape,
                        int selectionX1, int selectionX2, boolean reverseVideo,
                        long paletteHash, int textSizePx, float fontWidth, Typeface typeface,
                        boolean cellFitted) {
            return lineAndCursorMatch(line, columns, cursorX, cursorShape, selectionX1, selectionX2)
                && modeAndFontMatch(reverseVideo, paletteHash, textSizePx, fontWidth, typeface,
                        cellFitted);
        }

        private boolean lineAndCursorMatch(TerminalRow line, int columns, int cursorX,
                                           int cursorShape, int selectionX1, int selectionX2) {
            final boolean lineMatches = version == line.getContentVersion()
                && this.columns == columns
                && this.cursorX == cursorX;
            final boolean cursorMatches = this.cursorShape == cursorShape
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
    /** Current row's visual minifont cells, recorded by the stretched-grid text pass. */
    private int[] mVisualGlyphs = NO_VISUAL_GLYPHS;
    private int mVisualGlyphCount;
    /**
     * Caller transform captured before the stretched-grid scale/translate, so integer masks can be
     * painted without going through that scale a second time.
     */
    private final Matrix mVisualCanvasMatrix = new Matrix();
    /**
     * M2: the caller's scale/translate matrix after the natural text transform. The immediate
     * minifont path switches to the visual matrix for one row and back to this matrix, which is
     * two native calls instead of save/setMatrix/restore.
     */
    private final Matrix mNaturalCanvasMatrix = new Matrix();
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
    /** Scratch for {@link KittyImageLayer#computeUnderlayBand}: {firstRow, endRow}. */
    private final int[] mUnderlayBand = new int[2];
    /**
     * Visual-grid text pass. It uses the same view transform as the cell layer and draws every
     * glyph at its natural outline size; only letter spacing changes the horizontal pitch. A
     * preview whose cells are smaller than the preferred font fits the font size before this
     * pass instead of scaling the finished glyphs.
     */
    private float mVisualTextCellWidth;
    private float mVisualTextGridLeft;
    private float mVisualTextGridTop;
    private float mVisualTextRowHeight;
    private float mVisualTextBaseline;
    /**
     * Visual bounds of the row currently being rendered. The grid origin and cell width are
     * frame-wide; the row top and bottom are set once per row, before any background or glyph is
     * painted, so every rectangle and mask in that row uses the same rounded vertical edge.
     */
    private float mVisualPassGridLeft;
    private float mVisualPassCellWidth;
    private int mVisualPassRowTop;
    private int mVisualPassRowBottom;
    /** Reused {@code [selx1, selx2]} pair for the row being painted; avoids a per-row allocation. */
    private final int[] mSelectionSpan = new int[2];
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
    private final int[] mColorOut = new int[2];

    /**
     * Alpha used for the *default* background fill: 255 = fully opaque, which is also the
     * "wallpaper behind the terminal" feature being off. Anything below 255 lets the real
     * device wallpaper (drawn by SurfaceFlinger below our translucent window) show through.
     */
    private int mBackgroundAlpha = 255;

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
    private static final PorterDuffXfermode SRC_ATOP_XFERMODE = new PorterDuffXfermode(PorterDuff.Mode.SRC_ATOP);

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
     */
    private static final int VECTOR_PAINT_CACHE_LIMIT = 64;
    /**
     * P2b: use {@link Canvas#drawText} for runs whose visible code points are printable ASCII.
     * The instrumented A/B test flips this to compare against the historical drawTextRun path.
     */
    private boolean mAsciiDrawText = true;
    private final LinkedHashMap<Long, Paint> mVectorPaintCache =
        new LinkedHashMap<Long, Paint>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<Long, Paint> eldest) {
                return size() > VECTOR_PAINT_CACHE_LIMIT;
            }
        };

    /**
     * Create a renderer from a pixel size.
     *
     * <p>This is the legacy API kept for Termux:Float and external consumers. Termux itself uses
     * {@link #TerminalRenderer(int, float, Typeface)}, which keeps the size in dp until this
     * renderer converts it once for {@link Paint}.</p>
     */
    public TerminalRenderer(int textSize, Typeface typeface) {
        this((float) textSize, 0, 0f, typeface, 0f, 0f, 0f, false, null);
    }

    /**
     * Create a renderer from a density-independent size.
     *
     * @param textSizeDp the font size in dp
     * @param density    the current display density; the only dp-to-px conversion happens here
     */
    public TerminalRenderer(int textSizeDp, float density, Typeface typeface) {
        this(pxFromDp(textSizeDp, density), textSizeDp, density,
                typeface, 0f, 0f, 0f, false, null);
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
        this(textSize, 0, 0f, typeface, cellWidth, lineSpacing, ascent, true, null);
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
        this(textSize, 0, 0f, typeface, cellWidth, lineSpacing, ascent, true, textPaint);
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
                             boolean explicitGrid, Paint textPaint) {
        mTextPaint = textPaint != null ? textPaint : new Paint();
        mCellFitted = explicitGrid;
        mTextSizePx = explicitGrid ? Math.round(textSizePx) : (int) textSizePx;
        mTextSizeDp = textSizeDp;
        mDensity = density;
        mTypeface = typeface;

        mTextPaint.setTypeface(typeface);
        mTextPaint.setAntiAlias(true);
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
        mFontWidthTolerance = 0.01f * mFontWidth;
        mFontWidth2 = 2.f * mFontWidth;
        mNaturalFontWidthPx = MinifontGeometry.fontWidthForLines(mFontWidth);

        premeasureAscii(explicitGrid, typeface);
    }

    /**
     * Fill the ASCII measure tables, reusing the shared BMP table for full-size paints.
     */
    private void premeasureAscii(boolean explicitGrid, Typeface typeface) {
        float[] sharedAscii = null;
        if (!explicitGrid) {
            // B3: reuse a cached BMP measure table for this (typeface, textSize) if one exists,
            // otherwise create and pre-measure it, then store it for later renderers to share.
            sharedAscii = sharedBmpMeasures(typeface);
            bmpMeasures = sharedAscii;
        } else {
            // An explicit-grid paint can have a fractional size and a calibrated text scale. Its
            // measurements must not enter the full-size shared table; ASCII is measured below and
            // the rest is cached per renderer in supplementaryMeasures.
            bmpMeasures = null;
        }

        // G1: pre-measure ASCII so the per-cell path never calls measureText. Full-screen
        // renderers reuse the shared table; explicit-grid renderers measure at their own paint size.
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

    private float[] sharedBmpMeasures(Typeface typeface) {
        final RenderKey key = new RenderKey(typeface, mTextSizePx);
        float[] shared;
        synchronized (BMP_MEASURES_CACHE) {
            shared = BMP_MEASURES_CACHE.get(key);
        }
        if (shared == null) {
            shared = new float[TerminalConstants.Unicode.BMP_LIMIT];
            // Pre-measure ASCII so the first paint does not pay for it; the rest is filled lazily.
            final StringBuilder sb = new StringBuilder(" ");
            for (int i = 0; i < TerminalConstants.Unicode.ASCII_LIMIT; i++) {
                sb.setCharAt(0, (char) i);
                shared[i] = mTextPaint.measureText(sb, 0, 1);
            }
            synchronized (BMP_MEASURES_CACHE) {
                BMP_MEASURES_CACHE.put(key, shared);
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
     * Drop every cached row picture. Called on lifecycle/theme transitions that can change the
     * pixels without touching the buffer's dirty bits.
     */
    public void clearRowCache() {
        mRowCache.clear();
        mVisualRunCache.clear();
    }

    /** Manual diagnostics only; not part of the rendering path. */
    String rowCacheDebugStats() {
        return mRowCache.debugStats();
    }

    /**
     * Measure text with the shared Paint forced into a style-neutral state.
     *
     * <p>The per-code-point advance cache is keyed by (typeface, text size) and is shared by every
     * renderer of that font, so a value stored in it must not depend on the style the Paint happens
     * to carry at the moment of the first measurement. That style is <em>not</em> neutral: a row's
     * runs are built after the previous row has already been drawn, and {@code drawRunText()} leaves
     * the style of the last run it drew on the shared Paint. For the box-drawing and block glyphs
     * that terminal art is made of, {@code setTextSkewX()} (italic) changes the measured advance by
     * a whole pixel at the font sizes in use — 18.0 becomes 19.0 at size 26. A single italic run
     * drawn above the art therefore caches the wrong advance for the whole process, and because
     * {@code drawRunText()} derives its mismatch scale as
     * {@code runWidthColumns * mFontWidth / measuredWidth}, every glyph of the affected run is then
     * drawn 18 * 16/19 ≈ 15.2 px wide inside a 16 px cell: a ~0.8 px seam at every cell boundary,
     * i.e. visibly "dancing" block art. Measuring here with the style stripped makes the cache
     * deterministic and independent of what was drawn before.</p>
     */
    private float measureNeutral(char[] line, int index, int count) {
        final boolean bold = mTextPaint.isFakeBoldText();
        final float skew = mTextPaint.getTextSkewX();
        final boolean underline = mTextPaint.isUnderlineText();
        final boolean strike = mTextPaint.isStrikeThruText();
        mTextPaint.setFakeBoldText(false);
        mTextPaint.setTextSkewX(0.f);
        mTextPaint.setUnderlineText(false);
        mTextPaint.setStrikeThruText(false);
        final float measured = mTextPaint.measureText(line, index, count);
        // Restore the exact previous state: vectorTextPaint() clones this measuring paint for the
        // draw path, and a clone must not inherit the temporary measurement style.
        mTextPaint.setFakeBoldText(bold);
        mTextPaint.setTextSkewX(skew);
        mTextPaint.setUnderlineText(underline);
        mTextPaint.setStrikeThruText(strike);
        return measured;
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
     * paints keep the letter spacing of the previous run, so the spacing is cleared first.
     */
    private float measureRunWidth(Paint paint, char[] text, int start, int count,
                                  boolean asciiOnly) {
        if (count <= 0) {
            return 0f;
        }
        setPaintLetterSpacing(paint, 0f);
        if (usesDrawText(asciiOnly)) {
            return paint.measureText(text, start, count);
        }
        final int end = start + count;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            return paint.getRunAdvance(text, start, end, start, end, false, end);
        }
        return paint.measureText(text, start, count);
    }

    private float measureCodePoint(int codePoint, char[] line, int index, int count) {
        // ASCII is pre-measured in the constructor for both grid modes, so the common path never
        // reaches the native shaper.
        if (codePoint < TerminalConstants.Unicode.ASCII_LIMIT) {
            return asciiMeasure[codePoint];
        }

        if (bmpMeasures != null && codePoint < TerminalConstants.Unicode.BMP_LIMIT) {
            float cached = bmpMeasures[codePoint];
            if (cached == 0f && codePoint != 0) {
                cached = measureNeutral(line, index, count);
                bmpMeasures[codePoint] = cached;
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
                             int selectionY1, int selectionY2, int selectionX1, int selectionX2,
                             float xOffset, float yOffset, int viewWidth,
                             Rect dirtyRect, boolean pixelsValid) {
        render(source, canvas, topRow, selectionY1, selectionY2, selectionX1, selectionX2,
                xOffset, yOffset, viewWidth, dirtyRect, pixelsValid, false);
    }

    /**
     * Render with an explicit row-cache switch.
     *
     * <p>The live view passes {@code true}; the preview rasterizer keeps the historical overload
     * above, which passes {@code false}. Preview renderers are thread-local and reused across
     * different snapshots, so a row picture from one snapshot must never be replayed for another.</p>
     */
    public final void render(TerminalRenderSource source, Canvas canvas, int topRow,
                             int selectionY1, int selectionY2, int selectionX1, int selectionX2,
                             float xOffset, float yOffset, int viewWidth,
                             Rect dirtyRect, boolean pixelsValid, boolean allowRowCache) {
        render(source, canvas, topRow, selectionY1, selectionY2, selectionX1, selectionX2,
                xOffset, yOffset, viewWidth, dirtyRect, pixelsValid, allowRowCache, 1f, 1f, false);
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
                             int selectionY1, int selectionY2, int selectionX1, int selectionX2,
                             float xOffset, float yOffset, int viewWidth,
                             Rect dirtyRect, boolean pixelsValid, boolean allowRowCache,
                             float contentScaleX, float contentScaleY, boolean visualGrid) {
        render(source, canvas, topRow, selectionY1, selectionY2, selectionX1, selectionX2,
                xOffset, yOffset, viewWidth, dirtyRect, pixelsValid, allowRowCache,
                contentScaleX, contentScaleY, visualGrid, null);
    }

    /**
     * Render with an optional Kitty image layer.
     *
     * <p>Follows the reference renderer's layer order: all cell backgrounds, then images with
     * {@code zIndex < 0}, then glyphs/decorations, and finally images with {@code zIndex >= 0}.
     * The layer draws in the caller's view coordinates, so the live view and the overview
     * rasterizer share one placement pass and one geometry.</p>
     */
    public final void render(TerminalRenderSource source, Canvas canvas, int topRow,
                             int selectionY1, int selectionY2, int selectionX1, int selectionX2,
                             float xOffset, float yOffset, int viewWidth,
                             Rect dirtyRect, boolean pixelsValid, boolean allowRowCache,
                             float contentScaleX, float contentScaleY, boolean visualGrid,
                             KittyImageLayer images) {
        if (!(contentScaleX > 0f) || !FiniteMath.isFinite(contentScaleX)) {
            contentScaleX = 1f;
        }
        if (!(contentScaleY > 0f) || !FiniteMath.isFinite(contentScaleY)) {
            contentScaleY = 1f;
        }
        final boolean hasImageUnderlay = images != null && images.hasUnderlay();
        final float imageCellWidth = mFontWidth * contentScaleX;
        final float imageCellHeight = mRenderLineSpacing * contentScaleY;
        final float imageGridLeft = xOffset * contentScaleX;
        final float imageGridTop = (mRenderLineSpacingAndAscent + yOffset) * contentScaleY;
        final KittyImageGeometry imageGeometry = images != null
            ? new KittyImageGeometry(imageGridLeft, imageGridTop,
                imageGridLeft + source.getColumns() * imageCellWidth,
                imageGridTop + source.getRows() * imageCellHeight,
                imageCellWidth, imageCellHeight,
                source.getCellWidthPixels(), source.getCellHeightPixels())
            : null;
        mVisualGrid = visualGrid;
        mDrawRowBackgrounds = true;
        canvas.getMatrix(mEntryCanvasMatrix);
        // B4: bring the Paint back to the baseline style *and* record that in the cache. The Paint is
        // a field shared by every frame, so a frame whose last drawn run was italic/bold/underline/
        // struck-through leaves the Paint in that state. Only resetting the cache to "clean" here
        // (without touching the Paint) would make drawRunText() believe the style is already applied
        // and skip the setter, leaking that style into every run of every following frame — visible
        // as a whole screen of italic text once the styled row scrolls out of view. The color is
        // tracked separately below because drawRunText() also sets it for cursor/background fills.
        mTextPaint.setFakeBoldText(false);
        mTextPaint.setUnderlineText(false);
        mTextPaint.setTextSkewX(0.f);
        mTextPaint.setStrikeThruText(false);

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
        final boolean cursorVisible = source.shouldCursorBeVisible();
        final int[] palette = source.getPalette();
        final int cursorShape = source.getCursorStyle();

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
        final boolean splitNatural = hasImageUnderlay && !visualGrid && !bandedUnderlay;

        if (allowRowCache) {
            // A visual-grid row picture would bake rounded view coordinates into a record that is
            // reused at other scroll offsets. Keep the cache for the natural grid, where those
            // coordinates are offset-independent, and draw the stretched grid directly. Drop the
            // flag before mRowCache.prepare() so a visual frame does not hash the palette and
            // reset a row-picture cache that it will not use.
            // A row picture bakes backgrounds and glyphs into one display list, which cannot be
            // replayed on both sides of the underlay. A banded frame caches every row outside the
            // underlay band and draws only the band itself split.
            allowRowCache = !visualGrid && (!hasImageUnderlay || bandedUnderlay);
            if (allowRowCache) {
                mRowCache.prepare(columns, source.getRows(), reverseVideo, paletteHash(palette),
                        selectionY1, selectionY2, selectionX1, selectionX2);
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
        mRowCache.beginRecordBudget(dirtyVisible);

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
        if (mVisualGrid) {
            canvas.getMatrix(mNaturalCanvasMatrix);
        }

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
        baseFillPaint.setColor(bgColor);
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
            // The view clears the buffer's dirty set after a full-clip frame. That set also covers
            // screen rows below the viewport while the user is scrolled into history; those rows
            // were not drawn, so a cached picture for one of them would survive the clear and be
            // replayed after its content changed. Drop those entries before the clear happens.
            // Split underlay frames do not replay the cache, but their clear is still global, so
            // stale offscreen entries must be dropped for the next unsplit frame as well.
            if (allowRowCache || hasImageUnderlay) {
                mRowCache.removeDirtyOffscreen(source, topRow, endRow);
            }
        }

        // VTE paints all cell backgrounds before any glyph. Do the same for the stretched grid:
        // this pre-pass owns the base row bands, explicit cell colours, selection and cursor
        // rectangles; the main loop below then draws only text (and records minifont cells).
        if (mVisualGrid) {
            mVisualLastTextRow = -1;
            prepareVisualColumnBoundaries(columns, visualGridLeft, visualCellWidth);
            prepareVisualRowBoundaries(endRow - topRow, visualGridTop, visualRowHeight,
                visualCellWidth);
            renderVisualBackgrounds(source, canvas, topRow, endRow, renderStartRow,
                renderEndRow, columns, cursorRow, cursorVisible, cursorCol, cursorShape,
                selectionY1, selectionY2, selectionX1, selectionX2,
                reverseVideo, palette, rawBgColor, dirtyRect, pixelsValid, forceDraw,
                baseFillPaint);
        } else if (splitNatural || bandedUnderlay) {
            // The natural grid normally interleaves background and glyphs per row. Split it so
            // negative-z images can sit between the two layers, matching the reference renderer.
            // A banded frame pre-paints only the rows the underlay covers.
            final int bandFirstRow = bandedUnderlay ? topRow + mUnderlayBand[0] : topRow;
            final int bandLastRow = bandedUnderlay ? topRow + mUnderlayBand[1] : endRow;
            renderNaturalBackgrounds(source, canvas, topRow, endRow, bandFirstRow, bandLastRow,
                renderStartRow, renderEndRow, columns, cursorRow, cursorVisible, cursorCol,
                cursorShape, selectionY1, selectionY2, selectionX1, selectionX2,
                reverseVideo, palette, rawBgColor, dirtyRect, baseFillPaint, viewLeft, viewRight);
        }

        if (hasImageUnderlay) {
            drawUnderlay(canvas, images, imageGeometry, topRow);
        }

        // Rows at or below the last vector-text row have no text drawn after their minifont in
        // this frame. Collecting their minifont spans removes the per-row matrix switch without
        // changing z-order; rows above it keep the immediate text-then-minifont sequence. B3:
        // the background pre-pass already recorded the last such row while it stored the runs.
        final int lastVisualTextRow = mVisualGrid ? mVisualLastTextRow : -1;
        if (mVisualGrid) {
            beginVisualMinifontFrame();
        }

        // The split background pass already painted every row band and cell fill; the text half
        // must not draw them again over the underlay.
        mDrawRowBackgrounds = !splitNatural;
        float heightOffset = mRenderLineSpacingAndAscent;
        for (int row = topRow; row < endRow; row++) {
            heightOffset += mRenderLineSpacing;
            final int viewportRow = row - topRow;
            final boolean rowInUnderlayBand = bandedUnderlay
                && viewportRow >= mUnderlayBand[0] && viewportRow < mUnderlayBand[1];
            // Partial repaint: skip rows that do not intersect the dirty region. heightOffset is
            // advanced above for every row, so the y-coordinate stays correct for rendered rows.
            if (row < renderStartRow || row >= renderEndRow) {
                continue;
            }

            if (mVisualGrid) {
                // The background pre-pass owns the run list and painted every cell background and
                // the cursor. This branch only replays text and records local graphics; it does
                // not need the row-picture cache, cursor/selection lookup or a second row scan.
                final int visualRowIndex = row - topRow;
                final VisualRunCacheEntry entry = mVisualRowEntries[visualRowIndex];
                if (entry == null) {
                    continue;
                }
                final TerminalRow visualLine = mVisualRowLines[visualRowIndex];
                mVisualTextBaseline = visualBaseline(
                    mVisualTextGridTop + visualRowIndex * mVisualTextRowHeight,
                    mVisualTextRowHeight, mRenderLineSpacing, mRenderAscent);
                canvas.save();
                canvas.setMatrix(mVisualCanvasMatrix);
                if (dirtyRect != null) {
                    canvas.clipRect(0, visualClipTop, visualClipRight, visualClipBottom);
                }
                mVisualGlyphCount = 0;
                drawStoredVisualRunsDirect(canvas, visualLine.mText, entry);
                canvas.restore();
                if (row >= lastVisualTextRow) {
                    // Rows at or below the last vector-text row have no text drawn after their
                    // minifont, so their spans can be replayed under one end-of-frame matrix.
                    recordVisualMinifontBatch(visualRowIndex);
                } else {
                    drawVisualMinifontRow(canvas, mVisualGlyphs, mVisualGlyphCount,
                        visualRowHeight, mVisualRowBoundaries[visualRowIndex],
                        mVisualRowBoundaries[visualRowIndex + 1]);
                }
                continue;
            }

            // E2: skip rows whose content did not change. The pixels they show are still the ones
            // from the previous frame, so neither the base fill nor any glyph is needed. The
            // cursor is not part of the row's content, so the view marks the old and new cursor
            // rows dirty itself when the cursor moves.
            // A full frame without the row-picture cache never consults the dirty bit: every
            // visible row is drawn, and the visual run cache is keyed by content version instead.
            final boolean rowDirty = (allowRowCache || dirtyRect != null)
                && source.isRowDirty(row);
            if (!splitNatural && dirtyRect != null && pixelsValid && !forceDraw && !rowDirty) {
                continue;
            }

            final float rowTop = heightOffset - mRenderLineSpacing;
            // F1/F4: full repaints are covered by drawColor(); partial repaints must fill the
            // whole view band, margins included, before the glyph grid is clipped. The banded
            // underlay pre-pass already filled its own rows.
            if (dirtyRect != null && !splitNatural && !rowInUnderlayBand) {
                canvas.drawRect(viewLeft, rowTop, viewRight, heightOffset, baseFillPaint);
            }

            final int cursorX = (row == cursorRow && cursorVisible) ? cursorCol : -1;
            int selx1 = -1;
            int selx2 = -1;
            if (row >= selectionY1 && row <= selectionY2) {
                if (row == selectionY1) {
                    selx1 = selectionX1;
                }
                selx2 = (row == selectionY2) ? selectionX2 : columns;
            }

            final TerminalRow lineObject = source.getLineOrBlank(row);
            final boolean blankRow = lineObject.isBlankAndUniform();

            RowPictureCache.Entry cached = null;
            if (allowRowCache && !blankRow && !rowDirty && !rowInUnderlayBand) {
                cached = mRowCache.get(lineObject);
                if (cached != null && mRowCache.matches(cached, lineObject, columns, cursorX,
                        cursorShape, selx1, selx2)) {
                    mRowCache.onHit();
                    mRowCache.draw(canvas, cached, rowTop, mRenderLineSpacing);
                    continue;
                }
                mRowCache.onMiss();
            }

            // E2: the dirty bit is dropped only after the row is known to be rendered. On a full
            // frame the view clears the whole pending set after a successful frame.
            if (dirtyRect != null) {
                source.clearRowDirty(row);
            }

            // N1 cache admission. A dirty row is recorded only while the frame is sparse; when
            // many rows changed at once, recording all of them would cost more than the direct
            // draw and would recreate the full-screen cache-fill spike. Clean rows may still fill
            // the cache, but only up to the per-frame budget. Dirty records are bounded by the
            // dirty gate, clean records by the budget; together they cap the frame at 16.
            // A row inside the underlay band is never recorded: its picture would bake the layer
            // order this frame is drawing around the image.
            final boolean cacheableRow = allowRowCache && !blankRow && !rowInUnderlayBand;
            final boolean recordThisRow = cacheableRow && mRowCache.shouldRecordRow(rowDirty);

            // The banded pre-pass painted the band's fills; the text half must not repeat them.
            mDrawRowBackgrounds = !splitNatural && !rowInUnderlayBand;
            if (recordThisRow) {
                if (cached == null) {
                    cached = mRowCache.createEntry();
                }
                mRowCache.record(cached, source, lineObject, columns, cursorX,
                        selx1, selx2, cursorShape, reverseVideo, palette, rawBgColor,
                        mRenderLineSpacing, mFontWidth, mRowPictureRenderer);
                mRowCache.put(lineObject, cached);
                mRowCache.draw(canvas, cached, rowTop, mRenderLineSpacing);
                mRowCache.onRowRecorded(rowDirty);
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

        mDrawRowBackgrounds = true;
        if (mVisualGrid) {
            flushVisualMinifontBatch(canvas, visualRowHeight);
            endVisualMinifontFrame();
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
     * Natural-grid half of the image-underlay split: paints the row bands, explicit cell colour,
     * selection and cursor fill, but no glyphs. The main loop then draws only text.
     *
     * <p>Only rows in {@code [bandFirstRow, bandLastRow)} are painted. A band that covers the
     * whole viewport passes the full range (the unsplit-underlay frame); a narrower band lets the
     * other rows keep their cached row pictures.</p>
     */
    private void renderNaturalBackgrounds(TerminalRenderSource source, Canvas canvas, int topRow,
                                          int endRow, int bandFirstRow, int bandLastRow,
                                          int renderStartRow, int renderEndRow,
                                          int columns, int cursorRow, boolean cursorVisible,
                                          int cursorCol, int cursorShape, int selectionY1,
                                          int selectionY2, int selectionX1, int selectionX2,
                                          boolean reverseVideo, int[] palette, int rawBgColor,
                                          Rect dirtyRect, Paint baseFillPaint, float viewLeft,
                                          float viewRight) {
        mDrawRowBackgrounds = true;
        float heightOffset = mRenderLineSpacingAndAscent;
        for (int row = topRow; row < endRow; row++) {
            heightOffset += mRenderLineSpacing;
            if (row < renderStartRow || row >= renderEndRow) {
                continue;
            }
            if (row < bandFirstRow || row >= bandLastRow) {
                continue;
            }
            final float rowTop = heightOffset - mRenderLineSpacing;
            if (dirtyRect != null) {
                canvas.drawRect(viewLeft, rowTop, viewRight, heightOffset, baseFillPaint);
            }
            final int cursorX = (row == cursorRow && cursorVisible) ? cursorCol : -1;
            int selx1 = -1;
            int selx2 = -1;
            if (row >= selectionY1 && row <= selectionY2) {
                if (row == selectionY1) {
                    selx1 = selectionX1;
                }
                selx2 = (row == selectionY2) ? selectionX2 : columns;
            }
            final TerminalRow lineObject = source.getLineOrBlank(row);
            renderRow(canvas, source, lineObject, columns, cursorX, selx1, selx2, cursorShape,
                reverseVideo, palette, rawBgColor, heightOffset, false);
        }
    }

    /**
     * Runs the image underlay in the caller's coordinate system. The renderer's own scale and
     * translate are still installed on the canvas at this point; restoring the entry matrix lets
     * the view draw its placements with the same view-pixel metrics it uses for the over band.
     */
    private void drawUnderlay(Canvas canvas, KittyImageLayer images,
                              KittyImageGeometry geometry, int renderTopRow) {
        canvas.save();
        canvas.setMatrix(mEntryCanvasMatrix);
        try {
            images.drawUnderlay(canvas, geometry, renderTopRow);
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

    /** Palette is mutated in place by OSC 4 / theme changes, so identity comparison is not enough. */
    private static long paletteHash(int[] palette) {
        long hash = 1L;
        for (int color : palette) {
            hash = 31L * hash + color;
        }
        return hash;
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
        mRunAllSingleColumn = true;
        mRunCursorIndex = -1;
        mRunCursorCount = 0;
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
                // the tail run's measured width would be wrong. Measure once (line/index/count
                // are only consulted for supplementary code points; ' ' is BMP so they're
                // effectively ignored). The visual pre-pass uses the same width when it
                // rebuilds the run list.
                spaceMismatch = Math.abs(measureCodePoint(' ', line, 0, 1) - mFontWidth) > mFontWidthTolerance;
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
                if ((effect & (TextStyle.CHARACTER_ATTRIBUTE_UNDERLINE | TextStyle.CHARACTER_ATTRIBUTE_STRIKETHROUGH)) == 0) {
                    resolveRunColors(uniformStyle, effect, reverseVideo, palette, mColorOut);
                    final int backColor = mColorOut[1];
                    if (backColor != rawBgColor) {
                        if (!mVisualGrid) {
                            if (mDrawRowBackgrounds) {
                                canvas.drawRect(0f,
                                    heightOffset - mRenderLineSpacingAndAscent + mRenderAscent,
                                    columns * mFontWidth, heightOffset, bgFillPaint(backColor));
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
            final int uniformFrom = lineObject.getStyleUniformFromColumn();
            final int candidate = (uniformFrom > tailStartCol) ? uniformFrom : tailStartCol;
            // A cursor or a selection inside the tail would have to split it, so bail out
            // instead — correctness before speed, and both are rare.
            if (candidate < columns && cursorX < candidate && (selx1 < 0 || selx2 < candidate)) {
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
        boolean lastRunInsideCursor = false;
        boolean lastRunInsideSelection = false;
        int lastRunStartColumn = -1;
        int lastRunStartIndex = 0;
        boolean lastRunFontWidthMismatch = false;
        boolean lastRunBlockFill = false;
        boolean lastRunEmojiCluster = false;
        boolean lastRunAsciiOnly = true;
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

        for (int column = 0; column < lastColumn; ) {
            final boolean inTail = column >= tailStartCol;
            // Defensive tail for a malformed row whose Java-char text ends
            // before its columns do. Without this, clusterEnd()/clusterWidth()
            // would be called at the limit and make zero progress, spinning on
            // the last cell forever.
            final boolean textExhausted = currentCharIndex >= charsUsedInLine;
            final boolean tailCell = inTail || textExhausted;
            final char charAtIndex;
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
            if (tailCell) {
                charAtIndex = ' ';
                charsForCodePoint = 1;
                codePoint = ' ';
                codePointWcWidth = 1;
                measuredCodePointWidth = mFontWidth;
            } else {
                charAtIndex = line[currentCharIndex];
                if (rowHasComplexChars) {
                    // A row with any wide/zero-width/surrogate code point may
                    // hold emoji sequences. Measure the whole grapheme cluster
                    // as one cell slot instead of walking its code points and
                    // letting the combining-char eater hide the mismatch.
                    final boolean isHighSurrogate = Character.isHighSurrogate(charAtIndex);
                    codePoint = isHighSurrogate
                        ? Character.toCodePoint(charAtIndex, line[currentCharIndex + 1])
                        : charAtIndex;
                    final int clusterEnd = EmojiWidth.clusterEnd(line, currentCharIndex, charsUsedInLine);
                    charsForCodePoint = clusterEnd - currentCharIndex;
                    codePointWcWidth = EmojiWidth.clusterWidthAtEnd(line, currentCharIndex, clusterEnd);
                    clusterHasContinuation = charsForCodePoint > Character.charCount(codePoint);
                    if (clusterHasContinuation) {
                        measuredCodePointWidth =
                            measureNeutral(line, currentCharIndex, charsForCodePoint);
                    } else if (charAtIndex < TerminalConstants.Unicode.ASCII_LIMIT) {
                        measuredCodePointWidth = asciiMeasure[charAtIndex];
                    } else {
                        localGraphic = Minifont.handles(codePoint);
                        // A pure minifont glyph never uses the fallback advance. Keeping the
                        // measurement out of this branch also avoids a native text measurement
                        // for every box-drawing or block cell in a full-screen bitmap.
                        measuredCodePointWidth = localGraphic ? 0f
                            : measureCodePoint(codePoint, line, currentCharIndex,
                                charsForCodePoint);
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
                    localGraphic = !isHighSurrogate && Minifont.handles(codePoint);
                    measuredCodePointWidth = localGraphic ? 0f
                        : measureCodePoint(codePoint, line, currentCharIndex, charsForCodePoint);
                }
            }
            final boolean emojiCluster = !tailCell && rowHasComplexChars
                && isEmojiCluster(codePoint, codePointWcWidth);
            // G5: the width the cell is supposed to occupy — wcwidth is 0, 1 or 2, so
            // the multiply is avoided for the (by far most common) single-width case.
            final float expectedCodePointWidth = (codePointWcWidth == 1) ? mFontWidth
                : (codePointWcWidth == 2) ? mFontWidth2 : codePointWcWidth * mFontWidth;
            final boolean insideCursor = cursorX == column || codePointWcWidth == 2 && cursorX == column + 1;
            final boolean insideSelection = column >= selx1 && column <= selx2;
            final long style = lineObject.getStyle(column);

            // Local graphics are drawn from integer cell geometry, never from the fallback font's
            // advance or ink box. Forcing the mismatch flag off here also keeps the old
            // per-code-point canvas scale and the shaped-run fit from touching their coordinates.
            // A cluster with a continuation (a combining mark, a variation selector or a ZWJ
            // sequence) must stay on the fallback path: the minifont rasteriser can only draw the
            // base glyph, and advancing a continuation as a full cell would shift the rest of the
            // run. Keeping the whole cluster in drawTextRun() also preserves the combining mark.
            final boolean minifont = !tailCell && !clusterHasContinuation
                && localGraphic;
            // A glyph whose measured width differs from what wcwidth() predicts — a font that is not
            // truly monospace, or an exotic character like a smiley that android's font
            // renders wide — is drawn scaled to the width wcwidth() expects.
            // F5: same test as before, expressed as a multiply — one float division per code
            // point of every frame removed from the hottest loop in the renderer.
            // T8: the tail's ' ' is already known to match (the row was disqualified above when
            // it didn't), so this collapses to false with no multiply.
            final boolean fontWidthMismatch = minifont ? false : (tailCell ? false
                : (charAtIndex < TerminalConstants.Unicode.ASCII_LIMIT) ? asciiMismatch[charAtIndex]
                : Math.abs(measuredCodePointWidth - expectedCodePointWidth) > mFontWidthTolerance);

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
            final float mismatchRatio = (fontWidthMismatch && codePointWcWidth > 0)
                ? measuredCodePointWidth / expectedCodePointWidth : -1.f;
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

            // Row-level fast-path gate for the natural-text visual pass. Local graphics are
            // ignored because they are painted by the minifont pass. Everything else must be an
            // atomic one-column cluster: wide, emoji, combining and fallback clusters go through
            // the cluster walk, where their own span and advance determine the spacing.
            final boolean nonAtomicCluster = clusterHasContinuation || codePointWcWidth != 1
                    || emojiCluster || fontWidthMismatch || blockFill;
            if (!minifont && (nonAtomicCluster || charsForCodePoint != 1)) {
                mRunAllSingleColumn = false;
            }

            // Ghostty breaks a run between f+l/f+i and s+t before shaping so fonts with
            // standard text ligatures do not merge ordinary words in terminal text.
            final boolean badLigaturePair = !tailCell
                    && codePointWcWidth == 1 && charsForCodePoint == 1
                    && ((previousCodePoint == 'f' && (codePoint == 'l' || codePoint == 'i'))
                        || (previousCodePoint == 's' && codePoint == 't'));
            final boolean runStyleBoundary = emojiCluster || lastRunEmojiCluster
                    || blockFill != lastRunBlockFill || minifont != lastRunMinifont
                    || style != lastRunStyle || badLigaturePair;
            final boolean runRangeBoundary = insideCursor != lastRunInsideCursor
                    || insideSelection != lastRunInsideSelection
                    || fontWidthMismatch != lastRunFontWidthMismatch || scaleChanged;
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
                        lastRunStyle, lastRunEffect, lastRunInsideCursor, cursorShape, reverseVideo, lastRunInsideSelection, lastRunFontWidthMismatch,
                        lastRunBlockFill, lastRunEmojiCluster, lastRunAsciiOnly, lastRunMinifont, lastRunMinifontUniform);
                }
                measuredWidthForRun = 0.f;
                lastRunStyle = style;
                lastRunEffect = TextStyle.decodeEffect(style);
                lastRunInsideCursor = insideCursor;
                lastRunInsideSelection = insideSelection;
                lastRunStartColumn = column;
                lastRunStartIndex = currentCharIndex;
                lastRunFontWidthMismatch = fontWidthMismatch;
                lastRunBlockFill = blockFill;
                lastRunEmojiCluster = emojiCluster;
                lastRunAsciiOnly = true;
                lastRunMinifont = minifont;
                lastRunMinifontUniform = uniformBlockFill ? codePoint : 0;
                lastRunMismatchRatio = mismatchRatio;
                // F0: whether the run may be trimmed at all is decided by what the run *is*:
                //  · underline / strike-through are text decorations that drawTextRun() paints
                //    across blank cells as well, so trimming would shorten the line;
                //  · a mismatched run is drawn with a single canvas scale derived from the
                //    measured width of all its code points, so dropping some would rescale it.
                lastRunNoTrim = fontWidthMismatch
                    || (lastRunEffect & (TextStyle.CHARACTER_ATTRIBUTE_UNDERLINE | TextStyle.CHARACTER_ATTRIBUTE_STRIKETHROUGH)) != 0;
                runContentEnd = currentCharIndex;
                runContentColumn = column;
                runHasCombining = false;
            }
            lastRunAsciiOnly &= asciiCell;
            previousCodePoint = (!tailCell && !clusterHasContinuation
                    && codePointWcWidth == 1 && charsForCodePoint == 1) ? codePoint : 0;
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
            if (rowHasComplexChars) {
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
                lastRunStyle, lastRunEffect, lastRunInsideCursor, cursorShape, reverseVideo, lastRunInsideSelection, lastRunFontWidthMismatch,
                lastRunBlockFill, lastRunEmojiCluster, lastRunAsciiOnly, lastRunMinifont, lastRunMinifontUniform);
        }
        if (g3) {
            // The tail run's char count is 0 unless the style carries a text
            // decoration — underline and strike-through are painted by drawTextRun() across
            // blank cells too, so those runs keep their blanks (F0's `lastRunNoTrim` rule).
            final int tailColumns = columns - g3Start;
            final long tailStyle = lineObject.getStyle(g3Start);
            final int tailEffect = TextStyle.decodeEffect(tailStyle);
            final boolean tailNoTrim = (tailEffect
                & (TextStyle.CHARACTER_ATTRIBUTE_UNDERLINE | TextStyle.CHARACTER_ATTRIBUTE_STRIKETHROUGH)) != 0;
            addRun(source, g3Start, tailColumns, tailNoTrim ? tailColumns : 0, currentCharIndex, tailNoTrim ? tailColumns : 0,
                tailColumns * mFontWidth, tailStyle, tailEffect, false, cursorShape, reverseVideo, false,
                false, false, false, true, false, 0);
        }

        // Resolve each run's colors once here so that pass A (backgrounds) and pass B (text)
        // below do not each re-run the palette lookup + reverse-video swap per run per frame.
        for (int i = 0; i < mRunCount; i++) {
            final int base = i * RUN_STRIDE;
            final long style = ((long) mRunData[base + RUN_STYLE_HIGH] << 32)
                | (mRunData[base + RUN_STYLE_LOW] & 0xFFFFFFFFL);
            resolveRunColors(style, mRunData[base + RUN_EFFECT],
                mRunData[base + RUN_REVERSE_VIDEO] != 0, palette, mColorOut);
            mRunData[base + RUN_FORE_COLOR] = mColorOut[0];
            mRunData[base + RUN_BACK_COLOR] = mColorOut[1];
        }

        // G4: merge adjacent runs that are indistinguishable on screen. Pass A already collapses
        // same-colour background rects, but pass B still issues one drawTextRun() per run, and
        // two neighbouring cells that carry *different* raw style words can still be identical
        // once resolved — a 256-colour index that maps to the same ARGB, a bold flag that only
        // matters for the first 8 palette entries, a protected/blink bit nothing renders.
        //
        // This is a post-pass over the finished run list rather than a change to the run-break
        // condition: resolving colours per *cell* (to compare them) would put two palette
        // lookups and a handful of branches into the hottest loop in the renderer, which is
        // exactly the trade the plan flagged as "measure first". Over the ~10 runs of a row it
        // costs a dozen long compares.
        if (mRunCount > 1) {
            int w = 0;
            for (int r = 1; r < mRunCount; r++) {
                if (runsMerge(w, r)) {
                    mergeRunInto(w, r);
                    if (mRunCursorIndex == r) {
                        mRunCursorIndex = w;
                    }
                    if (mRunCursorCount > 0
                            && mRunData[r * RUN_STRIDE + RUN_CURSOR_COLOR] != 0) {
                        mRunCursorCount--;
                    }
                } else {
                    w++;
                    if (w != r) {
                        copyRun(r, w);
                        if (mRunCursorIndex == r) {
                            mRunCursorIndex = w;
                        }
                    }
                }
            }
            mRunCount = w + 1;
        }

        // Pass A: background rectangles, drawn immediately with drawRect(). In stretched-grid mode
        // every rectangle is rounded to the same shared visual cell edge; the natural grid keeps
        // the historical fractional path unchanged. Note: no Path batching - drawPath() records
        // the path into the display list and replays it after onDraw() returns, which is fragile
        // (e.g. rewinding or reusing the path too early yields garbage primitives on some GPU
        // drivers), so plain drawRect() calls are used.
        if (mDrawRowBackgrounds) {
        if (mVisualGrid) {
            drawVisualBackgrounds(canvas, rawBgColor);
        } else {
            for (int i = 0; i < mRunCount; i++) {
                final int base = i * RUN_STRIDE;
                if (mRunData[base + RUN_FONT_WIDTH_MISMATCH] != 0) {
                    continue;
                }
                final int backColor = mRunData[base + RUN_BACK_COLOR];
                // Skip runs whose background equals the base fill — it is already on the canvas.
                // The comparison must use rawBgColor, the *effective* base colour: reverse video
                // swaps fore/back in resolveRunColors, so there the default cells carry the
                // foreground palette entry as their background (comparing against
                // COLOR_INDEX_BACKGROUND would repaint the whole screen opaque and kill the
                // transparency in reverse-video mode).
                if (backColor == rawBgColor) {
                    continue;
                }

                int endRun = i + 1;
                while (endRun < mRunCount) {
                    final int endBase = endRun * RUN_STRIDE;
                    if (mRunData[endBase + RUN_FONT_WIDTH_MISMATCH] != 0) {
                        break;
                    }
                    if (mRunData[endBase + RUN_BACK_COLOR] != backColor) {
                        break;
                    }
                    endRun++;
                }

                final float left = mRunData[base + RUN_START_COLUMN] * mFontWidth;
                final int lastBase = (endRun - 1) * RUN_STRIDE;
                final float right = (mRunData[lastBase + RUN_START_COLUMN]
                    + mRunData[lastBase + RUN_WIDTH_COLUMNS]) * mFontWidth;
                // Painted backgrounds (explicit SGR/truecolor colours, inverse video,
                // selection) get the same alpha as the default fill so the wallpaper shows
                // through them at the same rate as through the default background. The fill
                // must use SRC: it replaces the base fill instead of stacking on it — an
                // SRC_OVER translucent layer over the translucent base would compose to a
                // higher alpha (2A−A²), leaving painted cells more opaque than (and tinted
                // by) their neighbours. bgFillPaint() picks SRC_OVER or SRC accordingly.
                canvas.drawRect(left, heightOffset - mRenderLineSpacingAndAscent + mRenderAscent, right, heightOffset, bgFillPaint(backColor));

                i = endRun - 1;
            }
        }

        // The split background pass owns mismatch fills: they are cell backgrounds and must stay
        // below negative-z images. The cursor is a separate effect layer in the reference, so it
        // is painted by the text half, above the underlay and before the glyphs.
        if (!mVisualGrid && !drawText) {
            for (int i = 0; i < mRunCount; i++) {
                final int base = i * RUN_STRIDE;
                final float left = mRunData[base + RUN_START_COLUMN] * mFontWidth;
                final float right = left + mRunData[base + RUN_WIDTH_COLUMNS] * mFontWidth;
                drawMismatchBackground(canvas, mRunData[base + RUN_FONT_WIDTH_MISMATCH] != 0,
                    mRunData[base + RUN_BACK_COLOR], rawBgColor, left, right, heightOffset);
            }
        }
        }

        // Pass B: text (and cursor, and any scaled background) drawn on top of the backgrounds.
        // The stretched-grid background pre-pass calls this method with drawText=false: all cell
        // backgrounds in the frame must be laid down before the first glyph, so a glyph that
        // overflows its cell cannot be clipped by a later row's background.
        if (drawText) {
            for (int i = 0; i < mRunCount; i++) {
                final int base = i * RUN_STRIDE;
                drawRunText(canvas, line, heightOffset,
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
                    mRunData[base + RUN_FONT_WIDTH_MISMATCH] != 0, rawBgColor,
                    mRunData[base + RUN_BLOCK_FILL] != 0,
                    mRunData[base + RUN_EMOJI_CLUSTER] != 0,
                    mRunData[base + RUN_ASCII_ONLY] != 0,
                    mRunData[base + RUN_MINIFONT] != 0,
                    mRunData[base + RUN_MINIFONT_UNIFORM]);
            }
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
     * painting off, so the builder skips native glyph measurement and only resolves the colours,
     * selection and cursor needed for the background pass.</p>
     */
    private void renderVisualBackgrounds(TerminalRenderSource source, Canvas canvas,
                                         int topRow, int endRow, int renderStartRow,
                                         int renderEndRow, int columns, int cursorRow,
                                         boolean cursorVisible, int cursorCol, int cursorShape,
                                         int selectionY1, int selectionY2, int selectionX1,
                                         int selectionX2, boolean reverseVideo, int[] palette,
                                         int rawBgColor, Rect dirtyRect, boolean pixelsValid,
                                         boolean forceDraw, Paint baseFillPaint) {
        // The whole pre-pass runs in view coordinates. Installing the caller's pre-scale matrix
        // once avoids a save/setMatrix/restore pair for every row's band, backgrounds and cursor.
        final long paletteHash = paletteHash(palette);
        canvas.save();
        canvas.setMatrix(mVisualCanvasMatrix);
        try {
            float heightOffset = mRenderLineSpacingAndAscent;
            for (int row = topRow; row < endRow; row++) {
                heightOffset += mRenderLineSpacing;
                if (shouldSkipBackgroundRow(source, row, renderStartRow, renderEndRow,
                        dirtyRect, pixelsValid, forceDraw)) {
                    continue;
                }

                final int visualRowIndex = row - topRow;
                mVisualPassRowTop = mVisualRowBoundaries[visualRowIndex];
                mVisualPassRowBottom = mVisualRowBoundaries[visualRowIndex + 1];
                if (dirtyRect != null) {
                    drawVisualRowBand(canvas, baseFillPaint);
                }

                final int cursorX = (row == cursorRow && cursorVisible) ? cursorCol : -1;
                resolveSelectionSpan(row, selectionY1, selectionY2, selectionX1, selectionX2,
                    columns);
                final int selx1 = mSelectionSpan[0];
                final int selx2 = mSelectionSpan[1];

                final TerminalRow lineObject = source.getLineOrBlank(row);
                final VisualRunCacheEntry painted = paintRowBackgrounds(canvas, source, lineObject,
                    mVisualRunCache.get(lineObject), columns, cursorX, cursorShape, selx1, selx2,
                    reverseVideo, palette, rawBgColor, heightOffset, paletteHash);
                mVisualRowEntries[visualRowIndex] = painted;
                mVisualRowLines[visualRowIndex] = lineObject;
                if (painted.hasVectorText) {
                    mVisualLastTextRow = row;
                }
                // E2: this row has now been painted, from the cache or directly. On a partial
                // frame its dirty bit can be dropped; rows outside the clip keep theirs. The
                // visual text pass below reads mVisualRowEntries, not the dirty set, so clearing
                // here cannot make it skip the text it still has to draw.
                if (dirtyRect != null) {
                    source.clearRowDirty(row);
                }
            }
        } finally {
            canvas.restore();
        }
    }

    private static boolean shouldSkipBackgroundRow(TerminalRenderSource source, int row,
                                                   int renderStartRow, int renderEndRow,
                                                   Rect dirtyRect, boolean pixelsValid,
                                                   boolean forceDraw) {
        return isRowOutsideRenderRange(row, renderStartRow, renderEndRow)
            || isCleanClippedRow(source, row, dirtyRect, pixelsValid, forceDraw);
    }

    private static boolean isRowOutsideRenderRange(int row, int renderStartRow, int renderEndRow) {
        return row < renderStartRow || row >= renderEndRow;
    }

    private static boolean isCleanClippedRow(TerminalRenderSource source, int row, Rect dirtyRect,
                                             boolean pixelsValid, boolean forceDraw) {
        return dirtyRect != null && pixelsValid && !forceDraw && !source.isRowDirty(row);
    }

    private void resolveSelectionSpan(int row, int selectionY1, int selectionY2, int selectionX1,
                                      int selectionX2, int columns) {
        mSelectionSpan[0] = -1;
        mSelectionSpan[1] = -1;
        if (row < selectionY1 || row > selectionY2) {
            return;
        }
        if (row == selectionY1) {
            mSelectionSpan[0] = selectionX1;
        }
        mSelectionSpan[1] = (row == selectionY2) ? selectionX2 : columns;
    }

    private VisualRunCacheEntry paintRowBackgrounds(Canvas canvas, TerminalRenderSource source,
                                                    TerminalRow lineObject,
                                                    VisualRunCacheEntry cachedRuns, int columns,
                                                    int cursorX, int cursorShape, int selx1,
                                                    int selx2, boolean reverseVideo,
                                                    int[] palette, int rawBgColor,
                                                    float heightOffset, long paletteHash) {
        if (cachedRuns != null && cachedRuns.matches(lineObject, columns, cursorX,
                cursorShape, selx1, selx2, reverseVideo, paletteHash, mTextSizePx,
                mFontWidth, mTypeface, mCellFitted)) {
            // B1/B5: draw the backgrounds straight from the cache entry and expose the
            // same entry to the text pass. No run data is copied.
            drawVisualBackgrounds(canvas, rawBgColor, cachedRuns);
            return cachedRuns;
        }
        if (cachedRuns == null) {
            cachedRuns = new VisualRunCacheEntry();
        }
        cachedRuns.ensureCapacity(columns);
        // B2/B5: renderRow() writes through the builder array. Lend it the entry's
        // interleaved array for the miss, then swap back so the cache owns the run list.
        swapRunDataWithCacheEntry(cachedRuns);
        try {
            renderRow(canvas, source, lineObject, columns, cursorX, selx1, selx2,
                cursorShape, reverseVideo, palette, rawBgColor, heightOffset, false);
        } finally {
            swapRunDataWithCacheEntry(cachedRuns);
        }
        saveVisualRunCache(cachedRuns, lineObject, columns, cursorX, cursorShape, selx1, selx2,
            reverseVideo, paletteHash);
        mVisualRunCache.put(lineObject, cachedRuns);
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
     * Compute the rounded top edge of every visual row once per frame. Backgrounds, minifont
     * spans and the row band all share these integers, so adjacent rows cannot disagree about a
     * shared edge and the per-row path does not repeat {@link Math#round(float)}.
     */
    private void prepareVisualRowBoundaries(int rows, float gridTop, float rowHeight,
                                            float cellWidth) {
        if (mVisualRowBoundaries.length < rows + 1) {
            mVisualRowBoundaries = new int[rows + 1];
        }
        for (int row = 0; row <= rows; row++) {
            mVisualRowBoundaries[row] = Math.round(gridTop + row * rowHeight);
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
     * Paint the current row's filled bands and cursor at whole visual cell boundaries.
     *
     * <p>VTE paints cell backgrounds from integer {@code column * cell_width} and
     * {@code row * cell_height} rectangles. The Android grid has to fill a viewport whose width
     * and height are not multiples of the natural cell pitch, so the equivalent here is one
     * rounded boundary per shared edge, not a rounded rectangle per cell. The pre-pass installs
     * the caller's pre-scale matrix once, so the integer rectangles reach the framebuffer without
     * another fractional transform.</p>
     */
    private void drawVisualBackgrounds(Canvas canvas, int rawBgColor) {
        drawVisualBackgrounds(canvas, rawBgColor, mRunData, mRunCount,
            mRunCursorIndex, mRunCursorCount);
    }

    /** B1/B2: draw a cached row's backgrounds straight from its interleaved run data. */
    private void drawVisualBackgrounds(Canvas canvas, int rawBgColor,
                                       VisualRunCacheEntry entry) {
        drawVisualBackgrounds(canvas, rawBgColor, entry.data, entry.count,
            entry.cursorRunIndex, entry.cursorRunCount);
    }

    private void drawVisualBackgrounds(Canvas canvas, int rawBgColor, int[] runs,
                                       int runCount, int cursorRunIndex, int cursorRunCount) {
        final int top = mVisualPassRowTop;
        final int bottom = mVisualPassRowBottom;
        if (runCount <= 0 || bottom <= top) {
            return;
        }
        drawVisualRunBackgrounds(canvas, runs, runCount, rawBgColor, top, bottom);

        // Cursors are backgrounds too. They must be drawn after every cell background so a
        // neighbouring run cannot paint over the cursor's shared edge. B4: the run builder
        // remembers the cursor run, so this no longer scans every run of every row. If a style
        // boundary split the cursor into several runs, fall back to the scan for that rare row.
        drawVisualCursors(canvas, runs, runCount, top, bottom, cursorRunIndex, cursorRunCount);
    }

    private void drawVisualRunBackgrounds(Canvas canvas, int[] runs, int runCount,
                                          int rawBgColor, int top, int bottom) {
        int i = 0;
        while (i < runCount) {
            final int base = i * RUN_STRIDE;
            final int currentBackColor = runs[base + RUN_BACK_COLOR];
            int endRun = i + 1;
            while (endRun < runCount
                    && runs[endRun * RUN_STRIDE + RUN_BACK_COLOR] == currentBackColor) {
                endRun++;
            }

            // The base fill already covers default-background cells.
            if (currentBackColor != rawBgColor) {
                final int left = visualColumnX(runs[base + RUN_START_COLUMN]);
                final int lastBase = (endRun - 1) * RUN_STRIDE;
                final int right = visualColumnX(runs[lastBase + RUN_START_COLUMN]
                        + runs[lastBase + RUN_WIDTH_COLUMNS]);
                if (right > left) {
                    canvas.drawRect(left, top, right, bottom, bgFillPaint(currentBackColor));
                }
            }
            i = endRun;
        }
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
        for (int i = 0; i < runCount; i++) {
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
        if (cursorStyle == TerminalEmulator.TERMINAL_CURSOR_STYLE_UNDERLINE) {
            cursorTop = bottom - Math.max(1, (bottom - top) / 4);
        } else if (cursorStyle == TerminalEmulator.TERMINAL_CURSOR_STYLE_BAR) {
            cursorRight = left + Math.max(1, (right - left) / 4);
        }
        if (cursorRight > left && bottom > cursorTop) {
            canvas.drawRect(left, cursorTop, cursorRight, bottom, bgFillPaint(cursorColor));
        }
    }

    /** Fill the current visual row band across the view during a partial repaint. */
    private void drawVisualRowBand(Canvas canvas, Paint paint) {
        final int top = mVisualPassRowTop;
        final int bottom = mVisualPassRowBottom;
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
     * Prepare the per-frame row references. The run payload itself lives in each row's cache
     * entry; only the reference arrays and the minifont batch buffers are frame-scoped.
     */
    private void ensureVisualRunCapacity(int rows) {
        if (mVisualRowEntries.length < rows) {
            mVisualRowEntries = new VisualRunCacheEntry[rows];
            mVisualRowLines = new TerminalRow[rows];
        }
        if (mVisualRowBoundaries.length < rows + 1) {
            mVisualRowBoundaries = new int[rows + 1];
        }
        if (mVisualBatchRowStarts == null || mVisualBatchRowStarts.length < rows) {
            mVisualBatchRowStarts = new int[rows];
            mVisualBatchRowCounts = new int[rows];
        }
        mVisualRunRows = rows;
        mVisualBatchGlyphCount = 0;
        Arrays.fill(mVisualRowEntries, 0, rows, null);
        Arrays.fill(mVisualRowLines, 0, rows, null);
        Arrays.fill(mVisualBatchRowCounts, 0, rows, 0);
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
                                    int cursorX, int cursorShape, int selectionX1,
                                    int selectionX2, boolean reverseVideo, long paletteHash) {
        entry.count = mRunCount;
        entry.version = line.getContentVersion();
        entry.hasVectorText = mRunHasVectorText;
        entry.allSingleColumn = mRunAllSingleColumn;
        entry.cursorRunIndex = mRunCursorIndex;
        entry.cursorRunCount = mRunCursorCount;
        entry.columns = columns;
        entry.cursorX = cursorX;
        entry.cursorShape = cursorShape;
        entry.selectionX1 = selectionX1;
        entry.selectionX2 = selectionX2;
        entry.reverseVideo = reverseVideo;
        entry.paletteHash = paletteHash;
        entry.textSizePx = mTextSizePx;
        entry.fontWidth = mFontWidth;
        entry.typeface = mTypeface;
        entry.cellFitted = mCellFitted;
    }

    /** Copy the current row's recorded minifont spans into the frame-level batch buffer. */
    private void recordVisualMinifontBatch(int rowIndex) {
        if (rowIndex < 0 || rowIndex >= mVisualRunRows) {
            return;
        }
        final int count = mVisualGlyphCount;
        mVisualBatchRowCounts[rowIndex] = count;
        if (count <= 0) {
            return;
        }
        final int ints = count * VISUAL_GLYPH_STRIDE;
        ensureVisualBatchGlyphCapacity(ints);
        mVisualBatchRowStarts[rowIndex] = mVisualBatchGlyphCount;
        System.arraycopy(mVisualGlyphs, 0, mVisualBatchGlyphs, mVisualBatchGlyphCount, ints);
        mVisualBatchGlyphCount += ints;
    }

    private void ensureVisualBatchGlyphCapacity(int additional) {
        final int needed = mVisualBatchGlyphCount + additional;
        if (needed <= mVisualBatchGlyphs.length) {
            return;
        }
        int capacity = Math.max(64, mVisualBatchGlyphs.length);
        while (capacity < needed) {
            capacity <<= 1;
        }
        final int[] grown = new int[capacity];
        System.arraycopy(mVisualBatchGlyphs, 0, grown, 0, mVisualBatchGlyphCount);
        mVisualBatchGlyphs = grown;
    }

    /** Replay the collected bottom rows under one visual matrix. */
    private void flushVisualMinifontBatch(Canvas canvas, float visualRowHeight) {
        if (mVisualBatchGlyphCount <= 0) {
            return;
        }
        canvas.setMatrix(mVisualCanvasMatrix);
        try {
            for (int rowIndex = 0; rowIndex < mVisualRunRows; rowIndex++) {
                final int count = mVisualBatchRowCounts[rowIndex];
                if (count <= 0) {
                    continue;
                }
                drawVisualMinifontRow(canvas, mVisualBatchGlyphs,
                    mVisualBatchRowStarts[rowIndex], count, visualRowHeight,
                    mVisualRowBoundaries[rowIndex], mVisualRowBoundaries[rowIndex + 1],
                    true);
            }
        } finally {
            canvas.setMatrix(mNaturalCanvasMatrix);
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
    private void drawStoredMinifontRun(char[] text, int[] runs, int base, int charCount,
                                       int effect) {
        if (charCount <= 0) {
            return;
        }
        // The visual minifont pass only records spans; it does not use the text paint, cursor or
        // background branches of drawRunText(). Apply DIM first: the minifont masks are tinted
        // with the final ink colour.
        int foreColor = runs[base + RUN_FORE_COLOR];
        if ((effect & TextStyle.CHARACTER_ATTRIBUTE_DIM) != 0) {
            foreColor = dimForeColor(foreColor);
        }
        recordMinifontRun(text, runs[base + RUN_START_COLUMN], runs[base + RUN_START_CHAR],
            charCount, foreColor,
            (effect & TextStyle.CHARACTER_ATTRIBUTE_UNDERLINE) != 0,
            (effect & TextStyle.CHARACTER_ATTRIBUTE_STRIKETHROUGH) != 0);
    }

    private void drawStoredVisualRunsDirect(Canvas canvas, char[] text,
                                            VisualRunCacheEntry entry) {
        final int count = entry.count;
        final int[] runs = entry.data;
        final boolean allSingleColumn = entry.allSingleColumn;
        int i = 0;
        while (i < count) {
            final int base = i * RUN_STRIDE;
            final int charCount = runs[base + RUN_CHAR_COUNT];
            final int effect = runs[base + RUN_EFFECT];
            if ((effect & TextStyle.CHARACTER_ATTRIBUTE_INVISIBLE) != 0) {
                i++;
                continue;
            }
            if (runs[base + RUN_MINIFONT] != 0) {
                drawStoredMinifontRun(text, runs, base, charCount, effect);
                i++;
                continue;
            }

            int end = i + 1;
            int endChar = runs[base + RUN_START_CHAR] + charCount;
            int endColumn = runs[base + RUN_START_COLUMN] + runs[base + RUN_WIDTH_COLUMNS];
            final boolean mergeable = runs[base + RUN_BLOCK_FILL] == 0
                && runs[base + RUN_EMOJI_CLUSTER] == 0
                && runs[base + RUN_FONT_WIDTH_MISMATCH] == 0;
            boolean mergedAsciiOnly = runs[base + RUN_ASCII_ONLY] != 0;
            if (mergeable) {
                while (end < count && canMergeVisualText(entry, i, end, endChar, endColumn)) {
                    final int endBase = end * RUN_STRIDE;
                    endChar = runs[endBase + RUN_START_CHAR] + runs[endBase + RUN_CHAR_COUNT];
                    endColumn = runs[endBase + RUN_START_COLUMN]
                        + runs[endBase + RUN_WIDTH_COLUMNS];
                    mergedAsciiOnly &= runs[endBase + RUN_ASCII_ONLY] != 0;
                    end++;
                }
            }

            final int startColumn = runs[base + RUN_START_COLUMN];
            final int startChar = runs[base + RUN_START_CHAR];
            final int textCharCount = endChar - startChar;
            drawVisualTextRun(canvas, text, startColumn, endColumn - startColumn,
                startChar, textCharCount, effect, runs[base + RUN_FORE_COLOR],
                runs[base + RUN_FONT_WIDTH_MISMATCH] != 0,
                runs[base + RUN_EMOJI_CLUSTER] != 0,
                mergedAsciiOnly, allSingleColumn);
            i = end;
        }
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
        final boolean jointMatches = runs[nextBase + RUN_START_CHAR] == endChar
            && runs[nextBase + RUN_START_COLUMN] == endColumn
            && runs[nextBase + RUN_CHAR_COUNT] > 0
            && runs[nextBase + RUN_WIDTH_COLUMNS] > 0;
        final boolean effectMatches = runs[nextBase + RUN_EFFECT] == runs[firstBase + RUN_EFFECT]
            && (runs[nextBase + RUN_EFFECT] & TextStyle.CHARACTER_ATTRIBUTE_INVISIBLE) == 0;
        final boolean colorsMatch = runs[nextBase + RUN_FORE_COLOR] == runs[firstBase + RUN_FORE_COLOR]
            && runs[nextBase + RUN_CURSOR_COLOR] == runs[firstBase + RUN_CURSOR_COLOR];
        return jointMatches && effectMatches && colorsMatch
            && isPlainVisualRun(runs, firstBase) && isPlainVisualRun(runs, nextBase);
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
        if (mVisualMinifontActive) {
            mVisualMinifontDrawState.end();
        }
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
        return colorsMatch(ab, bb) && styleMatches(ab, bb) && plainCells(ab, bb)
            && mRunData[ab + RUN_EFFECT] == mRunData[bb + RUN_EFFECT];
    }

    private boolean colorsMatch(int ab, int bb) {
        return mRunData[ab + RUN_FORE_COLOR] == mRunData[bb + RUN_FORE_COLOR]
            && mRunData[ab + RUN_BACK_COLOR] == mRunData[bb + RUN_BACK_COLOR]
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
                        long style, int effect, boolean insideCursor, int cursorStyle, boolean reverseVideo, boolean insideSelection,
                        boolean fontWidthMismatch, boolean blockFill, boolean emojiCluster,
                        boolean asciiOnly, boolean minifont, int minifontUniform) {
        final int cursorColor = insideCursor ? source.getPalette()[TextStyle.COLOR_INDEX_CURSOR] : 0;
        final boolean invertCursorTextColor = insideCursor && cursorStyle == TerminalEmulator.TERMINAL_CURSOR_STYLE_BLOCK;
        final boolean reverse = reverseVideo || invertCursorTextColor || insideSelection;
        final int base = mRunCount * RUN_STRIDE;
        writeRunGeometry(base, startColumn, runWidthColumns, runTextColumns, startCharIndex,
            runWidthChars, measuredWidth);
        writeRunStyle(base, style, effect, cursorStyle, cursorColor, reverse);
        writeRunFlags(base, fontWidthMismatch, emojiCluster, blockFill, asciiOnly, minifont,
            minifontUniform);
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
                               boolean blockFill, boolean asciiOnly, boolean minifont,
                               int minifontUniform) {
        mRunData[base + RUN_FONT_WIDTH_MISMATCH] = fontWidthMismatch ? 1 : 0;
        mRunData[base + RUN_EMOJI_CLUSTER] = emojiCluster ? 1 : 0;
        mRunData[base + RUN_BLOCK_FILL] = blockFill ? 1 : 0;
        mRunData[base + RUN_ASCII_ONLY] = asciiOnly ? 1 : 0;
        mRunData[base + RUN_MINIFONT] = minifont ? 1 : 0;
        mRunData[base + RUN_MINIFONT_UNIFORM] = minifontUniform;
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
            mBgPaint.setColor(color);
            return mBgPaint;
        }
        mBgSrcPaint.setColor(withBackgroundAlpha(color));
        return mBgSrcPaint;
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
        final boolean reverseVideoHere = reverseVideo ^ (effect & (TextStyle.CHARACTER_ATTRIBUTE_INVERSE)) != 0;
        if (reverseVideoHere) {
            int tmp = foreColor;
            foreColor = backColor;
            backColor = tmp;
        }
        out[0] = foreColor;
        out[1] = backColor;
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
                             boolean fontWidthMismatch, int baseBgColor, boolean blockFill,
                             boolean emojiCluster, boolean asciiOnly, boolean minifont,
                             int minifontUniform) {
        // The stretched-grid background pre-pass already painted every cell background and the
        // cursor. A run with no glyphs (trimmed tail) or invisible text therefore has nothing left
        // to do; leave before decoding the effect bits and computing the run's cell rectangle.
        if (mVisualGrid && isInvisibleRun(runWidthChars, effect)) {
            return;
        }
        // foreColor/backColor are pre-resolved ARGB colors (palette lookup + reverse-video swap done
        // once per run in render()); only the effect bits and the dim adjustment are handled here.
        final boolean underline = (effect & TextStyle.CHARACTER_ATTRIBUTE_UNDERLINE) != 0;
        final boolean strikeThrough = (effect & TextStyle.CHARACTER_ATTRIBUTE_STRIKETHROUGH) != 0;
        final boolean dim = (effect & TextStyle.CHARACTER_ATTRIBUTE_DIM) != 0;

        final float left = startColumn * mFontWidth;
        final float right = left + runWidthColumns * mFontWidth;

        if (mDrawRowBackgrounds) {
            drawMismatchBackground(canvas, fontWidthMismatch, backColor, baseBgColor,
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
            final int minifontColor = dim ? dimForeColor(foreColor) : foreColor;
            if (mVisualGrid) {
                // The visual pass must happen outside the natural-coordinate text pass,
                // where it has the row's absolute view position. Record the cells here and
                // paint them after the row's background/text pass.
                recordMinifontRun(text, startColumn, startCharIndex, runWidthChars,
                    minifontColor, underline, strikeThrough);
            } else {
                drawMinifontRun(canvas, text, y, startColumn, runWidthColumns,
                    startCharIndex, runWidthChars, minifontColor, blockFill,
                    underline, strikeThrough, minifontUniform);
            }
            return;
        }

        drawVectorText(canvas, text, y, left, runWidthColumns, runTextColumns,
            startCharIndex, runWidthChars, mes, effect, foreColor, fontWidthMismatch,
            blockFill, emojiCluster, asciiOnly);
    }

    private static boolean isInvisibleRun(int runWidthChars, int effect) {
        return runWidthChars <= 0
            || (effect & TextStyle.CHARACTER_ATTRIBUTE_INVISIBLE) != 0;
    }

    /**
     * Background for mismatch runs only; non-mismatch backgrounds are batched in pass A.
     * {@code baseBgColor} is the effective base fill colour (palette entry of the default
     * background, or the default foreground under reverse video) — a swapped cell carrying it is
     * the default background and needs no fill here. Painted colours get the same alpha as the
     * base fill so all backgrounds share the configured transparency.
     *
     * <p>The fill must go through mBgPaint in SRC mode, exactly like pass A — NOT through the text
     * paint: it has no xfermode by default, so a translucent cell colour laid down in SRC_OVER
     * over the translucent base fill composes to 2A-A^2 (0x80 over 0x80 = 0xC0) and picks up a
     * (1-A)/(2-A) share of the base colour. In stretched-grid mode these fills were already
     * painted by drawVisualBackgrounds() at shared whole-pixel cell edges.
     */
    private void drawMismatchBackground(Canvas canvas, boolean fontWidthMismatch, int backColor,
                                        int baseBgColor, float left, float right, float y) {
        if (mVisualGrid || !fontWidthMismatch || backColor == baseBgColor) {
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
        float cursorHeight = mRenderLineSpacingAndAscent - mRenderAscent;
        float cursorRight = right;
        if (cursorStyle == TerminalEmulator.TERMINAL_CURSOR_STYLE_UNDERLINE) {
            cursorHeight /= 4.;
        } else if (cursorStyle == TerminalEmulator.TERMINAL_CURSOR_STYLE_BAR) {
            cursorRight -= ((right - left) * 3) / 4.;
        }
        canvas.drawRect(left, y - cursorHeight, cursorRight, y, bgFillPaint(cursor));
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
                                int foreColor, boolean fontWidthMismatch, boolean blockFill,
                                boolean emojiCluster, boolean asciiOnly) {
        if (runWidthChars <= 0) {
            return;
        }

        final Paint textPaint = vectorTextPaintForEffect(effect, foreColor);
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
        final boolean blockTranslucent = isBlockTranslucent(blockFill);        if (blockTranslucent) {
            textPaint.setXfermode(SRC_ATOP_XFERMODE);
        }
        drawShapedRun(canvas, text, startCharIndex, runWidthChars, textX, textY,
            textPaint, asciiOnly);
        if (blockTranslucent) {
            textPaint.setXfermode(null);
        }
        if (fitMatrix) {
            canvas.restore();
        }
    }

    private boolean isBlockTranslucent(boolean blockFill) {
        return blockFill && mBackgroundAlpha > 0 && mBackgroundAlpha < 255;
    }

    private Paint vectorTextPaintForEffect(int effect, int foreColor) {
        final boolean bold = (effect & (TextStyle.CHARACTER_ATTRIBUTE_BOLD
                | TextStyle.CHARACTER_ATTRIBUTE_BLINK)) != 0;
        final boolean underline = (effect & TextStyle.CHARACTER_ATTRIBUTE_UNDERLINE) != 0;
        final boolean italic = (effect & TextStyle.CHARACTER_ATTRIBUTE_ITALIC) != 0;
        final boolean strikeThrough = (effect & TextStyle.CHARACTER_ATTRIBUTE_STRIKETHROUGH) != 0;
        final boolean dim = (effect & TextStyle.CHARACTER_ATTRIBUTE_DIM) != 0;
        final int color = dim ? dimForeColor(foreColor) : foreColor;
        return vectorTextPaint(bold, underline, italic, strikeThrough, color);
    }

    /**
     * B4/P2b: return a fully configured vector-text paint. Cache hits avoid all native Paint
     * setters; misses clone the measuring paint once and apply the complete style. The cache is
     * bounded and access-ordered, so a pathological truecolor frame cannot grow it without limit.
     */
    private Paint vectorTextPaint(boolean bold, boolean underline, boolean italic,
                                  boolean strikeThrough, int foreColor) {
        final long key = vectorPaintKey(foreColor, bold, underline, italic, strikeThrough);
        Paint paint = mVectorPaintCache.get(key);
        if (paint == null) {
            paint = new Paint(mTextPaint);
            paint.setColor(foreColor);
            paint.setFakeBoldText(bold);
            paint.setUnderlineText(underline);
            paint.setTextSkewX(italic ? -0.35f : 0.f);
            paint.setStrikeThruText(strikeThrough);
            mVectorPaintCache.put(key, paint);
        }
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
     * Draw one visible vector run in the stretched-grid text pass.
     *
     * <p>Ordinary rows use one shaped draw with letter spacing: the glyph outlines stay natural
     * and only the distance between their cell origins grows. A row with a wide, emoji,
     * combining or fallback cluster goes through the cluster walk, which still batches adjacent
     * one-character clusters with the same advance. Underline and strike-through are painted as
     * rectangles over the full run span, so added letter spacing cannot leave gaps between
     * cells.</p>
     */
    private void drawVisualTextRun(Canvas canvas, char[] text, int startColumn,
                                   int runWidthColumns, int startCharIndex, int runWidthChars,
                                   int effect, int foreColor, boolean fontWidthMismatch,
                                   boolean emojiCluster, boolean asciiOnly,
                                   boolean allSingleColumn) {
        if (runWidthChars > 0) {
            if (allSingleColumn) {
                drawVisualTextUniform(canvas, text, startColumn, startCharIndex, runWidthChars,
                    1, mFontWidth, effect, foreColor, asciiOnly);
            } else {
                drawVisualTextSlow(canvas, text, startColumn, startCharIndex, runWidthChars,
                    effect, foreColor, fontWidthMismatch, emojiCluster);
            }
        }
        drawVisualTextDecorations(canvas, startColumn, runWidthColumns, effect, foreColor);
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
        final Paint paint = visualTextPaint(effect, foreColor);
        // Synthetic italic (and fake bold) changes the hinted advance: at the preview's fitted
        // 16 px the italic paint advances 9.65 px while the neutral monospace cell is 10 px.
        // Feeding the neutral advance back into letter spacing leaves that 0.35 px deficit in
        // every glyph, so a 39-cell italic line visibly shrinks to the left. Measure the exact
        // run this paint will draw instead of assuming the neutral cell width. The check keeps
        // ordinary upright runs on the pre-measured fast path.
        final float styledAdvance = (paint.getTextSkewX() != 0f || paint.isFakeBoldText())
            ? measureVisualRunAdvance(paint, text, startCharIndex, charCount, asciiOnly)
            : naturalAdvance;
        final float cellSpan = spanColumns * mVisualTextCellWidth;
        setPaintLetterSpacing(paint,
            visualLetterSpacing(cellSpan, styledAdvance, mTextSizePx));
        final float extra = cellSpan - styledAdvance;
        // Skia applies half of the letter gap on each side of a shaped drawTextRun() glyph,
        // while drawText() advances from the passed origin. The device probe in
        // VisualLetterSpacingProbeTest pins this difference. Compensate only on the drawText()
        // path; adding the half-gap to a shaped run would shift every glyph right by extra/2.
        final float x = visualTextColumnX(startColumn)
            + (usesDrawText(asciiOnly) ? extra * 0.5f : 0f);
        drawShapedRun(canvas, text, startCharIndex, charCount, x, mVisualTextBaseline,
            paint, asciiOnly);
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
    private void drawVisualTextSlow(Canvas canvas, char[] text, int startColumn,
                                    int startCharIndex, int charCount, int effect,
                                    int foreColor, boolean fontWidthMismatch,
                                    boolean emojiCluster) {
        final int end = startCharIndex + charCount;
        final VisualRun run = new VisualRun(startColumn, startCharIndex);

        while (run.index < end) {
            advanceVisualRun(canvas, text, end, run, effect, foreColor, fontWidthMismatch,
                emojiCluster);
        }
        flushVisualSegment(canvas, text, run, effect, foreColor);
    }

    /** Consume one cluster, extending the pending uniform run or drawing the special cluster. */
    private void advanceVisualRun(Canvas canvas, char[] text, int end, VisualRun run, int effect,
                                  int foreColor, boolean fontWidthMismatch, boolean emojiCluster) {
        final int clusterEnd = clusterEndAt(text, run.index, end);
        final int clusterWidth = EmojiWidth.clusterWidthAtEnd(text, run.index, clusterEnd);
        final boolean atomic = clusterEnd - run.index == 1;
        final boolean special = fontWidthMismatch || emojiCluster || clusterWidth != 1 || !atomic;

        if (!special) {
            appendVisualSegment(text, run, clusterEnd);
            return;
        }

        flushVisualSegment(canvas, text, run, effect, foreColor);

        if (drawAtomicGroupIfPossible(canvas, text, end, run, clusterWidth, effect, foreColor)) {
            return;
        }
        drawVisualClusterAt(canvas, text, clusterEnd, run, clusterWidth, effect, foreColor);
    }

    private static int clusterEndAt(char[] text, int index, int end) {
        final int clusterEnd = EmojiWidth.clusterEnd(text, index, end);
        return clusterEnd <= index ? index + 1 : clusterEnd;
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
                                    int foreColor) {
        if (run.segmentStart < 0) {
            return;
        }
        drawVisualTextUniform(canvas, text, run.segmentColumn, run.segmentStart, run.segmentChars,
            1, mFontWidth, effect, foreColor, run.segmentAscii);
        run.segmentStart = -1;
    }

    /**
     * Batches a run of atomic one-character clusters with the same width and natural advance
     * into one draw, so runs of wide CJK, fallback glyphs and BMP emoji do not pay one canvas
     * draw per character.
     */
    private boolean drawAtomicGroupIfPossible(Canvas canvas, char[] text, int end, VisualRun run,
                                              int clusterWidth, int effect, int foreColor) {
        if (clusterWidth <= 0) {
            return false;
        }
        final float advance = measureCodePoint(text[run.index], text, run.index, 1);
        if (advance <= 0f) {
            return false;
        }
        final int groupEnd = scanAtomicGroupEnd(text, run.index, end, clusterWidth, advance);
        drawVisualTextUniform(canvas, text, run.column, run.index, groupEnd - run.index,
            clusterWidth, advance, effect, foreColor,
            segmentAsciiOf(text, run.index, groupEnd));
        run.column += (groupEnd - run.index) * clusterWidth;
        run.index = groupEnd;
        return true;
    }

    /** End index of the following single-character clusters matching this width and advance. */
    private int scanAtomicGroupEnd(char[] text, int start, int end, int clusterWidth,
                                   float advance) {
        int groupEnd = start + 1;
        while (groupEnd < end) {
            final int nextEnd = clusterEndAt(text, groupEnd, end);
            if (nextEnd - groupEnd != 1) {
                break;
            }
            final int nextWidth = EmojiWidth.clusterWidthAtEnd(text, groupEnd, nextEnd);
            if (nextWidth != clusterWidth) {
                break;
            }
            final float nextAdvance = measureCodePoint(text[groupEnd], text, groupEnd, 1);
            if (nextAdvance <= 0f
                    || Math.abs(nextAdvance - advance) > mFontWidthTolerance) {
                break;
            }
            groupEnd = nextEnd;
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
                                     int clusterWidth, int effect, int foreColor) {
        final int spanColumns = clusterWidth > 0 ? clusterWidth : 1;
        drawVisualTextCluster(canvas, text, run.index, clusterEnd, run.column, spanColumns,
            effect, foreColor);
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

        private VisualRun(int column, int index) {
            this.column = column;
            this.index = index;
        }
    }

    /**
     * Draw one non-atomic or zero-advance cluster with its natural outlines. The cluster is
     * centred in its cell span and never scaled; a preview whose span is too small fits the font
     * size before this pass.
     */
    private void drawVisualTextCluster(Canvas canvas, char[] text, int startChar, int endChar,
                                       int column, int spanColumns, int effect, int foreColor) {
        final int chars = endChar - startChar;
        final Paint paint = visualTextPaint(effect, foreColor);
        // Centre the exact styled run: synthetic italic and fake bold change the hinted advance
        // just as they do for ordinary runs, so a neutral measurement would shift the cluster.
        final float naturalWidth = measureRunWidth(paint, text, startChar, chars, false);
        final float span = spanColumns * mVisualTextCellWidth;
        final float x = visualTextColumnX(column) + (span - naturalWidth) * 0.5f;
        drawShapedRun(canvas, text, startChar, chars, x, mVisualTextBaseline, paint, false);
    }

    private void drawVisualTextDecorations(Canvas canvas, int startColumn,
                                           int runWidthColumns, int effect, int foreColor) {
        if (runWidthColumns <= 0) {
            return;
        }
        final boolean underline = (effect & TextStyle.CHARACTER_ATTRIBUTE_UNDERLINE) != 0;
        final boolean strikeThrough = (effect & TextStyle.CHARACTER_ATTRIBUTE_STRIKETHROUGH) != 0;
        if (!underline && !strikeThrough) {
            return;
        }
        final int color = (effect & TextStyle.CHARACTER_ATTRIBUTE_DIM) != 0
            ? dimForeColor(foreColor) : foreColor;
        drawTextDecorations(canvas, visualTextColumnX(startColumn),
            visualTextColumnX(startColumn + runWidthColumns), mVisualTextBaseline,
            color, underline, strikeThrough);
    }

    private Paint visualTextPaint(int effect, int foreColor) {
        final boolean bold = (effect & (TextStyle.CHARACTER_ATTRIBUTE_BOLD
            | TextStyle.CHARACTER_ATTRIBUTE_BLINK)) != 0;
        final boolean italic = (effect & TextStyle.CHARACTER_ATTRIBUTE_ITALIC) != 0;
        final boolean dim = (effect & TextStyle.CHARACTER_ATTRIBUTE_DIM) != 0;
        return vectorTextPaint(bold, false, italic, false,
            dim ? dimForeColor(foreColor) : foreColor);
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
        if (count <= 0) {
            return;
        }
        if (usesDrawText(asciiOnly)) {
            canvas.drawText(text, start, count, x, y, paint);
        } else {
            canvas.drawTextRun(text, start, count, start, count, x, y, false, paint);
        }
    }

    private float visualTextColumnX(int column) {
        return mVisualTextGridLeft + column * mVisualTextCellWidth;
    }

    private static void setPaintLetterSpacing(Paint paint, float spacing) {
        if (paint.getLetterSpacing() != spacing) {
            paint.setLetterSpacing(spacing);
        }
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
    private void drawMinifontRun(Canvas canvas, char[] text, float y, int startColumn,
                                 int runWidthColumns, int startChar, int charCount,
                                 int color, boolean blockFill,
                                 boolean underline, boolean strikeThrough,
                                 int minifontUniform) {
        final int top = MinifontGeometry.cellTop(y, mRenderLineSpacing);
        final int bottom = MinifontGeometry.cellBottom(y);
        final boolean translucent = mBackgroundAlpha > 0 && mBackgroundAlpha < 255;
        final int end = startChar + charCount;
        final int left = MinifontGeometry.cellLeft(startColumn, mFontWidth);
        final int right = MinifontGeometry.cellRight(startColumn, runWidthColumns, mFontWidth);
        // Every local graphic is BMP and one cell wide; the run builder already rejected clusters
        // with continuations, so the direct char read is exact and avoids two code-point helper
        // calls per glyph.
        final int firstCodePoint = text[startChar];

        if (isUniformShadeRun(blockFill, firstCodePoint, runWidthColumns, minifontUniform)) {
            Minifont.drawShadeRun(canvas, firstCodePoint, left, top, right, bottom,
                color, translucent);
        } else if (isUniformFullBlockRun(blockFill, firstCodePoint, runWidthColumns, minifontUniform)) {
            // A run that does not start with a full block cannot be entirely full blocks.
            Minifont.drawFullBlock(canvas, left, top, right, bottom, color, translucent);
        } else {
            // A minifont run is built only from code points accepted by Minifont.handles() and
            // rejected when a cluster has a continuation, so every code point here occupies one
            // cell. Re-checking that per glyph would duplicate the run builder's work and could
            // turn a stray zero-width continuation into a full cell that shifts the rest of the
            // run. Configure the tint once for the whole run: the static Minifont.draw() path does
            // the same work per call.
            final int fontWidthPx = mNaturalFontWidthPx;
            final Minifont.DrawState drawState = Minifont.acquireDrawState();
            drawState.begin(color, blockFill && translucent);
            int column = startColumn;
            int cellLeft = left;
            for (int index = startChar; index < end; index++) {
                final int cellRight = MinifontGeometry.cellLeft(++column, mFontWidth);
                drawState.drawGlyph(canvas, text[index], cellLeft, top, cellRight, bottom,
                    fontWidthPx);
                cellLeft = cellRight;
            }
            drawState.end();
        }

        if (underline || strikeThrough) {
            drawMinifontDecorations(canvas, left, right, y, color, underline, strikeThrough);
        }
    }

    private void drawMinifontDecorations(Canvas canvas, int left, int right,
                                         float y, int color,
                                         boolean underline, boolean strikeThrough) {
        drawTextDecorations(canvas, left, right, y - mRenderLineSpacingAndAscent,
            color, underline, strikeThrough);
    }

    /**
     * Shared decoration geometry for natural text, visual text and minifonts. All three use the
     * same line height and stroke thickness; only the baseline differs.
     */
    private void drawTextDecorations(Canvas canvas, float left, float right, float baseline,
                                     int color, boolean underline, boolean strikeThrough) {
        if (!underline && !strikeThrough) {
            return;
        }
        final float cellHeight = mRenderLineSpacing;
        final float thickness = Math.max(1f, mTextSizePx / 16f);
        final float underlineY = baseline + Math.max(thickness, cellHeight * 0.125f);
        final float strikeY = baseline - cellHeight * 0.2f;
        drawMinifontDecorationRects(canvas, left, right, underlineY, strikeY,
            thickness, color, underline, strikeThrough);
    }

    /**
     * Shared rectangle pass for text and minifont decorations. Text decoration edges follow the
     * exact cell pitch, like the text origins themselves; rounding them would reintroduce a
     * visible step.
     */
    private void drawMinifontDecorationRects(Canvas canvas, float left, float right,
                                             float underlineY, float strikeY, float thickness,
                                             int color, boolean underline,
                                             boolean strikeThrough) {
        if (!underline && !strikeThrough) {
            return;
        }
        // Paint's default style is FILL; setting it here was a redundant native call per run.
        if (!mMinifontDecoColorSet || mMinifontDecoColor != color) {
            mMinifontDecoPaint.setColor(color);
            mMinifontDecoColor = color;
            mMinifontDecoColorSet = true;
        }
        if (underline) {
            canvas.drawRect(left, underlineY, right, underlineY + thickness,
                mMinifontDecoPaint);
        }
        if (strikeThrough) {
            canvas.drawRect(left, strikeY, right, strikeY + thickness,
                mMinifontDecoPaint);
        }
    }

    /** Record one minifont run for the visual pass that runs after the row's scaled content. */
    private void recordMinifontRun(char[] text, int startColumn, int startChar, int charCount,
                                   int color, boolean underline, boolean strikeThrough) {
        if (charCount <= 0) {
            return;
        }
        final int end = startChar + charCount;
        final int flags = (underline ? VISUAL_GLYPH_UNDERLINE : 0)
            | (strikeThrough ? VISUAL_GLYPH_STRIKE : 0);
        // Reserve the whole run once. Only a run already classified as minifont reaches this
        // method: every glyph is BMP and occupies one cell, so no per-glyph growth check,
        // code-point decoding or Minifont.handles() re-check is needed.
        ensureVisualGlyphCapacity(charCount);
        int column = startColumn;
        int visualIndex = mVisualGlyphCount * VISUAL_GLYPH_STRIDE;
        int index = startChar;
        while (index < end) {
            final int codePoint = text[index];
            int count = 1;
            index++;
            while (index < end && text[index] == codePoint) {
                count++;
                index++;
            }
            mVisualGlyphs[visualIndex] = column;
            mVisualGlyphs[visualIndex + 1] = codePoint;
            mVisualGlyphs[visualIndex + 2] = color;
            mVisualGlyphs[visualIndex + 3] = flags;
            mVisualGlyphs[visualIndex + 4] = count;
            visualIndex += VISUAL_GLYPH_STRIDE;
            column += count;
            mVisualGlyphCount++;
        }
    }

    private void ensureVisualGlyphCapacity(int additional) {
        final int needed = (mVisualGlyphCount + additional) * VISUAL_GLYPH_STRIDE;
        if (needed <= mVisualGlyphs.length) {
            return;
        }
        int capacity = Math.max(64, mVisualGlyphs.length);
        while (capacity < needed) {
            capacity <<= 1;
        }
        final int[] grown = new int[capacity];
        System.arraycopy(mVisualGlyphs, 0, grown, 0,
            mVisualGlyphCount * VISUAL_GLYPH_STRIDE);
        mVisualGlyphs = grown;
    }

    /**
     * Paint one row's recorded local graphics at the view's visual cell boundaries.
     *
     * <p>The normal text pass runs under the canvas scale, which is right for vector glyphs but
     * wrong for the integer masks produced by {@link Minifont}: scaling an alpha mask resamples
     * its edges and brings back the hairline seams the masks exist to remove. This pass runs
     * after the row's scaled background/text content, in view coordinates, with one rounded
     * boundary per shared cell edge so neighbouring cells still meet exactly. It uses the spans
     * recorded by {@link #recordMinifontRun}, so it never rescans the terminal row.</p>
     */
    private void drawVisualMinifontRow(Canvas canvas, int[] glyphs, int glyphCount,
                                       float visualRowHeight, int top, int bottom) {
        drawVisualMinifontRow(canvas, glyphs, 0, glyphCount, visualRowHeight, top, bottom,
            false);
    }

    private void drawVisualMinifontRow(Canvas canvas, int[] glyphs, int glyphOffset, int glyphCount,
                                       float visualRowHeight, int top, int bottom,
                                       boolean matrixInstalled) {
        if (!mVisualGrid || glyphCount <= 0 || !mVisualMinifontMetricsValid) {
            return;
        }
        if (bottom <= top) {
            return;
        }

        // Line thickness follows the visual cell width, not the natural advance: otherwise a
        // horizontally stretched grid would keep hairline-thin box borders while the cells grow.
        // It is cached with the column boundaries, so a frame with unchanged width does not
        // repeat the rounding for every row.
        final int fontWidthPx = mVisualLineWidthPx;
        final boolean translucent = mBackgroundAlpha > 0 && mBackgroundAlpha < 255;
        // The integer masks must not be resampled by the stretched-grid scale. Draw in the
        // caller's coordinate space, which is the space the rounded visual cell bounds above use.
        // The frame-batched path has already installed that matrix once for all its rows. M2:
        // switching back with setMatrix() is one native call instead of save/restore.
        if (!matrixInstalled) {
            canvas.setMatrix(mVisualCanvasMatrix);
        }
        final Minifont.DrawState drawState = mVisualMinifontDrawState;
        int activeColor = mVisualMinifontColor;
        boolean activeAtop = mVisualMinifontAtop;
        boolean active = mVisualMinifontActive;
        boolean hasDecoration = false;
        // M6: the frame-wide boundary table is guaranteed to cover 0..columns for a visual
        // frame. Keep it in locals so the per-cell path does not repeat a field load and a
        // bounds-checking helper call for every edge.
        final int[] boundaries = mVisualColumnBoundaries;
        final int boundaryCount = mVisualBoundaryCount;
        // Consecutive records are contiguous cells; reusing the previous rounded right edge as
        // the next left edge keeps the shared edge exact and saves a boundary-cache lookup.
        int previousColumn = -2;
        int previousRight = 0;
        try {
            int i = 0;
            while (i < glyphCount) {
                final int base = glyphOffset + i * VISUAL_GLYPH_STRIDE;
                final int column = glyphs[base];
                final int codePoint = glyphs[base + 1];
                final int color = glyphs[base + 2];
                final int flags = glyphs[base + 3];
                final int count = glyphs[base + 4];
                if (count <= 0) {
                    i++;
                    continue;
                }
                hasDecoration |= (flags & (VISUAL_GLYPH_UNDERLINE | VISUAL_GLYPH_STRIKE)) != 0;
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

                final boolean blockFill = codePoint >= 0x2580 && codePoint <= 0x259F;
                final boolean atop = blockFill && translucent;
                if (blockFill && (codePoint == 0x2588 || MinifontGeometry.isShade(codePoint))) {
                    // Full blocks and shades are solid rectangles. Merge adjacent spans with the
                    // same glyph/color into one rect, exactly like the natural minifont run fast
                    // path, instead of paying a draw and a paint update per cell. Underline and
                    // strike-through are batched separately, so they must not split this group.
                    int last = i;
                    int groupEndColumn = lastColumn;
                    while (last + 1 < glyphCount) {
                        final int nextBase = glyphOffset + (last + 1) * VISUAL_GLYPH_STRIDE;
                        final int nextColumn = glyphs[nextBase];
                        final int nextCount = glyphs[nextBase + 4];
                        if (nextCount <= 0 || nextColumn != groupEndColumn + 1
                                || glyphs[nextBase + 1] != codePoint
                                || glyphs[nextBase + 2] != color) {
                            break;
                        }
                        hasDecoration |= (glyphs[nextBase + 3]
                            & (VISUAL_GLYPH_UNDERLINE | VISUAL_GLYPH_STRIKE)) != 0;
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

                if (!active || color != activeColor || atop != activeAtop) {
                    drawState.begin(color, atop);
                    activeColor = color;
                    activeAtop = atop;
                    active = true;
                    mVisualMinifontColor = color;
                    mVisualMinifontAtop = atop;
                    mVisualMinifontActive = true;
                }

                // M3: a repeated glyph over equally-wide cells can be painted as one tiled
                // rectangle. The shader setup only pays off for a span longer than a few cells;
                // unequal rounded widths keep the exact per-cell path. Braille is text: it never
                // tiles, because its box is natural-sized and centred rather than cell-sized.
                final boolean braille = MinifontGeometry.isBraille(codePoint);
                boolean tiled = false;
                if (!braille && count >= MIN_TILED_MINIFONT_GLYPHS) {
                    final int firstBoundary = column + 1 < boundaryCount
                        ? boundaries[column + 1] : visualColumnX(column + 1);
                    final int cellWidth = firstBoundary - left;
                    boolean uniform = cellWidth > 0;
                    int boundary = firstBoundary;
                    for (int cell = 1; cell < count && uniform; cell++) {
                        final int nextBoundary = column + cell + 1 < boundaryCount
                            ? boundaries[column + cell + 1] : visualColumnX(column + cell + 1);
                        if (nextBoundary - boundary != cellWidth) {
                            uniform = false;
                        }
                        boundary = nextBoundary;
                    }
                    if (uniform) {
                        tiled = drawState.drawTiledGlyph(canvas, codePoint, left, top, right,
                            bottom, cellWidth, fontWidthPx, color, atop);
                    }
                }
                if (!tiled) {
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
                            drawState.drawGlyph(canvas, codePoint, cellLeft, top, cellRight,
                                bottom, fontWidthPx);
                        }
                        cellLeft = cellRight;
                    }
                }
                i++;
            }
            if (hasDecoration) {
                // Decorations are independent of the glyph shape. Merge every contiguous run
                // with the same colour/effects into one line, including mixed box/shade cells,
                // instead of setting the decoration paint once per cell.
                final float rowScaleY = visualRowHeight / mRenderLineSpacing;
                final float baseline = top - mRenderAscent * rowScaleY;
                final float thickness = Math.max(1f, (mTextSizePx / 16f) * rowScaleY);
                final float underlineY = baseline
                    + Math.max(thickness, visualRowHeight * 0.125f);
                final float strikeY = baseline - visualRowHeight * 0.2f;
                drawVisualMinifontDecorations(canvas, glyphs, glyphOffset, glyphCount,
                    underlineY, strikeY, thickness);
            }
        } finally {
            if (!matrixInstalled) {
                canvas.setMatrix(mNaturalCanvasMatrix);
            }
        }
    }

    private static boolean isSameDecorationRun(int runStartColumn, int flags, int runFlags,
                                               int color, int runColor, int column,
                                               int runEndColumn) {
        return runStartColumn >= 0 && flags == runFlags && color == runColor
                && column == runEndColumn + 1;
    }

    private void drawVisualMinifontDecorations(Canvas canvas, int[] glyphs, int glyphOffset,
                                               int glyphCount, float underlineY, float strikeY,
                                               float thickness) {
        int runStartColumn = -1;
        int runEndColumn = -1;
        int runColor = 0;
        int runFlags = 0;
        for (int i = 0; i < glyphCount; i++) {
            final int base = glyphOffset + i * VISUAL_GLYPH_STRIDE;
            final int column = glyphs[base];
            final int color = glyphs[base + 2];
            final int flags = glyphs[base + 3]
                & (VISUAL_GLYPH_UNDERLINE | VISUAL_GLYPH_STRIKE);
            final int count = glyphs[base + 4];
            if (count <= 0) {
                continue;
            }
            final int lastColumn = column + count - 1;
            if (flags == 0) {
                if (runStartColumn >= 0) {
                    drawVisualMinifontDecorationRun(canvas, runStartColumn, runEndColumn,
                        underlineY, strikeY, thickness, runColor, runFlags);
                    runStartColumn = -1;
                }
                continue;
            }
            if (isSameDecorationRun(runStartColumn, flags, runFlags, color, runColor,
                    column, runEndColumn)) {
                runEndColumn = lastColumn;
                continue;
            }
            if (runStartColumn >= 0) {
                drawVisualMinifontDecorationRun(canvas, runStartColumn, runEndColumn,
                    underlineY, strikeY, thickness, runColor, runFlags);
            }
            runStartColumn = column;
            runEndColumn = lastColumn;
            runColor = color;
            runFlags = flags;
        }
        if (runStartColumn >= 0) {
            drawVisualMinifontDecorationRun(canvas, runStartColumn, runEndColumn,
                underlineY, strikeY, thickness, runColor, runFlags);
        }
    }

    private void drawVisualMinifontDecorationRun(Canvas canvas, int startColumn, int endColumn,
                                                  float underlineY, float strikeY,
                                                  float thickness, int color, int flags) {
        final int left = visualColumnX(startColumn);
        final int right = visualColumnX(endColumn + 1);
        if (right <= left) {
            return;
        }
        drawMinifontDecorationRects(canvas, left, right, underlineY, strikeY, thickness, color,
            (flags & VISUAL_GLYPH_UNDERLINE) != 0,
            (flags & VISUAL_GLYPH_STRIKE) != 0);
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
