package com.termux.view;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * Unit tests for the dual-unit metrics value.
 *
 * <p>The pixel fields are the raster and pty contract; the dp accessors are the app-facing view of
 * the same values. These tests use {@link TerminalMetrics#fromRaw} so they do not need an Android
 * Paint, and they pin the two places where a unit slip would be easy: the pty's truncated cell
 * width and the density-0 legacy fallback.</p>
 */
public class TerminalMetricsTest {

    @Test
    public void dpAccessorsDivideThePixelContract() {
        final TerminalMetrics metrics = TerminalMetrics.fromRaw(
                12, 2.75f, 33, 10.5f, 20, 25);

        assertTrue(metrics.isDp());
        assertEquals(12, metrics.textSizeDp);
        assertEquals(33, metrics.textSizePx);
        assertEquals(10, metrics.cellWidthPx()); // pty keeps the historical truncation
        assertEquals(10.5f / 2.75f, metrics.fontWidthDp(), 0.00001f);
        assertEquals(20f / 2.75f, metrics.lineSpacingDp(), 0.00001f);
        assertEquals(5, metrics.ascentPx());
        assertEquals(5f / 2.75f, metrics.ascentDp(), 0.00001f);
    }

    @Test
    public void legacyPixelMetricsFallBackToPixels() {
        final TerminalMetrics metrics = TerminalMetrics.fromRaw(
                0, 0f, 26, 15.5f, 30, 38);

        assertFalse(metrics.isDp());
        assertEquals(15.5f, metrics.fontWidthDp(), 0f);
        assertEquals(30f, metrics.lineSpacingDp(), 0f);
        assertEquals(8, metrics.ascentPx());
        assertEquals(8f, metrics.ascentDp(), 0f);
    }

    @Test
    public void unusableDensityDoesNotProduceANonFiniteDpValue() {
        final TerminalMetrics metrics = TerminalMetrics.fromRaw(
                12, Float.NaN, 12, 7f, 15, 19);

        assertEquals(7f, metrics.fontWidthDp(), 0f);
        assertEquals(15f, metrics.lineSpacingDp(), 0f);
        assertEquals(4f, metrics.ascentDp(), 0f);
    }
}
