package com.termux.terminal;

import java.util.Arrays;

/**
 * A circular buffer of {@link TerminalRow}:s which keeps notes about what is visible on a logical screen and the scroll
 * history.
 * <p>
 * See {@link #externalToInternalRow(int)} for how to map from logical screen rows to array indices.
 */
public final class TerminalBuffer {

    TerminalRow[] mLines;
    /** The length of {@link #mLines}. */
    int mTotalRows;
    /** The number of rows and columns visible on the screen. */
    int mScreenRows;
    int mColumns;
    /** The number of rows kept in history. */
    private int mActiveTranscriptRows = 0;
    /** The index in the circular buffer where the visible screen starts. */
    private int mScreenFirstRow = 0;

    // ── Dirty-row tracking for partial redraws ────────────────────────────────────────────
    // E2: one bit per *internal* (ring) row instead of an external-coordinate range.
    //
    // scrollDownOneLine() does not rewrite the rows in the screen window — it only advances
    // mScreenFirstRow, i.e. changes which internal row an external coordinate points at. Tracking
    // external rows would force every scroll to declare the whole buffer dirty, which is what made
    // each output line cost a full frame. An internal row keeps its identity across a scroll, so it
    // stays precise and scrollDownOneLine() only marks the single row it actually rewrites (the
    // newly revealed one).
    //
    // The dirty set alone does not decide full-vs-partial: when the visible window moves (live
    // bottom, wheel, fling, snap) every pixel changes although no row is dirty — that is the view's
    // content-anchor check, see TerminalView.repaintAfterUpdate().
    private long[] mDirtyRows;
    private boolean mAnyRowDirty;
    /** Forces a complete repaint: set on construction, resize, partial scrolls, buffer switches. */
    private boolean mAllDirty = true;

    /** Shared read-only blank row returned by {@link #getLineOrBlank(int)} for never-written lines. */
    private TerminalRow mBlankRow;
    private int mBlankRowColumns = -1;
    private long mBlankRowStyle = -1;

    /**
     * Style for lazily materialized rows (see {@link #allocateFullLineIfNecessary(int)}) and the
     * shared blank row: cells the program has <em>never written</em>, so they carry the scheme's
     * default attributes.
     * <p>
     * Deliberately not refreshed from the current style in
     * {@link #resize(int, int, int, int[], long, boolean)}: that leaks the attribute active at the
     * resize into every blank cell, so a full-screen program ending on a reverse-video status line
     * paints the empty area black. Cells the program <em>erased</em> are the exception and keep
     * that SGR — hence {@code currentStyle} in resize's clear()/scrollDownOneLine() calls.
     * <p>
     * It must never be left at 0: style 0 decodes to palette index 0 for <em>both</em> the
     * foreground and the background, so freshly allocated rows would render as black glyphs on black
     * background rectangles instead of the scheme's default colors.
     */
    private long mDefaultStyle = TextStyle.NORMAL;

    /** Mark a single external row as needing a repaint. */
    public void markRowDirty(int externalRow) {
        if (mAllDirty) {
            return;
        }
        // Defensive: callers may hold a row index from before the last resize — the view's
        // "previous cursor row" is the realistic one (mLastCursorRow can still be 47 when a
        // rotation cut the screen to 24 rows). externalToInternalRow() *throws* out of range,
        // and a stale index denotes a row that no longer exists, i.e. nothing to repaint — so
        // ignore it instead of turning a rotation into a crash.
        if (externalRow < -mActiveTranscriptRows || externalRow > mScreenRows) {
            return;
        }
        markInternalRowDirty(externalToInternalRow(externalRow));
    }

    /**
     * E1/E2: mark a ring slot dirty. This is the only mark {@link #scrollDownOneLine(int, int, long)}
     * needs for a full-screen scroll — the one row it clears. Everything else in the window merely
     * moved, and movement is handled by the view's content anchor, not by the dirty set.
     */
    public void markInternalRowDirty(int internalRow) {
        if (mAllDirty || mDirtyRows == null) {
            return;
        }
        if (internalRow < 0 || internalRow >= mTotalRows) {
            return;
        }
        setDirtyBit(internalRow, true);
    }

    private void setDirtyBit(int internalRow, boolean dirty) {
        final int word = internalRow >>> 6;
        final long mask = 1L << (internalRow & 63);
        if (dirty) {
            mDirtyRows[word] |= mask;
            mAnyRowDirty = true;
        } else {
            mDirtyRows[word] &= ~mask;
        }
    }

    private boolean isDirtyBitSet(int internalRow) {
        return (mDirtyRows[internalRow >>> 6] & (1L << (internalRow & 63))) != 0L;
    }

    /** E2: has the content of this external row changed since it was last drawn? */
    public boolean isRowDirty(int externalRow) {
        if (mAllDirty) {
            return true;
        }
        if (!mAnyRowDirty) {
            return false;
        }
        final int internalRow = externalToInternalRow(externalRow);
        if (internalRow < 0 || internalRow >= mTotalRows) {
            return false;
        }
        return isDirtyBitSet(internalRow);
    }

