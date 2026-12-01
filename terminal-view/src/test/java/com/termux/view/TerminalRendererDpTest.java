package com.termux.view;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * The app carries the terminal font size in dp until the renderer boundary.
 *
 * <p>These tests pin the single conversion that produces the integer ppem used by the existing
 * glyph rasterisation path. Keeping the conversion here means a density change cannot leave a
 * stale pixel size in the preference or view layer.</p>
 */
public class TerminalRendererDpTest {

    @Test
    public void dpSizeIsConvertedWithTheCurrentDensity() {
        assertEquals(24, TerminalRenderer.pxFromDp(12, 2f));
        assertEquals(33, TerminalRenderer.pxFromDp(12, 2.75f));
        assertEquals(36, TerminalRenderer.pxFromDp(12, 3f));
    }

    @Test
    public void differentDensitiesProduceDifferentPixelSizes() {
        final int lowDensity = TerminalRenderer.pxFromDp(12, 1.5f);
        final int highDensity = TerminalRenderer.pxFromDp(12, 3f);
        assertEquals(18, lowDensity);
        assertEquals(36, highDensity);
    }

    @Test
    public void unusableDensityFallsBackToTheDpValue() {
        assertEquals(12, TerminalRenderer.pxFromDp(12, 0f));
        assertEquals(12, TerminalRenderer.pxFromDp(12, Float.NaN));
        assertEquals(12, TerminalRenderer.pxFromDp(12, Float.POSITIVE_INFINITY));
    }

    @Test
    public void nonPositiveSizeStillProducesAUsablePaintSize() {
        assertEquals(1, TerminalRenderer.pxFromDp(0, 2f));
        assertEquals(1, TerminalRenderer.pxFromDp(-4, 2f));
    }

    @Test
    public void densityMatrixMatchesIntegerPpemRules() {
        final int[] sizes = {8, 10, 12, 14, 16, 20, 24};
        final float[] densities = {1f, 1.5f, 2f, 2.625f, 3f, 4f};
        for (int size : sizes) {
            for (float density : densities) {
                final int expected = Math.max(1, Math.round(size * density));
                assertEquals("dp=" + size + " density=" + density,
                        expected, TerminalRenderer.pxFromDp(size, density));
            }
        }
    }
}
