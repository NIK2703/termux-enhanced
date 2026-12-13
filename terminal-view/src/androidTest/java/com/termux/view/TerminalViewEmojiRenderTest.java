package com.termux.view;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.SystemClock;
import android.util.Log;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalNotification;
import com.termux.terminal.TerminalRow;
import com.termux.terminal.TerminalSession;
import com.termux.terminal.TerminalSessionClient;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Emoji cell audit through the real {@link TerminalView} drawing path.
 *
 * <p>The older {@code EmojiCellCoverageTest} builds a {@link TerminalRenderer}
 * and a {@link TerminalEmulator} itself. That exercises the renderer, but not
 * the view geometry, the production 25 px font or the view's own pixel
 * offsets. This test uses an actual {@link TerminalView} attached to a real
 * {@link TerminalSession}. One case appends bytes to the session's real
 * emulator; another prints them through the session's real PTY. Both draw the
 * view into a bitmap and read the native row cell map and the resulting
 * pixels. Keycaps are separated by one space, so a one-cell keycap leaves the
 * second cell empty and cannot be hidden by a neighbour.</p>
 */
@RunWith(AndroidJUnit4.class)
public final class TerminalViewEmojiRenderTest {
    private static final String TAG = "TerminalViewEmoji";

    /** 10 dp at the device's 395 dpi, i.e. the production default. */
    private static final int TEXT_SIZE = 25;
    private static final int VIEW_WIDTH = 900;
    private static final int VIEW_HEIGHT = 360;

    private static final String[] QUALIFIED = {
        "0️⃣", "1️⃣", "2️⃣", "3️⃣", "4️⃣", "5️⃣", "6️⃣", "7️⃣", "8️⃣", "9️⃣",
        "🔟", "#️⃣", "*️⃣",
    };
    private static final String[] DIGIT_KEYCAPS = {
        "0⃣", "1⃣", "2⃣", "3⃣", "4⃣", "5⃣", "6⃣", "7⃣", "8⃣", "9⃣",
    };
    private static final String[] HASH_STAR_KEYCAPS = {"#⃣", "*⃣"};
    private static final String[] UNQUALIFIED = {
        "0⃣", "1⃣", "2⃣", "3⃣", "4⃣", "5⃣", "6⃣", "7⃣", "8⃣", "9⃣",
        "#⃣", "*⃣",
    };
    /** The order seen in the compact table: buttons, digits, 10/1234, then # and *. */
    private static final String[] COMPACT_BUTTONS = {"🆙", "🆒", "🆕", "🆓"};

    private static final class NoOpSessionClient implements TerminalSessionClient {
        @Override public void onTextChanged(@NonNull TerminalSession changedSession) {}
        @Override public void onTitleChanged(@NonNull TerminalSession changedSession) {}
        @Override public void onSessionFinished(@NonNull TerminalSession finishedSession) {}
        @Override public void onCopyTextToClipboard(@NonNull TerminalSession session, String text) {}
        @Override public void onPasteTextFromClipboard(TerminalSession session) {}
        @Override public void onBell(@NonNull TerminalSession session) {}
        @Override public void onNotification(@NonNull TerminalSession session,
                                             @NonNull TerminalNotification notification) {}
        @Override public void onColorsChanged(@NonNull TerminalSession session) {}
        @Override public void onTerminalCursorStateChange(boolean state) {}
        @Override public void setTerminalShellPid(@NonNull TerminalSession session, int pid) {}
        @Override public Integer getTerminalCursorStyle() { return null; }
        @Override public void logError(String tag, String message) {}
        @Override public void logWarn(String tag, String message) {}
        @Override public void logStackTraceWithMessage(String tag, String message, Exception e) {}
    }

    private static final class NoOpViewClient implements TerminalViewClient {
        @Override public float onScale(float scale) { return 1f; }
        @Override public boolean onSingleTapUp(MotionEvent e) { return false; }
        @Override public boolean onDoubleTap(MotionEvent e) { return false; }
        @Override public boolean shouldBackButtonBeMappedToEscape() { return false; }
        @Override public boolean shouldEnforceCharBasedInput() { return false; }
        @Override public boolean shouldUseCtrlSpaceWorkaround() { return false; }
        @Override public boolean isTerminalViewSelected() { return true; }
        @Override public void copyModeChanged(boolean copyMode) {}
        @Override public boolean onKeyDown(int keyCode, KeyEvent e, TerminalSession session) { return false; }
        @Override public boolean onKeyUp(int keyCode, KeyEvent e) { return false; }
        @Override public boolean onLongPress(MotionEvent event) { return false; }
        @Override public boolean readControlKey() { return false; }
        @Override public boolean readAltKey() { return false; }
        @Override public boolean readShiftKey() { return false; }
        @Override public boolean readFnKey() { return false; }
        @Override public boolean onCodePoint(int codePoint, boolean ctrlDown, boolean altDown,
                                             boolean shiftDown, boolean fnDown,
                                             TerminalSession session) { return false; }
        @Override public void onEmulatorSet(@NonNull TerminalView terminalView) {}
        @Override public void logError(String tag, String message) {}
        @Override public void logVerbose(String tag, String message) {}
        @Override public void logStackTraceWithMessage(String tag, String message, Exception e) {}
    }

