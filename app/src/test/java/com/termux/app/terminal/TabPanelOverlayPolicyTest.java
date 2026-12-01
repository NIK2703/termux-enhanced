package com.termux.app.terminal;

import org.junit.Assert;
import org.junit.Test;

/** Pins the over-terminal strip's timing trigger and lift arithmetic. */
public class TabPanelOverlayPolicyTest {

    @Test
    public void repeatedLayoutCallbackIsNotAScroll() {
        Assert.assertFalse(TabPanelOverlayPolicy.isScrollSample(2, 0f, 2, 0f));
        Assert.assertFalse(TabPanelOverlayPolicy.isScrollSample(2, 0.5f, 2, 0.5f));
    }

    @Test
    public void movingToAnotherPageOrOffsetIsAScroll() {
        Assert.assertTrue(TabPanelOverlayPolicy.isScrollSample(2, 0f, 3, 0f));
        Assert.assertTrue(TabPanelOverlayPolicy.isScrollSample(2, 0f, 2, 0.01f));
    }

    @Test
    public void bottomStripLiftIsItsHeightPlusTheGapBelowIt() {
        Assert.assertEquals(132, TabPanelOverlayPolicy.liftPx(126, 6));
    }

    @Test
    public void nothingLiftsWithoutAVisibleBottomOverTerminalStrip() {
        Assert.assertEquals(0, TabPanelOverlayPolicy.liftPx(false, true, true, 126, 6));
        Assert.assertEquals(0, TabPanelOverlayPolicy.liftPx(true, false, true, 126, 6));
        Assert.assertEquals(0, TabPanelOverlayPolicy.liftPx(true, true, false, 126, 6));
        Assert.assertEquals(126 + 6,
            TabPanelOverlayPolicy.liftPx(true, true, true, 126, 6));
    }

    @Test
    public void negativeMeasurementsNeverPushControlsDown() {
        Assert.assertEquals(0, TabPanelOverlayPolicy.liftPx(-10, -2));
    }
}
