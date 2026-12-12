package com.termux.view;

import android.graphics.Bitmap;
import android.util.LruCache;

import androidx.annotation.Nullable;

import com.termux.terminal.ScreenSnapshot;

import java.nio.ByteBuffer;
import java.util.HashSet;
import java.util.Set;

/**
 * UI-thread bitmap cache for Kitty images published by the Ghostty worker.
 *
 * <p>The core exposes raw RGB/RGBA pixels in {@link ScreenSnapshot}; the Canvas renderer needs a
 * {@link Bitmap}. Entries are keyed by image id and reused while the published
 * {@code imageGeneration} is unchanged, mirroring the generation check in the Compose GL texture
 * cache. Ids that disappear from the visible snapshot are dropped so scrollback cannot pin image
 * memory forever, and the cache is bounded in bytes because the native image store can be much
 * larger than the Java heap.</p>
 */
public final class TerminalImageCache {

    /** Matches the reference Java-side budget: independent of the native 64 MB image store. */
    public static final int DEFAULT_MAX_BYTES = 32 * 1024 * 1024;
    /**
     * Per-card budget for the overview. Cards keep their own cache because Kitty image ids are
     * session-local; a single shared cache keyed by id would mix sessions.
     */
    public static final int OVERVIEW_MAX_BYTES = 8 * 1024 * 1024;

    static final class Entry {
        final long generation;
        final Bitmap bitmap;

        Entry(long generation, Bitmap bitmap) {
            this.generation = generation;
            this.bitmap = bitmap;
        }
    }

    private final LruCache<Integer, Entry> mEntries;

    public TerminalImageCache() {
        this(DEFAULT_MAX_BYTES);
    }

    public TerminalImageCache(int maxBytes) {
        if (maxBytes <= 0) {
            throw new IllegalArgumentException("maxBytes must be positive");
        }
        mEntries = new LruCache<Integer, Entry>(maxBytes) {
            @Override
            protected int sizeOf(Integer key, Entry value) {
                // getAllocationByteCount() is the memory the bitmap actually holds, which is
                // what matters here; byteCount would under-count a reused row-aligned bitmap.
                return Math.max(1, Math.min(Integer.MAX_VALUE,
                    value.bitmap.getAllocationByteCount()));
            }
        };
    }

    /** Bitmap for one placement, or {@code null} while its generation is not cached yet. */
    @Nullable
    Bitmap bitmapFor(ScreenSnapshot.ImagePlacement placement) {
        Entry entry = mEntries.get(placement.imageId);
        return entry != null && entry.generation == placement.imageGeneration
            ? entry.bitmap : null;
    }

    /**
     * Copy the visible placements and their decoded bitmaps into an immutable frame.
     *
     * <p>Call {@link #update(ScreenSnapshot)} first on the main thread. The returned frame keeps
     * bitmap references alive while a background raster uses it; cache eviction only drops its
     * own reference and never recycles a bitmap.</p>
     */
    @Nullable
    public KittyImageFrame snapshotFrame(@Nullable ScreenSnapshot snapshot) {
        if (snapshot == null || snapshot.getImageCount() == 0) {
            return null;
        }
        final int count = snapshot.getImageCount();
        ScreenSnapshot.ImagePlacement[] placements = new ScreenSnapshot.ImagePlacement[count];
        Bitmap[] bitmaps = new Bitmap[count];
        for (int i = 0; i < count; i++) {
            ScreenSnapshot.ImagePlacement placement = snapshot.getImagePlacement(i);
            placements[i] = placement;
            Entry entry = mEntries.get(placement.imageId);
            if (entry != null && entry.generation == placement.imageGeneration) {
                bitmaps[i] = entry.bitmap;
            }
        }
        return new KittyImageFrame(placements, bitmaps, count, snapshot.getTopRow());
    }

    /** Rebuild entries for the visible placements, decoding only new image generations. */
    public void update(@Nullable ScreenSnapshot snapshot) {
        if (snapshot == null || snapshot.getImageCount() == 0) {
            clear();
            return;
        }

        final int count = snapshot.getImageCount();
        final Set<Integer> activeIds = new HashSet<>(count);
        for (int i = 0; i < count; i++) {
            ScreenSnapshot.ImagePlacement placement = snapshot.getImagePlacement(i);
            activeIds.add(placement.imageId);
            Entry existing = mEntries.get(placement.imageId);
            if (existing != null && existing.generation == placement.imageGeneration) {
                continue;
            }
            Bitmap bitmap = decode(snapshot, placement);
            if (bitmap != null) {
                mEntries.put(placement.imageId, new Entry(placement.imageGeneration, bitmap));
            } else {
                mEntries.remove(placement.imageId);
            }
        }

        for (Integer imageId : mEntries.snapshot().keySet()) {
            if (!activeIds.contains(imageId)) {
                mEntries.remove(imageId);
            }
        }
    }

    public void clear() {
        mEntries.evictAll();
    }

    /** Drop least-recently-used bitmaps until the cache is within {@code maxBytes}. */
    public void trimToSize(int maxBytes) {
        mEntries.trimToSize(Math.max(0, maxBytes));
    }

    /**
     * Decodes one placement's raw pixel slice. Pixel format 1 is RGB (three bytes per pixel);
     * every other format is treated as RGBA, matching the Compose texture cache.
     */
    @Nullable
    private static Bitmap decode(ScreenSnapshot snapshot, ScreenSnapshot.ImagePlacement placement) {
        if (placement.bufferOffset < 0 || placement.bufferLen <= 0) {
            return null;
        }
        ByteBuffer pixels = snapshot.getImagePixelBuffer();
        if (pixels == null) {
            return null;
        }

        final long offset = placement.bufferOffset;
        final long length = placement.bufferLen;
        if (offset + length > pixels.limit()) {
            return null;
        }

        final int width = firstPositive(placement.imageWidth, placement.srcWidth,
            placement.destWidthPx);
        final int height = firstPositive(placement.imageHeight, placement.srcHeight,
            placement.destHeightPx);
        if (width <= 0 || height <= 0) {
            return null;
        }

        final int bytesPerPixel = placement.pixelFormat == 1 ? 3 : 4;
        final long needed = (long) width * height * bytesPerPixel;
        if (length < needed) {
            return null;
        }

        pixels.position(placement.bufferOffset);
        pixels.limit(placement.bufferOffset + placement.bufferLen);
        ByteBuffer source = pixels.slice();
        try {
            int[] argb = new int[width * height];
            for (int i = 0; i < argb.length; i++) {
                int r = source.get() & 0xFF;
                int g = source.get() & 0xFF;
                int b = source.get() & 0xFF;
                int a = bytesPerPixel == 4 ? source.get() & 0xFF : 0xFF;
                argb[i] = (a << 24) | (r << 16) | (g << 8) | b;
            }
            return Bitmap.createBitmap(argb, width, height, Bitmap.Config.ARGB_8888);
        } catch (OutOfMemoryError error) {
            // A single oversized image must not take the whole frame down. The placement is
            // skipped and the native store remains authoritative for a later retry.
            return null;
        }
    }

    private static int firstPositive(int first, int second, int third) {
        if (first > 0) {
            return first;
        }
        if (second > 0) {
            return second;
        }
        return third;
    }
}
