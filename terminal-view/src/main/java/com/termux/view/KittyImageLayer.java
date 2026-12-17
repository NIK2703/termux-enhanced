package com.termux.view;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;

import androidx.annotation.Nullable;

import com.termux.terminal.ScreenSnapshot;

/**
 * Draws one image layer band of Kitty image placements.
 *
 * <p>This is the single image pass used by the live terminal and the overview rasterizer. The
 * host supplies either the current published snapshot plus a bitmap cache, or an immutable
 * {@link KittyImageFrame} captured for a background raster. Placement ordering, source cropping,
 * the three Ghostty layers and canvas drawing live here, not in either host.</p>
 */
final class KittyImageLayer {

    interface BitmapProvider {
        @Nullable
        Bitmap bitmapFor(ScreenSnapshot.ImagePlacement placement);
    }

    @Nullable
    private ScreenSnapshot mSnapshot;
    @Nullable
    private KittyImageFrame mFrame;
    @Nullable
    private BitmapProvider mBitmaps;
    private final Paint mImagePaint =
        new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Rect mImageSrcRect = new Rect();
    private final Rect mImageDstRect = new Rect();
    /**
     * Layer boundaries of the placement list, mirroring Ghostty's {@code kitty_bg_end} and
     * {@code kitty_text_end}. Placements are sorted by layer, so each draw pass is a contiguous
     * range and the presence checks are O(1).
     */
    private int mBelowBackgroundEnd;
    private int mBelowTextEnd;

    KittyImageLayer() {
    }

    /**
     * Bind this reusable layer to a published snapshot for the next draw. The Paint, rects and
     * layer bounds live for the lifetime of the layer instead of being rebuilt every frame.
     */
    void bind(ScreenSnapshot snapshot, BitmapProvider bitmaps) {
        mSnapshot = snapshot;
        mFrame = null;
        mBitmaps = bitmaps;
        computeLayerEnds();
    }

    /** Bind this reusable layer to a captured immutable frame for one background raster. */
    void bind(KittyImageFrame frame) {
        mSnapshot = null;
        mFrame = frame;
        mBitmaps = null;
        computeLayerEnds();
    }

    /** Drop the bound snapshot/frame so an idle layer does not retain image state. */
    void unbind() {
        mSnapshot = null;
        mFrame = null;
        mBitmaps = null;
        mBelowBackgroundEnd = 0;
        mBelowTextEnd = 0;
    }

    private void computeLayerEnds() {
        final int count = getImageCount();
        int bgEnd = 0;
        while (bgEnd < count
                && placementAt(bgEnd).layer
                    == ScreenSnapshot.ImagePlacement.LAYER_BELOW_BACKGROUND) {
            bgEnd++;
        }
        int textEnd = bgEnd;
        while (textEnd < count
                && placementAt(textEnd).layer
                    == ScreenSnapshot.ImagePlacement.LAYER_BELOW_TEXT) {
            textEnd++;
        }
        mBelowBackgroundEnd = bgEnd;
        mBelowTextEnd = textEnd;
    }

    int getImageCount() {
        if (mFrame != null) {
            return mFrame.getImageCount();
        }
        return mSnapshot != null ? mSnapshot.getImageCount() : 0;
    }

    /** Whether this frame has a placement that belongs below cell backgrounds. */
    boolean hasBelowBackground() {
        return mBelowBackgroundEnd > 0;
    }

    /** Whether this frame has a placement that belongs above cell backgrounds and below text. */
    boolean hasBelowText() {
        return mBelowTextEnd > mBelowBackgroundEnd;
    }

