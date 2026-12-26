package com.termux.terminal;

import android.os.SystemClock;

import androidx.annotation.Nullable;

import java.nio.ByteBuffer;

public final class GhosttyTerminalContent implements TerminalContent, AutoCloseable {

    private static final int PERF_LOG_INTERVAL_FRAMES = 120;
    private static final long SLOW_SNAPSHOT_FILL_NANOS = 8_000_000L;
    private static final long SLOW_SNAPSHOT_PARSE_NANOS = 4_000_000L;

    private interface NativeSnapshotFiller {
        int fill(long nativeHandle, ByteBuffer buffer, int capacityBytes);
    }

    private interface NativeIntGetter {
        int get(long nativeHandle);
    }

    private interface NativeBooleanGetter {
        boolean get(long nativeHandle);
    }

    private interface NativeLongGetter {
        long get(long nativeHandle);
    }

    private interface NativeStringGetter {
        String get(long nativeHandle);
    }

    private static final NativeSnapshotFiller FILL_SCREEN_SNAPSHOT =
        GhosttyNative::nativeFillSnapshotCurrentViewport;
    private static final NativeSnapshotFiller FILL_VIEWPORT_LINKS =
        GhosttyNative::nativeFillViewportLinks;

    private long mNativeHandle;
    private boolean mCursorBlinkingEnabled;
    private boolean mCursorBlinkState = true;
    private long mSnapshotFillCount;
    private long mSnapshotNativeFillTotalNanos;
    private long mSnapshotParseTotalNanos;
    private long mSnapshotTotalNanos;

    private int nativeInt(NativeIntGetter getter) {
        return mNativeHandle == 0 ? 0 : getter.get(mNativeHandle);
    }

    private boolean nativeBoolean(NativeBooleanGetter getter) {
        return mNativeHandle != 0 && getter.get(mNativeHandle);
    }

    private long nativeLong(NativeLongGetter getter) {
        return mNativeHandle == 0 ? 0L : getter.get(mNativeHandle);
    }

