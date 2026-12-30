package com.termux.terminal;

import androidx.annotation.Nullable;

import java.nio.ByteBuffer;

public final class GhosttyNative {

    static final int APPEND_RESULT_SCREEN_CHANGED = 1;
    static final int APPEND_RESULT_CURSOR_CHANGED = 1 << 1;
    static final int APPEND_RESULT_TITLE_CHANGED = 1 << 2;
    static final int APPEND_RESULT_BELL = 1 << 3;
    static final int APPEND_RESULT_CLIPBOARD_COPY = 1 << 4;
    static final int APPEND_RESULT_COLORS_CHANGED = 1 << 5;
    static final int APPEND_RESULT_REPLY_BYTES_AVAILABLE = 1 << 6;
    static final int APPEND_RESULT_DESKTOP_NOTIFICATION = 1 << 7;
    static final int APPEND_RESULT_PROGRESS = 1 << 8;
    static final int APPEND_RESULT_PROGRAM_STATUS = 1 << 9;
    static final int APPEND_RESULT_PWD_CHANGED = 1 << 10;
    static final int APPEND_RESULT_COMMAND_END = 1 << 11;
    static final int APPEND_RESULT_PROMPT_ROWS_CHANGED = 1 << 12;
    static final int APPEND_RESULT_COMMAND_START = 1 << 13;

    static final int MODE_CURSOR_KEYS_APPLICATION = 1;
    static final int MODE_KEYPAD_APPLICATION = 1 << 1;
    static final int MODE_MOUSE_TRACKING = 1 << 2;
    static final int MODE_BRACKETED_PASTE = 1 << 3;
    static final int MODE_MOUSE_PROTOCOL_SGR = 1 << 4;
    static final int MODE_ALTERNATE_BUFFER = 1 << 5;
    static final int MODE_SYNCHRONIZED_OUTPUT = 1 << 6;
    static final int MODE_CURSOR_AT_PROMPT = 1 << 7;
    static final int MODE_PROMPT_CLICK = 1 << 8;

    static final int NO_PROMPT_START_ROW = Integer.MIN_VALUE;
    static final int NO_COMMAND_EXIT_CODE = Integer.MIN_VALUE;

    static final int PROGRESS_STATE_NONE = 0;
    static final int PROGRESS_STATE_SET = 1;
    static final int PROGRESS_STATE_ERROR = 2;
    static final int PROGRESS_STATE_INDETERMINATE = 3;
    static final int PROGRESS_STATE_PAUSE = 4;

    static final int TRANSCRIPT_FLAG_JOIN_LINES = 1;
    static final int TRANSCRIPT_FLAG_TRIM = 1 << 1;

    static final int COMPRESSION_RESULT_UNSUPPORTED = 0;
    static final int COMPRESSION_RESULT_PENDING = 1;
    static final int COMPRESSION_RESULT_COMPLETE = 2;

    static final int SELECTION_BEHAVIOR_WORD = 1;
    static final int SELECTION_BEHAVIOR_LINE = 2;
    static final int SELECTION_BEHAVIOR_OUTPUT = 3;

    static final int SELECTION_ENDPOINT_START = 0;
    static final int SELECTION_ENDPOINT_END = 1;

    static final int SELECTION_FORMAT_TRIM = 1;
    static final int SELECTION_FORMAT_UNWRAP = 1 << 1;

    private static final boolean LIBRARY_LOADED;

    /**
     * Whether the loaded native library exports the OSC 133 prompt and command
     * status entry points. Java calls those unconditionally from the worker and
     * resize paths, so a stale library without them must degrade to "no prompts"
     * instead of throwing {@link UnsatisfiedLinkError} on every append.
     */
    static final boolean OSC133_APIS_AVAILABLE;

    /** Whether the loaded native library can enumerate prompt starts for scrollbar marks. */
    static final boolean PROMPT_MARKS_APIS_AVAILABLE;

