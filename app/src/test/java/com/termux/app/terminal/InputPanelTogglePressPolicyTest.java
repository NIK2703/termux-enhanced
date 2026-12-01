package com.termux.app.terminal;

import org.junit.Assert;
import org.junit.Test;

/**
 * Pins the extra-keys toggle against the touch-up auto-dismiss that runs before the button click.
 */
public class InputPanelTogglePressPolicyTest {

    @Test
    public void extraKeyToggleClosesPanelThatWasOpenWhenThePressStarted() {
        // The auto-dismiss has already made panelVisibleNow false when the click runs.
        Assert.assertFalse(InputPanelTogglePressPolicy.targetVisibility(true, true, false));
    }

    @Test
    public void extraKeyToggleOpensPanelThatWasClosedWhenThePressStarted() {
        Assert.assertTrue(InputPanelTogglePressPolicy.targetVisibility(true, false, false));
    }

    @Test
    public void nonPressCallerUsesLiveVisibility() {
        Assert.assertFalse(InputPanelTogglePressPolicy.targetVisibility(false, false, true));
        Assert.assertTrue(InputPanelTogglePressPolicy.targetVisibility(false, true, false));
    }
}
