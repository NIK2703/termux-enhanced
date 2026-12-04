package com.termux.view;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.util.Log;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalNotification;
import com.termux.terminal.TerminalOutput;
import com.termux.terminal.WcWidth;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Device-side pixel audit for emoji cell coverage.
 *
 * <p>The terminal background is required to be exactly black. A one-pixel grey
 * grid marks every terminal cell. The audit counts non-background pixels inside
 * each expected cell, excluding the one-pixel cell border. A wide emoji must
 * paint both cells of its two-column slot and must not paint any cell after
 * that slot. A completely black cell therefore fails, which catches both
 * "compressed into one cell" and "not rendered at all".</p>
 *
 * <p>The selected pass uses the normal terminal invert-selection colours. It
 * verifies that selecting a wide emoji does not let the spacer background
 * erase the second half of the glyph.</p>
 *
 * <p>This is an instrumentation test because it needs the real Android font
 * fallback. It does not need an Activity or a visible window and is normally
 * run with:</p>
 *
 * <pre>./gradlew :terminal-view:connectedDebugAndroidTest</pre>
 */
@RunWith(AndroidJUnit4.class)
public final class EmojiCellCoverageTest {
    private static final String TAG = "EmojiCellCoverage";

    private static final int TEXT_SIZE = 40;
    private static final int PAGE_ROWS = 36;
    private static final int EXTRA_COLUMNS = 8;
    private static final int BLACK = 0xff000000;
    private static final int WHITE = 0xffffffff;
    private static final int GRID = 0xff808080;

    /**
     * Emoji and sequences that must occupy two terminal cells. Single code
     * points are additionally filtered with {@link WcWidth#width(int)} so the
     * test does not claim that a genuine one-column symbol is wide.
     *
     * <p>Black glyphs (for example the black flag) are skipped by the
     * unselected pass because a black glyph on a black background is
     * indistinguishable from no glyph by construction. They are still included
     * in the selected pass where the background is white.</p>
     */
    private static final String[] CORPUS = {
        // Common single-code-point emoji.
        "😀", "😃", "😄", "😁", "😆", "😅", "😂", "🤣", "😊", "😇",
        "🙂", "🙃", "😉", "😌", "😍", "🥰", "😘", "😗", "😙", "😚",
        "🐶", "🐱", "🐭", "🐹", "🐰", "🦊", "🐻", "🐼", "🐨", "🐯",
        "🍏", "🍎", "🍐", "🍊", "🍋", "🍌", "🍉", "🍇", "🍓", "🍈",
        "⚽", "🏀", "🏈", "⚾", "🥎", "🎾", "🏐", "🏉", "🎱", "🏓",
        "⌚", "⌛", "⏩", "⏪", "⏫", "⏬", "⏭", "⏮", "⏯", "⏰",
        // Symbols that become emoji when followed by VS16.
        "❤️", "☀️", "☁️", "☂️", "☃️", "☕️", "☝️", "✌️", "✍️", "✈️",
        "⚠️", "⚡️", "⛳️", "⛷️", "⛸️", "⛹️", "✅", "❌", "❓", "❗",
        // Skin-tone modifiers.
        "👍🏻", "👍🏼", "👍🏽", "👍🏾", "👍🏿", "👎🏻", "👌🏽", "✌🏿",
        // Keycaps, in the same order as the Unicode emoji list.
        "0️⃣", "1️⃣", "2️⃣", "3️⃣", "4️⃣", "5️⃣", "6️⃣", "7️⃣", "8️⃣", "9️⃣",
        // The same keycaps without VS16. Compact emoji tables commonly emit
        // this unqualified spelling; Android still draws the emoji keycap,
        // so it must also occupy two cells instead of looking compressed.
        "0⃣", "1⃣", "2⃣", "3⃣", "4⃣", "5⃣", "6⃣", "7⃣", "8⃣", "9⃣",
        // U+1F51F is one code point and one shaped glyph, unlike the
        // two-keycap spelling "1️⃣0️⃣" that the old corpus implied.
        "🔟", "#️⃣", "*️⃣", "#⃣", "*⃣",
        // Regional-indicator flags.
        "🇷🇺", "🇺🇸", "🇬🇧", "🇩🇪", "🇫🇷", "🇯🇵", "🇨🇳", "🇰🇷", "🇮🇳", "🇧🇷",
        "🇨🇦", "🇦🇺", "🇪🇸", "🇮🇹", "🇲🇽", "🇳🇱", "🇸🇪", "🇳🇴", "🇩🇰", "🇫🇮",
        "🇵🇱", "🇺🇦", "🇹🇷", "🇬🇷", "🇵🇹", "🇮🇪", "🇮🇸", "🇨🇭", "🇦🇹", "🇧🇪",
        // ZWJ family, couple and profession sequences.
        "👨‍👩‍👧", "👨‍👩‍👧‍👦", "👩‍👩‍👧", "👩‍👩‍👧‍👦",
        "👨‍👨‍👧", "👨‍👨‍👧‍👦", "👩‍👦", "👨‍👧",
        "👩‍❤️‍👨", "👩‍❤️‍💋‍👨", "👨‍❤️‍👨", "👩‍❤️‍👩",
        "👨‍👩‍👦", "👩‍💻", "👨‍💻", "👩‍🔬", "👨‍🔬",
        "👩‍🚀", "👨‍🚀", "👩‍🎨", "👨‍🎨", "👩‍✈️", "👨‍✈️",
        "👩‍🚒", "👨‍🚒", "👮‍♀️", "👮‍♂️", "🕵️‍♀️", "🕵️‍♂️",
        "💂‍♀️", "💂‍♂️", "👷‍♀️", "👷‍♂️", "🤹‍♀️", "🤹‍♂️",
        "🧙‍♀️", "🧙‍♂️", "🧚‍♀️", "🧚‍♂️", "🧛‍♀️", "🧛‍♂️",
        "🧜‍♀️", "🧜‍♂️", "🧝‍♀️", "🧝‍♂️", "🧞‍♀️", "🧞‍♂️",
        "🧟‍♀️", "🧟‍♂️", "🏳️‍🌈", "🏴‍☠️", "🏴", "🏳️",
        "👁️‍🗨️", "🐻‍❄️", "🐦‍⬛", "🫱🏻‍🫲🏽",
        // A few black glyphs: visible only in the selected pass.
        "⚫", "🖤",
        // CJK sanity checks: these are not emoji but use the same two-cell path.
        "界", "語", "あ", "ア", "한",
    };

