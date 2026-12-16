package com.termux.view;

import android.graphics.Bitmap;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.Nullable;

import com.termux.terminal.KittyImagePayloadStore;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

/**
 * Off-main-thread Kitty image decoder.
 *
 * <p>Decoding raw RGBA/RGB payloads into {@link Bitmap}s (and the per-pixel channel conversion that
 * cannot use {@code copyPixelsFromBuffer} safely until the premultiplied-alpha path is verified) is
 * the expensive part of the image pass. It runs on a small low-priority pool; results are posted
 * back to the main looper for cache insertion. Large images are decimated to a bounded pixel count
 * so one oversized image can neither exhaust the heap nor thrash the cache.</p>
 */
final class KittyImageDecoder {

    /** Maximum decoded pixels for a single image (ARGBA_8888: ~32 MiB at 8M px). */
    private static final int MAX_PIXELS_PER_IMAGE = 8 * 1024 * 1024 / 4;

    private static final ExecutorService EXECUTOR = Executors.newFixedThreadPool(2,
        new ThreadFactory() {
            @Override
            public Thread newThread(Runnable runnable) {
                Thread thread = new Thread(runnable, "kitty-image-decode");
                thread.setDaemon(true);
                thread.setPriority(Thread.MIN_PRIORITY);
                return thread;
            }
        });
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    interface Callback {
        void onDecoded(int imageId, long generation, @Nullable Bitmap bitmap);
    }

    private KittyImageDecoder() {
    }

    static void submit(Runnable task) {
        EXECUTOR.execute(task);
    }

    static void postToMain(Runnable task) {
        MAIN.post(task);
    }

    /**
     * Decode one payload into an ARGB_8888 bitmap on the calling (worker) thread.
     *
     * @param maxPixels       hard cap on the decoded pixel count.
     * @param maxDimensionPx  when positive, the decoded bitmap fits inside this square (overview
     *                        thumbnails); {@code <= 0} decodes at full size.
     * @return the bitmap, or {@code null} when the payload is malformed or allocation fails.
     */
    @Nullable
    static Bitmap decode(@Nullable KittyImagePayloadStore.Payload payload, int maxPixels,
                         int maxDimensionPx) {
        if (payload == null || payload.data == null) {
            return null;
        }
        final int width = payload.width;
        final int height = payload.height;
        if (width <= 0 || height <= 0) {
            return null;
        }
        final int bytesPerPixel = payload.transportFormat == 1 ? 3 : 4;
        final long needed = (long) width * height * bytesPerPixel;
        if (payload.data.length < needed) {
            return null;
        }

        int step = 1;
        if (maxDimensionPx > 0) {
            final int longest = Math.max(width, height);
            step = Math.max(1, (longest + maxDimensionPx - 1) / maxDimensionPx);
        }
        final int targetPixels = Math.max(1, Math.min(MAX_PIXELS_PER_IMAGE, maxPixels));
        final long decimatedPixels = (long) ((width + step - 1) / step) * ((height + step - 1) / step);
        if (decimatedPixels > targetPixels) {
            final int pixelStep = (int) Math.ceil(Math.sqrt((double) decimatedPixels / (double) targetPixels));
            step = Math.max(step, pixelStep);
        }
        final int targetWidth = Math.max(1, (width + step - 1) / step);
        final int targetHeight = Math.max(1, (height + step - 1) / step);
        final int[] argb = new int[targetWidth * targetHeight];
        final byte[] data = payload.data;
        int out = 0;
        for (int ty = 0; ty < targetHeight; ty++) {
            final int sy = Math.min(height - 1, ty * step);
            int base = sy * width * bytesPerPixel;
            for (int tx = 0; tx < targetWidth; tx++) {
                final int sx = Math.min(width - 1, tx * step);
                final int index = base + sx * bytesPerPixel;
                final int r = data[index] & 0xFF;
                final int g = data[index + 1] & 0xFF;
                final int b = data[index + 2] & 0xFF;
                final int a = bytesPerPixel == 4 ? data[index + 3] & 0xFF : 0xFF;
                argb[out++] = (a << 24) | (r << 16) | (g << 8) | b;
            }
        }
        try {
            return Bitmap.createBitmap(argb, targetWidth, targetHeight, Bitmap.Config.ARGB_8888);
        } catch (OutOfMemoryError | RuntimeException error) {
            return null;
        }
    }
}