    /** Whether the loaded native library can extract a soft-wrapped prompt label line. */
    static final boolean PROMPT_LABEL_APIS_AVAILABLE;

    /** Whether the loaded native library owns the selection state and gesture API. */
    static final boolean SELECTION_APIS_AVAILABLE;

    /** Whether the loaded native library can configure default cursor style and blinking. */
    static final boolean CURSOR_DEFAULT_APIS_AVAILABLE;

    static {
        boolean loaded;
        try {
            System.loadLibrary("termux-ghostty");
            loaded = true;
            GhosttyLog.info("Loaded libtermux-ghostty.so");
        } catch (UnsatisfiedLinkError error) {
            loaded = false;
            GhosttyLog.warn("Failed to load libtermux-ghostty.so", error);
        }
        LIBRARY_LOADED = loaded;
        if (loaded) {
            try {
                GhosttyCrashConfig.onNativeLoaded();
            } catch (UnsatisfiedLinkError error) {
                GhosttyLog.warn("Native library lacks crash reporter API; native crashes will not be logged", error);
            }
        }
    }

    private static boolean probeNativeApis(Runnable probe, String warning) {
        if (!LIBRARY_LOADED) {
            return false;
        }
        try {
            probe.run();
            return true;
        } catch (UnsatisfiedLinkError error) {
            GhosttyLog.warn(warning, error);
            return false;
        }
    }

    static {
        OSC133_APIS_AVAILABLE = probeNativeApis(() -> {
            nativeGetPromptStartRow(0L);
            nativeTryPromptClick(0L, 0, 0);
            nativeScrollToPrompt(0L, 0);
            nativeGetLastCommandExitCode(0L);
            nativeGetLastCommandGeneration(0L);
            nativeIsCommandRunning(0L);
            nativeGetCommandStartGeneration(0L);
            nativeGetCommandStartTimeMillis(0L);
            nativeGetLastCommandHadStart(0L);
            nativeGetLastCommandLine(0L);
            nativeGetLastCommandError(0L);
        }, "Native library lacks OSC 133 prompt APIs; rebuild native libraries");
    }

    static {
        PROMPT_MARKS_APIS_AVAILABLE = probeNativeApis(() -> {
            nativeGetPromptRowsGeneration(0L);
            nativeFillPromptRows(0L, new int[0], 0);
        }, "Native library lacks prompt-mark APIs; scrollbar marks are disabled");
    }

    static {
        PROMPT_LABEL_APIS_AVAILABLE = probeNativeApis(() -> {
            nativeGetPromptLabelText(0L, 0);
        }, "Native library lacks prompt-label APIs; labels fall back to one row");
    }

    static {
        SELECTION_APIS_AVAILABLE = probeNativeApis(() -> {
            nativeSelectionRevision(0L);
            nativeSelectionPress(0L, 0, 0, 0.0, 0.0, false, 0L, 0.0, 0L,
                SELECTION_BEHAVIOR_WORD, SELECTION_BEHAVIOR_LINE, SELECTION_BEHAVIOR_OUTPUT);
            nativeSelectionDrag(0L, 0, 0, 0.0, 0.0, false, 0, 0, 0, 0);
            nativeSelectionAutoscrollTick(0L, 0, 0, 0.0, 0.0, false, 0, 0, 0, 0);
            nativeSelectionRelease(0L, false, 0, 0);
            nativeSelectionClear(0L);
            nativeSelectionResetGesture(0L);
            nativeSelectionSetEndpoint(0L, 0, 0, 0, 0);
            nativeSelectionFormat(0L, 0);
        }, "Native library lacks selection APIs; text selection is disabled");
    }

    static {
        CURSOR_DEFAULT_APIS_AVAILABLE = probeNativeApis(() -> {
            nativeSetDefaultCursorStyle(0L, 0);
            nativeSetDefaultCursorBlink(0L, false);
        }, "Native library lacks default cursor APIs; cursor defaults will not be applied");
    }

    private GhosttyNative() {
    }

