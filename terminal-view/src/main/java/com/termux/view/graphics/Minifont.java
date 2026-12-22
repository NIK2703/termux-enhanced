package com.termux.view.graphics;

import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.PorterDuffXfermode;
import android.graphics.RectF;
import android.graphics.Shader;
import android.util.LruCache;

/**
 * Procedural rendering of VTE's "local graphics" characters.
 *
 * <p>The normal text path must not be used for these code points. Android's monospace typeface
 * has no block or box glyphs, so the fallback face supplies its own advance and ink box. Those
 * differ from the terminal cell and produce a fractional anti-aliased seam between neighbouring
 * cells. This class instead rasterises every glyph into an exact integer cell mask. The mask is
 * tinted and drawn at whole-pixel coordinates, so adjacent full blocks share one pixel edge.</p>
 *
 * <p>The geometry follows VTE's {@code Minifont::draw_graphic()}: VTE's 5x5 box bitmaps are
 * mapped onto six non-uniform boundaries around the cell centre, line thickness comes from the
 * natural font advance rather than the cell width, and block fractions use integer division.</p>
 *
 * <p>Braille is included, but it is text rather than a cell-filling graphic: its dot box is
 * sized from the natural advance and centred in the cell, so it keeps ordinary text
 * proportions when the grid is stretched.</p>
 */
public final class Minifont {

    private static final int WHITE = 0xFFFFFFFF;
    private static final PorterDuffXfermode SRC_ATOP_XFERMODE =
        new PorterDuffXfermode(PorterDuff.Mode.SRC_ATOP);
    private static final PorterDuffXfermode CLEAR_XFERMODE =
        new PorterDuffXfermode(PorterDuff.Mode.CLEAR);

    private static final LruCache<MaskKey, Mask> MASK_CACHE =
        new LruCache<MaskKey, Mask>(4 * 1024 * 1024) {
            @Override
            protected int sizeOf(MaskKey key, Mask value) {
                return value.bitmap.getAllocationByteCount();
            }
        };

    /**
     * Paint and colour-filter caches are per thread: the live view renders on the UI thread while
     * the session-overview rasterizer renders previews on its own thread. Mask bitmaps are
     * immutable and can be shared.
     */
    private static final ThreadLocal<DrawState> DRAW_STATE = new ThreadLocal<DrawState>() {
        @Override
        protected DrawState initialValue() {
            return new DrawState();
        }
    };

    private Minifont() {
    }

    /**
     * Drop process-wide rasterised glyph masks under full memory pressure. Masks are rebuilt
     * lazily on the next draw; per-thread reference rings keep only their small recent working
     * set. Safe to call from any thread: {@link LruCache} synchronizes its operations.
     */
    public static void trimSharedCache() {
        MASK_CACHE.evictAll();
    }

    /**
     * Per-thread drawing state. A caller that draws several minifont glyphs of one run can call
     * {@link DrawState#begin(int, boolean)} once, draw every glyph with
     * {@link DrawState#drawGlyph(Canvas, int, int, int, int, int, int)}, then call
     * {@link DrawState#end()}. This avoids a {@link ThreadLocal#get()} and two Paint mutations per
     * glyph while preserving isolation between the UI and preview threads.
     */
    public static DrawState acquireDrawState() {
        return DRAW_STATE.get();
    }

    public static boolean handles(int codePoint) {
        return MinifontGeometry.isLocalGraphic(codePoint);
    }

    /**
     * Draw one local-graphic glyph at integer cell bounds.
     *
     * @param fontWidthPx natural font advance; used for VTE line thickness and the Braille
     *                    dot box, which must not stretch with the cell
     * @param blockFill   true for U+2580..U+259F, which must honour background transparency
     * @param translucent true when the terminal background alpha is between 0 and 255
     */
    public static void draw(Canvas canvas, int codePoint,
                            int left, int top, int right, int bottom,
                            int fontWidthPx, int color,
                            boolean blockFill, boolean translucent) {
        if (right <= left || bottom <= top) {
            return;
        }

        final DrawState state = acquireDrawState();
        if (MinifontGeometry.isShade(codePoint)) {
            state.drawShade(canvas, codePoint, left, top, right, bottom, color,
                blockFill && translucent);
            return;
        }

        state.begin(color, blockFill && translucent);
        state.drawGlyph(canvas, codePoint, left, top, right, bottom,
            Math.max(fontWidthPx, 1));
        state.end();
    }

    /**
     * Draw one rectangle for a run made entirely of the same shade glyph. Adjacent shade cells
     * share the same colour and alpha, so batching them is pixel-identical to one rect per cell
     * and removes a paint-state update per cell.
     */
    public static void drawShadeRun(Canvas canvas, int codePoint,
                                    int left, int top, int right, int bottom,
                                    int color, boolean srcAtop) {
        if (right <= left || bottom <= top) {
            return;
        }
        acquireDrawState().drawShade(canvas, codePoint, left, top, right, bottom, color, srcAtop);
    }

    /** One rectangle for a run made entirely of U+2588, avoiding a mask per cell. */
    public static void drawFullBlock(Canvas canvas, int left, int top, int right, int bottom,
                                     int color, boolean translucent) {
        if (right <= left || bottom <= top) {
            return;
        }
        acquireDrawState().drawFullBlock(canvas, left, top, right, bottom, color, translucent);
    }

    /** One shade rectangle. Changed colour, alpha and xfermode are applied; no reset is needed. */
    private static void drawShadeRect(DrawState state, Canvas canvas,
                                      int left, int top, int right, int bottom,
                                      int color, int alpha, boolean srcAtop) {
        if (!state.shadeColorSet || state.shadeColor != color) {
            state.shade.setColor(color);
            state.shadeColor = color;
            state.shadeColorSet = true;
            // setColor() already installed the colour's own alpha. Remember that instead of
            // invalidating it, so a full block (alpha == colour alpha) needs no setAlpha().
            state.shadeAlpha = color >>> 24;
        }
        if (state.shadeAlpha != alpha) {
            state.shade.setAlpha(alpha);
            state.shadeAlpha = alpha;
        }
        if (!state.shadeAtopSet || state.shadeAtop != srcAtop) {
            state.shade.setXfermode(srcAtop ? SRC_ATOP_XFERMODE : null);
            state.shadeAtop = srcAtop;
            state.shadeAtopSet = true;
        }
        canvas.drawRect(left, top, right, bottom, state.shade);
    }

    public static final class DrawState {
        private final Paint tint = new Paint();
        private final Paint shade = new Paint();
        /** M3: paint and shaders used only by the tiled repeated-glyph path. */
        private final Paint tiled = new Paint();
        private final Matrix tiledMatrix = new Matrix();
        /**
         * Small ring of recent (mask, BitmapShader) pairs. Rows can alternate between integer
         * cell heights (for example h and h+1 around fractional visual row pitches), which
         * changes the mask key on every row; keeping a few shaders avoids reallocating and
         * re-installing one on each tiled span. Each shader also tracks its own translation so
         * switching back to a recent mask needs no local-matrix call when the position matches.
         */
        private static final int TILED_SHADER_CACHE_SIZE = 4;
        private final Mask[] tiledMasks = new Mask[TILED_SHADER_CACHE_SIZE];
        private final BitmapShader[] tiledShaders =
            new BitmapShader[TILED_SHADER_CACHE_SIZE];
        private final int[] tiledMatrixLeft = new int[TILED_SHADER_CACHE_SIZE];
        private final int[] tiledMatrixTop = new int[TILED_SHADER_CACHE_SIZE];
        private final boolean[] tiledMatrixValid =
            new boolean[TILED_SHADER_CACHE_SIZE];
        private int tiledShaderIndex = -1;
        private int nextTiledShaderSlot;
        private int tiledColor;
        private boolean tiledColorSet;
        private boolean tiledAtop;
        private boolean tiledAtopSet;
        private int shadeColor;
        private int shadeAlpha = -1;
        private boolean shadeColorSet;
        private boolean shadeAtop;
        private boolean shadeAtopSet;
        /** Last xfermode applied to {@link #tint}; end() restores it to null (atop=false). */
        private boolean tintAtop;
        private boolean tintAtopSet;
        /** Last colour filter applied to {@link #tint}; end() invalidates it. */
        private int tintColor;
        private boolean tintColorSet;
        private final LruCache<Integer, PorterDuffColorFilter> colorFilters = new LruCache<>(256);
        /** Last tint filter, avoiding the synchronized LruCache for adjacent same-colour runs. */
        private PorterDuffColorFilter lastColorFilter;
        private int lastColorFilterColor;
        /**
         * Small direct-mapped colour-filter ring for alternating colours within a row, so
         * coloured box art does not box {@link Integer} and enter the synchronised LruCache on
         * every span. Collisions fall through to the LruCache and are safe because the entry
         * stores its colour.
         */
        private static final int COLOR_FILTER_RING_SIZE = 16;
        private final int[] colorFilterRingColors = new int[COLOR_FILTER_RING_SIZE];
        private final PorterDuffColorFilter[] colorFilterRing =
            new PorterDuffColorFilter[COLOR_FILTER_RING_SIZE];
        /**
         * Reused probe key for the shared mask cache. An LruCache lookup does not retain its key, so
         * mutating this object between lookups is safe. The immutable key stored by the cache is
         * allocated only on a miss.
         */
        private final MaskKey maskQuery = new MaskKey();
        /**
         * Masks recently used by this thread. Repeated box-drawing rows (for example a full row of
         * {@code ─}) hit {@link #lastMask}; mixed frames and patterns hit this small direct-mapped
         * ring instead of taking the synchronized shared-cache path for every cell. Masks are
         * immutable and keyed by all of their geometry inputs, so both layers are safe to reuse.
         */
        private static final int MASK_RING_SIZE = 32;
        private final Mask[] maskRing = new Mask[MASK_RING_SIZE];
        private Mask lastMask;

        private DrawState() {
            tint.setFilterBitmap(false);
            tint.setAntiAlias(false);
            tiled.setFilterBitmap(false);
            tiled.setAntiAlias(false);
            shade.setStyle(Paint.Style.FILL);
            shade.setAntiAlias(false);
        }

        /** Configure the tint for one run. Must be paired with {@link #end()}. */
        public void begin(int color, boolean srcAtop) {
            if (!tintColorSet || tintColor != color) {
                tint.setColorFilter(getColorFilter(color));
                tintColor = color;
                tintColorSet = true;
            }
            // Colour changes between spans must not repeat the same native setXfermode()
            // call; frame-level callers keep the mode active across rows.
            if (!tintAtopSet || tintAtop != srcAtop) {
                tint.setXfermode(srcAtop ? SRC_ATOP_XFERMODE : null);
                tintAtop = srcAtop;
                tintAtopSet = true;
            }
        }

        /** Draw a shade rectangle without a second ThreadLocal lookup. */
        public void drawShade(Canvas canvas, int codePoint,
                              int left, int top, int right, int bottom,
                              int color, boolean srcAtop) {
            if (right <= left || bottom <= top) {
                return;
            }
            final int colorAlpha = color >>> 24;
            final int alpha = MinifontGeometry.shadeAlpha(codePoint) * colorAlpha / 255;
            drawShadeRect(this, canvas, left, top, right, bottom, color, alpha, srcAtop);
        }

        /** Draw a full-block rectangle without a second ThreadLocal lookup. */
        public void drawFullBlock(Canvas canvas, int left, int top, int right, int bottom,
                                  int color, boolean translucent) {
            if (right <= left || bottom <= top) {
                return;
            }
            drawShadeRect(this, canvas, left, top, right, bottom, color, color >>> 24,
                translucent);
        }

        /** Draw one already-bounded local glyph using the tint configured by {@link #begin}. */
        public void drawGlyph(Canvas canvas, int codePoint,
                              int left, int top, int right, int bottom, int fontWidthPx) {
            if (right <= left || bottom <= top) {
                return;
            }
            if (MinifontGeometry.isBraille(codePoint)) {
                drawBrailleGlyph(canvas, codePoint, left, top, right, bottom, fontWidthPx);
                return;
            }
            drawCellGlyph(canvas, codePoint, left, top, right, bottom, fontWidthPx);
        }

        /**
         * Draw one bounded non-Braille local glyph. Callers that already routed Braille to
         * {@link #drawBrailleGlyph} skip the second Braille range check per cell.
         */
        public void drawCellGlyph(Canvas canvas, int codePoint,
                                  int left, int top, int right, int bottom, int fontWidthPx) {
            final int width = right - left;
            final int height = bottom - top;
            if (width <= 0 || height <= 0) {
                return;
            }
            final Mask mask = maskFor(codePoint, width, height, fontWidthPx);
            if (mask != null) {
                canvas.drawBitmap(mask.bitmap, left + mask.xOffset, top, tint);
            }
        }

        /**
         * Draw a repeated, non-Braille local glyph across contiguous cells using the frame's
         * precomputed integer column boundaries. The tint must already be configured with
         * {@link #begin(int, boolean)}. Rounded column boundaries along a linear grid yield at
         * most two distinct cell widths; keeping masks for those two widths avoids a mask-ring
         * lookup per cell on spans that cannot use the tiled shader because their widths
         * alternate.
         */
        public void drawRepeatedCellGlyph(Canvas canvas, int codePoint, int[] boundaries,
                                          int startColumn, int count, int top, int bottom,
                                          int fontWidthPx) {
            if (count <= 0 || bottom <= top) {
                return;
            }
            final int height = bottom - top;
            int cachedWidthA = -1;
            Mask cachedMaskA = null;
            int cachedWidthB = -1;
            Mask cachedMaskB = null;
            int left = boundaries[startColumn];
            for (int cell = 0; cell < count; cell++) {
                final int right = boundaries[startColumn + cell + 1];
                final int width = right - left;
                if (width > 0) {
                    final Mask mask;
                    if (width == cachedWidthA) {
                        mask = cachedMaskA;
                    } else if (width == cachedWidthB) {
                        mask = cachedMaskB;
                    } else {
                        mask = maskFor(codePoint, width, height, fontWidthPx);
                        if (cachedWidthA < 0) {
                            cachedWidthA = width;
                            cachedMaskA = mask;
                        } else if (cachedWidthB < 0) {
                            cachedWidthB = width;
                            cachedMaskB = mask;
                        } else {
                            // Defensive fallback for a non-linear boundary table.
                            cachedWidthB = cachedWidthA;
                            cachedMaskB = cachedMaskA;
                            cachedWidthA = width;
                            cachedMaskA = mask;
                        }
                    }
                    if (mask != null) {
                        canvas.drawBitmap(mask.bitmap, left + mask.xOffset, top, tint);
                    }
                }
                left = right;
            }
        }

