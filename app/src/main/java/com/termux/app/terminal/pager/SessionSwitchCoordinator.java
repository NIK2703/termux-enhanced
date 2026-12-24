package com.termux.app.terminal.pager;

import android.os.Handler;
import android.os.Looper;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.viewpager2.widget.ViewPager2;

import com.termux.shared.logger.Logger;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Serialized background preparation + main-thread application gate for session switches.
 *
 * <p>Heavy work for switching the active terminal (colour-scheme key, typeface parsing,
 * extra-keys profile resolution, cwd) runs on a single dedicated daemon worker. The result is
 * applied on the main thread only while the pager is at rest
 * ({@link ViewPager2#SCROLL_STATE_IDLE}), so nothing prepared for a landing can restyle,
 * relayout or resize the UI in the middle of a swipe/settle animation.</p>
 *
 * <p>Latest submission wins: every {@link #submit(Preparation)} bumps a generation, drops any
 * previously prepared result and lets stale worker results be discarded. A worker result that
 * finishes while the pager is still moving is parked in a single ready slot and applied by
 * {@link #onPagerIdle()}.</p>
 */
public final class SessionSwitchCoordinator {

    private static final String LOG_TAG = "SessionSwitchCoordinator";

    /** Background preparation step. Must not touch views/activity UI or resize sessions. */
    public interface Preparation {
        @Nullable
        Prepared prepare();
    }

    /** Main-thread application step. Only invoked while the pager is IDLE. */
    public interface Prepared {
        void applyOnMain();
    }

    private final ViewPager2 mPager;
    private final Handler mMainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService mWorker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "termux-session-switch");
        t.setDaemon(true);
        return t;
    });

    private int mGeneration;
    @Nullable
    private Prepared mReady;
    private boolean mHasPending;
    private boolean mDestroyed;
    @Nullable
    private Runnable mOnAborted;

    public SessionSwitchCoordinator(@NonNull ViewPager2 pager) {
        mPager = pager;
    }

    /** Called on the main thread when the latest preparation failed and left nothing pending. */
    public void setOnAborted(@Nullable Runnable onAborted) {
        mOnAborted = onAborted;
    }

    /**
     * Schedule {@code preparation} on the worker, superseding any earlier submission.
     * Must be called on the main thread.
     */
    public void submit(@NonNull Preparation preparation) {
        if (mDestroyed) {
            return;
        }
        final int generation = ++mGeneration;
        // A newer switch invalidates the prepared result of the previous one.
        mReady = null;
        mHasPending = true;
        mWorker.execute(() -> {
            final Prepared prepared;
            try {
                prepared = preparation.prepare();
            } catch (Throwable t) {
                Logger.logStackTraceWithMessage(LOG_TAG, "Session switch preparation failed", t);
                mMainHandler.post(() -> onPreparationDropped(generation));
                return;
            }
            if (prepared == null) {
                mMainHandler.post(() -> onPreparationDropped(generation));
                return;
            }
            mMainHandler.post(() -> onPrepared(generation, prepared));
        });
    }

    private void onPreparationDropped(int generation) {
        if (mDestroyed || generation != mGeneration) {
            return;
        }
        mHasPending = false;
        if (mOnAborted != null) {
            mOnAborted.run();
        }
    }

    private void onPrepared(int generation, @NonNull Prepared prepared) {
        if (mDestroyed || generation != mGeneration) {
            return;
        }
        mReady = prepared;
        maybeApply();
    }

    /**
     * Called when the pager reaches {@link ViewPager2#SCROLL_STATE_IDLE}. Applies a result
     * prepared while the animation was still running.
     */
    public void onPagerIdle() {
        maybeApply();
    }

    private void maybeApply() {
        if (mDestroyed || mReady == null) {
            return;
        }
        if (mPager.getScrollState() != ViewPager2.SCROLL_STATE_IDLE) {
            return;
        }
        final Prepared prepared = mReady;
        mReady = null;
        mHasPending = false;
        prepared.applyOnMain();
    }

    /** True while a submitted switch is still being prepared or waiting for IDLE. */
    public boolean hasPending() {
        return mHasPending;
    }

    /** Drop any pending/prepared result without shutting the worker down. */
    public void cancel() {
        if (mDestroyed) {
            return;
        }
        mGeneration++;
        mReady = null;
        mHasPending = false;
    }

    /** Stop the worker and drop every pending/callback result. */
    public void destroy() {
        mDestroyed = true;
        mGeneration++;
        mReady = null;
        mHasPending = false;
        mOnAborted = null;
        mMainHandler.removeCallbacksAndMessages(null);
        mWorker.shutdownNow();
    }
}
