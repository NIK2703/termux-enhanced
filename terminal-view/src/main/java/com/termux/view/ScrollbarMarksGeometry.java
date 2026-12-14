package com.termux.view;

/**
 * Pure geometry for OSC 133 prompt marks on the scrollbar track.
 *
 * <p>Every row uses one pixel-per-row scale. The scrollbar thumb height is
 * proportional to {@code screenRows / (screenRows + historyRows)}, so normally
 * the history and live-screen scales are equal. Taking the smaller scale also
 * keeps every mark inside the track when a minimum visible thumb makes the
 * handle taller than its proportional height:</p>
 *
 * <pre>
 *   historyScale = (height - thumbHeight) / historyRows
 *   screenScale  = thumbHeight / screenRows
 *   rowHeight    = min(historyScale, screenScale)
 *   y            = height - thumbHeight + effectiveRow * rowHeight
 * </pre>
 *
 * <p>History fills the track above the thumb, the live screen starts on the
 * thumb's top edge, and the gap between any two prompts is proportional to the
 * number of rows between them. With a minimum-height thumb the live rows occupy
 * only the upper part of the handle; they never spill past the track.</p>
 *
 * <p>Rows are mapped by their top edge. Out-of-range rows return
 * {@link Float#NaN} instead of being clamped to the ends of the track.</p>
 */
final class ScrollbarMarksGeometry {

    private ScrollbarMarksGeometry() {
    }

    /**
     * Y coordinate of a mark's horizontal line, or {@link Float#NaN} when the
     * row is outside the transcript or the live screen.
     */
    static float markerY(int effectiveRow, int transcriptRows, int screenRows,
                         float viewHeight, float thumbRestHeight) {
        if (transcriptRows <= 0 || screenRows <= 0
            || !(viewHeight > 0f) || !(thumbRestHeight > 0f)) {
            return Float.NaN;
        }
        if (effectiveRow < -transcriptRows || effectiveRow >= screenRows) {
            return Float.NaN;
        }

        float liveHeight = Math.min(thumbRestHeight, viewHeight);
        float historyHeight = viewHeight - liveHeight;
        if (!(historyHeight > 0f)) {
            return Float.NaN;
        }

        float historyScale = historyHeight / transcriptRows;
        float screenScale = liveHeight / screenRows;
        float rowHeight = Math.min(historyScale, screenScale);
        return historyHeight + effectiveRow * rowHeight;
    }
}
