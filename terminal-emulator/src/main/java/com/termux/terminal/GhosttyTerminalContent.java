package com.termux.terminal;

import android.os.SystemClock;

import androidx.annotation.Nullable;

public final class GhosttyTerminalContent implements TerminalContent, AutoCloseable {

    private static final int PERF_LOG_INTERVAL_FRAMES = 120;
    private static final long SLOW_SNAPSHOT_FILL_NANOS = 8_000_000L;
    private static final long SLOW_SNAPSHOT_PARSE_NANOS = 4_000_000L;

    private long mNativeHandle;
    private boolean mCursorBlinkingEnabled;
    private boolean mCursorBlinkState = true;
    private long mSnapshotFillCount;
    private long mSnapshotNativeFillTotalNanos;
    private long mSnapshotParseTotalNanos;
    private long mSnapshotTotalNanos;

    public GhosttyTerminalContent(int columns, int rows, int transcriptRows, int cellWidthPixels, int cellHeightPixels) {
        if (!GhosttyNative.isLibraryLoaded()) {
            throw new IllegalStateException("libtermux-ghostty.so is not available");
        }

        mNativeHandle = GhosttyNative.nativeCreate(columns, rows, transcriptRows, cellWidthPixels, cellHeightPixels);
        if (mNativeHandle == 0) {
            GhosttyLog.error("nativeCreate returned null handle for columns=" + columns + ", rows=" + rows + ", transcriptRows=" + transcriptRows + ", cellWidth=" + cellWidthPixels + ", cellHeight=" + cellHeightPixels);
            throw new IllegalStateException("Failed to create Ghostty terminal");
        }

        GhosttyLog.info("Created Ghostty terminal handle=0x" + Long.toHexString(mNativeHandle) + " columns=" + columns + " rows=" + rows + " transcriptRows=" + transcriptRows + " cellWidth=" + cellWidthPixels + " cellHeight=" + cellHeightPixels);
        applyColorScheme(TerminalColors.COLOR_SCHEME.mDefaultColors);
    }

    @Override
    public synchronized void close() {
        long nativeHandle = mNativeHandle;
        if (nativeHandle == 0) {
            return;
        }

        GhosttyLog.info("Destroying Ghostty terminal handle=0x" + Long.toHexString(nativeHandle));
        mNativeHandle = 0;
        GhosttyNative.nativeDestroy(nativeHandle);
    }

    public synchronized void reset() {
        if (mNativeHandle == 0) {
            GhosttyLog.warn("reset called on a closed terminal content");
            return;
        }
        long nativeHandle = mNativeHandle;
        GhosttyLog.debug("Resetting Ghostty terminal handle=0x" + Long.toHexString(nativeHandle));
        GhosttyNative.nativeReset(nativeHandle);
    }

    public synchronized void applyColorScheme(int[] colors) {
        validateColorScheme(colors);
        if (mNativeHandle == 0) {
            GhosttyLog.warn("applyColorScheme called on a closed terminal content");
            return;
        }
        int result = GhosttyNative.nativeSetColorScheme(mNativeHandle, colors);
        if (result != 0) {
            throw new IllegalStateException("Failed to apply Ghostty color scheme: " + result);
        }
    }

    public synchronized int resize(int columns, int rows, int cellWidthPixels, int cellHeightPixels) {
        if (mNativeHandle == 0) {
            GhosttyLog.warn("resize called on a closed terminal content");
            return 0;
        }
        long nativeHandle = mNativeHandle;
        int result = GhosttyNative.nativeResize(nativeHandle, columns, rows, cellWidthPixels, cellHeightPixels);
        if (result != 0) {
            GhosttyLog.error("nativeResize failed handle=0x" + Long.toHexString(nativeHandle) + " columns=" + columns + " rows=" + rows + " cellWidth=" + cellWidthPixels + " cellHeight=" + cellHeightPixels + " result=" + result);
        } else {
            GhosttyLog.debug("Resized Ghostty terminal handle=0x" + Long.toHexString(nativeHandle) + " columns=" + columns + " rows=" + rows + " cellWidth=" + cellWidthPixels + " cellHeight=" + cellHeightPixels);
        }
        return result;
    }

    public synchronized int setViewportTopRow(int topRow) {
        if (mNativeHandle == 0) {
            GhosttyLog.warn("setViewportTopRow called on a closed terminal content");
            return 0;
        }
        return GhosttyNative.nativeSetViewportTopRow(mNativeHandle, topRow);
    }

    public synchronized int getViewportTopRow() {
        if (mNativeHandle == 0) {
            return 0;
        }
        return GhosttyNative.nativeGetViewportTopRow(mNativeHandle);
    }