        /**
         * Draw one Braille pattern at its natural cell proportions, centred in the cell.
         *
         * <p>{@code fontWidthPx} must be the natural advance. The cell may be a stretched
         * visual row that is much taller and wider than the font's line box; the dot box is
         * deliberately sized from the natural advance and not stretched with it, because a
         * spinner is ordinary text. This keeps the larger pre-regression glyph while the
         * box stays centred instead of following the stretched row.</p>
         */
        public void drawBrailleGlyph(Canvas canvas, int codePoint,
                                     int left, int top, int right, int bottom,
                                     int fontWidthPx) {
            final int cellWidth = right - left;
            final int cellHeight = bottom - top;
            final int boxWidth = MinifontGeometry.brailleBoxWidth(fontWidthPx, cellWidth);
            final int boxHeight = MinifontGeometry.brailleBoxHeight(fontWidthPx, cellHeight);
            if (boxWidth <= 0 || boxHeight <= 0) {
                return;
            }
            final int boxLeft = left + (cellWidth - boxWidth) / 2;
            final int boxTop = top + (cellHeight - boxHeight) / 2;
            final Mask mask = maskFor(codePoint, boxWidth, boxHeight, fontWidthPx);
            if (mask != null) {
                canvas.drawBitmap(mask.bitmap, boxLeft + mask.xOffset, boxTop, tint);
            }
        }

        /**
         * M3: draw {@code count} identical, equally-wide glyphs as one tiled rectangle.
         *
         * <p>The mask is an exact cell-sized alpha bitmap, so repeating it with a
         * {@link BitmapShader} produces the same pixels as {@code count} separate
         * {@code drawBitmap()} calls while paying one shader setup and one draw. Glyphs with
         * horizontal padding (diagonals) are rejected: their bitmap is wider than the cell and
         * cannot be tiled at the shared edge without changing the geometry. Braille cannot be
         * tiled either: its natural-sized, centred dot box is not a cell-sized mask. The caller
         * must route Braille to {@link #drawBrailleGlyph} instead of calling this method.</p>
         *
         * @return true when the span was drawn; false tells the caller to use the per-cell path
         */
        public boolean drawTiledGlyph(Canvas canvas, int codePoint,
                                      int left, int top, int right, int bottom,
                                      int cellWidth, int fontWidthPx,
                                      int color, boolean srcAtop) {
            if (!isGeometryValid(left, top, right, bottom, cellWidth)) {
                return false;
            }
            final Mask mask = maskFor(codePoint, cellWidth, bottom - top, fontWidthPx);
            if (!isTilable(mask, cellWidth)) {
                return false;
            }
            int shaderIndex = -1;
            for (int i = 0; i < TILED_SHADER_CACHE_SIZE; i++) {
                if (tiledMasks[i] == mask) {
                    shaderIndex = i;
                    break;
                }
            }
            boolean shaderCreated = false;
            if (shaderIndex < 0) {
                shaderIndex = nextTiledShaderSlot;
                nextTiledShaderSlot = (shaderIndex + 1) % TILED_SHADER_CACHE_SIZE;
                tiledMasks[shaderIndex] = mask;
                tiledShaders[shaderIndex] = new BitmapShader(mask.bitmap,
                    Shader.TileMode.REPEAT, Shader.TileMode.CLAMP);
                tiledMatrixValid[shaderIndex] = false;
                shaderCreated = true;
            }
            if (shaderCreated || shaderIndex != tiledShaderIndex) {
                tiledShaderIndex = shaderIndex;
                tiled.setShader(tiledShaders[shaderIndex]);
            }
            if (!tiledColorSet || tiledColor != color) {
                tiled.setColorFilter(getColorFilter(color));
                tiledColor = color;
                tiledColorSet = true;
            }
            if (!tiledAtopSet || tiledAtop != srcAtop) {
                tiled.setXfermode(srcAtop ? SRC_ATOP_XFERMODE : null);
                tiledAtop = srcAtop;
                tiledAtopSet = true;
            }
            if (!tiledMatrixValid[shaderIndex] || tiledMatrixLeft[shaderIndex] != left
                    || tiledMatrixTop[shaderIndex] != top) {
                tiledMatrix.setTranslate(left, top);
                tiledShaders[shaderIndex].setLocalMatrix(tiledMatrix);
                tiledMatrixLeft[shaderIndex] = left;
                tiledMatrixTop[shaderIndex] = top;
                tiledMatrixValid[shaderIndex] = true;
            }
            canvas.drawRect(left, top, right, bottom, tiled);
            return true;
        }

        private static boolean isGeometryValid(int left, int top, int right, int bottom,
                                               int cellWidth) {
            return right > left && bottom > top && cellWidth > 0;
        }

        private static boolean isTilable(Mask mask, int cellWidth) {
            return mask != null && mask.xOffset == 0 && mask.bitmap.getWidth() == cellWidth;
        }

        private Mask maskFor(int codePoint, int width, int height, int fontWidthPx) {
            if (lastMask != null && lastMask.matches(codePoint, width, height, fontWidthPx)) {
                return lastMask;
            }
            final int slot = maskSlot(codePoint, width, height, fontWidthPx);
            final Mask recent = maskRing[slot];
            if (recent != null && recent.matches(codePoint, width, height, fontWidthPx)) {
                lastMask = recent;
                return recent;
            }
            final Mask mask = getMask(this, codePoint, width, height, fontWidthPx);
            if (mask != null) {
                maskRing[slot] = mask;
                lastMask = mask;
            }
            return mask;
        }

        /** Direct-mapped slot; the geometry is nearly constant within a run, so the code point dominates. */
        private static int maskSlot(int codePoint, int width, int height, int fontWidthPx) {
            int hash = codePoint;
            hash = 31 * hash + width;
            hash = 31 * hash + height;
            hash = 31 * hash + fontWidthPx;
            return hash & (MASK_RING_SIZE - 1);
        }

        /** Clear the tint so a later standalone draw cannot inherit this run's colour/mode. */
        public void end() {
            if (tintAtop) {
                tint.setXfermode(null);
                tintAtop = false;
            }
            if (tintColorSet) {
                tint.setColorFilter(null);
                tintColorSet = false;
            }
        }

        private ColorFilter getColorFilter(int color) {
            if (lastColorFilter != null && lastColorFilterColor == color) {
                return lastColorFilter;
            }
            final int slot = (color ^ (color >>> 16)) & (COLOR_FILTER_RING_SIZE - 1);
            PorterDuffColorFilter filter = colorFilterRing[slot];
            if (filter == null || colorFilterRingColors[slot] != color) {
                filter = colorFilters.get(color);
                if (filter == null) {
                    filter = new PorterDuffColorFilter(color, PorterDuff.Mode.SRC_IN);
                    colorFilters.put(color, filter);
                }
                colorFilterRingColors[slot] = color;
                colorFilterRing[slot] = filter;
            }
            lastColorFilter = filter;
            lastColorFilterColor = color;
            return filter;
        }
    }

    private static Mask getMask(DrawState state, int codePoint, int width, int height,
                                int fontWidthPx) {
        if (width <= 0 || height <= 0) {
            return null;
        }
        final MaskKey query = state.maskQuery;
        query.set(codePoint, width, height, fontWidthPx);
        Mask mask = MASK_CACHE.get(query);
        if (mask != null) {
            return mask;
        }

        if (!MinifontGeometry.isLocalGraphic(codePoint)) {
            return null;
        }
        final int light = MinifontGeometry.lightWidth(fontWidthPx);
        final int heavy = MinifontGeometry.heavyWidth(codePoint, fontWidthPx);
        final int xPad = isDiagonal(codePoint) ? (light + 1) / 2 : 0;
        final Bitmap bitmap = Bitmap.createBitmap(width + 2 * xPad, height,
            Bitmap.Config.ALPHA_8);
        final Canvas canvas = new Canvas(bitmap);
        final Paint paint = new Paint();
        paint.setColor(WHITE);
        paint.setStyle(Paint.Style.FILL);
        paint.setAntiAlias(false);

        final int x = xPad;
        if (!drawLocalGraphic(canvas, codePoint, x, 0, width, height, fontWidthPx,
                light, heavy, paint)) {
            return null;
        }

        mask = new Mask(bitmap, -xPad, codePoint, width, height, fontWidthPx);
        MASK_CACHE.put(new MaskKey(codePoint, width, height, fontWidthPx), mask);
        return mask;
    }

    /** @return {@code false} when the code point has no local drawing routine. */
    private static boolean drawLocalGraphic(Canvas canvas, int codePoint, int x, int y,
                                            int width, int height, int fontWidthPx,
                                            int light, int heavy, Paint paint) {
        if (isDash(codePoint)) {
            drawDashBox(canvas, codePoint, x, y, width, height, light, heavy, paint);
        } else if (isArc(codePoint)) {
            drawArc(canvas, codePoint, x, y, width, height, fontWidthPx, light, heavy, paint);
        } else if (isDiagonal(codePoint)) {
            drawDiagonal(canvas, codePoint, x, y, width, height, light, paint);
        } else if (MinifontGeometry.isVerticalBoxLine(codePoint)) {
            drawVerticalBoxLine(canvas, codePoint, x, y, width, height, light, paint);
        } else if (MinifontGeometry.isScanline(codePoint)) {
            drawScanline(canvas, codePoint, x, y, width, height, light, paint);
        } else if (MinifontGeometry.isTriangle(codePoint)) {
            drawTriangle(canvas, codePoint, x, y, width, height, paint);
        } else if (MinifontGeometry.isTriangleOutline(codePoint)) {
            drawTriangleOutline(canvas, codePoint, x, y, width, height, light, paint);
        } else if (MinifontGeometry.isLegacyComputing(codePoint)) {
            drawLegacyComputing(canvas, codePoint, x, y, width, height, light, heavy, paint);
        } else if (MinifontGeometry.isLegacyComputingSupplement(codePoint)) {
            drawLegacyComputingSupplement(canvas, codePoint, x, y, width, height, light, heavy,
                paint);
        } else if (MinifontGeometry.isPowerline(codePoint)) {
            drawPowerline(canvas, codePoint, x, y, width, height, light, paint);
        } else if (MinifontGeometry.isBranch(codePoint)) {
            drawBranch(canvas, codePoint, x, y, width, height, light, paint);
        } else if (MinifontGeometry.isBraille(codePoint)) {
            drawBraille(canvas, codePoint, x, y, width, height, fontWidthPx, paint);
        } else if (MinifontGeometry.isBoxDrawing(codePoint)) {
            drawBoxGlyph(canvas, codePoint, x, y, width, height, light, heavy, paint);
        } else if (MinifontGeometry.isBlockElement(codePoint)) {
            drawBlockElement(canvas, codePoint, x, y, width, height, paint);
        } else {
            return false;
        }
        return true;
    }

    private static boolean isDash(int codePoint) {
        return codePoint >= 0x2504 && codePoint <= 0x250B
            || codePoint >= 0x254C && codePoint <= 0x254F;
    }

    private static boolean isArc(int codePoint) {
        return codePoint >= 0x256D && codePoint <= 0x2570;
    }

    private static boolean isDiagonal(int codePoint) {
        return codePoint >= 0x2571 && codePoint <= 0x2573
            || MinifontGeometry.isPowerlineDiagonal(codePoint);
    }

    private static void drawBoxGlyph(Canvas canvas, int codePoint, int x, int y,
                                     int width, int height, int light, int heavy, Paint paint) {
        final int[] rows = BoxDrawingTable.rows(codePoint);
        if (rows == null) {
            return;
        }

        final int[] xb = MinifontGeometry.boxBoundaries(width, light, heavy);
        final int[] yb = MinifontGeometry.boxBoundaries(height, light, heavy);
        for (int r = 0; r < 5; r++) {
            final int rowBits = rows[r];
            if (rowBits == 0) {
                continue;
            }
            final int y0 = y + yb[r];
            final int y1 = y + yb[r + 1];
            if (y1 <= y0) {
                continue;
            }
            for (int col = 0; col < 5; col++) {
                if ((rowBits & (1 << (4 - col))) == 0) {
                    continue;
                }
                final int x0 = x + xb[col];
                final int x1 = x + xb[col + 1];
                if (x1 > x0) {
                    canvas.drawRect(x0, y0, x1, y1, paint);
                }
            }
        }
    }

    private static void drawVerticalBoxLine(Canvas canvas, int codePoint, int x, int y,
                                            int width, int height, int light, Paint paint) {
        if (codePoint == 0x23B8) {
            canvas.drawRect(x, y, x + light, y + height, paint);
        } else {
            canvas.drawRect(x + width - light, y, x + width, y + height, paint);
        }
    }

    private static void drawScanline(Canvas canvas, int codePoint, int x, int y,
                                     int width, int height, int light, Paint paint) {
        final int value = codePoint == 0x23BA ? 1
            : codePoint == 0x23BB ? 3
            : codePoint == 0x23BC ? 7
            : 9;
        final int scanlineY = MinifontGeometry.scanlineY(value, height, light);
        canvas.drawRect(x, y + scanlineY, x + width, y + scanlineY + light, paint);
    }

    private static void drawTriangle(Canvas canvas, int codePoint, int x, int y,
                                     int width, int height, Paint paint) {
        final Path path = new Path();
        switch (codePoint) {
            case 0x25E2:
                path.moveTo(x, y + height);
                path.lineTo(x + width, y);
                path.lineTo(x + width, y + height);
                break;
            case 0x25E3:
                path.moveTo(x, y);
                path.lineTo(x + width, y + height);
                path.lineTo(x, y + height);
                break;
            case 0x25E4:
                path.moveTo(x, y);
                path.lineTo(x + width, y);
                path.lineTo(x, y + height);
                break;
            default:
                path.moveTo(x, y);
                path.lineTo(x + width, y);
                path.lineTo(x + width, y + height);
                break;
        }
        path.close();
        paint.setAntiAlias(true);
        canvas.drawPath(path, paint);
        paint.setAntiAlias(false);
    }

    /**
     * Draw an outline corner triangle following Ghostty geometric_shapes.zig.
     *
     * <p>Ghostty strokes an inset copy of the triangle path with width {@code light}, which is
     * the same as a stroke of width {@code 2 * light} on the original path clipped to the
     * triangle interior. The triangle vertices stay exactly on the cell edges so the outline
     * joins its filled siblings without gaps.</p>
     */
    private static void drawTriangleOutline(Canvas canvas, int codePoint, int x, int y,
                                            int width, int height, int light, Paint paint) {
        final Path path = new Path();
        switch (codePoint) {
            case 0x25F8: // upper left
                path.moveTo(x, y);
                path.lineTo(x, y + height);
                path.lineTo(x + width, y);
                break;
            case 0x25F9: // upper right
                path.moveTo(x, y);
                path.lineTo(x + width, y + height);
                path.lineTo(x + width, y);
                break;
            case 0x25FA: // lower left
                path.moveTo(x, y);
                path.lineTo(x, y + height);
                path.lineTo(x + width, y + height);
                break;
            default: // 0x25FF, lower right
                path.moveTo(x, y + height);
                path.lineTo(x + width, y + height);
                path.lineTo(x + width, y);
                break;
        }
        path.close();
        canvas.save();
        canvas.clipPath(path);
        paint.setAntiAlias(true);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeCap(Paint.Cap.BUTT);
        paint.setStrokeJoin(Paint.Join.MITER);
        paint.setStrokeWidth(light * 2f);
        canvas.drawPath(path, paint);
        canvas.restore();
        paint.setStyle(Paint.Style.FILL);
        paint.setAntiAlias(false);
    }

