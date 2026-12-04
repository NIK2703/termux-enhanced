package com.termux.view;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * Unit tests for the single horizontal transform a run receives.
 *
 * <p>The natural and stretched-grid text passes both call {@link TerminalRenderer#runTextScale}.
 * The regression this pins is the old stretched path, which derived the mismatch factor as
 * {@code measured / expected} instead of {@code expected / measured} and then composed it with the
 * emoji cell fit. A fallback emoji measured wider than its two cells was therefore enlarged,
 * shifted and clipped; one measured narrower was shrunk further. The two corrections must never
 * be composed.</p>
 */
public class TerminalRendererRunTextScaleTest {

    private static final float CELL = 10f;

    private static float scale(int runWidthColumns, int runTextColumns, float measuredWidth,
                               float shapedWidth, boolean mismatch, boolean emoji,
                               boolean cellFitted) {
        return TerminalRenderer.runTextScale(CELL, runWidthColumns, runTextColumns,
            measuredWidth, shapedWidth, mismatch, emoji, cellFitted);
    }

    @Test
    public void emojiUsesTheShapedRunAndIgnoresTheCachedMismatch() {
        // The shaper says exactly two cells even though the cached per-code-point advance says
        // 1.5. Applying the mismatch correction here would stretch the glyph to 2.67 cells.
        assertEquals(1f, scale(2, 2, 15f, 20f, true, true, false), 0f);
    }

    @Test
    public void emojiFitsTheShapedRunNotTheCachedMeasurement() {
        // Shaped 2.5 cells for a two-cell slot => squeeze by 0.8. The old double transform used
        // the cached 1.5-cell measurement (1.333) and then applied the shaped fit again.
        assertEquals(0.8f, scale(2, 2, 15f, 25f, true, true, false), 0.000001f);
    }

    @Test
    public void emojiFallsBackToTheCachedMeasurementOnlyWhenShapingIsUnusable() {
        assertEquals(4f / 3f, scale(2, 2, 15f, 0f, true, true, false), 0.000001f);
    }

    @Test
    public void ordinaryMismatchKeepsTheHistoricalDirection() {
        // One-cell glyph measured 1.25 cells: squeeze to 0.8.
        assertEquals(0.8f, scale(1, 1, 12.5f, 0f, true, false, false), 0.000001f);
        // One-cell glyph measured 0.8 cells: stretch to 1.25.
        assertEquals(1.25f, scale(1, 1, 8f, 0f, true, false, false), 0.000001f);
    }

    @Test
    public void exactRunsNeedNoTransform() {
        assertEquals(1f, scale(2, 2, 20f, 20f, false, false, false), 0f);
        assertEquals(1f, scale(2, 2, 20f, 20f, true, false, false), 0f);
    }

    @Test
    public void explicitGridFitsTheShapedRun() {
        // The paint is calibrated to 10 px cells; the shaped run advances 9 px for one cell.
        assertEquals(10f / 9f, scale(1, 1, 0f, 9f, false, false, true), 0.000001f);
    }

    @Test
    public void degenerateMeasurementsLeaveTheRunAlone() {
        assertEquals(1f, scale(1, 1, 0f, 0f, true, false, false), 0f);
        assertEquals(1f, scale(1, 1, Float.NaN, 0f, true, false, false), 0f);
        assertEquals(1f, scale(1, 1, 10f, Float.NaN, true, true, false), 0f);
        assertEquals(1f, TerminalRenderer.runTextScale(0f, 1, 1, 10f, 10f,
            true, false, false), 0f);
    }
}