    /**
     * External row where the shell's current prompt begins, or
     * {@link GhosttyNative#NO_PROMPT_START_ROW} when the cursor is not at a prompt.
     */
    public synchronized int getPromptStartRow() {
        if (mNativeHandle == 0 || !GhosttyNative.OSC133_APIS_AVAILABLE) {
            return GhosttyNative.NO_PROMPT_START_ROW;
        }
        return GhosttyNative.nativeGetPromptStartRow(mNativeHandle);
    }

    /**
     * Fills {@code out} with up to {@code capacity} of the newest prompt-start
     * external rows and returns how many were written. Returns {@code -1} when
     * the optional native prompt-mark API is unavailable.
     */
    public synchronized int fillPromptRows(int[] out, int capacity) {
        if (mNativeHandle == 0 || !GhosttyNative.PROMPT_MARKS_APIS_AVAILABLE) {
            return -1;
        }
        if (out == null || capacity < 0 || capacity > out.length) {
            throw new IllegalArgumentException("invalid prompt rows buffer or capacity");
        }
        long nativeHandle = mNativeHandle;
        int written = GhosttyNative.nativeFillPromptRows(nativeHandle, out, capacity);
        if (written < 0) {
            GhosttyLog.warn("nativeFillPromptRows failed handle=0x"
                + Long.toHexString(nativeHandle) + " capacity=" + capacity);
        }
        return written;
    }

    public synchronized long getPromptRowsGeneration() {
        if (mNativeHandle == 0 || !GhosttyNative.PROMPT_MARKS_APIS_AVAILABLE) {
            return 0L;
        }
        return GhosttyNative.nativeGetPromptRowsGeneration(mNativeHandle);
    }

    /**
     * Returns the full logical line at {@code externalRow}, including soft-wrapped
     * continuation rows, trimmed. Returns {@code null} when the optional native
     * prompt-label API is unavailable so callers can fall back to one row.
     */
    @Nullable
    public synchronized String getPromptLabelText(int externalRow) {
        if (mNativeHandle == 0 || !GhosttyNative.PROMPT_LABEL_APIS_AVAILABLE) {
            return null;
        }
        return GhosttyNative.nativeGetPromptLabelText(mNativeHandle, externalRow);
    }

    /**
     * Lets the shell handle a click inside the current prompt area. Returns
     * {@code 1} when the click was consumed, {@code 0} when it was not a prompt
     * click, and a negative value on failure.
     */
    public synchronized int tryPromptClick(int column, int externalRow) {
        if (mNativeHandle == 0 || !GhosttyNative.OSC133_APIS_AVAILABLE) {
            return 0;
        }
        return GhosttyNative.nativeTryPromptClick(mNativeHandle, column, externalRow);
    }

    /**
     * Scrolls the viewport by whole semantic prompts. Negative moves toward
     * older prompts, positive toward newer ones. Returns the new top row.
     */
    public synchronized int scrollToPrompt(int delta) {
        if (mNativeHandle == 0 || !GhosttyNative.OSC133_APIS_AVAILABLE) {
            return 0;
        }
        return GhosttyNative.nativeScrollToPrompt(mNativeHandle, delta);
    }

    public synchronized int getLastCommandExitCode() {
        if (mNativeHandle == 0 || !GhosttyNative.OSC133_APIS_AVAILABLE) {
            return GhosttyNative.NO_COMMAND_EXIT_CODE;
        }
        return GhosttyNative.nativeGetLastCommandExitCode(mNativeHandle);
    }

    public synchronized long getLastCommandGeneration() {
        if (mNativeHandle == 0 || !GhosttyNative.OSC133_APIS_AVAILABLE) {
            return 0L;
        }
        return GhosttyNative.nativeGetLastCommandGeneration(mNativeHandle);
    }

    public synchronized boolean isCommandRunning() {
        if (mNativeHandle == 0 || !GhosttyNative.OSC133_APIS_AVAILABLE) {
            return false;
        }
        return GhosttyNative.nativeIsCommandRunning(mNativeHandle);
    }

    public synchronized long getCommandStartGeneration() {
        if (mNativeHandle == 0 || !GhosttyNative.OSC133_APIS_AVAILABLE) {
            return 0L;
        }
        return GhosttyNative.nativeGetCommandStartGeneration(mNativeHandle);
    }

    public synchronized long getCommandStartTimeMillis() {
        if (mNativeHandle == 0 || !GhosttyNative.OSC133_APIS_AVAILABLE) {
            return 0L;
        }
        return GhosttyNative.nativeGetCommandStartTimeMillis(mNativeHandle);
    }

