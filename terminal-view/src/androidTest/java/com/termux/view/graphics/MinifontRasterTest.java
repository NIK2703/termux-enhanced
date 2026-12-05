package com.termux.view.graphics;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;

import androidx.test.ext.junit.runners.AndroidJUnit4;

import org.junit.Test;
import org.junit.runner.RunWith;

/**
 * Device-side raster checks for the integer decoration masks.
 *
 * <p>These are the pixel facts the unit tests cannot see: a full block covers its whole cell, two
 * neighbouring blocks meet without a background line, and box strokes meet at the shared edge.</p>
 */
@RunWith(AndroidJUnit4.class)
public final class MinifontRasterTest {

    private static final int CELL_WIDTH = 20;
    private static final int CELL_HEIGHT = 20;
    private static final int FONT_WIDTH = 19;

    @Test
    public void fullBlockCoversItsCell() {
        final Bitmap bitmap = newBitmap(CELL_WIDTH, CELL_HEIGHT);
        final Canvas canvas = new Canvas(bitmap);
        draw(canvas, 0x2588, 0, 0, CELL_WIDTH, CELL_HEIGHT);
        for (int y = 0; y < CELL_HEIGHT; y++) {
            for (int x = 0; x < CELL_WIDTH; x++) {
                assertEquals("pixel " + x + "," + y, Color.WHITE, bitmap.getPixel(x, y));
            }
        }
    }

    @Test
    public void adjacentFullBlocksHaveNoSeam() {
        final Bitmap bitmap = newBitmap(CELL_WIDTH * 2, CELL_HEIGHT);
        final Canvas canvas = new Canvas(bitmap);
        draw(canvas, 0x2588, 0, 0, CELL_WIDTH, CELL_HEIGHT);
        draw(canvas, 0x2588, CELL_WIDTH, 0, CELL_WIDTH * 2, CELL_HEIGHT);
        for (int y = 0; y < CELL_HEIGHT; y++) {
            assertWhite(bitmap, CELL_WIDTH - 1, y);
            assertWhite(bitmap, CELL_WIDTH, y);
        }
    }

    @Test
    public void adjacentFullBlocksMeetVertically() {
        final Bitmap bitmap = newBitmap(CELL_WIDTH, CELL_HEIGHT * 2);
        final Canvas canvas = new Canvas(bitmap);
        draw(canvas, 0x2588, 0, 0, CELL_WIDTH, CELL_HEIGHT);
        draw(canvas, 0x2588, 0, CELL_HEIGHT, CELL_WIDTH, CELL_HEIGHT * 2);
        for (int x = 0; x < CELL_WIDTH; x++) {
            assertWhite(bitmap, x, CELL_HEIGHT - 1);
            assertWhite(bitmap, x, CELL_HEIGHT);
        }
    }

    @Test
    public void horizontalBoxStrokesMeetAtTheCellEdge() {
        final Bitmap bitmap = newBitmap(CELL_WIDTH * 2, CELL_HEIGHT);
        final Canvas canvas = new Canvas(bitmap);
        draw(canvas, 0x2500, 0, 0, CELL_WIDTH, CELL_HEIGHT);
        draw(canvas, 0x2500, CELL_WIDTH, 0, CELL_WIDTH * 2, CELL_HEIGHT);
        assertWhite(bitmap, CELL_WIDTH - 1, 10);
        assertWhite(bitmap, CELL_WIDTH, 10);
    }

    @Test
    public void verticalBoxStrokesMeetAtTheRowEdge() {
        final Bitmap bitmap = newBitmap(CELL_WIDTH, CELL_HEIGHT * 2);
        final Canvas canvas = new Canvas(bitmap);
        draw(canvas, 0x2502, 0, 0, CELL_WIDTH, CELL_HEIGHT);
        draw(canvas, 0x2502, 0, CELL_HEIGHT, CELL_WIDTH, CELL_HEIGHT * 2);
        assertWhite(bitmap, 10, CELL_HEIGHT - 1);
        assertWhite(bitmap, 10, CELL_HEIGHT);
    }

    @Test
    public void upperHalfBlockLeavesTheLowerHalfEmpty() {
        final Bitmap bitmap = newBitmap(CELL_WIDTH, CELL_HEIGHT);
        final Canvas canvas = new Canvas(bitmap);
        draw(canvas, 0x2580, 0, 0, CELL_WIDTH, CELL_HEIGHT);
        assertWhite(bitmap, 10, 0);
        assertWhite(bitmap, 10, 9);
        assertEquals(Color.BLACK, bitmap.getPixel(10, 10));
        assertEquals(Color.BLACK, bitmap.getPixel(10, CELL_HEIGHT - 1));
    }

    @Test
    public void everyCoveredCodePointDrawsSomeInk() {
        for (int codePoint = 0x2500; codePoint <= 0x259F; codePoint++) {
            assertDrawsInk(codePoint);
        }
        for (int codePoint = 0x23B8; codePoint <= 0x23BD; codePoint++) {
            assertDrawsInk(codePoint);
        }
        for (int codePoint = 0x25E2; codePoint <= 0x25E5; codePoint++) {
            assertDrawsInk(codePoint);
        }
        for (int codePoint = 0x2801; codePoint <= 0x28FF; codePoint++) {
            assertDrawsInk(codePoint);
        }
    }

    @Test
    public void blankBrailleDrawsNothing() {
        final Bitmap bitmap = newBitmap(CELL_WIDTH, CELL_HEIGHT);
        final Canvas canvas = new Canvas(bitmap);
        draw(canvas, 0x2800, 0, 0, CELL_WIDTH, CELL_HEIGHT);
        assertFalse("U+2800 is the blank Braille pattern", hasInk(bitmap));
    }

