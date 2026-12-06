package com.termux.app.terminal;

import org.junit.Assert;
import org.junit.Test;
import com.termux.app.terminal.panel.TabPanelOverlayController.Policy;

/** Pins the over-terminal strip's timing trigger and lift arithmetic. */
public class TabPanelOverlayPolicyTest {

    @Test
    public void repeatedLayoutCallbackIsNotAScroll() {
        Assert.assertFalse(Policy.isScrollSample(2, 0f, 2, 0f));
        Assert.assertFalse(Policy.isScrollSample(2, 0.5f, 2, 0.5f));
    }

    @Test
    public void movingToAnotherPageOrOffsetIsAScroll() {
        Assert.assertTrue(Policy.isScrollSample(2, 0f, 3, 0f));
        Assert.assertTrue(Policy.isScrollSample(2, 0f, 2, 0.01f));
    }

    @Test
    public void bottomStripLiftIsItsHeightPlusTheGapBelowIt() {
        Assert.assertEquals(132, Policy.liftPx(126, 6));
    }

    @Test
    public void nothingLiftsWithoutAVisibleBottomOverTerminalStrip() {
        Assert.assertEquals(0, Policy.liftPx(false, true, true, 126, 6));
        Assert.assertEquals(0, Policy.liftPx(true, false, true, 126, 6));
        Assert.assertEquals(0, Policy.liftPx(true, true, false, 126, 6));
        Assert.assertEquals(126 + 6,
            Policy.liftPx(true, true, true, 126, 6));
    }

    @Test
    public void negativeMeasurementsNeverPushControlsDown() {
        Assert.assertEquals(0, Policy.liftPx(-10, -2));
    }
}