    public synchronized boolean getLastCommandHadStart() {
        if (mNativeHandle == 0 || !GhosttyNative.OSC133_APIS_AVAILABLE) {
            return false;
        }
        return GhosttyNative.nativeGetLastCommandHadStart(mNativeHandle);
    }

    @Nullable
    public synchronized String getLastCommandLine() {
        if (mNativeHandle == 0 || !GhosttyNative.OSC133_APIS_AVAILABLE) {
            return null;
        }
        return GhosttyNative.nativeGetLastCommandLine(mNativeHandle);
    }

    @Nullable
    public synchronized String getLastCommandError() {
        if (mNativeHandle == 0 || !GhosttyNative.OSC133_APIS_AVAILABLE) {
            return null;
        }
        return GhosttyNative.nativeGetLastCommandError(mNativeHandle);
    }

    /**
     * Current kitty keyboard protocol flags (0 = disabled). Bit 0 is
     * "disambiguate escape codes"; when set the input layer should encode keys
     * such as ESC as CSI-u (e.g. ESC -> "\e[27u") so the remote does not wait
     * an escape-sequence disambiguation timeout on a lone ESC.
     */
    public synchronized int getKittyKeyboardFlags() {
        if (mNativeHandle == 0) {
            return 0;
        }
        return GhosttyNative.nativeGetKittyKeyboardFlags(mNativeHandle);
    }

    /**
     * True once the running program has pushed, popped or set Kitty flags itself. The
     * session starts with flags 3 so queries return a useful value, but full key
     * encoding is only safe after the program opted in.
     */
    public synchronized boolean isKittyKeyboardExplicit() {
        if (mNativeHandle == 0) {
            return false;
        }
        return GhosttyNative.nativeIsKittyKeyboardExplicit(mNativeHandle);
    }


    public synchronized void requestFullSnapshotRefresh() {
        if (mNativeHandle == 0) {
            GhosttyLog.warn("requestFullSnapshotRefresh called on a closed terminal content");
            return;
        }
        GhosttyNative.nativeRequestFullSnapshotRefresh(mNativeHandle);
    }

    /**
     * Mark one image generation as not yet sent. The next snapshot repeats its raw pixels, which
     * lets the view recover bytes the shared payload store dropped.
     */
    public synchronized void invalidateImagePayload(int imageId, long generation) {
        if (mNativeHandle == 0) {
            return;
        }
        GhosttyNative.nativeInvalidateImagePayload(mNativeHandle, imageId, generation);
    }

    /** Drop every sent-image record; the next snapshot carries all visible image payloads. */
    public synchronized void resetImagePayloads() {
        if (mNativeHandle == 0) {
            return;
        }
        GhosttyNative.nativeResetImagePayloads(mNativeHandle);
    }

    /**
     * Advance Kitty animations. Must be called on the session worker thread.
     *
     * @return milliseconds until the next animation frame, or {@code -1} when nothing is pending.
     */
    public synchronized long animationTick(long nowMs) {
        if (mNativeHandle == 0) {
            return -1L;
        }
        return GhosttyNative.nativeAnimationTick(mNativeHandle, nowMs);
    }

    public synchronized int append(byte[] data, int offset, int length) {
        validateRange(data, offset, length);
        if (length == 0) {
            return 0;
        }
        if (mNativeHandle == 0) {
            GhosttyLog.warn("append called on a closed terminal content");
            return 0;
        }

        return GhosttyNative.nativeAppend(mNativeHandle, data, offset, length);
    }

    public synchronized long getCompressionActivity() {
        if (mNativeHandle == 0) {
            return 0L;
        }
        return GhosttyNative.nativeGetCompressionActivity(mNativeHandle);
    }

    public synchronized int compressScrollback() {
        if (mNativeHandle == 0) {
            return GhosttyNative.COMPRESSION_RESULT_UNSUPPORTED;
        }
        return GhosttyNative.nativeCompressScrollback(mNativeHandle);
    }

    public synchronized byte[] captureStateSnapshot() {
        if (mNativeHandle == 0) {
            throw new IllegalStateException("Cannot capture a closed terminal");
        }
        byte[] snapshot = GhosttyNative.nativeCaptureStateSnapshot(mNativeHandle);
        if (snapshot == null) {
            throw new IllegalStateException("Could not capture terminal state snapshot");
        }
        return snapshot;
    }

