package com.termux.view;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.Typeface;

import androidx.test.ext.junit.runners.AndroidJUnit4;

import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalNotification;
import com.termux.terminal.TerminalOutput;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.nio.charset.StandardCharsets;

/**
 * Device-side checks that the stretched grid moves cell origins, not glyph outlines.
 *
 * <p>The background, cursor and local graphics already have their own integer geometry tests.
 * These tests cover the ordinary text layer: a glyph in a wider or taller visual cell must keep
 * the same pixel size as in the natural render, sit in the middle of its cell, and leave the
 * following cell aligned. They also pin the two places where letter spacing is easy to get wrong:
 * shaped text runs and text decorations.</p>
 */
@RunWith(AndroidJUnit4.class)
public final class StretchedNaturalTextRendererTest {

    private static final int TEXT_SIZE = 40;

    @Test
    public void stretchedCellsKeepNaturalGlyphSizeAndCentreIt() {
        final Raster natural = render("MMMM", 4, 1f, 1f, false);
        for (float[] scale : new float[][]{{1.5f, 1.5f}, {2f, 1f}, {1f, 2f}}) {
            final Raster stretched = render("MMMM", 4, scale[0], scale[1], true);
            for (int col = 0; col < 4; col++) {
                final Rect naturalBounds = inkBounds(natural, col, 0);
                final Rect stretchedBounds = inkBounds(stretched, col, 0);
                assertNotNull("natural cell " + col + " has no ink", naturalBounds);
                assertNotNull("stretched cell " + col + " has no ink", stretchedBounds);
                assertTrue("scale " + scale[0] + "x" + scale[1] + " cell " + col
                        + " changed glyph width from " + naturalBounds.width() + " to "
                        + stretchedBounds.width(),
                    Math.abs(naturalBounds.width() - stretchedBounds.width()) <= 2);
                assertTrue("scale " + scale[0] + "x" + scale[1] + " cell " + col
                        + " changed glyph height from " + naturalBounds.height() + " to "
                        + stretchedBounds.height(),
                    Math.abs(naturalBounds.height() - stretchedBounds.height()) <= 2);
                final float expected = (stretched.cellLeft(col)
                    + stretched.cellRight(col)) * 0.5f;
                final float actual = (stretchedBounds.left + stretchedBounds.right) * 0.5f;
                assertTrue("scale " + scale[0] + "x" + scale[1] + " cell " + col
                        + " centre " + actual + " drifted from " + expected,
                    Math.abs(actual - expected) <= 2f);
                final float expectedTop = naturalBounds.top
                    + (stretched.rowHeight - natural.rowHeight) * 0.5f;
                assertTrue("scale " + scale[0] + "x" + scale[1] + " cell " + col
                        + " vertical centre " + stretchedBounds.top + " drifted from "
                        + expectedTop,
                    Math.abs(stretchedBounds.top - expectedTop) <= 2f);
            }
        }
    }

    @Test
    public void wideEmojiAndCombiningClustersDoNotShiftFollowingCells() {
        assertTextAt("漢A ", 4, 2);
        assertTextAt("漢漢A ", 6, 4);
        assertTextAt("😀A ", 4, 2);
        assertTextAt("e\u0301A  ", 4, 1);
    }

    @Test
    public void stretchedPreviewFitsNaturalFontIntoCardCells() {
        final Typeface typeface = Typeface.MONOSPACE;
        final int preferred = 40;
        final int columns = 40;
        final int rows = 20;
        final int targetWidth = 400;
        final int targetHeight = 300;
        final int fitted = TerminalPreviewRenderer.fitTextSizeForStretchedPreview(
            preferred, columns, rows, targetWidth, targetHeight, typeface);
        assertTrue("preview font grew from " + preferred + " to " + fitted,
            fitted <= preferred);
        assertTrue("preview font vanished: " + fitted, fitted >= 4);
        final TerminalMetrics metrics = TerminalMetrics.fromPx(fitted, typeface);
        assertNotNull(metrics);
        assertTrue("natural width " + columns * metrics.fontWidthPx
                + " exceeds card width " + targetWidth,
            columns * metrics.fontWidthPx <= targetWidth);
        assertTrue("natural height " + rows * metrics.lineSpacingPx
                + " exceeds card height " + targetHeight,
            rows * metrics.lineSpacingPx <= targetHeight);
        assertEquals(preferred, TerminalPreviewRenderer.fitTextSizeForStretchedPreview(
            preferred, columns, rows, targetWidth * 10, targetHeight * 10, typeface));
    }

