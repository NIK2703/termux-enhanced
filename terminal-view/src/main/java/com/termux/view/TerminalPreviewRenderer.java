package com.termux.view;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalRenderSource;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Renders a terminal emulator into a bitmap for the session overview.
 *
 * <p>Card geometry and card painting are deliberately separate. {@link GridRaster} carries only
 * the exact {@code ceil(columns*advance) x ceil(rows*lineSpacing)} size used to lay out the card
 * and allocate its bitmap. The pixels are painted with the ordinary full-size renderer and one
 * uniform {@code canvas.scale}: glyphs are rasterised at the user's integer ppem with subpixel
 * positioning off, then downscaled as a whole. That is the pre-regression behaviour. Rendering
 * directly at a fractional text size with subpixel positioning on leaves hairline gaps between
 * neighbouring glyphs and runs, because each glyph edge lands at a partial device pixel.</p>
 *
 * <p>With the stretched-glyph-grid option off, resting cards and the card side of a flight use
 * one uniform scale on both axes, so no glyph is stretched and no background band is introduced.
 * With it on, the resting preview and the card side of the flight use the same independent-axis
 * mapping as the live terminal: the integer grid covers the bitmap exactly. The resting preview
 * also reduces its font size until the natural glyph box fits the card cells, so the renderer
 * itself never scales a glyph. That mapping is visual only; the pty grid and the natural cell
 * metrics do not change.</p>
 *
 * <p>The {@code *Dp} entry points keep the user's font size in density-independent units above
 * this class. They convert to the integer ppem used by the bitmap and pty geometry exactly once,
 * so the activity, controller and frame source never carry a pixel font size.</p>
 */
public final class TerminalPreviewRenderer {

    /** Upper bound on growing the preview font to fill a large slot. */
    private static final float MAX_SIZE_FACTOR = 2f;
    private static final float MIN_TEXT_SIZE_PX = 4f;
    private static final int RASTER_CACHE_SIZE = 8;
    private static final int FIT_TEXT_SIZE_CACHE_SIZE = 8;
    /** One renderer per distinct font/geometry pair; overview and flight need at most two. */
    private static final int RENDERER_CACHE_SIZE = 2;

    /**
     * Pixel format of every preview and flight raster, opaque or not.
     *
     * <p>RGB_565 halves the memory, but its 5-6-5 channel split rounds neutral greys towards
     * green: {@code #FAFAFA} is stored as {@code #F7FBF7}, because green gets six bits while red
     * and blue get five. The live terminal is ARGB_8888, so a card must be too, otherwise a light
     * terminal scheme visibly changes colour when the overview opens and the green tone
     * disappears again during the flight back.</p>
     */
    public static final Bitmap.Config BITMAP_CONFIG = Bitmap.Config.ARGB_8888;

    private TerminalPreviewRenderer() {}

    /**
     * The exact glyph grid a terminal session should carry for a given viewport.
     */
    public static final class ViewportGrid {
        public final int columns;
        public final int rows;
        /** Integer cell width reported to the pty, matching {@code TerminalView.updateSize()}. */
        public final int cellWidthPx;
        /** Line spacing reported to the pty, matching {@code TerminalView.updateSize()}. */
        public final int cellHeightPx;
        private final double aspect;

        private ViewportGrid(int columns, int rows, int cellWidthPx, int cellHeightPx,
                             double aspect) {
            this.columns = columns;
            this.rows = rows;
            this.cellWidthPx = cellWidthPx;
            this.cellHeightPx = cellHeightPx;
            this.aspect = aspect;
        }

        /** Width/height ratio of the glyph grid; always positive for a constructed grid. */
        public double aspect() {
            return aspect;
        }

        /** True when the emulator already carries exactly this grid, pty cell size included. */
        public boolean matches(@NonNull TerminalEmulator emulator) {
            return emulator.hasSize(columns, rows, cellWidthPx, cellHeightPx);
        }

    }

    /**
     * Exact grid geometry for one preview font, shared by every card in an overview.
     *
     * <p>{@link #cellWidth} is the font's natural advance at {@link #textSizePx}.
     * {@link #lineHeight} is not the font's raw spacing: it is the pitch that keeps this cell
     * width on the <em>live</em> grid's aspect ratio. The live terminal rounds its row pitch up
     * to a whole pixel ({@code ceil(getFontSpacing())}), while a raw spacing would describe a
     * slightly shorter cell. Using the live ratio here is what makes the card rectangle and the
     * flight snapshot share one aspect; otherwise {@link #render} letterboxes the grid inside the
     * card and the terminal jumps when the preview takes over from the flying snapshot.</p>
     *
     * <p>A smaller session reuses the same pitch, so its bitmap is exactly
     * {@code widthFor(itsColumns) x heightFor(itsRows)}.</p>
     */
    public static final class GridRaster {
        @Nullable public final Typeface typeface;
        public final float textSizePx;
        /** Natural advance of one monospace cell at {@link #textSizePx}. */
        public final float cellWidth;
        /** Row pitch at {@link #cellWidth} that preserves the live glyph grid's aspect. */
        public final float lineHeight;
        /** Natural ascent (negative) at {@link #textSizePx}. */
        public final float ascent;

        GridRaster(@Nullable Typeface typeface, float textSizePx, float cellWidth,
                   float lineHeight, float ascent) {
            this.typeface = typeface;
            this.textSizePx = textSizePx;
            this.cellWidth = cellWidth;
            this.lineHeight = lineHeight;
            this.ascent = ascent;
        }

        /** Exact bitmap width for a grid of {@code columns} cells. */
        public int widthFor(int columns) {
            return gridPixels(columns, cellWidth);
        }

        /** Exact bitmap height for a grid of {@code rows} cells. */
        public int heightFor(int rows) {
            return gridPixels(rows, lineHeight);
        }