    public synchronized void restoreStateSnapshot(byte[] snapshot) {
        if (snapshot == null || snapshot.length == 0) {
            throw new IllegalArgumentException("snapshot must not be empty");
        }
        if (mNativeHandle == 0) {
            throw new IllegalStateException("Cannot restore a closed terminal");
        }
        if (GhosttyNative.nativeRestoreStateSnapshot(mNativeHandle, snapshot) != 0) {
            throw new IllegalArgumentException("Invalid terminal state snapshot");
        }
    }

    public synchronized int queueMouseEvent(GhosttyMouseEvent event) {
        if (mNativeHandle == 0) {
            GhosttyLog.warn("queueMouseEvent called on a closed terminal content");
            return 0;
        }
        return GhosttyNative.nativeQueueMouseEvent(
            mNativeHandle,
            event.action,
            event.button,
            event.modifiers,
            event.surfaceX,
            event.surfaceY,
            event.screenWidthPx,
            event.screenHeightPx,
            event.cellWidthPx,
            event.cellHeightPx,
            event.paddingTopPx,
            event.paddingRightPx,
            event.paddingBottomPx,
            event.paddingLeftPx
        );
    }

    public synchronized int setFocus(boolean focused) {
        if (mNativeHandle == 0) {
            GhosttyLog.warn("setFocus called on a closed terminal content");
            return -1;
        }
        return GhosttyNative.nativeSetFocus(mNativeHandle, focused);
    }

    public synchronized int drainPendingOutput(byte[] buffer, int offset, int length) {
        validateRange(buffer, offset, length);
        if (length == 0) {
            return 0;
        }
        if (mNativeHandle == 0) {
            GhosttyLog.warn("drainPendingOutput called on a closed terminal content");
            return 0;
        }

        return GhosttyNative.nativeDrainPendingOutput(mNativeHandle, buffer, offset, length);
    }

    @Nullable
    public synchronized String consumePendingTitle() {
        if (mNativeHandle == 0) {
            return null;
        }
        return GhosttyNative.nativeConsumeTitle(mNativeHandle);
    }

    @Nullable
    public synchronized String consumePendingClipboardText() {
        if (mNativeHandle == 0) {
            return null;
        }
        return GhosttyNative.nativeConsumeClipboardText(mNativeHandle);
    }

    @Nullable
    public synchronized String consumePendingReportedPwd() {
        if (mNativeHandle == 0) {
            return null;
        }
        return GhosttyNative.nativeConsumeReportedPwd(mNativeHandle);
    }

    @Nullable
    public synchronized String consumePendingNotificationTitle() {
        if (mNativeHandle == 0) {
            return null;
        }
        return GhosttyNative.nativeConsumeNotificationTitle(mNativeHandle);
    }

    @Nullable
    public synchronized String consumePendingNotificationBody() {
        if (mNativeHandle == 0) {
            return null;
        }
        return GhosttyNative.nativeConsumeNotificationBody(mNativeHandle);
    }

    public synchronized int getProgressState() {
        if (mNativeHandle == 0) {
            return 0;
        }
        return GhosttyNative.nativeGetProgressState(mNativeHandle);
    }

    public synchronized int getProgressValue() {
        if (mNativeHandle == 0) {
            return 0;
        }
        return GhosttyNative.nativeGetProgressValue(mNativeHandle);
    }

    public synchronized long getProgressGeneration() {
        if (mNativeHandle == 0) {
            return 0L;
        }
        return GhosttyNative.nativeGetProgressGeneration(mNativeHandle);
    }

    public synchronized void clearProgress() {
        if (mNativeHandle == 0) {
            return;
        }
        GhosttyNative.nativeClearProgress(mNativeHandle);
    }

    public synchronized String getProgramStatusSnapshot() {
        if (mNativeHandle == 0) {
            return null;
        }
        return GhosttyNative.nativeProgramStatusSnapshot(mNativeHandle);
    }

    public synchronized void onProgramStatusProcessEnded() {
        if (mNativeHandle == 0) {
            return;
        }
        GhosttyNative.nativeProgramStatusProcessEnded(mNativeHandle);
    }

    public synchronized boolean isCursorKeysApplicationMode() {
        return (getModeBits() & GhosttyNative.MODE_CURSOR_KEYS_APPLICATION) != 0;
    }

    public synchronized boolean isKeypadApplicationMode() {
        return (getModeBits() & GhosttyNative.MODE_KEYPAD_APPLICATION) != 0;
    }

    public synchronized boolean isBracketedPasteMode() {
        return (getModeBits() & GhosttyNative.MODE_BRACKETED_PASTE) != 0;
    }

    public synchronized boolean isMouseProtocolSgr() {
        return (getModeBits() & GhosttyNative.MODE_MOUSE_PROTOCOL_SGR) != 0;
    }

