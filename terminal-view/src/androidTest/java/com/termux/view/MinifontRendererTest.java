package com.termux.view;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;

import androidx.test.ext.junit.runners.AndroidJUnit4;

import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalNotification;
import com.termux.terminal.TerminalOutput;
import com.termux.view.graphics.MinifontGeometry;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.nio.charset.StandardCharsets;

/**
 * End-to-end checks that local-graphic code points go through the minifont path instead of the
 * fallback font. The unit and mask tests cannot catch a renderer integration mistake such as a
 * background run or the shaped-run scale being applied on top of the integer masks. Braille is
 * included, but unlike the cell-filling decorations it must keep its natural text-sized box.
 */
@RunWith(AndroidJUnit4.class)
public final class MinifontRendererTest {

    private static final int TEXT_SIZE = 40;

    @Test
    public void fullBlockRowHasNoBackgroundSeam() {
        final Raster raster = render("████", 4);
        for (int col = 0; col < 4; col++) {
            assertTrue("cell " + col + " is empty", inkInCell(raster, col, 0));
        }
        for (int col = 1; col < 4; col++) {
            final int left = raster.cellLeft(col);
            final int right = raster.cellRight(col);
            for (int y = 0; y < raster.lineSpacing; y++) {
                assertEquals("seam at cell " + col + " y=" + y,
                    raster.bitmap.getPixel(left - 1, y), raster.bitmap.getPixel(left, y));
            }
            assertTrue("cell " + col + " right edge is ink",
                isInk(raster.bitmap.getPixel(right - 1, raster.lineSpacing / 2)));
        }
    }

    @Test
    public void mixedFullBlockAndShadeKeepsEachGlyph() {
        final Raster raster = render("█░", 2);
        final int fullY = raster.lineSpacing / 2;
        final int full = raster.bitmap.getPixel(
            (raster.cellLeft(0) + raster.cellRight(0)) / 2, fullY);
        final int shade = raster.bitmap.getPixel(
            (raster.cellLeft(1) + raster.cellRight(1)) / 2, fullY);
        assertEquals("full block was not solid", Color.WHITE, full);
        assertTrue("shade cell is empty", Color.red(shade) > 0);
        assertTrue("shade cell became a full block", Color.red(shade) < 255);
    }

    @Test
    public void halfBlocksKeepTheirOrientation() {
        final Raster raster = render("▄▀", 2);
        assertFalse("lower block painted the upper half",
            isInk(raster.bitmap.getPixel(raster.cellLeft(0) + 1, 1)));
        assertTrue("lower block did not paint the lower half",
            isInk(raster.bitmap.getPixel(raster.cellLeft(0) + 1, raster.lineSpacing - 2)));
        assertTrue("upper block did not paint the upper half",
            isInk(raster.bitmap.getPixel(raster.cellLeft(1) + 1, 1)));
        assertFalse("upper block painted the lower half",
            isInk(raster.bitmap.getPixel(raster.cellLeft(1) + 1, raster.lineSpacing - 2)));
    }

    @Test
    public void rowCacheReplaysMinifontPicture() {
        final Raster first = render("████▀▄──┼┼", 10, true);
        first.emulator.clearRowDirty(0);
        final Raster second = renderAgain(first, true);
        for (int y = 0; y < first.lineSpacing; y++) {
            for (int x = 0; x < first.bitmap.getWidth(); x++) {
                assertEquals("cached picture differs at x=" + x + " y=" + y,
                    first.bitmap.getPixel(x, y), second.bitmap.getPixel(x, y));
            }
        }
    }

    @Test
    public void fullBlockRowsStaySolidAcrossTextSizes() {
        for (int textSize = 8; textSize <= 32; textSize++) {
            final Raster raster = render("████████", 8, textSize);
            for (int y = 0; y < raster.lineSpacing; y++) {
                for (int x = 0; x < raster.bitmap.getWidth(); x++) {
                    assertEquals("text size " + textSize + " pixel " + x + "," + y,
                        Color.WHITE, raster.bitmap.getPixel(x, y));
                }
            }
            raster.bitmap.recycle();
        }
    }

    @Test
    public void horizontalBoxLineConnectsAcrossCells() {
        final Raster raster = render("────", 4);
        final int y = raster.lineSpacing / 2;
        for (int col = 0; col < 4; col++) {
            assertTrue("cell " + col + " has no horizontal stroke",
                isInk(raster.bitmap.getPixel(raster.cellLeft(col) + 1, y)));
        }
        for (int col = 1; col < 4; col++) {
            assertTrue("horizontal stroke breaks at cell " + col,
                isInk(raster.bitmap.getPixel(raster.cellLeft(col) - 1, y))
                    && isInk(raster.bitmap.getPixel(raster.cellLeft(col), y)));
        }
    }

