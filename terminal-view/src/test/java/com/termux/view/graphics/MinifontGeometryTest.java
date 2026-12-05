package com.termux.view.graphics;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.termux.terminal.WcWidth;

import org.junit.Test;

public final class MinifontGeometryTest {

    @Test
    public void coversTheBoxAndBlockRanges() {
        assertTrue(MinifontGeometry.isLocalGraphic(0x2500));
        assertTrue(MinifontGeometry.isLocalGraphic(0x257F));
        assertTrue(MinifontGeometry.isLocalGraphic(0x2580));
        assertTrue(MinifontGeometry.isLocalGraphic(0x259F));
        assertTrue(MinifontGeometry.isLocalGraphic(0x23B8));
        assertTrue(MinifontGeometry.isLocalGraphic(0x23BD));
        assertTrue(MinifontGeometry.isLocalGraphic(0x25E2));
        assertTrue(MinifontGeometry.isLocalGraphic(0x25E5));
        assertTrue(MinifontGeometry.isLocalGraphic(0x2800));
        assertTrue(MinifontGeometry.isLocalGraphic(0x28FF));
        assertFalse(MinifontGeometry.isLocalGraphic(0x24FF));
        assertFalse(MinifontGeometry.isLocalGraphic(0x25A0));
        assertFalse(MinifontGeometry.isLocalGraphic(0x27FF));
        assertFalse(MinifontGeometry.isLocalGraphic(0x2900));
    }

    @Test
    public void everyLocalGraphicOccupiesExactlyOneCell() {
        for (int codePoint = 0x2500; codePoint <= 0x259F; codePoint++) {
            assertEquals("U+" + Integer.toHexString(codePoint),
                1, WcWidth.width(codePoint));
        }
        for (int codePoint = 0x23B8; codePoint <= 0x23BD; codePoint++) {
            assertEquals("U+" + Integer.toHexString(codePoint),
                1, WcWidth.width(codePoint));
        }
        for (int codePoint = 0x25E2; codePoint <= 0x25E5; codePoint++) {
            assertEquals("U+" + Integer.toHexString(codePoint),
                1, WcWidth.width(codePoint));
        }
        for (int codePoint = 0x2800; codePoint <= 0x28FF; codePoint++) {
            assertEquals("U+" + Integer.toHexString(codePoint),
                1, WcWidth.width(codePoint));
        }
    }

    @Test
    public void sharedCellEdgesUseOneRoundedExpression() {
        final float fontWidth = 10.3f;
        for (int column = 0; column < 8; column++) {
            assertEquals(MinifontGeometry.cellLeft(column + 1, fontWidth),
                MinifontGeometry.cellRight(column, 1, fontWidth));
        }
        assertEquals(0, MinifontGeometry.cellLeft(0, fontWidth));
        assertEquals(10, MinifontGeometry.cellLeft(1, fontWidth));
        assertEquals(21, MinifontGeometry.cellLeft(2, fontWidth));
        assertEquals(21, MinifontGeometry.cellRight(0, 2, fontWidth));
    }

    @Test
    public void boxBoundariesHaveTheVteHeavyLightHeavyStrips() {
        assertArrayEquals(new int[]{0, 8, 9, 12, 13, 20},
            MinifontGeometry.boxBoundaries(20, 3, 5));
        assertArrayEquals(new int[]{0, 18, 19, 22, 23, 40},
            MinifontGeometry.boxBoundaries(40, 3, 5));
    }

    @Test
    public void lineThicknessUsesNaturalAdvanceAndVteHeavyRule() {
        assertEquals(1, MinifontGeometry.lightWidth(4));
        assertEquals(3, MinifontGeometry.lightWidth(19));
        assertEquals(4, MinifontGeometry.lightWidth(20));
        assertEquals(5, MinifontGeometry.heavyWidth(0x2501, 19));
        assertEquals(9, MinifontGeometry.heavyWidth(0x2550, 19));
        assertEquals(20, MinifontGeometry.fontWidthForLines(19.9f));
        assertEquals(19, MinifontGeometry.fontWidthForLines(19.4f));
        assertEquals(1, MinifontGeometry.fontWidthForLines(0f));
    }

    @Test
    public void brailleBoxKeepsNaturalProportionsAndFitsTheCell() {
        // At a 16 px font the natural Braille cell is about 11 x 17 px.
        assertEquals(11, MinifontGeometry.brailleBoxWidth(11, 30));
        assertEquals(17, MinifontGeometry.brailleBoxHeight(11, 30));
        assertEquals(3, MinifontGeometry.brailleDotDiameter(11, 17));
        // At a 40 px font the natural cell is 28 x 43 px with 8 px dots.
        assertEquals(28, MinifontGeometry.brailleBoxWidth(28, 60));
        assertEquals(43, MinifontGeometry.brailleBoxHeight(28, 60));
        assertEquals(8, MinifontGeometry.brailleDotDiameter(28, 43));
        // A cell smaller than the natural box clamps it instead of overflowing.
        assertEquals(5, MinifontGeometry.brailleBoxWidth(11, 5));
        assertEquals(9, MinifontGeometry.brailleBoxHeight(11, 9));
        assertEquals(1, MinifontGeometry.brailleDotDiameter(11, 3));
        assertEquals(0, MinifontGeometry.brailleBoxWidth(0, 20));
        assertEquals(0, MinifontGeometry.brailleBoxHeight(11, 0));
    }

    @Test
    public void shadeAlphaMatchesQuarterSteps() {
        assertEquals(63, MinifontGeometry.shadeAlpha(0x2591));
        assertEquals(127, MinifontGeometry.shadeAlpha(0x2592));
        assertEquals(191, MinifontGeometry.shadeAlpha(0x2593));
    }

    @Test
    public void scanlinesShareTheRowWithTheCentreOnTheMiddle() {
        assertEquals(0, MinifontGeometry.scanlineY(1, 45, 4));
        assertEquals(10, MinifontGeometry.scanlineY(3, 45, 4));
        assertEquals(20, MinifontGeometry.scanlineY(5, 45, 4));
        assertEquals(30, MinifontGeometry.scanlineY(7, 45, 4));
        assertEquals(40, MinifontGeometry.scanlineY(9, 45, 4));
    }
}
