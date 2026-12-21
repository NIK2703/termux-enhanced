package com.termux.view.support;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * Parity checks of the quantized adapter against the reference AOSP list scroll policies.
 *
 * <p>The reference calculations below are the small, relevant excerpts of AOSP
 * {@code ScrollView}/{@code AbsListView}/{@code RecyclerView} and {@code OverScroller}:
 * touch-slop correction of the first drag delta, direct integer offset application for the wheel,
 * clamping the offset at the list edges, truncation toward zero of the quantized position, and
 * {@code OverScroller} final-position clamping. The terminal implementation only adds the row
 * accumulator on top of those rules, so these checks pin the adapter to the reference behavior
 * without needing a device or Robolectric.</p>
 */
public class QuantizedScrollAospParityTest {

    private static final float ROW_HEIGHT = 38.4f;

    /** AOSP ScrollView.onTouchEvent first-delta slop correction. */
    private static float referenceAospSlopFirstDelta(float delta) {
        final int slop = 12;
        if (Math.abs(delta) > slop) {
            return delta > 0f ? delta - slop : delta + slop;
        }
        return 0f;
    }

    /** AOSP list offset: direct wheel delta, clamped to [minOffset, maxOffset]. */
    private static int referenceAospClampOffset(int oldOffset, int delta, int min, int max) {
        return Math.max(min, Math.min(max, oldOffset + delta));
    }

    @Test
    public void firstDragDeltaSubtractsAospTouchSlopInBothDirections() {
        final float slop = 12f;
        for (float raw : new float[]{13f, 20f, 37.5f, 120f}) {
            assertEquals(referenceAospSlopFirstDelta(raw),
                    QuantizedScroll.subtractTouchSlop(raw, slop), 0f);
            assertEquals(-referenceAospSlopFirstDelta(raw),
                    QuantizedScroll.subtractTouchSlop(-raw, slop), 0f);
        }
        // Movement within the slop does not scroll, exactly as AOSP lists stay un-dragged.
        for (float raw : new float[]{1f, 6f, 11.9f}) {
            assertEquals(0f, QuantizedScroll.subtractTouchSlop(raw, slop), 0f);
            assertEquals(0f, QuantizedScroll.subtractTouchSlop(-raw, slop), 0f);
        }
    }

    @Test
    public void quantizedRowsMatchTruncatedAospOffsetForMonotonicDrag() {
        final float pitch = ROW_HEIGHT;
        final float[] dragDeltas = {15.1f, 22.7f, 9.4f, 80.3f, 5.2f, 41.9f};
        final QuantizedScroll quantized = new QuantizedScroll();
        float continuousOffset = 0f;
        int displayedRows = 0;
        for (float delta : dragDeltas) {
            displayedRows += quantized.step(delta, pitch);
            continuousOffset += delta;
            // AOSP moves the offset continuously; the quantizer shows trunc(offset / rowHeight).
            assertEquals((int) (continuousOffset / pitch), displayedRows);
            assertTrue(quantized.remainderPx() > -pitch && quantized.remainderPx() < pitch);
        }

        // The same magnitude into history gives the symmetric negative row sequence.
        final QuantizedScroll intoHistory = new QuantizedScroll();
        float negativeOffset = 0f;
        int historyRows = 0;
        for (float delta : dragDeltas) {
            historyRows += intoHistory.step(-delta, pitch);
            negativeOffset -= delta;
            assertEquals((int) (negativeOffset / pitch), historyRows);
        }
        assertEquals(-displayedRows, historyRows);
    }

    @Test
    public void wheelAppliesDirectDeltaAndClampsAtBothAospEdges() {
        final int minRow = -20;
        final int maxRow = 0;
        final float pitch = 37.5f;
        final QuantizedScroll quantized = new QuantizedScroll();
        int topRow = maxRow;
        // Wheel deltas are applied directly to the offset like ScrollView.onGenericMotionEvent,
        // not by starting a fling.
        final float[] wheelPx = {-120f, -500f, -2000f, -5000f};
        for (float delta : wheelPx) {
            final int rows = quantized.quantizeTotal(quantized.remainderPx() + delta, pitch);
            topRow = Math.max(minRow, Math.min(maxRow, topRow + rows));
            quantized.clampAtBoundaries(topRow, minRow, maxRow);
        }
        assertEquals(minRow, topRow);
        // The AOSP reference clamps the continuous offset at the range edge as well.
        final float continuousEdge = minRow * pitch;
        float referenceOffset = 0f;
        for (float delta : wheelPx) {
            referenceOffset = Math.max(continuousEdge, Math.min(0f, referenceOffset + delta));
        }
        assertEquals((int) (referenceOffset / pitch), topRow);
        assertEquals(0f, quantized.remainderPx(), 0f);

        // Wheel immediately responds in the reverse direction after the edge clamp.
        final int reverseRows = quantized.quantizeTotal(
                quantized.remainderPx() + 2f * pitch, pitch);
        assertEquals(2, reverseRows);
        assertEquals(minRow + 2, topRow + reverseRows);
    }