    @Test
    public void transparentMinifontRunKeepsBackgroundAlpha() {
        final Raster raster = renderTransparent("█ ", 2, 50);
        final int background = raster.bitmap.getPixel(
            raster.cellLeft(1) + 1, raster.lineSpacing / 2);
        assertEquals("translucent background lost its alpha", 128, Color.alpha(background));
        final int block = raster.bitmap.getPixel(raster.cellLeft(0) + 1, raster.lineSpacing / 2);
        assertEquals("block changed the destination alpha", 128, Color.alpha(block));
        assertTrue("block lost its ink", Color.red(block) > 0);
    }

    @Test
    public void translucentShadeRunKeepsBackgroundAlpha() {
        final Raster raster = renderTransparent("░░", 2, 50);
        for (int col = 0; col < 2; col++) {
            final int pixel = raster.bitmap.getPixel(
                (raster.cellLeft(col) + raster.cellRight(col)) / 2,
                raster.lineSpacing / 2);
            assertEquals("shade cell " + col + " changed the destination alpha",
                128, Color.alpha(pixel));
            assertTrue("shade cell " + col + " lost its ink", Color.red(pixel) > 0);
        }
    }

    @Test
    public void underlinedMinifontRunDrawsDecoration() {
        final Raster raster = render("\033[4m─", 1);
        assertTrue("underline is missing", inkInBand(raster, 0, 0.72f, 0.98f));
    }

    @Test
    public void struckMinifontRunDrawsDecoration() {
        final Raster raster = render("\033[9m─", 1);
        assertTrue("strike-through is missing", inkInBand(raster, 0, 0.18f, 0.46f));
    }

    @Test
    public void stretchedVisualGridKeepsMinifontCellsInVisualSpace() {
        for (boolean rowCache : new boolean[]{false, true}) {
            final Raster raster = renderStretched("█ █", 3, 2f, 2f, rowCache);
            for (int col : new int[]{0, 2}) {
                final int x = (raster.cellLeft(col) + raster.cellRight(col)) / 2;
                final int y = raster.lineSpacing / 2;
                assertEquals("rowCache=" + rowCache + " block cell " + col,
                    Color.WHITE, raster.bitmap.getPixel(x, y));
            }
            final int middleX = (raster.cellLeft(1) + raster.cellRight(1)) / 2;
            assertEquals("rowCache=" + rowCache + " middle cell should be background",
                Color.BLACK, raster.bitmap.getPixel(middleX, raster.lineSpacing / 2));
        }
    }

    @Test
    public void stretchedVisualGridBatchesFullBlockRow() {
        for (boolean rowCache : new boolean[]{false, true}) {
            final Raster raster = renderStretched("████", 4, 2f, 2f, rowCache);
            for (int col = 0; col < 4; col++) {
                final int x = (raster.cellLeft(col) + raster.cellRight(col)) / 2;
                assertEquals("rowCache=" + rowCache + " block cell " + col,
                    Color.WHITE, raster.bitmap.getPixel(x, raster.lineSpacing / 2));
            }
        }
    }

    @Test
    public void stretchedVisualGridKeepsMixedFullBlockAndShade() {
        for (boolean rowCache : new boolean[]{false, true}) {
            final Raster raster = renderStretched("█░█", 3, 2f, 2f, rowCache);
            final int y = raster.lineSpacing / 2;
            for (int col : new int[]{0, 2}) {
                final int x = (raster.cellLeft(col) + raster.cellRight(col)) / 2;
                assertEquals("rowCache=" + rowCache + " full block cell " + col,
                    Color.WHITE, raster.bitmap.getPixel(x, y));
            }
            final int shadeX = (raster.cellLeft(1) + raster.cellRight(1)) / 2;
            final int shade = raster.bitmap.getPixel(shadeX, y);
            assertTrue("rowCache=" + rowCache + " shade cell is empty",
                Color.red(shade) > 0);
            assertTrue("rowCache=" + rowCache + " shade cell became a full block",
                Color.red(shade) < 255);
        }
    }

