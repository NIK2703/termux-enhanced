package com.termux.terminal;

/**
 * Immutable copy of the emulator state needed for one full-frame render.
 *
 * <p>The copy is made on the main thread while the emulator is quiescent. A background thread can
 * then paint it with {@code TerminalRenderer} while the emulator keeps processing output. Rows are
 * copied into their own {@link TerminalRow} instances; the snapshot never exposes a live row.</p>
 */
public final class TerminalRenderSnapshot implements TerminalRenderSource {

    private final int columns;
    private final int rows;
    private final int cursorCol;
    private final int cursorRow;
    private final int cursorStyle;
    private final int activeTranscriptRows;
    private final boolean cursorVisible;
    private final boolean cursorEnabled;
    private final boolean reverseVideo;
    private final int cursorOverrideColor;
    private final int[] palette;
    private final long paletteHash;
    private final int firstExternalRow;
    private final TerminalRow[] lines;
    private final int cellWidthPixels;
    private final int cellHeightPixels;
    private final long selectionRevision;
    private final boolean selectionPresent;
    private final boolean selectionEndpoints;
    private final boolean selectionRectangle;
    private final boolean selectionReversed;
    private final int selectionAutoscroll;
    private final boolean selectionDragged;
    private final int selectionClickCount;
    private final int selectionBehavior;
    private final int selectionAnchorRow;
    private final int selectionAnchorCol;
    private final int selectionFocusRow;
    private final int selectionFocusCol;
    private final int[] selectionStartCols;
    private final int[] selectionEndCols;

    private TerminalRenderSnapshot(int columns, int rows, int cursorCol, int cursorRow,
                                   int cursorStyle, int activeTranscriptRows,
                                   boolean cursorVisible, boolean cursorEnabled,
                                   boolean reverseVideo, int cursorOverrideColor,
                                   int[] palette, int firstExternalRow, TerminalRow[] lines,
                                   int cellWidthPixels, int cellHeightPixels,
                                   long selectionRevision, boolean selectionPresent,
                                   boolean selectionEndpoints, boolean selectionRectangle,
                                   boolean selectionReversed, int selectionAutoscroll,
                                   boolean selectionDragged, int selectionClickCount,
                                   int selectionBehavior, int selectionAnchorRow,
                                   int selectionAnchorCol, int selectionFocusRow,
                                   int selectionFocusCol, int[] selectionStartCols,
                                   int[] selectionEndCols) {
        this.columns = columns;
        this.rows = rows;
        this.cursorCol = cursorCol;
        this.cursorRow = cursorRow;
        this.cursorStyle = cursorStyle;
        this.activeTranscriptRows = activeTranscriptRows;
        this.cursorVisible = cursorVisible;
        this.cursorEnabled = cursorEnabled;
        this.reverseVideo = reverseVideo;
        this.cursorOverrideColor = cursorOverrideColor;
        this.palette = palette;
        this.paletteHash = TerminalRenderSource.hashPalette(palette);
        this.firstExternalRow = firstExternalRow;
        this.lines = lines;
        this.cellWidthPixels = cellWidthPixels;
        this.cellHeightPixels = cellHeightPixels;
        this.selectionRevision = selectionRevision;
        this.selectionPresent = selectionPresent;
        this.selectionEndpoints = selectionEndpoints;
        this.selectionRectangle = selectionRectangle;
        this.selectionReversed = selectionReversed;
        this.selectionAutoscroll = selectionAutoscroll;
        this.selectionDragged = selectionDragged;
        this.selectionClickCount = selectionClickCount;
        this.selectionBehavior = selectionBehavior;
        this.selectionAnchorRow = selectionAnchorRow;
        this.selectionAnchorCol = selectionAnchorCol;
        this.selectionFocusRow = selectionFocusRow;
        this.selectionFocusCol = selectionFocusCol;
        this.selectionStartCols = selectionStartCols;
        this.selectionEndCols = selectionEndCols;
    }