    public synchronized void setCursorBlinkingEnabled(boolean enabled) {
        mCursorBlinkingEnabled = enabled;
    }

    public synchronized void setCursorBlinkState(boolean visible) {
        mCursorBlinkState = visible;
    }

    public synchronized boolean isCursorEnabled() {
        if (mNativeHandle == 0) {
            return false;
        }
        return GhosttyNative.nativeIsCursorVisible(mNativeHandle);
    }

    @Override
    public synchronized int getColumns() {
        if (mNativeHandle == 0) {
            return 0;
        }
        return GhosttyNative.nativeGetColumns(mNativeHandle);
    }

    @Override
    public synchronized int getRows() {
        if (mNativeHandle == 0) {
            return 0;
        }
        return GhosttyNative.nativeGetRows(mNativeHandle);
    }

    @Override
    public synchronized int getActiveRows() {
        if (mNativeHandle == 0) {
            return 0;
        }
        return GhosttyNative.nativeGetActiveRows(mNativeHandle);
    }

    @Override
    public synchronized int getActiveTranscriptRows() {
        if (mNativeHandle == 0) {
            return 0;
        }
        return GhosttyNative.nativeGetActiveTranscriptRows(mNativeHandle);
    }

    public synchronized int getModeBits() {
        if (mNativeHandle == 0) {
            return 0;
        }
        return GhosttyNative.nativeGetModeBits(mNativeHandle);
    }

    /**
     * Ends a synchronized output hold (DECSET 2026). The host owns the safety
     * timeout, so this is how a program that never sends DECRST 2026 gets
     * unblocked. Does nothing when no hold is active.
     */
    public synchronized void clearSynchronizedOutput() {
        if (mNativeHandle == 0) {
            return;
        }
        GhosttyNative.nativeClearSynchronizedOutput(mNativeHandle);
    }

    /**
     * Consumes one DECSET 2026 request flag. Repeated `h` while the hold is
     * already active still returns true, mirroring Ghostty's timer restart.
     */
    public synchronized boolean takeSynchronizedOutputSet() {
        if (mNativeHandle == 0) {
            return false;
        }
        return GhosttyNative.nativeTakeSynchronizedOutputSet(mNativeHandle);
    }

    @Override
    public synchronized boolean isAlternateBufferActive() {
        if (mNativeHandle == 0) {
            return false;
        }
        return GhosttyNative.nativeIsAlternateBufferActive(mNativeHandle);
    }

    @Override
    public synchronized boolean isMouseTrackingActive() {
        return (getModeBits() & GhosttyNative.MODE_MOUSE_TRACKING) != 0;
    }

    @Override
    public synchronized boolean isReverseVideo() {
        if (mNativeHandle == 0) {
            return false;
        }
        return GhosttyNative.nativeIsReverseVideo(mNativeHandle);
    }

    /** Explicit OSC 12 cursor colour override, or 0 when none is active. */
    public synchronized int getCursorOverrideColor() {
        if (mNativeHandle == 0) {
            return 0;
        }
        return GhosttyNative.nativeGetCursorOverrideColor(mNativeHandle);
    }

    @Override
    public synchronized int getCursorRow() {
        if (mNativeHandle == 0) {
            return 0;
        }
        return GhosttyNative.nativeGetCursorRow(mNativeHandle);
    }

    @Override
    public synchronized int getCursorCol() {
        if (mNativeHandle == 0) {
            return 0;
        }
        return GhosttyNative.nativeGetCursorCol(mNativeHandle);
    }

    @Override
    public synchronized int getCursorStyle() {
        if (mNativeHandle == 0) {
            return 0;
        }
        return GhosttyNative.nativeGetCursorStyle(mNativeHandle);
    }

    @Override
    public synchronized boolean shouldCursorBeVisible() {
        if (mNativeHandle == 0) {
            return false;
        }
        if (!GhosttyNative.nativeIsCursorVisible(mNativeHandle)) {
            return false;
        }

        return !mCursorBlinkingEnabled || mCursorBlinkState;
    }

    @Nullable
    @Override
    public synchronized String getSelectedText(int startColumn, int startRow, int endColumn, int endRow) {
        if (mNativeHandle == 0) {
            return null;
        }
        return GhosttyNative.nativeGetSelectedText(mNativeHandle, startColumn, startRow, endColumn, endRow, 0);
    }

    @Nullable
    @Override
    public synchronized String getWordAtLocation(int column, int row) {
        if (mNativeHandle == 0) {
            return null;
        }
        return GhosttyNative.nativeGetWordAtLocation(mNativeHandle, column, row);
    }

