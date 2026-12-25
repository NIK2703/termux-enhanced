package com.termux.view;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;

import androidx.annotation.Nullable;

import com.termux.terminal.ScreenSnapshot;

import java.lang.ref.WeakReference;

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
     * Destination bounds computed once by {@link #prepareDestination} before the bitmap lookup
     * and reused by {@link #drawPlacement}: normal placements already know their pixel or cell
     * size, so the same projection and four roundings do not need to run twice per image.
     */
    private int mPreparedLeft;
    private int mPreparedTop;
    private int mPreparedRight;
    private int mPreparedBottom;
    private boolean mDestinationPrepared;
    /**
     * Layer boundaries of the placement list, mirroring Ghostty's {@code kitty_bg_end} and
     * {@code kitty_text_end}. Placements are sorted by layer, so each draw pass is a contiguous
     * range and the presence checks are O(1).
     */
    private int mBelowBackgroundEnd;
    private int mBelowTextEnd;
    /**
     * Last placement-list identity whose leading layer ranges were computed. Mirrors Ghostty's
     * update generation gate: a stable published snapshot skips the layer-boundary scan every
     * frame. The weak reference avoids retaining an idle snapshot (unbind still drops the bound
     * image state); a generation or count change recomputes.
     */
    @Nullable
    private WeakReference<ScreenSnapshot> mLastLayerSnapshot;
    private long mLastLayerGeneration;
    private int mLastLayerCount = -1;
    private int mCachedBelowBackgroundEnd;
    private int mCachedBelowTextEnd;
    /**
     * Cached result of {@link #computeUnderlayBand} for the same published snapshot,
     * placement list and grid geometry. A static frame (cursor blink, output in other rows)
     * then skips the per-placement row scan; the snapshot is weakly held like the layer-ends
     * cache and geometry is compared field-by-field so any scale/offset change recomputes.
     */
    @Nullable
    private WeakReference<ScreenSnapshot> mUnderlayBandSnapshot;
    private long mUnderlayBandGeneration;
    private int mUnderlayBandCount;
    private float mUnderlayBandGridLeft;
    private float mUnderlayBandGridRight;
    private float mUnderlayBandCellWidth;
    private float mUnderlayBandCellHeight;
    private float mUnderlayBandPixelScaleX;
    private float mUnderlayBandPixelScaleY;
    private int mUnderlayBandRenderTopRow;
    private int mUnderlayBandRowCount;
    private int mUnderlayBandFirst;
    private int mUnderlayBandEnd;
    private boolean mUnderlayBandHasBand;
    private boolean mUnderlayBandValid;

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
        final int count = snapshot.getImageCount();
        final long generation = snapshot.getPlacementsGeneration();
        final ScreenSnapshot last = mLastLayerSnapshot != null ? mLastLayerSnapshot.get() : null;
        if (last == snapshot && mLastLayerCount == count
                && mLastLayerGeneration == generation) {
            mBelowBackgroundEnd = mCachedBelowBackgroundEnd;
            mBelowTextEnd = mCachedBelowTextEnd;
            return;
        }
        computeLayerEnds();
        mCachedBelowBackgroundEnd = mBelowBackgroundEnd;
        mCachedBelowTextEnd = mBelowTextEnd;
        mLastLayerCount = count;
        mLastLayerGeneration = generation;
        if (last != snapshot) {
            mLastLayerSnapshot = new WeakReference<>(snapshot);
        }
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
        final ScreenSnapshot snapshot = mSnapshot;
        if (snapshot != null && matchesUnderlayBandCache(snapshot, geometry, renderTopRow,
                rowCount)) {
            if (!mUnderlayBandHasBand) {
                return false;
            }
            out[0] = mUnderlayBandFirst;
            out[1] = mUnderlayBandEnd;
            return true;
        }
        final int snapshotOffset = snapshotTopRow() - renderTopRow;
        int first = Integer.MAX_VALUE;
        int end = Integer.MIN_VALUE;
        for (int index = 0; index < underlayCount; index++) {
            ScreenSnapshot.ImagePlacement placement = placementAt(index);
            if (!placement.isUnderlay()) {
                continue;
            }
            // Cull placements that cannot affect any visible row or column, like Ghostty's
            // image renderer before an underlay splits the row-picture path. Clamping each
            // placement individually matters: an image far above and another far below the
            // viewport must not widen their union into the whole viewport band.
            final boolean hasWidth = placement.destWidthPx > 0 || placement.colSpan > 0;
            if (hasWidth) {
                final float widthPx = placement.destWidthPx > 0
                    ? placement.destWidthPx * geometry.pixelScaleX
                    : placement.colSpan * geometry.cellWidth;
                final float leftPx = geometry.gridLeft + placement.viewportCol * geometry.cellWidth
                    + placement.offsetX * geometry.pixelScaleX;
                if (widthPx <= 0f || leftPx + widthPx <= geometry.gridLeft
                        || leftPx >= geometry.gridRight) {
                    continue;
                }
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
            if (rowEnd <= 0 || rowStart >= rowCount) {
                continue;
            }
            if (rowEnd > rowStart) {
                first = Math.min(first, Math.max(0, rowStart));
                end = Math.max(end, Math.min(rowCount, rowEnd));
            }
        }
        final boolean hasBand = end > first;
        if (hasBand) {
            out[0] = first;
            out[1] = end;
        }
        if (snapshot != null) {
            mUnderlayBandSnapshot = new WeakReference<>(snapshot);
            mUnderlayBandGeneration = snapshot.getPlacementsGeneration();
            mUnderlayBandCount = snapshot.getImageCount();
            mUnderlayBandGridLeft = geometry.gridLeft;
            mUnderlayBandGridRight = geometry.gridRight;
            mUnderlayBandCellWidth = geometry.cellWidth;
            mUnderlayBandCellHeight = geometry.cellHeight;
            mUnderlayBandPixelScaleX = geometry.pixelScaleX;
            mUnderlayBandPixelScaleY = geometry.pixelScaleY;
            mUnderlayBandRenderTopRow = renderTopRow;
            mUnderlayBandRowCount = rowCount;
            mUnderlayBandFirst = first;
            mUnderlayBandEnd = end;
            mUnderlayBandHasBand = hasBand;
            mUnderlayBandValid = true;
        } else {
            mUnderlayBandValid = false;
        }
        return hasBand && out[0] < out[1];
    }

    private boolean matchesUnderlayBandCache(ScreenSnapshot snapshot, KittyImageGeometry geometry,
                                             int renderTopRow, int rowCount) {
        if (!mUnderlayBandValid || mUnderlayBandSnapshot == null
                || mUnderlayBandSnapshot.get() != snapshot
                || mUnderlayBandGeneration != snapshot.getPlacementsGeneration()
                || mUnderlayBandCount != snapshot.getImageCount()
                || mUnderlayBandGridLeft != geometry.gridLeft
                || mUnderlayBandGridRight != geometry.gridRight
                || mUnderlayBandCellWidth != geometry.cellWidth
                || mUnderlayBandCellHeight != geometry.cellHeight
                || mUnderlayBandPixelScaleX != geometry.pixelScaleX
                || mUnderlayBandPixelScaleY != geometry.pixelScaleY
                || mUnderlayBandRenderTopRow != renderTopRow
                || mUnderlayBandRowCount != rowCount) {
            return false;
        }
        return true;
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
                if (!prepareDestination(geometry, snapshotTopRow, placement, renderTopRow,
                        cellWidth, cellHeight)) {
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

    /**
     * Cheap viewport rejection before a bitmap lookup, storing the projected destination bounds
     * for {@link #drawPlacement}. The placement's destination size is fully known from its Kitty
     * geometry fields for normal placements (pixel size or cell span); only the rare placement
     * that falls back to the decoded bitmap size leaves {@link #mDestinationPrepared} false so
     * drawPlacement() finishes the check after the bitmap is fetched. Mirrors Ghostty's image
     * draw culling before texture work.
     */
    private boolean prepareDestination(KittyImageGeometry geometry, int snapshotTopRow,
                                       ScreenSnapshot.ImagePlacement placement,
                                       int renderTopRow, float cellWidth, float cellHeight) {
        mDestinationPrepared = false;
        final boolean hasWidth = placement.destWidthPx > 0 || placement.colSpan > 0;
        final boolean hasHeight = placement.destHeightPx > 0 || placement.rowSpan > 0;
        if (!hasWidth || !hasHeight) {
            return true;
        }
        final float width = placement.destWidthPx > 0
            ? placement.destWidthPx * geometry.pixelScaleX
            : placement.colSpan * cellWidth;
        final float height = placement.destHeightPx > 0
            ? placement.destHeightPx * geometry.pixelScaleY
            : placement.rowSpan * cellHeight;
        if (width <= 0f || height <= 0f) {
            return false;
        }
        final float left = placementLeft(geometry, placement, cellWidth);
        final float top = placementTop(geometry, placement, snapshotTopRow, renderTopRow, cellHeight);
        final int dstLeft = Math.round(left);
        final int dstTop = Math.round(top);
        final int dstRight = Math.round(left + width);
        final int dstBottom = Math.round(top + height);
        if (isOutsideGrid(dstLeft, dstTop, dstRight, dstBottom, geometry)) {
            return false;
        }
        mPreparedLeft = dstLeft;
        mPreparedTop = dstTop;
        mPreparedRight = dstRight;
        mPreparedBottom = dstBottom;
        mDestinationPrepared = true;
        return true;
    }

    private static boolean isOutsideGrid(int dstLeft, int dstTop, int dstRight, int dstBottom,
                                         KittyImageGeometry geometry) {
        return dstRight <= dstLeft || dstBottom <= dstTop
            || dstRight <= geometry.gridLeft || dstLeft >= geometry.gridRight
            || dstBottom <= geometry.gridTop || dstTop >= geometry.gridBottom;
    }

    private static float placementLeft(KittyImageGeometry geometry,
                                       ScreenSnapshot.ImagePlacement placement, float cellWidth) {
        return geometry.gridLeft + placement.viewportCol * cellWidth
            + placement.offsetX * geometry.pixelScaleX;
    }

    private static float placementTop(KittyImageGeometry geometry,
                                      ScreenSnapshot.ImagePlacement placement,
                                      int snapshotTopRow, int renderTopRow, float cellHeight) {
        final int screenRow = snapshotTopRow + placement.viewportRow - renderTopRow;
        return geometry.gridTop + screenRow * cellHeight
            + placement.offsetY * geometry.pixelScaleY;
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

        int sourceX = FiniteMath.clamp(Math.round(placement.sourceX * sourceScaleX), 0, bitmapWidth);
        int sourceY = FiniteMath.clamp(Math.round(placement.sourceY * sourceScaleY), 0, bitmapHeight);
        int sourceWidth = placement.sourceWidth > 0
            ? Math.round(placement.sourceWidth * sourceScaleX)
            : bitmapWidth - sourceX;
        int sourceHeight = placement.sourceHeight > 0
            ? Math.round(placement.sourceHeight * sourceScaleY)
            : bitmapHeight - sourceY;
        sourceWidth = FiniteMath.clamp(sourceWidth, 1, bitmapWidth - sourceX);
        sourceHeight = FiniteMath.clamp(sourceHeight, 1, bitmapHeight - sourceY);
        if (sourceWidth <= 0 || sourceHeight <= 0) {
            return;
        }

        final int dstLeft;
        final int dstTop;
        final int dstRight;
        final int dstBottom;
        if (mDestinationPrepared) {
            dstLeft = mPreparedLeft;
            dstTop = mPreparedTop;
            dstRight = mPreparedRight;
            dstBottom = mPreparedBottom;
        } else {
            final float width = placement.destWidthPx > 0
                ? placement.destWidthPx * geometry.pixelScaleX
                : (placement.colSpan > 0 ? placement.colSpan * cellWidth : bitmapWidth);
            final float height = placement.destHeightPx > 0
                ? placement.destHeightPx * geometry.pixelScaleY
                : (placement.rowSpan > 0 ? placement.rowSpan * cellHeight : bitmapHeight);
            if (width <= 0f || height <= 0f) {
                return;
            }

            final float left = placementLeft(geometry, placement, cellWidth);
            final float top = placementTop(geometry, placement, snapshotTopRow, renderTopRow, cellHeight);

            dstLeft = Math.round(left);
            dstTop = Math.round(top);
            dstRight = Math.round(left + width);
            dstBottom = Math.round(top + height);
            // Skip placements entirely outside the cell grid instead of recording a clipped
            // drawBitmap command for every image in the published history range.
            if (isOutsideGrid(dstLeft, dstTop, dstRight, dstBottom, geometry)) {
                return;
            }
        }
        mImageSrcRect.set(sourceX, sourceY, sourceX + sourceWidth, sourceY + sourceHeight);
        mImageDstRect.set(dstLeft, dstTop, dstRight, dstBottom);
        canvas.drawBitmap(bitmap, mImageSrcRect, mImageDstRect, mImagePaint);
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
