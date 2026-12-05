package com.termux.view;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * Host-side checks for the natural-text visual-grid math.
 *
 * <p>Fill mode never scales a glyph: the extra horizontal space belongs to letter spacing and the
 * extra vertical space belongs to leading around the natural line box. A preview whose cells are
 * smaller than the preferred font fits the font size before rendering, so the renderer itself has
 * no compression path.</p>
 */
public final class TerminalRendererVisualTextTest {

    private static final float CELL = 20f;
    private static final float FONT = 16f;
    private static final float LINE = 32f;
    private static final float ASCENT = -26f;

    @Test
    public void letterSpacingTurnsNaturalAdvanceIntoVisualCellPitch() {
        final float spacing = TerminalRenderer.visualLetterSpacing(CELL, FONT, 40f);
        assertEquals(0.1f, spacing, 0.0001f);
        assertEquals(CELL, FONT + spacing * 40f, 0.0001f);
        assertEquals(0f, TerminalRenderer.visualLetterSpacing(FONT, FONT, 40f), 0f);
    }

    @Test
    public void baselineCentresNaturalLineBoxAndUsesAndroidAscent() {
        // At natural row height the baseline is exactly the old natural baseline.
        assertEquals(26f, TerminalRenderer.visualBaseline(0f, LINE, LINE, ASCENT), 0f);
        // At double height the extra leading is split above and below the line box.
        assertEquals(42f, TerminalRenderer.visualBaseline(0f, LINE * 2f, LINE, ASCENT), 0f);
        // A non-zero row origin just moves the baseline by the same amount.
        assertEquals(50f, TerminalRenderer.visualBaseline(8f, LINE * 2f, LINE, ASCENT), 0f);
    }

    @Test
    public void invalidLetterSpacingFallsBackToZero() {
        assertEquals(0f, TerminalRenderer.visualLetterSpacing(0f, FONT, 40f), 0f);
        assertEquals(0f, TerminalRenderer.visualLetterSpacing(CELL, 0f, 40f), 0f);
        assertEquals(0f, TerminalRenderer.visualLetterSpacing(CELL, FONT, 0f), 0f);
    }
}