    public synchronized long selectionRevision() {
        if (mNativeHandle == 0 || !GhosttyNative.SELECTION_APIS_AVAILABLE) {
            return 0L;
        }
        return GhosttyNative.nativeSelectionRevision(mNativeHandle);
    }

    public synchronized int selectionState() {
        if (mNativeHandle == 0 || !GhosttyNative.SELECTION_APIS_AVAILABLE) {
            return 0;
        }
        return GhosttyNative.nativeSelectionState(mNativeHandle);
    }

    public synchronized int selectionPress(int column, int externalRow, double xpos, double ypos,
                                           boolean hasTime, long timeNanos, double maxDistance,
                                           long repeatInterval, int behavior0, int behavior1,
                                           int behavior2) {
        if (mNativeHandle == 0 || !GhosttyNative.SELECTION_APIS_AVAILABLE) {
            return 0;
        }
        return GhosttyNative.nativeSelectionPress(mNativeHandle, column, externalRow, xpos, ypos,
            hasTime, timeNanos, maxDistance, repeatInterval, behavior0, behavior1, behavior2);
    }

    public synchronized int selectionDrag(int column, int externalRow, double xpos, double ypos,
                                          boolean rectangle, int columns, int cellWidth,
                                          int paddingLeft, int screenHeight) {
        if (mNativeHandle == 0 || !GhosttyNative.SELECTION_APIS_AVAILABLE) {
            return 0;
        }
        return GhosttyNative.nativeSelectionDrag(mNativeHandle, column, externalRow, xpos, ypos,
            rectangle, columns, cellWidth, paddingLeft, screenHeight);
    }

    public synchronized int selectionAutoscrollTick(int viewportX, int viewportY, double xpos,
                                                    double ypos, boolean rectangle, int columns,
                                                    int cellWidth, int paddingLeft,
                                                    int screenHeight) {
        if (mNativeHandle == 0 || !GhosttyNative.SELECTION_APIS_AVAILABLE) {
            return 0;
        }
        return GhosttyNative.nativeSelectionAutoscrollTick(mNativeHandle, viewportX, viewportY,
            xpos, ypos, rectangle, columns, cellWidth, paddingLeft, screenHeight);
    }

    public synchronized void selectionRelease(boolean hasPin, int column, int externalRow) {
        if (mNativeHandle == 0 || !GhosttyNative.SELECTION_APIS_AVAILABLE) {
            return;
        }
        GhosttyNative.nativeSelectionRelease(mNativeHandle, hasPin, column, externalRow);
    }

    public synchronized int selectionDeepPress() {
        if (mNativeHandle == 0 || !GhosttyNative.SELECTION_APIS_AVAILABLE) {
            return 0;
        }
        return GhosttyNative.nativeSelectionDeepPress(mNativeHandle);
    }

    public synchronized void selectionClear() {
        if (mNativeHandle == 0 || !GhosttyNative.SELECTION_APIS_AVAILABLE) {
            return;
        }
        GhosttyNative.nativeSelectionClear(mNativeHandle);
    }

    public synchronized void selectionResetGesture() {
        if (mNativeHandle == 0 || !GhosttyNative.SELECTION_APIS_AVAILABLE) {
            return;
        }
        GhosttyNative.nativeSelectionResetGesture(mNativeHandle);
    }

    public synchronized int selectionSelectWord(int column, int externalRow) {
        if (mNativeHandle == 0 || !GhosttyNative.SELECTION_APIS_AVAILABLE) {
            return 0;
        }
        return GhosttyNative.nativeSelectionSelectWord(mNativeHandle, column, externalRow);
    }

    public synchronized int selectionSelectLine(int column, int externalRow) {
        if (mNativeHandle == 0 || !GhosttyNative.SELECTION_APIS_AVAILABLE) {
            return 0;
        }
        return GhosttyNative.nativeSelectionSelectLine(mNativeHandle, column, externalRow);
    }

    public synchronized int selectionSelectAll() {
        if (mNativeHandle == 0 || !GhosttyNative.SELECTION_APIS_AVAILABLE) {
            return 0;
        }
        return GhosttyNative.nativeSelectionSelectAll(mNativeHandle);
    }

    public synchronized int selectionSelectOutput(int column, int externalRow) {
        if (mNativeHandle == 0 || !GhosttyNative.SELECTION_APIS_AVAILABLE) {
            return 0;
        }
        return GhosttyNative.nativeSelectionSelectOutput(mNativeHandle, column, externalRow);
    }

    public synchronized int selectionSetEndpoint(int which, int column, int externalRow, int edge) {
        if (mNativeHandle == 0 || !GhosttyNative.SELECTION_APIS_AVAILABLE) {
            return 0;
        }
        return GhosttyNative.nativeSelectionSetEndpoint(mNativeHandle, which, column, externalRow, edge);
    }

