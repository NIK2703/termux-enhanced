package com.termux.terminal;

import androidx.annotation.Nullable;

/**
 * Compatibility facade for the Ghostty terminal backend.
 *
 * <p>The VT parser, screen buffer, modes and colours all live in native Ghostty state owned by
 * {@link GhosttySessionWorker}. This class keeps the public surface the existing view, renderer
 * and app were written against: it applies the worker's published {@link FrameDelta} on the main
 * thread and exposes the latest visible viewport as {@link TerminalRow}s.</p>
 */
public final class TerminalEmulator implements TerminalRenderSource {

    public static final int MOUSE_LEFT_BUTTON = 0;
    public static final int MOUSE_LEFT_BUTTON_MOVED = 32;
    public static final int MOUSE_WHEELUP_BUTTON = 64;
    public static final int MOUSE_WHEELDOWN_BUTTON = 65;

    public static final int UNICODE_REPLACEMENT_CHAR = 0xFFFD;

    public static final int TERMINAL_CURSOR_STYLE_BLOCK = TerminalConstants.TERMINAL_CURSOR_STYLE_BLOCK;
    public static final int TERMINAL_CURSOR_STYLE_UNDERLINE = TerminalConstants.TERMINAL_CURSOR_STYLE_UNDERLINE;
    public static final int TERMINAL_CURSOR_STYLE_BAR = TerminalConstants.TERMINAL_CURSOR_STYLE_BAR;
    public static final int DEFAULT_TERMINAL_CURSOR_STYLE = TerminalConstants.DEFAULT_TERMINAL_CURSOR_STYLE;

    public static final int TERMINAL_TRANSCRIPT_ROWS_MIN = TerminalConstants.TERMINAL_TRANSCRIPT_ROWS_MIN;
    public static final int TERMINAL_TRANSCRIPT_ROWS_MAX = TerminalConstants.TERMINAL_TRANSCRIPT_ROWS_MAX;
    public static final int DEFAULT_TERMINAL_TRANSCRIPT_ROWS = TerminalConstants.DEFAULT_TERMINAL_TRANSCRIPT_ROWS;
    public static final Integer[] TERMINAL_CURSOR_STYLES_LIST = new Integer[]{
        TERMINAL_CURSOR_STYLE_BLOCK, TERMINAL_CURSOR_STYLE_UNDERLINE, TERMINAL_CURSOR_STYLE_BAR
    };

    public static final int SELECTION_BEHAVIOR_CELL = GhosttyNative.SELECTION_BEHAVIOR_CELL;
    public static final int SELECTION_BEHAVIOR_WORD = GhosttyNative.SELECTION_BEHAVIOR_WORD;
    public static final int SELECTION_BEHAVIOR_LINE = GhosttyNative.SELECTION_BEHAVIOR_LINE;
    public static final int SELECTION_BEHAVIOR_OUTPUT = GhosttyNative.SELECTION_BEHAVIOR_OUTPUT;
    public static final int SELECTION_ENDPOINT_START = GhosttyNative.SELECTION_ENDPOINT_START;
    public static final int SELECTION_ENDPOINT_END = GhosttyNative.SELECTION_ENDPOINT_END;
    public static final int SELECTION_ADJUSTMENT_LEFT = GhosttyNative.SELECTION_ADJUSTMENT_LEFT;
    public static final int SELECTION_ADJUSTMENT_RIGHT = GhosttyNative.SELECTION_ADJUSTMENT_RIGHT;
    public static final int SELECTION_ADJUSTMENT_UP = GhosttyNative.SELECTION_ADJUSTMENT_UP;
    public static final int SELECTION_ADJUSTMENT_DOWN = GhosttyNative.SELECTION_ADJUSTMENT_DOWN;
    public static final int SELECTION_ADJUSTMENT_HOME = GhosttyNative.SELECTION_ADJUSTMENT_HOME;
    public static final int SELECTION_ADJUSTMENT_END = GhosttyNative.SELECTION_ADJUSTMENT_END;
    public static final int SELECTION_ADJUSTMENT_PAGE_UP = GhosttyNative.SELECTION_ADJUSTMENT_PAGE_UP;
    public static final int SELECTION_ADJUSTMENT_PAGE_DOWN = GhosttyNative.SELECTION_ADJUSTMENT_PAGE_DOWN;
    public static final int SELECTION_ADJUSTMENT_BEGINNING_OF_LINE = GhosttyNative.SELECTION_ADJUSTMENT_BEGINNING_OF_LINE;
    public static final int SELECTION_ADJUSTMENT_END_OF_LINE = GhosttyNative.SELECTION_ADJUSTMENT_END_OF_LINE;
    public static final int SELECTION_FORMAT_TRIM = GhosttyNative.SELECTION_FORMAT_TRIM;
    public static final int SELECTION_FORMAT_UNWRAP = GhosttyNative.SELECTION_FORMAT_UNWRAP;
    public static final int SELECTION_FORMAT_EMIT_PLAIN = 0;
    public static final int SELECTION_FORMAT_EMIT_VT = 1 << GhosttyNative.SELECTION_FORMAT_EMIT_SHIFT;
    public static final int SELECTION_FORMAT_EMIT_HTML = 2 << GhosttyNative.SELECTION_FORMAT_EMIT_SHIFT;

