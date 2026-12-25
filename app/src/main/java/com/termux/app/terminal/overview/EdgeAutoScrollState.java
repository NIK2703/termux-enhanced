package com.termux.app.terminal.overview;

import android.os.SystemClock;
import android.view.View;

import androidx.annotation.Nullable;

import com.termux.app.terminal.shared.FrameTiming;

/**
 * Posted-flag and frame-clock bookkeeping shared by the two edge auto-scroll loops.
 *
 * <p>Both the opening hover gesture and the drag-reorder gesture run at most one downstream
 * loop and measure frame time from the same timestamp. Keeping that state here stops the two
 * guards from drifting apart; callers still own the loop conditions and the scroll view.</p>
 */
final class EdgeAutoScrollState {

    private boolean mPosted;
    private long mLastTimeMs;

    /** Post {@code frame} unless a loop is already posted. */
    void request(@Nullable View host, Runnable frame) {
        if (mPosted || host == null) {
            return;
        }
        mPosted = true;
        mLastTimeMs = SystemClock.uptimeMillis();
        host.postOnAnimation(frame);
    }

    /** A loop frame has started; it will be marked posted again if it continues. */
    void onFrameStart() {
        mPosted = false;
    }

    /** Frame ratio since the previous frame and advance the clock. */
    float beginFrame(long now) {
        final float ratio = FrameTiming.ratio(now, mLastTimeMs);
        mLastTimeMs = now;
        return ratio;
    }

    /** Schedule the next frame and mark the loop posted. */
    void repost(@Nullable View host, Runnable frame) {
        mPosted = true;
        if (host != null) {
            host.postOnAnimation(frame);
        }
    }

    /** Drop any pending frame and clear the posted clock. */
    void stop(@Nullable View host, Runnable frame) {
        if (host != null) {
            host.removeCallbacks(frame);
        }
        mPosted = false;
        mLastTimeMs = 0L;
    }
}
