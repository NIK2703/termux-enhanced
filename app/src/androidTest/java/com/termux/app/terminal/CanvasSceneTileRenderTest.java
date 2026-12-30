package com.termux.app.terminal;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import com.termux.app.terminal.session.TerminalFontResolver;
import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalNotification;
import com.termux.terminal.TerminalSession;
import com.termux.terminal.TerminalSessionClient;
import com.termux.view.TerminalView;
import com.termux.view.TerminalViewClient;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

/**
 * P4.5 regression: the native scene must rasterize row glyph foregrounds into
 * TileQuads and the Java replayer must draw those tiles rather than falling
 * back to the legacy snapshot Canvas renderer.
 */
@RunWith(AndroidJUnit4.class)
public final class CanvasSceneTileRenderTest {
    private static final int TEXT_SIZE = 25;
    private static final int VIEW_WIDTH = 900;
    private static final int VIEW_HEIGHT = 360;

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
        return createHarness(context, false);
    }

    private static Harness createHarness(Context context, boolean stretched) {
        final AtomicReference<Harness> result = new AtomicReference<>();
        final TerminalFontResolver.Result fonts = TerminalFontResolver.resolve(null);
        InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
            TerminalSession session = new TerminalSession(
                "/system/bin/sleep", "/", new String[]{"sleep", "600"},
                new String[]{"TERM=xterm-256color", "HOME=/", "PATH=/system/bin"},
                2000, new NoOpSessionClient());
            TerminalView view = new TerminalView(context, null);
            view.setTerminalViewClient(new NoOpViewClient());
            view.setTextSize(TEXT_SIZE);
            view.setTypeface(Typeface.MONOSPACE);
            view.setTerminalFontSet(fonts.fontSet.withRevision(1L));
            view.setStretchGlyphGrid(stretched);
            view.measure(
                View.MeasureSpec.makeMeasureSpec(VIEW_WIDTH, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(VIEW_HEIGHT, View.MeasureSpec.EXACTLY));
            view.layout(0, 0, VIEW_WIDTH, VIEW_HEIGHT);
            view.attachSession(session);
            // The harness view is not attached to a real window, so the view treats the
            // session as hidden; instrumentation still needs the worker to publish frames.
            session.setImageAnimationEnabled(true);
            session.setRendererVisible(true);
            result.set(new Harness(session, view));
        });
        Harness harness = result.get();
        assertNotNull("TerminalView harness was not created", harness);
        return harness;
    }

    private static int counter(String text, String key) {
        final String needle = key + "=";
        final int start = text.indexOf(needle);
        if (start < 0) {
            return -1;
        }
        int end = start + needle.length();
        while (end < text.length() && Character.isDigit(text.charAt(end))) {
            end++;
        }
        if (end == start + needle.length()) {
            return -1;
        }
        return Integer.parseInt(text.substring(start + needle.length(), end));
    }

    private static void drawFrame(Harness harness, Bitmap bitmap) {
        InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
            bitmap.eraseColor(Color.BLACK);
            harness.view.draw(new Canvas(bitmap));
        });
        InstrumentationRegistry.getInstrumentation().waitForIdleSync();
    }

    private static boolean changedPixelsInRect(int[] before, int[] after, int width,
                                               int left, int top, int right, int bottom) {
        boolean changed = false;
        for (int y = Math.max(0, top); y < bottom; y++) {
            for (int x = Math.max(0, left); x < right; x++) {
                if (before[y * width + x] != after[y * width + x]) {
                    changed = true;
                    break;
                }
            }
            if (changed) {
                break;
            }
        }
        return changed;
    }

    private static int countChangedPixels(int[] before, int[] after) {
        int changed = 0;
        for (int i = 0; i < before.length; i++) {
            if (before[i] != after[i]) {
                changed++;
            }
        }
        return changed;
    }

    @Test
    public void nativeSceneRendersSelectionAndClearsIt() {
        final Context context =
            InstrumentationRegistry.getInstrumentation().getTargetContext();
        final Harness harness = createHarness(context);
        final Bitmap bitmap =
            Bitmap.createBitmap(VIEW_WIDTH, VIEW_HEIGHT, Bitmap.Config.ARGB_8888);
        try {
            final String sample = "\033[?25l"
                + "alpha beta gamma\r\nsecond line here\r\nthird line";
            InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
                byte[] bytes = sample.getBytes(StandardCharsets.UTF_8);
                harness.session.getEmulator().append(bytes, bytes.length);
                harness.view.invalidate();
            });
            InstrumentationRegistry.getInstrumentation().waitForIdleSync();

            final long deadline = SystemClock.uptimeMillis() + 15_000L;
            String viewDebug = "";
            String sceneDebug = "";
            boolean sceneReady = false;
            while (SystemClock.uptimeMillis() < deadline) {
                drawFrame(harness, bitmap);
                viewDebug = harness.view.getSceneRendererDebugInfo();
                sceneDebug = harness.session.getSceneDebugInfo();
                if (viewDebug.contains("usedScene=true")
                        && counter(viewDebug, "lastTiles") > 0
                        && counter(viewDebug, "lastGlyphs") == 0
                        && sceneDebug.contains("scene=presenter")) {
                    sceneReady = true;
                    break;
                }
                SystemClock.sleep(25L);
            }
            assertTrue("native scene did not become ready for selection: view=[" + viewDebug
                + "] scene=[" + sceneDebug + "]", sceneReady);

            final int[] baseline = new int[VIEW_WIDTH * VIEW_HEIGHT];
            bitmap.getPixels(baseline, 0, VIEW_WIDTH, 0, 0, VIEW_WIDTH, VIEW_HEIGHT);
            final long initialRevision =
                harness.session.getEmulator().getSelectionRevision();
            final int[] selectionCellRect = new int[4];
            InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
                TerminalEmulator emulator = harness.session.getEmulator();
                float cellWidth = harness.view.getVisualCellWidth();
                float x = harness.view.getGridOffsetX() + 1.5f * cellWidth;
                float y = harness.view.getPointY(0) + 8f;
                selectionCellRect[0] = (int) Math.floor(harness.view.getGridOffsetX());
                selectionCellRect[1] = harness.view.getPointY(0);
                selectionCellRect[2] = (int) Math.ceil(harness.view.getGridOffsetX() + 5f * cellWidth);
                selectionCellRect[3] = harness.view.getPointY(0) + 24;
                emulator.selectionPress(1, 0, x, y, true,
                    SystemClock.elapsedRealtimeNanos(), Math.max(1f, cellWidth),
                    300_000_000L,
                    TerminalEmulator.SELECTION_BEHAVIOR_WORD,
                    TerminalEmulator.SELECTION_BEHAVIOR_LINE,
                    TerminalEmulator.SELECTION_BEHAVIOR_OUTPUT);
                harness.view.invalidate();
            });
            InstrumentationRegistry.getInstrumentation().waitForIdleSync();

            boolean selectionRendered = false;
            final int[] selectedPixels = new int[VIEW_WIDTH * VIEW_HEIGHT];
            while (SystemClock.uptimeMillis() < deadline) {
                drawFrame(harness, bitmap);
                viewDebug = harness.view.getSceneRendererDebugInfo();
                sceneDebug = harness.session.getSceneDebugInfo();
                final boolean hasSelection =
                    harness.session.getEmulator().hasSelection();
                final long revision =
                    harness.session.getEmulator().getSelectionRevision();
                if (hasSelection && revision != initialRevision
                        && viewDebug.contains("usedScene=true")
                        && counter(viewDebug, "lastTiles") > 0
                        && counter(viewDebug, "lastGlyphs") == 0) {
                    bitmap.getPixels(selectedPixels, 0, VIEW_WIDTH, 0, 0,
                        VIEW_WIDTH, VIEW_HEIGHT);
                    if (changedPixelsInRect(baseline, selectedPixels, VIEW_WIDTH,
                            selectionCellRect[0], selectionCellRect[1],
                            selectionCellRect[2], selectionCellRect[3])) {
                        selectionRendered = true;
                        break;
                    }
                }
                SystemClock.sleep(25L);
            }
            assertTrue("native scene did not render selection cells: view=[" + viewDebug
                + "] scene=[" + sceneDebug + "]", selectionRendered);

            final long pressRevision =
                harness.session.getEmulator().getSelectionRevision();
            final int[] dragCellRect = new int[4];
            InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
                TerminalEmulator emulator = harness.session.getEmulator();
                float cellWidth = Math.max(1f, harness.view.getVisualCellWidth());
                float x = harness.view.getGridOffsetX() + 12.5f * cellWidth;
                float y = harness.view.getPointY(0) + 8f;
                dragCellRect[0] = (int) Math.floor(
                    harness.view.getGridOffsetX() + 7f * cellWidth);
                dragCellRect[1] = harness.view.getPointY(0);
                dragCellRect[2] = (int) Math.ceil(
                    harness.view.getGridOffsetX() + 13f * cellWidth);
                dragCellRect[3] = harness.view.getPointY(0) + 24;
                emulator.selectionDrag(12, 0, x, y, false, emulator.mColumns,
                    Math.max(1, (int) cellWidth), 0, VIEW_HEIGHT);
                harness.view.invalidate();
            });
            InstrumentationRegistry.getInstrumentation().waitForIdleSync();

            boolean dragRendered = false;
            final int[] draggedPixels = new int[VIEW_WIDTH * VIEW_HEIGHT];
            while (SystemClock.uptimeMillis() < deadline) {
                drawFrame(harness, bitmap);
                viewDebug = harness.view.getSceneRendererDebugInfo();
                sceneDebug = harness.session.getSceneDebugInfo();
                final long revision =
                    harness.session.getEmulator().getSelectionRevision();
                if (harness.session.getEmulator().hasSelection()
                        && revision != pressRevision
                        && viewDebug.contains("usedScene=true")
                        && counter(viewDebug, "lastTiles") > 0
                        && counter(viewDebug, "lastGlyphs") == 0) {
                    bitmap.getPixels(draggedPixels, 0, VIEW_WIDTH, 0, 0,
                        VIEW_WIDTH, VIEW_HEIGHT);
                    if (changedPixelsInRect(baseline, draggedPixels, VIEW_WIDTH,
                            dragCellRect[0], dragCellRect[1],
                            dragCellRect[2], dragCellRect[3])) {
                        dragRendered = true;
                        break;
                    }
                }
                SystemClock.sleep(25L);
            }
            assertTrue("native scene did not render dragged selection: view=[" + viewDebug
                + "] scene=[" + sceneDebug + "]", dragRendered);

            InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
                harness.session.getEmulator().selectionRelease(false, 12, 0);
                harness.view.invalidate();
            });
            InstrumentationRegistry.getInstrumentation().waitForIdleSync();
            drawFrame(harness, bitmap);

            InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
                harness.session.getEmulator().clearSelection();
                harness.view.invalidate();
            });
            InstrumentationRegistry.getInstrumentation().waitForIdleSync();

            boolean selectionCleared = false;
            final int[] clearedPixels = new int[VIEW_WIDTH * VIEW_HEIGHT];
            while (SystemClock.uptimeMillis() < deadline) {
                drawFrame(harness, bitmap);
                viewDebug = harness.view.getSceneRendererDebugInfo();
                sceneDebug = harness.session.getSceneDebugInfo();
                if (!harness.session.getEmulator().hasSelection()
                        && viewDebug.contains("usedScene=true")
                        && counter(viewDebug, "lastTiles") > 0
                        && counter(viewDebug, "lastGlyphs") == 0) {
                    bitmap.getPixels(clearedPixels, 0, VIEW_WIDTH, 0, 0,
                        VIEW_WIDTH, VIEW_HEIGHT);
                    if (countChangedPixels(baseline, clearedPixels) == 0) {
                        selectionCleared = true;
                        break;
                    }
                }
                SystemClock.sleep(25L);
            }
            assertTrue("native scene did not restore the unselected frame: view=["
                + viewDebug + "] scene=[" + sceneDebug + "] changed="
                + countChangedPixels(baseline, clearedPixels), selectionCleared);
        } finally {
            bitmap.recycle();
            InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
                harness.view.attachSession(null);
                harness.session.finishIfRunning();
            });
        }
    }

    @Test
    public void nativeSceneDrawsTilesWithStretchedGrid() {
        final Context context =
            InstrumentationRegistry.getInstrumentation().getTargetContext();
        final Harness harness = createHarness(context, true);
        final Bitmap bitmap =
            Bitmap.createBitmap(VIEW_WIDTH, VIEW_HEIGHT, Bitmap.Config.ARGB_8888);
        try {
            final String sample = "\033[?25l"
                + "stretched grid row one\r\nsecond row \u250c\u2500\u2510\r\nthird row";
            InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
                byte[] bytes = sample.getBytes(StandardCharsets.UTF_8);
                harness.session.getEmulator().append(bytes, bytes.length);
                harness.view.invalidate();
            });
            InstrumentationRegistry.getInstrumentation().waitForIdleSync();

            final long deadline = SystemClock.uptimeMillis() + 15_000L;
            String viewDebug = "";
            String sceneDebug = "";
            boolean sceneUsed = false;
            final int[] pixels = new int[VIEW_WIDTH * VIEW_HEIGHT];
            while (SystemClock.uptimeMillis() < deadline) {
                drawFrame(harness, bitmap);
                viewDebug = harness.view.getSceneRendererDebugInfo();
                sceneDebug = harness.session.getSceneDebugInfo();
                if (viewDebug.contains("usedScene=true")
                        && counter(viewDebug, "lastTiles") > 0
                        && counter(viewDebug, "lastGlyphs") == 0
                        && sceneDebug.contains("scene=presenter")) {
                    bitmap.getPixels(pixels, 0, VIEW_WIDTH, 0, 0,
                        VIEW_WIDTH, VIEW_HEIGHT);
                    int lit = 0;
                    for (int pixel : pixels) {
                        if (Color.red(pixel) > 32 || Color.green(pixel) > 32
                                || Color.blue(pixel) > 32) {
                            lit++;
                        }
                    }
                    if (lit > 200) {
                        sceneUsed = true;
                        break;
                    }
                }
                SystemClock.sleep(25L);
            }
            assertTrue("stretched native scene produced no glyph pixels: view=["
                + viewDebug + "] scene=[" + sceneDebug + "]", sceneUsed);
        } finally {
            bitmap.recycle();
            InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
                harness.view.attachSession(null);
                harness.session.finishIfRunning();
            });
        }
    }

    @Test
    public void nativeSceneDrawsGlyphsAsRowTiles() {
        final Context context =
            InstrumentationRegistry.getInstrumentation().getTargetContext();
        final Harness harness = createHarness(context);
        final Bitmap bitmap =
            Bitmap.createBitmap(VIEW_WIDTH, VIEW_HEIGHT, Bitmap.Config.ARGB_8888);
        try {
            final String sample = "\033[?25l"
                + "The quick brown fox jumps over the lazy dog 0123456789\r\n"
                + "\033[1mBold\033[0m \033[3mItalic\033[0m "
                + "\033[4mUnderline\033[0m \033[9mStrike\033[0m\r\n"
                + "\u041f\u0440\u0438\u0432\u0435\u0442 \u043c\u0438\u0440 "
                + "\u250c\u2500\u2500\u2510 \u2502\u2502 \u2514\u2500\u2500\u2518 "
                + "\ud83d\ude00\r\n"
                + "\033[38;5;2mgreen\033[0m \033[38;5;1mred\033[0m";
            InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
                byte[] bytes = sample.getBytes(StandardCharsets.UTF_8);
                harness.session.getEmulator().append(bytes, bytes.length);
                harness.view.invalidate();
            });
            InstrumentationRegistry.getInstrumentation().waitForIdleSync();

            final long deadline = SystemClock.uptimeMillis() + 15_000L;
            String viewDebug = "";
            String sceneDebug = "";
            boolean sceneUsed = false;
            while (SystemClock.uptimeMillis() < deadline) {
                InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
                    bitmap.eraseColor(Color.BLACK);
                    harness.view.draw(new Canvas(bitmap));
                });
                InstrumentationRegistry.getInstrumentation().waitForIdleSync();
                viewDebug = harness.view.getSceneRendererDebugInfo();
                sceneDebug = harness.session.getSceneDebugInfo();
                final int lastTiles = counter(viewDebug, "lastTiles");
                final int tileBitmaps = counter(viewDebug, "tileBitmaps");
                final int lastGlyphs = counter(viewDebug, "lastGlyphs");
                final int sceneTiles = counter(sceneDebug, "tiles");
                final int sceneGlyphs = counter(sceneDebug, "glyphs");
                if (viewDebug.contains("usedScene=true")
                        && viewDebug.contains("coldDeferred=false")
                        && lastTiles > 0
                        && tileBitmaps > 0
                        && lastGlyphs == 0
                        && sceneDebug.contains("scene=presenter")
                        && sceneTiles > 0
                        && sceneGlyphs == 0) {
                    sceneUsed = true;
                    break;
                }
                SystemClock.sleep(25L);
            }
            assertTrue("native scene did not render row tiles: view=[" + viewDebug
                + "] scene=[" + sceneDebug + "]", sceneUsed);

            final int background = bitmap.getPixel(0, 0);
            int different = 0;
            for (int y = 0; y < VIEW_HEIGHT; y++) {
                for (int x = 0; x < VIEW_WIDTH; x++) {
                    if (bitmap.getPixel(x, y) != background) {
                        different++;
                    }
                }
            }
            assertTrue("tile scene left the frame blank", different > 500);
        } finally {
            bitmap.recycle();
            InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
                harness.view.attachSession(null);
                harness.session.finishIfRunning();
            });
        }
    }
}
