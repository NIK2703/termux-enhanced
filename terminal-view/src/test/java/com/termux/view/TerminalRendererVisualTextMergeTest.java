package com.termux.view;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.termux.terminal.TextStyle;

import org.junit.Test;

/**
 * Unit tests for the P1 visual-grid text merge predicate.
 *
 * <p>The predicate is deliberately narrower than "same paint state": runs that need a canvas
 * transform or a special xfermode stay separate, and the cursor colour must match. Different
 * backgrounds are allowed because the visual background pre-pass has already painted them.</p>
 *
 * <p>B2 stores runs in one interleaved array; the helpers below address a field by its offset so
 * the test exercises the same layout the renderer uses.</p>
 */
public class TerminalRendererVisualTextMergeTest {

    private static final int STRIDE = TerminalRenderer.RUN_STRIDE;

    private static TerminalRenderer.VisualRunCacheEntry entry() {
        final TerminalRenderer.VisualRunCacheEntry entry =
                new TerminalRenderer.VisualRunCacheEntry();
        entry.ensureCapacity(4);
        return entry;
    }

    private static void setInt(TerminalRenderer.VisualRunCacheEntry entry, int index,
                               int field, int value) {
        entry.data[index * STRIDE + field] = value;
    }

    private static void setBool(TerminalRenderer.VisualRunCacheEntry entry, int index,
                                int field, boolean value) {
        setInt(entry, index, field, value ? 1 : 0);
    }

    private static void run(TerminalRenderer.VisualRunCacheEntry entry, int index,
                            int startChar, int charCount, int startColumn, int widthColumns,
                            int effect, int foreColor, int backColor, int cursorColor,
                            boolean minifont, boolean blockFill, boolean emojiCluster,
                            boolean fontWidthMismatch) {
        setInt(entry, index, TerminalRenderer.RUN_START_CHAR, startChar);
        setInt(entry, index, TerminalRenderer.RUN_CHAR_COUNT, charCount);
        setInt(entry, index, TerminalRenderer.RUN_START_COLUMN, startColumn);
        setInt(entry, index, TerminalRenderer.RUN_WIDTH_COLUMNS, widthColumns);
        setInt(entry, index, TerminalRenderer.RUN_TEXT_COLUMNS, widthColumns);
        setInt(entry, index, TerminalRenderer.RUN_MEASURED_WIDTH,
            Float.floatToRawIntBits(widthColumns * 10f));
        setInt(entry, index, TerminalRenderer.RUN_EFFECT, effect);
        setInt(entry, index, TerminalRenderer.RUN_FORE_COLOR, foreColor);
        setInt(entry, index, TerminalRenderer.RUN_BACK_COLOR, backColor);
        setInt(entry, index, TerminalRenderer.RUN_CURSOR_COLOR, cursorColor);
        setBool(entry, index, TerminalRenderer.RUN_MINIFONT, minifont);
        setBool(entry, index, TerminalRenderer.RUN_BLOCK_FILL, blockFill);
        setBool(entry, index, TerminalRenderer.RUN_EMOJI_CLUSTER, emojiCluster);
        setBool(entry, index, TerminalRenderer.RUN_FONT_WIDTH_MISMATCH, fontWidthMismatch);
    }

    private static void baseRun(TerminalRenderer.VisualRunCacheEntry entry) {
        run(entry, 0, 0, 3, 0, 3, 0, 0xFF112233, 0xFF000000, 0,
                false, false, false, false);
    }

    private static void nextRun(TerminalRenderer.VisualRunCacheEntry entry) {
        run(entry, 1, 3, 2, 3, 2, 0, 0xFF112233, 0xFF445566, 0,
                false, false, false, false);
    }

    private static boolean mergeable(TerminalRenderer.VisualRunCacheEntry entry) {
        return TerminalRenderer.canMergeVisualText(entry, 0, 1, 3, 3);
    }

