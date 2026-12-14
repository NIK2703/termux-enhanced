package com.termux.view;

/**
 * Pure geometry for OSC 133 prompt marks on the scrollbar track.
 *
 * <p>The math mirrors {@link TerminalView#fingerYtoTopRowCentered(float)} and
 * {@link ScrollbarThumbGeometry#top(float, float, float)}: a mark at the top of
 * history sits at the center of the thumb's rest position at the top, and a mark
 * at the live bottom sits at the center of its rest position at the bottom. The
 * rest height is used even while the thumb is squashed by over-drag, so marks do
 * not move during the elastic bounce.</p>
 */
final class ScrollbarMarksGeometry {

    private ScrollbarMarksGeometry() {
    }

    /**
     * Y coordinate of a mark's center, or {@link Float#NaN} when the row is
     * outside the transcript. Rows in the live screen ({@code effectiveRow >= 0})
     * and rows above the oldest history are deliberately skipped rather than
     * clamped, which would paint them at the ends of the track.
     */
    static float markerY(int effectiveRow, int transcriptRows,
                         float viewHeight, float thumbRestHeight) {
        if (transcriptRows <= 0 || !(viewHeight > 0f) || !(thumbRestHeight > 0f)) {
            return Float.NaN;
        }
        if (effectiveRow >= 0 || effectiveRow < -transcriptRows) {
            return Float.NaN;
        }
        float fraction = (transcriptRows + effectiveRow) / (float) transcriptRows;
        return ScrollbarThumbGeometry.top(fraction, viewHeight, thumbRestHeight)
            + thumbRestHeight / 2f;
    }
}
