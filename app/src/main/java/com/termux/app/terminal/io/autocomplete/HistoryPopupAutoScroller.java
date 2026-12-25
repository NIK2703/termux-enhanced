package com.termux.app.terminal.io.autocomplete;

import android.os.SystemClock;
import android.view.View;
import android.widget.ScrollView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.R;

import java.util.function.BooleanSupplier;

/**
 * Drives the history popups' edge auto-scroll loop.
 *
 * <p>Owns the per-gesture finger position and tick timing shared by the message-history and
 * directory-history popups; the popup controllers only attach/detach their scroll view and feed
 * finger moves. The loop is idempotent: repeated {@link #start()} calls while running do not spawn
 * extra animation callbacks.</p>
 */
public final class HistoryPopupAutoScroller {

    private final BooleanSupplier mIsShowing;
    private final int[] mTmpLoc = new int[2];

    @Nullable private ScrollView mScroll;
    private float mFingerY;
    private long mLastScrollTimeMs;
    private boolean mRunning;

    public HistoryPopupAutoScroller(@NonNull BooleanSupplier isShowing) {
        mIsShowing = isShowing;
    }

    public void attach(@NonNull ScrollView scroll) {
        mScroll = scroll;
        mFingerY = 0f;
        mLastScrollTimeMs = 0;
        mRunning = false;
    }

    public void detach() {
        mRunning = false;
        mScroll = null;
        mFingerY = 0f;
        mLastScrollTimeMs = 0;
    }

    public void setFingerY(float fingerY) {
        mFingerY = fingerY;
    }

    /** Start the loop if it is not already running. */
    public void start() {
        if (mScroll == null || !mIsShowing.getAsBoolean() || mRunning) {
            return;
        }
        mRunning = true;
        mLastScrollTimeMs = SystemClock.uptimeMillis();
        mScroll.postOnAnimation(this::tick);
    }

    public void stop() {
        mRunning = false;
    }

    private void tick() {
        final ScrollView scroll = mScroll;
        if (scroll == null || !mIsShowing.getAsBoolean()) {
            mRunning = false;
            return;
        }
        scroll.getLocationOnScreen(mTmpLoc);
        final int top = mTmpLoc[1];
        final int bottom = top + scroll.getHeight();
        final int band = scroll.getResources()
                .getDimensionPixelSize(R.dimen.history_popup_autoscroll_band);
        final int maxStep = scroll.getResources()
                .getDimensionPixelSize(R.dimen.history_popup_autoscroll_max_step);

        if (!HistoryPopupAutoScroll.inEdgeBand(mFingerY, top, bottom, band)) {
            mRunning = false;
            return;
        }

        // Time-based step so speed is consistent across 60/90/120 Hz displays.
        final long now = SystemClock.uptimeMillis();
        final int step = HistoryPopupAutoScroll.step(now, mLastScrollTimeMs, mFingerY,
                top, bottom, band, maxStep);
        mLastScrollTimeMs = now;

        scroll.scrollBy(0, step);
        scroll.postOnAnimation(this::tick);
    }
}
