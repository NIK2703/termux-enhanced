package com.termux.terminal;

/**
 * Read-only view of the visible Ghostty viewport, kept for the existing view/renderer API.
 *
 * <p>The mutable Java buffer that used to live here was the terminal engine. The engine is now
 * {@link GhosttyTerminalContent} owned by {@link GhosttySessionWorker}; this class only exposes
 * the latest published frame with the same coordinate system the renderer and selection code
 * already use: external row {@code 0} is the top row of the visible screen and negative values
 * address scrollback.</p>
 */
public final class TerminalBuffer {

    private final TerminalEmulator mEmulator;

    TerminalBuffer(TerminalEmulator emulator) {
        mEmulator = emulator;
    }

    public int getActiveRows() {
        return mEmulator.getRows();
    }

    public int getActiveTranscriptRows() {
        return mEmulator.getActiveTranscriptRows();
    }

    /** A row in external coordinates, or a blank row when outside the published viewport. */
    public TerminalRow getLineOrBlank(int externalRow) {
        return mEmulator.getLineOrBlank(externalRow);
    }

    public boolean isRowDirty(int externalRow) {
        return mEmulator.isRowDirty(externalRow);
    }

    public void clearRowDirty(int externalRow) {
        mEmulator.clearRowDirty(externalRow);
    }

    public void markRowDirty(int externalRow) {
        mEmulator.markRowDirty(externalRow);
    }

    public boolean isAllDirty() {
        return mEmulator.isAllDirty();
    }

    public void clearDirtyState() {
        mEmulator.clearDirtyState();
    }

    public String getSelectedText(int selX1, int selY1, int selX2, int selY2) {
        return mEmulator.getSelectedText(selX1, selY1, selX2, selY2);
    }

    public String getSelectedText(int selX1, int selY1, int selX2, int selY2,
                                  boolean joinBackLines) {
        return getSelectedText(selX1, selY1, selX2, selY2);
    }

    public String getSelectedText(int selX1, int selY1, int selX2, int selY2,
                                  boolean joinBackLines, boolean joinFullLines) {
        return getSelectedText(selX1, selY1, selX2, selY2);
    }

    public String getWordAtLocation(int x, int y) {
        return mEmulator.getWordAtLocation(x, y);
    }

    /** Full transcript with wrapped lines joined back together. */
    public String getTranscriptTextWithFullLinesJoined() {
        return mEmulator.getTranscriptText(true);
    }

    /** Transcript with terminal line breaks preserved. */
    public String getTranscriptTextWithoutJoinedLines() {
        return mEmulator.getTranscriptText(false);
    }

    /**
     * Map an external row to a stable monotonically increasing buffer index.
     *
     * <p>The view only compares the value across frames to detect that the content under a
     * fixed scroll offset moved. Adding the live scrollback size makes the index change exactly
     * when the transcript grows, which is the same signal the old mutable buffer provided.</p>
     */
    public int externalToInternalRow(int externalRow) {
        return mEmulator.getActiveTranscriptRows() + externalRow;
    }
}
