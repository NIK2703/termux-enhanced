package com.termux.view;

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
 * P2b gate: a printable-ASCII run drawn with {@link Canvas#drawText} must produce the same
 * pixels as the historical {@link Canvas#drawTextRun} path, including SGR styles, colours and
 * both the natural and stretched-grid renderers.
 *
 * <p>The stretched-grid italic/fake-bold case is checked by ink bounds instead of exact pixels:
 * the visual pass measures the styled advance with the same API it draws with, and
 * {@code measureText()} and {@code getRunAdvance()} legitimately differ for a synthetic
 * italic/bold run. Each path is fitted to the cells with its own advance, so a subpixel
 * difference between the two rasters is correct; both must still occupy the same cells.</p>
 */
@RunWith(AndroidJUnit4.class)
public final class AsciiDrawTextParityTest {

    private static final int TEXT_SIZE = 40;

    @Test
    public void asciiDrawTextMatchesDrawTextRun() {
        assertSamePixels("Hello, world!", 20, false, 1f);
        assertSamePixels("Hello, world!", 20, true, 1.5f);
        assertSamePixels("office fi fl ffi", 20, false, 1f);
        assertSamePixels("\033[1mBold\033[0m \033[3mitalic\033[0m \033[4munder\033[0m", 30,
            false, 1f);
        assertSamePixels("\033[31mred\033[32mgreen\033[34mblue\033[0m", 20, false, 1f);
        assertSamePixels("\033[41;37mbackground\033[0m", 16, true, 1.5f);
    }

    @Test
    public void styledVisualGridKeepsBothDrawPathsInTheirCells() {
        final Bitmap run = render("\033[1;3;4;9mStyled\033[0m", 10, true, 1.25f, false);
        final Bitmap draw = render("\033[1;3;4;9mStyled\033[0m", 10, true, 1.25f, true);
        final Rect runBounds = inkBounds(run);
        final Rect drawBounds = inkBounds(draw);
        assertNotNull("drawTextRun styled run has no ink", runBounds);
        assertNotNull("drawText styled run has no ink", drawBounds);
        assertTrue("styled runs moved by more than one pixel: run=" + runBounds
                + " draw=" + drawBounds,
            Math.abs(runBounds.left - drawBounds.left) <= 1
                && Math.abs(runBounds.top - drawBounds.top) <= 1
                && Math.abs(runBounds.right - drawBounds.right) <= 1
                && Math.abs(runBounds.bottom - drawBounds.bottom) <= 1);
        run.recycle();
        draw.recycle();
    }

    private static void assertSamePixels(String text, int columns, boolean visualGrid,
                                         float scale) {
        final Bitmap run = render(text, columns, visualGrid, scale, false);
        final Bitmap draw = render(text, columns, visualGrid, scale, true);
        assertTrue("P2b drawText changed pixels for " + printable(text), run.sameAs(draw));
    }

    /** Keep raw SGR escape bytes out of the JUnit XML report. */
    private static String printable(String text) {
        return text.replace("\u001b", "\\e");
    }

    private static Rect inkBounds(Bitmap bitmap) {
        final int width = bitmap.getWidth();
        final int height = bitmap.getHeight();
        // One JNI copy instead of a getPixel() call per pixel. The bitmap is small, but this is
        // the whole cost of the helper and the loop below is then plain array access.
        final int[] pixels = new int[width * height];
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height);
        int minX = width;
        int maxX = -1;
        int minY = height;
        int maxY = -1;
        for (int y = 0, offset = 0; y < height; y++, offset += width) {
            int first = -1;
            int last = -1;
            for (int x = 0; x < width; x++) {
                if (pixels[offset + x] != Color.BLACK) {
                    if (first < 0) first = x;
                    last = x;
                }
            }
            if (first >= 0) {
                if (y < minY) minY = y;
                maxY = y;
                if (first < minX) minX = first;
                if (last > maxX) maxX = last;
            }
        }
        return maxX < 0 ? null : new Rect(minX, minY, maxX + 1, maxY + 1);
    }

    private static Bitmap render(String text, int columns, boolean visualGrid, float scale,
                                 boolean asciiDrawText) {
        final TerminalRenderer renderer = new TerminalRenderer(TEXT_SIZE, Typeface.MONOSPACE);
        renderer.setAsciiDrawTextForTest(asciiDrawText);
        final Paint metrics = new Paint();
        metrics.setTypeface(Typeface.MONOSPACE);
        metrics.setTextSize(TEXT_SIZE);
        final int topInset = (int) Math.ceil(metrics.getFontSpacing())
            + (int) Math.ceil(metrics.ascent());
        final int lineSpacing = renderer.getFontLineSpacing();
        final float fontWidth = renderer.getFontWidth();
        final int naturalWidth = Math.round(columns * fontWidth);
        final int width = Math.round(naturalWidth * scale);
        final int height = Math.round(lineSpacing * scale);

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
                0f, -topInset, naturalWidth, null, true, false, scale, scale, true);
        } else {
            renderer.render(emulator, canvas, 0, -1, -1, -1, -1,
                0f, -topInset, naturalWidth, null, true, false);
        }
        return bitmap;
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
