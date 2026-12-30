package com.termux.terminal;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/**
 * Compatibility facade for the Ghostty terminal backend.
 *
 * <p>The VT parser, screen buffer, modes and colours all live in native Ghostty state owned by
 * {@link GhosttySessionWorker}. This class keeps the public surface the view and app were written
 * against, backed by the lightweight {@link TerminalLiveState} publication instead of a Java
 * screen snapshot.</p>
 */
public final class TerminalEmulator {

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

    public static final int SELECTION_BEHAVIOR_WORD = GhosttyNative.SELECTION_BEHAVIOR_WORD;
    public static final int SELECTION_BEHAVIOR_LINE = GhosttyNative.SELECTION_BEHAVIOR_LINE;
    public static final int SELECTION_BEHAVIOR_OUTPUT = GhosttyNative.SELECTION_BEHAVIOR_OUTPUT;
    public static final int SELECTION_ENDPOINT_START = GhosttyNative.SELECTION_ENDPOINT_START;
    public static final int SELECTION_ENDPOINT_END = GhosttyNative.SELECTION_ENDPOINT_END;
    public static final int SELECTION_FORMAT_TRIM = GhosttyNative.SELECTION_FORMAT_TRIM;
    public static final int SELECTION_FORMAT_UNWRAP = GhosttyNative.SELECTION_FORMAT_UNWRAP;

    public final TerminalColors mColors = new TerminalColors();

    /** Visible rows and columns, kept in sync with the published state. */
    public int mRows;
    public int mColumns;

    private final TerminalSession mSession;
    private final TerminalBuffer mScreen;
    private volatile TerminalLiveState mLiveState = TerminalLiveState.empty();
    private long mCachedPaletteVersion = -1;
    private long mCachedPaletteHash;

    private boolean mAutoScrollDisabled;

    TerminalEmulator(TerminalSession session, int columns, int rows) {
        mSession = session;
        mColumns = columns;
        mRows = rows;
        mScreen = new TerminalBuffer(this);
        mColors.setChangeListener(session::reloadColorScheme);
    }

    /** Detach the palette listener; the emulator object may still be referenced briefly on recycle. */
    void dispose() {
        mColors.setChangeListener(null);
        mLiveState = TerminalLiveState.empty();
        mCachedPaletteVersion = -1;
    }

    public TerminalBuffer getScreen() {
        return mScreen;
    }

    /** Last published live state; never null. */
    public TerminalLiveState getPublishedLiveState() {
        return mLiveState;
    }

    /** Adopt one lightweight native publication on the main thread. */
    void publishLiveState(@NonNull TerminalLiveState state) {
        mLiveState = state;
        if (state.rows > 0 && state.columns > 0) {
            mRows = state.rows;
            mColumns = state.columns;
        }
        boolean paletteChanged = false;
        final int[] palette = state.palette;
        for (int i = 0; i < TextStyle.NUM_INDEXED_COLORS; i++) {
            if (mColors.mCurrentColors[i] != palette[i]) {
                paletteChanged = true;
                mColors.mCurrentColors[i] = palette[i];
            }
        }
        if (paletteChanged) {
            mColors.markPaletteChanged();
            mSession.onColorsChanged();
        }
    }

    /** The top external row of the currently published state, or {@link Integer#MIN_VALUE}. */
    public int getPublishedTopRow() {
        TerminalLiveState state = mLiveState;
        return state.frameSequence == 0L ? Integer.MIN_VALUE : state.topRow;
    }

    /** Whether the published viewport starts exactly at {@code topRow}. */
    public boolean hasCurrentPublishedViewport(int topRow) {
        TerminalLiveState state = mLiveState;
        return state.frameSequence != 0L && state.topRow == topRow;
    }

    /**
     * Ask the worker to publish the viewport at {@code topRow}. Called before rendering so the
     * native scene's external row coordinates always match the view's scroll position.
     */
    public void ensureViewportTopRow(int topRow) {
        if (topRow == mLiveState.topRow && mLiveState.frameSequence != 0L) {
            return;
        }
        mSession.setGhosttyTopRow(topRow);
    }

    public int getColumns() {
        return mColumns;
    }

    public int getRows() {
        return mRows;
    }

    public int getCursorCol() {
        return mSession.getCursorCol();
    }

    public int getCursorRow() {
        return mSession.getCursorRow();
    }

    public boolean shouldCursorBeVisible() {
        return mSession.shouldCursorBeVisible();
    }

    public int getCursorStyle() {
        return mSession.getCursorStyle();
    }

    public boolean isReverseVideo() {
        return mSession.isReverseVideo();
    }

    public int getCursorOverrideColor() {
        return mSession.getCursorOverrideColor();
    }

    public int[] getPalette() {
        return mColors.mCurrentColors;
    }

    public long getPaletteHash(int cursorOverrideColor) {
        final long version = mColors.getVersion();
        if (mCachedPaletteVersion != version) {
            long hash = 1L;
            for (int color : mColors.mCurrentColors) {
                hash = 31L * hash + color;
            }
            mCachedPaletteHash = hash;
            mCachedPaletteVersion = version;
        }
        return 31L * mCachedPaletteHash + cursorOverrideColor;
    }

    public int getActiveTranscriptRows() {
        return mSession.getActiveTranscriptRows();
    }

    /** Selection state is cached in the lightweight publication, keyed by its native revision. */
    public long getSelectionRevision() {
        return mLiveState.selectionRevision;
    }

    public boolean hasSelection() {
        return mLiveState.hasSelection();
    }

    public boolean hasSelectionEndpoints() {
        return mLiveState.hasSelectionEndpoints();
    }

    public boolean isSelectionRectangle() {
        return mLiveState.isSelectionRectangle();
    }

    public boolean isSelectionReversed() {
        return mLiveState.isSelectionReversed();
    }

    public int getSelectionAnchorRow() {
        return mLiveState.anchorRow;
    }

    public int getSelectionAnchorCol() {
        return mLiveState.anchorCol;
    }

    public int getSelectionFocusRow() {
        return mLiveState.focusRow;
    }

    public int getSelectionFocusCol() {
        return mLiveState.focusCol;
    }

    public int getSelectionAutoscroll() {
        return mLiveState.selectionAutoscroll;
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

    public void clearSelection() {
        mSession.sendSelectionClear();
    }

    public void resetSelectionGesture() {
        mSession.sendSelectionResetGesture();
    }

    public void setSelectionEndpoint(int which, int column, int externalRow, int edge) {
        mSession.sendSelectionMoveEndpoint(which, column, externalRow, edge);
    }

    public TerminalFuture<String> requestSelectionText(int flags) {
        return mSession.requestSelectionText(flags);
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

    public int getCellWidthPixels() {
        return Math.max(1, mSession.getCellWidthPixels());
    }

    public int getCellHeightPixels() {
        return Math.max(1, mSession.getCellHeightPixels());
    }

    /** Ask native to refresh Kitty payloads after Java bitmap caches were trimmed. */
    public void trimImagePayloads() {
        mSession.requestGhosttyFullSnapshotRefresh();
    }

    /** Ask the backend to resend one image generation a bitmap cache lost. */
    public void invalidateImagePayload(int imageId, long generation) {
        mSession.invalidateGhosttyImagePayload(imageId, generation);
    }
}
