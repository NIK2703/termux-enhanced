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
        assertTrue(MinifontGeometry.isLocalGraphic(0x25F8));
        assertTrue(MinifontGeometry.isLocalGraphic(0x25FA));
        assertTrue(MinifontGeometry.isLocalGraphic(0x25FF));
        assertTrue(MinifontGeometry.isLocalGraphic(0x2800));
        assertTrue(MinifontGeometry.isLocalGraphic(0x28FF));
        assertTrue(MinifontGeometry.isLocalGraphic(0xE0B0));
        assertTrue(MinifontGeometry.isLocalGraphic(0xE0BF));
        assertTrue(MinifontGeometry.isLocalGraphic(0xE0D2));
        assertTrue(MinifontGeometry.isLocalGraphic(0xE0D4));
        assertTrue(MinifontGeometry.isLocalGraphic(0xF5D0));
        assertTrue(MinifontGeometry.isLocalGraphic(0xF60D));
        assertTrue(MinifontGeometry.isLocalGraphic(0x1FB00));
        assertTrue(MinifontGeometry.isLocalGraphic(0x1FB3B));
        assertTrue(MinifontGeometry.isLocalGraphic(0x1FB3C));
        assertTrue(MinifontGeometry.isLocalGraphic(0x1FB67));
        assertTrue(MinifontGeometry.isLocalGraphic(0x1FB68));
        assertTrue(MinifontGeometry.isLocalGraphic(0x1FB6F));
        assertTrue(MinifontGeometry.isLocalGraphic(0x1FB70));
        assertTrue(MinifontGeometry.isLocalGraphic(0x1FB7B));
        assertTrue(MinifontGeometry.isLocalGraphic(0x1FB7C));
        assertTrue(MinifontGeometry.isLocalGraphic(0x1FB97));
        assertTrue(MinifontGeometry.isLocalGraphic(0x1FB98));
        assertTrue(MinifontGeometry.isLocalGraphic(0x1FB9F));
        assertTrue(MinifontGeometry.isLocalGraphic(0x1FBA0));
        assertTrue(MinifontGeometry.isLocalGraphic(0x1FBAF));
        assertTrue(MinifontGeometry.isLocalGraphic(0x1FBBD));
        assertTrue(MinifontGeometry.isLocalGraphic(0x1FBCE));
        assertTrue(MinifontGeometry.isLocalGraphic(0x1FBD0));
        assertTrue(MinifontGeometry.isLocalGraphic(0x1FBEF));
        assertFalse(MinifontGeometry.isLocalGraphic(0x1FBB0));
        assertFalse(MinifontGeometry.isLocalGraphic(0x1FBC0));
        assertFalse(MinifontGeometry.isLocalGraphic(0x1FBF0));
        assertFalse(MinifontGeometry.isLocalGraphic(0x1FBFF));
        assertTrue(MinifontGeometry.isLocalGraphic(0x1CC1B));
        assertTrue(MinifontGeometry.isLocalGraphic(0x1CC1E));
        assertTrue(MinifontGeometry.isLocalGraphic(0x1CC21));
        assertTrue(MinifontGeometry.isLocalGraphic(0x1CC2F));
        assertTrue(MinifontGeometry.isLocalGraphic(0x1CC30));
        assertTrue(MinifontGeometry.isLocalGraphic(0x1CC3F));
        assertTrue(MinifontGeometry.isLocalGraphic(0x1CD00));
        assertTrue(MinifontGeometry.isLocalGraphic(0x1CDE5));
        assertTrue(MinifontGeometry.isLocalGraphic(0x1CE00));
        assertTrue(MinifontGeometry.isLocalGraphic(0x1CE01));
        assertTrue(MinifontGeometry.isLocalGraphic(0x1CE0B));
        assertTrue(MinifontGeometry.isLocalGraphic(0x1CE0C));
        assertTrue(MinifontGeometry.isLocalGraphic(0x1CE16));
        assertTrue(MinifontGeometry.isLocalGraphic(0x1CE19));
        assertTrue(MinifontGeometry.isLocalGraphic(0x1CE51));
        assertTrue(MinifontGeometry.isLocalGraphic(0x1CE8F));
        assertTrue(MinifontGeometry.isLocalGraphic(0x1CE90));
        assertTrue(MinifontGeometry.isLocalGraphic(0x1CEAF));
        assertFalse(MinifontGeometry.isLocalGraphic(0x1CC1A));
        assertFalse(MinifontGeometry.isLocalGraphic(0x1CC1F));
        assertFalse(MinifontGeometry.isLocalGraphic(0x1CC20));
        assertFalse(MinifontGeometry.isLocalGraphic(0x1CC40));
        assertFalse(MinifontGeometry.isLocalGraphic(0x1CDE6));
        assertFalse(MinifontGeometry.isLocalGraphic(0x1CE02));
        assertFalse(MinifontGeometry.isLocalGraphic(0x1CE0A));
        assertFalse(MinifontGeometry.isLocalGraphic(0x1CE0D));
        assertFalse(MinifontGeometry.isLocalGraphic(0x1CE15));
        assertFalse(MinifontGeometry.isLocalGraphic(0x1CE1A));
        assertFalse(MinifontGeometry.isLocalGraphic(0x1CE50));
        assertFalse(MinifontGeometry.isLocalGraphic(0x1CEB0));
        assertFalse(MinifontGeometry.isLocalGraphic(0xE0AF));
        assertFalse(MinifontGeometry.isLocalGraphic(0xE0C0));
        assertFalse(MinifontGeometry.isLocalGraphic(0xE0D3));
        assertFalse(MinifontGeometry.isLocalGraphic(0xF5CF));
        assertFalse(MinifontGeometry.isLocalGraphic(0xF60E));
        assertFalse(MinifontGeometry.isLocalGraphic(0x1FAFF));
        assertFalse(MinifontGeometry.isLocalGraphic(0x24FF));
        assertFalse(MinifontGeometry.isLocalGraphic(0x25A0));
        assertFalse(MinifontGeometry.isLocalGraphic(0x25F7));
        assertFalse(MinifontGeometry.isLocalGraphic(0x25FB));
        assertFalse(MinifontGeometry.isLocalGraphic(0x25FE));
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
        for (int codePoint = 0x25F8; codePoint <= 0x25FA; codePoint++) {
            assertEquals("U+" + Integer.toHexString(codePoint),
                1, WcWidth.width(codePoint));
        }
        assertEquals(1, WcWidth.width(0x25FF));
        for (int codePoint = 0x2800; codePoint <= 0x28FF; codePoint++) {
            assertEquals("U+" + Integer.toHexString(codePoint),
                1, WcWidth.width(codePoint));
        }
        for (int codePoint = 0xE0B0; codePoint <= 0xE0BF; codePoint++) {
            assertEquals("U+" + Integer.toHexString(codePoint),
                1, WcWidth.width(codePoint));
        }
        assertEquals(1, WcWidth.width(0xE0D2));
        assertEquals(1, WcWidth.width(0xE0D4));
        for (int codePoint = 0xF5D0; codePoint <= 0xF60D; codePoint++) {
            assertEquals("U+" + Integer.toHexString(codePoint),
                1, WcWidth.width(codePoint));
        }
        for (int codePoint = 0x1FB00; codePoint <= 0x1FB67; codePoint++) {
            assertEquals("U+" + Integer.toHexString(codePoint),
                1, WcWidth.width(codePoint));
        }
        for (int codePoint = 0x1FB68; codePoint <= 0x1FBEF; codePoint++) {
            assertEquals("U+" + Integer.toHexString(codePoint),
                1, WcWidth.width(codePoint));
        }
        assertEquals(1, WcWidth.width(0x1CC1B));
        assertEquals(1, WcWidth.width(0x1CC1E));
        for (int codePoint = 0x1CC21; codePoint <= 0x1CC3F; codePoint++) {
            assertEquals("U+" + Integer.toHexString(codePoint),
                1, WcWidth.width(codePoint));
        }
        for (int codePoint = 0x1CD00; codePoint <= 0x1CDE5; codePoint++) {
            assertEquals("U+" + Integer.toHexString(codePoint),
                1, WcWidth.width(codePoint));
        }
        for (int codePoint = 0x1CE00; codePoint <= 0x1CE01; codePoint++) {
            assertEquals("U+" + Integer.toHexString(codePoint),
                1, WcWidth.width(codePoint));
        }
        for (int codePoint = 0x1CE0B; codePoint <= 0x1CE0C; codePoint++) {
            assertEquals("U+" + Integer.toHexString(codePoint),
                1, WcWidth.width(codePoint));
        }
        for (int codePoint = 0x1CE16; codePoint <= 0x1CE19; codePoint++) {
            assertEquals("U+" + Integer.toHexString(codePoint),
                1, WcWidth.width(codePoint));
        }
        for (int codePoint = 0x1CE51; codePoint <= 0x1CEAF; codePoint++) {
            assertEquals("U+" + Integer.toHexString(codePoint),
                1, WcWidth.width(codePoint));
        }
    }

    @Test
    public void legacyFractionsAlignAtSharedBoundaries() {
        assertEquals(10, MinifontGeometry.fractionMin(20, 1, 2));
        assertEquals(10, MinifontGeometry.fractionMax(20, 1, 2));
        assertEquals(3, MinifontGeometry.fractionMin(7, 1, 2));
        assertEquals(4, MinifontGeometry.fractionMax(7, 1, 2));
        assertEquals(3, MinifontGeometry.fractionMin(10, 1, 3));
        assertEquals(3, MinifontGeometry.fractionMax(10, 1, 3));
        assertEquals(7, MinifontGeometry.fractionMin(10, 2, 3));
        assertEquals(7, MinifontGeometry.fractionMax(10, 2, 3));
        assertEquals(2, MinifontGeometry.fractionMax(16, 1, 8));
        assertEquals(14, MinifontGeometry.fractionMin(16, 7, 8));
        assertEquals(16, MinifontGeometry.fractionMax(16, 8, 8));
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