    public synchronized int selectionAdjust(int adjustment) {
        if (mNativeHandle == 0 || !GhosttyNative.SELECTION_APIS_AVAILABLE) {
            return 0;
        }
        return GhosttyNative.nativeSelectionAdjust(mNativeHandle, adjustment);
    }

    @Nullable
    public synchronized String formatSelection(int flags) {
        if (mNativeHandle == 0 || !GhosttyNative.SELECTION_APIS_AVAILABLE) {
            return null;
        }
        return GhosttyNative.nativeSelectionFormat(mNativeHandle, flags);
    }

    @Nullable
    @Override
    public synchronized String getTranscriptText(boolean joinLines, boolean trim) {
        if (mNativeHandle == 0) {
            return null;
        }
        int flags = 0;
        if (joinLines) {
            flags |= GhosttyNative.TRANSCRIPT_FLAG_JOIN_LINES;
        }
        if (trim) {
            flags |= GhosttyNative.TRANSCRIPT_FLAG_TRIM;
        }

        return GhosttyNative.nativeGetTranscriptText(mNativeHandle, flags);
    }

    @Override
    public int fillSnapshot(int topRow, ScreenSnapshot snapshot) {
        setViewportTopRow(topRow);
        return fillSnapshot(snapshot);
    }

    public int fillSnapshot(ScreenSnapshot snapshot) {
        long snapshotStartNanos = SystemClock.elapsedRealtimeNanos();
        long nativeHandle;
        int requiredBytes;

        synchronized (this) {
            if (mNativeHandle == 0) {
                GhosttyLog.warn("fillSnapshot called on a closed terminal content");
                return 0;
            }
            nativeHandle = mNativeHandle;
            snapshot.getBuffer().clear();

            requiredBytes = GhosttyNative.nativeFillSnapshotCurrentViewport(nativeHandle, snapshot.getBuffer(), snapshot.getCapacityBytes());
            if (requiredBytes < 0) {
                GhosttyLog.error("nativeFillSnapshotCurrentViewport failed handle=0x" + Long.toHexString(nativeHandle) + " capacity=" + snapshot.getCapacityBytes());
                throw new IllegalStateException("nativeFillSnapshotCurrentViewport failed");
            }
            if (requiredBytes > snapshot.getCapacityBytes()) {
                snapshot.ensureCapacity(requiredBytes);
                snapshot.getBuffer().clear();
                requiredBytes = GhosttyNative.nativeFillSnapshotCurrentViewport(nativeHandle, snapshot.getBuffer(), snapshot.getCapacityBytes());
                if (requiredBytes < 0 || requiredBytes > snapshot.getCapacityBytes()) {
                    GhosttyLog.error("nativeFillSnapshotCurrentViewport buffer too small after resize handle=0x" + Long.toHexString(nativeHandle) + " required=" + requiredBytes + " capacity=" + snapshot.getCapacityBytes());
                    throw new IllegalStateException("nativeFillSnapshotCurrentViewport buffer too small: required=" + requiredBytes + ", capacity=" + snapshot.getCapacityBytes());
                }
            }
        }

        long nativeFillDurationNanos = SystemClock.elapsedRealtimeNanos() - snapshotStartNanos;
        try {
            snapshot.markNativeSnapshot(requiredBytes);
            snapshot.applyCursorBlinkState(mCursorBlinkingEnabled, mCursorBlinkState);
        } catch (RuntimeException error) {
            GhosttyLog.error("markNativeSnapshot failed required=" + requiredBytes, error);
            throw error;
        }

        long totalDurationNanos = SystemClock.elapsedRealtimeNanos() - snapshotStartNanos;
        long parseDurationNanos = Math.max(0L, totalDurationNanos - nativeFillDurationNanos);
        logSnapshotFillPerfIfNeeded(nativeHandle, snapshot.getTopRow(), snapshot.getRows(), snapshot.getColumns(), requiredBytes,
            nativeFillDurationNanos, parseDurationNanos, totalDurationNanos);
        return requiredBytes;
    }

