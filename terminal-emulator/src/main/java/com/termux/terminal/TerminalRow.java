package com.termux.terminal;

import java.util.Arrays;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A row in a terminal, composed of a fixed number of cells.
 * <p>
 * The text in the row is stored in a char[] array, {@link #mText}, for quick access during rendering.
 */
public final class TerminalRow {

    private static final float SPARE_CAPACITY_FACTOR = 1.5f;
    private static final AtomicLong NEXT_ROW_ID = new AtomicLong(1);
    private static final int[] EMPTY_CELL_STARTS = new int[0];
    private static final short[] EMPTY_CELL_LENGTHS = new short[0];
    private static final byte[] EMPTY_CELL_WIDTHS = new byte[0];

    /**
     * Max combining characters per column, separate from the base character; extras are ignored.
     * Unicode sets no hard limit (combining sequences are primarily under 10) — see "Section 3.6
     * Combination" (https://unicode.org/versions/Unicode15.0.0/ch03.pdf). UAX15-D3 Stream-Safe
     * Text Format caps at 30; we pick 15 — ample for terminal apps, low memory per row, and a
     * bound against malicious apps.
     */
    private static final int MAX_COMBINING_CHARACTERS_PER_COLUMN = 15;

    private final int mColumns;
    /** The text filling this terminal row. */
    public char[] mText;
    /** The number of java chars used in {@link #mText}. */
    private short mSpaceUsed;
    /** If this row has been line wrapped due to text output at the end of line. */
    boolean mLineWrap;
    /** The style bits of each cell in the row. See {@link TextStyle}. */
    final long[] mStyle;
    /**
     * Underline colour of each cell: a palette index or ARGB value. Only meaningful for cells
     * whose style carries {@link TextStyle#CHARACTER_ATTRIBUTE_UNDERLINE_COLOR}; the 64-bit style
     * word has no room for a third 24-bit colour, so it travels in this parallel array.
     */
    final int[] mUnderlineColor;
    /**
     * Native cell layout, parallel to the columns. Valid only while {@link #mHasCellLayout} is
     * true: a snapshot-backed row keeps the backend's own grapheme boundaries and display widths
     * instead of letting Java re-segment the packed text with different width tables.
     */
    private int[] mCellTextStart = EMPTY_CELL_STARTS;
    private short[] mCellTextLength = EMPTY_CELL_LENGTHS;
    private byte[] mCellDisplayWidth = EMPTY_CELL_WIDTHS;
    private boolean mHasCellLayout;
    /** If this row might contain chars with width != 1, used for deactivating fast path */
    boolean mHasNonOneWidthOrSurrogateChars;
    /**
     * A1 optimization: memoized result of the last {@link #findStartOfColumn(int)} call. Terminal
     * output is almost always written left-to-right, so the next column to set is >= the cached one
     * and the scan can resume from {@code mCachedCharIndex} instead of walking {@code mText} from 0
     * every time. Without this, once a wide/surrogate/combining char lands in a row every subsequent
     * {@code setChar} does three O(columns) scans (see the slow path in {@link #setChar}), making row
     * filling O(columns²) on CJK/emoji output. The cache is invalidated whenever the row's char
     * indices shift (any arraycopy in setChar), so reads are always correct.
     */
    private int mCachedColumn = -1;
    private int mCachedCharIndex = -1;
    /**
     * E4: "every cell is a plain space under one single style", maintained incrementally.
     *
     * <p>{@code TerminalRenderer}'s blank-row fast path (A2) used to prove this by scanning all
     * {@code columns} cells of the row on every frame — on an idle screen that is 48&times;80 array
     * loads per frame to reach the same conclusion. The flag makes the test O(1): {@link #clear(long)}
     * establishes it (it fills text with spaces and style uniformly), and any write that is not a
     * space or carries a different style breaks it. A space with a foreign style is deliberately
     * treated as "not blank" — it still paints its own background, and underline/strike-through are
     * drawn across blank cells too.</p>
     */
    boolean mBlankAndUniform = true;
    /**
     * G3: first column of the "uniform style suffix" — every cell in {@code [c, mColumns)} carries
     * the same style and underline colour. The renderer emits the blank tail as one run instead
     * of walking columns.
     *
     * <p>Conservative upper bound: only ever raised, which keeps the invariant true. Writing
     * column {@code k} creates boundaries at {@code k-1}/{@code k}, so the suffix starts at
     * {@code k+1} at latest — hence {@code k >= c ⇒ c = k+1}; {@code k < c} needs no update. Too
     * large is safe (renderer merges less); too small would merge differing styles (visible
     * corruption).</p>
     *
     * <p>Backwards-scan in the renderer was measured and is strictly worse (~16.6 → 19.4 µs/frame),
     * so this O(1) flag is the only version that pays off.</p>
     */
    private int mStyleUniformFrom;

    /**
     * Monotonic content version, bumped by every operation that can change the pixels of this
     * row. The renderer's row-picture cache stores the version it recorded and rejects a picture
     * whose version no longer matches. Dirty bits alone are not sufficient: a dirty row can move
     * from the screen into the transcript without being drawn, and the view then clears the
     * dirty set wholesale after a full frame.
     */
    private long mContentVersion;

    /**
     * Generation of the backend snapshot this row was last copied from, or {@code 0} when the
     * row is owned by the Java emulator or was mutated locally. A snapshot generation is shared
     * by copies of the same content in different viewport slots, which lets renderer caches
     * reuse a recorded row when it scrolls to another slot. Any local mutation clears it so the
     * row falls back to its own identity plus {@link #mContentVersion}.
     */
    long mSourceGeneration;

    /** Unique identity of this row object, used only for locally owned (non-snapshot) rows. */
    private final long mRowGeneration = NEXT_ROW_ID.getAndIncrement();

    /** Bumped by every pixel-affecting mutation; see {@link #mContentVersion}. */
    void noteContentChanged() {
        mContentVersion++;
        mSourceGeneration = 0;
        mHasCellLayout = false;
    }

    /** Version of this row's rendered content. */
    public long getContentVersion() {
        return mContentVersion;
    }

    /**
     * Stable identity of this row's current content across viewport slots.
     *
     * <p>Snapshot-backed rows carry the snapshot's content generation, which is preserved when
     * the same line shifts to another screen row during scrolling. Locally constructed rows use
     * a negative key derived from their unique object identity and mutation count, so a key can
     * never collide with a positive snapshot generation or another row object.</p>
     */
    public long getContentGeneration() {
        if (mSourceGeneration != 0) {
            return mSourceGeneration;
        }
        return -((mRowGeneration << 32) | (mContentVersion & 0xFFFFFFFFL));
    }

    /**
     * G3: record that the style of column {@code column} may have changed. See
     * {@link #mStyleUniformFrom} for why {@code column + 1} is the new bound.
     */
    void noteStyleWritten(int column) {
        if (column >= mStyleUniformFrom) {
            mStyleUniformFrom = Math.min(mColumns, column + 1);
        }
    }

    /**
     * G3: record that the styles of columns up to {@code endExclusive} may have changed.
     * Bulk writers ({@link #copyPlainInterval}, DECCARA) use this instead of one
     * {@link #noteStyleWritten} call per column.
     */
    void noteStyleRangeWritten(int endExclusive) {
        if (endExclusive > mStyleUniformFrom) {
            mStyleUniformFrom = Math.min(mColumns, endExclusive);
        }
    }

    /** G3: first column from which every cell is known to share one style and underline colour (see {@link #mStyleUniformFrom}). */
    public int getStyleUniformFromColumn() {
        return mStyleUniformFrom;
    }

    /** Construct a blank row (containing only whitespace, ' ') with a specified style. */
    public TerminalRow(int columns, long style) {
        mColumns = columns;
        mText = new char[(int) (SPARE_CAPACITY_FACTOR * columns)];
        mStyle = new long[columns];
        mUnderlineColor = new int[columns];
        clear(style);
    }

    /**
     * Ensure {@link #mText} can hold at least {@code required} chars, growing by a whole row so a
     * burst of combining marks or wide characters does not reallocate on every write.
     *
     * @return the current text buffer; callers that keep a local alias must take it from here.
     */
    private char[] ensureTextCapacity(int required) {
        if (required <= mText.length) {
            return mText;
        }
        final char[] grown = new char[Math.max(required, mText.length + mColumns)];
        System.arraycopy(mText, 0, grown, 0, mText.length);
        mText = grown;
        return grown;
    }

    /**
     * Copy a row for a {@link TerminalRenderSnapshot}.
     *
     * <p>The copy keeps every field the renderer reads, including the maintained blank/uniform and
     * uniform-suffix flags. Cached scan positions are deliberately reset; they describe the source
     * row's previous access pattern and would be stale in the copy.</p>
     */
    TerminalRow(TerminalRow source) {
        mColumns = source.mColumns;
        mText = Arrays.copyOf(source.mText, source.mText.length);
        mSpaceUsed = source.mSpaceUsed;
        mLineWrap = source.mLineWrap;
        mStyle = Arrays.copyOf(source.mStyle, source.mStyle.length);
        mUnderlineColor = Arrays.copyOf(source.mUnderlineColor, source.mUnderlineColor.length);
        mHasNonOneWidthOrSurrogateChars = source.mHasNonOneWidthOrSurrogateChars;
        mBlankAndUniform = source.mBlankAndUniform;
        mStyleUniformFrom = source.mStyleUniformFrom;
        mContentVersion = source.mContentVersion;
        mSourceGeneration = source.mSourceGeneration;
        mHasCellLayout = source.mHasCellLayout;
        if (mHasCellLayout) {
            mCellTextStart = Arrays.copyOf(source.mCellTextStart, mColumns);
            mCellTextLength = Arrays.copyOf(source.mCellTextLength, mColumns);
            mCellDisplayWidth = Arrays.copyOf(source.mCellDisplayWidth, mColumns);
        }
    }

    /**
     * B2/F6: copy {@code length} plain cells from column {@code sourceX} of {@code line} to column
     * {@code destinationX} of this row with two {@link System#arraycopy} calls.
     *
     * <p>Applies only while neither row can hold anything but exactly one {@code char} per column
     * (no wide CJK, no surrogate pairs, no combining marks): then char index == column for
     * {@link #mText} <em>and</em> for {@link #mStyle}, so the whole interval is a pair of bulk
     * copies. The general path instead calls {@link #setChar} once per cell, and each of those
     * re-derives column offsets, re-checks wcwidth and re-validates the A1 memo — a reflow of a
     * 10&nbsp;000-row transcript at 200 columns is two million such calls.</p>
     *
     * <p>Overlap is fine: {@code System.arraycopy} has memmove semantics when source and
     * destination are the same array, so a row copying onto itself needs no snapshot.</p>
     *
     * @return true when the fast path was taken; false when the caller must fall back to the
     *         per-cell path.
     */
    boolean copyPlainInterval(TerminalRow line, int sourceX, int destinationX, int length) {
        if (length <= 0) {
            return true;
        }
        if (!canCopyPlainInterval(line, sourceX, destinationX, length)) {
            return false;
        }

        noteContentChanged();
        // E4: the copy keeps the row blank & uniform only when both rows already were, under the
        // same style — otherwise the destination ends up with two different styles in it.
        final boolean staysUniform = line.mBlankAndUniform && mBlankAndUniform
            && line.mStyle[0] == mStyle[0]
            && line.mUnderlineColor[0] == mUnderlineColor[0];

        System.arraycopy(line.mText, sourceX, mText, destinationX, length);
        System.arraycopy(line.mStyle, sourceX, mStyle, destinationX, length);
        System.arraycopy(line.mUnderlineColor, sourceX, mUnderlineColor, destinationX, length);
        // G3: styles in [destinationX, destinationX+length) are now arbitrary.
        noteStyleRangeWritten(destinationX + length);
        if (!staysUniform) {
            mBlankAndUniform = false;
        }
        // A1: the memoised column -> index map is unchanged (index == column in both rows, and
        // nothing shifted), but it was derived by scanning: drop it so it is rebuilt afresh.
        mCachedColumn = -1;
        mCachedCharIndex = -1;
        // Defensive: a plain row always has mSpaceUsed == mColumns, so this is a no-op in practice.
        // It keeps the "mSpaceUsed covers everything written" invariant true if that ever changes.
        if (mSpaceUsed < destinationX + length) {
            mSpaceUsed = (short) (destinationX + length);
        }
        return true;
    }

    /**
     * Whether {@link #copyPlainInterval} can use two array copies. Both rows are one char per
     * column, but their column counts may differ (reflow), so bound against both.
     * {@code mStyle.length == mColumns}; {@code mText} is over-allocated.
     */
    private boolean canCopyPlainInterval(TerminalRow line, int sourceX, int destinationX,
                                         int length) {
        if (sourceX < 0 || destinationX < 0) {
            return false;
        }
        if (mHasNonOneWidthOrSurrogateChars || line.mHasNonOneWidthOrSurrogateChars) {
            return false;
        }
        if (sourceX + length > line.mStyle.length || destinationX + length > mStyle.length) {
            return false;
        }
        return sourceX + length <= line.mText.length && destinationX + length <= mText.length;
    }

    /** NOTE: The sourceX2 is exclusive. */
    public void copyInterval(TerminalRow line, int sourceX1, int sourceX2, int destinationX) {
        // B2/F6: plain rows are two arraycopies instead of one setChar() per cell.
        if (copyPlainInterval(line, sourceX1, destinationX, sourceX2 - sourceX1)) {
            return;
        }
        noteContentChanged();
        mHasNonOneWidthOrSurrogateChars |= line.mHasNonOneWidthOrSurrogateChars;
        // E4: a bulk copy can leave the row blank, but proving that costs a scan. Just drop the
        // flag — blockCopy() is rare (scroll regions, insert/delete line) and correctness first.
        mBlankAndUniform = false;
        final int x1 = line.findStartOfColumn(sourceX1);
        final int x2 = line.findStartOfColumn(sourceX2);
        boolean startingFromSecondHalfOfWideChar = sourceX1 > 0 && line.wideDisplayCharacterStartingAt(sourceX1 - 1);
        final char[] sourceChars = (this == line) ? Arrays.copyOf(line.mText, line.mText.length) : line.mText;
        int latestNonCombiningWidth = 0;
        for (int i = x1; i < x2; i++) {
            char sourceChar = sourceChars[i];
            int codePoint = Character.isHighSurrogate(sourceChar) ? Character.toCodePoint(sourceChar, sourceChars[++i]) : sourceChar;
            if (startingFromSecondHalfOfWideChar) {
                // Just treat copying second half of wide char as copying whitespace.
                codePoint = ' ';
                startingFromSecondHalfOfWideChar = false;
            }
            int w = WcWidth.width(codePoint);
            if (w > 0) {
                destinationX += latestNonCombiningWidth;
                sourceX1 += latestNonCombiningWidth;
                latestNonCombiningWidth = w;
            }
            setChar(destinationX, codePoint, line.getStyle(sourceX1), false,
                line.getUnderlineColor(sourceX1));
        }
    }

    public int getSpaceUsed() {
        return mSpaceUsed;
    }

    /** Note that the column may end up past the second half of a wide character. */
    public int findStartOfColumn(int column) {
        if (column == mColumns) {
            return getSpaceUsed();
        }
        if (mHasCellLayout) {
            if (column < 0 || column >= mColumns) {
                return mSpaceUsed;
            }
            final int width = mCellDisplayWidth[column] & 0xFF;
            if (width > 0) {
                return mCellTextStart[column];
            }
            if (column > 0 && (mCellDisplayWidth[column - 1] & 0xFF) == 2) {
                // Second half of a wide cell: report the owning cell's start.
                return mCellTextStart[column - 1];
            }
            return mSpaceUsed;
        }

        // A1: resume the scan from the memoized position when the requested column is at or after it,
        // which is the common case for left-to-right output. Otherwise scan from the start.
        int currentColumn;
        int currentCharIndex;
        if (canResumeColumnMemo(column)) {
            currentColumn = mCachedColumn;
            currentCharIndex = mCachedCharIndex;
        } else {
            currentColumn = 0;
            currentCharIndex = 0;
        }

        while (currentCharIndex < mSpaceUsed) {
            final long cluster = EmojiWidth.clusterEndAndWidth(mText, currentCharIndex, mSpaceUsed);
            final int newCharIndex = (int) (cluster >>> 32);
            final int wcwidth = (int) cluster;
            if (wcwidth > 0) {
                currentColumn += wcwidth;
                if (currentColumn == column) {
                    mCachedColumn = column;
                    mCachedCharIndex = newCharIndex;
                    return newCharIndex;
                } else if (currentColumn > column) {
                    // Wide column going past end.
                    // A1: the requested column falls *inside* a wide char, so (column,
                    // currentCharIndex) is not a consistent "column → index of its first char" pair.
                    // Memoizing it would make every later scan for a greater column resume one
                    // column off and return the wrong char index. Drop the memo instead.
                    mCachedColumn = -1;
                    mCachedCharIndex = -1;
                    return currentCharIndex;
                }
            }
            currentCharIndex = newCharIndex;
        }
        mCachedColumn = -1;
        mCachedCharIndex = -1;
        return mSpaceUsed;
    }

    /**
     * Width of the grapheme cluster whose first cell is {@code column}.
     * Returns 0 for an empty/out-of-range position.
     */
    int getClusterWidth(int column) {
        if (column < 0 || column >= mColumns) {
            return 0;
        }
        if (mHasCellLayout) {
            final int width = mCellDisplayWidth[column] & 0xFF;
            if (width > 0) {
                return width;
            }
            if (column > 0 && (mCellDisplayWidth[column - 1] & 0xFF) == 2) {
                return 2;
            }
            return 0;
        }
        final int charIndex = findStartOfColumn(column);
        if (charIndex >= mSpaceUsed) {
            return 0;
        }
        final long cluster = EmojiWidth.clusterEndAndWidth(mText, charIndex, mSpaceUsed);
        return (int) cluster;
    }

    /**
     * Start column of the cluster that contains {@code column}.
     *
     * <p>A combining mark can be written at the spacer cell of a wide
     * character. Its real owner is the cluster starting one column earlier;
     * all width and cursor bookkeeping has to use that column, not the spacer.</p>
     */
    int findClusterStartColumn(int column) {
        if (column > 0 && wideDisplayCharacterStartingAt(column - 1)) {
            return column - 1;
        }
        return column;
    }

    /**
     * Whether the cluster whose first cell is {@code column} is a single
     * regional indicator (and can therefore absorb a second one as a flag).
     */
    boolean isSingleRegionalIndicator(int column) {
        if (column < 0 || column >= mColumns) {
            return false;
        }
        final int charIndex = findStartOfColumn(column);
        if (charIndex >= mSpaceUsed) {
            return false;
        }
        final int codePoint = Character.isHighSurrogate(mText[charIndex])
            ? Character.toCodePoint(mText[charIndex], mText[charIndex + 1])
            : mText[charIndex];
        if (!EmojiWidthData.isRegionalIndicator(codePoint)) {
            return false;
        }
        final int end = EmojiWidth.clusterEnd(mText, charIndex, mSpaceUsed);
        return end == charIndex + Character.charCount(codePoint);
    }

    /**
     * B1: does a wide (display width 2) character start at {@code column}?
     *
     * <p>Called up to twice per written code point once a row holds any wide or surrogate
     * character; the scan resumes from the A1 memo ({@code mCachedColumn}/{@code mCachedCharIndex})
     * whenever the requested column is at or after it (the common left-to-right case), so a row is
     * filled in one linear pass instead of one pass per character (200x50 CJK write: 1344 → 1071 µs;
     * 10k mixed writes 26.5 → 21.9 ms).</p>
     *
     * <p>Do not route this through {@link #findStartOfColumn} instead (two lookups; "same index for
     * column and column+1" ⇒ wide): querying the column that follows a wide character takes the
     * "inside a wide char" branch, which drops the memo, so the very next lookup rescans from zero
     * — measured 20% <em>slower</em> than the original. The plain loop leaves the memo intact.</p>
     */
    private boolean wideDisplayCharacterStartingAt(int column) {
        if (column < 0 || column >= mColumns) {
            return false;
        }
        if (mHasCellLayout) {
            return (mCellDisplayWidth[column] & 0xFF) == 2;
        }
        int currentColumn;
        int currentCharIndex;
        if (canResumeColumnMemo(column)) {
            // Resume from the A1 memo; the invariant is the one findStartOfColumn() already relies on.
            currentColumn = mCachedColumn;
            currentCharIndex = mCachedCharIndex;
        } else {
            currentColumn = 0;
            currentCharIndex = 0;
        }
        while (currentCharIndex < mSpaceUsed) {
            final long cluster = EmojiWidth.clusterEndAndWidth(mText, currentCharIndex, mSpaceUsed);
            final int newCharIndex = (int) (cluster >>> 32);
            final int wcwidth = (int) cluster;
            if (wcwidth > 0) {
                if (currentColumn == column) {
                    return wcwidth == 2;
                }
                currentColumn += wcwidth;
                if (currentColumn > column) {
                    return false;
                }
            }
            currentCharIndex = newCharIndex;
        }
        return false;
    }

    /**
     * Whether the column-walk memo can be reused for a query starting at {@code column}.
     * The invariant is the one findStartOfColumn() already relies on.
     */
    private boolean canResumeColumnMemo(int column) {
        return column >= mCachedColumn && mCachedColumn >= 0
            && mCachedCharIndex >= 0 && mCachedCharIndex <= mSpaceUsed;
    }

    public void clear(long style) {
        noteContentChanged();
        Arrays.fill(mText, ' ');
        Arrays.fill(mStyle, style);
        Arrays.fill(mUnderlineColor, 0);
        mSpaceUsed = (short) mColumns;
        mHasNonOneWidthOrSurrogateChars = false;
        mCachedColumn = -1;
        mCachedCharIndex = -1;
        // E4: a cleared row is exactly the shape the renderer's blank fast path looks for.
        mBlankAndUniform = true;
        // G3: and it is uniformly styled across its whole width.
        mStyleUniformFrom = 0;
    }

    /**
     * E4: true when every cell of the row is a space under one single style.
     *
     * <p>When this holds, {@code getStyle(0)} is that style for every column, so the renderer can
     * skip the per-column scan and go straight to the single background rectangle.</p>
     */
    public boolean isBlankAndUniform() {
        return mBlankAndUniform;
    }

    /**
     * Replace one cell with a complete one-cell grapheme cluster.
     *
     * <p>Reflow normally writes a cluster one code point at a time. That is
     * invalid for a text-presentation sequence such as {@code ⌚︎}: the base
     * is two cells wide on its own, while the complete cluster is one cell.
     * At the last column the intermediate base write would throw before its
     * VS15 could narrow it. Installing the whole cluster atomically makes
     * only the final width visible to the row.</p>
     */
    void setOneCellCluster(int columnToSet, char[] chars, int start, int end, long style) {
        setOneCellCluster(columnToSet, chars, start, end, style, 0);
    }

    void setOneCellCluster(int columnToSet, char[] chars, int start, int end, long style,
                           int underlineColor) {
        validateOneCellCluster(columnToSet, chars, start, end);

        // If the target is the spacer of a wide character, clear that wide
        // character first so the target becomes an ordinary cell.
        if (columnToSet > 0 && wideDisplayCharacterStartingAt(columnToSet - 1)) {
            setChar(columnToSet - 1, ' ', style, false, underlineColor);
        }

        // The only caller reflows from a different row, so chars cannot alias mText and
        // the cluster needs no defensive copy.
        final int clusterLength = end - start;

        final int oldStart = findStartOfColumn(columnToSet);
        final long oldCluster = EmojiWidth.clusterEndAndWidth(mText, oldStart, mSpaceUsed);
        final int oldEnd = (int) (oldCluster >>> 32);
        final int oldWidth = (int) oldCluster;
        final int oldLength = oldEnd - oldStart;
        // A narrow replacement of a wide cluster leaves its former spacer as
        // a real blank cell, so the total row width does not change.
        final int freedBlank = oldWidth == 2 ? 1 : 0;
        final int replacementLength = clusterLength + freedBlank;
        final int newSpaceUsed = mSpaceUsed - oldLength + replacementLength;

        noteContentChanged();
        mBlankAndUniform = false;
        final long oldStyle = mStyle[columnToSet];
        final int oldUnderlineColor = mUnderlineColor[columnToSet];
        mStyle[columnToSet] = style;
        mUnderlineColor[columnToSet] = underlineColor;
        if (oldStyle != style || oldUnderlineColor != underlineColor) {
            noteStyleWritten(columnToSet);
        }
        mHasNonOneWidthOrSurrogateChars = true;

        final char[] text = ensureTextCapacity(newSpaceUsed);
        if (oldStart + replacementLength != oldEnd) {
            System.arraycopy(text, oldEnd, text, oldStart + replacementLength, mSpaceUsed - oldEnd);
        }
        System.arraycopy(chars, start, text, oldStart, clusterLength);
        if (freedBlank != 0) {
            text[oldStart + clusterLength] = ' ';
        }
        mSpaceUsed = (short) newSpaceUsed;
        mCachedColumn = -1;
        mCachedCharIndex = -1;
    }

    private void validateOneCellCluster(int columnToSet, char[] chars, int start, int end) {
        if (columnToSet < 0 || columnToSet >= mColumns || start < 0 || end > chars.length || start >= end) {
            throw new IllegalArgumentException("TerminalRow.setOneCellCluster(): columnToSet=" + columnToSet
                + ", start=" + start + ", end=" + end);
        }
        if (EmojiWidth.clusterWidthAtEnd(chars, start, end) != 1) {
            throw new IllegalArgumentException("TerminalRow.setOneCellCluster(): cluster is not one cell wide");
        }
    }

    /**
     * Write a contiguous run of printable ASCII bytes into one row.
     *
     * <p>Every byte is one cell wide and one Java char, so a plain row needs one
     * {@code arraycopy}, one style fill and one content-version bump instead of one full
     * {@link #setChar} call per character. Rows that already contain a wide, surrogate or
     * combining character fall back to {@code setChar} so overwriting a wide cell keeps the
     * row's cluster invariants.</p>
     */
    void setAsciiRun(int columnToSet, byte[] bytes, int offset, int length, long style) {
        if (length <= 0) {
            return;
        }
        validateAsciiRun(columnToSet, bytes, offset, length);
        if (mHasNonOneWidthOrSurrogateChars) {
            for (int i = 0; i < length; i++) {
                setChar(columnToSet + i, bytes[offset + i] & 0xFF, style);
            }
            return;
        }

        final int end = columnToSet + length;
        ensureTextCapacity(end);
        final boolean wasBlankAndUniform = mBlankAndUniform;
        final long uniformStyle = mStyle[0];
        final int uniformUnderlineColor = mUnderlineColor[0];
        // A blank uniform row already has this style and underline colour in every cell. If the
        // run uses that same style and the row's underline colour is already zero, the style /
        // underline fills and the uniform-suffix update are redundant; otherwise the fills are
        // required as usual.
        final boolean keepUniformStyle = wasBlankAndUniform && style == uniformStyle;
        final boolean keepUniformUnderlineColor = wasBlankAndUniform
            && uniformUnderlineColor == 0;
        noteContentChanged();
        final boolean hasNonSpace = copyAsciiBytes(bytes, offset, columnToSet, length);
        if (!keepUniformStyle) {
            Arrays.fill(mStyle, columnToSet, end, style);
        }
        if (!keepUniformStyle || !keepUniformUnderlineColor) {
            noteStyleRangeWritten(end);
        }
        if (!keepUniformUnderlineColor) {
            Arrays.fill(mUnderlineColor, columnToSet, end, 0);
        }
        // A full-row space run with one new style leaves the row blank and uniform even though
        // that style differs from the old one: every cell was overwritten and the style fill
        // covered the whole row. Only a partial overwrite, or any non-space byte, splits it.
        if (splitsBlankUniformRow(wasBlankAndUniform, hasNonSpace, keepUniformStyle,
                keepUniformUnderlineColor, columnToSet, end)) {
            mBlankAndUniform = false;
        }
        if (mSpaceUsed < end) {
            mSpaceUsed = (short) end;
            // The memoized scan may have stopped at the old end.
            mCachedColumn = -1;
            mCachedCharIndex = -1;
        }
    }

    private void validateAsciiRun(int columnToSet, byte[] bytes, int offset, int length) {
        if (columnToSet < 0 || columnToSet + length > mColumns
                || offset < 0 || offset + length > bytes.length) {
            throw new IllegalArgumentException("TerminalRow.setAsciiRun(): column=" + columnToSet
                + ", length=" + length + ", columns=" + mColumns + ", offset=" + offset
                + ", bytes=" + bytes.length);
        }
    }

    /** Copy one byte per cell into {@code mText}; true when any byte is not a space. */
    private boolean copyAsciiBytes(byte[] bytes, int offset, int columnToSet, int length) {
        boolean hasNonSpace = false;
        for (int i = 0; i < length; i++) {
            final int value = bytes[offset + i] & 0xFF;
            mText[columnToSet + i] = (char) value;
            if (value != ' ') {
                hasNonSpace = true;
            }
        }
        return hasNonSpace;
    }

    private boolean splitsBlankUniformRow(boolean wasBlankAndUniform, boolean hasNonSpace,
            boolean keepUniformStyle, boolean keepUniformUnderlineColor,
            int columnToSet, int end) {
        if (!wasBlankAndUniform) {
            return false;
        }
        if (hasNonSpace) {
            return true;
        }
        return (!keepUniformStyle || !keepUniformUnderlineColor)
            && (columnToSet != 0 || end != mColumns);
    }

    // https://github.com/steven676/Android-Terminal-Emulator/commit/9a47042620bec87617f0b4f5d50568535668fe26
    public void setChar(int columnToSet, int codePoint, long style) {
        setChar(columnToSet, codePoint, style, false, 0);
    }

    /**
     * Set a cell, optionally forcing {@code codePoint} to be appended to the
     * cluster already at {@code columnToSet}.
     *
     * <p>The forced form exists for code points that have a non-zero width on
     * their own but belong to the previous cluster: the base after a ZWJ, or
     * the second regional indicator of a flag. Those code points must not be
     * inserted as a new cell merely because their standalone width is 1 or 2.</p>
     */
    void setChar(int columnToSet, int codePoint, long style, boolean forceCombining) {
        setChar(columnToSet, codePoint, style, forceCombining, 0);
    }

    void setChar(int columnToSet, int codePoint, long style, boolean forceCombining,
                 int underlineColor) {
        if (columnToSet  < 0 || columnToSet >= mStyle.length)
        {
            throw new IllegalArgumentException("TerminalRow.setChar(): columnToSet=" + columnToSet + ", codePoint=" + codePoint + ", style=" + style);
        }

        noteContentChanged();
        // E4: read the reference style *before* overwriting it, otherwise a space written with a
        // foreign style at column 0 would compare equal to itself and leave the flag wrongly set.
        final boolean wasBlankAndUniform = mBlankAndUniform;
        final long uniformStyle = mStyle[0];
        final int uniformUnderlineColor = mUnderlineColor[0];
        final long oldStyle = mStyle[columnToSet];
        final int oldUnderlineColor = mUnderlineColor[columnToSet];
        mStyle[columnToSet] = style;
        mUnderlineColor[columnToSet] = underlineColor;
        // G3: keep the uniform-style-suffix bound valid (see the field's comment). Writing the
        // exact style and underline colour already present at this column creates no boundary,
        // so an emoji row painted entirely in the row's default style stays uniform.
        if (oldStyle != style || oldUnderlineColor != underlineColor) {
            noteStyleWritten(columnToSet);
        }
        if (wasBlankAndUniform && (codePoint != ' ' || style != uniformStyle
                || underlineColor != uniformUnderlineColor)) {
            mBlankAndUniform = false;
        }

        final int newCodePointDisplayWidth = forceCombining ? 0 : WcWidth.width(codePoint);

        if (!mHasNonOneWidthOrSurrogateChars) {
            if (codePoint >= Character.MIN_SUPPLEMENTARY_CODE_POINT || newCodePointDisplayWidth != 1) {
                mHasNonOneWidthOrSurrogateChars = true;
            } else {
                mText[columnToSet] = (char) codePoint;
                return;
            }
        }

        final boolean newIsCombining = forceCombining || newCodePointDisplayWidth <= 0;

        boolean wasExtraColForWideChar = columnToSet > 0 && wideDisplayCharacterStartingAt(columnToSet - 1);

        if (newIsCombining) {
            // When standing at second half of wide character and inserting combining:
            if (wasExtraColForWideChar) {
                columnToSet--;
            }
        } else {
            // Check if we are overwriting the second half of a wide character starting at the previous column:
            if (wasExtraColForWideChar) {
                setChar(columnToSet - 1, ' ', style, false, underlineColor);
            }
            // Check if we are overwriting the first half of a wide character starting at the next column:
            boolean overwritingWideCharInNextColumn = newCodePointDisplayWidth == 2 && wideDisplayCharacterStartingAt(columnToSet + 1);
            if (overwritingWideCharInNextColumn) {
                setChar(columnToSet + 1, ' ', style, false, underlineColor);
            }
        }

        char[] text = mText;
        final int oldStartOfColumnIndex = findStartOfColumn(columnToSet);
        final int oldCodePointDisplayWidth = EmojiWidth.clusterWidth(text, oldStartOfColumnIndex, mSpaceUsed);

        int oldCharactersUsedForColumn;
        if (columnToSet + oldCodePointDisplayWidth < mColumns) {
            int oldEndOfColumnIndex = findStartOfColumn(columnToSet + oldCodePointDisplayWidth);
            oldCharactersUsedForColumn = oldEndOfColumnIndex - oldStartOfColumnIndex;
        } else {
            // Last character.
            oldCharactersUsedForColumn = mSpaceUsed - oldStartOfColumnIndex;
        }

        // If MAX_COMBINING_CHARACTERS_PER_COLUMN already exist in column, then ignore adding additional combining characters.
        if (newIsCombining) {
            int combiningCharsCount = WcWidth.zeroWidthCharsCount(mText, oldStartOfColumnIndex, oldStartOfColumnIndex + oldCharactersUsedForColumn);
            if (combiningCharsCount >= MAX_COMBINING_CHARACTERS_PER_COLUMN)
            {
                return;
            }
        }

        int newCharactersUsedForColumn = Character.charCount(codePoint);
        if (newIsCombining) {
            // Combining characters are added to the contents of the column instead of overwriting them, so that they
            // modify the existing contents.
            // FIXME: Unassigned characters also get width=0.
            newCharactersUsedForColumn += oldCharactersUsedForColumn;
        }

        int oldNextColumnIndex = oldStartOfColumnIndex + oldCharactersUsedForColumn;
        int newNextColumnIndex = oldStartOfColumnIndex + newCharactersUsedForColumn;

        final int javaCharDifference = newCharactersUsedForColumn - oldCharactersUsedForColumn;
        if (javaCharDifference > 0) {
            // Shift the rest of the line right.
            int oldCharactersAfterColumn = mSpaceUsed - oldNextColumnIndex;
            text = ensureTextCapacity(mSpaceUsed + javaCharDifference);
            System.arraycopy(text, oldNextColumnIndex, text, newNextColumnIndex, oldCharactersAfterColumn);
            // A1: char indices shifted → the memoized column→index map is no longer valid.
            mCachedColumn = -1;
        } else if (javaCharDifference < 0) {
            // Shift the rest of the line left.
            System.arraycopy(text, oldNextColumnIndex, text, newNextColumnIndex, mSpaceUsed - oldNextColumnIndex);
            // A1: char indices shifted → invalidate the memoized column→index map.
            mCachedColumn = -1;
        }
        mSpaceUsed += javaCharDifference;

        // Store char. A combining character is stored at the end of the existing contents so that it modifies them:
        //noinspection ResultOfMethodCallIgnored - since we already now how many java chars is used.
        Character.toChars(codePoint, text, oldStartOfColumnIndex + (newIsCombining ? oldCharactersUsedForColumn : 0));

        // A combining continuation can change the whole cluster's width. VS16,
        // keycaps, skin-tone modifiers, the second regional indicator and a ZWJ
        // base widen it; VS15 (text presentation) narrows an emoji-presentation
        // base from two cells to one. The per-code-point branches below only see
        // the zero-width mark, so adjust the row's implicit spacer cell here.
        if (newIsCombining) {
            final int newClusterWidth = EmojiWidth.clusterWidth(text, oldStartOfColumnIndex, mSpaceUsed);
            if (newClusterWidth > oldCodePointDisplayWidth) {
                consumeColumns(newNextColumnIndex, newClusterWidth - oldCodePointDisplayWidth);
            } else if (newClusterWidth < oldCodePointDisplayWidth) {
                // Narrowing frees the old second cell. Put a blank back where
                // the wide glyph's implicit spacer used to be, or the row loses
                // one column (⌚ followed by VS15 used to become seven columns
                // wide on an eight-column row).
                final int freedColumns = oldCodePointDisplayWidth - newClusterWidth;
                text = ensureTextCapacity(mSpaceUsed + freedColumns);
                System.arraycopy(text, newNextColumnIndex, text,
                    newNextColumnIndex + freedColumns, mSpaceUsed - newNextColumnIndex);
                Arrays.fill(text, newNextColumnIndex, newNextColumnIndex + freedColumns, ' ');
                mCachedColumn = -1;
                mSpaceUsed += freedColumns;
            }
        }

        if (oldCodePointDisplayWidth == 2 && newCodePointDisplayWidth == 1) {
            // Replace second half of wide char with a space. Which mean that we actually add a ' ' java character.
            text = ensureTextCapacity(mSpaceUsed + 1);
            System.arraycopy(text, newNextColumnIndex, text, newNextColumnIndex + 1, mSpaceUsed - newNextColumnIndex);
            text[newNextColumnIndex] = ' ';
            // A1: char indices shifted → invalidate the memoized column→index map.
            mCachedColumn = -1;

            ++mSpaceUsed;
        } else if (oldCodePointDisplayWidth == 1 && newCodePointDisplayWidth == 2) {
            if (columnToSet == mColumns - 1) {
                throw new IllegalArgumentException("Cannot put wide character in last column");
            } else if (columnToSet == mColumns - 2) {
                // Truncate the line to the second part of this wide char:
                mSpaceUsed = (short) newNextColumnIndex;
            } else {
                // Overwrite the contents of the next column, which mean we actually remove java characters. Due to the
                // check at the beginning of this method we know that we are not overwriting a wide char.
                int newNextNextColumnIndex = newNextColumnIndex + (Character.isHighSurrogate(mText[newNextColumnIndex]) ? 2 : 1);
                int nextLen = newNextNextColumnIndex - newNextColumnIndex;

                // Shift the array leftwards.
                System.arraycopy(text, newNextNextColumnIndex, text, newNextColumnIndex, mSpaceUsed - newNextNextColumnIndex);
                // A1: char indices shifted → invalidate the memoized column→index map.
                mCachedColumn = -1;
                mSpaceUsed -= nextLen;
            }
        }
    }

    /**
     * Remove {@code columnCount} display columns starting at {@code charIndex}.
     *
     * <p>Used when a combining continuation widens the cluster immediately to
     * the left. Only the consumed columns disappear; if the last consumed cell
     * is the first half of a wide cluster, its remaining half stays as a blank
     * cell. This keeps the row's total width equal to {@link #mColumns} even
     * when the next cell is a supplementary emoji rather than a plain space.</p>
     */
    private void consumeColumns(int charIndex, int columnCount) {
        char[] text = mText;
        int remaining = columnCount;
        while (remaining > 0 && charIndex < mSpaceUsed) {
            final long cluster = EmojiWidth.clusterEndAndWidth(text, charIndex, mSpaceUsed);
            final int end = (int) (cluster >>> 32);
            final int width = (int) cluster;
            final int length = end - charIndex;
            if (width <= 0) {
                // A stray zero-width cluster owns no column, so drop it and
                // keep looking for the columns that must be consumed.
                System.arraycopy(text, end, text, charIndex, mSpaceUsed - end);
                mSpaceUsed -= length;
                continue;
            }
            if (width > remaining) {
                final int keep = width - remaining;
                System.arraycopy(text, end, text, charIndex + keep, mSpaceUsed - end);
                Arrays.fill(text, charIndex, charIndex + keep, ' ');
                mSpaceUsed += keep - length;
                remaining = 0;
            } else {
                System.arraycopy(text, end, text, charIndex, mSpaceUsed - end);
                mSpaceUsed -= length;
                remaining -= width;
            }
        }
        if (remaining > 0) {
            throw new IllegalArgumentException("Cannot widen cluster past the end of the row");
        }
        mCachedColumn = -1;
    }

    boolean isBlank() {
        for (int charIndex = 0, charLen = getSpaceUsed(); charIndex < charLen; charIndex++)
        {
            if (mText[charIndex] != ' ') {
                return false;
            }
        }
        return true;
    }

    /**
     * Replace this row's content with a backend snapshot row.
     *
     * <p>The snapshot cell layout is the same packed layout this class keeps in {@link #mText},
     * so the copy is a pair of array copies plus the derived fast-path flags. The row adopts the
     * snapshot row's content generation so renderer caches can follow the same content when it
     * moves to another viewport slot during scrolling; {@link #mContentVersion} also advances so
     * any caller comparing versions still sees a fresh row.</p>
     */
    void copyFromSnapshot(ScreenSnapshot.RowSnapshot source) {
        final int columns = source.getColumns();
        if (columns != mColumns) {
            throw new IllegalArgumentException("Snapshot columns " + columns
                    + " do not match row columns " + mColumns);
        }

        final int charsUsed = source.getCharsUsed();
        final char[] text = ensureTextCapacity(charsUsed);
        if (charsUsed > 0) {
            System.arraycopy(source.getText(), 0, text, 0, charsUsed);
        }
        if (columns > 0) {
            System.arraycopy(source.getStyleArray(), 0, mStyle, 0, columns);
            System.arraycopy(source.getUnderlineColorArray(), 0, mUnderlineColor, 0, columns);
        }
        mSpaceUsed = (short) charsUsed;
        mLineWrap = source.isLineWrap();
        mCachedColumn = -1;

        if (source.hasCellLayout()) {
            ensureCellLayoutCapacity(columns);
            if (columns > 0) {
                System.arraycopy(source.getCellTextStartArray(), 0, mCellTextStart, 0, columns);
                System.arraycopy(source.getCellTextLengthArray(), 0, mCellTextLength, 0, columns);
                System.arraycopy(source.getCellDisplayWidthArray(), 0, mCellDisplayWidth, 0, columns);
            }
            mHasCellLayout = true;
            // Native snapshots precompute all three derived flags while validating the row on
            // the worker thread, so the main-thread copy only copies the packed arrays.
            mHasNonOneWidthOrSurrogateChars = source.hasComplexCellLayout();
            mBlankAndUniform = source.isBlankAndUniformSummary();
            mStyleUniformFrom = Math.min(mColumns, source.getStyleUniformFromSummary());
        } else if (source.hasNativeRowSummaries()) {
            // Simple native row: one char per column and all display widths 1. Use the
            // precomputed summaries instead of rescanning the text and style arrays here.
            mHasCellLayout = false;
            mHasNonOneWidthOrSurrogateChars = source.hasComplexCellLayout();
            mBlankAndUniform = source.isBlankAndUniformSummary();
            mStyleUniformFrom = Math.min(mColumns, source.getStyleUniformFromSummary());
        } else {
            mHasCellLayout = false;
            boolean complex = false;
            for (int column = 0; column < columns; column++) {
                final char c = text[column];
                if (Character.isHighSurrogate(c) || WcWidth.width(c) != 1) {
                    complex = true;
                    break;
                }
            }
            mHasNonOneWidthOrSurrogateChars = complex;

            boolean blankAndUniform = !complex;
            if (blankAndUniform && columns > 0) {
                final long uniformStyle = mStyle[0];
                final int uniformUnderlineColor = mUnderlineColor[0];
                for (int column = 0; column < columns; column++) {
                    if (text[column] != ' ' || mStyle[column] != uniformStyle
                            || mUnderlineColor[column] != uniformUnderlineColor) {
                        blankAndUniform = false;
                        break;
                    }
                }
            }
            mBlankAndUniform = blankAndUniform;

            int uniformFrom = columns;
            if (blankAndUniform && columns > 0) {
                // The blank-uniform scan just proved every style and underline entry matches.
                uniformFrom = 0;
            } else if (columns > 0) {
                final long lastStyle = mStyle[columns - 1];
                final int lastUnderlineColor = mUnderlineColor[columns - 1];
                int column = columns - 1;
                while (column >= 0 && mStyle[column] == lastStyle
                        && mUnderlineColor[column] == lastUnderlineColor) {
                    column--;
                }
                uniformFrom = column + 1;
            }
            mStyleUniformFrom = Math.min(mColumns, uniformFrom);
        }

        mContentVersion++;
        mSourceGeneration = source.getContentGeneration();
    }

    private void ensureCellLayoutCapacity(int size) {
        if (mCellTextStart.length < size) {
            mCellTextStart = new int[size];
        }
        if (mCellTextLength.length < size) {
            mCellTextLength = new short[size];
        }
        if (mCellDisplayWidth.length < size) {
            mCellDisplayWidth = new byte[size];
        }
    }

    public int getColumns() {
        return mColumns;
    }

    /** Whether the backend cell layout arrays below are valid for this row. */
    public boolean hasCellLayout() {
        return mHasCellLayout;
    }

    /** Start index in {@link #mText} of the cell at {@code column}. */
    public int getCellTextStart(int column) {
        return mCellTextStart[column];
    }

    /** Number of Java chars in {@link #mText} that belong to the cell at {@code column}. */
    public int getCellTextLength(int column) {
        return mCellTextLength[column] & 0xFFFF;
    }

    /** Terminal display width (0, 1 or 2) of the cell at {@code column}. */
    public int getCellDisplayWidth(int column) {
        return mCellDisplayWidth[column] & 0xFF;
    }

    /**
     * Packed layout of one native cell: Java-char length in bits 16..31 and terminal display
     * width in bits 0..7. Lets the hot renderer paths that need both values pay one array
     * lookup and one method call per cell instead of two.
     */
    public int getCellLayout(int column) {
        return ((mCellTextLength[column] & 0xFFFF) << 16)
            | (mCellDisplayWidth[column] & 0xFF);
    }

    public final long getStyle(int column) {
        return mStyle[column];
    }

    /**
     * Encoded underline colour of a cell (palette index or ARGB); only meaningful when the cell's
     * style carries {@link TextStyle#CHARACTER_ATTRIBUTE_UNDERLINE_COLOR}.
     */
    public final int getUnderlineColor(int column) {
        return mUnderlineColor[column];
    }

    /**
     * Whether this row may contain code points whose display width != 1 (wide CJK, zero-width
     * combining) or surrogate pairs. When this is false the row is guaranteed to hold exactly one
     * {@code char} per column, so {@code mText[column]} is the code point of {@code column} and
     * the renderer can walk the row without any wcwidth/surrogate handling.
     *
     * <p>Read-only accessor for {@link #mHasNonOneWidthOrSurrogateChars} — the field is
     * package-private and the renderer lives in another package.</p>
     */
    public boolean hasNonOneWidthOrSurrogateChars() {
        return mHasNonOneWidthOrSurrogateChars;
    }

}
