package com.termux.terminal;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Full Unicode 15.1 emoji sequence audit.
 *
 * <p>The compact resource is derived from Unicode's {@code emoji-test.txt}.
 * Every fully-qualified or minimally-qualified sequence must be consumed as
 * one cluster and occupy exactly two cells. Unqualified single code points are
 * text-presentation bases without VS16 and are deliberately skipped.</p>
 */
public class EmojiSequenceAuditTest extends TerminalTestCase {

    private static List<String> loadQualifiedSequences() throws Exception {
        final List<String> sequences = new ArrayList<>();
        try (InputStream input = EmojiSequenceAuditTest.class
                .getResourceAsStream("/emoji-test-15.1.txt")) {
            if (input == null) throw new AssertionError("emoji-test-15.1.txt is missing from test resources");
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(input, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.isEmpty() || line.charAt(0) == '#') continue;
                    final int semicolon = line.indexOf(';');
                    if (semicolon < 0) continue;
                    final String status = line.substring(semicolon + 1).trim();
                    // Unqualified entries are text-presentation bases without
                    // VS16; they are deliberately one cell. Component entries
                    // are zero-width building blocks, not standalone emoji.
                    if (!status.equals("fully-qualified")
                            && !status.equals("minimally-qualified")) {
                        continue;
                    }
                    final String[] fields = line.substring(0, semicolon).trim().split("\\s+");
                    final StringBuilder text = new StringBuilder();
                    for (String field : fields) {
                        if (!field.isEmpty()) text.appendCodePoint(Integer.parseInt(field, 16));
                    }
                    sequences.add(text.toString());
                }
            }
        }
        return sequences;
    }

    public void testEveryUnicodeEmojiSequenceIsOneTwoCellCluster() throws Exception {
        final List<String> sequences = loadQualifiedSequences();
        final List<String> failures = new ArrayList<>();
        for (String sequence : sequences) {
            final char[] chars = sequence.toCharArray();
            final int end = EmojiWidth.clusterEnd(chars, 0, chars.length);
            final int width = EmojiWidth.clusterWidth(chars, 0, chars.length);
            if (end != chars.length || width != 2) {
                if (failures.size() < 40) {
                    failures.add(String.format("%s end=%d/%d width=%d",
                        sequence.codePoints()
                            .mapToObj(codePoint -> String.format("%04X", codePoint))
                            .reduce((a, b) -> a + " " + b).orElse(""),
                        end, chars.length, width));
                }
            }
        }
        assertTrue("checked only " + sequences.size(), sequences.size() > 4000);
        assertTrue("sequence failures " + failures.size() + ": " + failures,
            failures.isEmpty());
    }

    /**
     * The width logic and the emulator must agree for every standard sequence,
     * not only cluster width2. Lay every sequence out in a wide grid, one row
     * at a time, and verify that both cells resolve to the same owning char and
     * the next sequence starts two columns later.
     */
    public void testEmulatorLaysOutEveryUnicodeEmojiSequenceInTwoCells() throws Exception {
        final List<String> sequences = loadQualifiedSequences();
        final int perRow = 30;
        final int columns = perRow * 3; // two cells plus one separating space
        final int rows = (sequences.size() + perRow - 1) / perRow + 1;
        withTerminalSized(columns, rows);

        final StringBuilder text = new StringBuilder();
        for (int i = 0; i < sequences.size(); i++) {
            text.append(sequences.get(i));
            if (i % perRow != perRow - 1 && i != sequences.size() - 1) {
                text.append(' ');
            }
            if (i % perRow == perRow - 1) text.append("\r\n");
        }
        final byte[] bytes = text.toString().getBytes(StandardCharsets.UTF_8);
        mTerminal.append(bytes, bytes.length);

        for (int i = 0; i < sequences.size(); i++) {
            final int rowIndex = i / perRow;
            final int column = (i % perRow) * 3;
            final TerminalRow row = mTerminal.getLineOrBlank(rowIndex);
            assertEquals("sequence " + i + " at row " + rowIndex + " column " + column,
                2, row.getClusterWidth(column));
            assertEquals("sequence " + i + " second cell owner",
                row.findStartOfColumn(column), row.findStartOfColumn(column + 1));
        }
        assertInvariants();
    }
}
