package com.termux.view;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;

import org.junit.Test;

/** Unit tests for the B4/P2b vector-text Paint cache key. */
public class TerminalRendererPaintCacheTest {

    @Test
    public void sameColourAndStyleShareOneKey() {
        assertEquals(
            TerminalRenderer.vectorPaintKey(0xFF112233, true, false, true, false),
            TerminalRenderer.vectorPaintKey(0xFF112233, true, false, true, false));
    }

    @Test
    public void colourIsPartOfTheKey() {
        assertNotEquals(
            TerminalRenderer.vectorPaintKey(0xFF112233, false, false, false, false),
            TerminalRenderer.vectorPaintKey(0xFF112234, false, false, false, false));
    }

    @Test
    public void everyStyleBitIsPartOfTheKey() {
        final long plain = TerminalRenderer.vectorPaintKey(0xFF112233, false, false, false, false);
        assertNotEquals(plain,
            TerminalRenderer.vectorPaintKey(0xFF112233, true, false, false, false));
        assertNotEquals(plain,
            TerminalRenderer.vectorPaintKey(0xFF112233, false, true, false, false));
        assertNotEquals(plain,
            TerminalRenderer.vectorPaintKey(0xFF112233, false, false, true, false));
        assertNotEquals(plain,
            TerminalRenderer.vectorPaintKey(0xFF112233, false, false, false, true));
    }

    @Test
    public void opaqueWhiteDoesNotCollideWithTheUnknownSentinel() {
        assertNotEquals(-1L,
            TerminalRenderer.vectorPaintKey(0xFFFFFFFF, false, false, false, false));
    }

    @Test
    public void transparentAndOpaqueColoursDoNotCollide() {
        assertNotEquals(
            TerminalRenderer.vectorPaintKey(0x00112233, false, false, false, false),
            TerminalRenderer.vectorPaintKey(0xFF112233, false, false, false, false));
    }
}