    private static final int BLOCK_LEFT = 0;
    private static final int BLOCK_RIGHT = 1;
    private static final int BLOCK_CENTER = 2;
    private static final int BLOCK_TOP = 0;
    private static final int BLOCK_BOTTOM = 1;
    private static final int BLOCK_MIDDLE = 2;
    private static final int SHADE_MEDIUM = 0x80;

    /**
     * Precomputed SmoothMosaic bitmasks for U+1FB3C..U+1FB67, transcribed from Ghostty's
     * hand-written 4x3 pattern table in {@code symbols_for_legacy_computing.zig}. Bit order
     * matches the Zig packed struct: tl, ul, ll, bl, bc, br, lr, ur, tr, tc.
     */
    private static final int[] LEGACY_SMOOTH_MOSAIC = {
        0x01C, 0x02C, 0x01A, 0x02A, 0x019, 0x32A, 0x12A, 0x32C,
        0x12C, 0x328, 0x0AC, 0x070, 0x068, 0x0B0, 0x0A8, 0x130,
        0x2A9, 0x0A9, 0x269, 0x069, 0x229, 0x06A, 0x135, 0x125,
        0x133, 0x123, 0x131, 0x203, 0x103, 0x205, 0x105, 0x209,
        0x185, 0x159, 0x149, 0x199, 0x189, 0x119, 0x380, 0x181,
        0x340, 0x141, 0x320, 0x143,
    };

    /**
     * Draw the ported Symbols for Legacy Computing glyphs (supplementary plane) following
     * Ghostty {@code font/sprite/draw/symbols_for_legacy_computing.zig}. The renderer
     * decodes a surrogate pair into one supplementary code point before calling here.
     */
    private static void drawLegacyComputing(Canvas canvas, int codePoint, int x, int y,
                                            int width, int height, int light, int heavy,
                                            Paint paint) {
        if (codePoint >= MinifontGeometry.LEGACY_SEXTANT_START
                && codePoint <= MinifontGeometry.LEGACY_SEXTANT_END) {
            final int index = codePoint - MinifontGeometry.LEGACY_SEXTANT_START;
            // Ghostty packs six booleans in the low bits of this counter; blocks are skipped
            // every 20 values, hence the index/20 adjustment.
            final int sextant = index + index / 20 + 1;
            if ((sextant & 1) != 0) {
                fillFraction(canvas, x, y, width, height, 0, 1, 2, 0, 1, 3, paint);
            }
            if ((sextant & 2) != 0) {
                fillFraction(canvas, x, y, width, height, 1, 2, 2, 0, 1, 3, paint);
            }
            if ((sextant & 4) != 0) {
                fillFraction(canvas, x, y, width, height, 0, 1, 2, 1, 2, 3, paint);
            }
            if ((sextant & 8) != 0) {
                fillFraction(canvas, x, y, width, height, 1, 2, 2, 1, 2, 3, paint);
            }
            if ((sextant & 16) != 0) {
                fillFraction(canvas, x, y, width, height, 0, 1, 2, 2, 3, 3, paint);
            }
            if ((sextant & 32) != 0) {
                fillFraction(canvas, x, y, width, height, 1, 2, 2, 2, 3, 3, paint);
            }
            return;
        }
        if (codePoint >= MinifontGeometry.LEGACY_SMOOTH_MOSAIC_START
                && codePoint <= MinifontGeometry.LEGACY_SMOOTH_MOSAIC_END) {
            drawLegacySmoothMosaic(canvas, codePoint, x, y, width, height, paint);
            return;
        }
        if (codePoint >= MinifontGeometry.LEGACY_EDGE_TRIANGLE_START
                && codePoint <= MinifontGeometry.LEGACY_EDGE_TRIANGLE_END) {
            final boolean inverted = codePoint <= 0x1FB6B;
            final int edge = inverted
                ? codePoint - MinifontGeometry.LEGACY_EDGE_TRIANGLE_START
                : codePoint - 0x1FB6C;
            drawLegacyEdgeTriangle(canvas, edge, inverted, x, y, width, height, paint);
            return;
        }
        if (codePoint >= MinifontGeometry.LEGACY_VERTICAL_EIGHTH_START
                && codePoint <= MinifontGeometry.LEGACY_VERTICAL_EIGHTH_END) {
            final int n = codePoint + 1 - MinifontGeometry.LEGACY_VERTICAL_EIGHTH_START;
            fillFraction(canvas, x, y, width, height, n, n + 1, 8, 0, 8, 8, paint);
            return;
        }
        if (codePoint >= MinifontGeometry.LEGACY_HORIZONTAL_EIGHTH_START
                && codePoint <= MinifontGeometry.LEGACY_HORIZONTAL_EIGHTH_END) {
            final int n = codePoint + 1 - MinifontGeometry.LEGACY_HORIZONTAL_EIGHTH_START;
            fillFraction(canvas, x, y, width, height, 0, 8, 8, n, n + 1, 8, paint);
            return;
        }
        if (codePoint >= MinifontGeometry.LEGACY_BLOCK_START
                && codePoint <= MinifontGeometry.LEGACY_BLOCK_END) {
            drawLegacyBlock(canvas, codePoint, x, y, width, height, paint);
            return;
        }
        if (codePoint >= MinifontGeometry.LEGACY_DIAGONAL_FILL_START
                && codePoint <= MinifontGeometry.LEGACY_DIAGONAL_FILL_END) {
            drawLegacyDiagonalFill(canvas, codePoint == 0x1FB98, x, y, width, height,
                light, paint);
            return;
        }
        if (codePoint >= MinifontGeometry.LEGACY_TRIANGLE_START
                && codePoint <= MinifontGeometry.LEGACY_TRIANGLE_END) {
            drawLegacyTriangleSet(canvas, codePoint, x, y, width, height, paint);
            return;
        }
        if (codePoint >= MinifontGeometry.LEGACY_CORNER_DIAGONAL_START
                && codePoint <= MinifontGeometry.LEGACY_CORNER_DIAGONAL_END) {
            drawLegacyCornerDiagonals(canvas, codePoint, x, y, width, height, light, false,
                paint);
            return;
        }
        if (codePoint == MinifontGeometry.LEGACY_HEAVY_VERTICAL_LIGHT_HORIZONTAL) {
            drawBoxGlyph(canvas, 0x2542, x, y, width, height, light, heavy, paint);
            return;
        }
        if (codePoint >= MinifontGeometry.LEGACY_INVERTED_START
                && codePoint <= MinifontGeometry.LEGACY_INVERTED_END) {
            drawLegacyInverted(canvas, codePoint, x, y, width, height, light, paint);
            return;
        }
        if (codePoint >= MinifontGeometry.LEGACY_LEFT_BLOCK_START
                && codePoint <= MinifontGeometry.LEGACY_LEFT_BLOCK_END) {
            fillBlock(canvas, x, y, width, height, BLOCK_LEFT, BLOCK_MIDDLE,
                codePoint == 0x1FBCE ? 2.0 / 3.0 : 1.0 / 3.0, 1.0, 255, paint);
            return;
        }
        if (codePoint >= MinifontGeometry.LEGACY_CELL_DIAGONAL_START
                && codePoint <= MinifontGeometry.LEGACY_CELL_DIAGONAL_END) {
            drawLegacyCellDiagonals(canvas, codePoint, x, y, width, height, light, paint);
            return;
        }
        if (codePoint >= MinifontGeometry.LEGACY_CIRCLE_BLOCK_START
                && codePoint <= MinifontGeometry.LEGACY_CIRCLE_BLOCK_END) {
            drawLegacyCircleOrBlock(canvas, codePoint, x, y, width, height, light, paint);
        }
    }

    /** U+1FB3C..U+1FB67: smooth mosaics drawn as a 10-vertex polygon. */
    private static void drawLegacySmoothMosaic(Canvas canvas, int codePoint, int x, int y,
                                               int width, int height, Paint paint) {
        final int mosaic = LEGACY_SMOOTH_MOSAIC[
            codePoint - MinifontGeometry.LEGACY_SMOOTH_MOSAIC_START];
        final float left = x;
        final float right = x + width;
        final float top = y;
        final float bottom = y + height;
        final float upper = y + (float) (height / 3.0);
        final float lower = y + (float) (height * 2.0 / 3.0);
        final float center = x + width / 2f;
        final Path path = new Path();
        boolean started = false;
        // Vertex order matches the sequence of path.lineTo() calls in Ghostty's
        // draw1FB3C_1FB67(); Android's Path needs an explicit moveTo for the first vertex.
        for (int bit = 0; bit < 10; bit++) {
            if ((mosaic & (1 << bit)) == 0) {
                continue;
            }
            final float px;
            final float py;
            switch (bit) {
                case 0: px = left; py = top; break;
                case 1: px = left; py = upper; break;
                case 2: px = left; py = lower; break;
                case 3: px = left; py = bottom; break;
                case 4: px = center; py = bottom; break;
                case 5: px = right; py = bottom; break;
                case 6: px = right; py = lower; break;
                case 7: px = right; py = upper; break;
                case 8: px = right; py = top; break;
                default: px = center; py = top; break;
            }
            if (!started) {
                path.moveTo(px, py);
                started = true;
            } else {
                path.lineTo(px, py);
            }
        }
        if (!started) {
            return;
        }
        path.close();
        paint.setAntiAlias(true);
        canvas.drawPath(path, paint);
        paint.setAntiAlias(false);
    }

    /** Fill an aligned block using Ghostty block.block()'s rounded width/height. */
    private static void fillBlock(Canvas canvas, int x, int y, int width, int height,
                                  int horizontal, int vertical,
                                  double widthFraction, double heightFraction,
                                  int alpha, Paint paint) {
        final int w = (int) Math.round(width * widthFraction);
        final int h = (int) Math.round(height * heightFraction);
        if (w <= 0 || h <= 0) {
            return;
        }
        final int bx = horizontal == BLOCK_LEFT ? x
            : horizontal == BLOCK_RIGHT ? x + width - w
            : x + (width - w) / 2;
        final int by = vertical == BLOCK_TOP ? y
            : vertical == BLOCK_BOTTOM ? y + height - h
            : y + (height - h) / 2;
        if (alpha != 255) {
            paint.setAlpha(alpha);
        }
        if (w > 0 && h > 0) {
            canvas.drawRect(bx, by, bx + w, by + h, paint);
        }
        if (alpha != 255) {
            paint.setAlpha(255);
        }
    }

    /** U+1FB7C..U+1FB97: mixed eighth blocks, quarter blocks, shades and checkerboards. */
    private static void drawLegacyBlock(Canvas canvas, int codePoint, int x, int y,
                                        int width, int height, Paint paint) {
        final double eighth = 1.0 / 8.0;
        switch (codePoint) {
            case 0x1FB7C:
                fillBlock(canvas, x, y, width, height, BLOCK_LEFT, BLOCK_MIDDLE, eighth, 1, 255, paint);
                fillBlock(canvas, x, y, width, height, BLOCK_CENTER, BLOCK_BOTTOM, 1, eighth, 255, paint);
                break;
            case 0x1FB7D:
                fillBlock(canvas, x, y, width, height, BLOCK_LEFT, BLOCK_MIDDLE, eighth, 1, 255, paint);
                fillBlock(canvas, x, y, width, height, BLOCK_CENTER, BLOCK_TOP, 1, eighth, 255, paint);
                break;
            case 0x1FB7E:
                fillBlock(canvas, x, y, width, height, BLOCK_RIGHT, BLOCK_MIDDLE, eighth, 1, 255, paint);
                fillBlock(canvas, x, y, width, height, BLOCK_CENTER, BLOCK_TOP, 1, eighth, 255, paint);
                break;
            case 0x1FB7F:
                fillBlock(canvas, x, y, width, height, BLOCK_RIGHT, BLOCK_MIDDLE, eighth, 1, 255, paint);
                fillBlock(canvas, x, y, width, height, BLOCK_CENTER, BLOCK_BOTTOM, 1, eighth, 255, paint);
                break;
            case 0x1FB80:
                fillBlock(canvas, x, y, width, height, BLOCK_CENTER, BLOCK_TOP, 1, eighth, 255, paint);
                fillBlock(canvas, x, y, width, height, BLOCK_CENTER, BLOCK_BOTTOM, 1, eighth, 255, paint);
                break;
            case 0x1FB81:
                fillFraction(canvas, x, y, width, height, 0, 8, 8, 0, 1, 8, paint);
                fillFraction(canvas, x, y, width, height, 0, 8, 8, 2, 3, 8, paint);
                fillFraction(canvas, x, y, width, height, 0, 8, 8, 4, 5, 8, paint);
                fillFraction(canvas, x, y, width, height, 0, 8, 8, 7, 8, 8, paint);
                break;
            case 0x1FB82:
                fillBlock(canvas, x, y, width, height, BLOCK_CENTER, BLOCK_TOP, 1, 0.25, 255, paint);
                break;
            case 0x1FB83:
                fillBlock(canvas, x, y, width, height, BLOCK_CENTER, BLOCK_TOP, 1, 0.375, 255, paint);
                break;
            case 0x1FB84:
                fillBlock(canvas, x, y, width, height, BLOCK_CENTER, BLOCK_TOP, 1, 0.625, 255, paint);
                break;
            case 0x1FB85:
                fillBlock(canvas, x, y, width, height, BLOCK_CENTER, BLOCK_TOP, 1, 0.75, 255, paint);
                break;
            case 0x1FB86:
                fillBlock(canvas, x, y, width, height, BLOCK_CENTER, BLOCK_TOP, 1, 0.875, 255, paint);
                break;
            case 0x1FB87:
                fillBlock(canvas, x, y, width, height, BLOCK_RIGHT, BLOCK_MIDDLE, 0.25, 1, 255, paint);
                break;
            case 0x1FB88:
                fillBlock(canvas, x, y, width, height, BLOCK_RIGHT, BLOCK_MIDDLE, 0.375, 1, 255, paint);
                break;
            case 0x1FB89:
                fillBlock(canvas, x, y, width, height, BLOCK_RIGHT, BLOCK_MIDDLE, 0.625, 1, 255, paint);
                break;
            case 0x1FB8A:
                fillBlock(canvas, x, y, width, height, BLOCK_RIGHT, BLOCK_MIDDLE, 0.75, 1, 255, paint);
                break;
            case 0x1FB8B:
                fillBlock(canvas, x, y, width, height, BLOCK_RIGHT, BLOCK_MIDDLE, 0.875, 1, 255, paint);
                break;
            case 0x1FB8C:
                fillBlock(canvas, x, y, width, height, BLOCK_LEFT, BLOCK_MIDDLE, 0.5, 1, SHADE_MEDIUM, paint);
                break;
            case 0x1FB8D:
                fillBlock(canvas, x, y, width, height, BLOCK_RIGHT, BLOCK_MIDDLE, 0.5, 1, SHADE_MEDIUM, paint);
                break;
            case 0x1FB8E:
                fillBlock(canvas, x, y, width, height, BLOCK_CENTER, BLOCK_TOP, 1, 0.5, SHADE_MEDIUM, paint);
                break;
            case 0x1FB8F:
                fillBlock(canvas, x, y, width, height, BLOCK_CENTER, BLOCK_BOTTOM, 1, 0.5, SHADE_MEDIUM, paint);
                break;
            case 0x1FB90:
                fillBlock(canvas, x, y, width, height, BLOCK_CENTER, BLOCK_MIDDLE, 1, 1, SHADE_MEDIUM, paint);
                break;
            case 0x1FB91:
                fillBlock(canvas, x, y, width, height, BLOCK_CENTER, BLOCK_MIDDLE, 1, 1, SHADE_MEDIUM, paint);
                fillBlock(canvas, x, y, width, height, BLOCK_CENTER, BLOCK_TOP, 1, 0.5, 255, paint);
                break;
            case 0x1FB92:
                fillBlock(canvas, x, y, width, height, BLOCK_CENTER, BLOCK_MIDDLE, 1, 1, SHADE_MEDIUM, paint);
                fillBlock(canvas, x, y, width, height, BLOCK_CENTER, BLOCK_BOTTOM, 1, 0.5, 255, paint);
                break;
            case 0x1FB93:
                // Unallocated hole in Unicode; Ghostty renders it as an empty glyph.
                break;
            case 0x1FB94:
                fillBlock(canvas, x, y, width, height, BLOCK_CENTER, BLOCK_MIDDLE, 1, 1, SHADE_MEDIUM, paint);
                fillBlock(canvas, x, y, width, height, BLOCK_RIGHT, BLOCK_MIDDLE, 0.5, 1, 255, paint);
                break;
            case 0x1FB95:
                drawLegacyCheckerboard(canvas, x, y, width, height, 0, paint);
                break;
            case 0x1FB96:
                drawLegacyCheckerboard(canvas, x, y, width, height, 1, paint);
                break;
            default: { // 0x1FB97
                canvas.drawRect(x, y + height / 4, x + width, y + (2 * height) / 4, paint);
                canvas.drawRect(x, y + (3 * height) / 4, x + width, y + height, paint);
                break;
            }
        }
    }