    /** Glyphs whose ink is the same colour as the required black background. */
    private static final Set<String> BLACK_ON_BLACK = new LinkedHashSet<>(Arrays.asList(
        "⚫", "🖤", "🏴", "⬛", "◼", "▪", "◾"
    ));

    private static final class TestGeometry {
        final Geometry geometry;

        TestGeometry(Geometry geometry) {
            this.geometry = geometry;
        }
    }

    private static TestGeometry testGeometry(TerminalRenderer renderer, int rows, int columns) {
        Paint metrics = new Paint();
        metrics.setTypeface(Typeface.MONOSPACE);
        metrics.setTextSize(TEXT_SIZE);
        final int topInset = (int) Math.ceil(metrics.getFontSpacing())
            + (int) Math.ceil(metrics.ascent());
        final int lineSpacing = renderer.getFontLineSpacing();
        final float fontWidth = renderer.getFontWidth();
        final int width = Math.round(columns * fontWidth);
        final int height = rows * lineSpacing;
        return new TestGeometry(new Geometry(width, height, fontWidth, lineSpacing, topInset));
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

    private static final class Geometry {
        final int width;
        final int height;
        final float fontWidth;
        final int lineSpacing;
        final int topInset;

        Geometry(int width, int height, float fontWidth, int lineSpacing, int topInset) {
            this.width = width;
            this.height = height;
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

        int rowTop(int row) {
            return row * lineSpacing;
        }

        int rowBottom(int row) {
            return (row + 1) * lineSpacing;
        }
    }

    private static final class Failure {
        final String mode;
        final String emoji;
        final int first;
        final int second;
        final int extra;

        Failure(String mode, String emoji, int first, int second, int extra) {
            this.mode = mode;
            this.emoji = emoji;
            this.first = first;
            this.second = second;
            this.extra = extra;
        }

        @Override
        public String toString() {
            return String.format(Locale.US,
                "%s %s first=%d second=%d extra=%d",
                mode, emoji, first, second, extra);
        }
    }

    @Test
    public void unselectedWideEmojiPaintsBothCellsOnBlackBackground() {
        List<Failure> failures = audit(false);
        assertNoFailures(failures);
    }

    @Test
    public void selectedWideEmojiKeepsBothCells() {
        List<Failure> failures = audit(true);
        assertNoFailures(failures);
    }

    @Test
    public void cursorOnWideGlyphSpacerKeepsSecondHalf() {
        TerminalRenderer renderer = new TerminalRenderer(TEXT_SIZE, Typeface.MONOSPACE);
        TestGeometry geometry = testGeometry(renderer, 1, 8);
        final Geometry g = geometry.geometry;

        TerminalEmulator emulator = new TerminalEmulator(
            new Sink(), 8, 1, Math.max(1, Math.round(g.fontWidth)),
            g.lineSpacing, 2000, null);
        emulator.setCursorBlinkingEnabled(false);
        emulator.setCursorBlinkState(true);

        /*
         * The wide glyph owns columns 0 and 1. Move the block cursor onto the
         * spacer cell explicitly. The spacer is painted first and the wide
         * cell second; the canvas must replay it in the same order.
         */
        byte[] bytes = "界\033[1;2H".getBytes(StandardCharsets.UTF_8);
        emulator.append(bytes, bytes.length);
        assertEquals("cursor was not positioned on the wide glyph spacer",
            1, emulator.getCursorCol());

        Bitmap bitmap = Bitmap.createBitmap(
            g.width, g.height, Bitmap.Config.ARGB_8888);
        bitmap.eraseColor(Color.BLACK);
        Canvas canvas = new Canvas(bitmap);
        renderer.render(emulator, canvas, 0, -1, -1, -1, -1,
            0f, -g.topInset, g.width, null, true);
        drawGrid(bitmap, g, 1, 8);

        assertTrue("wide glyph first half is missing",
            nonUniformPixels(bitmap, g, 0, 0) > 0);
        assertTrue("cursor overlay on the spacer erased the glyph's second half",
            nonUniformPixels(bitmap, g, 0, 1) > 0);
        bitmap.recycle();
    }

    @Test
    public void continuousWideEmojiKeepBothCells() {
        TerminalRenderer renderer = new TerminalRenderer(TEXT_SIZE, Typeface.MONOSPACE);
        Paint metrics = new Paint();
        metrics.setTypeface(Typeface.MONOSPACE);
        metrics.setTextSize(TEXT_SIZE);
        final int topInset = (int) Math.ceil(metrics.getFontSpacing())
            + (int) Math.ceil(metrics.ascent());

        final int lineSpacing = renderer.getFontLineSpacing();
        final float fontWidth = renderer.getFontWidth();
        final int displayWidth = InstrumentationRegistry.getInstrumentation()
            .getTargetContext().getResources().getDisplayMetrics().widthPixels;
        final int columns = Math.max(4, (int) (displayWidth / fontWidth)) & ~1;
        final int width = Math.round(columns * fontWidth);

        List<String> tests = testsFor(false);
        final int slotsPerRow = columns / 2;
        final int rows = Math.max(1, (tests.size() + slotsPerRow - 1) / slotsPerRow);
        final int height = rows * lineSpacing;
        final Geometry g = new Geometry(width, height, fontWidth, lineSpacing, topInset);

        StringBuilder text = new StringBuilder();
        for (String test : tests) text.append(test);
        byte[] bytes = text.toString().getBytes(StandardCharsets.UTF_8);

        TerminalEmulator emulator = new TerminalEmulator(
            new Sink(), columns, rows, Math.max(1, Math.round(fontWidth)),
            lineSpacing, 2000, null);
        emulator.setCursorBlinkingEnabled(false);
        emulator.setCursorBlinkState(false);
        emulator.append("\033[?25l".getBytes(StandardCharsets.UTF_8), 6);
        emulator.append(bytes, bytes.length);

        Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        bitmap.eraseColor(Color.BLACK);
        Canvas canvas = new Canvas(bitmap);
        renderer.render(emulator, canvas, 0, -1, -1, -1, -1,
            0f, -topInset, width, null, true);
        drawGrid(bitmap, g, rows, columns);

        List<Failure> failures = new ArrayList<>();
        for (int row = 0; row < rows; row++) {
            for (int slot = 0; slot < slotsPerRow; slot++) {
                int index = row * slotsPerRow + slot;
                if (index >= tests.size()) break;
                final int col = slot * 2;
                int first = inkPixels(bitmap, g, row, col, BLACK);
                int second = inkPixels(bitmap, g, row, col + 1, BLACK);
                if (first == 0 || second == 0) {
                    Failure failure = new Failure(
                        "continuous", tests.get(index), first, second, 0);
                    failures.add(failure);
                    Log.e(TAG, "row=" + row + " slot=" + slot + " " + failure);
                }
            }
        }

        saveDebugBitmap(bitmap, "emoji-continuous.png");
        bitmap.recycle();
        assertNoFailures(failures);
    }

    /**
     * The pixel audit uses a 40 px font so small details are visible. The
     * production app normally runs much smaller: the default 10 dp becomes
     * 25 px at the emulator's density. Check the keycap row at both sizes so
     * a fallback or metric that only fails at the production size cannot hide
     * behind the larger audit font.
     */
    @Test
    public void keycapsAtSmallAndLargeFontSizes() {
        keycapLineAudit(TEXT_SIZE, "keycaps-40.png");
        keycapLineAudit(25, "keycaps-25.png");
    }

    private static void keycapLineAudit(int textSize, String name) {
        TerminalRenderer renderer = new TerminalRenderer(textSize, Typeface.MONOSPACE);
        Paint metrics = new Paint();
        metrics.setTypeface(Typeface.MONOSPACE);
        metrics.setTextSize(textSize);
        final int topInset = (int) Math.ceil(metrics.getFontSpacing())
            + (int) Math.ceil(metrics.ascent());
        final int lineSpacing = renderer.getFontLineSpacing();
        final float fontWidth = renderer.getFontWidth();

        final String[] keycaps = {
            "0️⃣", "1️⃣", "2️⃣", "3️⃣", "4️⃣", "5️⃣", "6️⃣", "7️⃣",
            "8️⃣", "9️⃣", "🔟", "#️⃣", "*️⃣",
            // Unqualified keycaps omit VS16. They must be just as wide.
            "0⃣", "1⃣", "2⃣", "3⃣", "4⃣", "5⃣", "6⃣", "7⃣",
            "8⃣", "9⃣", "#⃣", "*⃣"
        };
        /*
         * Separate the keycaps with spaces. Auditing adjacent cells of
         * back-to-back keycaps would let the next keycap's first cell fill the
         * second audited cell of a one-cell glyph, hiding the compression bug.
         */
        StringBuilder text = new StringBuilder();
        for (String keycap : keycaps) {
            if (text.length() > 0) text.append(' ');
            text.append(keycap);
        }
        final int columns = keycaps.length * 3 + 1;
        final int width = Math.round(columns * fontWidth);
        final int height = lineSpacing;
        final Geometry g = new Geometry(width, height, fontWidth, lineSpacing, topInset);

        byte[] bytes = text.toString().getBytes(StandardCharsets.UTF_8);
        TerminalEmulator emulator = new TerminalEmulator(
            new Sink(), columns, 1, Math.max(1, Math.round(fontWidth)),
            lineSpacing, 2000, null);
        emulator.setCursorBlinkingEnabled(false);
        emulator.setCursorBlinkState(false);
        emulator.append("\033[?25l".getBytes(StandardCharsets.UTF_8), 6);
        emulator.append(bytes, bytes.length);

        Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        bitmap.eraseColor(Color.BLACK);
        Canvas canvas = new Canvas(bitmap);
        renderer.render(emulator, canvas, 0, -1, -1, -1, -1,
            0f, -topInset, width, null, true);

        List<Failure> failures = new ArrayList<>();
        for (int i = 0; i < keycaps.length; i++) {
            int first = inkPixels(bitmap, g, 0, i * 3, BLACK);
            int second = inkPixels(bitmap, g, 0, i * 3 + 1, BLACK);
            int extra = inkPixels(bitmap, g, 0, i * 3 + 2, BLACK);
            if (first == 0 || second == 0 || extra != 0) {
                Failure failure = new Failure(
                    "keycaps@" + textSize, keycaps[i], first, second, extra);
                failures.add(failure);
                Log.e(TAG, failure.toString());
            }
        }
        saveDebugBitmap(bitmap, name);
        bitmap.recycle();
        assertNoFailures(failures);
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

    private static List<String> testsFor(boolean selected) {
        List<String> tests = new ArrayList<>();
        for (String test : CORPUS) {
            int codePointCount = test.codePointCount(0, test.length());
            if (codePointCount == 1 && WcWidth.width(test.codePointAt(0)) != 2) {
                continue;
            }
            if (!selected && BLACK_ON_BLACK.contains(test)) {
                continue;
            }
            tests.add(test);
        }
        return tests;
    }

    @Test
    public void adjacentWideGlyphsKeepBothHalves() {
        TerminalRenderer renderer = new TerminalRenderer(TEXT_SIZE, Typeface.MONOSPACE);
        TestGeometry geometry = testGeometry(renderer, 1, 8);
        final Geometry g = geometry.geometry;

        TerminalEmulator emulator = new TerminalEmulator(
            new Sink(), 8, 1, Math.max(1, Math.round(g.fontWidth)),
            g.lineSpacing, 2000, null);
        emulator.setCursorBlinkingEnabled(false);
        emulator.setCursorBlinkState(false);

        /*
         * Two wide cells back-to-back with different explicit backgrounds.
         * Each spacer fill must be replayed before its wide cell, not after
         * the wide glyph. This also catches accidental glyph-run coalescing
         * across the spacer of the second cell.
         */
        byte[] bytes = "\033[?25l\033[44m界\033[41m語"
            .getBytes(StandardCharsets.UTF_8);
        emulator.append(bytes, bytes.length);

        Bitmap bitmap = Bitmap.createBitmap(
            g.width, g.height, Bitmap.Config.ARGB_8888);
        bitmap.eraseColor(Color.BLACK);
        Canvas canvas = new Canvas(bitmap);
        renderer.render(emulator, canvas, 0, -1, -1, -1, -1,
            0f, -g.topInset, g.width, null, true);
        drawGrid(bitmap, g, 1, 8);

        for (int col = 0; col < 4; col++) {
            assertTrue("adjacent wide glyph is missing ink in cell " + col,
                nonUniformPixels(bitmap, g, 0, col) > 0);
        }
        for (int col = 4; col < 8; col++) {
            assertEquals("adjacent wide glyph painted past its slot in cell " + col,
                0, nonUniformPixels(bitmap, g, 0, col));
        }
        bitmap.recycle();
    }

    @Test
    public void selectedAsciiCellUsesInvertedBackground() {
        TerminalRenderer renderer = new TerminalRenderer(TEXT_SIZE, Typeface.MONOSPACE);
        final int lineSpacing = renderer.getFontLineSpacing();
        final int fontWidth = Math.max(1, Math.round(renderer.getFontWidth()));
        TestGeometry geometry = testGeometry(renderer, 1, 4);

        TerminalEmulator emulator = new TerminalEmulator(
            new Sink(), 4, 1, fontWidth, lineSpacing, 2000, null);
        emulator.setCursorBlinkingEnabled(false);
        emulator.setCursorBlinkState(false);
        emulator.append("\033[?25lA".getBytes(StandardCharsets.UTF_8), 7);

        Bitmap bitmap = Bitmap.createBitmap(
            geometry.geometry.width, geometry.geometry.height, Bitmap.Config.ARGB_8888);
        bitmap.eraseColor(Color.BLACK);
        Canvas canvas = new Canvas(bitmap);
        renderer.render(emulator, canvas, 0, 0, 0, 0, 3,
            0f, -geometry.geometry.topInset, geometry.geometry.width, null, true);
        drawGrid(bitmap, geometry.geometry, 1, 4);

        final Geometry g = geometry.geometry;
        final int x0 = g.cellLeft(0) + 2;
        final int x1 = g.cellRight(0) - 2;
        final int y0 = g.rowTop(0) + 2;
        final int y1 = g.rowBottom(0) - 2;
        boolean sawSelectionBackground = false;
        for (int x : new int[]{x0, x1}) {
            for (int y : new int[]{y0, y1}) {
                sawSelectionBackground |= bitmap.getPixel(x, y) == WHITE;
            }
        }
        assertTrue("selection did not invert the selected cell background",
            sawSelectionBackground);
        assertTrue("selected ASCII cell has no visible glyph",
            nonUniformPixels(bitmap, g, 0, 0) > 0);
        bitmap.recycle();
    }

    private static List<Failure> audit(boolean selected) {
        return auditAll(testsFor(selected), selected);
    }

    private static List<Failure> auditAll(List<String> tests, boolean selected) {
        TerminalRenderer renderer = new TerminalRenderer(TEXT_SIZE, Typeface.MONOSPACE);
        Paint metrics = new Paint();
        metrics.setTypeface(Typeface.MONOSPACE);
        metrics.setTextSize(TEXT_SIZE);
        final int topInset = (int) Math.ceil(metrics.getFontSpacing())
            + (int) Math.ceil(metrics.ascent());

        final int lineSpacing = renderer.getFontLineSpacing();
        final float fontWidth = renderer.getFontWidth();
        final int displayWidth = InstrumentationRegistry.getInstrumentation()
            .getTargetContext().getResources().getDisplayMetrics().widthPixels;
        final int columns = Math.max(4, (int) (displayWidth / fontWidth));
        final int width = Math.round(columns * fontWidth);
        final int height = PAGE_ROWS * lineSpacing;
        final Geometry geometry = new Geometry(width, height, fontWidth, lineSpacing, topInset);

        Log.i(TAG, String.format(Locale.US,
            "audit selected=%s width=%d height=%d fontWidth=%.3f line=%d "
                + "columns=%d topInset=%d tests=%d pages=%d",
            selected, geometry.width, geometry.height, fontWidth, lineSpacing,
            columns, topInset, tests.size(), pageCount(tests.size(), PAGE_ROWS)));

        List<Failure> failures = new ArrayList<>();
        for (int page = 0; page < pageCount(tests.size(), PAGE_ROWS); page++) {
            int from = page * PAGE_ROWS;
            int to = Math.min(tests.size(), from + PAGE_ROWS);
            auditPage(selected, tests.subList(from, to), geometry, columns, failures);
        }
        Log.i(TAG, "audit selected=" + selected + " failures=" + failures.size());
        return failures;
    }

    @Test
    public void everyUnicodeSequenceRendersInTwoCells() throws Exception {
        List<String> sequences = EmojiTestData.loadQualifiedSequences();
        assertTrue("expected the full Unicode 15.1 set, got " + sequences.size(),
            sequences.size() > 4000);
        List<Failure> failures = auditAll(sequences, true);
        assertNoFailures(failures);
    }

    private static int pageCount(int total, int rows) {
        return (total + rows - 1) / rows;
    }

    private static void auditPage(boolean selected, List<String> tests, Geometry geometry,
                                  int columns, List<Failure> failures) {
        final int rows = tests.size();
        TerminalEmulator emulator = new TerminalEmulator(
            new Sink(), columns, rows, Math.max(1, Math.round(geometry.fontWidth)),
            geometry.lineSpacing, 2000, null);
        emulator.setCursorBlinkingEnabled(false);
        emulator.setCursorBlinkState(false);
        emulator.append("\033[?25l".getBytes(StandardCharsets.UTF_8), 6);

        StringBuilder text = new StringBuilder();
        for (int i = 0; i < tests.size(); i++) {
            text.append(tests.get(i));
            if (i + 1 < tests.size()) {
                text.append("\r\n");
            }
        }
        byte[] bytes = text.toString().getBytes(StandardCharsets.UTF_8);
        emulator.append(bytes, bytes.length);

        Bitmap bitmap = Bitmap.createBitmap(
            geometry.width, geometry.height, Bitmap.Config.ARGB_8888);
        bitmap.eraseColor(Color.BLACK);
        Canvas canvas = new Canvas(bitmap);
        TerminalRenderer renderer = new TerminalRenderer(TEXT_SIZE, Typeface.MONOSPACE);
        final int y1 = selected ? 0 : -1;
        final int y2 = selected ? rows - 1 : -1;
        final int x1 = selected ? 0 : -1;
        // TerminalRenderer treats selectionX2 as inclusive. Leave the last
        // column unselected so assertBackground() still has a blank black cell
        // to inspect; selecting through columns - 1 would paint it white.
        final int x2 = selected ? Math.max(0, columns - 2) : -1;
        renderer.render(emulator, canvas, 0, y1, y2, x1, x2,
            0f, -geometry.topInset, geometry.width, null, true);
        drawGrid(bitmap, geometry, rows, columns);

        assertBackground(bitmap, geometry, rows, columns);

        for (int row = 0; row < tests.size(); row++) {
            String emoji = tests.get(row);
            int first = selected
                ? nonUniformPixels(bitmap, geometry, row, 0)
                : inkPixels(bitmap, geometry, row, 0, BLACK);
            int second = selected
                ? nonUniformPixels(bitmap, geometry, row, 1)
                : inkPixels(bitmap, geometry, row, 1, BLACK);
            int extra = 0;
            for (int col = 2; col < Math.min(columns, 2 + EXTRA_COLUMNS); col++) {
                extra += selected
                    ? nonUniformPixels(bitmap, geometry, row, col)
                    : inkPixels(bitmap, geometry, row, col, BLACK);
            }
            if (first == 0 || second == 0 || extra != 0) {
                Failure failure = new Failure(
                    selected ? "selected" : "unselected", emoji, first, second, extra);
                failures.add(failure);
                Log.e(TAG, failure.toString());
            }
        }

        bitmap.recycle();
    }

    private static void assertBackground(Bitmap bitmap, Geometry geometry, int rows,
                                         int columns) {
        if (columns < 4 || rows < 1) {
            fail("audit geometry is too small");
        }
        final int x = geometry.cellLeft(columns - 1) + 2;
        // In the selected pass only the *last* selected row keeps its final
        // column unselected; every earlier row of a multi-line selection spans
        // the full width. Check the last row so the sample is always outside
        // the selection.
        final int y = geometry.rowTop(rows - 1) + 2;
        final int actual = bitmap.getPixel(
            Math.min(geometry.width - 1, x),
            Math.min(geometry.height - 1, y));
        assertTrue(String.format(Locale.US,
            "expected black background at blank cell, got %08x", actual),
            actual == BLACK);
    }

    /**
     * Marks cell corners with short L-shaped ticks instead of drawing full
     * cell borders.
     *
     * <p>A full vertical line at every column boundary cuts a two-cell emoji
     * down the middle. The resulting screenshot then looks as if the test
     * rendered two glyphs where the real terminal rendered one, which is a
     * property of the diagnostic overlay rather than of the renderer. Corner
     * ticks still show the cell grid without crossing glyph interiors.</p>
     */
    private static void drawGrid(Bitmap bitmap, Geometry geometry, int rows, int columns) {
        final int width = Math.min(geometry.width, bitmap.getWidth());
        final int height = Math.min(geometry.height, bitmap.getHeight());
        final int tick = Math.max(2, Math.min(4, geometry.lineSpacing / 10));
        for (int row = 0; row <= rows; row++) {
            int y = geometry.rowTop(row);
            if (y >= height) {
                break;
            }
            final int tickBottom = Math.min(height, y + tick);
            for (int col = 0; col <= columns; col++) {
                int x = geometry.cellLeft(col);
                if (x >= width) {
                    break;
                }
                final int tickRight = Math.min(width, x + tick);
                for (int ty = y; ty < tickBottom; ty++) {
                    markBackground(bitmap, x, ty);
                }
                for (int tx = x; tx < tickRight; tx++) {
                    markBackground(bitmap, tx, y);
                }
            }
        }
    }

    /**
     * Paints one grid pixel only when the terminal left the uniform background
     * there. A tick that lands on a two-cell glyph is skipped instead of
     * cutting a notch through it.
     */
    private static void markBackground(Bitmap bitmap, int x, int y) {
        final int pixel = bitmap.getPixel(x, y);
        if (pixel == BLACK || pixel == WHITE) {
            bitmap.setPixel(x, y, GRID);
        }
    }

    /** Counts glyph pixels inside a cell, excluding its one-pixel grey frame. */
    private static int inkPixels(Bitmap bitmap, Geometry geometry, int row, int col,
                                 int background) {
        final int x0 = Math.max(0, geometry.cellLeft(col) + 1);
        final int x1 = Math.min(geometry.width, geometry.cellRight(col) - 1);
        final int y0 = Math.max(0, geometry.rowTop(row) + 1);
        final int y1 = Math.min(geometry.height, geometry.rowBottom(row) - 1);
        if (x1 <= x0 || y1 <= y0) {
            return 0;
        }
        int ink = 0;
        final int[] pixels = new int[x1 - x0];
        for (int y = y0; y < y1; y++) {
            bitmap.getPixels(pixels, 0, pixels.length, x0, y, pixels.length, 1);
            for (int pixel : pixels) {
                if (pixel == GRID) {
                    continue;
                }
                if (pixel != background) {
                    ink++;
                }
            }
        }
        return ink;
    }

    /**
     * Returns the number of pixels that differ from the dominant colour in a
     * cell. Selection inversion can put a white or a black background behind
     * a glyph, so the selected pass cannot use a fixed background colour.
     * A cell containing only its background has zero varying pixels.
     */
    private static int nonUniformPixels(Bitmap bitmap, Geometry geometry, int row, int col) {
        final int x0 = Math.max(0, geometry.cellLeft(col) + 1);
        final int x1 = Math.min(geometry.width, geometry.cellRight(col) - 1);
        final int y0 = Math.max(0, geometry.rowTop(row) + 1);
        final int y1 = Math.min(geometry.height, geometry.rowBottom(row) - 1);
        if (x1 <= x0 || y1 <= y0) {
            return 0;
        }

        Map<Integer, Integer> histogram = new HashMap<>();
        final int[] pixels = new int[x1 - x0];
        int total = 0;
        for (int y = y0; y < y1; y++) {
            bitmap.getPixels(pixels, 0, pixels.length, x0, y, pixels.length, 1);
            for (int pixel : pixels) {
                if (pixel == GRID) {
                    continue;
                }
                Integer count = histogram.get(pixel);
                histogram.put(pixel, count == null ? 1 : count + 1);
                total++;
            }
        }
        int dominant = 0;
        for (int count : histogram.values()) {
            if (count > dominant) {
                dominant = count;
            }
        }
        return total - dominant;
    }

    private static void assertNoFailures(List<Failure> failures) {
        if (failures.isEmpty()) {
            return;
        }
        StringBuilder message = new StringBuilder();
        message.append(failures.size())
            .append(failures.size() == 1 ? " emoji cell failure:\n" : " emoji cell failures:\n");
        final int shown = Math.min(120, failures.size());
        for (int i = 0; i < shown; i++) {
            message.append(failures.get(i)).append('\n');
        }
        if (failures.size() > shown) {
            message.append("... ").append(failures.size() - shown).append(" more\n");
        }
        fail(message.toString());
    }
}