    /**
     * Compute the viewport row band covered by underlay placements.
     *
     * <p>The band is expressed in rows relative to {@code renderTopRow} and clamped to
     * {@code [0, rowCount)}. A row outside the band has no underlay pixel and can keep its cached
     * row picture; only the rows inside it need the background/image/text split.</p>
     *
     * @param out receives {@code {firstRow, endRowExclusive}}.
     * @return true when at least one visible row is covered.
     */
    boolean computeUnderlayBand(KittyImageGeometry geometry, int renderTopRow, int rowCount,
                                int[] out) {
        final int underlayCount = mBelowTextEnd;
        if (underlayCount == 0 || geometry.cellHeight <= 0f || rowCount <= 0) {
            return false;
        }
        final int snapshotOffset = snapshotTopRow() - renderTopRow;
        int first = Integer.MAX_VALUE;
        int end = Integer.MIN_VALUE;
        for (int index = 0; index < underlayCount; index++) {
            ScreenSnapshot.ImagePlacement placement = placementAt(index);
            if (!placement.isUnderlay()) {
                continue;
            }
            final float topPx = placement.viewportRow * geometry.cellHeight
                + placement.offsetY * geometry.pixelScaleY;
            final float heightPx = placement.destHeightPx > 0
                ? placement.destHeightPx * geometry.pixelScaleY
                : placement.rowSpan * geometry.cellHeight;
            if (heightPx <= 0f) {
                continue;
            }
            final int rowStart = (int) Math.floor(topPx / geometry.cellHeight) + snapshotOffset;
            final int rowEnd = (int) Math.ceil((topPx + heightPx) / geometry.cellHeight)
                + snapshotOffset;
            if (rowEnd > rowStart) {
                first = Math.min(first, rowStart);
                end = Math.max(end, rowEnd);
            }
        }
        if (end <= first) {
            return false;
        }
        out[0] = Math.max(0, first);
        out[1] = Math.min(rowCount, end);
        return out[0] < out[1];
    }

    /**
     * Draw the {@code below_background} band after the base fill and before cell backgrounds.
     * Explicit cell backgrounds, selection and cursor fills then paint over these placements.
     */
    void drawBelowBackground(Canvas canvas, KittyImageGeometry geometry, int renderTopRow) {
        draw(canvas, geometry, renderTopRow,
            ScreenSnapshot.ImagePlacement.LAYER_BELOW_BACKGROUND);
    }

    /**
     * Draw the {@code below_text} band after cell backgrounds and before glyphs. This is the
     * band the split row path once shared with {@code below_background}; keeping them separate
     * matches Ghostty's three-layer order.
     */
    void drawBelowText(Canvas canvas, KittyImageGeometry geometry, int renderTopRow) {
        draw(canvas, geometry, renderTopRow, ScreenSnapshot.ImagePlacement.LAYER_BELOW_TEXT);
    }

    /** Draw the {@code above_text} band after glyphs and decorations. */
    void drawOverlay(Canvas canvas, KittyImageGeometry geometry, int renderTopRow) {
        draw(canvas, geometry, renderTopRow, ScreenSnapshot.ImagePlacement.LAYER_ABOVE_TEXT);
    }

    private void draw(Canvas canvas, KittyImageGeometry geometry, int renderTopRow,
                      int targetLayer) {
        final int startIndex;
        final int endIndex;
        if (targetLayer == ScreenSnapshot.ImagePlacement.LAYER_BELOW_BACKGROUND) {
            startIndex = 0;
            endIndex = mBelowBackgroundEnd;
        } else if (targetLayer == ScreenSnapshot.ImagePlacement.LAYER_BELOW_TEXT) {
            startIndex = mBelowBackgroundEnd;
            endIndex = mBelowTextEnd;
        } else {
            startIndex = mBelowTextEnd;
            endIndex = getImageCount();
        }
        if (endIndex <= startIndex) {
            return;
        }
        final float cellWidth = geometry.cellWidth;
        final float cellHeight = geometry.cellHeight;
        if (cellWidth <= 0f || cellHeight <= 0f) {
            return;
        }
        // All image passes are clipped to the terminal cell grid: placements may start left of
        // the viewport or extend past its right/bottom edge, and must never paint into the
        // letterbox/status area.
        int save = canvas.save();
        canvas.clipRect(geometry.gridLeft, geometry.gridTop,
            geometry.gridRight, geometry.gridBottom);
        try {
            final int snapshotTopRow = snapshotTopRow();
            for (int index = startIndex; index < endIndex; index++) {
                ScreenSnapshot.ImagePlacement placement = placementAt(index);
                if (placement.layer != targetLayer) {
                    continue;
                }
                Bitmap bitmap = bitmapAt(index, placement);
                if (bitmap == null) {
                    continue;
                }
                drawPlacement(canvas, geometry, snapshotTopRow, placement, bitmap, renderTopRow,
                    cellWidth, cellHeight);
            }
        } finally {
            canvas.restoreToCount(save);
        }
    }