    @Test
    public void naturalGridCentresBrailleWithoutTouchingTheTopEdge() {
        final Raster raster = render("⣿", 1);
        final int cellWidth = raster.cellRight(0) - raster.cellLeft(0);
        final int naturalFontWidthPx = Math.round(raster.fontWidth);
        final int boxWidth = MinifontGeometry.brailleBoxWidth(naturalFontWidthPx, cellWidth);
        final int boxHeight = MinifontGeometry.brailleBoxHeight(naturalFontWidthPx,
            raster.lineSpacing);
        final int boxLeft = (cellWidth - boxWidth) / 2;
        final int boxTop = (raster.lineSpacing - boxHeight) / 2;
        assertTrue("natural Braille box needs a top margin", boxTop > 0);

        for (int y = 0; y < boxTop; y++) {
            for (int x = 0; x < cellWidth; x++) {
                assertEquals("ink in the natural top margin at " + x + "," + y,
                    Color.BLACK, raster.bitmap.getPixel(x, y));
            }
        }
        for (int y = boxTop + boxHeight; y < raster.lineSpacing; y++) {
            for (int x = 0; x < cellWidth; x++) {
                assertEquals("ink in the natural bottom margin at " + x + "," + y,
                    Color.BLACK, raster.bitmap.getPixel(x, y));
            }
        }
        for (int y = boxTop; y < boxTop + boxHeight; y++) {
            for (int x = 0; x < boxLeft; x++) {
                assertEquals("ink in the natural left margin at " + x + "," + y,
                    Color.BLACK, raster.bitmap.getPixel(x, y));
            }
            for (int x = boxLeft + boxWidth; x < cellWidth; x++) {
                assertEquals("ink in the natural right margin at " + x + "," + y,
                    Color.BLACK, raster.bitmap.getPixel(x, y));
            }
        }
    }

    @Test
    public void stretchedVisualGridKeepsBrailleAtNaturalSize() {
        final int[] dotColumns = {0, 0, 0, 1, 1, 1, 0, 1};
        final int[] dotRows = {0, 1, 2, 0, 1, 2, 3, 3};
        final Raster natural = render("⣿", 1);
        final int naturalFontWidthPx = Math.round(natural.fontWidth);
        for (boolean rowCache : new boolean[]{false, true}) {
            final Raster raster = renderStretched("⣿⣿", 2, 2f, 2f, rowCache);
            final int cellWidth = raster.cellRight(0) - raster.cellLeft(0);
            final int boxWidth = MinifontGeometry.brailleBoxWidth(naturalFontWidthPx, cellWidth);
            final int boxHeight = MinifontGeometry.brailleBoxHeight(naturalFontWidthPx,
                raster.lineSpacing);
            final int boxLeft = (cellWidth - boxWidth) / 2;
            final int boxTop = (raster.lineSpacing - boxHeight) / 2;
            assertTrue("rowCache=" + rowCache + " needs a top margin", boxTop > 0);

            for (int col = 0; col < 2; col++) {
                final int left = raster.cellLeft(col);
                for (int y = 0; y < boxTop; y++) {
                    for (int x = left; x < left + cellWidth; x++) {
                        assertEquals("rowCache=" + rowCache + " cell " + col
                                + " ink in the stretched top margin at " + x + "," + y,
                            Color.BLACK, raster.bitmap.getPixel(x, y));
                    }
                }
                for (int dot = 0; dot < 8; dot++) {
                    final int x = left + boxLeft + Math.round(
                        boxWidth * (dotColumns[dot] == 0 ? 0.25f : 0.75f));
                    final int y = boxTop + Math.round(
                        boxHeight * (2 * dotRows[dot] + 1) / 8f);
                    assertTrue("rowCache=" + rowCache + " cell " + col + " dot " + (dot + 1),
                        isInk(raster.bitmap.getPixel(x, y)));
                }
            }
        }
    }

    @Test
    public void stretchedVisualGridDrawsDecorationAcrossSpan() {
        for (boolean rowCache : new boolean[]{false, true}) {
            final Raster raster = renderStretched("\033[4m──\033[0m", 2, 2f, 2f, rowCache);
            for (int col = 0; col < 2; col++) {
                assertTrue("rowCache=" + rowCache + " underline missing in cell " + col,
                    inkInBand(raster, col, 0.72f, 0.99f));
            }
        }
    }

    @Test
    public void minifontClusterContinuationKeepsFollowingCellsAligned() {
        final Raster raster = render("▀\u0301█", 3);
        assertTrue("first cell lost the upper half block", inkInCell(raster, 0, 0));
        assertTrue("full block did not stay in cell 1", inkInCell(raster, 1, 0));
        assertFalse("full block shifted into cell 2", inkInCell(raster, 2, 0));
    }

    private static Raster render(String text, int columns) {
        return render(text, columns, TEXT_SIZE, false, 0, false);
    }

    private static Raster render(String text, int columns, boolean rowCache) {
        return render(text, columns, TEXT_SIZE, rowCache, 0, false);
    }

    private static Raster render(String text, int columns, int textSize) {
        return render(text, columns, textSize, false, 0, false);
    }

    private static Raster renderTransparent(String text, int columns, int transparencyPercent) {
        return render(text, columns, TEXT_SIZE, false, transparencyPercent, true);
    }

