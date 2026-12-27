package com.termux.app.terminal.overview.preview;

import android.graphics.Bitmap;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.terminal.TerminalRenderSnapshot;
import com.termux.view.KittyImageFrame;
import com.termux.view.TerminalPreviewRenderer;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Serializes terminal raster work off the main thread.
 *
 * <p>There is one FIFO lane for card previews and one for the live flight frame. Each lane has a
 * single thread and therefore its own stateful {@code TerminalRenderer} cache. A request owns its
 * snapshot and target bitmap; callers coalesce per card or per frame, so the queue never contains
 * more than one pending request for the same surface.</p>
 */
public final class SessionOverviewRasterizer {

    public interface Completion {
        void onRasterComplete(int generation);
    }

    private static final AtomicInteger THREAD_IDS = new AtomicInteger();

    private final Handler mMainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService mPreviewExecutor;
    private final ExecutorService mFrameExecutor;
    private volatile boolean mReleased;

    public SessionOverviewRasterizer() {
        // Preview work is small and bounded, but background priority can starve it for
        // hundreds of milliseconds. DEFAULT stays below the UI/RenderThread and avoids that.
        mPreviewExecutor = Executors.newSingleThreadExecutor(new LaneThreadFactory(
                "overview-preview-raster", Process.THREAD_PRIORITY_DEFAULT));
        mFrameExecutor = Executors.newSingleThreadExecutor(new LaneThreadFactory(
                "overview-frame-raster", Process.THREAD_PRIORITY_DEFAULT));
    }

    public boolean submitPreview(@NonNull TerminalRenderSnapshot snapshot, @NonNull Bitmap target,
                       int textSizeDp, float density, @NonNull Typeface typeface,
                       int backgroundTransparencyPercent, boolean stretchToFill,
                       @Nullable KittyImageFrame images, int generation,
                       @NonNull Completion completion) {
        return submit(mPreviewExecutor, snapshot, target, textSizeDp, density, typeface,
                backgroundTransparencyPercent, false, stretchToFill, 0, 0, images, generation,
                completion);
    }

    public boolean submitFrame(@NonNull TerminalRenderSnapshot snapshot, @NonNull Bitmap target,
                     int textSizeDp, float density, @NonNull Typeface typeface,
                     int backgroundTransparencyPercent, boolean stretchToFill,
                     int stretchedPreviewTargetWidth, int stretchedPreviewTargetHeight,
                     @Nullable KittyImageFrame images, int generation,
                     @NonNull Completion completion) {
        return submit(mFrameExecutor, snapshot, target, textSizeDp, density, typeface,
                backgroundTransparencyPercent, true, stretchToFill,
                stretchedPreviewTargetWidth, stretchedPreviewTargetHeight, images, generation,
                completion);
    }

    private boolean submit(@NonNull ExecutorService executor,
                        @NonNull TerminalRenderSnapshot snapshot, @NonNull Bitmap target,
                        int textSizeDp, float density, @NonNull Typeface typeface,
                        int backgroundTransparencyPercent, boolean flight,
                        boolean stretchToFill,
                        int stretchedPreviewTargetWidth, int stretchedPreviewTargetHeight,
                        @Nullable KittyImageFrame images, int generation,
                        @NonNull Completion completion) {
        if (mReleased) {
            return false;
        }
        try {
            executor.execute(() -> {
                try {
                    if (flight) {
                        TerminalPreviewRenderer.renderDpForFlight(snapshot, target,
                                textSizeDp, density, typeface, snapshot.getTopRow(),
                                backgroundTransparencyPercent, stretchToFill,
                                stretchedPreviewTargetWidth, stretchedPreviewTargetHeight, images);
                    } else {
                        TerminalPreviewRenderer.renderDpPreview(snapshot, target, textSizeDp,
                                density, typeface, snapshot.getTopRow(),
                                backgroundTransparencyPercent, stretchToFill, images);
                    }
                } catch (Exception | Error ignored) {
                    // Keep the previous surface; the completion still releases the in-flight
                    // flag.
                }
                if (!mReleased) {
                    mMainHandler.post(() -> {
                        if (!mReleased) {
                            completion.onRasterComplete(generation);
                        }
                    });
                }
            });
            return true;
        } catch (RejectedExecutionException ignored) {
            // The caller rolls its in-flight state back on false; calling completion would look
            // like a rendered frame and could attach an unrendered bitmap.
            return false;
        }
    }

    /**
     * Release the preview renderer pools owned by both raster threads. The trim is queued on each
     * lane so it runs after already-submitted work and on the thread that owns its ThreadLocal
     * caches.
     */
    public void trimRendererCaches() {
        if (mReleased) {
            return;
        }
        submitTrim(mPreviewExecutor);
        submitTrim(mFrameExecutor);
    }

    private static void submitTrim(@NonNull ExecutorService executor) {
        try {
            executor.execute(TerminalPreviewRenderer::trimCurrentThreadRendererCache);
        } catch (RejectedExecutionException ignored) {
            // The lane is shutting down; its worker releases its thread-local caches on exit.
        }
    }

    public void shutdown() {
        mReleased = true;
        mPreviewExecutor.shutdownNow();
        mFrameExecutor.shutdownNow();
        mMainHandler.removeCallbacksAndMessages(null);
    }

    private static final class LaneThreadFactory implements ThreadFactory {
        private final String mName;
        private final int mPriority;

        LaneThreadFactory(String name, int priority) {
            mName = name;
            mPriority = priority;
        }

        @Override
        public Thread newThread(@NonNull Runnable runnable) {
            final Thread thread = new Thread(() -> {
                Process.setThreadPriority(mPriority);
                try {
                    runnable.run();
                } finally {
                    // Worker exit is the last owner of this lane's thread-local preview caches.
                    TerminalPreviewRenderer.trimCurrentThreadRendererCache();
                }
            }, mName + "-" + THREAD_IDS.incrementAndGet());
            thread.setDaemon(true);
            thread.setUncaughtExceptionHandler((t, e) -> {
                // A raster failure must never take down the UI process. The surface simply keeps
                // its previous bitmap; the next output event requests another snapshot.
            });
            return thread;
        }
    }
}
