package com.termux.app.terminal;

import com.termux.app.TermuxAppConstants;

import org.junit.Assert;
import org.junit.Test;

/** Pure decisions shared by both tab-close geometry strategies. */
public class TabClosePolicyTest {

    @Test
    public void fittedCenteredLtrUsesGapClose() {
        Assert.assertEquals(TabClosePolicy.CloseMode.FITTED_CENTERED,
                TabClosePolicy.resolveCloseMode(180, true, true));
    }

    @Test
    public void overflowUsesWidthCollapse() {
        Assert.assertEquals(TabClosePolicy.CloseMode.WIDTH_COLLAPSE,
                TabClosePolicy.resolveCloseMode(180, false, true));
    }

    @Test
    public void fittedButNotCenteredUsesWidthCollapse() {
        Assert.assertEquals(TabClosePolicy.CloseMode.WIDTH_COLLAPSE,
                TabClosePolicy.resolveCloseMode(180, false, true));
    }

    @Test
    public void notLaidOutRemovesImmediately() {
        Assert.assertEquals(TabClosePolicy.CloseMode.IMMEDIATE,
                TabClosePolicy.resolveCloseMode(0, true, true));
    }

    @Test
    public void rtlKeepsWidthCollapseFallback() {
        Assert.assertEquals(TabClosePolicy.CloseMode.WIDTH_COLLAPSE,
                TabClosePolicy.resolveCloseMode(180, true, false));
    }

    @Test
    public void frozenOrWidthOwnerReplacesTransition() {
        Assert.assertEquals(TabClosePolicy.ChangingAction.DISABLE_REPLACE,
                TabClosePolicy.changingAction(true, false, false));
        Assert.assertEquals(TabClosePolicy.ChangingAction.DISABLE_REPLACE,
                TabClosePolicy.changingAction(false, true, false));
        Assert.assertEquals(TabClosePolicy.ChangingAction.DISABLE_REPLACE,
                TabClosePolicy.changingAction(false, true, true));
    }

    @Test
    public void fittedFadeKeepsChangingOff() {
        Assert.assertEquals(TabClosePolicy.ChangingAction.DISABLE_TYPE_ONLY,
                TabClosePolicy.changingAction(false, false, true));
    }

    @Test
    public void noOwnerRestoresChanging() {
        Assert.assertEquals(TabClosePolicy.ChangingAction.ENABLE,
                TabClosePolicy.changingAction(false, false, false));
    }

    @Test
    public void selectionAnimationIsBlockedByEveryGeometryOwner() {
        Assert.assertTrue(TabClosePolicy.selectionAnimationAllowed(false, false, false));
        Assert.assertFalse(TabClosePolicy.selectionAnimationAllowed(false, false, true));
        Assert.assertFalse(TabClosePolicy.selectionAnimationAllowed(true, false, false));
        Assert.assertFalse(TabClosePolicy.selectionAnimationAllowed(false, true, false));
    }

    @Test
    public void bothModesShareFadeAndSettlePhases() {
        Assert.assertEquals(100L, TabClosePolicy.FADE_MS);
        Assert.assertEquals(TermuxAppConstants.TabStrip.REFLOW_DURATION_MS,
                TabClosePolicy.SETTLE_MS);
        Assert.assertEquals(320L, TabClosePolicy.FADE_MS + TabClosePolicy.SETTLE_MS);
    }
}
