package com.termux.app.terminal;

import org.junit.Assert;
import org.junit.Test;
import com.termux.app.TermuxActivity.InputPanelToggleGesturePolicy;

/**
 * Pins the extra-keys toggle against the touch-up auto-dismiss that runs before the button click.
 */
public class InputPanelTogglePressPolicyTest {

    @Test
    public void extraKeyToggleClosesPanelThatWasOpenWhenThePressStarted() {
        // The auto-dismiss has already made panelVisibleNow false when the click runs.
        Assert.assertFalse(InputPanelToggleGesturePolicy.targetVisibility(true, true, false));
    }

    @Test
    public void extraKeyToggleOpensPanelThatWasClosedWhenThePressStarted() {
        Assert.assertTrue(InputPanelToggleGesturePolicy.targetVisibility(true, false, false));
    }

    @Test
    public void nonPressCallerUsesLiveVisibility() {
        Assert.assertFalse(InputPanelToggleGesturePolicy.targetVisibility(false, false, true));
        Assert.assertTrue(InputPanelToggleGesturePolicy.targetVisibility(false, true, false));
    }
}
