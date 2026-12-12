package com.termux.view;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;

import androidx.annotation.Nullable;

import com.termux.terminal.ScreenSnapshot;

/**
 * Draws one z band of Kitty image placements.
 *
 * <p>This is the single image pass used by the live terminal and the overview rasterizer. The
 * host supplies either the current published snapshot plus a bitmap cache, or an immutable
 * {@link KittyImageFrame} captured for a background raster. Placement ordering, source cropping,
 * under/over band selection and canvas drawing live here, not in either host.</p>
 */
final class KittyImageLayer {

    interface BitmapProvider {
        @Nullable
        Bitmap bitmapFor(ScreenSnapshot.ImagePlacement placement);
    }

    @Nullable
    private final ScreenSnapshot mSnapshot;
    @Nullable
    private final KittyImageFrame mFrame;
    @Nullable
    private final BitmapProvider mBitmaps;
    private final Paint mImagePaint =
        new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Rect mImageSrcRect = new Rect();
    private final Rect mImageDstRect = new Rect();

    KittyImageLayer(ScreenSnapshot snapshot, BitmapProvider bitmaps) {
        mSnapshot = snapshot;
        mFrame = null;
        mBitmaps = bitmaps;
    }

    KittyImageLayer(KittyImageFrame frame) {
        mSnapshot = null;
        mFrame = frame;
        mBitmaps = null;
    }

    /** Whether this frame has a placement that belongs below the glyph layer. */
    boolean hasUnderlay() {
        final int count = imageCount();
        for (int index = 0; index < count; index++) {
            if (placementAt(index).zIndex < 0) {
                return true;
            }
        }
        return false;
    }

    /**
     * Draw one z band. {@code underBand} selects negative placements; all other placements are
     * the overlay band. {@code renderTopRow} is the first terminal row represented by
     * {@code geometry}.
     */
    void draw(Canvas canvas, KittyImageGeometry geometry, int renderTopRow, boolean underBand) {
        final int count = imageCount();
        if (count == 0) {
            return;
        }
        final float cellWidth = geometry.cellWidth;
        final float cellHeight = geometry.cellHeight;
        if (cellWidth <= 0f || cellHeight <= 0f) {
            return;
        }
        final int snapshotTopRow = snapshotTopRow();
        for (int index = 0; index < count; index++) {
            ScreenSnapshot.ImagePlacement placement = placementAt(index);
            if ((placement.zIndex < 0) != underBand) {
                continue;
            }
            Bitmap bitmap = bitmapAt(index, placement);
            if (bitmap == null) {
                continue;
            }
            final int bitmapWidth = bitmap.getWidth();
            final int bitmapHeight = bitmap.getHeight();
            if (bitmapWidth <= 0 || bitmapHeight <= 0) {
                continue;
            }

            final int sourceX = Math.max(0, Math.min(placement.srcX, bitmapWidth));
            final int sourceY = Math.max(0, Math.min(placement.srcY, bitmapHeight));
            final int sourceWidth = placement.srcWidth > 0
                ? Math.min(placement.srcWidth, bitmapWidth - sourceX)
                : bitmapWidth - sourceX;
            final int sourceHeight = placement.srcHeight > 0
                ? Math.min(placement.srcHeight, bitmapHeight - sourceY)
                : bitmapHeight - sourceY;
            if (sourceWidth <= 0 || sourceHeight <= 0) {
                continue;
            }

            final float width = placement.colSpan > 0
                ? placement.colSpan * cellWidth
                : (placement.destWidthPx > 0 ? placement.destWidthPx : bitmapWidth);
            final float height = placement.rowSpan > 0
                ? placement.rowSpan * cellHeight
                : (placement.destHeightPx > 0 ? placement.destHeightPx : bitmapHeight);
            if (width <= 0f || height <= 0f) {
                continue;
            }

            final int screenRow = snapshotTopRow + placement.viewportRow - renderTopRow;
            final float left = geometry.gridLeft + placement.viewportCol * cellWidth;
            final float top = geometry.gridTop + screenRow * cellHeight;
            mImageSrcRect.set(sourceX, sourceY, sourceX + sourceWidth,
                sourceY + sourceHeight);
            mImageDstRect.set(Math.round(left), Math.round(top),
                Math.round(left + width), Math.round(top + height));
            canvas.drawBitmap(bitmap, mImageSrcRect, mImageDstRect, mImagePaint);
        }
    }

    private int imageCount() {
        return mFrame != null ? mFrame.getImageCount() : mSnapshot.getImageCount();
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
