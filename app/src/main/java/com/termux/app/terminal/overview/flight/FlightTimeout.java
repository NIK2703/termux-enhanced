package com.termux.app.terminal.overview.flight;

import android.view.View;

import androidx.annotation.Nullable;

/** One-shot timeout posted on the overview overlay and shared by the add-flight controllers. */
final class FlightTimeout {

    private final long mDelayMs;
    private final Runnable mOnTimeout;
    private final Runnable mOnMissingOverlay;
    private final Runnable mRunnable = this::onTimeout;

    FlightTimeout(long delayMs, Runnable onTimeout, Runnable onMissingOverlay) {
        mDelayMs = delayMs;
        mOnTimeout = onTimeout;
        mOnMissingOverlay = onMissingOverlay;
    }

    void post(@Nullable View overlay) {
        if (overlay == null) {
            mOnMissingOverlay.run();
            return;
        }
        remove(overlay);
        overlay.postDelayed(mRunnable, mDelayMs);
    }

    void remove(@Nullable View overlay) {
        if (overlay != null) {
            overlay.removeCallbacks(mRunnable);
        }
    }

    private void onTimeout() {
        mOnTimeout.run();
    }
}