    private static final int WHOLE_SURFACE_REASON_FLAGS = FrameDelta.REASON_VIEWPORT_SCROLL
        | FrameDelta.REASON_RESIZE
        | FrameDelta.REASON_RESET
        | FrameDelta.REASON_COLOR_SCHEME
        | FrameDelta.REASON_STATE_RESTORE
        | FrameDelta.REASON_SELECTION;

    public final TerminalColors mColors = new TerminalColors();

    /** Visible rows and columns, kept in sync with the published frame. */
    public int mRows;
    public int mColumns;

    private final TerminalSession mSession;
    private final TerminalBuffer mScreen;
    private final RenderFrameCache mFrameCache = new RenderFrameCache();

    @Nullable
    private ScreenSnapshot mSnapshot;
    private TerminalRow[] mRowsCache = new TerminalRow[0];
    private long[] mRowGenerations = new long[0];
    private boolean[] mDirtyRows = new boolean[0];
    private TerminalRow mBlankRow;
    private boolean mAllDirty = true;
    private long mCachedPaletteVersion = -1;
    private long mCachedPaletteHash;

    private boolean mAutoScrollDisabled;
    private long mAppliedImageStateEpoch;
    private int mViewportTopRow = Integer.MIN_VALUE;

    TerminalEmulator(TerminalSession session, int columns, int rows) {
        mSession = session;
        mColumns = columns;
        mRows = rows;
        mScreen = new TerminalBuffer(this);
        mColors.setChangeListener(session::reloadColorScheme);
        allocateRowState(columns, rows);
    }

    /**
     * Release session-sized caches and detach the palette listener. The emulator object may
     * still be referenced by a not-yet-recycled view; after disposal its published snapshot is
     * null, which renders as a blank/placeholder frame instead of touching freed buffers.
     */
    void dispose() {
        mColors.setChangeListener(null);
        mFrameCache.dispose();
        mSnapshot = null;
        mRowsCache = new TerminalRow[0];
        mRowGenerations = new long[0];
        mDirtyRows = new boolean[0];
        mBlankRow = new TerminalRow(1, 0);
        mAllDirty = false;
        mCachedPaletteVersion = -1;
        mAppliedImageStateEpoch = 0;
        mViewportTopRow = Integer.MIN_VALUE;
    }

    public TerminalBuffer getScreen() {
        return mScreen;
    }

    /** The top external row of the currently published snapshot, or {@link Integer#MIN_VALUE}. */
    public int getPublishedTopRow() {
        ScreenSnapshot snapshot = mSnapshot;
        return snapshot == null ? Integer.MIN_VALUE : snapshot.getTopRow();
    }

    /**
     * The snapshot the renderer is currently reading, including its image placements and pixel
     * buffer. Main-thread only: a new publication replaces it in {@link #applyFrameDelta}.
     */
    @Nullable
    public ScreenSnapshot getPublishedSnapshot() {
        return mSnapshot;
    }

