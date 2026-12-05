package com.termux.view;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * Regression tests for the fling's row/pixel mapping on a stretched glyph grid.
 *
 * <p>The stretched grid has a fractional row pitch. The scroller still works in whole pixels, so
 * its start position and top bound must be floored rather than rounded. Without that, an inertial
 * scroll into history stops one row short of the top and never reaches the elastic over-drag.</p>
 */
public class TerminalViewFlingMathTest {

    private static final float STRETCHED_ROW_HEIGHT = 38.4f; // 1920 px / 50 rows

    @Test
    public void topBoundMapsToTopRow() {
        final int transcriptRows = 100;
        final int minPx = TerminalView.flingPxForRow(-transcriptRows, STRETCHED_ROW_HEIGHT);

        assertEquals(-transcriptRows, TerminalView.flingRowAt(
                minPx, minPx, STRETCHED_ROW_HEIGHT, minPx, -transcriptRows));
    }

    @Test
    public void thousandRowHistoryTopBoundMapsToTopRow() {
        final int transcriptRows = 1000;
        final int minPx = TerminalView.flingPxForRow(-transcriptRows, STRETCHED_ROW_HEIGHT);

        assertEquals(-transcriptRows, TerminalView.flingRowAt(
                minPx, minPx, STRETCHED_ROW_HEIGHT, minPx, -transcriptRows));
    }

    @Test
    public void singleHistoryRowTopBoundMapsToThatRow() {
        final int transcriptRows = 1;
        final int minPx = TerminalView.flingPxForRow(-transcriptRows, STRETCHED_ROW_HEIGHT);

        assertEquals(-1, TerminalView.flingRowAt(
                minPx, minPx, STRETCHED_ROW_HEIGHT, minPx, -transcriptRows));
    }

    @Test
    public void startRowMapsToItselfOnFractionalPitch() {
        final int transcriptRows = 100;
        final int minPx = TerminalView.flingPxForRow(-transcriptRows, STRETCHED_ROW_HEIGHT);

        for (int topRow = -1; topRow >= -transcriptRows; topRow--) {
            final int startPx = TerminalView.flingPxForRow(topRow, STRETCHED_ROW_HEIGHT);
            assertEquals(topRow, TerminalView.flingRowAt(
                    startPx, startPx, STRETCHED_ROW_HEIGHT, minPx, -transcriptRows));
        }
    }

    @Test
    public void bottomBoundMapsToLiveBottom() {
        final int transcriptRows = 100;
        final int minPx = TerminalView.flingPxForRow(-transcriptRows, STRETCHED_ROW_HEIGHT);

        assertEquals(0, TerminalView.flingRowAt(
                0, 0, STRETCHED_ROW_HEIGHT, minPx, -transcriptRows));
    }

    @Test
    public void topBoundUsesCurrentTranscriptAfterOutputShift() {
        final int transcriptRowsAtStart = 100;
        final int outputRows = 3;
        final int minPx = TerminalView.flingPxForRow(-transcriptRowsAtStart, STRETCHED_ROW_HEIGHT);
        final float shiftedContentPx = minPx - outputRows * STRETCHED_ROW_HEIGHT;

        assertEquals(-(transcriptRowsAtStart + outputRows), TerminalView.flingRowAt(
                minPx, shiftedContentPx, STRETCHED_ROW_HEIGHT, minPx,
                -(transcriptRowsAtStart + outputRows)));
    }

    @Test
    public void midAxisStillUsesTruncatedContentPosition() {
        final int transcriptRows = 100;
        final int minPx = TerminalView.flingPxForRow(-transcriptRows, STRETCHED_ROW_HEIGHT);
        final int scrollerPx = -1000;
        final float contentPx = scrollerPx - 2 * STRETCHED_ROW_HEIGHT;

        assertEquals((int) (contentPx / STRETCHED_ROW_HEIGHT), TerminalView.flingRowAt(
                scrollerPx, contentPx, STRETCHED_ROW_HEIGHT, minPx, -transcriptRows));
    }

    /**
     * At this offset the integer pixel axis is beyond float's exact-integer range (2^24), so the
     * quotient is a fraction of a row above the top. The boundary branch must still land on the
     * top row; floor alone corrects the bound's sub-pixel error, not this float conversion error.
     */
    @Test
    public void topBoundBeyondFloatExactIntegersMapsToTopRow() {
        final int transcriptRows = 49999;
        final float rowHeight = 339f;
        final int minPx = TerminalView.flingPxForRow(-transcriptRows, rowHeight);

        assertEquals(-transcriptRows, TerminalView.flingRowAt(
                minPx, minPx, rowHeight, minPx, -transcriptRows));
    }

    @Test
    public void degeneratePitchProducesZero() {
        assertEquals(0, TerminalView.flingPxForRow(-10, 0f));
        assertEquals(0, TerminalView.flingPxForRow(-10, -1f));
        assertEquals(0, TerminalView.flingPxForRow(-10, Float.NaN));
        assertEquals(0, TerminalView.flingPxForRow(-10, Float.POSITIVE_INFINITY));
    }
}
