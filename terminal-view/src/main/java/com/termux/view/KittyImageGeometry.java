package com.termux.view;

/**
 * Canvas-space geometry shared by the live terminal and the overview rasterizer.
 *
 * <p>The text renderer already maps its natural cell grid into the caller's canvas with one
 * scale and translate. This value object carries exactly that mapping to the image pass, so both
 * hosts draw Kitty placements with the same cell pitch, origin and pixel scale. It is reused by
 * the renderer across frames via {@link #set} and deliberately has no Android dependencies.</p>
 *
 * <p>{@code pixelScaleX/Y} convert Ghostty's terminal-pixel units into canvas pixels. They are
 * {@code cellWidth / terminalCellWidthPx}, not the view's content scale: the natural font cell and
 * the terminal cell can differ (especially in the overview preview), and image offsets/sizes from
 * Ghostty are expressed in terminal pixels.</p>
 */
final class KittyImageGeometry {

    /** X coordinate of the top-left corner of cell {@code (0, renderTopRow)}. */
    float gridLeft;
    /** Y coordinate of the top-left corner of cell {@code (0, renderTopRow)}. */
    float gridTop;
    /** Right edge of the terminal cell grid (clip bound). */
    float gridRight;
    /** Bottom edge of the terminal cell grid (clip bound). */
    float gridBottom;
    /** Cell width in canvas pixels. */
    float cellWidth;
    /** Cell height in canvas pixels. */
    float cellHeight;
    /** Ghostty cell width in terminal pixels; {@code <= 0} when unknown. */
    float terminalCellWidthPx;
    /** Ghostty cell height in terminal pixels; {@code <= 0} when unknown. */
    float terminalCellHeightPx;
    /** Scale from terminal image pixels to canvas pixels on the X axis. */
    float pixelScaleX;
    /** Scale from terminal image pixels to canvas pixels on the Y axis. */
    float pixelScaleY;

    void set(float gridLeft, float gridTop, float gridRight, float gridBottom,
             float cellWidth, float cellHeight, float terminalCellWidthPx,
             float terminalCellHeightPx) {
        this.gridLeft = gridLeft;
        this.gridTop = gridTop;
        this.gridRight = gridRight;
        this.gridBottom = gridBottom;
        this.cellWidth = cellWidth;
        this.cellHeight = cellHeight;
        this.terminalCellWidthPx = terminalCellWidthPx;
        this.terminalCellHeightPx = terminalCellHeightPx;
        this.pixelScaleX = terminalCellWidthPx > 0f && cellWidth > 0f
            ? cellWidth / terminalCellWidthPx : 1f;
        this.pixelScaleY = terminalCellHeightPx > 0f && cellHeight > 0f
            ? cellHeight / terminalCellHeightPx : 1f;
    }
}