    /**
     * Whether the published snapshot starts exactly at {@code topRow}. A renderer must not read
     * rows outside that snapshot: external rows newly exposed by a scroll are not in the old
     * frame and would be drawn as blank until the worker publishes the matching viewport.
     */
    public boolean hasCurrentPublishedViewport(int topRow) {
        ScreenSnapshot snapshot = mSnapshot;
        return snapshot != null && snapshot.getTopRow() == topRow;
    }

    /**
     * Apply a worker publication on the main thread. A rejected partial publication requests a
     * full native snapshot instead of guessing the missing rows.
     */
    void applyFrameDelta(@Nullable FrameDelta delta) {
        if (delta == null) {
            return;
        }

        final long imageStateEpoch = mSession.getGhosttyImageStateEpoch();
        if (imageStateEpoch != mAppliedImageStateEpoch) {
            mAppliedImageStateEpoch = imageStateEpoch;
            mFrameCache.getPayloadStore().clear();
        }
        RenderFrameCache.ApplyResult result = mFrameCache.apply(delta);
        if (result.requiresFullRefresh()) {
            mSession.requestGhosttyFullSnapshotRefresh();
            return;
        }
        if (result != RenderFrameCache.ApplyResult.APPLIED) {
            return;
        }

        ScreenSnapshot snapshot = mFrameCache.getSnapshotForRender(
            mSession.isGhosttyCursorBlinkingEnabled(), mSession.getGhosttyCursorBlinkState());
        if (snapshot == null) {
            return;
        }

        mSnapshot = snapshot;
        final int columns = snapshot.getColumns();
        final int rows = snapshot.getRows();
        if (columns != mColumns || rows != mRows) {
            mColumns = columns;
            mRows = rows;
            allocateRowState(columns, rows);
            mAllDirty = true;
        }

        if (snapshot.hasPaletteUpdate() || mAllDirty) {
            for (int i = 0; i < TextStyle.NUM_INDEXED_COLORS; i++) {
                mColors.mCurrentColors[i] = snapshot.getPaletteColor(i);
            }
            mColors.markPaletteChanged();
        }

        final int reasonFlags = delta.getReasonFlags();
        final boolean wholeSurfaceChanged = delta.isFullRebuild()
            || (reasonFlags & WHOLE_SURFACE_REASON_FLAGS) != 0;
        if (wholeSurfaceChanged) {
            mAllDirty = true;
            for (int i = 0; i < mDirtyRows.length; i++) {
                mDirtyRows[i] = true;
            }
            return;
        }

        for (int i = 0; i < delta.getDirtyRowCount(); i++) {
            final int row = delta.getDirtyRow(i);
            if (row >= 0 && row < mDirtyRows.length) {
                mDirtyRows[row] = true;
            }
        }
    }

    /**
     * Adopt a complete frame produced synchronously by {@link TerminalSession#updateSize}.
     *
     * <p>This is the Ghostty equivalent of the Java emulator's synchronous {@code resize()}: the
     * new grid is visible before {@code updateSize()} computes geometry, so the painted rows and
     * the cell pitch cannot disagree for a frame.</p>
     */
    void applySynchronousResizeFrame(@Nullable ScreenSnapshot snapshot, long appliedFrameSequence) {
        if (snapshot == null) {
            return;
        }
        mFrameCache.replaceWithFullSnapshot(snapshot, appliedFrameSequence);
        ScreenSnapshot display = mFrameCache.getSnapshotForRender(
            mSession.isGhosttyCursorBlinkingEnabled(), mSession.getGhosttyCursorBlinkState());
        if (display == null) {
            return;
        }
        mSnapshot = display;
        final int columns = display.getColumns();
        final int rows = display.getRows();
        if (columns != mColumns || rows != mRows) {
            mColumns = columns;
            mRows = rows;
            allocateRowState(columns, rows);
        }
        for (int i = 0; i < TextStyle.NUM_INDEXED_COLORS; i++) {
            mColors.mCurrentColors[i] = display.getPaletteColor(i);
        }
        mColors.markPaletteChanged();
        mAllDirty = true;
        for (int i = 0; i < mDirtyRows.length; i++) {
            mDirtyRows[i] = true;
        }
    }