    static boolean isLibraryLoaded() {
        return LIBRARY_LOADED;
    }

    static native void nativeSetCrashLogFilePath(@Nullable String path);

    /**
     * Diagnostic description of the native renderer backend. Never use this as a UI feature
     * switch: the scene path is always used and Canvas remains the final output.
     */
    public static String getRendererInfo() {
        return LIBRARY_LOADED
            ? nativeRendererInfo()
            : "native-renderer: library not loaded";
    }

    static native String nativeRendererInfo();

    /** S2: publish the Java-authoritative layout. Returns 0 on success. */
    static native int nativeSetLayout(
        long nativeHandle,
        long generation,
        int columns,
        int rows,
        int textSizePx,
        float density,
        float naturalCellWidthPx,
        int naturalRowHeightPx,
        int ascentPx,
        int lineSpacingAndAscentPx,
        int viewWidthPx,
        int viewHeightPx,
        float visualCellWidthPx,
        float visualRowHeightPx,
        float gridOriginXPx,
        float gridOriginYPx,
        float scaleX,
        float scaleY,
        float baselineOffsetPx,
        boolean stretched
    );

    /**
     * S2: publish the ordered font descriptor set. Each descriptor occupies seven ints in
     * {@code metadata}: faceIndex, style, fallback, order, weight, italic, source.
     */
    static native int nativeSetFonts(
        long nativeHandle,
        long revision,
        int pixelSize,
        String[] paths,
        int[] metadata
    );

    @Nullable
    static native String nativeRendererDebugInfo(long nativeHandle);

    /** S3: publish view-level renderer config (generation + background alpha). */
    static native int nativeSetRendererConfig(long nativeHandle, long generation, int backgroundAlpha);

    /** S3: pause/resume frame publication and Kitty animation ticks while hidden. */
    static native void nativeSetPaused(long nativeHandle, boolean paused);

    /** S3: publish cursor blink metadata into the native frame. */
    static native void nativeSetCursorBlinkingEnabled(long nativeHandle, boolean enabled);

    /** S3: publish the current cursor blink phase into the native frame. */
    static native void nativeSetCursorBlinkState(long nativeHandle, boolean visible);

    /** S3: frame port/gate diagnostics for verification. */
    @Nullable
    static native String nativeFrameDebugInfo(long nativeHandle);

    /** S4: install Java-owned direct scene buffers and attach the scene presenter. */
    static native int nativeSceneAttach(long nativeHandle, ByteBuffer[] buffers);

    /** S4: stop the scene presenter and drop the scene consumer. */
    static native void nativeSceneDetach(long nativeHandle);

    /** S4: prepare one frame for the scene consumer (single dirty consumer). Returns 1 when busy. */
    static native int nativeScenePrepareFrame(long nativeHandle);

    /** S4: wake the scene thread to consume the prepared frame. */
    static native int nativeSceneRequestFrame(long nativeHandle);

    /** S4: promote the latest published scene to current and return its slot or -1. */
    static native int nativeSceneAcquire(long nativeHandle);

    /** S4: drop the currently displayed scene slot (UI detach / buffer replacement). */
    static native void nativeSceneRelease(long nativeHandle, int slot);

    /** S4 cold path: packed (width << 32) | height for an atlas page / image generation, or 0. */
    static native long nativeSceneBitmapInfo(long nativeHandle, int kind, long id, int generation);

    /** S4 cold path: copy immutable atlas/image pixels into dst. Packed dims or 0. */
    static native long nativeSceneCopyBitmap(long nativeHandle, int kind, long id, int generation, ByteBuffer dst);

    /** S4: scene presenter diagnostics. */
    @Nullable
    static native String nativeSceneDebugInfo(long nativeHandle);

    /** Preview: install Java-owned direct preview scene buffers. */
    static native int nativePreviewAttach(long nativeHandle, ByteBuffer[] buffers);

