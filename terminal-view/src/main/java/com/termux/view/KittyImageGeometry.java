package com.termux.view;

/**
 * Canvas-space geometry shared by the live terminal and the overview rasterizer.
 *
 * <p>The text renderer already maps its natural cell grid into the caller's canvas with one
 * scale and translate. This value object carries exactly that mapping to the image pass, so both
 * hosts draw Kitty placements with the same cell pitch, origin and pixel scale. It is immutable
 * and deliberately has no Android dependencies.</p>
 */
final class KittyImageGeometry {

    /** X coordinate of the top-left corner of cell {@code (0, renderTopRow)}. */
    final float gridLeft;
    /** Y coordinate of the top-left corner of cell {@code (0, renderTopRow)}. */
    final float gridTop;
    /** Cell width in canvas pixels. */
    final float cellWidth;
    /** Cell height in canvas pixels. */
    final float cellHeight;
    /** Scale from natural terminal image pixels to canvas pixels on the X axis. */
    final float pixelScaleX;
    /** Scale from natural terminal image pixels to canvas pixels on the Y axis. */
    final float pixelScaleY;

    KittyImageGeometry(float gridLeft, float gridTop, float cellWidth, float cellHeight,
                       float pixelScaleX, float pixelScaleY) {
        this.gridLeft = gridLeft;
        this.gridTop = gridTop;
        this.cellWidth = cellWidth;
        this.cellHeight = cellHeight;
        this.pixelScaleX = pixelScaleX;
        this.pixelScaleY = pixelScaleY;
    }
}
