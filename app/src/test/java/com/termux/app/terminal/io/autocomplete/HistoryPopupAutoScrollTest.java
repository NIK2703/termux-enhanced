package com.termux.app.terminal.io.autocomplete;

import org.junit.Assert;
import org.junit.Test;

/** Edge-band arithmetic shared by the two history popups. */
public class HistoryPopupAutoScrollTest {

    private static final int TOP = 100;
    private static final int BOTTOM = 500;
    private static final int BAND = 40;
    private static final int MAX_STEP = 48;

    @Test
    public void fingerOutsideTheBandDoesNotScroll() {
        Assert.assertFalse(HistoryPopupAutoScroll.inEdgeBand(300f, TOP, BOTTOM, BAND));
        Assert.assertEquals(0, HistoryPopupAutoScroll.step(1016L, 1000L, 300f,
                TOP, BOTTOM, BAND, MAX_STEP));
    }

    @Test
    public void topBandScrollsUp() {
        Assert.assertTrue(HistoryPopupAutoScroll.inEdgeBand(120f, TOP, BOTTOM, BAND));
        final int step = HistoryPopupAutoScroll.step(1016L, 1000L, 120f,
                TOP, BOTTOM, BAND, MAX_STEP);
        Assert.assertEquals(-24, step);
    }

    @Test
    public void bottomBandScrollsDown() {
        Assert.assertTrue(HistoryPopupAutoScroll.inEdgeBand(480f, TOP, BOTTOM, BAND));
        final int step = HistoryPopupAutoScroll.step(1016L, 1000L, 480f,
                TOP, BOTTOM, BAND, MAX_STEP);
        Assert.assertEquals(24, step);
    }

    @Test
    public void theEdgeIsTheStrongestStepAndTheBandEdgeIsZero() {
        Assert.assertEquals(-MAX_STEP, HistoryPopupAutoScroll.step(1016L, 1000L, TOP,
                TOP, BOTTOM, BAND, MAX_STEP));
        Assert.assertEquals(0, HistoryPopupAutoScroll.step(1016L, 1000L, TOP + BAND,
                TOP, BOTTOM, BAND, MAX_STEP));
        Assert.assertEquals(MAX_STEP, HistoryPopupAutoScroll.step(1016L, 1000L, BOTTOM,
                TOP, BOTTOM, BAND, MAX_STEP));
    }

    @Test
    public void firstTickUsesTheFullReferenceStep() {
        Assert.assertEquals(-48, HistoryPopupAutoScroll.step(1000L, 0L, 100f,
                TOP, BOTTOM, BAND, MAX_STEP));
    }

    @Test
    public void aDisabledBandIsInert() {
        Assert.assertFalse(HistoryPopupAutoScroll.inEdgeBand(100f, TOP, BOTTOM, 0));
        Assert.assertEquals(0, HistoryPopupAutoScroll.step(1016L, 1000L, 100f,
                TOP, BOTTOM, 0, MAX_STEP));
    }
}