    /** Preview: publish the Java-authoritative layout snapshot to the preview context. */
    static native int nativePreviewSetLayout(
        long nativeHandle,
        long generation,
        int columns,
        int rows,
        int textSizePx,
        float density,
        float naturalCellWidthPx,
        int naturalRowHeightPx,
        int ascentPx,
        int lineSpacingAndAscentPx,
        int viewWidthPx,
        int viewHeightPx,
        float visualCellWidthPx,
        float visualRowHeightPx,
        float gridOriginXPx,
        float gridOriginYPx,
        float scaleX,
        float scaleY,
        float baselineOffsetPx,
        boolean stretched
    );

    /** Preview: publish the ordered font descriptor set to the preview context. */
    static native int nativePreviewSetFonts(
        long nativeHandle,
        long revision,
        int pixelSize,
        String[] paths,
        int[] metadata
    );

    /** Preview: publish view-level config (generation + background alpha). */
    static native int nativePreviewSetConfig(long nativeHandle, long generation, int backgroundAlpha);

    /** Preview: build and publish one full scene at topRow; returns the acquired slot. */
    static native int nativePreviewRender(long nativeHandle, int topRow);

    /** Preview: release the displayed preview scene slot. */
    static native void nativePreviewRelease(long nativeHandle, int slot);

    /** Preview cold path: packed (width << 32) | height for atlas/image/tile pixels, or 0. */
    static native long nativePreviewBitmapInfo(long nativeHandle, int kind, long id, int generation);

    /** Preview cold path: copy immutable atlas/image/tile pixels into dst. */
    static native long nativePreviewCopyBitmap(long nativeHandle, int kind, long id, int generation, ByteBuffer dst);

    /** Preview diagnostics. */
    @Nullable
    static native String nativePreviewDebugInfo(long nativeHandle);

    interface ScenePublishedListener {
        /** New scene published; bounds are changed pixels in scene coordinates. */
        void onScenePublished(int left, int top, int right, int bottom);

        /** Cold-path notice that the scene thread dropped/overflowed a frame. */
        void onSceneDropped();
    }

    private static final class SceneListenerEntry {
        final long handle;
        final ScenePublishedListener listener;

        SceneListenerEntry(long handle, ScenePublishedListener listener) {
            this.handle = handle;
            this.listener = listener;
        }
    }

    private static final java.util.concurrent.CopyOnWriteArrayList<SceneListenerEntry> SCENE_LISTENERS =
        new java.util.concurrent.CopyOnWriteArrayList<>();

    static void addScenePublishedListener(long nativeHandle, ScenePublishedListener listener) {
        if (nativeHandle == 0 || listener == null) {
            return;
        }
        removeScenePublishedListener(nativeHandle, listener);
        SCENE_LISTENERS.add(new SceneListenerEntry(nativeHandle, listener));
    }

    static void removeScenePublishedListener(long nativeHandle, ScenePublishedListener listener) {
        for (SceneListenerEntry entry : SCENE_LISTENERS) {
            if (entry.handle == nativeHandle && entry.listener == listener) {
                SCENE_LISTENERS.remove(entry);
            }
        }
    }

    static void removeScenePublishedListeners(long nativeHandle) {
        for (SceneListenerEntry entry : SCENE_LISTENERS) {
            if (entry.handle == nativeHandle) {
                SCENE_LISTENERS.remove(entry);
            }
        }
    }

    /** Invoked from the native scene thread when a new CanvasScene slot is published. */
    public static void onNativeScenePublished(long nativeHandle, int left, int top,
                                              int right, int bottom) {
        for (SceneListenerEntry entry : SCENE_LISTENERS) {
            if (entry.handle != nativeHandle) {
                continue;
            }
            try {
                entry.listener.onScenePublished(left, top, right, bottom);
            } catch (RuntimeException error) {
                GhosttyLog.warn("Scene publish listener failed", error);
            }
        }
    }

