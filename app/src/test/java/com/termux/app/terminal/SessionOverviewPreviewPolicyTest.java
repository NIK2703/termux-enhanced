package com.termux.app.terminal;

import com.termux.app.terminal.overview.preview.SessionOverviewPreviewThrottle;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** Unit tests for the visibility and dirty decisions used by the overview preview scheduler. */
public class SessionOverviewPreviewPolicyTest {

    @Test
    public void cardStrictlyAboveViewportIsNotVisible() {
        assertFalse(SessionOverviewPreviewThrottle.isVisible(0, 100, 200, 500));
    }

    @Test
    public void cardStrictlyBelowViewportIsNotVisible() {
        assertFalse(SessionOverviewPreviewThrottle.isVisible(800, 900, 200, 500));
    }

    @Test
    public void cardOverlappingTheViewportEdgeIsVisible() {
        assertTrue(SessionOverviewPreviewThrottle.isVisible(0, 101, 100, 500));
        assertTrue(SessionOverviewPreviewThrottle.isVisible(599, 699, 100, 500));
    }

    @Test
    public void unlaidOutViewportIsTreatedAsVisible() {
        assertTrue(SessionOverviewPreviewThrottle.isVisible(0, 0, 0, 0));
    }

    @Test
    public void zeroHeightCardIsNotVisibleInALaidOutViewport() {
        assertFalse(SessionOverviewPreviewThrottle.isVisible(100, 100, 0, 500));
    }
}
