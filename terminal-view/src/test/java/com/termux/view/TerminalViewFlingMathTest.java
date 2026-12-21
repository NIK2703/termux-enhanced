package com.termux.view;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.termux.view.support.QuantizedScroll;

import org.junit.Test;

/**
 * Fling-bound arithmetic in the quantized scroll adapter on a stretched glyph grid.
 *
 * <p>The reference is the AOSP {@code OverScroller} contract used by the lists: the integer
 * scroller must be able to reach the clamped final position at both ends of the range
 * ({@code SplineOverScroller.fling} sets {@code mFinal} to {@code min}/{@code max} and adjusts the
 * duration). Here the scroller axis is a displacement from 0, so the bounds are the pixel
 * displacements that make the AOSP final clamp land on the terminal's edge rows even when the row
 * pitch is fractional and a drag already left a sub-row remainder.</p>
 */
public class TerminalViewFlingMathTest {

    private static final float STRETCHED_ROW_HEIGHT = 38.4f; // 1920 px / 50 rows

    private static final float[] PITCHES = {21.3f, 37.5f, 38.4f, 44.0f, 50.0f, 63.7f};
    private static final float[] REMAINDER_FRACTIONS = {
            -0.99f, -0.75f, -0.5f, -0.25f, -0.01f, 0f, 0.01f, 0.25f, 0.5f, 0.75f, 0.99f};

    @Test
    public void minBoundIsAospFloorThatStillReachesTheHistoryTop() {
        final int rowsToTop = 100;
        for (float pitch : PITCHES) {
            for (float fraction : REMAINDER_FRACTIONS) {
                final float remainder = fraction * pitch;
                final float exact = -rowsToTop * pitch - remainder;
                final int bound = QuantizedScroll.flingMinPx(rowsToTop, pitch, remainder);

                // AOSP clamps the integer scroller final to min. The largest integer displacement
                // that still reaches the edge is floor(exact); one pixel less no longer reaches.
                assertEquals((long) Math.floor(exact), bound);
                assertTrue(bound <= exact);
                assertTrue(bound + 1 > exact);

                final QuantizedScroll scroll = new QuantizedScroll();
                scroll.quantizeTotal(remainder, pitch);
                assertEquals(-rowsToTop, scroll.step(bound, pitch));
                // At the edge the residual overshoot is dropped like an AOSP clamped offset.
                scroll.clampAtBoundaries(-rowsToTop, -rowsToTop, 0);
                assertEquals(0f, scroll.remainderPx(), 0f);
            }
        }
    }

    @Test
    public void maxBoundIsAospCeilThatStillReachesTheLiveBottom() {
        final int rowsToBottom = 100;
        for (float pitch : PITCHES) {
            for (float fraction : REMAINDER_FRACTIONS) {
                final float remainder = fraction * pitch;
                final float exact = rowsToBottom * pitch - remainder;
                final int bound = QuantizedScroll.flingMaxPx(rowsToBottom, pitch, remainder);

                assertEquals((long) Math.ceil(exact), bound);
                assertTrue(bound >= exact);
                assertTrue(bound - 1 < exact);

                final QuantizedScroll scroll = new QuantizedScroll();
                scroll.quantizeTotal(remainder, pitch);
                assertEquals(rowsToBottom, scroll.step(bound, pitch));
                scroll.clampAtBoundaries(0, -rowsToBottom, 0);
                assertEquals(0f, scroll.remainderPx(), 0f);
            }
        }
    }

    @Test
    public void stretchedPitchEdgeReachesExactTopRow() {
        final int transcriptRows = 100;
        final int minPx = QuantizedScroll.flingMinPx(
                transcriptRows, STRETCHED_ROW_HEIGHT, 0f);
        final QuantizedScroll scroll = new QuantizedScroll();
        assertEquals(-transcriptRows, scroll.step(minPx, STRETCHED_ROW_HEIGHT));
    }

    @Test
    public void singleHistoryRowReachesThatRow() {
        final QuantizedScroll scroll = new QuantizedScroll();
        final int minPx = QuantizedScroll.flingMinPx(1, STRETCHED_ROW_HEIGHT, 0f);
        assertEquals(-1, scroll.step(minPx, STRETCHED_ROW_HEIGHT));
    }

    @Test
    public void topBoundBeyondFloatExactIntegersStillReachesTopRow() {
        final int transcriptRows = 49999;
        final float rowHeight = 339f;
        final int minPx = QuantizedScroll.flingMinPx(transcriptRows, rowHeight, 0f);
        final QuantizedScroll scroll = new QuantizedScroll();
        assertEquals(-transcriptRows, scroll.step(minPx, rowHeight));
    }

    @Test
    public void degenerateInputsProduceZero() {
        assertEquals(0, QuantizedScroll.flingMinPx(10, 0f, 0f));
        assertEquals(0, QuantizedScroll.flingMinPx(10, -1f, 0f));
        assertEquals(0, QuantizedScroll.flingMinPx(10, Float.NaN, 0f));
        assertEquals(0, QuantizedScroll.flingMinPx(10, Float.POSITIVE_INFINITY, 0f));
        assertEquals(0, QuantizedScroll.flingMaxPx(10, 0f, 0f));
        assertEquals(0, QuantizedScroll.flingMaxPx(10, -1f, 0f));
        assertEquals(0, QuantizedScroll.flingMaxPx(10, Float.NaN, 0f));
        assertEquals(0, QuantizedScroll.flingMaxPx(10, Float.POSITIVE_INFINITY, 0f));
        // A remainder outside (-rowHeight, rowHeight) is not a valid accumulator state.
        assertEquals(0, QuantizedScroll.flingMinPx(10, 20f, 20f));
        assertEquals(0, QuantizedScroll.flingMaxPx(10, 20f, -20f));
    }
}
