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
        /** M3: paint and shader used only by the tiled repeated-glyph path. */
        private final Paint tiled = new Paint();
        private final Matrix tiledMatrix = new Matrix();
        private BitmapShader tiledShader;
        private Mask tiledMask;
        private int tiledColor;
        private boolean tiledColorSet;
        private boolean tiledAtop;
        private boolean tiledAtopSet;
        private int shadeColor;
        private int shadeAlpha = -1;
        private boolean shadeColorSet;
        private boolean shadeAtop;
        private boolean shadeAtopSet;
        private final LruCache<Integer, PorterDuffColorFilter> colorFilters = new LruCache<>(256);
        /** Last tint filter, avoiding the synchronized LruCache for adjacent same-colour runs. */
        private PorterDuffColorFilter lastColorFilter;
        private int lastColorFilterColor;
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
            tint.setColorFilter(getColorFilter(color));
            tint.setXfermode(srcAtop ? SRC_ATOP_XFERMODE : null);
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
            final int width = right - left;
            final int height = bottom - top;
            final Mask mask = maskFor(codePoint, width, height, fontWidthPx);
            if (mask != null) {
                canvas.drawBitmap(mask.bitmap, left + mask.xOffset, top, tint);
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
            if (tiledMask != mask) {
                tiledMask = mask;
                tiledShader = new BitmapShader(mask.bitmap,
                    Shader.TileMode.REPEAT, Shader.TileMode.CLAMP);
                tiled.setShader(tiledShader);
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
            tiledMatrix.setTranslate(left, top);
            tiledShader.setLocalMatrix(tiledMatrix);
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
            tint.setXfermode(null);
            tint.setColorFilter(null);
        }

        private ColorFilter getColorFilter(int color) {
            if (lastColorFilter != null && lastColorFilterColor == color) {
                return lastColorFilter;
            }
            PorterDuffColorFilter filter = colorFilters.get(color);
            if (filter == null) {
                filter = new PorterDuffColorFilter(color, PorterDuff.Mode.SRC_IN);
                colorFilters.put(color, filter);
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
        return codePoint >= 0x2571 && codePoint <= 0x2573;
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
        if ((codePoint & 2) != 0) {
            canvas.drawLine(x, y, x + width, y + height, paint);
        }
        if ((codePoint & 1) != 0) {
            canvas.drawLine(x + width, y, x, y + height, paint);
        }
        paint.setStyle(Paint.Style.FILL);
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
