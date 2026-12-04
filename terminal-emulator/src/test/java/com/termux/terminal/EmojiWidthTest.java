package com.termux.terminal;

import junit.framework.TestCase;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

/**
 * Widths of complete emoji grapheme clusters.
 *
 * <p>The generated {@link EmojiWidthData} table answers the per-code-point
 * question. A terminal cell, however, belongs to the whole cluster: a keycap,
 * a flag, a variation-selector sequence and a ZWJ family each occupy one
 * two-cell slot. These tests pin both halves and the row layout the emulator
 * derives from them.</p>
 *
 * <p>The ranges and cases are adapted from VTE's
 * {@code src/unicode-width-test.cc}; the sequence expectations follow the
 * terminal rules described in {@link EmojiWidth}.</p>
 */
public class EmojiWidthTest extends TerminalTestCase {

    private static void assertCluster(String text, int expectedWidth) {
        char[] chars = text.toCharArray();
        assertEquals("clusterEnd " + text, chars.length,
            EmojiWidth.clusterEnd(chars, 0, chars.length));
        assertEquals("clusterWidth " + text, expectedWidth,
            EmojiWidth.clusterWidth(chars, 0, chars.length));
        assertEquals("clusterWidthAtEnd " + text, expectedWidth,
            EmojiWidth.clusterWidthAtEnd(chars, 0, chars.length));
    }

    private static int widthOf(String text) {
        char[] chars = text.toCharArray();
        int width = 0;
        for (int i = 0; i < chars.length; ) {
            width += EmojiWidth.clusterWidth(chars, i, chars.length);
            i = EmojiWidth.clusterEnd(chars, i, chars.length);
        }
        return width;
    }

    /**
     * Every code point Unicode classifies as emoji or as an emoji component
     * must have a concrete generated width. This is the Java counterpart of
     * VTE's full-range table check: it catches an emoji added to the property
     * data but left out of the width table.
     */
    public void testEveryEmojiCodePointHasConcreteWidth() {
        int count = 0;
        for (int codePoint = 0; codePoint <= Character.MAX_CODE_POINT; codePoint++) {
            if (!EmojiWidthData.isEmoji(codePoint)
                    && !EmojiWidthData.isEmojiComponent(codePoint)) {
                continue;
            }
            final int generated = EmojiWidthData.width(codePoint);
            assertTrue("missing generated width for U+" + Integer.toHexString(codePoint),
                generated >= 0 && generated <= 2);
            assertEquals("WcWidth disagrees for U+" + Integer.toHexString(codePoint),
                generated, WcWidth.width(codePoint));
            count++;
        }
        assertTrue("expected the full Unicode emoji table, got " + count, count > 1500);
    }

    /** VTE-style spot checks for single code points whose width must not drift. */
    public void testSingleCodePointWidths() {
        assertEquals(1, WcWidth.width('A'));
        assertEquals(2, WcWidth.width(0x231A)); // WATCH
        assertEquals(2, WcWidth.width(0x1F428)); // KOALA
        assertEquals(2, WcWidth.width(0x1F51F)); // KEYCAP TEN
        assertEquals(0, WcWidth.width(0x0302)); // COMBINING CIRCUMFLEX ACCENT
        assertEquals(0, WcWidth.width(0xFE0F)); // VARIATION SELECTOR-16
        assertEquals(0, WcWidth.width(0x20E3)); // COMBINING ENCLOSING KEYCAP
        for (int codePoint = 0x1F3FB; codePoint <= 0x1F3FF; codePoint++) {
            assertEquals(0, WcWidth.width(codePoint)); // skin-tone modifiers
        }
    }