    private void allocateRowState(int columns, int rows) {
        if (mRowsCache.length != rows) {
            mRowsCache = new TerminalRow[rows];
            mRowGenerations = new long[rows];
            mDirtyRows = new boolean[rows];
        } else {
            for (int i = 0; i < rows; i++) {
                TerminalRow row = mRowsCache[i];
                if (row != null && row.getColumns() != columns) {
                    mRowsCache[i] = null;
                }
            }
        }
        mBlankRow = new TerminalRow(columns, 0);
        mViewportTopRow = Integer.MIN_VALUE;
    }

    /**
     * Ask the worker to publish the viewport at {@code topRow}. Called before rendering so the
     * renderer's external row coordinates always match the published snapshot.
     */
    public void ensureViewportTopRow(int topRow) {
        if (topRow == mViewportTopRow) {
            return;
        }
        mViewportTopRow = topRow;
        mSession.setGhosttyTopRow(topRow);
    }

    @Override
    public int getColumns() {
        return mColumns;
    }

    @Override
    public int getRows() {
        return mRows;
    }

    @Override
    public int getCursorCol() {
        return mSession.getCursorCol();
    }

    @Override
    public int getCursorRow() {
        return mSession.getCursorRow();
    }

    @Override
    public boolean shouldCursorBeVisible() {
        return mSession.shouldCursorBeVisible();
    }

    @Override
    public int getCursorStyle() {
        return mSession.getCursorStyle();
    }

    @Override
    public boolean isReverseVideo() {
        return mSession.isReverseVideo();
    }

    @Override
    public int getCursorOverrideColor() {
        return mSession.getCursorOverrideColor();
    }

    @Override
    public int[] getPalette() {
        return mColors.mCurrentColors;
    }

    @Override
    public long getPaletteHash(int cursorOverrideColor) {
        final long version = mColors.getVersion();
        if (mCachedPaletteVersion != version) {
            mCachedPaletteHash = TerminalRenderSource.hashPalette(mColors.mCurrentColors);
            mCachedPaletteVersion = version;
        }
        return 31L * mCachedPaletteHash + cursorOverrideColor;
    }

    @Override
    public int getActiveTranscriptRows() {
        return mSession.getActiveTranscriptRows();
    }

    @Override
    public TerminalRow getLineOrBlank(int externalRow) {
        ScreenSnapshot snapshot = mSnapshot;
        if (snapshot == null) {
            return mBlankRow;
        }

        final int index = externalRow - snapshot.getTopRow();
        if (index < 0 || index >= snapshot.getRows() || index >= mRowsCache.length) {
            return mBlankRow;
        }

        final int columns = snapshot.getColumns();
        TerminalRow row = mRowsCache[index];
        if (row == null || row.getColumns() != columns) {
            row = new TerminalRow(columns, 0);
            mRowsCache[index] = row;
            mRowGenerations[index] = 0;
        }

        ScreenSnapshot.RowSnapshot snapshotRow = snapshot.getRow(index);
        if (mRowGenerations[index] != snapshotRow.getContentGeneration()) {
            row.copyFromSnapshot(snapshotRow);
            mRowGenerations[index] = snapshotRow.getContentGeneration();
        }
        return row;
    }

    @Override
    public boolean isRowDirty(int externalRow) {
        ScreenSnapshot snapshot = mSnapshot;
        if (snapshot == null) {
            return false;
        }
        final int index = externalRow - snapshot.getTopRow();
        return index >= 0 && index < mDirtyRows.length && mDirtyRows[index];
    }

    @Override
    public void clearRowDirty(int externalRow) {
        ScreenSnapshot snapshot = mSnapshot;
        if (snapshot == null) {
            return;
        }
        final int index = externalRow - snapshot.getTopRow();
        if (index >= 0 && index < mDirtyRows.length) {
            mDirtyRows[index] = false;
        }
    }

    @Override
    public long getSelectionRevision() {
        ScreenSnapshot snapshot = mSnapshot;
        return snapshot == null ? 0L : snapshot.getSelectionRevision();
    }

    @Override
    public boolean hasSelection() {
        ScreenSnapshot snapshot = mSnapshot;
        return snapshot != null && snapshot.hasSelection();
    }

