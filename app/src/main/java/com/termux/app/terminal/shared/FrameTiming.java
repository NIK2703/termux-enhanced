package com.termux.app.terminal.shared;

/**
 * Frame-time normalisation shared by every time-based scroll step.
 *
 * <p>Scroll loops are driven by {@code postOnAnimation}, so a step written for a 60 Hz frame moves
 * too fast on a 120 Hz display. Scaling by real elapsed time over a 16 ms reference frame keeps
 * the on-screen speed constant. The ratio is capped at three frames so a long stall cannot turn
 * one frame into a jump.</p>
 */
public final class FrameTiming {

    /** Longest frame delta that is still scaled linearly, in milliseconds (three 16 ms frames). */
    public static final long CAP_MS = 48L;

    /** Reference frame length the per-frame constants are written for, in milliseconds. */
    public static final float REFERENCE_MS = 16f;

    private FrameTiming() {}

    /**
     * Real elapsed time divided by the 16 ms reference frame.
     *
     * @param nowMs  current {@code SystemClock.uptimeMillis()}
     * @param lastMs previous tick, or {@code 0} when this is the first one
     * @return a finite ratio in {@code [0, CAP_MS / REFERENCE_MS]}; {@code 1} on the first tick
     */
    public static float ratio(long nowMs, long lastMs) {
        if (lastMs == 0L) {
            return 1f;
        }
        final long deltaMs = Math.max(0L, Math.min(nowMs - lastMs, CAP_MS));
        return deltaMs / REFERENCE_MS;
    }
}