    /**
     * E2: drop the dirty bit of one external row, once it has actually been drawn.
     *
     * <p>Rows that were dirty but not visible keep their bit: the emulator can write to a screen
     * row while the user is scrolled away, and that row must still be repainted when it scrolls
     * back into view. Clearing per drawn row (instead of dropping the whole state up-front, as
     * the view used to do) is what makes that work.</p>
     */
    public void clearRowDirty(int externalRow) {
        if (mAllDirty || mDirtyRows == null) {
            return;
        }
        final int internalRow = externalToInternalRow(externalRow);
        if (internalRow < 0 || internalRow >= mTotalRows) {
            return;
        }
        setDirtyBit(internalRow, false);
    }

    /** Force a complete repaint of this buffer on the next frame. */
    public void markAllDirty() {
        if (mAllDirty) {
            return;
        }
        mAllDirty = true;
        mAnyRowDirty = false;
        if (mDirtyRows != null) {
            java.util.Arrays.fill(mDirtyRows, 0L);
        }
    }

    public boolean isAllDirty() {
        return mAllDirty;
    }

    /**
     * Reset dirty tracking once the pending repaint has been drawn.
     *
     * <p>Callers: only {@code TerminalRenderer.render()}, after the pixels are on the canvas. The
     * dirty set is read *during* {@code onDraw()}, so it must not be cleared when the repaint is
     * scheduled — only when it has happened.</p>
     */
    public void clearDirtyState() {
        mAllDirty = false;
        mAnyRowDirty = false;
        if (mDirtyRows != null) {
            java.util.Arrays.fill(mDirtyRows, 0L);
        }
    }

    /**
     * Create a transcript screen.
     *
     * @param columns    the width of the screen in characters.
     * @param totalRows  the height of the entire text area, in rows of text.
     * @param screenRows the height of just the screen, not including the transcript that holds lines that have scrolled off
     *                   the top of the screen.
     */
    public TerminalBuffer(int columns, int totalRows, int screenRows) {
        mColumns = columns;
        mTotalRows = totalRows;
        mScreenRows = screenRows;
        mLines = new TerminalRow[totalRows];
        mDirtyRows = new long[(totalRows + 63) >>> 6];

        blockSet(0, 0, columns, screenRows, ' ', TextStyle.NORMAL);
    }

    public String getTranscriptText() {
        return getSelectedText(0, -getActiveTranscriptRows(), mColumns, mScreenRows).trim();
    }

    public String getTranscriptTextWithoutJoinedLines() {
        return getSelectedText(0, -getActiveTranscriptRows(), mColumns, mScreenRows, false).trim();
    }

    public String getTranscriptTextWithFullLinesJoined() {
        return getSelectedText(0, -getActiveTranscriptRows(), mColumns, mScreenRows, true, true).trim();
    }

    public String getSelectedText(int selX1, int selY1, int selX2, int selY2) {
        return getSelectedText(selX1, selY1, selX2, selY2, true);
    }

    public String getSelectedText(int selX1, int selY1, int selX2, int selY2, boolean joinBackLines) {
        return getSelectedText(selX1, selY1, selX2, selY2, joinBackLines, false);
    }

    public String getSelectedText(int selX1, int selY1, int selX2, int selY2, boolean joinBackLines, boolean joinFullLines) {
        final StringBuilder builder = new StringBuilder();
        final int firstRow = Math.max(selY1, -getActiveTranscriptRows());
        final int lastRow = Math.min(selY2, mScreenRows - 1);

        for (int row = firstRow; row <= lastRow; row++) {
            appendSelectedRow(builder, row, selX1, selY1, selX2, selY2, joinBackLines,
                    joinFullLines);
        }
        return builder.toString();
    }

    private void appendSelectedRow(StringBuilder builder, int row, int selX1, int selY1,
            int selX2, int selY2, boolean joinBackLines, boolean joinFullLines) {
        final int columns = mColumns;
        final int x1 = (row == selY1) ? selX1 : 0;
        final int x2 = selectionEndColumn(row, selY2, selX2, columns);
        final TerminalRow lineObject = getLineOrBlank(row);
        final int x1Index = lineObject.findStartOfColumn(x1);
        final int x2Index = selectionEndIndex(lineObject, x1Index, x2);
        final char[] line = lineObject.mText;
        final boolean rowLineWrap = getLineWrap(row);
        final int lastPrintingCharIndex = lastPrintingCharIndex(line, x1Index, x2Index,
                rowLineWrap && x2 == columns);

        final int len = lastPrintingCharIndex - x1Index + 1;
        if (lastPrintingCharIndex != -1 && len > 0)
        {
            builder.append(line, x1Index, len);
        }

        if (shouldJoinSelectedRow(row, x2Index, lastPrintingCharIndex, rowLineWrap, selY2,
                joinBackLines, joinFullLines)) {
            builder.append('\n');
        }
    }

    private static int selectionEndColumn(int row, int selY2, int selX2, int columns) {
        if (row != selY2) {
            return columns;
        }
        final int x2 = selX2 + 1;
        return x2 > columns ? columns : x2;
    }

