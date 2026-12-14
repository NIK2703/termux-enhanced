package com.termux.view;

/**
 * Pure geometry for OSC 133 prompt marks on the scrollbar track.
 *
 * <p>Marks are a miniature of the whole transcript: retained history and the
 * live screen share one row-to-pixel scale. A prompt at external row
 * {@code r} (history {@code -transcriptRows .. -1}, live {@code 0 .. screenRows - 1})
 * lands at {@code (r + transcriptRows) * height / (transcriptRows + screenRows)}.
 * The gap between two marks is therefore exactly the number of rows between
 * them, in the same proportion as in the terminal output.</p>
 *
 * <p>The mapping is independent of the thumb height. The handle can be sized
 * for a usable grip without compressing or shifting the marks. Rows are mapped
 * by their top edge; out-of-range rows return {@link Float#NaN}.</p>
 */
final class ScrollbarMarksGeometry {

    private ScrollbarMarksGeometry() {
    }

    /**
     * Y coordinate of a mark's horizontal line, or {@link Float#NaN} when the
     * row is outside the transcript or the live screen.
     */
    static float markerY(int effectiveRow, int transcriptRows, int screenRows,
                         float viewHeight) {
        if (transcriptRows <= 0 || screenRows <= 0 || !(viewHeight > 0f)) {
            return Float.NaN;
        }
        if (effectiveRow < -transcriptRows || effectiveRow >= screenRows) {
            return Float.NaN;
        }

        long totalRows = (long) transcriptRows + screenRows;
        if (totalRows <= 0) {
            return Float.NaN;
        }
        return (effectiveRow + transcriptRows) * (viewHeight / (float) totalRows);
    }
}