    /** Invoked from the native scene thread when a frame is dropped or overflows. */
    public static void onNativeSceneDropped(long nativeHandle) {
        for (SceneListenerEntry entry : SCENE_LISTENERS) {
            if (entry.handle != nativeHandle) {
                continue;
            }
            try {
                entry.listener.onSceneDropped();
            } catch (RuntimeException error) {
                GhosttyLog.warn("Scene drop listener failed", error);
            }
        }
    }

    static native long nativeCreate(int columns, int rows, int transcriptRows, int cellWidthPixels, int cellHeightPixels);

    static native void nativeDestroy(long nativeHandle);

    static native void nativeReset(long nativeHandle);

    static native int nativeSetColorScheme(long nativeHandle, int[] colors);

    static native int nativeResize(long nativeHandle, int columns, int rows, int cellWidthPixels, int cellHeightPixels);

    static native int nativeQueueMouseEvent(
        long nativeHandle,
        int action,
        int button,
        int modifiers,
        float surfaceX,
        float surfaceY,
        int screenWidthPx,
        int screenHeightPx,
        int cellWidthPx,
        int cellHeightPx,
        int paddingTopPx,
        int paddingRightPx,
        int paddingBottomPx,
        int paddingLeftPx
    );

    /** Report window focus to the terminal core; mode 1004 gates CSI I/O emission. */
    static native int nativeSetFocus(long nativeHandle, boolean focused);

    static native int nativeAppend(long nativeHandle, byte[] data, int offset, int length);

    static native long nativeGetCompressionActivity(long nativeHandle);

    static native int nativeCompressScrollback(long nativeHandle);

    @Nullable
    static native byte[] nativeCaptureStateSnapshot(long nativeHandle);

    static native int nativeRestoreStateSnapshot(long nativeHandle, byte[] snapshot);

    static native int nativeDrainPendingOutput(long nativeHandle, byte[] buffer, int offset, int length);

    static native int nativeSetViewportTopRow(long nativeHandle, int topRow);

    static native int nativeGetViewportTopRow(long nativeHandle);

    static native void nativeRequestFullFrameRefresh(long nativeHandle);

    /**
     * Marks one image generation as needing payload delivery again. Used when a cached
     * generation must be re-sent to the scene bitmap source.
     */
    static native void nativeInvalidateImagePayload(long nativeHandle, int imageId, long imageGeneration);

    /** Drops every delivered image generation; the next frame resends visible images. */
    static native void nativeResetImagePayloads(long nativeHandle);

    /**
     * Advances Kitty animations to {@code nowMs} (monotonic milliseconds) and returns the delay
     * until the next frame change, or {@code -1} when no future tick is needed.
     */
    static native long nativeAnimationTick(long nativeHandle, long nowMs);

    static native int nativeGetPromptStartRow(long nativeHandle);

    /** Fills {@code out} with the newest prompt-start external rows, ascending, and returns how many were written. */
    static native int nativeFillPromptRows(long nativeHandle, int[] out, int capacity);

    static native long nativeGetPromptRowsGeneration(long nativeHandle);

    @Nullable
    static native String nativeGetPromptLabelText(long nativeHandle, int externalRow);

    static native int nativeTryPromptClick(long nativeHandle, int column, int externalRow);

    static native int nativeScrollToPrompt(long nativeHandle, int delta);

    static native int nativeGetLastCommandExitCode(long nativeHandle);

    static native long nativeGetLastCommandGeneration(long nativeHandle);

    static native boolean nativeIsCommandRunning(long nativeHandle);

    static native long nativeGetCommandStartGeneration(long nativeHandle);

    static native long nativeGetCommandStartTimeMillis(long nativeHandle);

    static native boolean nativeGetLastCommandHadStart(long nativeHandle);

    @Nullable
    static native String nativeGetLastCommandLine(long nativeHandle);

    @Nullable
    static native String nativeGetLastCommandError(long nativeHandle);

    static native int nativeFillLiveState(long nativeHandle, ByteBuffer buffer, int capacity);

    static native int nativeFillViewportLinks(long nativeHandle, ByteBuffer buffer, int capacity);

