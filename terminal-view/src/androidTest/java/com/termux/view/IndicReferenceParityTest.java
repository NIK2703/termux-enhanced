package com.termux.view;

import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalNotification;
import com.termux.terminal.TerminalRow;
import com.termux.terminal.TerminalSession;
import com.termux.terminal.TerminalSessionClient;
import com.termux.terminal.TerminalSessionIO;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Differential test bench for Devanagari and Bengali rendering.
 *
 * <p>Both sides of the comparison are the real terminal implementations:</p>
 * <ul>
 *   <li>the live implementation of this checkout ({@code com.termux.terminal} and
 *       {@code com.termux.view});</li>
 *   <li>the implementation of commit {@code 6e9ca22}, compiled into the androidTest APK under
 *       {@code com.termux.terminal.reference} and {@code com.termux.view.reference} by the
 *       {@code generateIndicReferenceSources} Gradle task, straight from git.</li>
 * </ul>
 *
 * <p>The test bench feeds the same terminal stream to both emulators and then checks:</p>
 * <ol>
 *   <li>every assigned code point of the Devanagari (U+0900..U+097F) and Bengali
 *       (U+0980..U+09FF) blocks is actually printed into the test terminal;</li>
 *   <li>the final terminal state matches the reference: row text, wrap positions, the column of
 *       every whitespace-delimited token, the used columns of every row, the cursor, and the
 *       per-cell display width against the reference {@code WcWidth} sum of the cell's code
 *       points;</li>
 *   <li>what both renderers actually draw matches the final terminal state: every text draw
 *       starts at a cell boundary of its row, covers whole cells only (no split clusters), lands
 *       on the grid column of its first cell, and every non-blank cell is drawn.</li>
 * </ol>
 *
 * <p>Any divergence is collected and reported with the row, column, symbol and code point, and
 * the test fails.</p>
 */
@RunWith(AndroidJUnit4.class)
public final class IndicReferenceParityTest {

    private static final String TAG = "IndicReferenceParity";
    private static final String MARKER = "END-OF-INDIC-CORPUS";
    private static final long MARKER_TIMEOUT_MILLIS = 180000L;

    private static final int TEXT_SIZE = 16;
    private static final int COLUMNS = 48;
    private static final int ROWS = 160;
    private static final int WRAP_COLUMNS = 24;
    private static final int WRAP_ROWS = 64;
    private static final int TRANSCRIPT_ROWS = 2000;

    private static final int DEVANAGARI_START = 0x0900;
    private static final int DEVANAGARI_END = 0x097F;
    private static final int BENGALI_START = 0x0980;
    private static final int BENGALI_END = 0x09FF;

    // Representative vowel signs and virama/hasanta per script for the letter x mark matrix.
    private static final int[] DEV_MARKS = {0x093E, 0x093F, 0x0940, 0x0941, 0x094D};
    private static final int[] BEN_MARKS = {0x09BE, 0x09BF, 0x09C0, 0x09C1, 0x09CD};

    // ------------------------------------------------------------------------------------------
    // Test bench
    // ------------------------------------------------------------------------------------------

    private static final class Bench {
        TerminalSession session;
        TerminalEmulator current;
        com.termux.terminal.reference.TerminalEmulator reference;
        Paint metrics;
        int columns;
        int rows;

        void close() {
            if (session != null) {
                session.finishIfRunning();
                session = null;
            }
        }
    }

    private static final class NoOpSessionClient implements TerminalSessionClient {
        @Override public void onTextChanged(@NonNull TerminalSession changedSession) {}
        @Override public void onTitleChanged(@NonNull TerminalSession changedSession) {}
        @Override public void onSessionFinished(@NonNull TerminalSession finishedSession) {}
        @Override public void onCopyTextToClipboard(@NonNull TerminalSession session, String text) {}
        @Override public void onPasteTextFromClipboard(@Nullable TerminalSession session) {}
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

    private static final class NoOpSessionIO implements TerminalSessionIO {
        @Override public void write(byte[] data, int offset, int count) {}
        @Override public void onResize(int columns, int rows, int cellWidth, int cellHeight) {}
        @Override public void onClose() {}
    }

    private static final class ReferenceSink extends com.termux.terminal.reference.TerminalOutput {
        @Override public void write(byte[] data, int offset, int count) {}
        @Override public void titleChanged(String oldTitle, String newTitle) {}
        @Override public void onCopyTextToClipboard(String text) {}
        @Override public void onPasteTextFromClipboard() {}
        @Override public void onBell() {}
        @Override public void onNotification(
            com.termux.terminal.reference.TerminalNotification notification) {}
        @Override public void onColorsChanged() {}
    }