    @Override
    public boolean hasSelectionEndpoints() {
        ScreenSnapshot snapshot = mSnapshot;
        return snapshot != null && snapshot.hasSelectionEndpoints();
    }

    @Override
    public boolean isSelectionRectangle() {
        ScreenSnapshot snapshot = mSnapshot;
        return snapshot != null && snapshot.isSelectionRectangle();
    }

    @Override
    public boolean isSelectionReversed() {
        ScreenSnapshot snapshot = mSnapshot;
        return snapshot != null && snapshot.isSelectionReversed();
    }

    @Override
    public int getSelectionAnchorRow() {
        ScreenSnapshot snapshot = mSnapshot;
        return snapshot == null ? Integer.MIN_VALUE : snapshot.getSelectionAnchorRow();
    }

    @Override
    public int getSelectionAnchorCol() {
        ScreenSnapshot snapshot = mSnapshot;
        return snapshot == null ? -1 : snapshot.getSelectionAnchorCol();
    }

    @Override
    public int getSelectionFocusRow() {
        ScreenSnapshot snapshot = mSnapshot;
        return snapshot == null ? Integer.MIN_VALUE : snapshot.getSelectionFocusRow();
    }

    @Override
    public int getSelectionFocusCol() {
        ScreenSnapshot snapshot = mSnapshot;
        return snapshot == null ? -1 : snapshot.getSelectionFocusCol();
    }

    @Override
    public int getSelectionStartCol(int externalRow) {
        ScreenSnapshot snapshot = mSnapshot;
        if (snapshot == null || !snapshot.hasSelection()) {
            return -1;
        }
        return snapshot.getSelectionRangeStart(externalRow - snapshot.getTopRow());
    }

    @Override
    public int getSelectionEndCol(int externalRow) {
        ScreenSnapshot snapshot = mSnapshot;
        if (snapshot == null || !snapshot.hasSelection()) {
            return -1;
        }
        return snapshot.getSelectionRangeEnd(externalRow - snapshot.getTopRow());
    }

    @Override
    public int getSelectionAutoscroll() {
        ScreenSnapshot snapshot = mSnapshot;
        return snapshot == null ? ScreenSnapshot.SELECTION_AUTOSCROLL_NONE
            : snapshot.getSelectionAutoscroll();
    }

    @Override
    public boolean isSelectionDragged() {
        ScreenSnapshot snapshot = mSnapshot;
        return snapshot != null && snapshot.isSelectionDragged();
    }

    @Override
    public int getSelectionClickCount() {
        ScreenSnapshot snapshot = mSnapshot;
        return snapshot == null ? 0 : snapshot.getSelectionClickCount();
    }

    @Override
    public int getSelectionBehavior() {
        ScreenSnapshot snapshot = mSnapshot;
        return snapshot == null ? 0 : snapshot.getSelectionBehavior();
    }

    public void markRowDirty(int externalRow) {
        ScreenSnapshot snapshot = mSnapshot;
        if (snapshot == null) {
            return;
        }
        final int index = externalRow - snapshot.getTopRow();
        if (index >= 0 && index < mDirtyRows.length) {
            mDirtyRows[index] = true;
        }
    }

    public boolean isAllDirty() {
        return mAllDirty;
    }

    public void clearDirtyState() {
        mAllDirty = false;
        for (int i = 0; i < mDirtyRows.length; i++) {
            mDirtyRows[i] = false;
        }
    }

    public boolean isAlternateBufferActive() {
        return mSession.isAlternateBufferActive();
    }

    public boolean isMouseTrackingActive() {
        return mSession.isMouseTrackingActive();
    }

    public boolean isCursorAtPrompt() {
        return mSession.isCursorAtPrompt();
    }

    public boolean isPromptClickActive() {
        return mSession.isPromptClickActive();
    }

    public int getPromptStartRow() {
        return mSession.getPromptStartRow();
    }

    public int getLastCommandExitCode() {
        return mSession.getLastCommandExitCode();
    }

    public long getLastCommandGeneration() {
        return mSession.getLastCommandGeneration();
    }