    private static void drawLegacyCheckerboard(Canvas canvas, int x, int y,
                                               int width, int height, int parity,
                                               Paint paint) {
        final int ySize = Math.max(1, (int) Math.round(4.0 * height / width));
        for (int cx = 0; cx < 4; cx++) {
            final int x0 = x + width * cx / 4;
            final int x1 = x + width * (cx + 1) / 4;
            if (x1 <= x0) {
                continue;
            }
            for (int cy = 0; cy < ySize; cy++) {
                if (((cx + cy) & 1) != parity) {
                    continue;
                }
                final int y0 = y + height * cy / ySize;
                final int y1 = y + height * (cy + 1) / ySize;
                if (y1 > y0) {
                    canvas.drawRect(x0, y0, x1, y1, paint);
                }
            }
        }
    }

    /** U+1FB98/U+1FB99: diagonal hatch fills. */
    private static void drawLegacyDiagonalFill(Canvas canvas, boolean upperLeftToLowerRight,
                                               int x, int y, int width, int height,
                                               int light, Paint paint) {
        int lineCount = width / (2 * Math.max(1, light));
        if (lineCount <= 0) {
            lineCount = 1;
        }
        final float stride = Math.round(width / (double) lineCount);
        paint.setAntiAlias(true);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeCap(Paint.Cap.BUTT);
        paint.setStrokeWidth(light);
        for (int i = -lineCount; i <= lineCount; i++) {
            final float dx = i * stride;
            if (upperLeftToLowerRight) {
                canvas.drawLine(x + dx, y, x + width + dx, y + height, paint);
            } else {
                canvas.drawLine(x + width + dx, y, x + dx, y + height, paint);
            }
        }
        paint.setStyle(Paint.Style.FILL);
        paint.setAntiAlias(false);
    }

    /** U+1FB9A..U+1FB9F: paired edge triangles and translucent corner triangles. */
    private static void drawLegacyTriangleSet(Canvas canvas, int codePoint, int x, int y,
                                              int width, int height, Paint paint) {
        switch (codePoint) {
            case 0x1FB9A:
                drawLegacyEdgeTriangle(canvas, 1, false, x, y, width, height, paint);
                drawLegacyEdgeTriangle(canvas, 3, false, x, y, width, height, paint);
                break;
            case 0x1FB9B:
                drawLegacyEdgeTriangle(canvas, 0, false, x, y, width, height, paint);
                drawLegacyEdgeTriangle(canvas, 2, false, x, y, width, height, paint);
                break;
            default: {
                final int corner = codePoint - 0x1FB9C;
                final Path path = new Path();
                switch (corner) {
                    case 0: // tl
                        path.moveTo(x, y);
                        path.lineTo(x, y + height);
                        path.lineTo(x + width, y);
                        break;
                    case 1: // tr
                        path.moveTo(x, y);
                        path.lineTo(x + width, y + height);
                        path.lineTo(x + width, y);
                        break;
                    case 2: // br
                        path.moveTo(x, y + height);
                        path.lineTo(x + width, y + height);
                        path.lineTo(x + width, y);
                        break;
                    default: // bl
                        path.moveTo(x, y);
                        path.lineTo(x, y + height);
                        path.lineTo(x + width, y + height);
                        break;
                }
                path.close();
                paint.setAlpha(SHADE_MEDIUM);
                paint.setAntiAlias(true);
                canvas.drawPath(path, paint);
                paint.setAntiAlias(false);
                paint.setAlpha(255);
                break;
            }
        }
    }

    /** Corner-to-centre light diagonal strokes for U+1FBA0..U+1FBAE (and inverted shapes). */
    private static void drawLegacyCornerDiagonals(Canvas canvas, int codePoint, int x, int y,
                                                  int width, int height, int light,
                                                  boolean clear, Paint paint) {
        final int flags;
        switch (codePoint) {
            case 0x1FBA0: flags = 1; break; // tl
            case 0x1FBA1: flags = 2; break; // tr
            case 0x1FBA2: flags = 4; break; // bl
            case 0x1FBA3: flags = 8; break; // br
            case 0x1FBA4: flags = 5; break; // tl + bl
            case 0x1FBA5: flags = 10; break; // tr + br
            case 0x1FBA6: flags = 12; break; // bl + br
            case 0x1FBA7: flags = 3; break; // tl + tr
            case 0x1FBA8: flags = 9; break; // tl + br
            case 0x1FBA9: flags = 6; break; // tr + bl
            case 0x1FBAA: flags = 14; break; // tr + bl + br
            case 0x1FBAB: flags = 13; break; // tl + bl + br
            case 0x1FBAC: flags = 11; break; // tl + tr + br
            case 0x1FBAD: flags = 7; break; // tl + tr + bl
            default: flags = 15; break; // all
        }
        final float centerX = x + (width / 2 + width % 2);
        final float centerY = y + (height / 2 + height % 2);
        paint.setAntiAlias(true);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeCap(Paint.Cap.BUTT);
        paint.setStrokeWidth(light);
        if (clear) {
            paint.setXfermode(CLEAR_XFERMODE);
        }
        if ((flags & 1) != 0) {
            canvas.drawLine(centerX, y, x, centerY, paint);
        }
        if ((flags & 2) != 0) {
            canvas.drawLine(centerX, y, x + width, centerY, paint);
        }
        if ((flags & 4) != 0) {
            canvas.drawLine(centerX, y + height, x, centerY, paint);
        }
        if ((flags & 8) != 0) {
            canvas.drawLine(centerX, y + height, x + width, centerY, paint);
        }
        if (clear) {
            paint.setXfermode(null);
        }
        paint.setStyle(Paint.Style.FILL);
        paint.setAntiAlias(false);
    }