    @Test
    public void edgeClampDropsOnlyOutwardRemainderLikeOffsetClamp() {
        final float pitch = 40f;
        final int minRow = -10;
        final int maxRow = 0;
        final QuantizedScroll bottom = new QuantizedScroll();
        bottom.quantizeTotal(32f, pitch); // pending outward beyond live bottom
        bottom.clampAtBoundaries(maxRow, minRow, maxRow);
        assertEquals(0f, bottom.remainderPx(), 0f);
        // Reversing direction from the edge starts from a clean boundary.
        assertEquals(0, bottom.step(-24f, pitch));
        assertEquals(-1, bottom.step(-16f, pitch));

        final QuantizedScroll top = new QuantizedScroll();
        top.quantizeTotal(-32f, pitch); // pending outward beyond history top
        top.clampAtBoundaries(minRow, minRow, maxRow);
        assertEquals(0f, top.remainderPx(), 0f);
        assertEquals(0, top.step(24f, pitch));
        assertEquals(1, top.step(16f, pitch));
    }

    @Test
    public void dragRemainderIsPickedUpByAospFlingWithoutLostRow() {
        final float pitch = 44.25f;
        final QuantizedScroll scroll = new QuantizedScroll();
        // Finger drag leaves less than a row; the fling starts from that same offset.
        assertEquals(0, scroll.step(-0.7f * pitch, pitch));
        final float leftover = scroll.remainderPx();
        assertTrue(leftover < 0f && leftover > -pitch);

        // AOSP OverScroller bounds already account for the carry-in remainder so the end edge
        // remains reachable after the drag's partial row.
        final int rowsToTop = 30;
        final int minPx = QuantizedScroll.flingMinPx(rowsToTop, pitch, leftover);
        final QuantizedScroll fling = new QuantizedScroll();
        fling.quantizeTotal(leftover, pitch);
        assertEquals(-rowsToTop, fling.step(minPx, pitch));

        // A slow tail that still crosses a row boundary is emitted; there is no early cut.
        final QuantizedScroll slow = new QuantizedScroll();
        slow.quantizeTotal(0.9f * pitch, pitch);
        assertEquals(0, slow.step(0.05f * pitch, pitch));
        assertEquals(1, slow.step(0.15f * pitch, pitch));
        assertEquals(0.1f * pitch, slow.remainderPx(), 1e-3f);
    }

    @Test
    public void quantizationRemainderCancelsOnDirectionReversal() {
        final float pitch = 32f;
        final QuantizedScroll scroll = new QuantizedScroll();
        assertEquals(0, scroll.step(28f, pitch));
        // Pulling back the pending offset before a row was completed does not move a row.
        assertEquals(0, scroll.step(-16f, pitch));
        assertEquals(12f, scroll.remainderPx(), 0f);
        // Completing a full row in the remaining direction produces exactly that row.
        assertEquals(1, scroll.step(20f, pitch));
        assertEquals(0f, scroll.remainderPx(), 0f);
    }

    @Test
    public void malformedInputIsIgnoredByAdapter() {
        final QuantizedScroll scroll = new QuantizedScroll();
        assertEquals(0, scroll.step(Float.NaN, ROW_HEIGHT));
        assertEquals(0, scroll.step(Float.POSITIVE_INFINITY, ROW_HEIGHT));
        assertEquals(0, scroll.quantizeTotal(10f, 0f));
        assertEquals(0, scroll.quantizeTotal(10f, -1f));
        assertEquals(0f, scroll.remainderPx(), 0f);
    }
}