    public int fillViewportLinks(ViewportLinkSnapshot snapshot) {
        if (snapshot == null) {
            throw new IllegalArgumentException("snapshot must not be null");
        }

        long nativeHandle;
        int requiredBytes;
        synchronized (this) {
            if (mNativeHandle == 0) {
                GhosttyLog.warn("fillViewportLinks called on a closed terminal content");
                return 0;
            }
            nativeHandle = mNativeHandle;
            snapshot.getBuffer().clear();

            requiredBytes = GhosttyNative.nativeFillViewportLinks(nativeHandle, snapshot.getBuffer(), snapshot.getCapacityBytes());
            if (requiredBytes < 0) {
                GhosttyLog.error("nativeFillViewportLinks failed handle=0x" + Long.toHexString(nativeHandle)
                    + " capacity=" + snapshot.getCapacityBytes());
                throw new IllegalStateException("nativeFillViewportLinks failed");
            }
            if (requiredBytes > snapshot.getCapacityBytes()) {
                snapshot.ensureCapacity(requiredBytes);
                snapshot.getBuffer().clear();
                requiredBytes = GhosttyNative.nativeFillViewportLinks(nativeHandle, snapshot.getBuffer(), snapshot.getCapacityBytes());
                if (requiredBytes < 0 || requiredBytes > snapshot.getCapacityBytes()) {
                    GhosttyLog.error("nativeFillViewportLinks buffer too small after resize handle=0x"
                        + Long.toHexString(nativeHandle) + " required=" + requiredBytes
                        + " capacity=" + snapshot.getCapacityBytes());
                    throw new IllegalStateException("nativeFillViewportLinks buffer too small: required="
                        + requiredBytes + ", capacity=" + snapshot.getCapacityBytes());
                }
            }
        }

        try {
            snapshot.markNativeSnapshot(requiredBytes);
        } catch (RuntimeException error) {
            GhosttyLog.error("markNativeViewportLinkSnapshot failed required=" + requiredBytes, error);
            throw error;
        }

        return requiredBytes;
    }

    private void logSnapshotFillPerfIfNeeded(long nativeHandle, int topRow, int rows, int columns, int requiredBytes,
                                             long nativeFillDurationNanos, long parseDurationNanos, long totalDurationNanos) {
        mSnapshotFillCount++;
        mSnapshotNativeFillTotalNanos += nativeFillDurationNanos;
        mSnapshotParseTotalNanos += parseDurationNanos;
        mSnapshotTotalNanos += totalDurationNanos;

        boolean slowFill = totalDurationNanos >= SLOW_SNAPSHOT_FILL_NANOS || parseDurationNanos >= SLOW_SNAPSHOT_PARSE_NANOS;
        boolean periodic = GhosttyLog.isEnabled() && (mSnapshotFillCount % PERF_LOG_INTERVAL_FRAMES) == 0;
        if (!slowFill && !periodic) {
            return;
        }

        long averageNativeFillNanos = mSnapshotNativeFillTotalNanos / mSnapshotFillCount;
        long averageParseNanos = mSnapshotParseTotalNanos / mSnapshotFillCount;
        long averageTotalNanos = mSnapshotTotalNanos / mSnapshotFillCount;
        String message = "Snapshot fill perf handle=0x" + Long.toHexString(nativeHandle)
            + " count=" + mSnapshotFillCount
            + " topRow=" + topRow
            + " rows=" + rows
            + " columns=" + columns
            + " requiredBytes=" + requiredBytes
            + " nativeFillMs=" + formatDurationMillis(nativeFillDurationNanos)
            + " parseMs=" + formatDurationMillis(parseDurationNanos)
            + " totalMs=" + formatDurationMillis(totalDurationNanos)
            + " avgNativeFillMs=" + formatDurationMillis(averageNativeFillNanos)
            + " avgParseMs=" + formatDurationMillis(averageParseNanos)
            + " avgTotalMs=" + formatDurationMillis(averageTotalNanos);

        if (slowFill) {
            GhosttyLog.warn(message);
            return;
        }

        GhosttyLog.debug(message);
    }

    private static String formatDurationMillis(long durationNanos) {
        return Double.toString(durationNanos / 1_000_000.0d);
    }

    long requireNativeHandle() {
        return mNativeHandle;
    }

    private static void validateColorScheme(int[] colors) {
        if (colors == null) {
            throw new IllegalArgumentException("colors must not be null");
        }
        if (colors.length < TextStyle.NUM_INDEXED_COLORS) {
            throw new IllegalArgumentException("colors length must be >= " + TextStyle.NUM_INDEXED_COLORS);
        }
    }

    private static void validateRange(byte[] data, int offset, int length) {
        if (data == null) {
            throw new IllegalArgumentException("data must not be null");
        }
        if (offset < 0) {
            throw new IllegalArgumentException("offset must be >= 0");
        }
        if (length < 0) {
            throw new IllegalArgumentException("length must be >= 0");
        }
        if (offset > data.length - length) {
            throw new IllegalArgumentException("offset + length exceeds array length");
        }
    }
}