    private int selectionEndIndex(TerminalRow lineObject, int x1Index, int x2) {
        final int x2Index = (x2 < mColumns)
                ? lineObject.findStartOfColumn(x2) : lineObject.getSpaceUsed();
        if (x2Index != x1Index) {
            return x2Index;
        }
        // Selected the start of a wide character.
        return lineObject.findStartOfColumn(x2 + 1);
    }

    private static int lastPrintingCharIndex(char[] line, int x1Index, int x2Index,
            boolean fillsWidth) {
        if (fillsWidth) {
            // If the line was wrapped, we shouldn't lose trailing space:
            return x2Index - 1;
        }
        int lastPrintingCharIndex = -1;
        for (int i = x1Index; i < x2Index; ++i) {
            if (line[i] != ' ') {
                lastPrintingCharIndex = i;
            }
        }
        return lastPrintingCharIndex;
    }

    private boolean shouldJoinSelectedRow(int row, int x2Index, int lastPrintingCharIndex,
            boolean rowLineWrap, int selY2, boolean joinBackLines, boolean joinFullLines) {
        final boolean lineFillsWidth = lastPrintingCharIndex == x2Index - 1;
        final boolean joinAllowed = (!joinBackLines || !rowLineWrap)
                && (!joinFullLines || !lineFillsWidth);
        final boolean rowAllowed = row < selY2 && row < mScreenRows - 1;
        return joinAllowed && rowAllowed;
    }

    public String getWordAtLocation(int x, int y) {
        // Set y1 and y2 to the lines where the wrapped line starts and ends.
        // I.e. if a line that is wrapped to 3 lines starts at line 4, and this
        // is called with y=5, then y1 would be set to 4 and y2 would be set to 6.
        int y1 = y;
        int y2 = y;
        while (y1 > 0 && !getSelectedText(0, y1 - 1, mColumns, y, true, true).contains("\n")) {
            y1--;
        }
        while (y2 < mScreenRows && !getSelectedText(0, y, mColumns, y2 + 1, true, true).contains("\n")) {
            y2++;
        }

        // Get the text for the whole wrapped line
        String text = getSelectedText(0, y1, mColumns, y2, true, true);
        // The index of x in text
        int textOffset = (y - y1) * mColumns + x;

        if (textOffset >= text.length()) {
          // The click was to the right of the last word on the line, so
          // there's no word to return
          return "";
        }

        // Set x1 and x2 to the indices of the last space before x and the
        // first space after x in text respectively
        int x1 = text.lastIndexOf(' ', textOffset);
        int x2 = text.indexOf(' ', textOffset);
        if (x2 == -1) {
            x2 = text.length();
        }

        if (x1 == x2) {
          // The click was on a space, so there's no word to return
          return "";
        }
        return text.substring(x1 + 1, x2);
    }

    public int getActiveTranscriptRows() {
        return mActiveTranscriptRows;
    }

    public int getActiveRows() {
        return mActiveTranscriptRows + mScreenRows;
    }

    /**
     * Convert a row value from the public external coordinate system to our internal private coordinate system.
     *
     * <pre>
     * - External coordinate system: -mActiveTranscriptRows to mScreenRows-1, with the screen being 0..mScreenRows-1.
     * - Internal coordinate system: the mScreenRows lines starting at mScreenFirstRow comprise the screen, while the
     *   mActiveTranscriptRows lines ending at mScreenFirstRow-1 form the transcript (as a circular buffer).
     *
     * External ↔ Internal:
     *
     * [ ...                            ]     [ ...                                     ]
     * [ -mActiveTranscriptRows         ]     [ mScreenFirstRow - mActiveTranscriptRows ]
     * [ ...                            ]     [ ...                                     ]
     * [ 0 (visible screen starts here) ]  ↔  [ mScreenFirstRow                         ]
     * [ ...                            ]     [ ...                                     ]
     * [ mScreenRows-1                  ]     [ mScreenFirstRow + mScreenRows-1         ]
     * </pre>
     *
     * @param externalRow a row in the external coordinate system.
     * @return The row corresponding to the input argument in the private coordinate system.
     */
    public int externalToInternalRow(int externalRow) {
        if (externalRow < -mActiveTranscriptRows || externalRow > mScreenRows)
        {
            throw new IllegalArgumentException("extRow=" + externalRow + ", mScreenRows=" + mScreenRows + ", mActiveTranscriptRows=" + mActiveTranscriptRows);
        }
        final int internalRow = mScreenFirstRow + externalRow;
        return (internalRow < 0) ? (mTotalRows + internalRow) : (internalRow % mTotalRows);
    }

    /**
     * Note: {@link #setLineWrap(int)} / {@link #clearLineWrap(int)} intentionally do NOT mark the
     * row dirty. {@code mLineWrap} only affects text extraction ({@link #getSelectedText(int, int, int, int)}),
     * never the rendered pixels, and the row's cells are always (re)written via {@link #setChar(int, int, int, long)}
     * at the same time, which does mark it. If the renderer ever starts drawing based on wrap state,
     * these methods must start calling {@link #markRowDirty(int)}.
     */
    public void setLineWrap(int row) {
        // A3: allocate-if-necessary so lazy (null) transcript rows never NPE.
        allocateFullLineIfNecessary(externalToInternalRow(row)).mLineWrap = true;
    }