    @Nullable
    private String nativeString(NativeStringGetter getter) {
        return mNativeHandle == 0 ? null : getter.get(mNativeHandle);
    }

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
        return nativeInt(GhosttyNative::nativeGetViewportTopRow);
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
        return GhosttyNative.PROMPT_MARKS_APIS_AVAILABLE
                ? nativeLong(GhosttyNative::nativeGetPromptRowsGeneration) : 0L;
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
        return GhosttyNative.OSC133_APIS_AVAILABLE
                ? nativeLong(GhosttyNative::nativeGetLastCommandGeneration) : 0L;
    }

    public synchronized boolean isCommandRunning() {
        return GhosttyNative.OSC133_APIS_AVAILABLE
                && nativeBoolean(GhosttyNative::nativeIsCommandRunning);
    }

    public synchronized long getCommandStartGeneration() {
        return GhosttyNative.OSC133_APIS_AVAILABLE
                ? nativeLong(GhosttyNative::nativeGetCommandStartGeneration) : 0L;
    }

    public synchronized long getCommandStartTimeMillis() {
        return GhosttyNative.OSC133_APIS_AVAILABLE
                ? nativeLong(GhosttyNative::nativeGetCommandStartTimeMillis) : 0L;
    }

    public synchronized boolean getLastCommandHadStart() {
        return GhosttyNative.OSC133_APIS_AVAILABLE
                && nativeBoolean(GhosttyNative::nativeGetLastCommandHadStart);
    }

    @Nullable
    public synchronized String getLastCommandLine() {
        return GhosttyNative.OSC133_APIS_AVAILABLE
                ? nativeString(GhosttyNative::nativeGetLastCommandLine) : null;
    }

    @Nullable
    public synchronized String getLastCommandError() {
        return GhosttyNative.OSC133_APIS_AVAILABLE
                ? nativeString(GhosttyNative::nativeGetLastCommandError) : null;
    }

    /**
     * Current kitty keyboard protocol flags (0 = disabled). Bit 0 is
     * "disambiguate escape codes"; when set the input layer should encode keys
     * such as ESC as CSI-u (e.g. ESC -> "\e[27u") so the remote does not wait
     * an escape-sequence disambiguation timeout on a lone ESC.
     */
    public synchronized int getKittyKeyboardFlags() {
        return nativeInt(GhosttyNative::nativeGetKittyKeyboardFlags);
    }

    /**
     * True once the running program has pushed, popped or set Kitty flags itself. The
     * session starts with flags 3 so queries return a useful value, but full key
     * encoding is only safe after the program opted in.
     */
    public synchronized boolean isKittyKeyboardExplicit() {
        return nativeBoolean(GhosttyNative::nativeIsKittyKeyboardExplicit);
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
        if (!validateBufferOperation("append", data, offset, length)) {
            return 0;
        }
        return GhosttyNative.nativeAppend(mNativeHandle, data, offset, length);
    }

    private boolean validateBufferOperation(String operation, byte[] data, int offset,
                                            int length) {
        validateRange(data, offset, length);
        if (length == 0) {
            return false;
        }
        if (mNativeHandle == 0) {
            GhosttyLog.warn(operation + " called on a closed terminal content");
            return false;
        }
        return true;
    }

    public synchronized long getCompressionActivity() {
        return nativeLong(GhosttyNative::nativeGetCompressionActivity);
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
        if (!validateBufferOperation("drainPendingOutput", buffer, offset, length)) {
            return 0;
        }
        return GhosttyNative.nativeDrainPendingOutput(mNativeHandle, buffer, offset, length);
    }

    @Nullable
    public synchronized String consumePendingTitle() {
        return nativeString(GhosttyNative::nativeConsumeTitle);
    }

    @Nullable
    public synchronized String consumePendingClipboardText() {
        return nativeString(GhosttyNative::nativeConsumeClipboardText);
    }

    @Nullable
    public synchronized String consumePendingReportedPwd() {
        return nativeString(GhosttyNative::nativeConsumeReportedPwd);
    }

    @Nullable
    public synchronized String consumePendingNotificationTitle() {
        return nativeString(GhosttyNative::nativeConsumeNotificationTitle);
    }

    @Nullable
    public synchronized String consumePendingNotificationBody() {
        return nativeString(GhosttyNative::nativeConsumeNotificationBody);
    }

    public synchronized int getProgressState() {
        return nativeInt(GhosttyNative::nativeGetProgressState);
    }

    public synchronized int getProgressValue() {
        return nativeInt(GhosttyNative::nativeGetProgressValue);
    }

    public synchronized long getProgressGeneration() {
        return nativeLong(GhosttyNative::nativeGetProgressGeneration);
    }

    public synchronized void clearProgress() {
        if (mNativeHandle == 0) {
            return;
        }
        GhosttyNative.nativeClearProgress(mNativeHandle);
    }

    public synchronized String getProgramStatusSnapshot() {
        return nativeString(GhosttyNative::nativeProgramStatusSnapshot);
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
        return nativeBoolean(GhosttyNative::nativeIsCursorVisible);
    }

    @Override
    public synchronized int getColumns() {
        return nativeInt(GhosttyNative::nativeGetColumns);
    }

    @Override
    public synchronized int getRows() {
        return nativeInt(GhosttyNative::nativeGetRows);
    }

    @Override
    public synchronized int getActiveRows() {
        return nativeInt(GhosttyNative::nativeGetActiveRows);
    }

    @Override
    public synchronized int getActiveTranscriptRows() {
        return nativeInt(GhosttyNative::nativeGetActiveTranscriptRows);
    }

    public synchronized int getModeBits() {
        return nativeInt(GhosttyNative::nativeGetModeBits);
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
        return nativeBoolean(GhosttyNative::nativeTakeSynchronizedOutputSet);
    }

    @Override
    public synchronized boolean isAlternateBufferActive() {
        return nativeBoolean(GhosttyNative::nativeIsAlternateBufferActive);
    }

    @Override
    public synchronized boolean isMouseTrackingActive() {
        return (getModeBits() & GhosttyNative.MODE_MOUSE_TRACKING) != 0;
    }

    @Override
    public synchronized boolean isReverseVideo() {
        return nativeBoolean(GhosttyNative::nativeIsReverseVideo);
    }

    /** Explicit OSC 12 cursor colour override, or 0 when none is active. */
    public synchronized int getCursorOverrideColor() {
        return nativeInt(GhosttyNative::nativeGetCursorOverrideColor);
    }

    @Override
    public synchronized int getCursorRow() {
        return nativeInt(GhosttyNative::nativeGetCursorRow);
    }

    @Override
    public synchronized int getCursorCol() {
        return nativeInt(GhosttyNative::nativeGetCursorCol);
    }

    @Override
    public synchronized int getCursorStyle() {
        return nativeInt(GhosttyNative::nativeGetCursorStyle);
    }

    /**
     * Configure the cursor shape used by the terminal default (RIS, DECSTR, DECSCUSR 0).
     * An explicit appearance chosen by the running program is left untouched.
     */
    public synchronized void setDefaultCursorStyle(int style) {
        if (mNativeHandle == 0 || !GhosttyNative.CURSOR_DEFAULT_APIS_AVAILABLE) {
            return;
        }
        int result = GhosttyNative.nativeSetDefaultCursorStyle(mNativeHandle, style);
        if (result != 0) {
            GhosttyLog.warn("nativeSetDefaultCursorStyle failed handle=0x"
                + Long.toHexString(mNativeHandle) + " style=" + style + " result=" + result);
        }
    }

    /**
     * Configure blink for the terminal default cursor. Host blinking still controls the visible
     * blink phase, but the native default mode stays consistent with the preference.
     */
    public synchronized void setDefaultCursorBlink(boolean blink) {
        if (mNativeHandle == 0 || !GhosttyNative.CURSOR_DEFAULT_APIS_AVAILABLE) {
            return;
        }
        int result = GhosttyNative.nativeSetDefaultCursorBlink(mNativeHandle, blink);
        if (result != 0) {
            GhosttyLog.warn("nativeSetDefaultCursorBlink failed handle=0x"
                + Long.toHexString(mNativeHandle) + " blink=" + blink + " result=" + result);
        }
    }

    @Override
    public synchronized boolean shouldCursorBeVisible() {
        return nativeBoolean(GhosttyNative::nativeIsCursorVisible)
                && (!mCursorBlinkingEnabled || mCursorBlinkState);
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
        return GhosttyNative.SELECTION_APIS_AVAILABLE
                ? nativeLong(GhosttyNative::nativeSelectionRevision) : 0L;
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

    public synchronized int selectionSetEndpoint(int which, int column, int externalRow, int edge) {
        if (mNativeHandle == 0 || !GhosttyNative.SELECTION_APIS_AVAILABLE) {
            return 0;
        }
        return GhosttyNative.nativeSelectionSetEndpoint(mNativeHandle, which, column, externalRow, edge);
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
            nativeHandle = nativeHandleOrWarn("fillSnapshot");
            if (nativeHandle == 0) {
                return 0;
            }
            requiredBytes = fillNativeSnapshot(nativeHandle, snapshot, FILL_SCREEN_SNAPSHOT,
                "nativeFillSnapshotCurrentViewport");
        }

        long nativeFillDurationNanos = SystemClock.elapsedRealtimeNanos() - snapshotStartNanos;
        markNativeSnapshot(snapshot, requiredBytes, "markNativeSnapshot");
        snapshot.applyCursorBlinkState(mCursorBlinkingEnabled, mCursorBlinkState);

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

        int requiredBytes;
        synchronized (this) {
            long nativeHandle = nativeHandleOrWarn("fillViewportLinks");
            if (nativeHandle == 0) {
                return 0;
            }
            requiredBytes = fillNativeSnapshot(nativeHandle, snapshot, FILL_VIEWPORT_LINKS,
                "nativeFillViewportLinks");
        }

        markNativeSnapshot(snapshot, requiredBytes, "markNativeViewportLinkSnapshot");
        return requiredBytes;
    }

    /** Must be called while holding this instance's lock. */
    private long nativeHandleOrWarn(String methodName) {
        if (mNativeHandle == 0) {
            GhosttyLog.warn(methodName + " called on a closed terminal content");
        }
        return mNativeHandle;
    }

    private static void markNativeSnapshot(NativeSnapshotBuffer snapshot, int requiredBytes,
                                           String errorLabel) {
        try {
            snapshot.markNativeSnapshot(requiredBytes);
        } catch (RuntimeException error) {
            GhosttyLog.error(errorLabel + " failed required=" + requiredBytes, error);
            throw error;
        }
    }

    private static int fillNativeSnapshot(long nativeHandle, NativeSnapshotBuffer snapshot,
                                          NativeSnapshotFiller filler, String nativeFunction) {
        snapshot.getBuffer().clear();
        int capacity = snapshot.getCapacityBytes();
        int requiredBytes = filler.fill(nativeHandle, snapshot.getBuffer(), capacity);
        if (requiredBytes < 0) {
            GhosttyLog.error(nativeFunction + " failed handle=0x" + Long.toHexString(nativeHandle)
                + " capacity=" + capacity);
            throw new IllegalStateException(nativeFunction + " failed");
        }
        if (requiredBytes > capacity) {
            snapshot.ensureCapacity(requiredBytes);
            snapshot.getBuffer().clear();
            capacity = snapshot.getCapacityBytes();
            requiredBytes = filler.fill(nativeHandle, snapshot.getBuffer(), capacity);
            if (requiredBytes < 0 || requiredBytes > capacity) {
                GhosttyLog.error(nativeFunction + " buffer too small after resize handle=0x"
                    + Long.toHexString(nativeHandle) + " required=" + requiredBytes
                    + " capacity=" + capacity);
                throw new IllegalStateException(nativeFunction + " buffer too small: required="
                    + requiredBytes + ", capacity=" + capacity);
            }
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