    @Test
    public void italicTextKeepsPreviewCellPitch() {
        // The preview's fitted font can land on a ppem where synthetic italic advances less than
        // the neutral monospace cell (16 px is such a size on the test font). Letter spacing must
        // use the styled advance, otherwise every italic glyph drifts left and the line visibly
        // shrinks before the last cell.
        final int textSize = 16;
        final int columns = 39;
        assertItalicLastCellAligned(textSize, repeat('M', columns), columns);
        assertItalicLastCellAligned(textSize, repeat('Ж', columns), columns);
    }

    private static void assertItalicLastCellAligned(int textSize, String text, int columns) {
        final Raster upright = renderAt(textSize, text, columns, 1f, 2f, true);
        final Raster italic = renderAt(textSize, "\033[3m" + text, columns, 1f, 2f, true);
        final Rect uprightLast = inkBounds(upright, columns - 1, 0);
        final Rect italicLast = inkBounds(italic, columns - 1, 0);
        assertNotNull("upright preview lost its last cell", uprightLast);
        assertNotNull("italic preview lost its last cell", italicLast);
        final float uprightCentre = (uprightLast.left + uprightLast.right) * 0.5f;
        final float italicCentre = (italicLast.left + italicLast.right) * 0.5f;
        assertTrue("italic last cell centre " + italicCentre + " drifted from "
                + uprightCentre, Math.abs(italicCentre - uprightCentre) <= 2f);
    }

    private static String repeat(char value, int count) {
        final StringBuilder text = new StringBuilder(count);
        for (int i = 0; i < count; i++) text.append(value);
        return text.toString();
    }

    @Test
    public void underlinedBlanksStayContinuousAcrossVisualCells() {
        final Raster raster = render("\033[4m    ", 4, 1.6f, 2f, true);
        for (int column = 1; column < 4; column++) {
            final int boundary = raster.cellLeft(column);
            assertTrue("underline breaks at column " + column,
                hasContinuousInk(raster, boundary));
        }
    }

    @Test
    public void struckBlanksStayContinuousAcrossVisualCells() {
        final Raster raster = render("\033[9m    ", 4, 1.6f, 2f, true);
        for (int column = 1; column < 4; column++) {
            final int boundary = raster.cellLeft(column);
            assertTrue("strike-through breaks at column " + column,
                hasContinuousInk(raster, boundary));
        }
    }

    private static void assertTextAt(String text, int columns, int expectedColumn) {
        final Raster raster = render(text, columns, 2f, 2f, true);
        assertTrue("text missing at column " + expectedColumn + ": "
                + inkCells(raster, columns),
            inkInCell(raster, expectedColumn, 0));
        if (expectedColumn + 1 < columns) {
            assertFalse("text drifted into cell " + (expectedColumn + 1) + ": "
                    + inkCells(raster, columns),
                inkInCell(raster, expectedColumn + 1, 0));
        }
    }

    private static Raster render(String text, int columns, float scaleX, float scaleY,
                                 boolean visualGrid) {
        return renderAt(TEXT_SIZE, text, columns, scaleX, scaleY, visualGrid);
    }