    public boolean getLineWrap(int row) {
        // A3: a never-written (null) row has no wrap.
        final TerminalRow line = mLines[externalToInternalRow(row)];
        return line != null && line.mLineWrap;
    }

    public void clearLineWrap(int row) {
        // A3: a never-written (null) row has no wrap to clear.
        final TerminalRow line = mLines[externalToInternalRow(row)];
        if (line != null) {
            line.mLineWrap = false;
        }
    }

    /**
     * Resize the screen which this transcript backs. Currently, this only works if the number of columns does not
     * change or the rows expand (that is, it only works when shrinking the number of rows).
     *
     * @param newColumns The number of columns the screen should have.
     * @param newRows    The number of rows the screen should have.
     * @param cursor     An int[2] containing the (column, row) cursor location.
     */
    public void resize(int newColumns, int newRows, int newTotalRows, int[] cursor, long currentStyle, boolean altScreen) {
        // E2: the dirty set is indexed by internal (ring) row, so it has to be resized together
        // with the ring — and before the re-flow below, which calls scrollDownOneLine().
        mDirtyRows = new long[(newTotalRows + 63) >>> 6];
        mAnyRowDirty = false;

        // newRows > mTotalRows should not normally happen since mTotalRows is TRANSCRIPT_ROWS (10000):
        if (newColumns == mColumns && newRows <= mTotalRows) {
            // Fast resize where just the rows changed.
            int shiftDownOfTopRow = mScreenRows - newRows;
            if (shiftDownOfTopRow > 0 && shiftDownOfTopRow < mScreenRows) {
                // Shrinking. Check if we can skip blank rows at bottom below cursor.
                for (int i = mScreenRows - 1; i > 0; i--) {
                    if (cursor[1] >= i) {
                        break;
                    }
                    int r = externalToInternalRow(i);
                    if (mLines[r] == null || mLines[r].isBlank()) {
                        if (--shiftDownOfTopRow == 0) {
                            break;
                        }
                    }
                }
            } else if (shiftDownOfTopRow < 0) {
                // Negative shift down = expanding. Only move screen up if there is transcript to show:
                int actualShift = Math.max(shiftDownOfTopRow, -mActiveTranscriptRows);
                if (shiftDownOfTopRow != actualShift) {
                    // The new lines revealed by the resizing are not all from the transcript. Blank the below ones.
                    for (int i = 0; i < actualShift - shiftDownOfTopRow; i++)
                    {
                        allocateFullLineIfNecessary((mScreenFirstRow + mScreenRows + i) % mTotalRows).clear(currentStyle);
                    }
                    shiftDownOfTopRow = actualShift;
                }
            }
            mScreenFirstRow += shiftDownOfTopRow;
            mScreenFirstRow = (mScreenFirstRow < 0) ? (mScreenFirstRow + mTotalRows) : (mScreenFirstRow % mTotalRows);
            mTotalRows = newTotalRows;
            mActiveTranscriptRows = altScreen ? 0 : Math.max(0, mActiveTranscriptRows + shiftDownOfTopRow);
            cursor[1] -= shiftDownOfTopRow;
            mScreenRows = newRows;
        } else {
            // Copy away old state and update new:
            TerminalRow[] oldLines = mLines;
            // A3: do NOT eagerly allocate every transcript row (up to 50000). Leave the array slots
            // null and let setChar/allocateFullLineIfNecessary/getLineOrBlank materialize only the
            // rows that are actually written — the same lazy pattern the constructor already uses via
            // blockSet→setChar. This avoids ~1.8–45 MB of garbage (and a GC pause) on every
            // orientation change / font switch, while all direct mLines readers above are null-safe.
            mLines = new TerminalRow[newTotalRows];

            final int oldActiveTranscriptRows = mActiveTranscriptRows;
            final int oldScreenFirstRow = mScreenFirstRow;
            final int oldScreenRows = mScreenRows;
            final int oldTotalRows = mTotalRows;
            mTotalRows = newTotalRows;
            mScreenRows = newRows;
            mActiveTranscriptRows = 0;
            mScreenFirstRow = 0;
            mColumns = newColumns;

            int newCursorRow = -1;
            int newCursorColumn = -1;
            int oldCursorRow = cursor[1];
            int oldCursorColumn = cursor[0];
            boolean newCursorPlaced = false;

            int currentOutputExternalRow = 0;
            int currentOutputExternalColumn = 0;

            // Loop over every character in the initial state.
            // Blank lines should be skipped only if at end of transcript (just as is done in the "fast" resize), so we
            // keep track how many blank lines we have skipped if we later on find a non-blank line.
            int skippedBlankLines = 0;
            for (int externalOldRow = -oldActiveTranscriptRows; externalOldRow < oldScreenRows; externalOldRow++) {
                // Do what externalToInternalRow() does but for the old state:
                int internalOldRow = oldScreenFirstRow + externalOldRow;
                internalOldRow = (internalOldRow < 0) ? (oldTotalRows + internalOldRow) : (internalOldRow % oldTotalRows);

                TerminalRow oldLine = oldLines[internalOldRow];
                boolean cursorAtThisRow = externalOldRow == oldCursorRow;
                // The cursor may only be on a non-null line, which we should not skip:
                if (oldLine == null || !(!newCursorPlaced && cursorAtThisRow) && oldLine.isBlank()) {
                    skippedBlankLines++;
                    continue;
                } else if (skippedBlankLines > 0) {
                    // After skipping some blank lines we encounter a non-blank line. Insert the skipped blank lines.
                    for (int i = 0; i < skippedBlankLines; i++) {
                        if (currentOutputExternalRow == mScreenRows - 1) {
                            scrollDownOneLine(0, mScreenRows, currentStyle);
                        } else {
                            currentOutputExternalRow++;
                        }
                        currentOutputExternalColumn = 0;
                    }
                    skippedBlankLines = 0;
                }

                int lastNonSpaceIndex = 0;
                boolean justToCursor = false;
                if (cursorAtThisRow || oldLine.mLineWrap) {
                    // Take the whole line, either because of cursor on it, or if line wrapping.
                    lastNonSpaceIndex = oldLine.getSpaceUsed();
                    if (cursorAtThisRow) {
                        justToCursor = true;
                    }
                } else {
                    for (int i = 0; i < oldLine.getSpaceUsed(); i++)
                        // Compare text only: indexing mStyle[] with char indices is a bug.
                    {
                        if (oldLine.mText[i] != ' ')
                        {
                            lastNonSpaceIndex = i + 1;
                        }
                    }
                }

                // B2/F6/G6: a plain row (one char per column) is copied with two arraycopies per
                // chunk instead of one setChar() per cell — a rotation re-flows the whole
                // transcript, so this is thousands of rows times the row width. Cursor rows are
                // excluded: the loop below also has to place the cursor and to stop at it.
                int currentOldCol = 0;
                long styleAtCol = 0;
                int oldCharIndex = 0;
                if (!cursorAtThisRow && !oldLine.mHasNonOneWidthOrSurrogateChars) {
                    // G6: chunked, so the bulk path also covers rows that have to wrap. B2 bailed
                    // out unless the whole row fitted the new width — exactly the case that
                    // dominates when the screen gets *narrower* (landscape -> portrait, the most
                    // common rotation), where every long line fell back to per-char setChar(). A
                    // plain row has char index == column in both directions, so any sub-interval is
                    // still two arraycopies; only the chunk length has to stop at the right margin.
                    // Rows with wide/surrogate/combining chars keep the per-char path (index != column).
                    while (oldCharIndex < lastNonSpaceIndex) {
                        if (currentOutputExternalColumn == mColumns) {
                            setLineWrap(currentOutputExternalRow);
                            if (currentOutputExternalRow == mScreenRows - 1) {
                                newCursorRow -= newCursorPlaced ? 1 : 0;
                                scrollDownOneLine(0, mScreenRows, currentStyle);
                            } else {
                                currentOutputExternalRow++;
                            }
                            currentOutputExternalColumn = 0;
                        }
                        final int chunk = Math.min(lastNonSpaceIndex - oldCharIndex,
                            mColumns - currentOutputExternalColumn);
                        TerminalRow newLine = allocateFullLineIfNecessary(externalToInternalRow(currentOutputExternalRow));
                        // false = the destination turned out not to be plain after all; fall back to
                        // the per-char loop for the rest of the row (oldCharIndex/currentOldCol/
                        // currentOutputExternalColumn are all consistent, so it simply resumes).
                        if (!newLine.copyPlainInterval(oldLine, oldCharIndex, currentOutputExternalColumn, chunk)) {
                            break;
                        }
                        oldCharIndex += chunk;
                        currentOldCol += chunk;
                        currentOutputExternalColumn += chunk;
                    }
                }

                for (int i = oldCharIndex; i < lastNonSpaceIndex; ) {
                    // Reflow whole grapheme clusters, not individual code points. A ZWJ
                    // family has several pictographic code points that each report width 2
                    // on their own, but together they occupy one 2-cell slot. Advancing
                    // currentOldCol per code point walks past oldLine.mStyle.length and
                    // crashes on getStyle() during a font/orientation resize.
                    final int clusterEnd = EmojiWidth.clusterEnd(oldLine.mText, i, lastNonSpaceIndex);
                    final int displayWidth = EmojiWidth.clusterWidthAtEnd(oldLine.mText, i, clusterEnd);
                    final int oldClusterColumn = currentOldCol;

                    // Use the last style if this is a zero-width character:
                    if (displayWidth > 0) {
                        styleAtCol = oldLine.getStyle(currentOldCol);
                    }

                    // Line wrap as necessary:
                    if (currentOutputExternalColumn + displayWidth > mColumns) {
                        setLineWrap(currentOutputExternalRow);
                        if (currentOutputExternalRow == mScreenRows - 1) {
                            if (newCursorPlaced) {
                                newCursorRow--;
                            }
                            scrollDownOneLine(0, mScreenRows, currentStyle);
                        } else {
                            currentOutputExternalRow++;
                        }
                        currentOutputExternalColumn = 0;
                    }

                    int offsetDueToCombiningChar = (displayWidth <= 0 && currentOutputExternalColumn > 0) ? 1 : 0;
                    int outputColumn = currentOutputExternalColumn - offsetDueToCombiningChar;
                    final int firstCodePoint = Character.codePointAt(oldLine.mText, i, clusterEnd);
                    if (displayWidth == 1 && WcWidth.width(firstCodePoint) == 2) {
                        // A text-presentation base (⌚ + VS15) is one cell as a cluster but
                        // two cells on its own. Writing the base first at the last column
                        // used to throw before its VS15 could narrow it. Install the whole
                        // cluster atomically instead.
                        setOneCellCluster(outputColumn, currentOutputExternalRow, oldLine.mText,
                            i, clusterEnd, styleAtCol);
                    } else {
                        for (int charIndex = i; charIndex < clusterEnd; ) {
                            int codePoint = Character.codePointAt(oldLine.mText, charIndex, clusterEnd);
                            // Only the first code point starts the cell; the rest are forced into
                            // the same cluster (ZWJ, VS16, keycap, flag or modifier continuations).
                            setChar(outputColumn, currentOutputExternalRow, codePoint, styleAtCol,
                                charIndex != i);
                            charIndex += Character.charCount(codePoint);
                        }
                    }

                    if (displayWidth > 0) {
                        if (oldCursorRow == externalOldRow && oldCursorColumn == oldClusterColumn) {
                            newCursorColumn = currentOutputExternalColumn;
                            newCursorRow = currentOutputExternalRow;
                            newCursorPlaced = true;
                        }
                        currentOldCol += displayWidth;
                        currentOutputExternalColumn += displayWidth;
                        if (justToCursor && newCursorPlaced) {
                            break;
                        }
                    }
                    i = clusterEnd;
                }
                // Old row has been copied. Check if we need to insert newline if old line was not wrapping:
                if (externalOldRow != (oldScreenRows - 1) && !oldLine.mLineWrap) {
                    if (currentOutputExternalRow == mScreenRows - 1) {
                        if (newCursorPlaced) {
                            newCursorRow--;
                        }
                        scrollDownOneLine(0, mScreenRows, currentStyle);
                    } else {
                        currentOutputExternalRow++;
                    }
                    currentOutputExternalColumn = 0;
                }
            }

            cursor[0] = newCursorColumn;
            cursor[1] = newCursorRow;
        }

        // Handle cursor scrolling off screen:
        if (cursor[0] < 0 || cursor[1] < 0) {
            cursor[0] = 0;
            cursor[1] = 0;
        }
        markAllDirty();
    }