    public void testNewerEmojiSurvivesRuntimeUnassignedCheck() {
        // MELTING FACE was added in Unicode 14. Java 17 (Unicode 13) reports it
        // as UNASSIGNED, but the generated Unicode 15.1 table knows its width.
        withTerminalSized(4, 1).enterString("\uD83E\uDEE0");
        assertLineIs(0, "\uD83E\uDEE0  ");
        assertEquals(2, mTerminal.getCursorCol());
        assertEquals(2, mTerminal.getLineOrBlank(0).getClusterWidth(0));
    }

    public void testKeycapSequencesAreTwoCells() {
        String[] keycaps = {
            "0\uFE0F\u20E3", "1\uFE0F\u20E3", "9\uFE0F\u20E3",
            "#\uFE0F\u20E3", "*\uFE0F\u20E3",
            // Compact emoji tables often omit VS16.
            "0\u20E3", "1\u20E3", "#\u20E3", "*\u20E3",
        };
        for (String keycap : keycaps) assertCluster(keycap, 2);

        assertEquals(1, widthOf("0"));
        assertEquals(4, widthOf("1\uFE0F\u20E3" + "0\uFE0F\u20E3"));
    }

    public void testVariationSelectorsChooseEmojiOrTextPresentation() {
        assertCluster("\u2764\uFE0F", 2); // heart + VS16
        assertCluster("\u2764\uFE0E", 1); // heart + VS15
        assertCluster("\u2764", 1);       // text-default without a selector
        assertCluster("\u2600\uFE0F", 2); // sun + VS16
        assertCluster("\u2600\uFE0E", 1); // sun + VS15
        assertCluster("\u2764\uFE0F\u200D\u2764\uFE0F", 2); // two joined hearts

        // These are emoji-presentation by default. VS15 must still ask for
        // text presentation and make them one cell instead of keeping the
        // two-cell default and stretching a text glyph across the slot.
        assertCluster("\u231A", 2);       // watch, default emoji presentation
        assertCluster("\u231A\uFE0F", 2); // watch + VS16
        assertCluster("\u231A\uFE0E", 1); // watch + VS15
        assertCluster("\u23E9\uFE0E", 1); // fast-forward + VS15
        assertCluster("\u26A1\uFE0E", 1); // high voltage + VS15
        assertCluster("\u2705\uFE0E", 1); // check mark button + VS15
        assertCluster("\u2B50\uFE0E", 1); // star + VS15

        // VS15 is not a general width-1 escape. This emoji-only code point has
        // no official text variation sequence, so the selector does nothing.
        assertCluster("\uD83D\uDE00\uFE0E", 2); // grinning face + VS15
    }

