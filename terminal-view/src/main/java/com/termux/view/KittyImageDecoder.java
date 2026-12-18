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

    /** Maximum decoded pixels for a single image (ARGB_8888: 8 MiB at 2M px). */
    private static final int MAX_PIXELS_PER_IMAGE = 8 * 1024 * 1024 / 4;

    /** Smallest pixel budget retried after an allocation fails under memory pressure. */
    private static final int MIN_RETRY_PIXELS = 1024;

    /** Maximum temporary RGB pixel buffer used to upload rows (256 KiB). */
    private static final int PIXEL_CHUNK_SIZE = 64 * 1024;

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

        final byte[] data = payload.data;
        int pixelLimit = Math.max(1, Math.min(MAX_PIXELS_PER_IMAGE, maxPixels));
        while (true) {
            final int step = computeStep(width, height, maxDimensionPx, pixelLimit);
            final int targetWidth = Math.max(1, (int) (((long) width + step - 1) / step));
            final int targetHeight = Math.max(1, (int) (((long) height + step - 1) / step));
            try {
                return decodePixels(data, width, height, bytesPerPixel, step,
                    targetWidth, targetHeight);
            } catch (OutOfMemoryError error) {
                final long currentPixels = (long) targetWidth * targetHeight;
                if (currentPixels <= MIN_RETRY_PIXELS) {
                    return null;
                }
                pixelLimit = (int) Math.max(MIN_RETRY_PIXELS,
                    Math.min(pixelLimit / 2L, currentPixels / 2L));
            } catch (RuntimeException error) {
                return null;
            }
        }
    }

    private static int computeStep(int width, int height, int maxDimensionPx, int maxPixels) {
        int step = 1;
        if (maxDimensionPx > 0) {
            final int longest = Math.max(width, height);
            step = (int) Math.max(1L, ((long) longest + maxDimensionPx - 1) / maxDimensionPx);
        }
        final int maxStep = Math.max(width, height);
        long pixels = targetPixels(width, height, step);
        while (pixels > maxPixels && step < maxStep) {
            final double factor = Math.sqrt((double) pixels / (double) maxPixels);
            long next = (long) Math.ceil(step * factor);
            if (next <= step) {
                next = step + 1L;
            }
            if (next > maxStep) {
                next = maxStep;
            }
            step = (int) next;
            pixels = targetPixels(width, height, step);
        }
        return step;
    }

    private static long targetPixels(int width, int height, int step) {
        return (((long) width + step - 1) / step) * (((long) height + step - 1) / step);
    }

    private static Bitmap decodePixels(byte[] data, int width, int height, int bytesPerPixel,
                                       int step, int targetWidth, int targetHeight) {
        Bitmap bitmap = null;
        try {
            bitmap = Bitmap.createBitmap(targetWidth, targetHeight, Bitmap.Config.ARGB_8888);
            if (targetWidth <= PIXEL_CHUNK_SIZE) {
                final int rowsPerChunk =
                    Math.max(1, Math.min(targetHeight, PIXEL_CHUNK_SIZE / targetWidth));
                final int[] buffer = new int[targetWidth * rowsPerChunk];
                for (int y0 = 0; y0 < targetHeight; y0 += rowsPerChunk) {
                    final int rows = Math.min(rowsPerChunk, targetHeight - y0);
                    int out = 0;
                    for (int row = 0; row < rows; row++) {
                        final int ty = y0 + row;
                        final int sy = Math.min(height - 1, ty * step);
                        final int base = sy * width * bytesPerPixel;
                        for (int tx = 0; tx < targetWidth; tx++) {
                            final int sx = Math.min(width - 1, tx * step);
                            final int index = base + sx * bytesPerPixel;
                            buffer[out++] = argb(data, index, bytesPerPixel);
                        }
                    }
                    bitmap.setPixels(buffer, 0, targetWidth, 0, y0, targetWidth, rows);
                }
            } else {
                // Extremely wide, short decodes would otherwise allocate a row buffer as large as
                // the full bitmap; upload them in bounded horizontal slices instead.
                final int[] buffer = new int[PIXEL_CHUNK_SIZE];
                for (int ty = 0; ty < targetHeight; ty++) {
                    final int sy = Math.min(height - 1, ty * step);
                    final int base = sy * width * bytesPerPixel;
                    for (int x0 = 0; x0 < targetWidth; x0 += PIXEL_CHUNK_SIZE) {
                        final int chunkWidth = Math.min(PIXEL_CHUNK_SIZE, targetWidth - x0);
                        int out = 0;
                        for (int i = 0; i < chunkWidth; i++) {
                            final int sx = Math.min(width - 1, (x0 + i) * step);
                            final int index = base + sx * bytesPerPixel;
                            buffer[out++] = argb(data, index, bytesPerPixel);
                        }
                        bitmap.setPixels(buffer, 0, chunkWidth, x0, ty, chunkWidth, 1);
                    }
                }
            }
            return bitmap;
        } catch (OutOfMemoryError | RuntimeException error) {
            if (bitmap != null) {
                bitmap.recycle();
            }
            throw error;
        }
    }

    private static int argb(byte[] data, int index, int bytesPerPixel) {
        final int r = data[index] & 0xFF;
        final int g = data[index + 1] & 0xFF;
        final int b = data[index + 2] & 0xFF;
        final int a = bytesPerPixel == 4 ? data[index + 3] & 0xFF : 0xFF;
        return (a << 24) | (r << 16) | (g << 8) | b;
    }
}