    /**
     * Block copy lines and associated metadata from one location to another in the circular buffer, taking wraparound
     * into account.
     *
     * @param srcInternal The first line to be copied.
     * @param len         The number of lines to be copied.
     */
    private void blockCopyLinesDown(int srcInternal, int len) {
        if (len == 0) {
            return;
        }
        int totalRows = mTotalRows;

        int start = len - 1;
        // Save away line to be overwritten:
        TerminalRow lineToBeOverWritten = mLines[(srcInternal + start + 1) % totalRows];
        // Do the copy from bottom to top.
        for (int i = start; i >= 0; --i)
        {
            mLines[(srcInternal + i + 1) % totalRows] = mLines[(srcInternal + i) % totalRows];
        }
        // Put back overwritten line, now above the block:
        mLines[srcInternal % totalRows] = lineToBeOverWritten;
    }

    /**
     * Scroll the screen down one line. To scroll the whole screen of a 24 line screen, the arguments would be (0, 24).
     *
     * @param topMargin    First line that is scrolled.
     * @param bottomMargin One line after the last line that is scrolled.
     * @param style        the style for the newly exposed line.
     */
    public void scrollDownOneLine(int topMargin, int bottomMargin, long style) {
        if (topMargin > bottomMargin - 1 || topMargin < 0 || bottomMargin > mScreenRows)
        {
            throw new IllegalArgumentException("topMargin=" + topMargin + ", bottomMargin=" + bottomMargin + ", mScreenRows=" + mScreenRows);
        }

        // E1: a full-screen scroll changes only the *mapping* external row -> internal row — every
        // row in the window keeps its TerminalRow (only mScreenFirstRow advances). Marking
        // everything dirty, the previous behaviour, forced a full frame per output line, even while
        // scrolled into history where the view compensates so not a single pixel moves. A partial
        // scroll (scroll region, htop/vi) is different: blockCopyLinesDown() physically moves
        // references between ring slots, so those slots really change — full repaint there.
        if (!(topMargin == 0 && bottomMargin == mScreenRows)) {
            markAllDirty();
        }

        // Copy the fixed topMargin lines one line down so that they remain on screen in same position:
        blockCopyLinesDown(mScreenFirstRow, topMargin);
        // Copy the fixed mScreenRows-bottomMargin lines one line down so that they remain on screen in same
        // position:
        blockCopyLinesDown(externalToInternalRow(bottomMargin), mScreenRows - bottomMargin);

        // Update the screen location in the ring buffer:
        mScreenFirstRow = (mScreenFirstRow + 1) % mTotalRows;
        // Note that the history has grown if not already full:
        if (mActiveTranscriptRows < mTotalRows - mScreenRows) {
            mActiveTranscriptRows++;
        }

        // Blank the newly revealed line above the bottom margin:
        int blankRow = externalToInternalRow(bottomMargin - 1);
        clearOrCreateRow(blankRow, style);
        // E1: the only row whose content actually changed in this scroll.
        markInternalRowDirty(blankRow);
    }

