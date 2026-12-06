package com.termux.app.terminal.io.autocomplete;

import com.termux.app.terminal.shared.EdgeAutoScroll;
import com.termux.app.terminal.shared.FrameTiming;

/**
 * Pure arithmetic for the history popups' edge auto-scroll.
 *
 * <p>Both the message-history and the directory-history popup keep scrolling while the finger
 * rests in an edge band. The view plumbing differs, but the decision is identical: which edge the
 * finger is on, how strong the pull is, and how much one frame should move. Keeping it here stops
 * the two copies from drifting apart and makes the speed testable without a view.</p>
 */
public final class HistoryPopupAutoScroll {

    private HistoryPopupAutoScroll() {}

    /**
     * Whether the finger is inside the edge-sensitive band at the top or bottom.
     *
     * @param fingerY finger Y in screen coordinates
     * @param top     popup scroll view top in screen coordinates
     * @param bottom  popup scroll view bottom in screen coordinates
     * @param bandPx  band height in pixels; a non-positive band disables auto-scroll
     */
    public static boolean inEdgeBand(float fingerY, int top, int bottom, int bandPx) {
        return EdgeAutoScroll.inBand(fingerY, top, bottom, bandPx);
    }

    /**
     * One frame of edge auto-scroll.
     *
     * @param nowMs     current {@code SystemClock.uptimeMillis()}
     * @param lastMs    previous tick, or {@code 0} on the first one
     * @param fingerY   finger Y in screen coordinates
     * @param top       popup scroll view top in screen coordinates
     * @param bottom    popup scroll view bottom in screen coordinates
     * @param bandPx    band height in pixels
     * @param maxStepPx step at the very edge for one 16 ms frame
     * @return a signed {@code scrollBy} step: negative near the top, positive near the bottom,
     *         zero outside the band
     */
    public static int step(long nowMs, long lastMs, float fingerY, int top, int bottom,
                           int bandPx, int maxStepPx) {
        return EdgeAutoScroll.step(fingerY, top, bottom, bandPx, maxStepPx,
                FrameTiming.ratio(nowMs, lastMs));
    }
}
