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
 * P1 parity gate: a stable row's text picture must produce the same pixels as the direct text
 * pass. Frame 1 draws directly, frame 2 records and replays the picture, and frame 3 replays the
 * cached display list. Both post-record frames are compared with the direct frame.
 */
@RunWith(AndroidJUnit4.class)
public final class TextPictureParityTest {

    private static final int TEXT_SIZE = 40;

    @Test
    public void textPictureMatchesDirectDrawing() {
        assertStablePixels("Hello, world!\r\nsecond line", 32, 2, 1f, true, false);
        assertStablePixels("Hello, world!\r\nsecond line", 32, 2, 1.25f, true, false);
        assertStablePixels(
            "\033[1mBold\033[0m \033[3mitalic\033[0m \033[4munder\033[0m\r\n"
                + "\033[31mred\033[32mgreen\033[34mblue\033[0m",
            40, 2, 1.25f, true, false);
        assertStablePixels("█▀│\r\nminifont + text", 32, 2, 1.25f, true, false);
        assertStablePixels("漢字 😀\r\nfallback", 32, 2, 1f, false, false);
        assertStablePixels("Explicit grid text\r\nsecond line", 32, 2, 1.25f, true, true);
    }

    private static void assertStablePixels(String text, int columns, int rows, float scale,
                                           boolean expectPicture, boolean explicitGrid) {
        final Paint metrics = new Paint();
        metrics.setTypeface(Typeface.MONOSPACE);
        metrics.setTextSize(TEXT_SIZE);
        final float cellWidth = metrics.measureText("X");
        final float lineSpacingPx = metrics.getFontSpacing();
        final float ascent = metrics.ascent();
        final TerminalRenderer renderer = explicitGrid
            ? new TerminalRenderer(TEXT_SIZE, Typeface.MONOSPACE, cellWidth, lineSpacingPx, ascent)
            : new TerminalRenderer(TEXT_SIZE, Typeface.MONOSPACE);
        // The picture cache is opt-in in production; force it on for the parity gate.
        renderer.setTextPictureCacheForTest(true);
        final int topInset = (int) Math.ceil(metrics.getFontSpacing())
            + (int) Math.ceil(metrics.ascent());
        final int lineSpacing = renderer.getFontLineSpacing();
        final float fontWidth = renderer.getFontWidth();
        final int naturalWidth = Math.round(columns * fontWidth);
        final int width = Math.round(naturalWidth * scale);
        final int height = Math.round(lineSpacing * rows * scale);

        final TerminalEmulator emulator = new TerminalEmulator(new Sink(), columns, rows,
            Math.max(1, Math.round(fontWidth)), lineSpacing, 2000, null);
        emulator.setCursorBlinkingEnabled(false);
        emulator.setCursorBlinkState(false);
        final byte[] hideCursor = "\033[?25l".getBytes(StandardCharsets.UTF_8);
        emulator.append(hideCursor, hideCursor.length);
        final byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        emulator.append(bytes, bytes.length);

        final Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        final Canvas canvas = new Canvas(bitmap);

        drawFrame(renderer, emulator, bitmap, canvas, topInset, naturalWidth, scale);
        final Bitmap direct = bitmap.copy(Bitmap.Config.ARGB_8888, false);

        drawFrame(renderer, emulator, bitmap, canvas, topInset, naturalWidth, scale);
        assertTrue("P1 text picture record changed pixels for " + text,
            direct.sameAs(bitmap));
        if (expectPicture) {
            assertTrue("P1 text picture was never recorded for " + text,
                renderer.getTextPictureRecordsForTest() > 0);
        }

        drawFrame(renderer, emulator, bitmap, canvas, topInset, naturalWidth, scale);
        assertTrue("P1 text picture replay changed pixels for " + text,
            direct.sameAs(bitmap));
        if (expectPicture) {
            assertTrue("P1 text picture never replayed for " + text,
                renderer.getTextPictureHitsForTest() > 0);
        }
    }

    private static void drawFrame(TerminalRenderer renderer, TerminalEmulator emulator,
                                  Bitmap bitmap, Canvas canvas, int topInset, int naturalWidth,
                                  float scale) {
        bitmap.eraseColor(Color.BLACK);
        renderer.render(emulator, canvas, 0, -1, -1, -1, -1,
            0f, -topInset, naturalWidth, null, true, false, scale, scale, true);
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