    @Nullable
    static native String nativeConsumeTitle(long nativeHandle);

    @Nullable
    static native String nativeConsumeClipboardText(long nativeHandle);

    @Nullable
    static native String nativeConsumeReportedPwd(long nativeHandle);

    @Nullable
    static native String nativeConsumeNotificationTitle(long nativeHandle);

    @Nullable
    static native String nativeConsumeNotificationBody(long nativeHandle);

    static native int nativeGetProgressState(long nativeHandle);

    static native int nativeGetProgressValue(long nativeHandle);

    static native long nativeGetProgressGeneration(long nativeHandle);

    static native void nativeClearProgress(long nativeHandle);

    static native String nativeProgramStatusSnapshot(long nativeHandle);

    static native void nativeProgramStatusProcessEnded(long nativeHandle);

    static native int nativeGetColumns(long nativeHandle);

    static native int nativeGetRows(long nativeHandle);

    static native int nativeGetActiveRows(long nativeHandle);

    static native int nativeGetActiveTranscriptRows(long nativeHandle);

    static native int nativeGetModeBits(long nativeHandle);

    /** Ends a DECSET 2026 synchronized output hold; no-op when it is not set. */
    static native void nativeClearSynchronizedOutput(long nativeHandle);

    /** Consumes one DECSET 2026 request flag, including repeats of `h`. */
    static native boolean nativeTakeSynchronizedOutputSet(long nativeHandle);

    static native int nativeGetCursorRow(long nativeHandle);

    static native int nativeGetCursorCol(long nativeHandle);

    static native int nativeGetCursorStyle(long nativeHandle);

    static native int nativeSetDefaultCursorStyle(long nativeHandle, int style);

    static native int nativeSetDefaultCursorBlink(long nativeHandle, boolean blink);

    static native boolean nativeIsCursorVisible(long nativeHandle);

    static native boolean nativeIsReverseVideo(long nativeHandle);

    /** Explicit OSC 12 cursor colour override, or 0 when none is active. */
    static native int nativeGetCursorOverrideColor(long nativeHandle);

    static native boolean nativeIsAlternateBufferActive(long nativeHandle);

    @Nullable
    static native String nativeGetSelectedText(long nativeHandle, int startColumn, int startRow, int endColumn, int endRow, int flags);

    @Nullable
    static native String nativeGetWordAtLocation(long nativeHandle, int column, int row);

    static native long nativeSelectionRevision(long nativeHandle);

    /**
     * Feeds a press into the selection gesture. Returns 1 when the selection was applied,
     * 0 when nothing changed/selected, or a negative value on failure.
     */
    static native int nativeSelectionPress(long nativeHandle, int column, int externalRow,
                                           double xpos, double ypos, boolean hasTime,
                                           long timeNanos, double maxDistance, long repeatInterval,
                                           int behavior0, int behavior1, int behavior2);

    static native int nativeSelectionDrag(long nativeHandle, int column, int externalRow,
                                          double xpos, double ypos, boolean rectangle,
                                          int columns, int cellWidth, int paddingLeft,
                                          int screenHeight);

    static native int nativeSelectionAutoscrollTick(long nativeHandle, int viewportX, int viewportY,
                                                     double xpos, double ypos, boolean rectangle,
                                                     int columns, int cellWidth, int paddingLeft,
                                                     int screenHeight);

    static native void nativeSelectionRelease(long nativeHandle, boolean hasPin,
                                              int column, int externalRow);

    static native void nativeSelectionClear(long nativeHandle);

    static native void nativeSelectionResetGesture(long nativeHandle);

    static native int nativeSelectionSetEndpoint(long nativeHandle, int which,
                                                 int column, int externalRow, int edge);

    /** Formats the active selection; flags are SELECTION_FORMAT_*; returns null without a selection. */
    @Nullable
    static native String nativeSelectionFormat(long nativeHandle, int flags);

    @Nullable
    static native String nativeGetTranscriptText(long nativeHandle, int flags);

