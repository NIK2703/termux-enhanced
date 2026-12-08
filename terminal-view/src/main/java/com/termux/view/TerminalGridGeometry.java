package com.termux.view;

import android.graphics.Rect;

/**
 * Pixel geometry of the glyph grid painted inside a {@link TerminalView}.
 *
 * <p>The view can stretch the glyph grid across its whole area when the user enables the option.
 * The grid then has two coordinate spaces: the renderer's natural metrics (font advance and line
 * spacing) and the visual metrics used by the view, touch handling, selection and damage.
 * {@link FillGeometry} converts one into the other.</p>
 *
 * <p>With the option off, the view keeps the historical natural layout: the leftover width is
 * split into side margins and the leftover height stays below the bottom row. Anything that
 * animates the terminal into or out of a thumbnail must use {@link #visibleBounds}, otherwise the
 * thumbnail and the flying snapshot disagree about their aspect ratio and the terminal jumps when
 * one replaces the other.</p>
 */
public final class TerminalGridGeometry {

    /** Smallest terminal grid the view and its previews may use. */
    public static final int MIN_COLUMNS = 4;
    public static final int MIN_ROWS = 4;

    private TerminalGridGeometry() {}

    /**
     * Visual grid metrics for stretching the natural grid over the whole view.
     *
     * <p>{@link #scaleX} and {@link #scaleY} are the factors the renderer applies to its natural
     * cell grid. The visual cell size is exactly {@code viewWidth / columns} by
     * {@code viewHeight / rows}, so the grid has no margins.</p>
     */
    static final class FillGeometry {
        final float cellWidth;
        final float rowHeight;
        final float scaleX;
        final float scaleY;

        private FillGeometry(float cellWidth, float rowHeight, float scaleX, float scaleY) {
            this.cellWidth = cellWidth;
            this.rowHeight = rowHeight;
            this.scaleX = scaleX;
            this.scaleY = scaleY;
        }
    }

    /**
     * Number of columns a viewport of {@code viewWidth} holds at the natural advance.
     *
     * <p>Shared by the live view and the overview preview so the grid the card shows is the grid
     * the terminal will actually use after expansion.</p>
     */
    static int columnsForWidth(int viewWidth, float fontWidth) {
        return Math.max(MIN_COLUMNS, (int) (viewWidth / fontWidth));
    }

    /**
     * Number of rows a viewport of {@code viewHeight} holds at the natural line pitch.
     *
     * <p>The first row is shortened by the font ascent, exactly as the live view computes it.</p>
     */
    static int rowsForHeight(int viewHeight, int fontLineSpacing,
                             int fontLineSpacingAndAscent) {
        return Math.max(MIN_ROWS,
                (viewHeight - fontLineSpacingAndAscent) / fontLineSpacing);
    }

    /**
     * Compute the visual metrics that fill {@code viewWidth x viewHeight} with an integer grid.
     *
     * <p>Returns {@code null} for any degenerate input, so callers can keep the natural layout
     * instead of dividing by zero or producing a non-finite canvas transform.</p>
     */
    static FillGeometry fill(int viewWidth, int viewHeight, int columns, int rows,
                             float naturalCellWidth, float naturalRowHeight) {
        final boolean viewValid = viewWidth > 0 && viewHeight > 0;
        final boolean gridValid = columns > 0 && rows > 0;
        final boolean cellValid = naturalCellWidth > 0f && FiniteMath.isFinite(naturalCellWidth);
        final boolean rowValid = naturalRowHeight > 0f && FiniteMath.isFinite(naturalRowHeight);
        if (!viewValid || !gridValid || !cellValid || !rowValid) {
            return null;
        }
        final float cellWidth = viewWidth / (float) columns;
        final float rowHeight = viewHeight / (float) rows;
        final float scaleX = cellWidth / naturalCellWidth;
        final float scaleY = rowHeight / naturalRowHeight;
        final boolean cellWidthValid = cellWidth > 0f && FiniteMath.isFinite(cellWidth);
        final boolean rowHeightValid = rowHeight > 0f && FiniteMath.isFinite(rowHeight);
        final boolean scaleXValid = scaleX > 0f && FiniteMath.isFinite(scaleX);
        final boolean scaleYValid = scaleY > 0f && FiniteMath.isFinite(scaleY);
        if (!cellWidthValid || !rowHeightValid || !scaleXValid || !scaleYValid) {
            return null;
        }
        return new FillGeometry(cellWidth, rowHeight, scaleX, scaleY);
    }

    /**
     * One visual cell or row boundary, rounded to a whole pixel.
     *
     * <p>All boundaries are derived from the same origin and pitch, so neighbouring cells share
     * the exact same pixel edge. Drawing each cell's background from its own rounded left/top and
     * right/bottom would round the shared edge twice and can leave a one-pixel seam between them.</p>
     */
    static int visualBoundary(float origin, float pitch, int index) {
        return Math.round(origin + index * pitch);
    }

    /**
     * Compute the visible part of the glyph grid in view coordinates.
     *
     * <p>{@code gridLeft}/{@code gridTop} are the visual origin of the grid, and
     * {@code fontWidth}/{@code lineSpacing} are its visual cell size. {@code gridTop} includes
     * any elastic over-drag, so the result is clipped to the view just like the pixels the view
     * can actually paint.</p>
     *
     * @param viewWidth   terminal view width in pixels
     * @param viewHeight  terminal view height in pixels
     * @param columns     emulator column count
     * @param rows        emulator row count
     * @param fontWidth   visual glyph cell width in pixels
     * @param lineSpacing visual row pitch in pixels
     * @param gridLeft    left edge of the grid in view coordinates
     * @param gridTop     top edge of the grid in view coordinates
     * @param out         receives the bounds; set empty when there is no drawable grid
     * @return true when {@code out} contains a non-empty grid
     */
    public static boolean visibleBounds(int viewWidth, int viewHeight,
                                        int columns, int rows,
                                        float fontWidth, float lineSpacing,
                                        float gridLeft, float gridTop,
                                        Rect out) {
        out.setEmpty();
        final boolean viewValid = viewWidth > 0 && viewHeight > 0;
        final boolean gridValid = columns > 0 && rows > 0;
        final boolean fontValid = fontWidth > 0f && FiniteMath.isFinite(fontWidth);
        final boolean spacingValid = lineSpacing > 0f && FiniteMath.isFinite(lineSpacing);
        if (!viewValid || !gridValid || !fontValid || !spacingValid) {
            return false;
        }

        final int left = Math.round(gridLeft);
        final int top = Math.round(gridTop);
        final int right = Math.round(gridLeft + columns * fontWidth);
        final int bottom = Math.round(gridTop + rows * lineSpacing);
        out.set(left, top, right, bottom);
        return out.intersect(0, 0, viewWidth, viewHeight);
    }
}