    private static <T> T onMain(java.util.concurrent.Callable<T> callable) {
        final AtomicReference<T> result = new AtomicReference<>();
        final AtomicReference<Exception> error = new AtomicReference<>();
        InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
            try {
                result.set(callable.call());
            } catch (Exception e) {
                error.set(e);
            }
        });
        Exception failure = error.get();
        if (failure instanceof RuntimeException) throw (RuntimeException) failure;
        if (failure != null) throw new RuntimeException(failure);
        return result.get();
    }

    private static Bench createBench() {
        return createBench(COLUMNS, ROWS);
    }

    private static Bench createBench(int columns, int rows) {
        final Bench bench = new Bench();
        bench.columns = columns;
        bench.rows = rows;
        bench.metrics = new Paint();
        bench.metrics.setTypeface(Typeface.MONOSPACE);
        bench.metrics.setTextSize(TEXT_SIZE);
        final int cellWidth = Math.max(1, Math.round(bench.metrics.measureText("X")));
        final int cellHeight = Math.max(1, (int) Math.ceil(bench.metrics.getFontSpacing()));

        InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
            TerminalSession session = new TerminalSession(
                TRANSCRIPT_ROWS, new NoOpSessionClient(), new NoOpSessionIO());
            session.initializeTerminalBackend(columns, rows, cellWidth, cellHeight);
            bench.session = session;
            bench.current = session.getEmulator();
        });
        if (bench.current == null) {
            fail("current terminal emulator was not initialized");
        }
        bench.reference = new com.termux.terminal.reference.TerminalEmulator(
            new ReferenceSink(), columns, rows, cellWidth, cellHeight, TRANSCRIPT_ROWS, null);
        bench.reference.setCursorBlinkingEnabled(false);
        bench.reference.setCursorBlinkState(false);
        return bench;
    }

    private static void feed(Bench bench, String text) {
        final byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
            bench.current.append(bytes, bytes.length);
        });
        bench.reference.append(bytes, bytes.length);
        waitForMarker(bench.current);
        InstrumentationRegistry.getInstrumentation().waitForIdleSync();
    }

    private static void waitForMarker(TerminalEmulator emulator) {
        final long deadline = SystemClock.uptimeMillis() + MARKER_TIMEOUT_MILLIS;
        while (SystemClock.uptimeMillis() < deadline) {
            InstrumentationRegistry.getInstrumentation().waitForIdleSync();
            Boolean present = onMain(() -> {
                if (emulator.getPublishedSnapshot() == null) return Boolean.FALSE;
                for (int row = 0; row < emulator.mRows; row++) {
                    TerminalRow line = emulator.getScreen().getLineOrBlank(row);
                    int used = Math.min(line.getSpaceUsed(), line.mText.length);
                    if (new String(line.mText, 0, used).contains(MARKER)) return Boolean.TRUE;
                }
                return Boolean.FALSE;
            });
            if (Boolean.TRUE.equals(present)) return;
            SystemClock.sleep(25);
        }
        final String state = onMain(() -> {
            final StringBuilder dump = new StringBuilder();
            dump.append("rows=").append(emulator.mRows)
                .append(" activeTranscript=").append(emulator.getActiveTranscriptRows())
                .append(" cursor=(").append(emulator.getCursorCol()).append(',')
                .append(emulator.getCursorRow()).append(')');
            for (int row = 0; row < emulator.mRows; row++) {
                TerminalRow line = emulator.getScreen().getLineOrBlank(row);
                int used = Math.min(line.getSpaceUsed(), line.mText.length);
                String text = new String(line.mText, 0, used);
                if (!text.trim().isEmpty()) {
                    dump.append("\nrow ").append(row).append(": ").append(text);
                }
            }
            return dump.toString();
        });
        Log.i(TAG, "marker timeout state: " + state);
        fail("marker '" + MARKER + "' was not printed into the terminal within "
            + (MARKER_TIMEOUT_MILLIS / 1000L) + " seconds");
    }

    // ------------------------------------------------------------------------------------------
    // Corpus: every assigned Devanagari and Bengali code point, plus cluster matrices
    // ------------------------------------------------------------------------------------------

    private static boolean isCombiningMark(int cp) {
        switch (Character.getType(cp)) {
            case Character.NON_SPACING_MARK:
            case Character.COMBINING_SPACING_MARK:
            case Character.ENCLOSING_MARK:
                return true;
            default:
                return false;
        }
    }

    private static boolean isAssigned(int cp) {
        return Character.getType(cp) != Character.UNASSIGNED;
    }

    private static void appendWrappedItems(List<String> lines, String label, List<String> items) {
        final int itemsPerLine = 8;
        for (int i = 0; i < items.size(); i += itemsPerLine) {
            StringBuilder line = new StringBuilder();
            if (i == 0) {
                line.append(label).append(' ');
            }
            for (int j = i; j < Math.min(items.size(), i + itemsPerLine); j++) {
                if (j > i) line.append(' ');
                line.append(items.get(j));
            }
            lines.add(line.toString());
        }
    }

    private static List<String> corpusLines() {
        final List<String> lines = new ArrayList<>();

        for (int[] block : new int[][]{
            {DEVANAGARI_START, DEVANAGARI_END},
            {BENGALI_START, BENGALI_END}}) {
            final boolean devanagari = block[0] == DEVANAGARI_START;
            final String label = devanagari ? "DEV" : "BEN";
            final int baseLetter = devanagari ? 0x0915 : 0x0995; // क / ক
            final int virama = devanagari ? 0x094D : 0x09CD;
            final int[] matras = devanagari ? DEV_MARKS : BEN_MARKS;

            final List<String> baseItems = new ArrayList<>();
            final List<String> markItems = new ArrayList<>();
            final List<String> markAfterSpaceItems = new ArrayList<>();
            final List<Integer> letters = new ArrayList<>();
            for (int cp = block[0]; cp <= block[1]; cp++) {
                if (!isAssigned(cp)) continue;
                final String symbol = new String(Character.toChars(cp));
                if (isCombiningMark(cp)) {
                    markItems.add(new String(Character.toChars(baseLetter)) + symbol);
                    markAfterSpaceItems.add(" " + symbol);
                } else {
                    baseItems.add(symbol);
                    if (Character.getType(cp) == Character.OTHER_LETTER) {
                        letters.add(cp);
                    }
                }
            }

            appendWrappedItems(lines, label + "-BASE", baseItems);
            appendWrappedItems(lines, label + "-MARK", markItems);
            appendWrappedItems(lines, label + "-SPACE-MARK", markAfterSpaceItems);

            // Every letter with every representative vowel sign / virama, then conjuncts.
            final List<String> matrix = new ArrayList<>();
            for (int cp : letters) {
                final String letter = new String(Character.toChars(cp));
                for (int mark : matras) {
                    matrix.add(letter + new String(Character.toChars(mark)));
                }
            }
            appendWrappedItems(lines, label + "-MATRIX", matrix);

            final List<String> conjuncts = new ArrayList<>();
            for (int cp : letters) {
                conjuncts.add(new String(Character.toChars(cp))
                    + new String(Character.toChars(virama))
                    + new String(Character.toChars(baseLetter)));
            }
            appendWrappedItems(lines, label + "-CONJUNCT", conjuncts);
        }

        lines.add("WORDS पिछली सूचना हिन्दी देवनागरी क्ष त्र ज्ञ श्र");
        lines.add("WORDS বাংলা ক্ষ জ্ঞ ত্র শ্রী সংস্কৃতি");
        lines.add("JOINED क्षत्रज्ञ বাংলা");
        lines.add(MARKER);
        return lines;
    }

    private static String corpusText(List<String> lines) {
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < lines.size(); i++) {
            if (i > 0) text.append("\r\n");
            text.append(lines.get(i));
        }
        return text.toString();
    }

    private static String repeat(String value, int count) {
        StringBuilder out = new StringBuilder(value.length() * count);
        for (int i = 0; i < count; i++) out.append(value);
        return out.toString();
    }

    /**
     * Long lines made only of base letters with vowel signs (one cell per cluster in both the
     * historical and the current model), so wrapping positions can be compared cell for cell.
     * Conjuncts are avoided here because their cluster boundaries legitimately differ while
     * their total column count agrees.
     */
    private static List<String> wrapLines() {
        final List<String> lines = new ArrayList<>();
        lines.add(repeat("कि", 36));
        lines.add(repeat("की ", 24));
        lines.add(repeat("कि की कु कू के कै को कौ कं कः ", 6));
        lines.add(repeat("কি", 36));
        lines.add(repeat("কী ", 24));
        lines.add(repeat("কি কী কু কূ কে কৈ কো কৌ কং কঃ ", 6));
        lines.add(repeat("कि", WRAP_COLUMNS));
        lines.add(repeat("কি", WRAP_COLUMNS));
        lines.add(repeat("कि", WRAP_COLUMNS + 1));
        lines.add(repeat("কি", WRAP_COLUMNS + 1));
        lines.add(repeat("क कि की कु कू के कै को कौ कं कः क़ ", 4));
        lines.add(repeat("ক কি কী কু কূ কে কৈ কো কৌ কং কঃ ", 4));
        lines.add(MARKER);
        return lines;
    }

    private static Set<Integer> assignedCodePoints() {
        final Set<Integer> cps = new LinkedHashSet<>();
        for (int start : new int[]{DEVANAGARI_START, BENGALI_START}) {
            final int end = start == DEVANAGARI_START ? DEVANAGARI_END : BENGALI_END;
            for (int cp = start; cp <= end; cp++) {
                if (isAssigned(cp)) cps.add(cp);
            }
        }
        return cps;
    }

    // ------------------------------------------------------------------------------------------
    // Terminal state extraction and comparison
    // ------------------------------------------------------------------------------------------

    private static final class CellView {
        final String text;
        final int width;
        final int column;
        final int startChar;
        boolean covered;

        CellView(String text, int width, int column, int startChar) {
            this.text = text;
            this.width = width;
            this.column = column;
            this.startChar = startChar;
        }
    }

    private static final class RowView {
        final List<CellView> cells = new ArrayList<>();
        String text = "";
        int usedColumns;
        List<Integer> tokenColumns = new ArrayList<>();

        boolean isBlank() {
            for (CellView cell : cells) {
                if (!isBlankText(cell.text)) return false;
            }
            return true;
        }
    }

    private static boolean isBlankText(String text) {
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) != ' ') return false;
        }
        return true;
    }

    private static int codePointCount(String text) {
        return text.codePointCount(0, text.length());
    }

    private static final class CursorView {
        final int column;
        final int row;
        final int transcriptRows;

        CursorView(int column, int row, int transcriptRows) {
            this.column = column;
            this.row = row;
            this.transcriptRows = transcriptRows;
        }
    }

    private static List<RowView> currentRows(TerminalEmulator emulator) {
        final int columns = emulator.mColumns;
        final List<RowView> out = new ArrayList<>();
        final int active = emulator.getActiveTranscriptRows();
        final int start = -active;
        for (int row = start; row < emulator.mRows; row++) {
            TerminalRow line = emulator.getScreen().getLineOrBlank(row);
            RowView view = new RowView();
            if (line != null && line.hasCellLayout()) {
                for (int c = 0; c < columns; ) {
                    int width = line.getCellDisplayWidth(c);
                    if (width <= 0) {
                        c++;
                        continue;
                    }
                    int startChar = line.getCellTextStart(c);
                    int length = line.getCellTextLength(c);
                    if (startChar < 0 || length <= 0 || startChar + length > line.mText.length) {
                        c += Math.max(1, width);
                        continue;
                    }
                    view.cells.add(new CellView(
                        new String(line.mText, startChar, length), width, c, startChar));
                    c += width;
                }
            } else if (line != null) {
                int used = line.getSpaceUsed();
                for (int c = 0; c < columns; ) {
                    int startChar = line.findStartOfColumn(c);
                    if (startChar >= used) break;
                    int c2 = c + 1;
                    while (c2 < columns && line.findStartOfColumn(c2) == startChar) c2++;
                    int next = Math.min(c2 < columns ? line.findStartOfColumn(c2) : used, used);
                    view.cells.add(new CellView(
                        new String(line.mText, startChar, Math.max(0, next - startChar)),
                        c2 - c, c, startChar));
                    c = c2;
                }
            }
            finishRowView(view);
            out.add(view);
        }
        return out;
    }

    private static List<RowView> referenceRows(
            com.termux.terminal.reference.TerminalEmulator emulator) {
        final int columns = emulator.mColumns;
        final List<RowView> out = new ArrayList<>();
        final int active = emulator.getScreen().getActiveTranscriptRows();
        for (int row = -active; row < emulator.mRows; row++) {
            com.termux.terminal.reference.TerminalRow line =
                emulator.getScreen().getLineOrBlank(row);
            RowView view = new RowView();
            int used = line.getSpaceUsed();
            for (int c = 0; c < columns; ) {
                int startChar = line.findStartOfColumn(c);
                if (startChar >= used) break;
                int c2 = c + 1;
                while (c2 < columns && line.findStartOfColumn(c2) == startChar) c2++;
                int next = Math.min(c2 < columns ? line.findStartOfColumn(c2) : used, used);
                view.cells.add(new CellView(
                    new String(line.mText, startChar, Math.max(0, next - startChar)),
                    c2 - c, c, startChar));
                c = c2;
            }
            finishRowView(view);
            out.add(view);
        }
        return out;
    }

    private static List<RowView> visibleRows(List<RowView> allRows, int activeTranscriptRows) {
        final int start = Math.min(Math.max(0, activeTranscriptRows), allRows.size());
        return new ArrayList<>(allRows.subList(start, allRows.size()));
    }

    private static void finishRowView(RowView view) {
        StringBuilder joined = new StringBuilder();
        int length = 0;
        for (CellView cell : view.cells) length += cell.text.length();
        int[] charColumn = new int[Math.max(1, length)];
        int charIndex = 0;
        int usedColumns = 0;
        for (CellView cell : view.cells) {
            for (int i = 0; i < cell.text.length(); i++) {
                charColumn[charIndex++] = cell.column;
            }
            if (!isBlankText(cell.text)) {
                usedColumns = Math.max(usedColumns, cell.column + cell.width);
            }
            joined.append(cell.text);
        }
        int end = joined.length();
        while (end > 0 && joined.charAt(end - 1) == ' ') end--;
        view.text = joined.substring(0, end);
        view.usedColumns = usedColumns;
        view.tokenColumns = new ArrayList<>();
        for (int i = 0; i < view.text.length(); i++) {
            boolean tokenStart = view.text.charAt(i) != ' '
                && (i == 0 || view.text.charAt(i - 1) == ' ');
            if (tokenStart && i < charColumn.length) {
                view.tokenColumns.add(charColumn[i]);
            }
        }
    }

    private static void validateCells(List<String> failures, int row, String side,
                                      List<CellView> cells) {
        for (CellView cell : cells) {
            if (cell.text.isEmpty()) continue;
            int first = cell.text.codePointAt(0);
            if (isCombiningMark(first)) {
                failures.add(String.format(Locale.US,
                    "row %d %s col %d: cell starts with combining mark %s ('%s')",
                    row, side, cell.column, codePointsOf(cell.text.substring(0,
                        Character.charCount(first))), cell.text));
            }
            int expectedWidth = 0;
            for (int i = 0; i < cell.text.length(); ) {
                int cp = cell.text.codePointAt(i);
                expectedWidth += com.termux.terminal.reference.WcWidth.width(cp);
                i += Character.charCount(cp);
            }
            if (expectedWidth != cell.width) {
                failures.add(String.format(Locale.US,
                    "row %d %s col %d: cell '%s' (%s) has width %d but reference WcWidth sum is %d",
                    row, side, cell.column, cell.text, codePointsOf(cell.text), cell.width,
                    expectedWidth));
            }
        }
    }

    private static CursorView currentCursor(TerminalEmulator emulator) {
        return new CursorView(emulator.getCursorCol(), emulator.getCursorRow(),
            emulator.getActiveTranscriptRows());
    }

    private static CursorView referenceCursor(
            com.termux.terminal.reference.TerminalEmulator emulator) {
        return new CursorView(emulator.getCursorCol(), emulator.getCursorRow(),
            emulator.getScreen().getActiveTranscriptRows());
    }

    private static String codePointsOf(String text) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            if (out.length() > 0) out.append(' ');
            out.append(String.format(Locale.US, "U+%04X", cp));
            i += Character.charCount(cp);
        }
        return out.toString();
    }

    private static void compareStates(List<String> failures, List<RowView> reference,
                                      List<RowView> current, CursorView referenceCursor,
                                      CursorView currentCursor) {
        if (reference.size() != current.size()) {
            failures.add("row count differs: reference=" + reference.size()
                + " current=" + current.size());
            return;
        }
        for (int r = 0; r < reference.size(); r++) {
            RowView ref = reference.get(r);
            RowView cur = current.get(r);
            if (!ref.text.equals(cur.text)) {
                failures.add(String.format(Locale.US,
                    "row %d text differs:\n  reference='%s' (%s)\n  current  ='%s' (%s)",
                    r, ref.text, codePointsOf(ref.text), cur.text, codePointsOf(cur.text)));
            }
            if (ref.usedColumns != cur.usedColumns) {
                failures.add(String.format(Locale.US,
                    "row %d used columns differs: reference=%d current=%d text='%s'",
                    r, ref.usedColumns, cur.usedColumns, cur.text));
            }
            if (!ref.tokenColumns.equals(cur.tokenColumns)) {
                failures.add(String.format(Locale.US,
                    "row %d token columns differ: reference=%s current=%s text='%s'",
                    r, ref.tokenColumns, cur.tokenColumns, cur.text));
            }
            validateCells(failures, r, "current", cur.cells);
            validateCells(failures, r, "reference", ref.cells);
        }
        if (referenceCursor.transcriptRows != currentCursor.transcriptRows) {
            failures.add("transcript rows differ: reference=" + referenceCursor.transcriptRows
                + " current=" + currentCursor.transcriptRows);
        }
        if (referenceCursor.column != currentCursor.column
                || referenceCursor.row != currentCursor.row) {
            failures.add(String.format(Locale.US,
                "cursor differs: reference=(col %d, row %d) current=(col %d, row %d)",
                referenceCursor.column, referenceCursor.row,
                currentCursor.column, currentCursor.row));
        }
    }

    // ------------------------------------------------------------------------------------------
    // Rendering capture and comparison with the terminal state
    // ------------------------------------------------------------------------------------------

    private static final class TextDraw {
        final String text;
        final float x;
        final float y;
        final float gridX;
        final float gridY;
        final float drawnWidth;

        TextDraw(String text, float x, float y, float gridX, float gridY, float drawnWidth) {
            this.text = text;
            this.x = x;
            this.y = y;
            this.gridX = gridX;
            this.gridY = gridY;
            this.drawnWidth = drawnWidth;
        }
    }

    private static final class RecordingCanvas extends Canvas {
        final List<TextDraw> draws = new ArrayList<>();
        private final Matrix matrix = new Matrix();
        private final float[] point = new float[2];

        RecordingCanvas(Bitmap bitmap) {
            super(bitmap);
        }

        private void record(String text, float x, float y, float drawnWidth) {
            getMatrix(matrix);
            point[0] = x;
            point[1] = y;
            matrix.mapPoints(point);
            draws.add(new TextDraw(text, x, y, point[0], point[1], drawnWidth));
        }

        private static float measureRun(CharSequence text, int start, int end,
                                        int contextStart, int contextEnd, boolean isRtl,
                                        Paint paint) {
            if (start >= end) return 0f;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                return paint.getRunAdvance(text, start, end, contextStart, contextEnd, isRtl,
                    end);
            }
            return paint.measureText(text, start, end);
        }

        private static float measureRun(char[] text, int index, int count, int contextIndex,
                                        int contextCount, boolean isRtl, Paint paint) {
            if (count <= 0) return 0f;
            final int end = index + count;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                return paint.getRunAdvance(text, index, end, contextIndex,
                    contextIndex + contextCount, isRtl, end);
            }
            return paint.measureText(text, index, count);
        }

        @Override
        public void drawText(char[] text, int index, int count, float x, float y, Paint paint) {
            record(new String(text, index, count), x, y,
                paint.measureText(text, index, count));
        }

        @Override
        public void drawText(String text, int start, int end, float x, float y, Paint paint) {
            record(text.substring(start, end), x, y, paint.measureText(text, start, end));
        }

        @Override
        public void drawText(String text, float x, float y, Paint paint) {
            record(text, x, y, paint.measureText(text));
        }

        @Override
        public void drawText(CharSequence text, int start, int end, float x, float y,
                             Paint paint) {
            record(text.subSequence(start, end).toString(), x, y,
                paint.measureText(text, start, end));
        }

        @Override
        public void drawTextRun(char[] text, int index, int count, int contextIndex,
                                int contextCount, float x, float y, boolean isRtl,
                                Paint paint) {
            record(new String(text, index, count), x, y,
                measureRun(text, index, count, contextIndex, contextCount, isRtl, paint));
        }

        @Override
        public void drawTextRun(CharSequence text, int start, int end, int contextStart,
                                int contextEnd, float x, float y, boolean isRtl, Paint paint) {
            record(text.subSequence(start, end).toString(), x, y,
                measureRun(text, start, end, contextStart, contextEnd, isRtl, paint));
        }
    }

    private static List<TextDraw> renderCurrent(Bench bench, TerminalRenderer renderer,
                                                int viewWidth, float topInset) {
        final int height = Math.max(4, renderer.getFontLineSpacing() * bench.rows);
        final Bitmap bitmap = Bitmap.createBitmap(viewWidth, height, Bitmap.Config.ARGB_8888);
        final RecordingCanvas canvas = new RecordingCanvas(bitmap);
        InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
            renderer.render(bench.current, canvas, 0, -1, -1, -1, -1,
                0f, -topInset, viewWidth, null, true);
        });
        bitmap.recycle();
        return canvas.draws;
    }

    private static List<TextDraw> renderCurrentVisualGrid(Bench bench, TerminalRenderer renderer,
                                                          int naturalViewWidth, float topInset,
                                                          float scaleX, float scaleY) {
        final int width = Math.max(1, (int) Math.ceil(naturalViewWidth * scaleX));
        final int height = Math.max(4, (int) Math.ceil(
            renderer.getFontLineSpacing() * bench.rows * scaleY));
        final Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        final RecordingCanvas canvas = new RecordingCanvas(bitmap);
        InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
            renderer.render(bench.current, canvas, 0, -1, -1, -1, -1,
                0f, -topInset, naturalViewWidth, null, true, false,
                scaleX, scaleY, true);
        });
        bitmap.recycle();
        return canvas.draws;
    }

    private static List<TextDraw> renderReference(Bench bench,
            com.termux.view.reference.TerminalRenderer renderer, int viewWidth, float topInset) {
        final int height = Math.max(4, renderer.getFontLineSpacing() * bench.rows);
        final Bitmap bitmap = Bitmap.createBitmap(viewWidth, height, Bitmap.Config.ARGB_8888);
        final RecordingCanvas canvas = new RecordingCanvas(bitmap);
        renderer.render(bench.reference, canvas, 0, -1, -1, -1, -1,
            0f, -topInset, viewWidth, null, true);
        bitmap.recycle();
        return canvas.draws;
    }

    private static boolean startsWithCombiningMark(String text) {
        return !text.isEmpty() && isCombiningMark(text.codePointAt(0));
    }

    private static void verifyDraws(String side, List<String> failures, List<RowView> rows,
                                    List<TextDraw> draws, float cellWidthPx,
                                    boolean boundaryStart) {
        final float tolerance = Math.max(0.5f, cellWidthPx * 0.05f);
        int rowIndex = 0;
        int cellIndex = 0;
        for (TextDraw draw : draws) {
            if (draw.text.isEmpty()) continue;
            boolean matched = false;
            int matchRow = -1;
            int matchStartCell = -1;
            int matchEndCell = -1;
            while (rowIndex < rows.size()) {
                RowView row = rows.get(rowIndex);
                int startCell = Math.max(cellIndex, 0);
                if (startCell < row.cells.size()) {
                    final int[] firstCell = {-1};
                    int end = matchCells(row, startCell, draw.text, firstCell);
                    if (end > startCell && firstCell[0] >= 0) {
                        matchRow = rowIndex;
                        matchStartCell = firstCell[0];
                        matchEndCell = end;
                        matched = true;
                        break;
                    }
                }
                rowIndex++;
                cellIndex = 0;
            }
            if (!matched) {
                failures.add(String.format(Locale.US,
                    "%s: draw '%s' (%s) at x=%.2f does not match whole cells of any row"
                        + " starting at row %d col %d",
                    side, draw.text, codePointsOf(draw.text), draw.gridX, rowIndex, cellIndex));
                continue;
            }
            RowView row = rows.get(matchRow);
            CellView first = row.cells.get(matchStartCell);
            final float expectedX = first.column * cellWidthPx;
            final float cellRight = (first.column + first.width) * cellWidthPx;
            if (boundaryStart) {
                if (Math.abs(draw.gridX - expectedX) > tolerance) {
                    failures.add(String.format(Locale.US,
                        "%s: row %d draw '%s' starts at x=%.2f, expected cell column %d at x=%.2f",
                        side, matchRow, draw.text, draw.gridX, first.column, expectedX));
                }
            } else if (draw.gridX > cellRight + tolerance) {
                failures.add(String.format(Locale.US,
                    "%s: row %d draw '%s' starts at x=%.2f outside cell column %d span [%.2f, %.2f]",
                    side, matchRow, draw.text, draw.gridX, first.column,
                    expectedX, cellRight));
            } else if (draw.gridX < expectedX - tolerance) {
                // Visual-grid clusters narrower than their glyph run are centred in the span:
                // x = spanLeft + (span - naturalWidth) / 2, so a wide glyph may start left of
                // the cell boundary while its centre still sits on the span centre.
                final float expectedCenter = expectedX + first.width * cellWidthPx * 0.5f;
                final float drawnCenter = draw.gridX + draw.drawnWidth * 0.5f;
                if (Math.abs(drawnCenter - expectedCenter) > tolerance) {
                    failures.add(String.format(Locale.US,
                        "%s: row %d draw '%s' starts at x=%.2f left of cell column %d span"
                            + " [%.2f, %.2f] and its centre %.2f is not centred in the span"
                            + " (expected %.2f)",
                        side, matchRow, draw.text, draw.gridX, first.column,
                        expectedX, cellRight, drawnCenter, expectedCenter));
                }
            }
            if (startsWithCombiningMark(draw.text)) {
                failures.add(String.format(Locale.US,
                    "%s: row %d draw '%s' (%s) starts with a combining mark",
                    side, matchRow, draw.text, codePointsOf(draw.text)));
            }
            for (int c = matchStartCell; c < matchEndCell; c++) {
                row.cells.get(c).covered = true;
            }
            rowIndex = matchRow;
            cellIndex = matchEndCell;
        }
        for (int r = 0; r < rows.size(); r++) {
            RowView row = rows.get(r);
            for (CellView cell : row.cells) {
                if (!isBlankText(cell.text) && !cell.covered) {
                    failures.add(String.format(Locale.US,
                        "%s: row %d col %d cell '%s' (%s) was not drawn",
                        side, r, cell.column, cell.text, codePointsOf(cell.text)));
                }
            }
        }
    }

    /**
     * Matches {@code drawText} against consecutive cells starting at {@code startCell}; blank
     * cells may be skipped by the renderer, all other cell text must be consumed whole.
     */
    private static int matchCells(RowView row, int startCell, String drawText,
                                  int[] firstCell) {
        int cell = startCell;
        int position = 0;
        int lastMatched = -1;
        while (cell < row.cells.size() && position < drawText.length()) {
            CellView current = row.cells.get(cell);
            if (current.text.isEmpty()) {
                cell++;
                continue;
            }
            if (drawText.startsWith(current.text, position)) {
                if (position == 0) firstCell[0] = cell;
                position += current.text.length();
                cell++;
                lastMatched = cell;
            } else if (isBlankText(current.text)) {
                cell++;
            } else {
                break;
            }
        }
        return position == drawText.length() ? lastMatched : -1;
    }

    // ------------------------------------------------------------------------------------------
    // Tests
    // ------------------------------------------------------------------------------------------

    @Test
    public void corpusPrintsEveryHindiAndBengaliSymbolIntoTheTerminal() {
        final List<String> lines = corpusLines();
        final Set<Integer> assigned = assignedCodePoints();
        final Set<Integer> inCorpus = new LinkedHashSet<>();
        for (String line : lines) {
            for (int i = 0; i < line.length(); ) {
                int cp = line.codePointAt(i);
                if (assigned.contains(cp)) inCorpus.add(cp);
                i += Character.charCount(cp);
            }
        }
        final List<String> missing = new ArrayList<>();
        for (int cp : assigned) {
            if (!inCorpus.contains(cp)) {
                missing.add(String.format(Locale.US, "U+%04X", cp));
            }
        }
        assertTrue("corpus is missing assigned code points: " + missing, missing.isEmpty());

        for (String line : lines) Log.i(TAG, "corpus: " + line);

        final Bench bench = createBench();
        try {
            feed(bench, corpusText(lines));
            final List<RowView> rows = onMain(() -> currentRows(bench.current));
            final StringBuilder shown = new StringBuilder();
            for (RowView row : rows) shown.append(row.text).append('\n');
            final String terminalText = shown.toString();
            final List<String> notShown = new ArrayList<>();
            for (int cp : assigned) {
                if (terminalText.indexOf(new String(Character.toChars(cp))) < 0) {
                    notShown.add(String.format(Locale.US, "U+%04X", cp));
                }
            }
            failIfAny("terminal does not show every Hindi/Bengali symbol", notShown);
        } finally {
            bench.close();
        }
    }

    @Test
    public void terminalStateMatchesSixNineCa22Reference() {
        final Bench bench = createBench();
        try {
            feed(bench, corpusText(corpusLines()));

            final List<RowView> current = onMain(() -> currentRows(bench.current));
            final CursorView currentCursor = onMain(() -> currentCursor(bench.current));
            final List<RowView> reference = referenceRows(bench.reference);
            final CursorView referenceCursor = referenceCursor(bench.reference);

            final List<String> failures = new ArrayList<>();
            compareStates(failures, reference, current, referenceCursor, currentCursor);
            failOnDivergences("terminal state diverges from 6e9ca22", failures);
        } finally {
            bench.close();
        }
    }

    @Test
    public void renderingMatchesTerminalStateAndSixNineCa22Reference() {
        final Bench bench = createBench();
        try {
            feed(bench, corpusText(corpusLines()));

            final TerminalRenderer currentRenderer =
                new TerminalRenderer(TEXT_SIZE, Typeface.MONOSPACE);
            final com.termux.view.reference.TerminalRenderer referenceRenderer =
                new com.termux.view.reference.TerminalRenderer(TEXT_SIZE, Typeface.MONOSPACE);
            final float fontWidth = currentRenderer.getFontWidth();
            final int viewWidth = Math.max(1, (int) Math.ceil(COLUMNS * fontWidth));
            final float topInset = (float) (int) Math.ceil(bench.metrics.getFontSpacing())
                + (float) (int) Math.ceil(bench.metrics.ascent());

            final List<TextDraw> currentDraws =
                renderCurrent(bench, currentRenderer, viewWidth, topInset);
            final List<TextDraw> referenceDraws =
                renderReference(bench, referenceRenderer, viewWidth, topInset);

            final List<RowView> currentRowViews = onMain(() -> visibleRows(
                currentRows(bench.current), bench.current.getActiveTranscriptRows()));
            final List<RowView> referenceRowViews = visibleRows(
                referenceRows(bench.reference),
                bench.reference.getScreen().getActiveTranscriptRows());

            final List<String> failures = new ArrayList<>();
            verifyDraws("current", failures, currentRowViews, currentDraws, fontWidth, true);
            verifyDraws("reference", failures, referenceRowViews, referenceDraws,
                referenceRenderer.getFontWidth(), true);
            verifySameDrawnText(failures, "ordinary", referenceDraws, currentDraws);
            failOnDivergences("rendering diverges from terminal state or 6e9ca22", failures);
        } finally {
            bench.close();
        }
    }

    @Test
    public void wrappedCorpusMatchesSixNineCa22Reference() {
        final Bench bench = createBench(WRAP_COLUMNS, WRAP_ROWS);
        try {
            feed(bench, corpusText(wrapLines()));

            final List<RowView> current = onMain(() -> currentRows(bench.current));
            final CursorView currentCursor = onMain(() -> currentCursor(bench.current));
            final List<RowView> reference = referenceRows(bench.reference);
            final CursorView referenceCursor = referenceCursor(bench.reference);

            final List<String> failures = new ArrayList<>();
            compareStates(failures, reference, current, referenceCursor, currentCursor);
            failOnDivergences("wrapped terminal state diverges from 6e9ca22", failures);
        } finally {
            bench.close();
        }
    }

    @Test
    public void wrappedCorpusRenderingMatchesTerminalStateAndSixNineCa22Reference() {
        final Bench bench = createBench(WRAP_COLUMNS, WRAP_ROWS);
        try {
            feed(bench, corpusText(wrapLines()));

            final TerminalRenderer currentRenderer =
                new TerminalRenderer(TEXT_SIZE, Typeface.MONOSPACE);
            final com.termux.view.reference.TerminalRenderer referenceRenderer =
                new com.termux.view.reference.TerminalRenderer(TEXT_SIZE, Typeface.MONOSPACE);
            final float fontWidth = currentRenderer.getFontWidth();
            final int viewWidth = Math.max(1, (int) Math.ceil(WRAP_COLUMNS * fontWidth));
            final float topInset = (float) (int) Math.ceil(bench.metrics.getFontSpacing())
                + (float) (int) Math.ceil(bench.metrics.ascent());

            final List<TextDraw> currentDraws =
                renderCurrent(bench, currentRenderer, viewWidth, topInset);
            final List<TextDraw> referenceDraws =
                renderReference(bench, referenceRenderer, viewWidth, topInset);
            final List<RowView> currentRowViews = onMain(() -> visibleRows(
                currentRows(bench.current), bench.current.getActiveTranscriptRows()));
            final List<RowView> referenceRowViews = visibleRows(
                referenceRows(bench.reference),
                bench.reference.getScreen().getActiveTranscriptRows());

            final List<String> failures = new ArrayList<>();
            verifyDraws("wrapped current", failures, currentRowViews, currentDraws,
                fontWidth, true);
            verifyDraws("wrapped reference", failures, referenceRowViews, referenceDraws,
                referenceRenderer.getFontWidth(), true);
            verifySameDrawnText(failures, "wrapped", referenceDraws, currentDraws);
            failOnDivergences("wrapped rendering diverges from terminal state or 6e9ca22",
                failures);
        } finally {
            bench.close();
        }
    }

    @Test
    public void visualGridRenderingMatchesTerminalState() {
        final Bench bench = createBench(WRAP_COLUMNS, WRAP_ROWS);
        try {
            feed(bench, corpusText(wrapLines()));

            final TerminalRenderer metricsRenderer =
                new TerminalRenderer(TEXT_SIZE, Typeface.MONOSPACE);
            final Paint measurePaint = new Paint();
            measurePaint.setTypeface(Typeface.MONOSPACE);
            measurePaint.setAntiAlias(true);
            measurePaint.setTextSize(TEXT_SIZE);
            final float fontWidth = metricsRenderer.getFontWidth();
            final int lineSpacing = metricsRenderer.getFontLineSpacing();
            final float ascent = (float) Math.ceil(measurePaint.ascent());
            // The explicit-grid constructor with a caller Paint disables the ASCII shaped-glyph
            // cache (Canvas.drawGlyphs would hide those text draws from RecordingCanvas) while
            // keeping exactly the metrics of the full-screen renderer.
            final TerminalRenderer renderer = new TerminalRenderer((float) TEXT_SIZE,
                Typeface.MONOSPACE, fontWidth, lineSpacing, ascent, new Paint());
            final int naturalViewWidth = Math.max(1, (int) Math.ceil(WRAP_COLUMNS * fontWidth));
            final float topInset = lineSpacing + ascent;
            final float scaleX = 2f;
            final float scaleY = 2f;

            final List<TextDraw> draws = renderCurrentVisualGrid(
                bench, renderer, naturalViewWidth, topInset, scaleX, scaleY);
            final List<RowView> rows = onMain(() -> visibleRows(
                currentRows(bench.current), bench.current.getActiveTranscriptRows()));

            final List<String> failures = new ArrayList<>();
            verifyDraws("visual-grid current", failures, rows, draws,
                fontWidth * scaleX, false);
            failOnDivergences("visual-grid rendering does not match terminal cells", failures);
        } finally {
            bench.close();
        }
    }

    private static void verifySameDrawnText(List<String> failures, String label,
                                            List<TextDraw> referenceDraws,
                                            List<TextDraw> currentDraws) {
        final StringBuilder referenceDrawn = new StringBuilder();
        for (TextDraw draw : referenceDraws) referenceDrawn.append(draw.text);
        final StringBuilder currentDrawn = new StringBuilder();
        for (TextDraw draw : currentDraws) currentDrawn.append(draw.text);
        final String referenceText = stripSpaces(referenceDrawn.toString());
        final String currentText = stripSpaces(currentDrawn.toString());
        if (!referenceText.equals(currentText)) {
            failures.add(label + " drawn text differs from the 6e9ca22 renderer:\n"
                + "  reference=" + preview(referenceText) + "\n"
                + "  current  =" + preview(currentText));
        }
    }

    private static void failOnDivergences(String message, List<String> failures) {
        if (failures.isEmpty()) return;
        final StringBuilder report = new StringBuilder();
        report.append(failures.size()).append(" divergence(s): ").append(message).append('\n');
        for (int i = 0; i < Math.min(60, failures.size()); i++) {
            report.append(failures.get(i)).append('\n');
        }
        if (failures.size() > 60) {
            report.append("... and ").append(failures.size() - 60).append(" more\n");
        }
        fail(report.toString());
    }

    private static String stripSpaces(String text) {
        return text.replace(" ", "");
    }

    private static String preview(String text) {
        return text.length() <= 400 ? text : text.substring(0, 400) + "...";
    }

    private static void failIfAny(String message, List<String> items) {
        if (!items.isEmpty()) {
            fail(message + ": " + items);
        }
    }
}