    /** U+1FBBD..U+1FBBF: full cell minus a light diagonal stroke. */
    private static void drawLegacyInverted(Canvas canvas, int codePoint, int x, int y,
                                           int width, int height, int light, Paint paint) {
        canvas.drawRect(x, y, x + width, y + height, paint);
        if (codePoint == 0x1FBBD) {
            final double slopeX = Math.min(1.0, width / (double) height);
            final double slopeY = Math.min(1.0, height / (double) width);
            paint.setAntiAlias(true);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.BUTT);
            paint.setStrokeWidth(light);
            paint.setXfermode(CLEAR_XFERMODE);
            canvas.drawLine((float) (x + width + 0.5 * slopeX), (float) (y - 0.5 * slopeY),
                (float) (x - 0.5 * slopeX), (float) (y + height + 0.5 * slopeY), paint);
            canvas.drawLine((float) (x - 0.5 * slopeX), (float) (y - 0.5 * slopeY),
                (float) (x + width + 0.5 * slopeX), (float) (y + height + 0.5 * slopeY), paint);
            paint.setXfermode(null);
            paint.setStyle(Paint.Style.FILL);
            paint.setAntiAlias(false);
        } else {
            drawLegacyCornerDiagonals(canvas, codePoint == 0x1FBBE ? 0x1FBA3 : 0x1FBAE,
                x, y, width, height, light, true, paint);
        }
    }

    /** U+1FBD0..U+1FBDF: single and paired cell diagonals. */
    private static void drawLegacyCellDiagonals(Canvas canvas, int codePoint, int x, int y,
                                                int width, int height, int light,
                                                Paint paint) {
        final float left = x;
        final float right = x + width;
        final float top = y;
        final float bottom = y + height;
        final float centerX = x + width / 2f;
        final float centerY = y + height / 2f;
        paint.setAntiAlias(true);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeCap(Paint.Cap.BUTT);
        paint.setStrokeWidth(light);
        switch (codePoint) {
            case 0x1FBD0:
                canvas.drawLine(right, centerY, left, bottom, paint);
                break;
            case 0x1FBD1:
                canvas.drawLine(right, top, left, centerY, paint);
                break;
            case 0x1FBD2:
                canvas.drawLine(left, top, right, centerY, paint);
                break;
            case 0x1FBD3:
                canvas.drawLine(left, centerY, right, bottom, paint);
                break;
            case 0x1FBD4:
                canvas.drawLine(left, top, centerX, bottom, paint);
                break;
            case 0x1FBD5:
                canvas.drawLine(centerX, top, right, bottom, paint);
                break;
            case 0x1FBD6:
                canvas.drawLine(right, top, centerX, bottom, paint);
                break;
            case 0x1FBD7:
                canvas.drawLine(centerX, top, left, bottom, paint);
                break;
            case 0x1FBD8:
                canvas.drawLine(left, top, centerX, centerY, paint);
                canvas.drawLine(centerX, centerY, right, top, paint);
                break;
            case 0x1FBD9:
                canvas.drawLine(right, top, centerX, centerY, paint);
                canvas.drawLine(centerX, centerY, right, bottom, paint);
                break;
            case 0x1FBDA:
                canvas.drawLine(left, bottom, centerX, centerY, paint);
                canvas.drawLine(centerX, centerY, right, bottom, paint);
                break;
            case 0x1FBDB:
                canvas.drawLine(left, top, centerX, centerY, paint);
                canvas.drawLine(centerX, centerY, left, bottom, paint);
                break;
            case 0x1FBDC:
                canvas.drawLine(left, top, centerX, bottom, paint);
                canvas.drawLine(centerX, bottom, right, top, paint);
                break;
            case 0x1FBDD:
                canvas.drawLine(right, top, left, centerY, paint);
                canvas.drawLine(left, centerY, right, bottom, paint);
                break;
            case 0x1FBDE:
                canvas.drawLine(left, bottom, centerX, top, paint);
                canvas.drawLine(centerX, top, right, bottom, paint);
                break;
            default: // 0x1FBDF
                canvas.drawLine(left, top, right, centerY, paint);
                canvas.drawLine(right, centerY, left, bottom, paint);
                break;
        }
        paint.setStyle(Paint.Style.FILL);
        paint.setAntiAlias(false);
    }

    /** U+1FBE0..U+1FBEF: quarter circles and small centred blocks. */
    private static void drawLegacyCircleOrBlock(Canvas canvas, int codePoint, int x, int y,
                                                int width, int height, int light, Paint paint) {
        switch (codePoint) {
            case 0x1FBE4:
                fillBlock(canvas, x, y, width, height, BLOCK_CENTER, BLOCK_TOP, 0.5, 0.5, 255, paint);
                return;
            case 0x1FBE5:
                fillBlock(canvas, x, y, width, height, BLOCK_CENTER, BLOCK_BOTTOM, 0.5, 0.5, 255, paint);
                return;
            case 0x1FBE6:
                fillBlock(canvas, x, y, width, height, BLOCK_LEFT, BLOCK_MIDDLE, 0.5, 0.5, 255, paint);
                return;
            case 0x1FBE7:
                fillBlock(canvas, x, y, width, height, BLOCK_RIGHT, BLOCK_MIDDLE, 0.5, 0.5, 255, paint);
                return;
            default:
                break;
        }
        float cx = x + width / 2f;
        float cy = y + height / 2f;
        switch (codePoint) {
            case 0x1FBE0:
            case 0x1FBE8:
                cy = y;
                break;
            case 0x1FBE1:
            case 0x1FBE9:
                cx = x + width;
                break;
            case 0x1FBE2:
            case 0x1FBEA:
                cy = y + height;
                break;
            case 0x1FBE3:
            case 0x1FBEB:
                cx = x;
                break;
            case 0x1FBEC:
                cx = x + width;
                cy = y;
                break;
            case 0x1FBED:
                cx = x;
                cy = y + height;
                break;
            case 0x1FBEE:
                cx = x + width;
                cy = y + height;
                break;
            default: // 0x1FBEF
                cx = x;
                cy = y;
                break;
        }
        final boolean filled = codePoint >= 0x1FBE8;
        final float radius = 0.5f * Math.min(width, height);
        paint.setAntiAlias(true);
        if (filled) {
            canvas.drawCircle(cx, cy, radius, paint);
        } else {
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(light);
            canvas.drawCircle(cx, cy, Math.max(0f, radius - light / 2f), paint);
            paint.setStyle(Paint.Style.FILL);
        }
        paint.setAntiAlias(false);
    }

    /**
     * Octant bitmasks for U+1CD00..U+1CDE5, transcribed from Ghostty's
     * {@code font/sprite/draw/octants.txt}. Bit 0 = octant "1" (top-left), bit 1 = "2"
     * (top-right), then two more rows below: octant n sits in row {@code (n-1)/2} and
     * column {@code (n-1)%2}.
     */
    private static final byte[] LEGACY_SUPPLEMENT_OCTANTS = {
        (byte) 0x04, (byte) 0x06, (byte) 0x07, (byte) 0x08, (byte) 0x09, (byte) 0x0B, (byte) 0x0C, (byte) 0x0D, (byte) 0x0E, (byte) 0x10, (byte) 0x11, (byte) 0x12, (byte) 0x13, (byte) 0x15, (byte) 0x16, (byte) 0x17,
        (byte) 0x18, (byte) 0x19, (byte) 0x1A, (byte) 0x1B, (byte) 0x1C, (byte) 0x1D, (byte) 0x1E, (byte) 0x1F, (byte) 0x20, (byte) 0x21, (byte) 0x22, (byte) 0x23, (byte) 0x24, (byte) 0x25, (byte) 0x26, (byte) 0x27,
        (byte) 0x29, (byte) 0x2A, (byte) 0x2B, (byte) 0x2C, (byte) 0x2D, (byte) 0x2E, (byte) 0x2F, (byte) 0x30, (byte) 0x31, (byte) 0x32, (byte) 0x33, (byte) 0x34, (byte) 0x35, (byte) 0x36, (byte) 0x37, (byte) 0x38,
        (byte) 0x39, (byte) 0x3A, (byte) 0x3B, (byte) 0x3C, (byte) 0x3D, (byte) 0x3E, (byte) 0x41, (byte) 0x42, (byte) 0x43, (byte) 0x44, (byte) 0x45, (byte) 0x46, (byte) 0x47, (byte) 0x48, (byte) 0x49, (byte) 0x4A,
        (byte) 0x4B, (byte) 0x4C, (byte) 0x4D, (byte) 0x4E, (byte) 0x4F, (byte) 0x51, (byte) 0x52, (byte) 0x53, (byte) 0x54, (byte) 0x56, (byte) 0x57, (byte) 0x58, (byte) 0x59, (byte) 0x5B, (byte) 0x5C, (byte) 0x5D,
        (byte) 0x5E, (byte) 0x60, (byte) 0x61, (byte) 0x62, (byte) 0x63, (byte) 0x64, (byte) 0x65, (byte) 0x66, (byte) 0x67, (byte) 0x68, (byte) 0x69, (byte) 0x6A, (byte) 0x6B, (byte) 0x6C, (byte) 0x6D, (byte) 0x6E,
        (byte) 0x6F, (byte) 0x70, (byte) 0x71, (byte) 0x72, (byte) 0x73, (byte) 0x74, (byte) 0x75, (byte) 0x76, (byte) 0x77, (byte) 0x78, (byte) 0x79, (byte) 0x7A, (byte) 0x7B, (byte) 0x7C, (byte) 0x7D, (byte) 0x7E,
        (byte) 0x7F, (byte) 0x81, (byte) 0x82, (byte) 0x83, (byte) 0x84, (byte) 0x85, (byte) 0x86, (byte) 0x87, (byte) 0x88, (byte) 0x89, (byte) 0x8A, (byte) 0x8B, (byte) 0x8C, (byte) 0x8D, (byte) 0x8E, (byte) 0x8F,
        (byte) 0x90, (byte) 0x91, (byte) 0x92, (byte) 0x93, (byte) 0x94, (byte) 0x95, (byte) 0x96, (byte) 0x97, (byte) 0x98, (byte) 0x99, (byte) 0x9A, (byte) 0x9B, (byte) 0x9C, (byte) 0x9D, (byte) 0x9E, (byte) 0x9F,
        (byte) 0xA1, (byte) 0xA2, (byte) 0xA3, (byte) 0xA4, (byte) 0xA6, (byte) 0xA7, (byte) 0xA8, (byte) 0xA9, (byte) 0xAB, (byte) 0xAC, (byte) 0xAD, (byte) 0xAE, (byte) 0xB0, (byte) 0xB1, (byte) 0xB2, (byte) 0xB3,
        (byte) 0xB4, (byte) 0xB5, (byte) 0xB6, (byte) 0xB7, (byte) 0xB8, (byte) 0xB9, (byte) 0xBA, (byte) 0xBB, (byte) 0xBC, (byte) 0xBD, (byte) 0xBE, (byte) 0xBF, (byte) 0xC1, (byte) 0xC2, (byte) 0xC3, (byte) 0xC4,
        (byte) 0xC5, (byte) 0xC6, (byte) 0xC7, (byte) 0xC8, (byte) 0xC9, (byte) 0xCA, (byte) 0xCB, (byte) 0xCC, (byte) 0xCD, (byte) 0xCE, (byte) 0xCF, (byte) 0xD0, (byte) 0xD1, (byte) 0xD2, (byte) 0xD3, (byte) 0xD4,
        (byte) 0xD5, (byte) 0xD6, (byte) 0xD7, (byte) 0xD8, (byte) 0xD9, (byte) 0xDA, (byte) 0xDB, (byte) 0xDC, (byte) 0xDD, (byte) 0xDE, (byte) 0xDF, (byte) 0xE0, (byte) 0xE1, (byte) 0xE2, (byte) 0xE3, (byte) 0xE4,
        (byte) 0xE5, (byte) 0xE6, (byte) 0xE7, (byte) 0xE8, (byte) 0xE9, (byte) 0xEA, (byte) 0xEB, (byte) 0xEC, (byte) 0xED, (byte) 0xEE, (byte) 0xEF, (byte) 0xF1, (byte) 0xF2, (byte) 0xF3, (byte) 0xF4, (byte) 0xF6,
        (byte) 0xF7, (byte) 0xF8, (byte) 0xF9, (byte) 0xFB, (byte) 0xFD, (byte) 0xFE,
    };

    /**
     * Draw the ported Symbols for Legacy Computing Supplement glyphs following Ghostty
     * {@code font/sprite/draw/symbols_for_legacy_computing_supplement.zig}. Only the range
     * functions that Ghostty actually registers are covered; the other code points in the
     * block stay on the font.
     */
    private static void drawLegacyComputingSupplement(Canvas canvas, int codePoint, int x, int y,
                                                      int width, int height, int light, int heavy,
                                                      Paint paint) {
        if (codePoint >= MinifontGeometry.SUPPLEMENT_BOX_START
                && codePoint <= MinifontGeometry.SUPPLEMENT_BOX_END) {
            drawSupplementBox(canvas, codePoint, x, y, width, height, light, heavy, paint);
            return;
        }
        if (codePoint >= MinifontGeometry.SUPPLEMENT_QUADRANT_START
                && codePoint <= MinifontGeometry.SUPPLEMENT_QUADRANT_END) {
            drawSupplementQuadrants(canvas, codePoint, x, y, width, height, paint);
            return;
        }
        if (codePoint >= MinifontGeometry.SUPPLEMENT_CIRCLE_PIECE_START
                && codePoint <= MinifontGeometry.SUPPLEMENT_CIRCLE_PIECE_END) {
            drawSupplementCirclePiece(canvas, codePoint, x, y, width, height, light, paint);
            return;
        }
        if (codePoint >= MinifontGeometry.SUPPLEMENT_OCTANT_START
                && codePoint <= MinifontGeometry.SUPPLEMENT_OCTANT_END) {
            drawSupplementOctant(canvas, codePoint, x, y, width, height, paint);
            return;
        }
        if (codePoint == 0x1CE00 || codePoint == 0x1CE01) {
            final float radius = 0.5f * Math.min(width, height);
            if (codePoint == 0x1CE00) {
                drawSupplementOutlineCircle(canvas, x, y + height / 2f, radius, light, paint);
                drawSupplementOutlineCircle(canvas, x + width, y + height / 2f, radius, light,
                    paint);
            } else {
                drawSupplementOutlineCircle(canvas, x + width / 2f, y, radius, light, paint);
                drawSupplementOutlineCircle(canvas, x + width / 2f, y + height, radius, light,
                    paint);
            }
            return;
        }
        if (codePoint == 0x1CE0B || codePoint == 0x1CE0C) {
            if (codePoint == 0x1CE0B) {
                drawSupplementCirclePieceAt(canvas, x, y, width, height, light, 0, 0, 1, 0.5,
                    CORNER_TL, paint);
                drawSupplementCirclePieceAt(canvas, x, y, width, height, light, 0, 0, 1, 0.5,
                    CORNER_BL, paint);
            } else {
                drawSupplementCirclePieceAt(canvas, x, y, width, height, light, 1, 0, 1, 0.5,
                    CORNER_TR, paint);
                drawSupplementCirclePieceAt(canvas, x, y, width, height, light, 1, 0, 1, 0.5,
                    CORNER_BR, paint);
            }
            return;
        }
        if (codePoint >= MinifontGeometry.SUPPLEMENT_VERTICAL_BOX_START
                && codePoint <= MinifontGeometry.SUPPLEMENT_VERTICAL_BOX_END) {
            drawBoxGlyph(canvas, 0x2502, x, y, width, height, light, heavy, paint);
            final int halfWidth = width / 2;
            if (codePoint == 0x1CE16 || codePoint == 0x1CE18) {
                final int left = codePoint == 0x1CE16 ? x + halfWidth : x;
                final int right = codePoint == 0x1CE16 ? x + width : x + halfWidth;
                canvas.drawRect(left, y, right, y + light, paint);
            } else {
                final int left = codePoint == 0x1CE17 ? x + halfWidth : x;
                final int right = codePoint == 0x1CE17 ? x + width : x + halfWidth;
                canvas.drawRect(left, y + height - light, right, y + height, paint);
            }
            return;
        }
        if (codePoint >= MinifontGeometry.SUPPLEMENT_SEXTANT_START
                && codePoint <= MinifontGeometry.SUPPLEMENT_SEXTANT_END) {
            drawSupplementSextants(canvas, codePoint, x, y, width, height, paint);
            return;
        }
        if (codePoint >= MinifontGeometry.SUPPLEMENT_SIXTEENTH_START
                && codePoint <= MinifontGeometry.SUPPLEMENT_SIXTEENTH_END) {
            drawSupplementSixteenths(canvas, codePoint, x, y, width, height, paint);
        }
    }

    /** U+1CC1B..U+1CC1E: light horizontal + half-height right/left stubs, and top/bottom + halves. */
    private static void drawSupplementBox(Canvas canvas, int codePoint, int x, int y,
                                          int width, int height, int light, int heavy,
                                          Paint paint) {
        final int halfHeight = height / 2;
        switch (codePoint) {
            case 0x1CC1B: // BOX DRAWINGS LIGHT HORIZONTAL AND UPPER RIGHT
                drawBoxGlyph(canvas, 0x2500, x, y, width, height, light, heavy, paint);
                canvas.drawRect(x + width - light, y, x + width, y + halfHeight, paint);
                break;
            case 0x1CC1C: // BOX DRAWINGS LIGHT HORIZONTAL AND LOWER RIGHT
                drawBoxGlyph(canvas, 0x2500, x, y, width, height, light, heavy, paint);
                canvas.drawRect(x + width - light, y + halfHeight, x + width, y + height, paint);
                break;
            case 0x1CC1D: // BOX DRAWINGS LIGHT TOP AND UPPER LEFT
                canvas.drawRect(x, y, x + width, y + light, paint);
                canvas.drawRect(x, y, x + light, y + halfHeight, paint);
                break;
            default: // 0x1CC1E BOX DRAWINGS LIGHT BOTTOM AND LOWER LEFT
                canvas.drawRect(x, y + height - light, x + width, y + height, paint);
                canvas.drawRect(x, y + halfHeight, x + light, y + height, paint);
                break;
        }
    }

    /** U+1CC21..U+1CC2F: separated block quadrants. */
    private static void drawSupplementQuadrants(Canvas canvas, int codePoint, int x, int y,
                                                int width, int height, Paint paint) {
        final int gap = Math.max(1, width / 12);
        final int midGapX = gap * 2 + width % 2;
        final int midGapY = gap * 2 + height % 2;
        final int w = (width - gap * 2 - midGapX) / 2;
        final int h = (height - gap * 2 - midGapY) / 2;
        final int bits = codePoint - 0x1CC20;
        if ((bits & 1) != 0) {
            canvas.drawRect(x + gap, y + gap, x + gap + w, y + gap + h, paint);
        }
        if ((bits & 2) != 0) {
            canvas.drawRect(x + gap + w + midGapX, y + gap, x + gap + w + midGapX + w,
                y + gap + h, paint);
        }
        if ((bits & 4) != 0) {
            canvas.drawRect(x + gap, y + gap + h + midGapY, x + gap + w,
                y + gap + h + midGapY + h, paint);
        }
        if ((bits & 8) != 0) {
            canvas.drawRect(x + gap + w + midGapX, y + gap + h + midGapY,
                x + gap + w + midGapX + w, y + gap + h + midGapY + h, paint);
        }
    }

    private static final int CORNER_TL = 0;
    private static final int CORNER_TR = 1;
    private static final int CORNER_BL = 2;
    private static final int CORNER_BR = 3;

    /** U+1CC30..U+1CC3F: twelfth and quarter circle outline pieces. */
    private static void drawSupplementCirclePiece(Canvas canvas, int codePoint, int x, int y,
                                                  int width, int height, int light,
                                                  Paint paint) {
        switch (codePoint) {
            case 0x1CC30: drawSupplementCirclePieceAt(canvas, x, y, width, height, light, 0, 0, 2, 2, CORNER_TL, paint); break;
            case 0x1CC31: drawSupplementCirclePieceAt(canvas, x, y, width, height, light, 1, 0, 2, 2, CORNER_TL, paint); break;
            case 0x1CC32: drawSupplementCirclePieceAt(canvas, x, y, width, height, light, 2, 0, 2, 2, CORNER_TR, paint); break;
            case 0x1CC33: drawSupplementCirclePieceAt(canvas, x, y, width, height, light, 3, 0, 2, 2, CORNER_TR, paint); break;
            case 0x1CC34: drawSupplementCirclePieceAt(canvas, x, y, width, height, light, 0, 1, 2, 2, CORNER_TL, paint); break;
            case 0x1CC35: drawSupplementCirclePieceAt(canvas, x, y, width, height, light, 0, 0, 1, 1, CORNER_TL, paint); break;
            case 0x1CC36: drawSupplementCirclePieceAt(canvas, x, y, width, height, light, 1, 0, 1, 1, CORNER_TR, paint); break;
            case 0x1CC37: drawSupplementCirclePieceAt(canvas, x, y, width, height, light, 3, 1, 2, 2, CORNER_TR, paint); break;
            case 0x1CC38: drawSupplementCirclePieceAt(canvas, x, y, width, height, light, 0, 2, 2, 2, CORNER_BL, paint); break;
            case 0x1CC39: drawSupplementCirclePieceAt(canvas, x, y, width, height, light, 0, 1, 1, 1, CORNER_BL, paint); break;
            case 0x1CC3A: drawSupplementCirclePieceAt(canvas, x, y, width, height, light, 1, 1, 1, 1, CORNER_BR, paint); break;
            case 0x1CC3B: drawSupplementCirclePieceAt(canvas, x, y, width, height, light, 3, 2, 2, 2, CORNER_BR, paint); break;
            case 0x1CC3C: drawSupplementCirclePieceAt(canvas, x, y, width, height, light, 0, 3, 2, 2, CORNER_BL, paint); break;
            case 0x1CC3D: drawSupplementCirclePieceAt(canvas, x, y, width, height, light, 1, 3, 2, 2, CORNER_BL, paint); break;
            case 0x1CC3E: drawSupplementCirclePieceAt(canvas, x, y, width, height, light, 2, 3, 2, 2, CORNER_BR, paint); break;
            default: drawSupplementCirclePieceAt(canvas, x, y, width, height, light, 3, 3, 2, 2, CORNER_BR, paint); break;
        }
    }

    /** Port of Ghostty's {@code circlePiece}: a cubic quarter arc clipped to the cell. */
    private static void drawSupplementCirclePieceAt(Canvas canvas, int x, int y,
                                                    int width, int height, int light,
                                                    double cellX, double cellY,
                                                    double cellW, double cellH,
                                                    int corner, Paint paint) {
        final double wdth = width * cellW;
        final double hght = height * cellH;
        final double xp = width * cellX;
        final double yp = height * cellY;
        final double c = (Math.sqrt(2.0) - 1.0) * 4.0 / 3.0;
        final double cw = c * wdth;
        final double ch = c * hght;
        final double ht = light * 0.5;
        final double ox = x;
        final double oy = y;
        final Path path = new Path();
        switch (corner) {
            case CORNER_TL:
                path.moveTo((float) (ox + wdth - xp), (float) (oy + ht - yp));
                path.cubicTo((float) (ox + wdth - cw - xp), (float) (oy + ht - yp),
                    (float) (ox + ht - xp), (float) (oy + hght - ch - yp),
                    (float) (ox + ht - xp), (float) (oy + hght - yp));
                break;
            case CORNER_TR:
                path.moveTo((float) (ox + wdth - xp), (float) (oy + ht - yp));
                path.cubicTo((float) (ox + wdth + cw - xp), (float) (oy + ht - yp),
                    (float) (ox + wdth * 2 - ht - xp), (float) (oy + hght - ch - yp),
                    (float) (ox + wdth * 2 - ht - xp), (float) (oy + hght - yp));
                break;
            case CORNER_BL:
                path.moveTo((float) (ox + ht - xp), (float) (oy + hght - yp));
                path.cubicTo((float) (ox + ht - xp), (float) (oy + hght + ch - yp),
                    (float) (ox + wdth - cw - xp), (float) (oy + hght * 2 - ht - yp),
                    (float) (ox + wdth - xp), (float) (oy + hght * 2 - ht - yp));
                break;
            default: // CORNER_BR
                path.moveTo((float) (ox + wdth * 2 - ht - xp), (float) (oy + hght - yp));
                path.cubicTo((float) (ox + wdth * 2 - ht - xp), (float) (oy + hght + ch - yp),
                    (float) (ox + wdth + cw - xp), (float) (oy + hght * 2 - ht - yp),
                    (float) (ox + wdth - xp), (float) (oy + hght * 2 - ht - yp));
                break;
        }
        paint.setAntiAlias(true);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeCap(Paint.Cap.BUTT);
        paint.setStrokeWidth(light);
        canvas.drawPath(path, paint);
        paint.setStyle(Paint.Style.FILL);
        paint.setAntiAlias(false);
    }

    /** U+1CD00..U+1CDE5: octants from the transcribed Ghostty table. */
    private static void drawSupplementOctant(Canvas canvas, int codePoint, int x, int y,
                                             int width, int height, Paint paint) {
        final int mask = LEGACY_SUPPLEMENT_OCTANTS[
            codePoint - MinifontGeometry.SUPPLEMENT_OCTANT_START] & 0xFF;
        for (int bit = 0; bit < 8; bit++) {
            if ((mask & (1 << bit)) == 0) {
                continue;
            }
            final int column = bit & 1;
            final int row = bit >> 1;
            fillFraction(canvas, x, y, width, height,
                column, column + 1, 2, row, row + 1, 4, paint);
        }
    }

    private static void drawSupplementOutlineCircle(Canvas canvas, float cx, float cy,
                                                    float radius, int light, Paint paint) {
        paint.setAntiAlias(true);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(light);
        canvas.drawCircle(cx, cy, Math.max(0f, radius - light / 2f), paint);
        paint.setStyle(Paint.Style.FILL);
        paint.setAntiAlias(false);
    }

    /** U+1CE51..U+1CE8F: separated block sextants with the middle row absorbing the remainder. */
    private static void drawSupplementSextants(Canvas canvas, int codePoint, int x, int y,
                                               int width, int height, Paint paint) {
        final int gap = Math.max(1, width / 12);
        final int midGapX = gap * 2 + width % 2;
        final int yExtra = height % 3;
        final int midGapY = gap * 2 + yExtra / 2;
        final int w = (width - gap * 2 - midGapX) / 2;
        final int h = (height - gap * 2 - midGapY * 2) / 3;
        // Distribute any leftover height into the middle row of blocks.
        final int hMiddle = height - gap * 2 - midGapY * 2 - h * 2;
        final int bits = (codePoint - 0x1CE50) & 0x3F;
        final int right = gap + w + midGapX;
        final int middleTop = gap + h + midGapY;
        final int bottomTop = middleTop + hMiddle + midGapY;
        if ((bits & 1) != 0) { // tl
            canvas.drawRect(x + gap, y + gap, x + gap + w, y + gap + h, paint);
        }
        if ((bits & 2) != 0) { // tr
            canvas.drawRect(x + right, y + gap, x + right + w, y + gap + h, paint);
        }
        if ((bits & 4) != 0) { // ml
            canvas.drawRect(x + gap, y + middleTop, x + gap + w, y + middleTop + hMiddle,
                paint);
        }
        if ((bits & 8) != 0) { // mr
            canvas.drawRect(x + right, y + middleTop, x + right + w, y + middleTop + hMiddle,
                paint);
        }
        if ((bits & 16) != 0) { // bl
            canvas.drawRect(x + gap, y + bottomTop, x + gap + w, y + bottomTop + h, paint);
        }
        if ((bits & 32) != 0) { // br
            canvas.drawRect(x + right, y + bottomTop, x + right + w, y + bottomTop + h, paint);
        }
    }

    /** U+1CE90..U+1CEAF: one-sixteenth and quarter-combo blocks. */
    private static void drawSupplementSixteenths(Canvas canvas, int codePoint, int x, int y,
                                                 int width, int height, Paint paint) {
        final int[][] coords = SUPPLEMENT_SIXTEENTHS;
        final int[] c = coords[codePoint - MinifontGeometry.SUPPLEMENT_SIXTEENTH_START];
        fillFraction(canvas, x, y, width, height, c[0], c[1], 4, c[2], c[3], 4, paint);
    }

    private static final int[][] SUPPLEMENT_SIXTEENTHS = {
        {0, 1, 0, 1}, {1, 2, 0, 1}, {2, 3, 0, 1}, {3, 4, 0, 1}, // 1CE90..1CE93
        {0, 1, 1, 2}, {1, 2, 1, 2}, {2, 3, 1, 2}, {3, 4, 1, 2}, // 1CE94..1CE97
        {0, 1, 2, 3}, {1, 2, 2, 3}, {2, 3, 2, 3}, {3, 4, 2, 3}, // 1CE98..1CE9B
        {0, 1, 3, 4}, {1, 2, 3, 4}, {2, 3, 3, 4}, {3, 4, 3, 4}, // 1CE9C..1CE9F
        {2, 4, 3, 4}, {1, 4, 3, 4}, {0, 3, 3, 4}, {0, 2, 3, 4}, // 1CEA0..1CEA3
        {0, 1, 2, 4}, {0, 1, 1, 4}, {0, 1, 0, 3}, {0, 1, 0, 2}, // 1CEA4..1CEA7
        {0, 2, 0, 1}, {0, 3, 0, 1}, {1, 4, 0, 1}, {2, 4, 0, 1}, // 1CEA8..1CEAB
        {3, 4, 0, 2}, {3, 4, 0, 3}, {3, 4, 1, 4}, {3, 4, 2, 4}, // 1CEAC..1CEAF
    };

    /** Fill a cell sub-rectangle using Ghostty's aligned fraction boundaries. */
    private static void fillFraction(Canvas canvas, int x, int y, int width, int height,
                                     int x0, int x1, int xDen,
                                     int y0, int y1, int yDen, Paint paint) {
        final int left = x + MinifontGeometry.fractionMin(width, x0, xDen);
        final int right = x + MinifontGeometry.fractionMax(width, x1, xDen);
        final int top = y + MinifontGeometry.fractionMin(height, y0, yDen);
        final int bottom = y + MinifontGeometry.fractionMax(height, y1, yDen);
        if (right > left && bottom > top) {
            canvas.drawRect(left, top, right, bottom, paint);
        }
    }

    /**
     * Edge triangle for U+1FB68..U+1FB6F. The 68..6B variants are the inverse of the
     * triangle inside the cell (Ghostty fills the shape then inverts the canvas). A single
     * even-odd path produces the same complement without touching the rest of the mask.
     */
    private static void drawLegacyEdgeTriangle(Canvas canvas, int edge, boolean inverted,
                                               int x, int y, int width, int height,
                                               Paint paint) {
        final float centerX = x + Math.round(width / 2.0);
        final float middleY = y + Math.round(height / 2.0);
        final float x0;
        final float y0;
        final float x1;
        final float y1;
        switch (edge) {
            case 0: // left edge
                x0 = x;
                y0 = y;
                x1 = x;
                y1 = y + height;
                break;
            case 1: // top edge
                x0 = x + width;
                y0 = y;
                x1 = x;
                y1 = y;
                break;
            case 2: // right edge
                x0 = x + width;
                y0 = y + height;
                x1 = x + width;
                y1 = y;
                break;
            default: // bottom edge
                x0 = x;
                y0 = y + height;
                x1 = x + width;
                y1 = y + height;
                break;
        }
        final Path triangle = new Path();
        triangle.moveTo(centerX, middleY);
        triangle.lineTo(x0, y0);
        triangle.lineTo(x1, y1);
        triangle.close();
        paint.setAntiAlias(true);
        if (inverted) {
            final Path complement = new Path();
            complement.setFillType(Path.FillType.EVEN_ODD);
            complement.addRect(x, y, x + width, y + height, Path.Direction.CW);
            complement.addPath(triangle);
            canvas.drawPath(complement, paint);
        } else {
            canvas.drawPath(triangle, paint);
        }
        paint.setAntiAlias(false);
    }

    /**
     * Draw a Unicode Braille pattern as a 2x4 dot grid inside its natural cell-sized box.
     *
     * <p>Dots 1-3 are the left column from top to bottom, dots 4-6 are the right column,
     * and the two bottom dots are 7 (left) and 8 (right). The dot size follows the natural
     * font advance, not the cell height: a stretched cell must not spread the dots into a
     * sparse constellation with the top row at the cell edge.</p>
     */
    private static void drawBraille(Canvas canvas, int codePoint, int x, int y,
                                    int width, int height, int fontWidthPx, Paint paint) {
        final int bits = codePoint - MinifontGeometry.BRAILLE_START;
        if (bits == 0) {
            return;
        }
        final int dotDiameter = Math.min(
            MinifontGeometry.brailleDotDiameter(fontWidthPx, height),
            Math.max(1, width / 2));
        final float radius = dotDiameter * 0.5f;
        final float leftX = x + width * 0.25f;
        final float rightX = x + width * 0.75f;
        paint.setAntiAlias(true);
        for (int bit = 0; bit < 8; bit++) {
            if ((bits & (1 << bit)) == 0) {
                continue;
            }
            final boolean right = bit >= 3 && bit != 6;
            final int row = bit < 3 ? bit : (bit < 6 ? bit - 3 : 3);
            final float centerX = right ? rightX : leftX;
            final float centerY = y + height * (2 * row + 1) / 8f;
            canvas.drawCircle(centerX, centerY, radius, paint);
        }
    }

    private static void drawDashBox(Canvas canvas, int codePoint, int x, int y,
                                    int width, int height, int light, int heavy, Paint paint) {
        final int value = codePoint - 0x2500;
        final boolean vertical = (value & 2) != 0;
        final int lineWidth = (value & 1) != 0 ? heavy : light;
        final int size = vertical ? height : width;
        final int segment;
        switch (value >> 2) {
            case 1:
                segment = Math.max(size / 8, 1);
                break;
            case 2:
                segment = Math.max(size / 11, 1);
                break;
            default:
                segment = Math.max(size / 5, 1);
                break;
        }
        final int step = segment * 3;
        if (vertical) {
            final int x0 = x + Math.max((width - lineWidth) / 2, 0);
            final int x1 = x0 + lineWidth;
            for (int start = 0; start < size; start += step) {
                final int end = Math.min(start + segment * 2, size);
                if (end > start) {
                    canvas.drawRect(x0, y + start, x1, y + end, paint);
                }
            }
        } else {
            final int y0 = y + Math.max((height - lineWidth) / 2, 0);
            final int y1 = y0 + lineWidth;
            for (int start = 0; start < size; start += step) {
                final int end = Math.min(start + segment * 2, size);
                if (end > start) {
                    canvas.drawRect(x + start, y0, x + end, y1, paint);
                }
            }
        }
    }

    private static void drawArc(Canvas canvas, int codePoint, int x, int y,
                                int width, int height, int fontWidthPx,
                                int light, int heavy, Paint paint) {
        final int value = codePoint - 0x256D;
        final int lineWidth = light;
        final float adjust = (lineWidth & 1) != 0 ? 0.5f : 0f;
        final float xCenter = x + width / 2;
        final float yCenter = y + height / 2;
        final int radius = Math.max((fontWidthPx + 2) / 3, heavy);

        paint.setStyle(Paint.Style.STROKE);
        paint.setAntiAlias(true);
        paint.setStrokeCap(Paint.Cap.BUTT);
        paint.setStrokeWidth(lineWidth);

        if ((value & 2) != 0) {
            canvas.drawLine(xCenter + adjust, y,
                xCenter + adjust, yCenter - radius + 2 * adjust, paint);
        } else {
            canvas.drawLine(xCenter + adjust, y + height,
                xCenter + adjust, yCenter + radius, paint);
        }

        final float centerX = (value == 1 || value == 2)
            ? xCenter - radius + 2 * adjust
            : xCenter + radius;
        final float centerY = (value & 2) != 0
            ? yCenter - radius + 2 * adjust
            : yCenter + radius;
        final float arcRadius = radius - adjust;
        if (arcRadius > 0f) {
            final RectF oval = new RectF(centerX - arcRadius, centerY - arcRadius,
                centerX + arcRadius, centerY + arcRadius);
            canvas.drawArc(oval, (value + 2) * 90f, 90f, false, paint);
        }

        if (value == 1 || value == 2) {
            canvas.drawLine(xCenter - radius + 2 * adjust, yCenter + adjust,
                x, yCenter + adjust, paint);
        } else {
            canvas.drawLine(xCenter + radius, yCenter + adjust,
                x + width, yCenter + adjust, paint);
        }
        paint.setStyle(Paint.Style.FILL);
    }

    private static void drawDiagonal(Canvas canvas, int codePoint, int x, int y,
                                     int width, int height, int light, Paint paint) {
        paint.setStyle(Paint.Style.STROKE);
        paint.setAntiAlias(true);
        paint.setStrokeCap(Paint.Cap.SQUARE);
        paint.setStrokeWidth(light);
        // Ghostty routes the Powerline diagonal separators through the same light diagonals as
        // the box-drawing set: U+E0B9/U+E0BF are '\' and U+E0BB/U+E0BD are '/'.
        if (MinifontGeometry.isPowerlineDiagonal(codePoint)) {
            final boolean upperLeftToLowerRight =
                codePoint == 0xE0B9 || codePoint == 0xE0BF;
            codePoint = upperLeftToLowerRight ? 0x2572 : 0x2571;
        }
        if ((codePoint & 2) != 0) {
            canvas.drawLine(x, y, x + width, y + height, paint);
        }
        if ((codePoint & 1) != 0) {
            canvas.drawLine(x + width, y, x, y + height, paint);
        }
        paint.setStyle(Paint.Style.FILL);
    }

    /**
     * Draw the geometric Powerline and Powerline Extra separators, following Ghostty
     * {@code font/sprite/draw/powerline.zig}. Filled glyphs cover the whole cell so adjacent
     * cells meet without seams; the chevrons use the same light line width as box drawing.
     */
    private static void drawPowerline(Canvas canvas, int codePoint, int x, int y,
                                      int width, int height, int light, Paint paint) {
        final float left = x;
        final float top = y;
        final float right = x + width;
        final float bottom = y + height;
        final float midY = y + height * 0.5f;
        final Path path = new Path();
        switch (codePoint) {
            case 0xE0B0:
                path.moveTo(left, top);
                path.lineTo(right, midY);
                path.lineTo(left, bottom);
                path.close();
                drawPowerlinePath(canvas, path, paint, false, 0f);
                return;
            case 0xE0B2:
                path.moveTo(right, top);
                path.lineTo(left, midY);
                path.lineTo(right, bottom);
                path.close();
                drawPowerlinePath(canvas, path, paint, false, 0f);
                return;
            case 0xE0B8:
                path.moveTo(left, top);
                path.lineTo(right, bottom);
                path.lineTo(left, bottom);
                path.close();
                drawPowerlinePath(canvas, path, paint, false, 0f);
                return;
            case 0xE0BA:
                path.moveTo(right, top);
                path.lineTo(right, bottom);
                path.lineTo(left, bottom);
                path.close();
                drawPowerlinePath(canvas, path, paint, false, 0f);
                return;
            case 0xE0BC:
                path.moveTo(left, top);
                path.lineTo(right, top);
                path.lineTo(left, bottom);
                path.close();
                drawPowerlinePath(canvas, path, paint, false, 0f);
                return;
            case 0xE0BE:
                path.moveTo(left, top);
                path.lineTo(right, top);
                path.lineTo(right, bottom);
                path.close();
                drawPowerlinePath(canvas, path, paint, false, 0f);
                return;
            case 0xE0B1:
                path.moveTo(left, top);
                path.lineTo(right, midY);
                path.lineTo(left, bottom);
                drawPowerlinePath(canvas, path, paint, true, light);
                return;
            case 0xE0B3:
                path.moveTo(right, top);
                path.lineTo(left, midY);
                path.lineTo(right, bottom);
                drawPowerlinePath(canvas, path, paint, true, light);
                return;
            case 0xE0B4:
            case 0xE0B6:
                drawPowerlineRounded(canvas, codePoint == 0xE0B6, left, top, bottom,
                    width, height, paint);
                return;
            case 0xE0B5:
            case 0xE0B7:
                drawPowerlineRoundedStroke(canvas, codePoint == 0xE0B7, left, top, bottom,
                    width, height, light, paint);
                return;
            case 0xE0D2:
            case 0xE0D4:
                drawPowerlineDivider(canvas, codePoint == 0xE0D4, left, top, bottom,
                    width, height, light, paint);
                return;
            default:
        }
    }

    private static void drawPowerlinePath(Canvas canvas, Path path, Paint paint,
                                          boolean stroke, float strokeWidth) {
        paint.setAntiAlias(true);
        if (stroke) {
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.BUTT);
            paint.setStrokeWidth(strokeWidth);
        }
        canvas.drawPath(path, paint);
        if (stroke) {
            paint.setStyle(Paint.Style.FILL);
        }
        paint.setAntiAlias(false);
    }

    /** Horizontal mirror of a local x offset measured from the cell's left edge. */
    private static float powerlineX(boolean mirror, float left, float width, float offset) {
        return mirror ? left + width - offset : left + offset;
    }

    private static void drawPowerlineRounded(Canvas canvas, boolean mirror,
                                             float left, float top, float bottom,
                                             int width, int height, Paint paint) {
        final float radius = Math.min(width, height * 0.5f);
        if (!(radius > 0f)) {
            return;
        }
        // Cubic Bezier coefficient for a quarter-circle arc: (sqrt(2) - 1) * 4 / 3.
        final float arc = radius * 0.55228475f;
        final float x0 = powerlineX(mirror, left, width, 0f);
        final float xArc = powerlineX(mirror, left, width, arc);
        final float xRadius = powerlineX(mirror, left, width, radius);
        final float yArc = top + radius;
        final float yLower = bottom - radius;
        final Path path = new Path();
        path.moveTo(x0, top);
        path.cubicTo(xArc, top, xRadius, yArc - arc, xRadius, yArc);
        path.lineTo(xRadius, yLower);
        path.cubicTo(xRadius, yLower + arc, xArc, bottom, x0, bottom);
        path.close();
        drawPowerlinePath(canvas, path, paint, false, 0f);
    }

    private static void drawPowerlineRoundedStroke(Canvas canvas, boolean mirror,
                                                   float left, float top, float bottom,
                                                   int width, int height, int light, Paint paint) {
        final float radius = Math.min(width, height * 0.5f);
        if (!(radius > 0f)) {
            return;
        }
        final float arc = radius * 0.55228475f;
        final float x0 = powerlineX(mirror, left, width, 0f);
        final float xOne = powerlineX(mirror, left, width, 1f);
        final float xArc = powerlineX(mirror, left, width, arc);
        final float xRadius = powerlineX(mirror, left, width, radius);
        final float yArc = top + radius;
        final float yLower = bottom - radius;
        final Path path = new Path();
        path.moveTo(x0, top);
        path.lineTo(xOne, top);
        path.cubicTo(xArc, top, xRadius, yArc - arc, xRadius, yArc);
        path.lineTo(xRadius, yLower);
        path.cubicTo(xRadius, yLower + arc, xArc, bottom, xOne, bottom);
        path.lineTo(x0, bottom);
        drawPowerlinePath(canvas, path, paint, true, light);
    }

    private static void drawPowerlineDivider(Canvas canvas, boolean mirror,
                                             float left, float top, float bottom,
                                             int width, int height, int light, Paint paint) {
        final float midY = top + height * 0.5f;
        final float halfThickness = light * 0.5f;
        final float x0 = powerlineX(mirror, left, width, 0f);
        final float xHalf = powerlineX(mirror, left, width, width * 0.5f);
        final float xEnd = powerlineX(mirror, left, width, width);
        final Path path = new Path();
        path.moveTo(x0, top);
        path.lineTo(xEnd, top);
        path.lineTo(xHalf, midY - halfThickness);
        path.lineTo(x0, midY - halfThickness);
        path.close();
        path.moveTo(x0, bottom);
        path.lineTo(xEnd, bottom);
        path.lineTo(xHalf, midY + halfThickness);
        path.lineTo(x0, midY + halfThickness);
        path.close();
        drawPowerlinePath(canvas, path, paint, false, 0f);
    }

    // Branch drawing characters U+F5D0..U+F60D: the Kitty/nerd-font git graph set. The geometry
    // follows Ghostty font/sprite/draw/branch.zig so lines join the box-drawing sprites and the
    // branch nodes align with them.
    private static final int BRANCH_UP = 1;
    private static final int BRANCH_RIGHT = 1 << 1;
    private static final int BRANCH_DOWN = 1 << 2;
    private static final int BRANCH_LEFT = 1 << 3;

    private static final int BRANCH_EDGE_RIGHT = 0;
    private static final int BRANCH_EDGE_LEFT = 1;
    private static final int BRANCH_EDGE_BOTTOM = 2;
    private static final int BRANCH_EDGE_TOP = 3;

    private static final int BRANCH_CORNER_TL = 0;
    private static final int BRANCH_CORNER_TR = 1;
    private static final int BRANCH_CORNER_BL = 2;
    private static final int BRANCH_CORNER_BR = 3;

    private static void drawBranch(Canvas canvas, int codePoint, int x, int y,
                                   int width, int height, int light, Paint paint) {
        switch (codePoint) {
            case 0xF5D0:
                drawBranchMiddleLine(canvas, x, y, width, height, light, paint, true);
                return;
            case 0xF5D1:
                drawBranchMiddleLine(canvas, x, y, width, height, light, paint, false);
                return;
            case 0xF5D2:
                drawBranchFadingLine(canvas, x, y, width, height, light, paint,
                    BRANCH_EDGE_RIGHT);
                return;
            case 0xF5D3:
                drawBranchFadingLine(canvas, x, y, width, height, light, paint,
                    BRANCH_EDGE_LEFT);
                return;
            case 0xF5D4:
                drawBranchFadingLine(canvas, x, y, width, height, light, paint,
                    BRANCH_EDGE_BOTTOM);
                return;
            case 0xF5D5:
                drawBranchFadingLine(canvas, x, y, width, height, light, paint,
                    BRANCH_EDGE_TOP);
                return;
            case 0xF5D6:
                drawBranchArc(canvas, x, y, width, height, light, paint, BRANCH_CORNER_BR);
                return;
            case 0xF5D7:
                drawBranchArc(canvas, x, y, width, height, light, paint, BRANCH_CORNER_BL);
                return;
            case 0xF5D8:
                drawBranchArc(canvas, x, y, width, height, light, paint, BRANCH_CORNER_TR);
                return;
            case 0xF5D9:
                drawBranchArc(canvas, x, y, width, height, light, paint, BRANCH_CORNER_TL);
                return;
            case 0xF5DA:
                drawBranchMiddleLine(canvas, x, y, width, height, light, paint, false);
                drawBranchArc(canvas, x, y, width, height, light, paint, BRANCH_CORNER_TR);
                return;
            case 0xF5DB:
                drawBranchMiddleLine(canvas, x, y, width, height, light, paint, false);
                drawBranchArc(canvas, x, y, width, height, light, paint, BRANCH_CORNER_BR);
                return;
            case 0xF5DC:
                drawBranchArc(canvas, x, y, width, height, light, paint, BRANCH_CORNER_TR);
                drawBranchArc(canvas, x, y, width, height, light, paint, BRANCH_CORNER_BR);
                return;
            case 0xF5DD:
                drawBranchMiddleLine(canvas, x, y, width, height, light, paint, false);
                drawBranchArc(canvas, x, y, width, height, light, paint, BRANCH_CORNER_TL);
                return;
            case 0xF5DE:
                drawBranchMiddleLine(canvas, x, y, width, height, light, paint, false);
                drawBranchArc(canvas, x, y, width, height, light, paint, BRANCH_CORNER_BL);
                return;
            case 0xF5DF:
                drawBranchArc(canvas, x, y, width, height, light, paint, BRANCH_CORNER_TL);
                drawBranchArc(canvas, x, y, width, height, light, paint, BRANCH_CORNER_BL);
                return;
            case 0xF5E0:
                drawBranchArc(canvas, x, y, width, height, light, paint, BRANCH_CORNER_BL);
                drawBranchMiddleLine(canvas, x, y, width, height, light, paint, true);
                return;
            case 0xF5E1:
                drawBranchArc(canvas, x, y, width, height, light, paint, BRANCH_CORNER_BR);
                drawBranchMiddleLine(canvas, x, y, width, height, light, paint, true);
                return;
            case 0xF5E2:
                drawBranchArc(canvas, x, y, width, height, light, paint, BRANCH_CORNER_BR);
                drawBranchArc(canvas, x, y, width, height, light, paint, BRANCH_CORNER_BL);
                return;
            case 0xF5E3:
                drawBranchArc(canvas, x, y, width, height, light, paint, BRANCH_CORNER_TL);
                drawBranchMiddleLine(canvas, x, y, width, height, light, paint, true);
                return;
            case 0xF5E4:
                drawBranchArc(canvas, x, y, width, height, light, paint, BRANCH_CORNER_TR);
                drawBranchMiddleLine(canvas, x, y, width, height, light, paint, true);
                return;
            case 0xF5E5:
                drawBranchArc(canvas, x, y, width, height, light, paint, BRANCH_CORNER_TR);
                drawBranchArc(canvas, x, y, width, height, light, paint, BRANCH_CORNER_TL);
                return;
            case 0xF5E6:
                drawBranchMiddleLine(canvas, x, y, width, height, light, paint, false);
                drawBranchArc(canvas, x, y, width, height, light, paint, BRANCH_CORNER_TL);
                drawBranchArc(canvas, x, y, width, height, light, paint, BRANCH_CORNER_TR);
                return;
            case 0xF5E7:
                drawBranchMiddleLine(canvas, x, y, width, height, light, paint, false);
                drawBranchArc(canvas, x, y, width, height, light, paint, BRANCH_CORNER_BL);
                drawBranchArc(canvas, x, y, width, height, light, paint, BRANCH_CORNER_BR);
                return;
            case 0xF5E8:
                drawBranchMiddleLine(canvas, x, y, width, height, light, paint, true);
                drawBranchArc(canvas, x, y, width, height, light, paint, BRANCH_CORNER_BL);
                drawBranchArc(canvas, x, y, width, height, light, paint, BRANCH_CORNER_TL);
                return;
            case 0xF5E9:
                drawBranchMiddleLine(canvas, x, y, width, height, light, paint, true);
                drawBranchArc(canvas, x, y, width, height, light, paint, BRANCH_CORNER_TR);
                drawBranchArc(canvas, x, y, width, height, light, paint, BRANCH_CORNER_BR);
                return;
            case 0xF5EA:
                drawBranchMiddleLine(canvas, x, y, width, height, light, paint, false);
                drawBranchArc(canvas, x, y, width, height, light, paint, BRANCH_CORNER_TL);
                drawBranchArc(canvas, x, y, width, height, light, paint, BRANCH_CORNER_BR);
                return;
            case 0xF5EB:
                drawBranchMiddleLine(canvas, x, y, width, height, light, paint, false);
                drawBranchArc(canvas, x, y, width, height, light, paint, BRANCH_CORNER_TR);
                drawBranchArc(canvas, x, y, width, height, light, paint, BRANCH_CORNER_BL);
                return;
            case 0xF5EC:
                drawBranchMiddleLine(canvas, x, y, width, height, light, paint, true);
                drawBranchArc(canvas, x, y, width, height, light, paint, BRANCH_CORNER_TL);
                drawBranchArc(canvas, x, y, width, height, light, paint, BRANCH_CORNER_BR);
                return;
            case 0xF5ED:
                drawBranchMiddleLine(canvas, x, y, width, height, light, paint, true);
                drawBranchArc(canvas, x, y, width, height, light, paint, BRANCH_CORNER_TR);
                drawBranchArc(canvas, x, y, width, height, light, paint, BRANCH_CORNER_BL);
                return;
            default:
                break;
        }

        final int arms;
        switch (codePoint) {
            case 0xF5EE:
            case 0xF5EF:
                arms = 0;
                break;
            case 0xF5F0:
            case 0xF5F1:
                arms = BRANCH_RIGHT;
                break;
            case 0xF5F2:
            case 0xF5F3:
                arms = BRANCH_LEFT;
                break;
            case 0xF5F4:
            case 0xF5F5:
                arms = BRANCH_LEFT | BRANCH_RIGHT;
                break;
            case 0xF5F6:
            case 0xF5F7:
                arms = BRANCH_DOWN;
                break;
            case 0xF5F8:
            case 0xF5F9:
                arms = BRANCH_UP;
                break;
            case 0xF5FA:
            case 0xF5FB:
                arms = BRANCH_UP | BRANCH_DOWN;
                break;
            case 0xF5FC:
            case 0xF5FD:
                arms = BRANCH_RIGHT | BRANCH_DOWN;
                break;
            case 0xF5FE:
            case 0xF5FF:
                arms = BRANCH_LEFT | BRANCH_DOWN;
                break;
            case 0xF600:
            case 0xF601:
                arms = BRANCH_UP | BRANCH_RIGHT;
                break;
            case 0xF602:
            case 0xF603:
                arms = BRANCH_UP | BRANCH_LEFT;
                break;
            case 0xF604:
            case 0xF605:
                arms = BRANCH_UP | BRANCH_DOWN | BRANCH_RIGHT;
                break;
            case 0xF606:
            case 0xF607:
                arms = BRANCH_UP | BRANCH_DOWN | BRANCH_LEFT;
                break;
            case 0xF608:
            case 0xF609:
                arms = BRANCH_DOWN | BRANCH_LEFT | BRANCH_RIGHT;
                break;
            case 0xF60A:
            case 0xF60B:
                arms = BRANCH_UP | BRANCH_LEFT | BRANCH_RIGHT;
                break;
            default:
                arms = BRANCH_UP | BRANCH_DOWN | BRANCH_LEFT | BRANCH_RIGHT;
                break;
        }
        // Every pair (UE/UF, F0/F1, ...) is filled at the even code point and hollow at the odd.
        drawBranchNode(canvas, arms, (codePoint & 1) == 0,
            x, y, width, height, light, paint);
    }

    private static void drawBranchMiddleLine(Canvas canvas, int x, int y,
                                             int width, int height, int light,
                                             Paint paint, boolean horizontal) {
        if (horizontal) {
            final int lineTop = Math.max(0, height - light) / 2;
            canvas.drawRect(x, y + lineTop, x + width, y + lineTop + light, paint);
        } else {
            final int lineLeft = Math.max(0, width - light) / 2;
            canvas.drawRect(x + lineLeft, y, x + lineLeft + light, y + height, paint);
        }
    }

    private static void drawBranchFadingLine(Canvas canvas, int x, int y,
                                             int width, int height, int light,
                                             Paint paint, int edge) {
        final int lineTop = Math.max(0, height - light) / 2;
        final int lineLeft = Math.max(0, width - light) / 2;
        final boolean verticalFade = edge == BRANCH_EDGE_TOP || edge == BRANCH_EDGE_BOTTOM;
        final int pixels = verticalFade ? height : width;
        if (pixels <= 0) {
            return;
        }
        // Ghostty's fadingLine walks integer pixels and stores round(alpha) directly in the mask.
        // Drawing one 1px strip per step reuses the ALPHA_8 mask canvas without a shader.
        final boolean startAtZero = edge == BRANCH_EDGE_TOP || edge == BRANCH_EDGE_LEFT;
        final float step = 255f / (edge == BRANCH_EDGE_TOP || edge == BRANCH_EDGE_LEFT
            ? pixels : -pixels);
        float alpha = startAtZero ? 0f : 255f;
        for (int i = 0; i < pixels; i++) {
            final int value = Math.max(0, Math.min(255, Math.round(alpha)));
            paint.setAlpha(value);
            if (verticalFade) {
                canvas.drawRect(x + lineLeft, y + i, x + lineLeft + light, y + i + 1, paint);
            } else {
                canvas.drawRect(x + i, y + lineTop, x + i + 1, y + lineTop + light, paint);
            }
            alpha += step;
        }
        paint.setAlpha(255);
    }

    private static void drawBranchArc(Canvas canvas, int x, int y, int width, int height,
                                      int light, Paint paint, int corner) {
        final float centerX = x + Math.max(0, width - light) / 2 + light / 2f;
        final float centerY = y + Math.max(0, height - light) / 2 + light / 2f;
        final float r = Math.min(width, height) / 2f;
        final float s = r * 0.25f;
        final float left = x;
        final float top = y;
        final float right = x + width;
        final float bottom = y + height;
        final Path path = new Path();
        switch (corner) {
            case BRANCH_CORNER_TL:
                path.moveTo(centerX, top);
                path.lineTo(centerX, centerY - r);
                path.cubicTo(centerX, centerY - s, centerX - s, centerY, centerX - r, centerY);
                path.lineTo(left, centerY);
                break;
            case BRANCH_CORNER_TR:
                path.moveTo(centerX, top);
                path.lineTo(centerX, centerY - r);
                path.cubicTo(centerX, centerY - s, centerX + s, centerY, centerX + r, centerY);
                path.lineTo(right, centerY);
                break;
            case BRANCH_CORNER_BL:
                path.moveTo(centerX, bottom);
                path.lineTo(centerX, centerY + r);
                path.cubicTo(centerX, centerY + s, centerX - s, centerY, centerX - r, centerY);
                path.lineTo(left, centerY);
                break;
            default:
                path.moveTo(centerX, bottom);
                path.lineTo(centerX, centerY + r);
                path.cubicTo(centerX, centerY + s, centerX + s, centerY, centerX + r, centerY);
                path.lineTo(right, centerY);
                break;
        }
        paint.setAntiAlias(true);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeCap(Paint.Cap.BUTT);
        paint.setStrokeWidth(light);
        canvas.drawPath(path, paint);
        paint.setStyle(Paint.Style.FILL);
        paint.setAntiAlias(false);
    }

    private static void drawBranchNode(Canvas canvas, int arms, boolean filled,
                                       int x, int y, int width, int height,
                                       int light, Paint paint) {
        final int hTop = Math.max(0, height - light) / 2;
        final int hBottom = hTop + light;
        final int vLeft = Math.max(0, width - light) / 2;
        final int vRight = vLeft + light;
        final float centerX = vLeft + light / 2f;
        final float centerY = hTop + light / 2f;
        final float r = Math.min(Math.min(centerX, centerY),
            Math.min(width - centerX, height - centerY));

        if ((arms & BRANCH_UP) != 0) {
            final int endY = (int) Math.ceil(centerY - r + light / 2f);
            canvas.drawRect(x + vLeft, y, x + vRight, y + endY, paint);
        }
        if ((arms & BRANCH_RIGHT) != 0) {
            final int startX = (int) Math.floor(centerX + r - light / 2f);
            canvas.drawRect(x + startX, y + hTop, x + width, y + hBottom, paint);
        }
        if ((arms & BRANCH_DOWN) != 0) {
            final int startY = (int) Math.floor(centerY + r - light / 2f);
            canvas.drawRect(x + vLeft, y + startY, x + vRight, y + height, paint);
        }
        if ((arms & BRANCH_LEFT) != 0) {
            final int endX = (int) Math.ceil(centerX - r + light / 2f);
            canvas.drawRect(x, y + hTop, x + endX, y + hBottom, paint);
        }

        paint.setAntiAlias(true);
        if (filled) {
            canvas.drawCircle(x + centerX, y + centerY, r, paint);
        } else {
            final float strokeRadius = r - light / 2f;
            if (strokeRadius > 0f) {
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(light);
                canvas.drawCircle(x + centerX, y + centerY, strokeRadius, paint);
                paint.setStyle(Paint.Style.FILL);
            }
        }
        paint.setAntiAlias(false);
    }

    private static void drawBlockElement(Canvas canvas, int codePoint, int x, int y,
                                         int width, int height, Paint paint) {
        if (codePoint <= 0x2587) {
            drawBlockEighth(canvas, codePoint, x, y, width, height, paint);
        } else if (codePoint <= 0x258F) {
            drawBlockLeftEighth(canvas, codePoint, x, y, width, height, paint);
        } else if (codePoint == 0x2590) {
            // right half
            fillRect(canvas, x, y, width, height, 2, 1, 1, 0, 2, 1, paint);
        } else if (codePoint <= 0x2595) {
            drawBlockEighthEdge(canvas, codePoint, x, y, width, height, paint);
        } else if (codePoint <= 0x259A) {
            drawBlockQuadrantLower(canvas, codePoint, x, y, width, height, paint);
        } else {
            drawBlockQuadrantUpper(canvas, codePoint, x, y, width, height, paint);
        }
    }

    private static void drawBlockEighth(Canvas canvas, int codePoint, int x, int y,
                                        int width, int height, Paint paint) {
        switch (codePoint) {
            case 0x2580: // upper half
                fillRect(canvas, x, y, width, height, 1, 2, 0, 0, 1, 1, paint);
                break;
            case 0x2581: // lower one eighth
            case 0x2582:
            case 0x2583:
            case 0x2584:
            case 0x2585:
            case 0x2586:
            case 0x2587: {
                final int v = 0x2588 - codePoint;
                fillRect(canvas, x, y, width, height, 1, 8, 0, v, 1, 8, paint);
                break;
            }
            default:
                break;
        }
    }

    private static void drawBlockLeftEighth(Canvas canvas, int codePoint, int x, int y,
                                            int width, int height, Paint paint) {
        switch (codePoint) {
            case 0x2588: // full block
            case 0x2589: // left seven eighths
            case 0x258A:
            case 0x258B:
            case 0x258C:
            case 0x258D:
            case 0x258E:
            case 0x258F: {
                final int v = 0x2590 - codePoint;
                fillRect(canvas, x, y, width, height, 8, 1, 0, 0, v, 1, paint);
                break;
            }
            default:
                break;
        }
    }

    private static void drawBlockEighthEdge(Canvas canvas, int codePoint, int x, int y,
                                            int width, int height, Paint paint) {
        switch (codePoint) {
            case 0x2594: // upper one eighth
                fillRect(canvas, x, y, width, height, 1, 8, 0, 0, 1, 1, paint);
                break;
            case 0x2595: // right one eighth
                fillRect(canvas, x, y, width, height, 8, 1, 7, 0, 8, 1, paint);
                break;
            default:
                break;
        }
    }

    private static void drawBlockQuadrantLower(Canvas canvas, int codePoint, int x, int y,
                                               int width, int height, Paint paint) {
        switch (codePoint) {
            case 0x2596: // lower left
                fillRect(canvas, x, y, width, height, 2, 2, 0, 1, 1, 2, paint);
                break;
            case 0x2597: // lower right
                fillRect(canvas, x, y, width, height, 2, 2, 1, 1, 2, 2, paint);
                break;
            case 0x2598: // upper left
                fillRect(canvas, x, y, width, height, 2, 2, 0, 0, 1, 1, paint);
                break;
            case 0x2599: // upper left, lower left, lower right
                fillRect(canvas, x, y, width, height, 2, 2, 0, 0, 1, 1, paint);
                fillRect(canvas, x, y, width, height, 2, 2, 0, 1, 2, 2, paint);
                break;
            case 0x259A: // upper left, lower right
                fillRect(canvas, x, y, width, height, 2, 2, 0, 0, 1, 1, paint);
                fillRect(canvas, x, y, width, height, 2, 2, 1, 1, 2, 2, paint);
                break;
            default:
                break;
        }
    }

    private static void drawBlockQuadrantUpper(Canvas canvas, int codePoint, int x, int y,
                                               int width, int height, Paint paint) {
        switch (codePoint) {
            case 0x259B: // upper left, upper right, lower left
                fillRect(canvas, x, y, width, height, 2, 2, 0, 0, 2, 1, paint);
                fillRect(canvas, x, y, width, height, 2, 2, 0, 1, 1, 2, paint);
                break;
            case 0x259C: // upper left, upper right, lower right
                fillRect(canvas, x, y, width, height, 2, 2, 0, 0, 2, 1, paint);
                fillRect(canvas, x, y, width, height, 2, 2, 1, 1, 2, 2, paint);
                break;
            case 0x259D: // upper right
                fillRect(canvas, x, y, width, height, 2, 2, 1, 0, 2, 1, paint);
                break;
            case 0x259E: // upper right, lower left
                fillRect(canvas, x, y, width, height, 2, 2, 1, 0, 2, 1, paint);
                fillRect(canvas, x, y, width, height, 2, 2, 0, 1, 1, 2, paint);
                break;
            case 0x259F: // upper right, lower left, lower right
                fillRect(canvas, x, y, width, height, 2, 2, 1, 0, 2, 1, paint);
                fillRect(canvas, x, y, width, height, 2, 2, 0, 1, 2, 2, paint);
                break;
            default:
                break;
        }
    }

    private static void fillRect(Canvas canvas, int x, int y, int width, int height,
                                 int xDenominator, int yDenominator,
                                 int xb1, int yb1, int xb2, int yb2, Paint paint) {
        int x1 = x + width * xb1 / xDenominator;
        int y1 = y + height * yb1 / yDenominator;
        int x2 = x + width * xb2 / xDenominator;
        int y2 = y + height * yb2 / yDenominator;
        if (x2 <= x1) {
            x2 = x1 + 1;
        }
        if (y2 <= y1) {
            y2 = y1 + 1;
        }
        canvas.drawRect(x1, y1, x2, y2, paint);
    }

    private static final class MaskKey {
        int codePoint;
        int width;
        int height;
        int fontWidthPx;

        /** Probe key for the per-thread {@link DrawState}; never stored in the cache. */
        MaskKey() {
        }

        /** Stored key; treated as immutable after insertion into the shared cache. */
        MaskKey(int codePoint, int width, int height, int fontWidthPx) {
            set(codePoint, width, height, fontWidthPx);
        }

        void set(int codePoint, int width, int height, int fontWidthPx) {
            this.codePoint = codePoint;
            this.width = width;
            this.height = height;
            this.fontWidthPx = fontWidthPx;
        }

        @Override
        public boolean equals(Object object) {
            if (this == object) {
                return true;
            }
            if (!(object instanceof MaskKey)) {
                return false;
            }
            final MaskKey other = (MaskKey) object;
            return codePoint == other.codePoint
                && width == other.width
                && height == other.height
                && fontWidthPx == other.fontWidthPx;
        }

        @Override
        public int hashCode() {
            int result = codePoint;
            result = 31 * result + width;
            result = 31 * result + height;
            result = 31 * result + fontWidthPx;
            return result;
        }
    }

    private static final class Mask {
        final Bitmap bitmap;
        final int xOffset;
        final int codePoint;
        final int width;
        final int height;
        final int fontWidthPx;

        Mask(Bitmap bitmap, int xOffset, int codePoint, int width, int height, int fontWidthPx) {
            this.bitmap = bitmap;
            this.xOffset = xOffset;
            this.codePoint = codePoint;
            this.width = width;
            this.height = height;
            this.fontWidthPx = fontWidthPx;
        }

        boolean matches(int codePoint, int width, int height, int fontWidthPx) {
            return this.codePoint == codePoint
                && this.width == width
                && this.height == height
                && this.fontWidthPx == fontWidthPx;
        }
    }
}