    /**
     * Every sequence in Unicode's emoji-variation-sequences.txt must follow
     * the requested presentation: VS15 is one cell, VS16 is two. This is the
     * exhaustive counterpart to the spot checks above; without it the earlier
     * tests only covered text-default symbols such as heart and sun, whose
     * one-cell width masked the missing VS15 handling for emoji-presentation
     * symbols such as watch and fast-forward.
     */
    public void testEveryOfficialVariationSequenceUsesRequestedWidth() throws IOException {
        final InputStream stream = getClass().getResourceAsStream(
            "/emoji-variation-sequences.txt");
        assertNotNull("missing emoji variation test data", stream);

        int count = 0;
        int textCount = 0;
        final StringBuilder textLine = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                final int comment = line.indexOf('#');
                if (comment >= 0) line = line.substring(0, comment);
                line = line.trim();
                if (line.isEmpty()) continue;

                final String[] fields = line.split(";", 2);
                final String[] codePoints = fields[0].trim().split("\\s+");
                assertEquals("bad variation line: " + line, 2, codePoints.length);
                final int base = Integer.parseInt(codePoints[0], 16);
                final int selector = Integer.parseInt(codePoints[1], 16);
                final String sequence = new String(Character.toChars(base))
                    + new String(Character.toChars(selector));

                if (selector == 0xFE0E) {
                    assertCluster(sequence, 1);
                    textLine.append(sequence);
                    textCount++;
                } else {
                    assertEquals("unexpected selector in " + line, 0xFE0F, selector);
                    assertCluster(sequence, 2);
                }
                count++;
            }
        }
        assertTrue("expected the full variation-sequence table, got " + count,
            count >= 700);

        // Stream every one-cell variation sequence through the emulator in one
        // row. This exercises the base-then-selector path, including the
        // cursor/row shrink when a wide emoji-presentation base arrives before
        // its VS15. A fresh terminal avoids any history from the width checks.
        withTerminalSized(textCount + 1, 1).enterString(textLine.toString());
        assertEquals(textCount, mTerminal.getCursorCol());
    }

    public void testTextPresentationSymbolUsesOneCellInTerminalRow() {
        withTerminalSized(8, 1).enterString("\u231A\uFE0E\u231A\uFE0F");

        final TerminalRow row = mTerminal.getLineOrBlank(0);
        assertEquals(1, row.getClusterWidth(0));
        assertEquals(2, row.getClusterWidth(1));
        assertEquals(3, mTerminal.getCursorCol());
    }

    public void testTextPresentationShrinkAtRightEdgeDoesNotWrapEarly() {
        withTerminalSized(4, 1).enterString("ab\u231A\uFE0Eb");

        assertLineIs(0, "ab\u231A\uFE0Eb");
        assertEquals(3, mTerminal.getCursorCol());
    }

    public void testTextPresentationClusterAtRightEdgeSurvivesResize() {
        // Reflow sees a one-cell cluster (⌚︎) but its first code point is the
        // two-cell ⌚. Writing the base first at the last column used to throw
        // "Cannot put wide character in last column" during a resize.
        withTerminalSized(5, 2).enterString("abc\u231A\uFE0E");
        assertLineIs(0, "abc\u231A\uFE0E ");
        // Move the cursor off the row so reflow trims its trailing blank cell.
        enterString("\033[2;1H");

        resize(4, 2);
        assertLineIs(0, "abc\u231A\uFE0E");
        assertEquals(1, mTerminal.getLineOrBlank(0).getClusterWidth(3));

        // Rotating back must keep the same one-cell cluster intact.
        resize(5, 2);
        assertLineIs(0, "abc\u231A\uFE0E ");
        assertEquals(1, mTerminal.getLineOrBlank(0).getClusterWidth(3));
    }

    public void testWideningClusterNextToSupplementaryEmojiPreservesRowWidth() {
        withTerminalSized(20, 1);
        final TerminalBuffer screen = mTerminal.getScreen();
        // Heart is one cell, then a supplementary emoji owns the next two
        // columns. Appending VS16 widens the heart to two cells and consumes
        // only the emoji's first cell; its second cell must remain as a blank.
        screen.setChar(5, 0, 0x2764, 0L);
        screen.setChar(6, 0, 0x1F600, 0L);
        screen.setChar(5, 0, 0xFE0F, 0L);

        final TerminalRow row = mTerminal.getLineOrBlank(0);
        assertEquals(20, row.getSpaceUsed());
        assertEquals(2, row.getClusterWidth(5));
        assertEquals(1, row.getClusterWidth(7));
        assertInvariants();
    }

    public void testFlagsAndRegionalIndicators() {
        assertCluster("\uD83C\uDDF7", 1); // lone regional indicator R
        assertCluster("\uD83C\uDDF7\uD83C\uDDFA", 2); // RU flag
        assertEquals(3, widthOf("\uD83C\uDDF7\uD83C\uDDFA\uD83C\uDDF8"));
    }

    public void testSkinToneModifiersJoinTheBase() {
        assertCluster("\uD83D\uDC4D\uD83C\uDFFD", 2); // thumbs up + medium tone
        assertCluster("\u270C\uD83C\uDFFF", 2); // victory hand + dark tone
        assertCluster("\uD83E\uDEF1\uD83C\uDFFB\u200D\uD83E\uDEF2\uD83C\uDFFD", 2);
    }

    public void testZwjSequencesAreOneTwoCellCluster() {
        assertCluster("\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67", 2); // family
        assertCluster("\uD83D\uDC69\u200D\uD83D\uDCBB", 2); // woman technologist
        assertCluster("\uD83C\uDFF3\uFE0F\u200D\uD83C\uDF08", 2); // rainbow flag
        assertCluster("\uD83D\uDC41\uFE0F\u200D\uD83D\uDDE8\uFE0F", 2); // eye in speech bubble

        // A joiner with no target stays in the preceding cluster but does not
        // pull an ordinary following character into it.
        char[] dangling = {'a', '\u200D', 'b'};
        assertEquals(2, EmojiWidth.clusterEnd(dangling, 0, dangling.length));
        assertEquals(1, EmojiWidth.clusterWidth(dangling, 0, dangling.length));
        assertEquals(2, widthOf(new String(dangling)));
    }

    public void testEmojiTagSequenceIsOneTwoCellCluster() {
        StringBuilder flag = new StringBuilder("\uD83C\uDFF4"); // black flag
        int[] tags = {0xE0067, 0xE0062, 0xE0065, 0xE006E, 0xE0067, 0xE007F};
        for (int tag : tags) flag.appendCodePoint(tag);
        assertCluster(flag.toString(), 2);
    }

    public void testSequenceAtRightMarginWrapsAsOneCluster() {
        withTerminalSized(4, 2).enterString("abc\u2764\uFE0F");

        assertLineIs(0, "abc ");
        assertTrue("the completed row must be marked as wrapped",
            mTerminal.getScreen().getLineWrap(0));
        assertEquals(1, mTerminal.getCursorRow());
        assertEquals(2, mTerminal.getCursorCol());
        TerminalRow next = mTerminal.getLineOrBlank(1);
        assertEquals(2, next.getClusterWidth(0));
        assertEquals(next.findStartOfColumn(0), next.findStartOfColumn(1));
    }

    public void testResizeOfZwjClusterAtRightEdgeDoesNotOverrunColumnStyles() {
        StringBuilder line = new StringBuilder();
        for (int i = 0; i < 35; i++) line.append("😀");
        line.append("👨‍👩‍👧"); // 35 * 2 + 2 = 72 columns
        withTerminalSized(72, 2).enterString(line.toString());
        assertEquals(72, mTerminal.getScreen().mColumns);

        // Regression for a crash in TerminalBuffer.resize(): the ZWJ family's
        // inner code points each report width 2, but the cluster owns only two
        // cells. Reflow must advance by the cluster width, not per code point.
        resize(73, 2);
        resize(72, 2);
        assertInvariants();
    }

    public void testEmulatorPlacesSequencesInTwoCellSlots() {
        withTerminalSized(20, 2).enterString(
            "0\uFE0F\u20E3 1\uFE0F\u20E3 \uD83C\uDDF7\uD83C\uDDFA "
                + "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67 \u270C\uD83C\uDFFF");

        TerminalRow row = mTerminal.getLineOrBlank(0);
        assertEquals(2, row.getClusterWidth(0));
        assertEquals(2, row.getClusterWidth(3));
        assertEquals(2, row.getClusterWidth(6));
        assertEquals(2, row.getClusterWidth(9));
        assertEquals(2, row.getClusterWidth(12));
        assertEquals(1, row.getClusterWidth(2));
        assertEquals(1, row.getClusterWidth(14));
        assertEquals(14, mTerminal.getCursorCol());
        assertEquals(0, mTerminal.getCursorRow());

        // Both cells of a two-cell cluster resolve to the same owning char.
        assertEquals(row.findStartOfColumn(0), row.findStartOfColumn(1));
        assertEquals(row.findStartOfColumn(6), row.findStartOfColumn(7));
        assertEquals(row.findStartOfColumn(9), row.findStartOfColumn(10));
    }
}
