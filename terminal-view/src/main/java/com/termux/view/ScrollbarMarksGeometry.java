package com.termux.view;

/**
 * Pure geometry for OSC 133 prompt marks on the scrollbar track.
 *
 * <p>The track is split into two fixed bands:</p>
 * <ul>
 *   <li>the history band, {@code 0 .. height - thumbHeight};</li>
 *   <li>the live-screen band, {@code height - thumbHeight .. height}.</li>
 * </ul>
 *
 * <p>The split matches the resting thumb at the bottom: its top edge is exactly
 * the boundary between the newest history row and the first live-screen row. At
 * the bottom of the transcript the thumb therefore covers the live screen, and a
 * prompt on the first visible row is drawn at the thumb's top edge instead of at
 * its centre. When the viewport is scrolled into history, the thumb's top edge
 * is the viewport's top row, so a history prompt at that row also lands on the
 * thumb's top edge. Marks stay fixed during scrolling because both bands depend
 * only on transcript/screen size, not on the current top row.</p>
 *
 * <p>Rows are mapped by their top edge: a row's band runs from its mark to the
 * next row's mark, so the viewport's top row lands exactly on the thumb's top
 * edge at every transcript size. Out-of-range rows return {@link Float#NaN}
 * instead of being clamped to the ends of the track.</p>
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
        if (transcriptRows <= 0 || !(viewHeight > 0f) || !(thumbRestHeight > 0f)) {
            return Float.NaN;
        }

        float liveHeight = Math.min(thumbRestHeight, viewHeight);
        float historyHeight = viewHeight - liveHeight;

        if (effectiveRow < 0) {
            if (effectiveRow < -transcriptRows || !(historyHeight > 0f)) {
                return Float.NaN;
            }
            int historyIndex = effectiveRow + transcriptRows;
            return (historyIndex / (float) transcriptRows) * historyHeight;
        }

        if (screenRows <= 0 || effectiveRow >= screenRows || !(liveHeight > 0f)) {
            return Float.NaN;
        }
        return historyHeight + ((effectiveRow / (float) screenRows) * liveHeight);
    }
}
