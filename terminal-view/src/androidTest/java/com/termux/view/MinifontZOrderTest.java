package com.termux.view;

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

import org.junit.Test;
import org.junit.runner.RunWith;

import java.nio.charset.StandardCharsets;

/**
 * M1 z-order gate: full-frame minifont batching moves every minifont draw after every vector
 * text draw. That is pixel-identical only if text from a later row cannot overhang into an
 * earlier row's minifont band. This test renders the same two-row scene with the historical
 * immediate order and with the full-frame batch, then compares the bitmaps.
 */
@RunWith(AndroidJUnit4.class)
public final class MinifontZOrderTest {

    private static final int TEXT_SIZE = 40;

    @Test
    public void fullFrameBatchMatchesImmediateOrder() {
        assertSamePixels("█\r\nM", 2, 2);
        assertSamePixels("█\r\nÅ", 2, 2);
        assertSamePixels("█\r\n|", 2, 2);
        assertSamePixels("█\r\n😀", 2, 2);
        assertSamePixels("▀\r\n│", 2, 2);
    }

    private static void assertSamePixels(String text, int columns, int rows) {
        final Bitmap immediate = render(text, columns, rows, false);
        final Bitmap batched = render(text, columns, rows, true);
        assertTrue("M1 full-frame batch changed pixels for " + text.replace("\r\n", "\\n"),
            immediate.sameAs(batched));
    }

    private static Bitmap render(String text, int columns, int rows, boolean fullBatch) {
        final TerminalRenderer renderer = new TerminalRenderer(TEXT_SIZE, Typeface.MONOSPACE);
        renderer.setFullFrameMinifontBatchForTest(fullBatch);
        final Paint metrics = new Paint();
        metrics.setTypeface(Typeface.MONOSPACE);
        metrics.setTextSize(TEXT_SIZE);
        final int topInset = (int) Math.ceil(metrics.getFontSpacing())
            + (int) Math.ceil(metrics.ascent());
        final int lineSpacing = renderer.getFontLineSpacing();
        final float fontWidth = renderer.getFontWidth();
        final int width = Math.round(columns * fontWidth);

        final TerminalEmulator emulator = new TerminalEmulator(new Sink(), columns, rows,
            Math.max(1, Math.round(fontWidth)), lineSpacing, 2000, null);
        emulator.setCursorBlinkingEnabled(false);
        emulator.setCursorBlinkState(false);
        final byte[] hideCursor = "\033[?25l".getBytes(StandardCharsets.UTF_8);
        emulator.append(hideCursor, hideCursor.length);
        final byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        emulator.append(bytes, bytes.length);

        final Bitmap bitmap = Bitmap.createBitmap(width, lineSpacing * rows,
            Bitmap.Config.ARGB_8888);
        bitmap.eraseColor(Color.BLACK);
        final Canvas canvas = new Canvas(bitmap);
        renderer.render(emulator, canvas, 0, -1, -1, -1, -1,
            0f, -topInset, width, null, true, false, 1f, 1f, true);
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