    public static native long nativeSshInit(int socketFd, String username, String passwordOrKey, boolean isPassword);
    public static native void nativeSshStart(long sessionHandle);
    public static native void nativeSshDeinit(long sessionHandle);
    /** False once the SSH connection has died or was torn down. */
    public static native boolean nativeSshIsConnected(long sessionHandle);
    /**
     * Starts a PTY channel running {@code command}, or the login shell when null. Returns an op handle, 0 when
     * the session is not running, or -1 when too many ops are pending (retryable). The loop opens the channel
     * step by step: poll {@link #nativeSshOpAwait}, then {@link #nativeSshOpTakeShell}, then
     * {@link #nativeSshOpRelease}.
     */
    public static native long nativeSshStartShell(long sessionHandle, String termType, int cols, int rows, String command);
    /** Closes and frees the shell; the handle must not be used afterwards. */
    public static native void nativeSshCloseShell(long sessionHandle, long shellHandle);
    /**
     * How the remote shell ended, from ShellEnd's native states: 0 running, 1 exited (see the code), 2 signaled
     * (see the signal name), 3 ended with no exit evidence, 4 transport lost, -1 when the handle is invalid.
     * Valid only while the shell handle is live, so query before {@link #nativeSshCloseShell}.
     */
    public static native int nativeSshShellExitState(long shellHandle);
    /** The server's exit status. Meaningful only when {@link #nativeSshShellExitState} is 1. */
    public static native int nativeSshShellExitCode(long shellHandle);
    /** The signal name without SIG, when the state is 2. Null otherwise. */
    public static native String nativeSshShellExitSignal(long shellHandle);
    public static native void nativeSshWrite(long shellHandle, byte[] data, int offset, int length);
    public static native void nativeSshResize(long shellHandle, int cols, int rows);
    public static native void nativeSshSetOutputCallback(long shellHandle, Object callback);
    public static native int nativeGetKittyKeyboardFlags(long terminalHandle);

    /** True once the running program has pushed, popped or set Kitty keyboard flags itself. */
    public static native boolean nativeIsKittyKeyboardExplicit(long terminalHandle);

    /**
     * Encodes one key event with Ghostty's Kitty/legacy key encoder. The caller passes
     * {@link KeyHandler#KEYMOD_*} bits and an action from {@link TerminalInputItem}. Returns the bytes to
     * write, an empty array when the key produces nothing, or null for an invalid event.
     */
    public static native byte[] nativeEncodeKey(int keyCode, int keyModifiers, int action,
                                                int unshiftedCodepoint, byte[] keyText,
                                                boolean cursorApplication, boolean keypadApplication,
                                                int kittyFlags);
    public static native boolean nativeSshIsRunning(long shellHandle);

    /**
     * Links a direct Unix-socket channel to {@code socketPath} (UTF-8, absolute, NUL-free). Returns the stream
     * handle, 0 when the session is no longer running or the path is invalid, or -1 when too many opens are
     * pending (retryable). The open completes on the native loop; poll {@link #nativeSshStreamAwaitOpen}.
     */
    public static native long nativeSshOpenStreamLocal(long sessionHandle, byte[] socketPath);
    /** Waits up to {@code timeoutMs}. Returns 1 when open, 0 while still opening, -1 when closed, -2 when failed. */
    public static native int nativeSshStreamAwaitOpen(long streamHandle, int timeoutMs);
    /**
     * Copies up to {@code length} inbound bytes into {@code buffer}. Returns the count, 0 when nothing
     * arrived within {@code timeoutMs}, -1 at EOF or after close, or -2 when the stream failed.
     */
    public static native int nativeSshStreamRead(long streamHandle, byte[] buffer, int offset, int length, int timeoutMs);
    /**
     * Queues up to {@code length} bytes in order. Returns the count accepted, 0 when no room opened up
     * within {@code timeoutMs}, -1 after close, or -2 when the stream failed or the peer closed it.
     * Accepted bytes are not yet written: call {@link #nativeSshStreamFlush} before treating them as sent.
     */
    public static native int nativeSshStreamWrite(long streamHandle, byte[] data, int offset, int length, int timeoutMs);
    /**
     * Waits up to {@code timeoutMs} until every byte already written has gone out through libssh2.
     * Returns 1 when drained, 0 on timeout, -1 when closed, -2 when failed or the peer closed first.
     */
    public static native int nativeSshStreamFlush(long streamHandle, int timeoutMs);
    /** Requests close. Wakes blocked readers and writers and never blocks on the native loop. Idempotent. */
    public static native void nativeSshStreamClose(long streamHandle);
    /** Drops the JVM's reference. Call once after {@link #nativeSshStreamClose}, with no call in flight. */
    public static native void nativeSshStreamRelease(long streamHandle);
    /** Failure reason after a -2 status: 1 denied, 2 unreachable path, 3 disconnected, 4 other. 0 when none. */
    public static native int nativeSshStreamFailure(long streamHandle);
    /** libssh2's message for the failure, or an empty string. */
    public static native String nativeSshStreamDetail(long streamHandle);