    public boolean isCursorKeysApplicationMode() {
        return mSession.isCursorKeysApplicationMode();
    }

    public boolean isKeypadApplicationMode() {
        return mSession.isKeypadApplicationMode();
    }

    @Override
    public boolean isCursorEnabled() {
        return mSession.isCursorEnabled();
    }

    public boolean isCursorBlinkingEnabled() {
        return mSession.isGhosttyCursorBlinkingEnabled();
    }

    public void setCursorBlinkingEnabled(boolean enabled) {
        mSession.setCursorBlinkingEnabled(enabled);
    }

    public void setCursorBlinkState(boolean visible) {
        mSession.setCursorBlinkState(visible);
    }

    public void setTerminalFocused(boolean focused) {
        mSession.sendTerminalFocus(focused);
    }

    public void paste(String text) {
        mSession.paste(text);
    }

    public void append(byte[] data, int length) {
        mSession.appendOutput(data, 0, length);
    }

    public void sendMouseEvent(int mouseButton, int column, int row, boolean pressed) {
        GhosttyMouseEvent event = createMouseEvent(mouseButton, column, row, pressed);
        if (event != null) {
            mSession.sendGhosttyMouseEvent(event);
        }
    }

    @Nullable
    private GhosttyMouseEvent createMouseEvent(int mouseButton, int column, int row, boolean pressed) {
        final int cellWidth = Math.max(1, mSession.getCellWidthPixels());
        final int cellHeight = Math.max(1, mSession.getCellHeightPixels());
        // Public coordinates are 1-based; Ghostty expects the pixel position of the cell centre.
        final int zeroBasedColumn = Math.max(0, Math.min(mColumns - 1, column - 1));
        final int zeroBasedRow = Math.max(0, Math.min(mRows - 1, row - 1));
        final float x = zeroBasedColumn * cellWidth + cellWidth * 0.5f;
        final float y = zeroBasedRow * cellHeight + cellHeight * 0.5f;

        int button;
        int action;
        if (mouseButton == MOUSE_WHEELUP_BUTTON) {
            button = GhosttyMouseEvent.BUTTON_WHEEL_UP;
            action = GhosttyMouseEvent.PRESS;
        } else if (mouseButton == MOUSE_WHEELDOWN_BUTTON) {
            button = GhosttyMouseEvent.BUTTON_WHEEL_DOWN;
            action = GhosttyMouseEvent.PRESS;
        } else if (mouseButton == MOUSE_LEFT_BUTTON_MOVED) {
            button = GhosttyMouseEvent.BUTTON_LEFT;
            action = GhosttyMouseEvent.MOTION;
        } else if (mouseButton == MOUSE_LEFT_BUTTON) {
            button = GhosttyMouseEvent.BUTTON_LEFT;
            action = pressed ? GhosttyMouseEvent.PRESS : GhosttyMouseEvent.RELEASE;
        } else {
            return null;
        }

        return new GhosttyMouseEvent(action, button, 0, x, y,
            mColumns * cellWidth, mRows * cellHeight, cellWidth, cellHeight,
            0, 0, 0, 0);
    }

    @Nullable
    public String getSelectedText(int x1, int y1, int x2, int y2) {
        return mSession.getSelectedText(x1, y1, x2, y2);
    }

    public void selectionPress(int column, int externalRow, double xpos, double ypos,
                               boolean hasTime, long timeNanos, double maxDistance,
                               long repeatInterval, int behavior0, int behavior1,
                               int behavior2) {
        mSession.sendSelectionPress(column, externalRow, xpos, ypos, hasTime, timeNanos,
            maxDistance, repeatInterval, behavior0, behavior1, behavior2);
    }

    public void selectionDrag(int column, int externalRow, double xpos, double ypos,
                              boolean rectangle, int columns, int cellWidth,
                              int paddingLeft, int screenHeight) {
        mSession.sendSelectionDrag(column, externalRow, xpos, ypos, rectangle, columns,
            cellWidth, paddingLeft, screenHeight);
    }