    @Test
    public void adjacentTextRunsMergeAcrossDifferentBackgrounds() {
        final TerminalRenderer.VisualRunCacheEntry entry = entry();
        baseRun(entry);
        nextRun(entry);
        assertTrue(mergeable(entry));
    }

    @Test
    public void differentEffectsDoNotMerge() {
        final TerminalRenderer.VisualRunCacheEntry entry = entry();
        baseRun(entry);
        nextRun(entry);
        setInt(entry, 1, TerminalRenderer.RUN_EFFECT, TextStyle.CHARACTER_ATTRIBUTE_BOLD);
        assertFalse(mergeable(entry));
    }

    @Test
    public void differentForegroundsDoNotMerge() {
        final TerminalRenderer.VisualRunCacheEntry entry = entry();
        baseRun(entry);
        nextRun(entry);
        setInt(entry, 1, TerminalRenderer.RUN_FORE_COLOR, 0xFF000000);
        assertFalse(mergeable(entry));
    }

    @Test
    public void differentCursorColoursDoNotMerge() {
        final TerminalRenderer.VisualRunCacheEntry entry = entry();
        baseRun(entry);
        nextRun(entry);
        setInt(entry, 1, TerminalRenderer.RUN_CURSOR_COLOR, 0xFFABCDEF);
        assertFalse(mergeable(entry));
    }

    @Test
    public void minifontRunsDoNotMerge() {
        final TerminalRenderer.VisualRunCacheEntry entry = entry();
        baseRun(entry);
        nextRun(entry);
        setBool(entry, 1, TerminalRenderer.RUN_MINIFONT, true);
        assertFalse(mergeable(entry));
    }

    @Test
    public void blockFillRunsDoNotMerge() {
        final TerminalRenderer.VisualRunCacheEntry entry = entry();
        baseRun(entry);
        nextRun(entry);
        setBool(entry, 1, TerminalRenderer.RUN_BLOCK_FILL, true);
        assertFalse(mergeable(entry));
    }

    @Test
    public void emojiClustersDoNotMerge() {
        final TerminalRenderer.VisualRunCacheEntry entry = entry();
        baseRun(entry);
        nextRun(entry);
        setBool(entry, 1, TerminalRenderer.RUN_EMOJI_CLUSTER, true);
        assertFalse(mergeable(entry));
    }

    @Test
    public void widthMismatchRunsDoNotMerge() {
        final TerminalRenderer.VisualRunCacheEntry entry = entry();
        baseRun(entry);
        nextRun(entry);
        setBool(entry, 1, TerminalRenderer.RUN_FONT_WIDTH_MISMATCH, true);
        assertFalse(mergeable(entry));
    }

    @Test
    public void invisibleRunsDoNotMerge() {
        final TerminalRenderer.VisualRunCacheEntry entry = entry();
        baseRun(entry);
        nextRun(entry);
        setInt(entry, 1, TerminalRenderer.RUN_EFFECT,
            TextStyle.CHARACTER_ATTRIBUTE_INVISIBLE);
        assertFalse(mergeable(entry));
    }

    @Test
    public void nonContiguousCharRangesDoNotMerge() {
        final TerminalRenderer.VisualRunCacheEntry entry = entry();
        baseRun(entry);
        nextRun(entry);
        setInt(entry, 1, TerminalRenderer.RUN_START_CHAR, 4);
        assertFalse(mergeable(entry));
    }

    @Test
    public void nonContiguousColumnsDoNotMerge() {
        final TerminalRenderer.VisualRunCacheEntry entry = entry();
        baseRun(entry);
        nextRun(entry);
        setInt(entry, 1, TerminalRenderer.RUN_START_COLUMN, 4);
        assertFalse(mergeable(entry));
    }

    @Test
    public void emptyRunsDoNotMerge() {
        final TerminalRenderer.VisualRunCacheEntry entry = entry();
        baseRun(entry);
        nextRun(entry);
        setInt(entry, 1, TerminalRenderer.RUN_CHAR_COUNT, 0);
        assertFalse(mergeable(entry));
    }
}
