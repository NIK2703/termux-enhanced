package com.termux.view;

import android.graphics.Bitmap;

import androidx.annotation.Nullable;

import com.termux.terminal.ScreenSnapshot;

/**
 * Immutable image slice captured from a published {@link ScreenSnapshot}.
 *
 * <p>The live emulator reuses its snapshot and its pixel buffer, so neither can be handed to the
 * overview raster lane. This frame copies the immutable placement references and keeps the
 * decoded bitmaps alive while the background renderer paints them. Bitmap eviction from the
 * owning cache must therefore not recycle bitmaps; the cache only drops references.</p>
 */
public final class KittyImageFrame {

    private final ScreenSnapshot.ImagePlacement[] mPlacements;
    private final Bitmap[] mBitmaps;
    private final int mCount;
    private final int mSnapshotTopRow;

    KittyImageFrame(ScreenSnapshot.ImagePlacement[] placements, Bitmap[] bitmaps, int count,
                    int snapshotTopRow) {
        mPlacements = placements;
        mBitmaps = bitmaps;
        mCount = count;
        mSnapshotTopRow = snapshotTopRow;
    }

    int getImageCount() {
        return mCount;
    }

    int getSnapshotTopRow() {
        return mSnapshotTopRow;
    }

    ScreenSnapshot.ImagePlacement getPlacement(int index) {
        return mPlacements[index];
    }

    @Nullable
    Bitmap getBitmap(int index) {
        return mBitmaps[index];
    }
}
