package com.termux.terminal;

/**
 * Immutable set of OSC 133 prompt starts for the scrollbar marks.
 *
 * <p>Rows are external terminal coordinates at the moment {@link #getGeneration()}
 * was filled. {@link #getRowOffset()} accounts for output that arrived after that
 * fill: the effective row of a mark is {@code row + rowOffset}. The worker owns
 * both values; the UI must not apply the session scroll counter again.</p>
 *
 * <p>{@link #getScreenRows()} is the live screen height at the same fill. The
 * scrollbar maps history into the track above the thumb and the live screen into
 * the thumb-height band at the bottom, so it needs that height to place marks in
 * the visible part of the output.</p>
 */
public final class PromptMarksSnapshot {

    /** Practical cap shared by the native fill and the worker scratch buffer. */
    public static final int MAX_ROWS = 4096;

    private static final int[] EMPTY_ROWS = new int[0];
    private static final PromptMarksSnapshot EMPTY =
        new PromptMarksSnapshot(EMPTY_ROWS, 0, 0, 0, 0L);

    private final int[] mRows;
    private final int mRowOffset;
    private final int mTranscriptRows;
    private final int mScreenRows;
    private final long mGeneration;

    public PromptMarksSnapshot(int[] rows, int rowOffset, int transcriptRows, int screenRows,
                               long generation) {
        if (rows == null) {
            throw new IllegalArgumentException("rows must not be null");
        }
        if (rows.length > MAX_ROWS) {
            throw new IllegalArgumentException("rows exceeds MAX_ROWS: " + rows.length);
        }
        mRows = rows;
        mRowOffset = rowOffset;
        mTranscriptRows = transcriptRows;
        mScreenRows = screenRows;
        mGeneration = generation;
    }

    public static PromptMarksSnapshot empty() {
        return EMPTY;
    }

    public int getRowCount() {
        return mRows.length;
    }

    public int getRow(int index) {
        if (index < 0 || index >= mRows.length) {
            throw new IndexOutOfBoundsException("row index out of range: " + index);
        }
        return mRows[index];
    }

    public int getRowOffset() {
        return mRowOffset;
    }

    public int getTranscriptRows() {
        return mTranscriptRows;
    }

    /** Number of rows in the live screen when this snapshot was filled. */
    public int getScreenRows() {
        return mScreenRows;
    }

    public long getGeneration() {
        return mGeneration;
    }

    public boolean isEmpty() {
        return mRows.length == 0;
    }

    /** Compares content while ignoring the publication frame sequence. */
    public boolean hasSameContent(PromptMarksSnapshot other) {
        if (other == null
            || mRowOffset != other.mRowOffset
            || mTranscriptRows != other.mTranscriptRows
            || mScreenRows != other.mScreenRows
            || mGeneration != other.mGeneration
            || mRows.length != other.mRows.length) {
            return false;
        }
        for (int index = 0; index < mRows.length; index++) {
            if (mRows[index] != other.mRows[index]) {
                return false;
            }
        }
        return true;
    }
}