    private static Raster renderAt(int textSize, String text, int columns, float scaleX,
                                   float scaleY, boolean visualGrid) {
        final TerminalRenderer renderer = new TerminalRenderer(textSize, Typeface.MONOSPACE);
        final Paint metrics = new Paint();
        metrics.setTypeface(Typeface.MONOSPACE);
        metrics.setTextSize(textSize);
        final int topInset = (int) Math.ceil(metrics.getFontSpacing())
            + (int) Math.ceil(metrics.ascent());
        final int lineSpacing = renderer.getFontLineSpacing();
        final float fontWidth = renderer.getFontWidth();
        final int naturalWidth = Math.round(columns * fontWidth);
        final int width = Math.round(naturalWidth * scaleX);
        final int height = Math.round(lineSpacing * scaleY);

        final TerminalEmulator emulator = new TerminalEmulator(new Sink(), columns, 1,
            Math.max(1, Math.round(fontWidth)), lineSpacing, 2000, null);
        emulator.setCursorBlinkingEnabled(false);
        emulator.setCursorBlinkState(false);
        final byte[] hideCursor = "\033[?25l".getBytes(StandardCharsets.UTF_8);
        emulator.append(hideCursor, hideCursor.length);
        final byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        emulator.append(bytes, bytes.length);

        final Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        bitmap.eraseColor(Color.BLACK);
        final Canvas canvas = new Canvas(bitmap);
        if (visualGrid) {
            renderer.render(emulator, canvas, 0, -1, -1, -1, -1,
                0f, -topInset, naturalWidth, null, true, false, scaleX, scaleY, true);
        } else {
            renderer.render(emulator, canvas, 0, -1, -1, -1, -1,
                0f, -topInset, naturalWidth, null, true);
        }
        return new Raster(bitmap, fontWidth * scaleX, Math.round(lineSpacing * scaleY));
    }

    private static Rect inkBounds(Raster raster, int column, int row) {
        final int left = raster.cellLeft(column);
        final int right = raster.cellRight(column);
        final int top = row * raster.rowHeight;
        final int bottom = top + raster.rowHeight;
        int minX = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE;
        int minY = Integer.MAX_VALUE;
        int maxY = Integer.MIN_VALUE;
        for (int y = Math.max(0, top); y < Math.min(raster.bitmap.getHeight(), bottom); y++) {
            for (int x = Math.max(0, left); x < Math.min(raster.bitmap.getWidth(), right); x++) {
                if (raster.bitmap.getPixel(x, y) != Color.BLACK) {
                    if (x < minX) minX = x;
                    if (x > maxX) maxX = x;
                    if (y < minY) minY = y;
                    if (y > maxY) maxY = y;
                }
            }
        }
        return maxX < minX ? null : new Rect(minX, minY, maxX + 1, maxY + 1);
    }

    private static boolean inkInCell(Raster raster, int column, int row) {
        return inkBounds(raster, column, row) != null;
    }

    private static String inkCells(Raster raster, int columns) {
        final StringBuilder result = new StringBuilder("ink cells:");
        for (int column = 0; column < columns; column++) {
            if (inkInCell(raster, column, 0)) result.append(' ').append(column);
        }
        return result.toString();
    }

    private static boolean hasContinuousInk(Raster raster, int boundary) {
        if (boundary <= 0 || boundary >= raster.bitmap.getWidth()) return false;
        for (int y = 0; y < raster.bitmap.getHeight(); y++) {
            if (raster.bitmap.getPixel(boundary - 1, y) != Color.BLACK
                    && raster.bitmap.getPixel(boundary, y) != Color.BLACK) {
                return true;
            }
        }
        return false;
    }

    private static final class Raster {
        final Bitmap bitmap;
        final float cellWidth;
        final int rowHeight;

        Raster(Bitmap bitmap, float cellWidth, int rowHeight) {
            this.bitmap = bitmap;
            this.cellWidth = cellWidth;
            this.rowHeight = rowHeight;
        }

        int cellLeft(int column) {
            return Math.round(column * cellWidth);
        }

        int cellRight(int column) {
            return Math.round((column + 1) * cellWidth);
        }
    }

    private static final class Sink extends TerminalOutput {
        @Override public void onBell() {}
        @Override public void onColorsChanged() {}
        @Override public void onCopyTextToClipboard(String str) {}
        @Override public void onNotification(TerminalNotification notification) {}
        @Override public void onPasteTextFromClipboard() {}
        @Override public void titleChanged(String oldTitle, String newTitle) {}
        @Override public void write(byte[] data, int offset, int count) {}
    }
}