    private void clearOrCreateRow(int internalRow, long style) {
        if (mLines[internalRow] == null) {
            mLines[internalRow] = new TerminalRow(mColumns, style);
        } else {
            mLines[internalRow].clear(style);
        }
    }

    /**
     * Block copy characters from one position in the screen to another. The two positions can overlap. All characters
     * of the source and destination must be within the bounds of the screen, or else an InvalidParameterException will
     * be thrown.
     *
     * @param sx source X coordinate
     * @param sy source Y coordinate
     * @param w  width
     * @param h  height
     * @param dx destination X coordinate
     * @param dy destination Y coordinate
     */
    public void blockCopy(int sx, int sy, int w, int h, int dx, int dy) {
        if (w == 0) {
            return;
        }
        validateBlockCopy(sx, sy, w, h, dx, dy);
        for (int y = 0; y < h; y++) {
            markRowDirty(sy + y);
            markRowDirty(dy + y);
        }
        boolean copyingUp = sy > dy;
        for (int y = 0; y < h; y++) {
            int y2 = copyingUp ? y : (h - (y + 1));
            TerminalRow sourceRow = allocateFullLineIfNecessary(externalToInternalRow(sy + y2));
            allocateFullLineIfNecessary(externalToInternalRow(dy + y2)).copyInterval(sourceRow, sx, sx + w, dx);
        }
    }