    private static final class Harness {
        final TerminalSession session;
        final TerminalView view;

        Harness(TerminalSession session, TerminalView view) {
            this.session = session;
            this.view = view;
        }
    }

    private static Harness createHarness(Context context) {
        return createHarness(context, "/system/bin/sleep", new String[]{"sleep", "600"});
    }

    private static Harness createHarness(Context context, String shellPath, String[] shellArgs) {
        final AtomicReference<Harness> result = new AtomicReference<>();
        InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
            TerminalSession session = new TerminalSession(
                shellPath, "/", shellArgs,
                new String[]{"TERM=xterm-256color", "HOME=/", "PATH=/system/bin"},
                2000, new NoOpSessionClient());
            TerminalView view = new TerminalView(context, null);
            view.setTerminalViewClient(new NoOpViewClient());
            view.setTextSize(TEXT_SIZE);
            view.setTypeface(Typeface.MONOSPACE);
            view.measure(
                View.MeasureSpec.makeMeasureSpec(VIEW_WIDTH, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(VIEW_HEIGHT, View.MeasureSpec.EXACTLY));
            view.layout(0, 0, VIEW_WIDTH, VIEW_HEIGHT);
            view.attachSession(session);
            result.set(new Harness(session, view));
        });
        Harness harness = result.get();
        assertNotNull("TerminalView harness was not created", harness);
        return harness;
    }

    @Test
    public void keycapsOccupyTwoCellsInRealTerminalView() {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        Harness harness = createHarness(context);
        try {
            final String qualifiedLine = joinWithSpaces(QUALIFIED);
            final String unqualifiedLine = joinWithSpaces(UNQUALIFIED);
            final String text = "\033[?25l" + qualifiedLine + "\r\n" + unqualifiedLine;

            InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
                byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
                harness.session.getEmulator().append(bytes, bytes.length);
                harness.view.invalidate();
            });
            InstrumentationRegistry.getInstrumentation().waitForIdleSync();

            TerminalEmulator emulator = harness.session.getEmulator();
            assertNotNull("terminal emulator was not initialized", emulator);
            assertEquals("unexpected production text size",
                TEXT_SIZE, harness.view.mRenderer.mTextSizePx);

            final float fontWidth = harness.view.mRenderer.getFontWidth();
            final int lineSpacing = harness.view.mRenderer.getFontLineSpacing();
            final float gridOffsetX = harness.view.getGridOffsetX();
            // The view now exposes the visual grid top directly; the renderer's ascent shift is
            // internal to the render pass, so adding it here would move the audit down one ascent.
            final float cellTopY = harness.view.getGridOffsetY();
            Log.i(TAG, String.format(Locale.US,
                "view=%dx%d columns=%d rows=%d fontWidth=%.3f lineSpacing=%d "
                    + "gridX=%.1f cellTopY=%.1f",
                harness.view.getWidth(), harness.view.getHeight(),
                emulator.mColumns, emulator.mRows, fontWidth, lineSpacing,
                gridOffsetX, cellTopY));

            assertRowCellMap(harness, emulator, 0, QUALIFIED, "qualified");
            assertRowCellMap(harness, emulator, 1, UNQUALIFIED, "unqualified");

            final Bitmap bitmap = Bitmap.createBitmap(
                harness.view.getWidth(), harness.view.getHeight(), Bitmap.Config.ARGB_8888);
            bitmap.eraseColor(Color.BLACK);
            InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
                Canvas canvas = new Canvas(bitmap);
                harness.view.draw(canvas);
            });

            List<String> failures = new ArrayList<>();
            auditPixels(bitmap, fontWidth, lineSpacing, gridOffsetX, cellTopY,
                0, QUALIFIED, "qualified", failures);
            auditPixels(bitmap, fontWidth, lineSpacing, gridOffsetX, cellTopY,
                1, UNQUALIFIED, "unqualified", failures);

            saveDebugBitmap(bitmap, "terminal-view-keycaps.png");
            bitmap.recycle();
            assertTrue(failures.isEmpty() ? "" : String.join("\n", failures), failures.isEmpty());
        } finally {
            InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
                harness.view.attachSession(null);
                harness.session.finishIfRunning();
            });
        }
    }

    @Test
    public void keycapsThroughRealPtyAndTerminalView() {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        final String qualifiedLine = joinWithSpaces(QUALIFIED);
        final String unqualifiedLine = joinWithSpaces(UNQUALIFIED);
        final String script =
            "printf '\\033[?25lKEYCAPS\\n'; "
                + "printf '%s\\n' '" + qualifiedLine + "'; "
                + "printf '%s\\n' '" + unqualifiedLine + "'; "
                + "sleep 60";
        Harness harness = createHarness(context, "/system/bin/sh", new String[]{"sh", "-c", script});
        try {
            waitForRowText(harness.session, 0, "KEYCAPS");
            waitForRowText(harness.session, 1, QUALIFIED[0]);
            waitForRowText(harness.session, 2, UNQUALIFIED[0]);

            TerminalEmulator emulator = harness.session.getEmulator();
            assertNotNull("terminal emulator was not initialized", emulator);
            assertEquals("unexpected production text size",
                TEXT_SIZE, harness.view.mRenderer.mTextSizePx);
            final float fontWidth = harness.view.mRenderer.getFontWidth();
            final int lineSpacing = harness.view.mRenderer.getFontLineSpacing();
            final float gridOffsetX = harness.view.getGridOffsetX();
            final float cellTopY = harness.view.getGridOffsetY();
            Log.i(TAG, String.format(Locale.US,
                "pty view=%dx%d columns=%d rows=%d fontWidth=%.3f lineSpacing=%d "
                    + "gridX=%.1f cellTopY=%.1f",
                harness.view.getWidth(), harness.view.getHeight(), emulator.mColumns,
                emulator.mRows, fontWidth, lineSpacing, gridOffsetX, cellTopY));

            assertRowCellMap(harness, emulator, 1, QUALIFIED, "pty-qualified");
            assertRowCellMap(harness, emulator, 2, UNQUALIFIED, "pty-unqualified");

            final Bitmap bitmap = Bitmap.createBitmap(
                harness.view.getWidth(), harness.view.getHeight(), Bitmap.Config.ARGB_8888);
            bitmap.eraseColor(Color.BLACK);
            InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
                Canvas canvas = new Canvas(bitmap);
                harness.view.draw(canvas);
            });
            List<String> failures = new ArrayList<>();
            auditPixels(bitmap, fontWidth, lineSpacing, gridOffsetX, cellTopY,
                1, QUALIFIED, "pty-qualified", failures);
            auditPixels(bitmap, fontWidth, lineSpacing, gridOffsetX, cellTopY,
                2, UNQUALIFIED, "pty-unqualified", failures);
            saveDebugBitmap(bitmap, "terminal-view-pty-keycaps.png");
            bitmap.recycle();
            assertTrue(failures.isEmpty() ? "" : String.join("\n", failures), failures.isEmpty());
        } finally {
            InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
                harness.view.attachSession(null);
                harness.session.finishIfRunning();
            });
        }
    }

    @Test
    public void ansiSplitKeycapsKeepTheirCells() {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        Harness harness = createHarness(context);
        try {
            StringBuilder text = new StringBuilder("\033[?25l");
            for (String keycap : UNQUALIFIED) {
                // Syntax highlighters may color the base and the combining mark
                // separately. The SGR sequence must not break the grapheme.
                text.append(keycap.charAt(0))
                    .append("\033[38;5;1m")
                    .append(keycap.substring(1))
                    .append("\033[0m ");
            }
            InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
                byte[] bytes = text.toString().getBytes(StandardCharsets.UTF_8);
                harness.session.getEmulator().append(bytes, bytes.length);
            });
            InstrumentationRegistry.getInstrumentation().waitForIdleSync();

            TerminalEmulator emulator = harness.session.getEmulator();
            assertNotNull("terminal emulator was not initialized", emulator);
            assertRowCellMap(harness, emulator, 0, UNQUALIFIED, "ansi-split");
        } finally {
            InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
                harness.view.attachSession(null);
                harness.session.finishIfRunning();
            });
        }
    }

    @Test
    public void compactTableRowKeepsKeycapCells() {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        Harness harness = createHarness(context);
        try {
            final String line = concat(COMPACT_BUTTONS)
                + concat(DIGIT_KEYCAPS)
                + "🔟🔢"
                + concat(HASH_STAR_KEYCAPS);
            InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
                byte[] bytes = ("\033[?25l" + line).getBytes(StandardCharsets.UTF_8);
                harness.session.getEmulator().append(bytes, bytes.length);
            });
            InstrumentationRegistry.getInstrumentation().waitForIdleSync();

            TerminalEmulator emulator = harness.session.getEmulator();
            assertNotNull("terminal emulator was not initialized", emulator);
            TerminalRow row = emulator.getScreen().getLineOrBlank(0);
            Log.i(TAG, "compact row=" + new String(row.mText));

            int col = 0;
            for (String button : COMPACT_BUTTONS) {
                assertWideCell(row, col, "compact button " + button);
                col += 2;
            }
            for (String keycap : DIGIT_KEYCAPS) {
                assertWideCell(row, col, "compact keycap " + keycap);
                col += 2;
            }
            assertWideCell(row, col, "compact 10");
            col += 2;
            assertWideCell(row, col, "compact 1234");
            col += 2;
            for (String keycap : HASH_STAR_KEYCAPS) {
                assertWideCell(row, col, "compact keycap " + keycap);
                col += 2;
            }
        } finally {
            InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
                harness.view.attachSession(null);
                harness.session.finishIfRunning();
            });
        }
    }

    private static String joinWithSpaces(String[] values) {
        StringBuilder out = new StringBuilder();
        for (String value : values) {
            if (out.length() > 0) out.append(' ');
            out.append(value);
        }
        return out.toString();
    }

    private static String concat(String[] values) {
        StringBuilder out = new StringBuilder();
        for (String value : values) out.append(value);
        return out.toString();
    }

    private static void waitForRowText(TerminalSession session, int row, String expected) {
        final long deadline = SystemClock.uptimeMillis() + 5000;
        while (SystemClock.uptimeMillis() < deadline) {
            final AtomicReference<String> text = new AtomicReference<>("");
            InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
                TerminalEmulator emulator = session.getEmulator();
                if (emulator != null) {
                    text.set(new String(emulator.getScreen().getLineOrBlank(row).mText));
                }
            });
            if (text.get().contains(expected)) return;
            SystemClock.sleep(50);
        }
        final AtomicReference<String> dump = new AtomicReference<>("");
        InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
            TerminalEmulator emulator = session.getEmulator();
            if (emulator == null) {
                dump.set("<no emulator>");
                return;
            }
            StringBuilder out = new StringBuilder();
            for (int i = 0; i < emulator.mRows; i++) {
                out.append(i).append(": [")
                    .append(new String(emulator.getScreen().getLineOrBlank(i).mText))
                    .append("]\n");
            }
            dump.set(out.toString());
        });
        throw new AssertionError("PTY row " + row + " did not contain " + expected
            + "\n" + dump.get());
    }

    private static void assertWideCell(TerminalRow row, int col, String label) {
        int owner = row.findStartOfColumn(col);
        int spacer = row.findStartOfColumn(col + 1);
        assertEquals(label + " is not one grapheme at column " + col, owner, spacer);
        int next = row.findStartOfColumn(col + 2);
        assertTrue(label + " occupies more than two cells at column " + col,
            next > owner);
    }

    /**
     * Reads the native row snapshot. A two-cell grapheme has the same char
     * index for its owning column and the following spacer column; the
     * separator space then starts a new char index at column + 2. A one-cell
     * keycap makes column + 1 start a new char index instead.
     */
    @Test
    public void allUnicodeSequencesThroughRealTerminalViewDoNotHang() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        Harness harness = createHarness(context);
        try {
            final List<String> sequences = EmojiTestData.loadQualifiedSequences();
            assertTrue("expected the full Unicode 15.1 set, got " + sequences.size(),
                sequences.size() > 4000);

            final StringBuilder text = new StringBuilder("\033[?25l");
            for (String sequence : sequences) {
                text.append(sequence).append(' ');
            }
            final byte[] bytes = text.toString().getBytes(StandardCharsets.UTF_8);
            InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
                harness.session.getEmulator().append(bytes, bytes.length);
                harness.view.invalidate();
            });
            InstrumentationRegistry.getInstrumentation().waitForIdleSync();

            TerminalEmulator emulator = harness.session.getEmulator();
            assertNotNull("terminal emulator was not initialized", emulator);
            assertTrue("the full emoji stream did not scroll",
                emulator.getScreen().getActiveTranscriptRows() > 0);

            final Bitmap bitmap = Bitmap.createBitmap(
                harness.view.getWidth(), harness.view.getHeight(), Bitmap.Config.ARGB_8888);
            bitmap.eraseColor(Color.BLACK);
            InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
                Canvas canvas = new Canvas(bitmap);
                harness.view.draw(canvas);
            });

            int nonBlack = 0;
            for (int y = 0; y < bitmap.getHeight(); y += 3) {
                for (int x = 0; x < bitmap.getWidth(); x += 3) {
                    if (bitmap.getPixel(x, y) != Color.BLACK) nonBlack++;
                }
            }
            saveDebugBitmap(bitmap, "terminal-view-all-emoji.png");
            bitmap.recycle();
            assertTrue("the emoji screen rendered blank", nonBlack > 0);
        } finally {
            InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
                harness.view.attachSession(null);
                harness.session.finishIfRunning();
            });
        }
    }

    private static void assertRowCellMap(Harness harness, TerminalEmulator emulator, int rowIndex,
                                         String[] keycaps, String mode) {
        TerminalRow row = emulator.getScreen().getLineOrBlank(rowIndex);
        Log.i(TAG, mode + " row=" + rowIndex + " text=" + new String(row.mText));
        for (int i = 0; i < keycaps.length; i++) {
            int col = i * 3;
            int owner = row.findStartOfColumn(col);
            int spacer = row.findStartOfColumn(col + 1);
            int separator = row.findStartOfColumn(col + 2);
            Log.i(TAG, String.format(Locale.US,
                "%s keycap[%d]=%s col=%d owner=%d spacer=%d separator=%d",
                mode, i, keycaps[i], col, owner, spacer, separator));
            assertEquals(mode + " keycap " + keycaps[i]
                    + " is not one grapheme at column " + col,
                owner, spacer);
            assertTrue(mode + " keycap " + keycaps[i]
                    + " does not end before the separator at column " + (col + 2),
                separator > owner);
        }
    }

    private static void auditPixels(Bitmap bitmap, float fontWidth, int lineSpacing,
                                    float gridOffsetX, float cellTopY, int rowIndex,
                                    String[] keycaps, String mode, List<String> failures) {
        for (int i = 0; i < keycaps.length; i++) {
            int col = i * 3;
            int first = inkPixels(bitmap, fontWidth, lineSpacing, gridOffsetX, cellTopY,
                rowIndex, col);
            int second = inkPixels(bitmap, fontWidth, lineSpacing, gridOffsetX, cellTopY,
                rowIndex, col + 1);
            int separator = inkPixels(bitmap, fontWidth, lineSpacing, gridOffsetX, cellTopY,
                rowIndex, col + 2);
            if (first == 0 || second == 0 || separator != 0) {
                String failure = String.format(Locale.US,
                    "%s keycap %s at col %d: first=%d second=%d separator=%d",
                    mode, keycaps[i], col, first, second, separator);
                failures.add(failure);
                Log.e(TAG, failure);
            }
        }
    }

    private static int inkPixels(Bitmap bitmap, float fontWidth, int lineSpacing,
                                 float gridOffsetX, float cellTopY, int row, int col) {
        final int x0 = Math.max(0, Math.round(gridOffsetX + col * fontWidth) + 1);
        final int x1 = Math.min(bitmap.getWidth(),
            Math.round(gridOffsetX + (col + 1) * fontWidth) - 1);
        final int y0 = Math.max(0, Math.round(cellTopY + row * lineSpacing) + 1);
        final int y1 = Math.min(bitmap.getHeight(),
            Math.round(cellTopY + (row + 1) * lineSpacing) - 1);
        if (x1 <= x0 || y1 <= y0) return 0;

        int ink = 0;
        final int[] pixels = new int[x1 - x0];
        for (int y = y0; y < y1; y++) {
            bitmap.getPixels(pixels, 0, pixels.length, x0, y, pixels.length, 1);
            for (int pixel : pixels) {
                if (pixel != Color.BLACK) ink++;
            }
        }
        return ink;
    }

    private static void saveDebugBitmap(Bitmap bitmap, String name) {
        try {
            java.io.File dir = InstrumentationRegistry.getInstrumentation()
                .getTargetContext().getFilesDir();
            java.io.File file = new java.io.File(dir, name);
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(file)) {
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out);
            }
            Log.i(TAG, "saved " + file);
        } catch (Exception e) {
            Log.e(TAG, "save failed", e);
        }
    }
}
