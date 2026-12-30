package com.termux.terminal;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Fixed-size lightweight live state published by the native worker for overlays, selection
 * handles and diagnostics.
 *
 * <p>One O(1) direct-buffer fill per publication carries selection handles/autoscroll,
 * viewport coordinates, the current palette and the Kitty placement generation. The buffer
 * layout is native-endian and matches {@code termux_ghostty_session_fill_live_state}.</p>
 */
public final class TerminalLiveState {

    public static final int PALETTE_LENGTH = 259;
    public static final int BUFFER_BYTES = (6 * 4) + 8 + (6 * 4) + 8 + (PALETTE_LENGTH * 4);

    public static final int SELECTION_FLAG_PRESENT = 1 << 0;
    public static final int SELECTION_FLAG_RECTANGLE = 1 << 1;
    public static final int SELECTION_FLAG_REVERSED = 1 << 2;
    public static final int SELECTION_FLAG_HAS_ENDPOINTS = 1 << 3;

    public static final int SELECTION_AUTOSCROLL_NONE = 0;
    public static final int SELECTION_AUTOSCROLL_UP = 1;
    public static final int SELECTION_AUTOSCROLL_DOWN = 2;

    private static final int MAGIC = 0x544c5331;
    private static final int VERSION = 1;
    private static final TerminalLiveState EMPTY = new TerminalLiveState(
        0L, 0, 0, 0, Integer.MIN_VALUE, 0, 0, -1, -1, -1, -1, 0L,
        TerminalColors.COLOR_SCHEME.mDefaultColors.clone());

    /** Publication sequence this state belongs to; 0 until assigned by the worker. */
    public long frameSequence;
    public final long selectionRevision;
    public final int selectionFlags;
    public final int selectionAutoscroll;
    public final int topRow;
    public final int rows;
    public final int columns;
    public final int activeTranscriptRows;
    public final int anchorCol;
    public final int anchorRow;
    public final int focusCol;
    public final int focusRow;
    public final long imageStorageGeneration;
    public final int[] palette;

    private TerminalLiveState(long selectionRevision, int selectionFlags, int selectionAutoscroll,
                              int topRow, int rows, int columns, int activeTranscriptRows,
                              int anchorCol, int anchorRow, int focusCol, int focusRow,
                              long imageStorageGeneration, int[] palette) {
        this.selectionRevision = selectionRevision;
        this.selectionFlags = selectionFlags;
        this.selectionAutoscroll = selectionAutoscroll;
        this.topRow = topRow;
        this.rows = rows;
        this.columns = columns;
        this.activeTranscriptRows = activeTranscriptRows;
        this.anchorCol = anchorCol;
        this.anchorRow = anchorRow;
        this.focusCol = focusCol;
        this.focusRow = focusRow;
        this.imageStorageGeneration = imageStorageGeneration;
        this.palette = palette;
    }

    public static TerminalLiveState empty() {
        return EMPTY;
    }

    public boolean hasSelection() {
        return (selectionFlags & SELECTION_FLAG_PRESENT) != 0;
    }

    public boolean hasSelectionEndpoints() {
        return (selectionFlags & SELECTION_FLAG_HAS_ENDPOINTS) != 0;
    }

    public boolean isSelectionRectangle() {
        return (selectionFlags & SELECTION_FLAG_RECTANGLE) != 0;
    }

    public boolean isSelectionReversed() {
        return (selectionFlags & SELECTION_FLAG_REVERSED) != 0;
    }

    /** Parse one native fill result, returning null when the buffer is invalid or incomplete. */
    static TerminalLiveState parse(ByteBuffer buffer, int bytes) {
        if (bytes != BUFFER_BYTES || buffer.capacity() < BUFFER_BYTES) {
            return null;
        }
        buffer.position(0);
        buffer.limit(BUFFER_BYTES);
        final int magic = buffer.getInt();
        final int version = buffer.getInt();
        if (magic != MAGIC || version != VERSION) {
            return null;
        }
        final int topRow = buffer.getInt();
        final int rows = buffer.getInt();
        final int columns = buffer.getInt();
        final int activeTranscriptRows = buffer.getInt();
        final long selectionRevision = buffer.getLong();
        final int selectionFlags = buffer.getInt();
        final int selectionAutoscroll = buffer.getInt() & 0x3;
        final int anchorCol = buffer.getInt();
        final int anchorRow = buffer.getInt();
        final int focusCol = buffer.getInt();
        final int focusRow = buffer.getInt();
        final long imageStorageGeneration = buffer.getLong();
        final int[] palette = new int[PALETTE_LENGTH];
        for (int i = 0; i < palette.length; i++) {
            palette[i] = buffer.getInt();
        }
        return new TerminalLiveState(selectionRevision, selectionFlags, selectionAutoscroll,
            topRow, rows, columns, activeTranscriptRows, anchorCol, anchorRow, focusCol, focusRow,
            imageStorageGeneration, palette);
    }
}