    @Test
    public void brailleDotsFollowUnicodeBitOrder() {
        final int[] dotColumns = {0, 0, 0, 1, 1, 1, 0, 1};
        final int[] dotRows = {0, 1, 2, 0, 1, 2, 3, 3};
        final int boxWidth = MinifontGeometry.brailleBoxWidth(FONT_WIDTH, CELL_WIDTH);
        final int boxHeight = MinifontGeometry.brailleBoxHeight(FONT_WIDTH, CELL_HEIGHT);
        final int boxLeft = (CELL_WIDTH - boxWidth) / 2;
        final int boxTop = (CELL_HEIGHT - boxHeight) / 2;
        for (int bit = 0; bit < 8; bit++) {
            final Bitmap bitmap = newBitmap(CELL_WIDTH, CELL_HEIGHT);
            final Canvas canvas = new Canvas(bitmap);
            draw(canvas, 0x2800 | (1 << bit), 0, 0, CELL_WIDTH, CELL_HEIGHT);
            for (int dot = 0; dot < 8; dot++) {
                final int x = Math.round(
                    boxLeft + boxWidth * (dotColumns[dot] == 0 ? 0.25f : 0.75f));
                final int y = Math.round(
                    boxTop + boxHeight * (2 * dotRows[dot] + 1) / 8f);
                assertEquals("bit " + bit + " dot " + (dot + 1),
                    dot == bit, inkNear(bitmap, x, y, 1));
            }
            bitmap.recycle();
        }
    }

    @Test
    public void brailleBoxIsCentredAndKeepsNaturalSize() {
        final int cellWidth = 20;
        final int cellHeight = 30;
        final int fontWidth = 11;
        final int boxWidth = MinifontGeometry.brailleBoxWidth(fontWidth, cellWidth);
        final int boxHeight = MinifontGeometry.brailleBoxHeight(fontWidth, cellHeight);
        final int boxLeft = (cellWidth - boxWidth) / 2;
        final int boxTop = (cellHeight - boxHeight) / 2;
        assertTrue("test needs a visible top margin", boxTop > 0);

        final Bitmap bitmap = newBitmap(cellWidth, cellHeight);
        final Canvas canvas = new Canvas(bitmap);
        Minifont.draw(canvas, 0x28FF, 0, 0, cellWidth, cellHeight, fontWidth,
            Color.WHITE, false, false);
        for (int y = 0; y < cellHeight; y++) {
            for (int x = 0; x < cellWidth; x++) {
                final boolean outside = x < boxLeft || x >= boxLeft + boxWidth
                    || y < boxTop || y >= boxTop + boxHeight;
                if (outside) {
                    assertEquals("ink outside the natural Braille box at " + x + "," + y,
                        Color.BLACK, bitmap.getPixel(x, y));
                }
            }
        }
        assertTrue("the Braille box drew no ink", hasInk(bitmap));
        bitmap.recycle();
    }

    private static boolean inkNear(Bitmap bitmap, int centerX, int centerY, int radius) {
        for (int y = Math.max(0, centerY - radius); y <= Math.min(bitmap.getHeight() - 1,
                centerY + radius); y++) {
            for (int x = Math.max(0, centerX - radius); x <= Math.min(bitmap.getWidth() - 1,
                    centerX + radius); x++) {
                if (bitmap.getPixel(x, y) != Color.BLACK) return true;
            }
        }
        return false;
    }

    @Test
    public void translucentBlockKeepsTheDestinationAlpha() {
        final Bitmap bitmap = Bitmap.createBitmap(CELL_WIDTH, CELL_HEIGHT,
            Bitmap.Config.ARGB_8888);
        bitmap.eraseColor(Color.argb(128, 0, 0, 0));
        final Canvas canvas = new Canvas(bitmap);
        Minifont.draw(canvas, 0x2588, 0, 0, CELL_WIDTH, CELL_HEIGHT, FONT_WIDTH,
            Color.WHITE, true, true);
        final int pixel = bitmap.getPixel(10, 10);
        assertEquals(128, Color.alpha(pixel));
        assertTrue(Color.red(pixel) > 0);
    }

    private static Bitmap newBitmap(int width, int height) {
        final Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        bitmap.eraseColor(Color.BLACK);
        return bitmap;
    }

    private static void draw(Canvas canvas, int codePoint, int left, int top, int right,
                             int bottom) {
        Minifont.draw(canvas, codePoint, left, top, right, bottom, FONT_WIDTH,
            Color.WHITE, MinifontGeometry.isBlockElement(codePoint), false);
    }

    private static void assertDrawsInk(int codePoint) {
        final Bitmap bitmap = newBitmap(CELL_WIDTH, CELL_HEIGHT);
        final Canvas canvas = new Canvas(bitmap);
        draw(canvas, codePoint, 0, 0, CELL_WIDTH, CELL_HEIGHT);
        assertTrue(String.format("U+%04X drew nothing", codePoint), hasInk(bitmap));
        bitmap.recycle();
    }

    private static boolean hasInk(Bitmap bitmap) {
        for (int y = 0; y < bitmap.getHeight(); y++) {
            for (int x = 0; x < bitmap.getWidth(); x++) {
                if (bitmap.getPixel(x, y) != Color.BLACK) return true;
            }
        }
        return false;
    }

    private static void assertWhite(Bitmap bitmap, int x, int y) {
        assertEquals("pixel " + x + "," + y, Color.WHITE, bitmap.getPixel(x, y));
    }
}