    private void validateBlockCopy(int sx, int sy, int w, int h, int dx, int dy) {
        final boolean sourceValid = sx >= 0 && sx + w <= mColumns
                && sy >= 0 && sy + h <= mScreenRows;
        final boolean targetValid = dx >= 0 && dx + w <= mColumns
                && dy >= 0 && dy + h <= mScreenRows;
        if (!sourceValid || !targetValid)
        {
            throw new IllegalArgumentException();
        }
    }

    private void checkBlockBounds(int sx, int sy, int w, int h) {
        if (isColumnRangeInvalid(sx, w) || isRowRangeInvalid(sy, h)) {
            throw new IllegalArgumentException(
                "Illegal arguments! blockSet(" + sx + ", " + sy + ", " + w + ", " + h + ", " + mColumns + ", " + mScreenRows + ")");
        }
    }

    private boolean isColumnRangeInvalid(int sx, int w) {
        return sx < 0 || sx + w > mColumns;
    }

    private boolean isRowRangeInvalid(int sy, int h) {
        return sy < 0 || sy + h > mScreenRows;
    }

    /**
     * Block set characters. All characters must be within the bounds of the screen, or else and
     * InvalidParemeterException will be thrown. Typically this is called with a "val" argument of 32 to clear a block
     * of characters.
     */
    public void blockSet(int sx, int sy, int w, int h, int val, long style) {
        checkBlockBounds(sx, sy, w, h);
        // B2/F6: erasing whole rows is an Arrays.fill per row, not one setChar() per cell — the
        // constructor alone used to run screenRows*columns of them to blank a buffer whose rows
        // are already blank on allocation.
        if (val == ' ' && sx == 0 && w == mColumns) {
            for (int y = 0; y < h; y++) {
                markRowDirty(sy + y);
                allocateFullLineIfNecessary(externalToInternalRow(sy + y)).clear(style);
            }
            return;
        }
        for (int y = 0; y < h; y++)
        {
            for (int x = 0; x < w; x++)
            {
                setChar(sx + x, sy + y, val, style);
            }
        }
    }

    public TerminalRow allocateFullLineIfNecessary(int row) {
        TerminalRow line = mLines[row];
        if (line == null) {
            line = new TerminalRow(mColumns, mDefaultStyle);
            mLines[row] = line;
        }
        return line;
    }

    /**
     * Read-only access to the line at an external row, falling back to a shared blank row when the
     * line has never been written to. Unlike {@link #allocateFullLineIfNecessary(int)} this never
     * mutates the buffer, so it is safe to call from the renderer during {@code onDraw} without
     * allocating rows (and without racing a background writer). The returned blank row must only be
     * read, never modified.
     */
    public TerminalRow getLineOrBlank(int externalRow) {
        if (mBlankRow == null || mBlankRowColumns != mColumns || mBlankRowStyle != mDefaultStyle) {
            mBlankRow = new TerminalRow(mColumns, mDefaultStyle);
            mBlankRowColumns = mColumns;
            mBlankRowStyle = mDefaultStyle;
        }
        TerminalRow line = mLines[externalToInternalRow(externalRow)];
        return line != null ? line : mBlankRow;
    }

    /** Install a complete one-cell cluster without exposing an intermediate wide base. */
    void setOneCellCluster(int column, int row, char[] chars, int start, int end, long style) {
        if (row  < 0 || row >= mScreenRows || column < 0 || column >= mColumns)
        {
            throw new IllegalArgumentException("TerminalBuffer.setOneCellCluster(): row=" + row + ", column=" + column + ", mScreenRows=" + mScreenRows + ", mColumns=" + mColumns);
        }
        row = externalToInternalRow(row);
        markInternalRowDirty(row);
        allocateFullLineIfNecessary(row).setOneCellCluster(column, chars, start, end, style);
    }

