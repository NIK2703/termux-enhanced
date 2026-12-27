package com.termux.app.terminal.pager;

import org.junit.Assert;
import org.junit.Test;

/** Authority rule that keeps the active pager page able to resize its pty. */
public class SizeAuthorityPolicyTest {

    private static final Integer A = 1;
    private static final Integer B = 2;
    private static final Integer C = 3;

    @Test
    public void visiblePairAndCurrentPageMayClaim() {
        Assert.assertTrue(TerminalPagerAdapter.hasSizeAuthorityFor(true, null, A, B, A, A));
        Assert.assertTrue(TerminalPagerAdapter.hasSizeAuthorityFor(true, null, A, B, A, B));
        // A programmatic tab jump can leave the visible pair on the previous page.
        Assert.assertTrue(TerminalPagerAdapter.hasSizeAuthorityFor(true, null, A, null, C, C));
        Assert.assertFalse(TerminalPagerAdapter.hasSizeAuthorityFor(true, null, A, null, C, B));
    }

    @Test
    public void pendingOverviewTargetIsTheOnlyClaimer() {
        Assert.assertTrue(TerminalPagerAdapter.hasSizeAuthorityFor(true, C, A, B, A, C));
        Assert.assertFalse(TerminalPagerAdapter.hasSizeAuthorityFor(true, C, A, B, A, A));
    }

    @Test
    public void backgroundOrSuspendedWindowClaimsNothing() {
        Assert.assertFalse(TerminalPagerAdapter.hasSizeAuthorityFor(false, null, A, B, A, A));
        Assert.assertFalse(TerminalPagerAdapter.hasSizeAuthorityFor(false, C, A, B, A, C));
        Assert.assertFalse(TerminalPagerAdapter.hasSizeAuthorityFor(true, null, A, B, A, null));
    }
}