    public void selectionAutoscrollTick(int viewportX, int viewportY, double xpos,
                                        double ypos, boolean rectangle, int columns,
                                        int cellWidth, int paddingLeft, int screenHeight) {
        mSession.sendSelectionAutoscrollTick(viewportX, viewportY, xpos, ypos, rectangle,
            columns, cellWidth, paddingLeft, screenHeight);
    }

    public void selectionRelease(boolean hasPin, int column, int externalRow) {
        mSession.sendSelectionRelease(hasPin, column, externalRow);
    }

    public void selectionDeepPress() {
        mSession.sendSelectionDeepPress();
    }

    public void clearSelection() {
        mSession.sendSelectionClear();
    }

    public void resetSelectionGesture() {
        mSession.sendSelectionResetGesture();
    }

    public void selectWord(int column, int externalRow) {
        mSession.sendSelectionSelectWord(column, externalRow);
    }

    public void selectLine(int column, int externalRow) {
        mSession.sendSelectionSelectLine(column, externalRow);
    }

    public void selectAll() {
        mSession.sendSelectionSelectAll();
    }

    public void selectOutput(int column, int externalRow) {
        mSession.sendSelectionSelectOutput(column, externalRow);
    }

    public void setSelectionEndpoint(int which, int column, int externalRow, int edge) {
        mSession.sendSelectionMoveEndpoint(which, column, externalRow, edge);
    }

    public void adjustSelection(int adjustment) {
        mSession.sendSelectionAdjust(adjustment);
    }

    public java.util.concurrent.CompletableFuture<String> requestSelectionText(int flags) {
        return mSession.requestSelectionText(flags);
    }

    public void clearSelectionOnTyping() {
        mSession.clearSelectionOnTyping();
    }

    @Nullable
    public String getWordAtLocation(int column, int row) {
        TerminalContent content = mSession.getTerminalContent();
        return content == null ? null : content.getWordAtLocation(column, row);
    }

    @Nullable
    String getTranscriptText(boolean joinLines) {
        TerminalContent content = mSession.getTerminalContent();
        return content == null ? null : content.getTranscriptText(joinLines, false);
    }

    public int getScrollCounter() {
        return mSession.getScrollCounter();
    }

    public void clearScrollCounter() {
        mSession.clearScrollCounter();
    }

    public boolean isAutoScrollDisabled() {
        return mAutoScrollDisabled;
    }

    public void setAutoScrollDisabled(boolean disabled) {
        mAutoScrollDisabled = disabled;
    }

    public void toggleAutoScrollDisabled() {
        mAutoScrollDisabled = !mAutoScrollDisabled;
    }

    public void reset() {
        mSession.reset();
    }

    public void resize(int columns, int rows, int cellWidthPixels, int cellHeightPixels) {
        mSession.updateSize(columns, rows, cellWidthPixels, cellHeightPixels);
    }

    public boolean hasSize(int columns, int rows, int cellWidthPixels, int cellHeightPixels) {
        return columns == mColumns && rows == mRows
            && cellWidthPixels == mSession.getCellWidthPixels()
            && cellHeightPixels == mSession.getCellHeightPixels();
    }

    @Nullable
    public String getTitle() {
        return mSession.getTitle();
    }

    public void updateTerminalSessionClient(TerminalSessionClient client) {
        mSession.updateTerminalSessionClient(client);
    }

    @Override
    public int getCellWidthPixels() {
        return Math.max(1, mSession.getCellWidthPixels());
    }

    @Override
    public int getCellHeightPixels() {
        return Math.max(1, mSession.getCellHeightPixels());
    }

    /** Raw Kitty payloads of the last applied frame, shared with the overview card. */
    public KittyImagePayloadStore getImagePayloadStore() {
        return mFrameCache.getPayloadStore();
    }

    /**
     * Drop every cached raw image payload and ask native to resend the visible images in the next
     * snapshot. Called from {@code TerminalView.trimImageCache()} on memory pressure.
     */
    public void trimImagePayloads() {
        mFrameCache.getPayloadStore().clear();
        mSession.requestGhosttyFullSnapshotRefresh();
    }

    /** Ask the backend to resend one image generation the shared payload store lost. */
    public void invalidateImagePayload(int imageId, long generation) {
        mSession.invalidateGhosttyImagePayload(imageId, generation);
    }
}