    /**
     * Capture the visible window that starts at {@code topRow}.
     *
     * <p>{@code topRow} is clamped exactly like the live renderer clamps it, so the returned
     * snapshot's {@link #getTopRow()} can be passed back to the renderer unchanged.</p>
     */
    public static TerminalRenderSnapshot capture(TerminalRenderSource source, int topRow) {
        final int columns = source.getColumns();
        final int rows = source.getRows();
        if (columns <= 0 || rows <= 0) {
            throw new IllegalArgumentException("Invalid terminal size: " + columns + "x" + rows);
        }
        final int activeTranscriptRows = source.getActiveTranscriptRows();
        final int firstRow = Math.min(0, Math.max(topRow, -activeTranscriptRows));
        final TerminalRow[] lines = new TerminalRow[rows];
        final boolean selectionPresent = source.hasSelection();
        final int[] selectionStartCols = new int[rows];
        final int[] selectionEndCols = new int[rows];
        for (int i = 0; i < rows; i++) {
            final int externalRow = firstRow + i;
            lines[i] = new TerminalRow(source.getLineOrBlank(externalRow));
            if (selectionPresent) {
                selectionStartCols[i] = source.getSelectionStartCol(externalRow);
                selectionEndCols[i] = source.getSelectionEndCol(externalRow);
            } else {
                selectionStartCols[i] = -1;
                selectionEndCols[i] = -1;
            }
        }
        return new TerminalRenderSnapshot(columns, rows, source.getCursorCol(), source.getCursorRow(),
                source.getCursorStyle(), activeTranscriptRows, source.shouldCursorBeVisible(),
                source.isCursorEnabled(), source.isReverseVideo(),
                source.getCursorOverrideColor(), source.getPalette().clone(),
                firstRow, lines, source.getCellWidthPixels(), source.getCellHeightPixels(),
                source.getSelectionRevision(), selectionPresent, source.hasSelectionEndpoints(),
                source.isSelectionRectangle(), source.isSelectionReversed(),
                source.getSelectionAutoscroll(), source.isSelectionDragged(),
                source.getSelectionClickCount(), source.getSelectionBehavior(),
                source.getSelectionAnchorRow(), source.getSelectionAnchorCol(),
                source.getSelectionFocusRow(), source.getSelectionFocusCol(),
                selectionStartCols, selectionEndCols);
    }

    /** First external row captured by this snapshot; pass it to the renderer as {@code topRow}. */
    public int getTopRow() {
        return firstExternalRow;
    }

    @Override
    public int getColumns() {
        return columns;
    }

    @Override
    public int getRows() {
        return rows;
    }

    @Override
    public int getCursorCol() {
        return cursorCol;
    }

    @Override
    public int getCursorRow() {
        return cursorRow;
    }

    @Override
    public boolean shouldCursorBeVisible() {
        return cursorVisible;
    }

    @Override
    public boolean isCursorEnabled() {
        return cursorEnabled;
    }

    @Override
    public int getCursorStyle() {
        return cursorStyle;
    }

    @Override
    public boolean isReverseVideo() {
        return reverseVideo;
    }

    @Override
    public int getCursorOverrideColor() {
        return cursorOverrideColor;
    }

    @Override
    public int[] getPalette() {
        return palette;
    }

    @Override
    public long getPaletteHash(int cursorOverrideColor) {
        return 31L * paletteHash + cursorOverrideColor;
    }

    @Override
    public int getActiveTranscriptRows() {
        return activeTranscriptRows;
    }

    @Override
    public TerminalRow getLineOrBlank(int externalRow) {
        final int index = externalRow - firstExternalRow;
        if (index < 0 || index >= lines.length) {
            throw new IllegalArgumentException("Row " + externalRow + " is outside the snapshot ["
                    + firstExternalRow + ", " + (firstExternalRow + lines.length) + ")");
        }
        return lines[index];
    }

    @Override
    public boolean isRowDirty(int externalRow) {
        // The snapshot is always painted as a full frame.
        return false;
    }

    @Override
    public void clearRowDirty(int externalRow) {
        // No-op: a snapshot owns no dirty state.
    }

    @Override
    public int getCellWidthPixels() {
        return cellWidthPixels;
    }

    @Override
    public int getCellHeightPixels() {
        return cellHeightPixels;
    }

    @Override
    public long getSelectionRevision() {
        return selectionRevision;
    }

    @Override
    public boolean hasSelection() {
        return selectionPresent;
    }

    @Override
    public boolean hasSelectionEndpoints() {
        return selectionEndpoints;
    }

    @Override
    public boolean isSelectionRectangle() {
        return selectionRectangle;
    }

    @Override
    public boolean isSelectionReversed() {
        return selectionReversed;
    }

    @Override
    public int getSelectionAnchorRow() {
        return selectionAnchorRow;
    }

    @Override
    public int getSelectionAnchorCol() {
        return selectionAnchorCol;
    }

    @Override
    public int getSelectionFocusRow() {
        return selectionFocusRow;
    }

    @Override
    public int getSelectionFocusCol() {
        return selectionFocusCol;
    }

    @Override
    public int getSelectionStartCol(int externalRow) {
        if (!selectionPresent) {
            return -1;
        }
        final int index = externalRow - firstExternalRow;
        return index >= 0 && index < selectionStartCols.length ? selectionStartCols[index] : -1;
    }

    @Override
    public int getSelectionEndCol(int externalRow) {
        if (!selectionPresent) {
            return -1;
        }
        final int index = externalRow - firstExternalRow;
        return index >= 0 && index < selectionEndCols.length ? selectionEndCols[index] : -1;
    }

    @Override
    public int getSelectionAutoscroll() {
        return selectionAutoscroll;
    }

    @Override
    public boolean isSelectionDragged() {
        return selectionDragged;
    }

    @Override
    public int getSelectionClickCount() {
        return selectionClickCount;
    }

    @Override
    public int getSelectionBehavior() {
        return selectionBehavior;
    }
}
