package com.termux.app.terminal;

import org.junit.Assert;
import org.junit.Test;
import com.termux.app.TermuxActivity.InputPanelToggleGesturePolicy;

/**
 * Pins the swipe fallback on the input-panel toggle button while the quick-action row is on.
 */
public class InputPanelToggleGesturePolicyTest {

    @Test
    public void quickActionsDisablePasteAndAttachSwipesInEveryPanelState() {
        Assert.assertFalse(InputPanelToggleGesturePolicy.handlesPasteAndAttachSwipes(true));
        Assert.assertTrue(InputPanelToggleGesturePolicy.handlesPasteAndAttachSwipes(false));
    }

    @Test
    public void historySwipeStaysAvailableUntilTheOpenPanelShowsTheRow() {
        Assert.assertTrue(InputPanelToggleGesturePolicy.handlesHistorySwipe(false, true));
        Assert.assertFalse(InputPanelToggleGesturePolicy.handlesHistorySwipe(true, true));
        Assert.assertTrue(InputPanelToggleGesturePolicy.handlesHistorySwipe(false, false));
        Assert.assertTrue(InputPanelToggleGesturePolicy.handlesHistorySwipe(true, false));
    }
}