    private static Raster render(String text, int columns, int textSize, boolean rowCache,
                                 int transparencyPercent, boolean transparentBitmap) {
        final TerminalRenderer renderer = new TerminalRenderer(textSize, Typeface.MONOSPACE);
        renderer.setBackgroundTransparencyPercent(transparencyPercent);
        final Paint metrics = new Paint();
        metrics.setTypeface(Typeface.MONOSPACE);
        metrics.setTextSize(textSize);
        final int topInset = (int) Math.ceil(metrics.getFontSpacing())
            + (int) Math.ceil(metrics.ascent());
        final int lineSpacing = renderer.getFontLineSpacing();
        final float fontWidth = renderer.getFontWidth();
        final int width = Math.round(columns * fontWidth);

        final TerminalEmulator emulator = new TerminalEmulator(new Sink(), columns, 1,
            Math.max(1, Math.round(fontWidth)), lineSpacing, 2000, null);
        emulator.setCursorBlinkingEnabled(false);
        emulator.setCursorBlinkState(false);
        final byte[] hideCursor = "\033[?25l".getBytes(StandardCharsets.UTF_8);
        emulator.append(hideCursor, hideCursor.length);
        final byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        emulator.append(bytes, bytes.length);

        final Bitmap bitmap = Bitmap.createBitmap(width, lineSpacing, Bitmap.Config.ARGB_8888);
        bitmap.eraseColor(transparentBitmap ? Color.TRANSPARENT : Color.BLACK);
        final Canvas canvas = new Canvas(bitmap);
        renderer.render(emulator, canvas, 0, -1, -1, -1, -1,
            0f, -topInset, width, null, true, rowCache);
        return new Raster(bitmap, renderer, emulator, fontWidth, lineSpacing, topInset);
    }

    private static Raster renderStretched(String text, int columns, float scaleX, float scaleY,
                                          boolean rowCache) {
        final TerminalRenderer renderer = new TerminalRenderer(TEXT_SIZE, Typeface.MONOSPACE);
        final Paint metrics = new Paint();
        metrics.setTypeface(Typeface.MONOSPACE);
        metrics.setTextSize(TEXT_SIZE);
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
        renderer.render(emulator, canvas, 0, -1, -1, -1, -1,
            0f, -topInset, naturalWidth, null, true, rowCache,
            scaleX, scaleY, true);
        return new Raster(bitmap, renderer, emulator,
            fontWidth * scaleX, Math.round(lineSpacing * scaleY), topInset);
    }

    private static Raster renderAgain(Raster first, boolean rowCache) {
        final Bitmap bitmap = Bitmap.createBitmap(first.bitmap.getWidth(),
            first.bitmap.getHeight(), Bitmap.Config.ARGB_8888);
        bitmap.eraseColor(Color.BLACK);
        final Canvas canvas = new Canvas(bitmap);
        first.renderer.render(first.emulator, canvas, 0, -1, -1, -1, -1,
            0f, -first.topInset, bitmap.getWidth(), null, true, rowCache);
        return new Raster(bitmap, first.renderer, first.emulator, first.fontWidth,
            first.lineSpacing, first.topInset);
    }

    private static boolean inkInCell(Raster raster, int col, int row) {
        final int left = raster.cellLeft(col);
        final int right = raster.cellRight(col);
        final int top = row * raster.lineSpacing;
        final int bottom = top + raster.lineSpacing;
        for (int y = top; y < bottom; y++) {
            for (int x = left; x < right; x++) {
                if (isInk(raster.bitmap.getPixel(x, y))) return true;
            }
        }
        return false;
    }

    private static boolean inkInBand(Raster raster, int col, float from, float to) {
        final int left = raster.cellLeft(col);
        final int right = raster.cellRight(col);
        final int top = Math.max(0, (int) (raster.lineSpacing * from));
        final int bottom = Math.min(raster.lineSpacing, (int) Math.ceil(raster.lineSpacing * to));
        for (int y = top; y < bottom; y++) {
            for (int x = left; x < right; x++) {
                if (isInk(raster.bitmap.getPixel(x, y))) return true;
            }
        }
        return false;
    }

    private static boolean isInk(int color) {
        return color != Color.BLACK;
    }

    private static final class Raster {
        final Bitmap bitmap;
        final TerminalRenderer renderer;
        final TerminalEmulator emulator;
        final float fontWidth;
        final int lineSpacing;
        final int topInset;

        Raster(Bitmap bitmap, TerminalRenderer renderer, TerminalEmulator emulator,
               float fontWidth, int lineSpacing, int topInset) {
            this.bitmap = bitmap;
            this.renderer = renderer;
            this.emulator = emulator;
            this.fontWidth = fontWidth;
            this.lineSpacing = lineSpacing;
            this.topInset = topInset;
        }

        int cellLeft(int col) {
            return Math.round(col * fontWidth);
        }

        int cellRight(int col) {
            return Math.round((col + 1) * fontWidth);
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