    /**
     * Write a contiguous printable-ASCII run into one row, marking the row dirty once.
     *
     * <p>The emulator's bulk output path has already checked that the bytes are printable ASCII
     * and that the run does not cross a control sequence or the right margin.</p>
     */
    void setAsciiRun(int column, int row, byte[] bytes, int offset, int length, long style) {
        if (length <= 0) {
            return;
        }
        boolean rowValid = row >= 0 && row < mScreenRows;
        boolean columnValid = column >= 0 && column + length <= mColumns;
        boolean sourceValid = offset >= 0 && offset + length <= bytes.length;
        if (!rowValid || !columnValid || !sourceValid) {
            throw new IllegalArgumentException("TerminalBuffer.setAsciiRun(): row=" + row
                + ", column=" + column + ", length=" + length + ", mScreenRows=" + mScreenRows
                + ", mColumns=" + mColumns + ", offset=" + offset + ", bytes=" + bytes.length);
        }
        row = externalToInternalRow(row);
        markInternalRowDirty(row);
        allocateFullLineIfNecessary(row).setAsciiRun(column, bytes, offset, length, style);
    }

    public void setChar(int column, int row, int codePoint, long style) {
        setChar(column, row, codePoint, style, false);
    }

    /** Set a cell, optionally forcing the code point into the existing cluster. */
    void setChar(int column, int row, int codePoint, long style, boolean forceCombining) {
        if (row  < 0 || row >= mScreenRows || column < 0 || column >= mColumns)
        {
            throw new IllegalArgumentException("TerminalBuffer.setChar(): row=" + row + ", column=" + column + ", mScreenRows=" + mScreenRows + ", mColumns=" + mColumns);
        }
        // G7: this is the hottest write path in the emulator — it runs once per output code point,
        // i.e. tens of thousands of times per `cat` of a large file. It used to resolve the external
        // row twice: once inside markRowDirty() (which re-derived the ring slot from the external
        // index, modulo and all) and once here. Resolve it once and use the ring-slot variant
        // directly. The defensive bounds check inside markRowDirty() is dead weight here too —
        // `row` has just been validated to be a live screen row.
        row = externalToInternalRow(row);
        markInternalRowDirty(row);
        allocateFullLineIfNecessary(row).setChar(column, codePoint, style, forceCombining);
    }

    public long getStyleAt(int externalRow, int column) {
        return allocateFullLineIfNecessary(externalToInternalRow(externalRow)).getStyle(column);
    }

    /** Support for http://vt100.net/docs/vt510-rm/DECCARA and http://vt100.net/docs/vt510-rm/DECCARA */
    public void setOrClearEffect(int bits, boolean setOrClear, boolean reverse, boolean rectangular, int leftMargin, int rightMargin, int top, int left,
                                 int bottom, int right) {
        for (int y = top; y < bottom; y++) {
            markRowDirty(y);
            // A3: allocate-if-necessary so lazy (null) transcript rows never NPE.
            TerminalRow line = allocateFullLineIfNecessary(externalToInternalRow(y));
            // E4: setOrClearEffect writes line.mStyle[x] directly, bypassing setChar(), so the
            // "every cell has the same style" invariant the A2 fast path relies on is no longer
            // something we know — drop the flag rather than try to prove uniformity.
            line.mBlankAndUniform = false;
            line.noteContentChanged();
            int startOfLine = (rectangular || y == top) ? left : leftMargin;
            int endOfLine = (rectangular || y + 1 == bottom) ? right : rightMargin;
            // G3: same reason as mBlankAndUniform above, but this bound is only *raised*: the
            // cells from endOfLine on were not touched, so a uniform suffix still starts there.
            line.noteStyleRangeWritten(endOfLine);
            for (int x = startOfLine; x < endOfLine; x++) {
                long currentStyle = line.getStyle(x);
                int foreColor = TextStyle.decodeForeColor(currentStyle);
                int backColor = TextStyle.decodeBackColor(currentStyle);
                int effect = TextStyle.decodeEffect(currentStyle);
                if (reverse) {
                    // Clear out the bits to reverse and add them back in reversed:
                    effect = (effect & ~bits) | (bits & ~effect);
                } else if (setOrClear) {
                    effect |= bits;
                } else {
                    effect &= ~bits;
                }
                line.mStyle[x] = TextStyle.encode(foreColor, backColor, effect);
            }
        }
    }

    public void clearTranscript() {
        if (mScreenFirstRow < mActiveTranscriptRows) {
            Arrays.fill(mLines, mTotalRows + mScreenFirstRow - mActiveTranscriptRows, mTotalRows, null);
            Arrays.fill(mLines, 0, mScreenFirstRow, null);
        } else {
            Arrays.fill(mLines, mScreenFirstRow - mActiveTranscriptRows, mScreenFirstRow, null);
        }
        mActiveTranscriptRows = 0;
        markAllDirty();
    }

}