    private void drawPlacement(Canvas canvas, KittyImageGeometry geometry, int snapshotTopRow,
                               ScreenSnapshot.ImagePlacement placement, Bitmap bitmap,
                               int renderTopRow, float cellWidth, float cellHeight) {
        final int bitmapWidth = bitmap.getWidth();
        final int bitmapHeight = bitmap.getHeight();
        if (bitmapWidth <= 0 || bitmapHeight <= 0) {
            return;
        }
        // Source crop is expressed in original image pixels. A downscaled bitmap maps it by
        // bitmapSize / imageSize on each axis.
        final int imageWidth = placement.imageWidth > 0 ? placement.imageWidth : bitmapWidth;
        final int imageHeight = placement.imageHeight > 0 ? placement.imageHeight : bitmapHeight;
        final float sourceScaleX = bitmapWidth / (float) imageWidth;
        final float sourceScaleY = bitmapHeight / (float) imageHeight;

        int sourceX = clamp(Math.round(placement.sourceX * sourceScaleX), 0, bitmapWidth);
        int sourceY = clamp(Math.round(placement.sourceY * sourceScaleY), 0, bitmapHeight);
        int sourceWidth = placement.sourceWidth > 0
            ? Math.round(placement.sourceWidth * sourceScaleX)
            : bitmapWidth - sourceX;
        int sourceHeight = placement.sourceHeight > 0
            ? Math.round(placement.sourceHeight * sourceScaleY)
            : bitmapHeight - sourceY;
        sourceWidth = clamp(sourceWidth, 1, bitmapWidth - sourceX);
        sourceHeight = clamp(sourceHeight, 1, bitmapHeight - sourceY);
        if (sourceWidth <= 0 || sourceHeight <= 0) {
            return;
        }

        final float width = placement.destWidthPx > 0
            ? placement.destWidthPx * geometry.pixelScaleX
            : (placement.colSpan > 0 ? placement.colSpan * cellWidth : bitmapWidth);
        final float height = placement.destHeightPx > 0
            ? placement.destHeightPx * geometry.pixelScaleY
            : (placement.rowSpan > 0 ? placement.rowSpan * cellHeight : bitmapHeight);
        if (width <= 0f || height <= 0f) {
            return;
        }

        final float left = geometry.gridLeft + placement.viewportCol * cellWidth
            + placement.offsetX * geometry.pixelScaleX;
        final int screenRow = snapshotTopRow + placement.viewportRow - renderTopRow;
        final float top = geometry.gridTop + screenRow * cellHeight
            + placement.offsetY * geometry.pixelScaleY;

        mImageSrcRect.set(sourceX, sourceY, sourceX + sourceWidth, sourceY + sourceHeight);
        mImageDstRect.set(Math.round(left), Math.round(top),
            Math.round(left + width), Math.round(top + height));
        canvas.drawBitmap(bitmap, mImageSrcRect, mImageDstRect, mImagePaint);
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(value, max));
    }

    private ScreenSnapshot.ImagePlacement placementAt(int index) {
        return mFrame != null ? mFrame.getPlacement(index) : mSnapshot.getImagePlacement(index);
    }

    private int snapshotTopRow() {
        return mFrame != null ? mFrame.getSnapshotTopRow() : mSnapshot.getTopRow();
    }

    @Nullable
    private Bitmap bitmapAt(int index, ScreenSnapshot.ImagePlacement placement) {
        if (mFrame != null) {
            return mFrame.getBitmap(index);
        }
        return mBitmaps != null ? mBitmaps.bitmapFor(placement) : null;
    }
}