    /**
     * Starts {@code command} on a new exec channel. Returns an op handle, 0 when the session is not running,
     * or -1 when too many ops are pending (retryable).
     */
    public static native long nativeSshStartExec(long sessionHandle, String command);
    /**
     * Starts the SFTP subsystem. Returns an op handle, 0 when the session is not running, or -1 when too many
     * ops are pending (retryable).
     */
    public static native long nativeSshStartSftp(long sessionHandle);
    /**
     * Waits up to {@code timeoutMs}. Returns 1 when the op is done, -2 when it failed, and 0 while it is still
     * waiting. When {@code untilDone} is false, returns 2 once an exec command is running, so the caller can stop
     * bounding the wait by the open deadline and wait for the output with {@code untilDone} true.
     */
    public static native int nativeSshOpAwait(long opHandle, int timeoutMs, boolean untilDone);
    /** Moves the shell to the caller, who owns it from then on. Returns 0 when none is ready or it was taken. */
    public static native long nativeSshOpTakeShell(long opHandle);
    /** Moves the SFTP handle to the caller. Returns 0 when none is ready or it was taken. */
    public static native long nativeSshOpTakeSftp(long opHandle);
    /** Exit status of a finished exec op. */
    public static native int nativeSshOpExitStatus(long opHandle);
    /** Stdout collected by an exec op, as UTF-8. */
    public static native String nativeSshOpOutput(long opHandle);
    /** Stderr collected by an exec op, as UTF-8. */
    public static native String nativeSshOpErrorOutput(long opHandle);
    /** libssh2's message for a failed op, or an empty string. */
    public static native String nativeSshOpDetail(long opHandle);
    /**
     * Drops the caller's reference. Call once the op is done with, including after cancellation. Any shell or
     * SFTP handle that was never taken is closed by the loop. The handle must not be used afterwards.
     */
    public static native void nativeSshOpRelease(long opHandle);
    public static native void nativeSftpClose(long sessionHandle, long sftpHandle);
    public static native String nativeSftpListFiles(long sessionHandle, long sftpHandle, String path);
    public static native boolean nativeSftpMkdir(long sessionHandle, long sftpHandle, String path, int permissions);
    public static native boolean nativeSftpDelete(long sessionHandle, long sftpHandle, String path);
    public static native boolean nativeSftpRename(long sessionHandle, long sftpHandle, String oldPath, String newPath);
    public static native long nativeSftpFileOpen(long sessionHandle, long sftpHandle, String path, int flags, int mode);
    public static native void nativeSftpFileClose(long sessionHandle, long fileHandle);
    public static native int nativeSftpFileRead(long sessionHandle, long fileHandle, byte[] buffer, int offset, int length);
    public static native int nativeSftpFileWrite(long sessionHandle, long fileHandle, byte[] buffer, int offset, int length);
}