        private static int gridPixels(int cells, float cellSize) {
            if (cells <= 0 || !(cellSize > 0f) || !FiniteMath.isFinite(cellSize)) {
                return 0;
            }
            final double value = (double) cells * cellSize;
            if (!(value > 0d) || !FiniteMath.isFinite(value)) {
                return 0;
            }
            final double ceiled = Math.ceil(value);
            return ceiled >= Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) ceiled;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof GridRaster)) {
                return false;
            }
            GridRaster other = (GridRaster) o;
            return typeface == other.typeface
                    && Float.compare(textSizePx, other.textSizePx) == 0
                    && Float.compare(cellWidth, other.cellWidth) == 0
                    && Float.compare(lineHeight, other.lineHeight) == 0
                    && Float.compare(ascent, other.ascent) == 0;
        }

        @Override
        public int hashCode() {
            int result = typeface == null ? 0 : System.identityHashCode(typeface);
            result = 31 * result + Float.floatToIntBits(textSizePx);
            result = 31 * result + Float.floatToIntBits(cellWidth);
            result = 31 * result + Float.floatToIntBits(lineHeight);
            result = 31 * result + Float.floatToIntBits(ascent);
            return result;
        }
    }

    /** Package-private seam for exercising the raster fit without a real Paint. */
    interface MetricsSource {
        @NonNull
        RasterMetrics measure(float textSizePx);
    }

    static final class RasterMetrics {
        final float advance;
        final float lineHeight;
        final float ascent;

        RasterMetrics(float advance, float lineHeight, float ascent) {
            this.advance = advance;
            this.lineHeight = lineHeight;
            this.ascent = ascent;
        }
    }

    private static final class PaintMetricsSource implements MetricsSource {
        private final Paint mPaint = new Paint();

        PaintMetricsSource(@NonNull Typeface typeface) {
            mPaint.setTypeface(typeface);
            mPaint.setAntiAlias(true);
            mPaint.setSubpixelText(true);
            mPaint.setTextScaleX(1f);
        }

        @NonNull
        @Override
        public RasterMetrics measure(float textSizePx) {
            mPaint.setTextSize(textSizePx);
            return new RasterMetrics(
                    mPaint.measureText("X"),
                    mPaint.getFontSpacing(),
                    mPaint.ascent());
        }
    }

    @Nullable
    public static ViewportGrid viewportGrid(int viewWidth, int viewHeight,
                                            int textSizePx, @NonNull Typeface typeface) {
        if (viewWidth <= 0 || viewHeight <= 0) {
            return null;
        }
        return gridFromMetrics(viewWidth, viewHeight,
                TerminalMetrics.fromPx(textSizePx, typeface));
    }

    /**
     * Density-independent variant of {@link #viewportGrid(int, int, int, Typeface)}.
     *
     * <p>The preview pipeline passes dp from the preference to this method; the renderer converts
     * it once when it needs the integer ppem used by the bitmap and pty geometry.</p>
     */
    @Nullable
    public static ViewportGrid viewportGridDp(int viewWidth, int viewHeight,
                                              int textSizeDp, float density,
                                              @NonNull Typeface typeface) {
        if (viewWidth <= 0 || viewHeight <= 0) {
            return null;
        }
        return gridFromMetrics(viewWidth, viewHeight,
                TerminalMetrics.fromDp(textSizeDp, density, typeface));
    }

    @Nullable
    public static ViewportGrid emulatorGrid(@NonNull TerminalRenderSource source,
                                            int textSizePx, @NonNull Typeface typeface) {
        if (source.getColumns() <= 0 || source.getRows() <= 0) {
            return null;
        }
        return gridFromMetrics(source.getColumns(), source.getRows(),
                TerminalMetrics.fromPx(textSizePx, typeface));
    }

    /** Density-independent variant of {@link #emulatorGrid(TerminalRenderSource, int, Typeface)}. */
    @Nullable
    public static ViewportGrid emulatorGridDp(@NonNull TerminalRenderSource source,
                                              int textSizeDp, float density,
                                              @NonNull Typeface typeface) {
        if (source.getColumns() <= 0 || source.getRows() <= 0) {
            return null;
        }
        return gridFromMetrics(source.getColumns(), source.getRows(),
                TerminalMetrics.fromDp(textSizeDp, density, typeface));
    }

    @Nullable
    private static ViewportGrid gridFromMetrics(int viewWidth, int viewHeight,
                                                @Nullable TerminalMetrics metrics) {
        if (metrics == null) {
            return null;
        }
        return fromViewport(viewWidth, viewHeight, metrics.fontWidthPx,
                metrics.lineSpacingPx, metrics.lineSpacingAndAscentPx);
    }

    @Nullable
    static ViewportGrid fromViewport(int viewWidth, int viewHeight,
                                     float fontWidth, int fontLineSpacing,
                                     int fontLineSpacingAndAscent) {
        if (viewWidth <= 0 || viewHeight <= 0 || !(fontWidth > 0f)
                || !FiniteMath.isFinite(fontWidth) || fontLineSpacing <= 0) {
            return null;
        }
        final int columns = TerminalGridGeometry.columnsForWidth(viewWidth, fontWidth);
        final int rows = TerminalGridGeometry.rowsForHeight(viewHeight, fontLineSpacing,
                fontLineSpacingAndAscent);
        return fromGrid(columns, rows, fontWidth, fontLineSpacing);
    }

    @Nullable
    private static ViewportGrid fromGrid(int columns, int rows,
                                         float fontWidth, int fontLineSpacing) {
        if (columns <= 0 || rows <= 0 || !(fontWidth > 0f)
                || !FiniteMath.isFinite(fontWidth) || fontLineSpacing <= 0) {
            return null;
        }
        final float gridWidth = columns * fontWidth;
        final float gridHeight = rows * fontLineSpacing;
        if (gridWidth <= 0f || gridHeight <= 0f) {
            return null;
        }
        return new ViewportGrid(columns, rows, (int) fontWidth, fontLineSpacing,
                (double) gridWidth / gridHeight);
    }

    /**
     * Fit the reference grid into a card slot at natural font metrics.
     *
     * <p>This is a direct estimate plus a fixed number of proportional corrections, not a search
     * over a text-size range. The first estimate scales the preferred font uniformly into the
     * slot; the corrections absorb hinting, which can make the measured advance non-linear in
     * text size. Every returned raster is verified against its exact
     * {@code ceil(columns*advance) x ceil(rows*lineHeight)} bitmap size.</p>
     *
     * <p>The row pitch is derived from the live grid, not from the fitted font's raw spacing:
     * the live renderer uses {@code ceil(getFontSpacing())}, so a card built from the raw spacing
     * would be slightly wider than the terminal it animates into. {@code referenceAdvance} and
     * {@code referenceLineSpacing} are the metrics the live {@link TerminalRenderer} uses at
     * {@code preferredTextSizePx}; their ratio fixes the cell aspect for every fitted size.</p>
     *
     * @return the raster, or null when the inputs or the minimum font size are unusable
     */
    private static boolean hasValidReferenceInputs(int columns, int rows, int textSizePx,
                                                   int maxWidth, int maxHeight,
                                                   float advance, int lineSpacing) {
        final boolean dimensionsValid = columns > 0 && rows > 0 && textSizePx > 0
                && maxWidth > 0 && maxHeight > 0;
        final boolean advanceValid = advance > 0f && FiniteMath.isFinite(advance);
        return dimensionsValid && advanceValid && lineSpacing > 0;
    }

    private static boolean isTextSizeUsable(float textSize) {
        return textSize >= MIN_TEXT_SIZE_PX && FiniteMath.isFinite(textSize);
    }

    private static boolean isLineHeightUsable(float lineHeight) {
        return lineHeight > 0f && FiniteMath.isFinite(lineHeight);
    }

    private static boolean rasterFits(GridRaster raster, int columns, int rows,
                                      int maxWidth, int maxHeight) {
        return raster.widthFor(columns) <= maxWidth && raster.heightFor(rows) <= maxHeight;
    }

    private static boolean isCorrectionUsable(double correction) {
        return correction > 0d && correction < 1d;
    }

    @Nullable
    static GridRaster fitGridRaster(int referenceColumns, int referenceRows,
                                    int preferredTextSizePx, @Nullable Typeface typeface,
                                    int maxWidth, int maxHeight, @NonNull MetricsSource source,
                                    float referenceAdvance, int referenceLineSpacing) {
        final FitPlan plan = createFitPlan(referenceColumns, referenceRows, preferredTextSizePx,
                typeface, maxWidth, maxHeight, source, referenceAdvance, referenceLineSpacing);
        if (plan == null) {
            return null;
        }
        return fitAttemptLoop(plan);
    }

    /**
     * Build the natural-metric raster for a reference grid and the largest card slot.
     *
     * <p>Called on layout changes only. The result is cached by its inputs; the fit is a direct
     * estimate with a constant number of corrections, never a search over a text-size range.</p>
     */
    @Nullable
    public static GridRaster fitGridRaster(int columns, int rows,
                                           int maxCardWidth, int maxCardHeight,
                                           int preferredTextSizePx,
                                           @NonNull Typeface typeface) {
        return fitGridRasterLocked(columns, rows, maxCardWidth, maxCardHeight,
                preferredTextSizePx, typeface);
    }

    private static FitPlan createFitPlan(int referenceColumns, int referenceRows,
                                         int preferredTextSizePx, Typeface typeface,
                                         int maxWidth, int maxHeight, MetricsSource source,
                                         float referenceAdvance, int referenceLineSpacing) {
        if (!hasValidReferenceInputs(referenceColumns, referenceRows, preferredTextSizePx,
                maxWidth, maxHeight, referenceAdvance, referenceLineSpacing)) {
            return null;
        }
        final RasterMetrics preferred = source.measure(preferredTextSizePx);
        if (!isUsable(preferred)) {
            return null;
        }
        // Height of one cell per unit of advance. This is the live renderer's integer row pitch
        // over its float advance; every card cell must keep exactly this ratio.
        final double rowPitchRatio = (double) referenceLineSpacing / referenceAdvance;

        double scale = Math.min(
                (double) maxWidth / ((double) referenceColumns * preferred.advance),
                (double) maxHeight
                        / ((double) referenceRows * preferred.advance * rowPitchRatio));
        if (!(scale > 0d) || !FiniteMath.isFinite(scale)) {
            return null;
        }
        scale = Math.min(scale, MAX_SIZE_FACTOR);
        return new FitPlan(referenceColumns, referenceRows, preferredTextSizePx, typeface,
                maxWidth, maxHeight, source, rowPitchRatio, scale);
    }

    @Nullable
    private static GridRaster fitAttemptLoop(FitPlan plan) {
        double scale = plan.scale;
        for (int attempt = 0; attempt < 4; attempt++) {
            final float textSize = (float) (plan.preferredTextSizePx * scale);
            if (!isTextSizeUsable(textSize)) {
                break;
            }
            final RasterMetrics metrics = plan.source.measure(textSize);
            if (!isUsable(metrics)) {
                break;
            }
            final float lineHeight = (float) (metrics.advance * plan.rowPitchRatio);
            if (!isLineHeightUsable(lineHeight)) {
                break;
            }
            final GridRaster raster = new GridRaster(plan.typeface, textSize,
                    metrics.advance, lineHeight, metrics.ascent);
            if (rasterFits(raster, plan.columns, plan.rows, plan.maxWidth, plan.maxHeight)) {
                return raster;
            }
            // The correction uses the un-rounded grid size: ceil(x) fits an integer slot iff x
            // fits it. A 0.1% margin absorbs float rounding and stops a hinted step from
            // approaching the limit asymptotically without ever crossing it.
            final double correction = Math.min(
                    (double) plan.maxWidth / ((double) plan.columns * metrics.advance),
                    (double) plan.maxHeight
                            / ((double) plan.rows * metrics.advance * plan.rowPitchRatio));
            if (!isCorrectionUsable(correction)) {
                break;
            }
            scale *= correction * 0.999d;
        }
        return null;
    }

    private static final class FitPlan {
        final int columns;
        final int rows;
        final int preferredTextSizePx;
        final Typeface typeface;
        final int maxWidth;
        final int maxHeight;
        final MetricsSource source;
        final double rowPitchRatio;
        final double scale;

        FitPlan(int columns, int rows, int preferredTextSizePx, Typeface typeface,
                int maxWidth, int maxHeight, MetricsSource source,
                double rowPitchRatio, double scale) {
            this.columns = columns;
            this.rows = rows;
            this.preferredTextSizePx = preferredTextSizePx;
            this.typeface = typeface;
            this.maxWidth = maxWidth;
            this.maxHeight = maxHeight;
            this.source = source;
            this.rowPitchRatio = rowPitchRatio;
            this.scale = scale;
        }
    }

    private static final class RasterKey {
        final Typeface typeface;
        final int preferredTextSize;
        final int columns;
        final int rows;
        final int maxWidth;
        final int maxHeight;

        RasterKey(Typeface typeface, int preferredTextSize, int columns, int rows,
                  int maxWidth, int maxHeight) {
            this.typeface = typeface;
            this.preferredTextSize = preferredTextSize;
            this.columns = columns;
            this.rows = rows;
            this.maxWidth = maxWidth;
            this.maxHeight = maxHeight;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof RasterKey)) {
                return false;
            }
            RasterKey k = (RasterKey) o;
            return typeface == k.typeface && preferredTextSize == k.preferredTextSize
                    && columns == k.columns && rows == k.rows
                    && maxWidth == k.maxWidth && maxHeight == k.maxHeight;
        }

        @Override
        public int hashCode() {
            int h = typeface == null ? 0 : System.identityHashCode(typeface);
            h = 31 * h + preferredTextSize;
            h = 31 * h + columns;
            h = 31 * h + rows;
            h = 31 * h + maxWidth;
            return 31 * h + maxHeight;
        }
    }

    private static final Map<RasterKey, GridRaster> RASTER_CACHE =
            new LinkedHashMap<RasterKey, GridRaster>(RASTER_CACHE_SIZE, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<RasterKey, GridRaster> e) {
                    return size() > RASTER_CACHE_SIZE;
                }
            };

    /** Font and integer ppem that fully determine a reusable full-size renderer. */
    private static final class RendererKey {
        final int textSizePx;
        final Typeface typeface;

        RendererKey(int textSizePx, Typeface typeface) {
            this.textSizePx = textSizePx;
            this.typeface = typeface;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof RendererKey)) {
                return false;
            }
            RendererKey k = (RendererKey) o;
            return textSizePx == k.textSizePx && typeface == k.typeface;
        }

        @Override
        public int hashCode() {
            return 31 * (typeface == null ? 0 : System.identityHashCode(typeface)) + textSizePx;
        }
    }

    /**
     * One renderer pool and one shared cache set per thread. {@link TerminalRenderer} and its
     * shared caches are stateful, so the UI renderer and the background overview rasterizer must
     * never share an instance.
     */
    private static final class PreviewThreadCache {
        final RendererCacheSet caches = new RendererCacheSet();
        final Map<RendererKey, TerminalRenderer> renderers =
                new LinkedHashMap<RendererKey, TerminalRenderer>(
                        RENDERER_CACHE_SIZE, 0.75f, true) {
                    @Override
                    protected boolean removeEldestEntry(
                            Map.Entry<RendererKey, TerminalRenderer> eldest) {
                        return size() > RENDERER_CACHE_SIZE;
                    }
                };
    }

    private static final ThreadLocal<PreviewThreadCache> RENDERER_CACHE =
            new ThreadLocal<PreviewThreadCache>();

    /**
     * Release this thread's preview renderers and their shared caches. Called when the overview
     * closes or stops and on memory pressure, so the long-lived UI and raster threads do not keep
     * preview-only state between overview sessions. Dropping the thread-local value makes every
     * renderer, table and pooled paint reachable only from this cache unreclaimable as one graph.
     */
    public static void trimCurrentThreadRendererCache() {
        RENDERER_CACHE.remove();
        IMAGE_LAYER.remove();
    }

    /**
     * One reusable image layer per thread, matching {@link #RENDERER_CACHE}: the live view and the
     * background preview rasterizer never share Paint/rect scratch state.
     */
    private static final ThreadLocal<KittyImageLayer> IMAGE_LAYER =
            new ThreadLocal<KittyImageLayer>() {
                @Override
                protected KittyImageLayer initialValue() {
                    return new KittyImageLayer();
                }
            };

    /**
     * Density-independent variant of
     * {@link #fitGridRaster(int, int, int, int, int, Typeface)}.
     *
     * <p>{@code preferredTextSizeDp} is the user's overview size. The returned raster still
     * exposes pixel dimensions because it allocates a {@link Bitmap}; the font size above this
     * boundary stays in dp.</p>
     */
    @Nullable
    public static GridRaster fitGridRasterDp(int columns, int rows,
                                             int maxCardWidth, int maxCardHeight,
                                             int preferredTextSizeDp, float density,
                                             @NonNull Typeface typeface) {
        return fitGridRasterLocked(columns, rows, maxCardWidth, maxCardHeight,
                TerminalRenderer.pxFromDp(preferredTextSizeDp, density), typeface);
    }

    /**
     * Get a full-size renderer for this font on the calling thread. {@link TerminalRenderer#render}
     * resets its transient paint state on entry, so instances are safe to reuse across consecutive
     * preview passes on that thread. The implicit constructor keeps subpixel text off, which is
     * what avoids hairline gaps in the downscaled preview.
     */
    @NonNull
    private static TerminalRenderer rendererFor(int textSizePx, @NonNull Typeface typeface) {
        final RendererKey key = new RendererKey(textSizePx, typeface);
        PreviewThreadCache threadCache = RENDERER_CACHE.get();
        if (threadCache == null) {
            threadCache = new PreviewThreadCache();
            RENDERER_CACHE.set(threadCache);
        }
        final TerminalRenderer cached = threadCache.renderers.get(key);
        if (cached != null) {
            return cached;
        }
        final TerminalRenderer renderer =
                new TerminalRenderer(textSizePx, typeface, threadCache.caches);
        threadCache.renderers.put(key, renderer);
        return renderer;
    }

    private static boolean isUsable(@Nullable RasterMetrics metrics) {
        if (metrics == null) {
            return false;
        }
        final boolean advanceValid = metrics.advance > 0f && FiniteMath.isFinite(metrics.advance);
        final boolean lineHeightValid = metrics.lineHeight > 0f && FiniteMath.isFinite(metrics.lineHeight);
        return advanceValid && lineHeightValid && FiniteMath.isFinite(metrics.ascent);
    }

    @Nullable
    private static GridRaster fitGridRasterLocked(int columns, int rows,
                                                  int maxCardWidth, int maxCardHeight,
                                                  int preferredTextSizePx,
                                                  @NonNull Typeface typeface) {
        if (columns <= 0 || rows <= 0 || maxCardWidth <= 0 || maxCardHeight <= 0
                || preferredTextSizePx <= 0) {
            return null;
        }
        final RasterKey key = new RasterKey(typeface, preferredTextSizePx,
                columns, rows, maxCardWidth, maxCardHeight);
        synchronized (RASTER_CACHE) {
            final GridRaster cached = RASTER_CACHE.get(key);
            if (cached != null) {
                return cached;
            }
        }
        // Same metrics as the live TerminalView: the card's cell aspect must be the terminal's
        // ceil-sized row pitch over its float advance, not the raw font spacing.
        final TerminalMetrics reference = TerminalMetrics.fromPx(preferredTextSizePx, typeface);
        if (reference == null) {
            return null;
        }
        final GridRaster raster = fitGridRaster(columns, rows, preferredTextSizePx,
                typeface, maxCardWidth, maxCardHeight, new PaintMetricsSource(typeface),
                reference.fontWidthPx, reference.lineSpacingPx);
        if (raster != null) {
            synchronized (RASTER_CACHE) {
                RASTER_CACHE.put(key, raster);
            }
        }
        return raster;
    }

    /**
     * Largest natural font size whose grid still fits a stretched preview target.
     *
     * <p>A stretched card fills both axes with the cell grid, but the text must keep natural
     * outlines. When the preferred overview font is larger than the card's cells, shrinking the
     * finished glyphs would violate that rule. This picks a smaller ppem instead: the cell
     * background, cursor and local graphics still fill the card, while ordinary text is drawn at
     * its natural size with letter spacing. The fit is monotonic enough for a few proportional
     * corrections to absorb font hinting; it never grows the preferred size.</p>
     *
     * @return the preferred size when the inputs are unusable or already fit
     */
    static int fitTextSizeForStretchedPreview(int preferredTextSizePx, int columns, int rows,
                                              int targetWidth, int targetHeight,
                                              @NonNull Typeface typeface) {
        if (!arePreviewDimensionsValid(preferredTextSizePx, columns, rows, targetWidth, targetHeight)) {
            return preferredTextSizePx;
        }
        final FitTextKey key = new FitTextKey(preferredTextSizePx, columns, rows,
                targetWidth, targetHeight, typeface);
        synchronized (FIT_TEXT_SIZE_CACHE) {
            final Integer cached = FIT_TEXT_SIZE_CACHE.get(key);
            if (cached != null) {
                return cached;
            }
        }
        int textSizePx = preferredTextSizePx;
        for (int attempt = 0; attempt < 6; attempt++) {
            final int next = nextPreviewTextSize(textSizePx, columns, rows,
                    targetWidth, targetHeight, typeface);
            if (next <= 0) {
                textSizePx = preferredTextSizePx;
                break;
            }
            if (next >= textSizePx) {
                break;
            }
            textSizePx = next;
        }
        synchronized (FIT_TEXT_SIZE_CACHE) {
            FIT_TEXT_SIZE_CACHE.put(key, textSizePx);
        }
        return textSizePx;
    }

    private static final class FitTextKey {
        final int preferredTextSize;
        final int columns;
        final int rows;
        final int targetWidth;
        final int targetHeight;
        final Typeface typeface;

        FitTextKey(int preferredTextSize, int columns, int rows,
                   int targetWidth, int targetHeight, Typeface typeface) {
            this.preferredTextSize = preferredTextSize;
            this.columns = columns;
            this.rows = rows;
            this.targetWidth = targetWidth;
            this.targetHeight = targetHeight;
            this.typeface = typeface;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof FitTextKey)) {
                return false;
            }
            FitTextKey k = (FitTextKey) o;
            return preferredTextSize == k.preferredTextSize
                    && columns == k.columns
                    && rows == k.rows
                    && targetWidth == k.targetWidth
                    && targetHeight == k.targetHeight
                    && typeface == k.typeface;
        }

        @Override
        public int hashCode() {
            int h = typeface == null ? 0 : System.identityHashCode(typeface);
            h = 31 * h + preferredTextSize;
            h = 31 * h + columns;
            h = 31 * h + rows;
            h = 31 * h + targetWidth;
            return 31 * h + targetHeight;
        }
    }

    private static final Map<FitTextKey, Integer> FIT_TEXT_SIZE_CACHE =
            new LinkedHashMap<FitTextKey, Integer>(
                    FIT_TEXT_SIZE_CACHE_SIZE, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<FitTextKey, Integer> e) {
                    return size() > FIT_TEXT_SIZE_CACHE_SIZE;
                }
            };

    private static boolean arePreviewDimensionsValid(int textSizePx, int columns, int rows,
                                                     int targetWidth, int targetHeight) {
        return textSizePx > 0 && columns > 0 && rows > 0 && targetWidth > 0 && targetHeight > 0;
    }

    /**
     * One shrink step for {@link #fitTextSizeForStretchedPreview}.
     *
     * @return {@code 0} when the metrics are unusable, the current size when the grid already
     *         fits or cannot shrink further, otherwise the next candidate size.
     */
    private static int nextPreviewTextSize(int textSizePx, int columns, int rows,
                                           int targetWidth, int targetHeight, Typeface typeface) {
        final TerminalRenderer.Metrics metrics = TerminalRenderer.metrics(textSizePx, typeface);
        if (metrics == null || !hasPositiveGrid(metrics, columns, rows)) {
            return 0;
        }
        if (gridFits(metrics, columns, rows, targetWidth, targetHeight)) {
            return textSizePx;
        }

        final double fit = previewFit(metrics, columns, rows, targetWidth, targetHeight);
        if (!(fit > 0d) || !FiniteMath.isFinite(fit)) {
            return 0;
        }
        final int next = clampPreviewSize((int) Math.floor(textSizePx * fit), textSizePx);
        return next >= textSizePx ? textSizePx : next;
    }

    private static boolean hasPositiveGrid(TerminalRenderer.Metrics metrics, int columns, int rows) {
        return (double) columns * metrics.fontWidth > 0d
                && (double) rows * metrics.lineSpacing > 0d;
    }

    private static boolean gridFits(TerminalRenderer.Metrics metrics, int columns, int rows,
                                    int targetWidth, int targetHeight) {
        return (double) columns * metrics.fontWidth <= targetWidth
                && (double) rows * metrics.lineSpacing <= targetHeight;
    }

    private static double previewFit(TerminalRenderer.Metrics metrics, int columns, int rows,
                                     int targetWidth, int targetHeight) {
        final double gridWidth = (double) columns * metrics.fontWidth;
        final double gridHeight = (double) rows * metrics.lineSpacing;
        return Math.min(targetWidth / gridWidth, targetHeight / gridHeight);
    }

    private static int clampPreviewSize(int next, int currentSize) {
        final int shrunk = next >= currentSize ? currentSize - 1 : next;
        return Math.max(shrunk, (int) MIN_TEXT_SIZE_PX);
    }

    /**
     * Paint an emulator into a thumbnail bitmap with one uniform scale.
     *
     * <p>This is the resting-card rasterisation path. The bitmap is normally the exact size from
     * {@link GridRaster}; because the grid aspect and the raster aspect are the same, the uniform
     * scale fills it without stretching a single axis. Painting at the user's integer ppem and
     * scaling the finished raster keeps glyph edges clean: a fractional text size with subpixel
     * positioning leaves hairline gaps between cells.</p>
     */
    public static void render(@NonNull TerminalRenderSource source, @NonNull Bitmap target,
                              int textSizePx, @NonNull Typeface typeface, int topRow,
                              int backgroundTransparencyPercent) {
        render(source, target, textSizePx, typeface, topRow,
                backgroundTransparencyPercent, null);
    }

    /** Render a bitmap with an optional immutable Kitty image frame. */
    public static void render(@NonNull TerminalRenderSource source, @NonNull Bitmap target,
                              int textSizePx, @NonNull Typeface typeface, int topRow,
                              int backgroundTransparencyPercent,
                              @Nullable KittyImageFrame images) {
        renderLocked(source, target, textSizePx, typeface, topRow,
                backgroundTransparencyPercent, false, false, 0, 0, images);
    }

    /**
     * Density-independent variant of
     * {@link #render(TerminalRenderSource, Bitmap, int, Typeface, int, int)}.
     *
     * <p>The bitmap is a pixel surface by definition; the font size passed here is dp and is
     * converted exactly once before the renderer measures and paints glyphs.</p>
     */
    public static void renderDp(@NonNull TerminalRenderSource source, @NonNull Bitmap target,
                                int textSizeDp, float density, @NonNull Typeface typeface,
                                int topRow, int backgroundTransparencyPercent) {
        renderDp(source, target, textSizeDp, density, typeface, topRow,
                backgroundTransparencyPercent, null);
    }

    /** Density-independent variant with an optional immutable Kitty image frame. */
    public static void renderDp(@NonNull TerminalRenderSource source, @NonNull Bitmap target,
                                int textSizeDp, float density, @NonNull Typeface typeface,
                                int topRow, int backgroundTransparencyPercent,
                                @Nullable KittyImageFrame images) {
        renderDpPreview(source, target, textSizeDp, density, typeface, topRow,
                backgroundTransparencyPercent, false, images);
    }

    /**
     * Paint a resting overview card using either width-fit or fill mapping.
     *
     * <p>This is the single resting-preview entry point. The card scheduler and the synchronous
     * transition hand-off both use it, so the option that stretches the glyph grid cannot be
     * interpreted differently by the two callers.</p>
     */
    public static void renderDpPreview(@NonNull TerminalRenderSource source,
                                       @NonNull Bitmap target, int textSizeDp, float density,
                                       @NonNull Typeface typeface, int topRow,
                                       int backgroundTransparencyPercent, boolean stretchToFill,
                                       @Nullable KittyImageFrame images) {
        renderLocked(source, target, TerminalRenderer.pxFromDp(textSizeDp, density),
                typeface, topRow, backgroundTransparencyPercent, false, stretchToFill,
                0, 0, images);
    }

    /**
     * Paint a resting card with the same independent-axis mapping as the live stretched
     * terminal.
     *
     * <p>The target is the card preview rectangle, not the natural grid rectangle. Both axes are
     * scaled independently so the integer grid covers the whole bitmap. The preferred overview
     * font is reduced first when its natural grid is larger than the card, so the text layer
     * never scales glyph outlines. This is a visual mapping only: the emulator's columns, rows
     * and cell metrics are unchanged.</p>
     */
    public static void renderDpStretched(@NonNull TerminalRenderSource source,
                                         @NonNull Bitmap target, int textSizeDp, float density,
                                         @NonNull Typeface typeface, int topRow,
                                         int backgroundTransparencyPercent) {
        renderDpStretched(source, target, textSizeDp, density, typeface, topRow,
                backgroundTransparencyPercent, null);
    }

    /** Stretched preview with an optional immutable Kitty image frame. */
    public static void renderDpStretched(@NonNull TerminalRenderSource source,
                                         @NonNull Bitmap target, int textSizeDp, float density,
                                         @NonNull Typeface typeface, int topRow,
                                         int backgroundTransparencyPercent,
                                         @Nullable KittyImageFrame images) {
        renderDpPreview(source, target, textSizeDp, density, typeface, topRow,
                backgroundTransparencyPercent, true, images);
    }

    /**
     * Paint a flight frame into a bitmap that spans the whole terminal view.
     *
     * <p>{@code stretchToFill} selects the fill mapping: both axes are scaled independently so
     * the integer grid covers the bitmap exactly, matching the stretched terminal view. When
     * false, the frame is width-filled and pinned to the top, matching the option-off resting
     * card. The option-on flight keeps fill mode on both ends; the option-off flight switches
     * from width-fit on the card side to fill on the live-terminal side at the font hand-off.
     * Both rules keep the bitmap on screen untouched and only change how the next raster is
     * painted.</p>
     */
    public static void renderDpForFlight(@NonNull TerminalRenderSource source,
                                         @NonNull Bitmap target, int textSizeDp, float density,
                                         @NonNull Typeface typeface, int topRow,
                                         int backgroundTransparencyPercent,
                                         boolean stretchToFill) {
        renderDpForFlight(source, target, textSizeDp, density, typeface, topRow,
                backgroundTransparencyPercent, stretchToFill, 0, 0, null);
    }

    /** Flight raster with an optional immutable Kitty image frame. */
    public static void renderDpForFlight(@NonNull TerminalRenderSource source,
                                         @NonNull Bitmap target, int textSizeDp, float density,
                                         @NonNull Typeface typeface, int topRow,
                                         int backgroundTransparencyPercent,
                                         boolean stretchToFill,
                                         @Nullable KittyImageFrame images) {
        renderDpForFlight(source, target, textSizeDp, density, typeface, topRow,
                backgroundTransparencyPercent, stretchToFill, 0, 0, images);
    }

    /**
     * Flight raster whose card side paints an exact resting stretched card preview.
     *
     * <p>When {@code stretchToFill} is true and both {@code cardPreviewWidth} and
     * {@code cardPreviewHeight} are positive, the frame is painted into the top-left rectangle of
     * that size using the resting-preview fit and fill geometry. The flight drawable stretches
     * that rectangle over the flying card bounds, so at the card endpoint it is shown 1:1 and
     * matches the resting card preview pixel for pixel. Passing zero paints the whole target with
     * the requested terminal size, which is the live-terminal side of the flight.</p>
     */
    public static void renderDpForFlight(@NonNull TerminalRenderSource source,
                                         @NonNull Bitmap target, int textSizeDp, float density,
                                         @NonNull Typeface typeface, int topRow,
                                         int backgroundTransparencyPercent,
                                         boolean stretchToFill,
                                         int cardPreviewWidth,
                                         int cardPreviewHeight,
                                         @Nullable KittyImageFrame images) {
        renderLocked(source, target, TerminalRenderer.pxFromDp(textSizeDp, density),
                typeface, topRow, backgroundTransparencyPercent, true, stretchToFill,
                cardPreviewWidth, cardPreviewHeight, images);
    }

    private static void renderLocked(@NonNull TerminalRenderSource source, @NonNull Bitmap target,
                                     int textSizePx, @NonNull Typeface typeface, int topRow,
                                     int backgroundTransparencyPercent, boolean flight,
                                     boolean stretchToFill,
                                     int cardPreviewWidth,
                                     int cardPreviewHeight,
                                     @Nullable KittyImageFrame images) {
        if (!isPreviewTargetUsable(target, source)) {
            return;
        }
        // A stretched card frame is a resting preview fitted to the card rectangle. On a flight
        // that means painting the card-sized rectangle into the top-left of the larger live
        // bitmap; the live side keeps its full bitmap and requested terminal ppem.
        final boolean cardFrame = stretchToFill && flight
                && cardPreviewWidth > 0 && cardPreviewHeight > 0;
        final int viewWidth = cardFrame ? cardPreviewWidth : target.getWidth();
        final int viewHeight = cardFrame ? cardPreviewHeight : target.getHeight();
        final int renderTextSizePx = (stretchToFill && (!flight || cardFrame))
                ? fitTextSizeForStretchedPreview(textSizePx, source.getColumns(),
                        source.getRows(), viewWidth, viewHeight, typeface)
                : textSizePx;
        final TerminalRenderer renderer = rendererFor(renderTextSizePx, typeface);
        renderer.setBackgroundTransparencyPercent(backgroundTransparencyPercent);
        final float gridWidth = source.getColumns() * renderer.mFontWidth;
        final float gridHeight = source.getRows() * renderer.mFontLineSpacing;
        if (gridWidth <= 0f || gridHeight <= 0f) {
            return;
        }
        final PreviewScale scale = computePreviewScale(source, renderer,
                gridWidth, gridHeight, flight, stretchToFill, viewWidth, viewHeight);
        if (scale == null) {
            return;
        }
        final float scaleX = scale.x;
        final float scaleY = scale.y;

        final int clampedTopRow = Math.min(0, Math.max(topRow,
                -source.getActiveTranscriptRows()));
        final Canvas canvas = new Canvas(target);
        final boolean clipped = viewWidth != target.getWidth() || viewHeight != target.getHeight();
        if (clipped) {
            canvas.save();
            canvas.clipRect(0, 0, viewWidth, viewHeight);
        }
        final float xOffset;
        final float yOffset;
        if (stretchToFill || flight) {
            xOffset = 0f;
            yOffset = -renderer.mFontLineSpacingAndAscent;
        } else {
            xOffset = (viewWidth / scaleX - gridWidth) / 2f;
            yOffset = (viewHeight / scaleY - gridHeight) / 2f
                    - renderer.mFontLineSpacingAndAscent;
        }
        // The renderer owns the scale now: passing contentScale and letting it transform the
        // canvas once keeps the natural-coordinate row cache/geometry and the visual-coordinate
        // minifont pass consistent. Scaling here as well would apply the factor twice.
        // The stretched visual grid is used by the live terminal, the resting stretched preview,
        // and both ends of an option-on flight. The option-off card-side flight keeps the natural
        // grid so it matches the resting preview and the option-off layout.
        KittyImageLayer imageLayer = null;
        if (images != null && images.getImageCount() > 0) {
            imageLayer = IMAGE_LAYER.get();
            imageLayer.bind(images);
        }
        try {
            renderer.render(source, canvas, clampedTopRow,
                    xOffset, yOffset, Math.max(1, (int) Math.ceil(viewWidth / scaleX)),
                    null, false, false, scaleX, scaleY, stretchToFill, imageLayer, false);
        } finally {
            if (imageLayer != null) {
                imageLayer.unbind();
            }
            if (clipped) {
                canvas.restore();
            }
        }
    }

    /**
     * Pixel-size variant of {@link #renderDpForFlight} for callers that already hold px metrics.
     * The frame is painted in card-side width-fit mode; callers switch it to fill mode at the
     * font hand-off through {@code TerminalFrameSource#setStretchToFill}.
     */
    public static void renderForFlight(@NonNull TerminalRenderSource source, @NonNull Bitmap target,
                                       int textSizePx, @NonNull Typeface typeface, int topRow,
                                       int backgroundTransparencyPercent) {
        renderForFlight(source, target, textSizePx, typeface, topRow,
                backgroundTransparencyPercent, null);
    }

    /** Pixel-size flight raster with an optional immutable Kitty image frame. */
    public static void renderForFlight(@NonNull TerminalRenderSource source, @NonNull Bitmap target,
                                       int textSizePx, @NonNull Typeface typeface, int topRow,
                                       int backgroundTransparencyPercent,
                                       @Nullable KittyImageFrame images) {
        renderLocked(source, target, textSizePx, typeface, topRow,
                backgroundTransparencyPercent, true, false, 0, 0, images);
    }

    private static boolean isPreviewTargetUsable(Bitmap target, TerminalRenderSource source) {
        return !target.isRecycled() && target.getWidth() > 0 && target.getHeight() > 0
                && source.getColumns() > 0 && source.getRows() > 0;
    }

    @Nullable
    private static PreviewScale computePreviewScale(TerminalRenderSource source,
                                                    TerminalRenderer renderer, float gridWidth,
                                                    float gridHeight, boolean flight,
                                                    boolean stretchToFill,
                                                    int viewWidth, int viewHeight) {
        if (stretchToFill) {
            // Same fill mapping as TerminalView.updateSize(); keeping one implementation stops
            // the resting card and the terminal it expands into from drifting apart.
            final TerminalGridGeometry.FillGeometry fill = TerminalGridGeometry.fill(
                viewWidth, viewHeight, source.getColumns(), source.getRows(),
                renderer.mFontWidth, renderer.mFontLineSpacing);
            return fill == null ? null : validatedScale(fill.scaleX, fill.scaleY);
        }
        if (flight) {
            // A flight bitmap is wider than the glyph grid. Width-fill + top-pin is the same
            // mapping TopCropImageView applies to the bitmap, so the card-side endpoint is
            // identical to the resting preview.
            return validatedScale(viewWidth / gridWidth, viewWidth / gridWidth);
        }
        final float uniform = Math.min(viewWidth / gridWidth, viewHeight / gridHeight);
        return validatedScale(uniform, uniform);
    }

    @Nullable
    private static PreviewScale validatedScale(float x, float y) {
        if (!(x > 0f) || !FiniteMath.isFinite(x) || !(y > 0f) || !FiniteMath.isFinite(y)) {
            return null;
        }
        return new PreviewScale(x, y);
    }

    private static final class PreviewScale {
        final float x;
        final float y;

        PreviewScale(float x, float y) {
            this.x = x;
            this.y = y;
        }
    }

}
