package com.termux.terminal;

import android.os.Handler;
import android.os.Looper;
import android.os.Message;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;
import android.view.KeyEvent;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A dedicated worker thread for Ghostty-backed terminal sessions.
 * <p>
 * This thread is the sole owner of the Ghostty native state and is responsible for:
 * <ul>
 *     <li>Appending PTY output to the native Ghostty terminal.</li>
 *     <li>Handling resizes, viewport scroll, and resets.</li>
 *     <li>Building frame publications for rendering on the UI thread.</li>
 *     <li>Draining pending output from Ghostty (e.g. CPR, DSR).</li>
 *     <li>Handling side-effects like title changes, bell, and clipboard.</li>
 * </ul>
 */
final class GhosttySessionWorker extends Thread {

    private static final int MSG_APPEND = 1;
    private static final int MSG_RESIZE = 2;
    private static final int MSG_RESET = 3;
    private static final int MSG_SHUTDOWN = 4;
    private static final int MSG_APPEND_DIRECT = 5;
    private static final int MSG_BUILD_SNAPSHOT = 6;
    private static final int MSG_VIEWPORT_SCROLL = 7;
    private static final int MSG_REQUEST_FULL_SNAPSHOT_REFRESH = 8;
    private static final int MSG_MOUSE_EVENT = 9;
    private static final int MSG_PROGRESS_TIMEOUT = 10;
    private static final int MSG_APPLY_COLOR_SCHEME = 11;
    private static final int MSG_FOCUS_EVENT = 12;

    private static final int MSG_SET_CURSOR_BLINKING_ENABLED = 13;
    private static final int MSG_SET_CURSOR_BLINK_STATE = 14;
    private static final int MSG_COMPRESS_SCROLLBACK = 16;
    private static final int MSG_CAPTURE_STATE_SNAPSHOT = 17;
    private static final int MSG_RESTORE_STATE_SNAPSHOT = 18;
    private static final int MSG_PROGRAM_STATUS_PROCESS_ENDED = 19;
    private static final int MSG_INPUT = 20;
    private static final int MSG_SYNC_OUTPUT_TIMEOUT = 21;
    private static final int MSG_PROMPT_CLICK = 22;
    private static final int MSG_INVALIDATE_IMAGE_PAYLOAD = 23;
    private static final int MSG_RESET_IMAGE_PAYLOADS = 24;
    private static final int MSG_ANIMATION_TICK = 25;
    private static final int MSG_SET_IMAGE_ANIMATION_ENABLED = 26;
    private static final int MSG_SELECTION_PRESS = 27;
    private static final int MSG_SELECTION_DRAG = 28;
    private static final int MSG_SELECTION_AUTOSCROLL_TICK = 29;
    private static final int MSG_SELECTION_RELEASE = 30;
    private static final int MSG_SELECTION_DEEP_PRESS = 31;
    private static final int MSG_SELECTION_CLEAR = 32;
    private static final int MSG_SELECTION_RESET_GESTURE = 33;
    private static final int MSG_SELECTION_SELECT_WORD = 34;
    private static final int MSG_SELECTION_SELECT_LINE = 35;
    private static final int MSG_SELECTION_SELECT_ALL = 36;
    private static final int MSG_SELECTION_SELECT_OUTPUT = 37;
    private static final int MSG_SELECTION_MOVE_ENDPOINT = 38;
    private static final int MSG_SELECTION_ADJUST = 39;
    private static final int MSG_SELECTION_COPY = 40;
    private static final int MSG_SELECTION_CLEAR_ON_TYPING = 41;
    private static final int MSG_SELECTION_MOVE_ENDPOINT_END = 42;
    /** Lower bound between Kitty animation ticks; avoids a busy loop on a zero-delay result. */
    private static final long MIN_ANIMATION_TICK_DELAY_MILLIS = 8;
    /** Upper bound so a wrong native delay cannot park the timer for long. */
    private static final long MAX_ANIMATION_TICK_DELAY_MILLIS = 1000;
    static final int SCROLL_ROUTE_VIEWPORT = GhosttyScrollEvent.ROUTE_VIEWPORT;
    static final int SCROLL_ROUTE_KEYS = GhosttyScrollEvent.ROUTE_KEYS;
    static final int SCROLL_ROUTE_MOUSE = GhosttyScrollEvent.ROUTE_MOUSE;
    private static final long SNAPSHOT_INTERVAL_MILLIS = 16; // ~60fps
    /** Safety timeout for DECSET 2026, same bound as Ghostty's sync_reset_ms. */
    private static final long SYNC_OUTPUT_TIMEOUT_MILLIS = 1000;
    private static final int MAX_APPEND_BYTES_PER_SLICE = 64 * 1024;
    private static final long MAX_APPEND_TIME_MILLIS = 8;
    private static final int PERF_LOG_INTERVAL_FRAMES = 120;
    private static final long SLOW_SNAPSHOT_BUILD_NANOS = 8_000_000L;
    private static final long PROGRESS_TIMEOUT_MILLIS = 15_000L;
    private static final long COMPRESSION_IDLE_MILLIS = 250L;
    private static final long COMPRESSION_STEP_MILLIS = 1L;
    private static final String TRACE_TAG = "TylTerminalTrace";
    private static final long VERIFY_INTERVAL_MILLIS = 100L;
    private static final long VERIFY_MISMATCH_LOG_INTERVAL_MILLIS = 250L;
    private static final long VERIFY_STATS_INTERVAL_MILLIS = 5_000L;
    private static final int VERIFY_MAX_LOGGED_ROWS = 10;
    private static final int VERIFY_MAX_LOGGED_DIRTY_ROWS = 20;
    private static final int VERIFY_MAX_TEXT_CHARS = 60;

    private final TerminalSession mSession;
    private final GhosttyTerminalContent mContent;
    private final ByteQueue mQueue;
    private final Handler mMainThreadHandler;
    private final Osc99Scanner mOsc99Scanner;

    private volatile Handler mWorkerHandler;
    private volatile boolean mShutdownRequested;
    private final AtomicBoolean mResourcesReleased = new AtomicBoolean(false);
    private final byte[] mReadBuffer = new byte[32 * 1024];
    private final byte[] mDrainBuffer = new byte[4096];

    private volatile long mSshShellHandle = 0L;

    private final AtomicReference<ScreenSnapshot> mPublishedSnapshot = new AtomicReference<>();
    private final AtomicReference<FrameDelta> mPublishedFrameDelta = new AtomicReference<>();
    private final ScreenSnapshot mSnapshotA = new ScreenSnapshot();
    private final ScreenSnapshot mSnapshotB = new ScreenSnapshot();
    private final ViewportLinkSnapshot mViewportLinksA = new ViewportLinkSnapshot();
    private final ViewportLinkSnapshot mViewportLinksB = new ViewportLinkSnapshot();
    private ScreenSnapshot mCurrentStaging = mSnapshotA;
    private ViewportLinkSnapshot mCurrentViewportLinkStaging = mViewportLinksA;

    private static final int[] EMPTY_INTS = new int[0];

    private int[] mPromptRowsScratch = new int[PromptMarksSnapshot.MAX_ROWS];
    private final int[] mEmptyPromptRows = EMPTY_INTS;
    private int[] mPromptRows = EMPTY_INTS;
    private int mPromptRowOffset;
    private int mPromptTranscriptRows;
    private int mPromptScreenRows;
    private long mPromptGeneration = -1L;
    private boolean mPromptRowsDirty = GhosttyNative.PROMPT_MARKS_APIS_AVAILABLE;
    private PromptMarksSnapshot mPromptMarksSnapshot = PromptMarksSnapshot.empty();
    private int[] mPromptMarksSnapshotRows = mEmptyPromptRows;
    private int mPromptMarksSnapshotOffset;
    private int mPromptMarksSnapshotTranscriptRows;
    private int mPromptMarksSnapshotScreenRows;
    private long mPromptMarksSnapshotGeneration = -1L;

    private final FramePublicationGate mFramePublicationGate = new FramePublicationGate();
    private final AtomicBoolean mAppendMessageQueued = new AtomicBoolean(false);
    private final AtomicInteger mPendingFrameReasonFlags = new AtomicInteger(0);

    private int mPendingColumns;
    private int mPendingRows;
    private int mPendingCellWidthPixels;
    private int mPendingCellHeightPixels;
    private int mCurrentCellWidthPixels;
    private int mCurrentCellHeightPixels;
    private int mCurrentTopRow;
    private long mLastSnapshotTime;
    private volatile long mPublishedFrameCount;
    private final Object mContentRevisionLock = new Object();
    private long mContentRevision;
    private long mSnapshotBuildTotalNanos;

    /** Background colour of the most recently published frame, for host chrome. */
    private volatile int mLastPublishedBackgroundColor = TerminalColors.COLOR_SCHEME.mDefaultColors[TextStyle.COLOR_INDEX_BACKGROUND];
    private long mCoalescedBuildRequestCount;
    private long mCoalescedUiWakeupCount;
    private long mCompressionActivity;
    private boolean mCompressionSupported = true;
    private boolean mCompressionInProgress;
    private long mCompressionStartNanos;
    /** Worker-thread state of the Kitty animation timer. */
    private boolean mImageAnimationEnabled = true;
    private boolean mAnimationTickScheduled;

    /** Bumped whenever a resize/reset/restore/screen change invalidates touch geometry. */
    private final java.util.concurrent.atomic.AtomicLong mSelectionGeneration =
        new java.util.concurrent.atomic.AtomicLong();
    private final java.util.Set<CompletableFuture<String>> mPendingSelectionCopies =
        java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<>());

    // Tracing-only delta verification, see verifyPublishedFrame(). Worker thread only.
    private RenderFrameCache mVerifyShadow;
    private ScreenSnapshot mVerifyFull;
    private long mVerifyLastMillis;
    private long mVerifyMismatchLogMillis;
    private long mVerifyStatsMillis;
    private long mVerifyChecks;
    private long mVerifyMismatches;
    private long mVerifyResets;

    GhosttySessionWorker(
        TerminalSession session,
        GhosttyTerminalContent content,
        ByteQueue queue,
        Handler mainThreadHandler,
        int cellWidthPixels,
        int cellHeightPixels
    ) {
        super("GhosttyWorker-" + session.mHandle);
        mSession = session;
        mContent = content;
        mQueue = queue;
        mMainThreadHandler = mainThreadHandler;
        mOsc99Scanner = new Osc99Scanner(
            notification -> mMainThreadHandler.post(
                () -> mSession.onTerminalProtocolNotification(notification)),
            reply -> {
                byte[] bytes = reply.getBytes(StandardCharsets.UTF_8);
                mSession.writeOutputFromWorker(bytes, 0, bytes.length);
            });
        mPendingColumns = content.getColumns();
        mPendingRows = content.getRows();
        mPendingCellWidthPixels = cellWidthPixels;
        mPendingCellHeightPixels = cellHeightPixels;
        mCurrentCellWidthPixels = cellWidthPixels;
        mCurrentCellHeightPixels = cellHeightPixels;
        mPromptTranscriptRows = session.mLastKnownGhosttyTranscriptRows;
        // Active rows include history; the scrollbar needs the live screen height.
        mPromptScreenRows = content.getRows();
        // Do not walk the whole page list just to discover that a plain shell has never
        // emitted OSC 133. The native generation stays zero until the first prompt mark.
        long promptGeneration = content.getPromptRowsGeneration();
        mPromptGeneration = promptGeneration;
        mPromptRowsDirty = promptGeneration > 0L;
    }

    void setSshShell(long sshShellHandle) {
        mSshShellHandle = sshShellHandle;
        if (sshShellHandle == 0L || mWorkerHandler == null) {
            return;
        }

        GhosttyNative.nativeSshSetOutputCallback(sshShellHandle, this);
        finishIfSshStopped(sshShellHandle);
    }

    private void registerSshOutputCallback() {
        long sshShellHandle = mSshShellHandle;
        if (sshShellHandle == 0L) {
            return;
        }

        GhosttyNative.nativeSshSetOutputCallback(sshShellHandle, this);
        finishIfSshStopped(sshShellHandle);
    }

    private void finishIfSshStopped(long sshShellHandle) {
        if (GhosttyNative.nativeSshIsRunning(sshShellHandle)) {
            return;
        }

        postShellEnd(readShellEnd(sshShellHandle));
    }

    /**
     * Reads how the remote shell ended. Must run while the native shell handle is live, because the native side
     * frees it when the JVM closes the shell. Native state is the only source. Terminal text is never parsed.
     */
    static ShellEnd readShellEnd(long sshShellHandle) {
        return ShellEnd.fromNative(
            GhosttyNative.nativeSshShellExitState(sshShellHandle),
            GhosttyNative.nativeSshShellExitCode(sshShellHandle),
            GhosttyNative.nativeSshShellExitSignal(sshShellHandle));
    }

    /**
     * The remote end native state already holds, or null while the shell is running or no shell is attached.
     * Used when the local side detaches, so the detach cannot mask an exit that has already happened. Native
     * records the state before it posts the close callback, so this sees every end the callback will deliver.
     */
    @Nullable
    ShellEnd peekRemoteEnd() {
        long sshShellHandle = mSshShellHandle;
        if (sshShellHandle == 0L) {
            return null;
        }
        ShellEnd end = ShellEnd.fromNativeIfEnded(
            GhosttyNative.nativeSshShellExitState(sshShellHandle),
            GhosttyNative.nativeSshShellExitCode(sshShellHandle),
            GhosttyNative.nativeSshShellExitSignal(sshShellHandle));
        return end != null && end.isRemoteExit() ? end : null;
    }

    /** Delivers a shell end to the session on the main thread. The session admits only the first end. */
    private void postShellEnd(ShellEnd end) {
        mMainThreadHandler.post(() -> mSession.onRemoteShellEnded(end));
    }

    @Override
    public void run() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_DEFAULT + 2);
        try {
            // A worker shutdown before its thread got scheduled has already released its
            // resources; never recreate a Handler or touch native content in that case.
            if (mShutdownRequested || mResourcesReleased.get()) {
                return;
            }
            synchronized (this) {
                if (mShutdownRequested || mResourcesReleased.get()) {
                    return;
                }
                Looper.prepare();
                mWorkerHandler = new WorkerHandler(Looper.myLooper());
                try {
                    if (mShutdownRequested) {
                        mWorkerHandler.sendMessageAtFrontOfQueue(
                            mWorkerHandler.obtainMessage(MSG_SHUTDOWN));
                    } else {
                        mCompressionActivity = mContent.getCompressionActivity();
                        initializeWorkerStartup(
                            mSshShellHandle != 0L,
                            () -> mWorkerHandler.sendEmptyMessage(MSG_REQUEST_FULL_SNAPSHOT_REFRESH),
                            this::registerSshOutputCallback
                        );
                    }
                } finally {
                    notifyAll();
                }
            }
            Looper.loop();
        } finally {
            releaseWorkerResources();
            GhosttyLog.info("Ghostty worker thread exiting: " + getName());
        }
    }

    static void initializeWorkerStartup(
        boolean hasSshSession,
        Runnable requestInitialSnapshot,
        Runnable registerSshOutputCallback
    ) {
        if (hasSshSession) {
            // Registration synchronously delivers output buffered during SSH setup. Queue that
            // append before the initial full snapshot so the first visible frame contains it.
            registerSshOutputCallback.run();
        }
        // Publish an initial frame even when the PTY is idle. Registration comes first for SSH;
        // otherwise a blank frame can win the attach race until the next resize forces a rebuild.
        requestInitialSnapshot.run();
    }

    @Nullable
    private Handler getWorkerHandler() {
        Handler handler = mWorkerHandler;
        if (handler != null && !mShutdownRequested) {
            return handler;
        }
        if (mShutdownRequested) {
            return null;
        }
        synchronized (this) {
            while (mWorkerHandler == null) {
                if (mShutdownRequested || mResourcesReleased.get()
                        || getState() == State.TERMINATED) {
                    return null;
                }
                try {
                    wait();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return mShutdownRequested ? null : mWorkerHandler;
        }
    }

    void onOutputAvailable() {
        if (!mAppendMessageQueued.compareAndSet(false, true)) {
            return;
        }
        Handler handler = getWorkerHandler();
        if (handler != null) {
            handler.sendEmptyMessage(MSG_APPEND);
        }
    }

    void resize(int columns, int rows, int cellWidthPixels, int cellHeightPixels) {
        synchronized (this) {
            mPendingColumns = columns;
            mPendingRows = rows;
            mPendingCellWidthPixels = cellWidthPixels;
            mPendingCellHeightPixels = cellHeightPixels;
        }
        // Bump on the caller thread before the worker handles the resize, so
        // selection events sent after updateSize() keep the new generation
        // while events queued before it are rejected.
        mSelectionGeneration.incrementAndGet();

        Handler handler = getWorkerHandler();
        if (handler == null) {
            return;
        }
        if (handler.hasMessages(MSG_RESIZE)) {
            handler.removeMessages(MSG_RESIZE);
        }
        handler.sendEmptyMessage(MSG_RESIZE);
    }

    void reset() {
        Handler handler = getWorkerHandler();
        if (handler != null) {
            handler.sendEmptyMessage(MSG_RESET);
        }
    }

    void sendInput(TerminalInputItem[] items) {
        Handler handler = getWorkerHandler();
        if (handler != null) {
            handler.obtainMessage(MSG_INPUT, items).sendToTarget();
        }
    }

    CompletableFuture<byte[]> encodeInputSequence(TerminalInputItem[] items) {
        CompletableFuture<byte[]> future = new CompletableFuture<>();
        Handler handler = getWorkerHandler();
        boolean queued = handler != null && handler.post(() -> {
            boolean appendedOutput = appendQueuedOutputBeforeInput();
            try {
                byte[] bytes = encodeInput(items, mContent.isCursorKeysApplicationMode(),
                    mContent.isKeypadApplicationMode(), mContent.getKittyKeyboardFlags(),
                    mContent.isKittyKeyboardExplicit());
                future.complete(bytes == null ? new byte[0] : bytes);
            } catch (RuntimeException error) {
                future.completeExceptionally(error);
            } finally {
                publishPredrainedOutput(appendedOutput);
            }
        });
        if (!queued) {
            future.completeExceptionally(new IllegalStateException("Terminal worker is stopped"));
        }
        return future;
    }

    void sendMouseEvent(GhosttyMouseEvent event) {
        Handler handler = getWorkerHandler();
        if (handler != null) {
            handler.obtainMessage(MSG_MOUSE_EVENT, event).sendToTarget();
        }
    }

    void sendPromptClick(int column, int externalRow) {
        Handler handler = getWorkerHandler();
        if (handler != null) {
            handler.obtainMessage(MSG_PROMPT_CLICK, column, externalRow).sendToTarget();
        }
    }

    // --- Selection requests (worker-thread state machine) ---

    void selectionPress(int column, int externalRow, double xpos, double ypos,
                        boolean hasTime, long timeNanos, double maxDistance, long repeatInterval,
                        int behavior0, int behavior1, int behavior2) {
        Handler handler = getWorkerHandler();
        if (handler == null) {
            return;
        }
        handler.obtainMessage(MSG_SELECTION_PRESS, new SelectionPressRequest(
            mSelectionGeneration.get(), column, externalRow, xpos, ypos, hasTime, timeNanos,
            maxDistance, repeatInterval, behavior0, behavior1, behavior2)).sendToTarget();
    }

    void selectionDrag(int column, int externalRow, double xpos, double ypos, boolean rectangle,
                       int columns, int cellWidth, int paddingLeft, int screenHeight) {
        Handler handler = getWorkerHandler();
        if (handler == null) {
            return;
        }
        handler.removeMessages(MSG_SELECTION_DRAG);
        handler.obtainMessage(MSG_SELECTION_DRAG, new SelectionDragRequest(
            mSelectionGeneration.get(), column, externalRow, xpos, ypos, rectangle,
            columns, cellWidth, paddingLeft, screenHeight)).sendToTarget();
    }

    void selectionAutoscrollTick(int viewportX, int viewportY, double xpos, double ypos,
                                 boolean rectangle, int columns, int cellWidth,
                                 int paddingLeft, int screenHeight) {
        Handler handler = getWorkerHandler();
        if (handler == null) {
            return;
        }
        handler.removeMessages(MSG_SELECTION_AUTOSCROLL_TICK);
        handler.obtainMessage(MSG_SELECTION_AUTOSCROLL_TICK, new SelectionAutoscrollRequest(
            mSelectionGeneration.get(), viewportX, viewportY, xpos, ypos, rectangle,
            columns, cellWidth, paddingLeft, screenHeight)).sendToTarget();
    }

    void selectionRelease(boolean hasPin, int column, int externalRow) {
        Handler handler = getWorkerHandler();
        if (handler == null) {
            return;
        }
        handler.obtainMessage(MSG_SELECTION_RELEASE, new SelectionReleaseRequest(
            mSelectionGeneration.get(), hasPin, column, externalRow)).sendToTarget();
    }

    void selectionDeepPress() {
        Handler handler = getWorkerHandler();
        if (handler != null) {
            handler.obtainMessage(MSG_SELECTION_DEEP_PRESS, Long.valueOf(mSelectionGeneration.get())).sendToTarget();
        }
    }

    void selectionClear() {
        Handler handler = getWorkerHandler();
        if (handler != null) {
            handler.obtainMessage(MSG_SELECTION_CLEAR).sendToTarget();
        }
    }

    void selectionResetGesture() {
        Handler handler = getWorkerHandler();
        if (handler != null) {
            handler.obtainMessage(MSG_SELECTION_RESET_GESTURE).sendToTarget();
        }
    }

    void selectionSelectWord(int column, int externalRow) {
        Handler handler = getWorkerHandler();
        if (handler != null) {
            handler.obtainMessage(MSG_SELECTION_SELECT_WORD, new SelectionPointRequest(
            mSelectionGeneration.get(), column, externalRow)).sendToTarget();
        }
    }

    void selectionSelectLine(int column, int externalRow) {
        Handler handler = getWorkerHandler();
        if (handler != null) {
            handler.obtainMessage(MSG_SELECTION_SELECT_LINE, new SelectionPointRequest(
            mSelectionGeneration.get(), column, externalRow)).sendToTarget();
        }
    }

    void selectionSelectAll() {
        Handler handler = getWorkerHandler();
        if (handler != null) {
            handler.obtainMessage(MSG_SELECTION_SELECT_ALL, Long.valueOf(mSelectionGeneration.get())).sendToTarget();
        }
    }

    void selectionSelectOutput(int column, int externalRow) {
        Handler handler = getWorkerHandler();
        if (handler != null) {
            handler.obtainMessage(MSG_SELECTION_SELECT_OUTPUT, new SelectionPointRequest(
            mSelectionGeneration.get(), column, externalRow)).sendToTarget();
        }
    }

    void selectionMoveEndpoint(int which, int column, int externalRow, int edge) {
        Handler handler = getWorkerHandler();
        if (handler == null) {
            return;
        }
        final int what = which == GhosttyNative.SELECTION_ENDPOINT_END
            ? MSG_SELECTION_MOVE_ENDPOINT_END : MSG_SELECTION_MOVE_ENDPOINT;
        handler.removeMessages(what);
        handler.obtainMessage(what, new SelectionEndpointRequest(
            mSelectionGeneration.get(), which, column, externalRow, edge)).sendToTarget();
    }

    void selectionAdjust(int adjustment) {
        Handler handler = getWorkerHandler();
        if (handler != null) {
            handler.obtainMessage(MSG_SELECTION_ADJUST, adjustment, 0, Long.valueOf(mSelectionGeneration.get())).sendToTarget();
        }
    }

    CompletableFuture<String> requestSelectionText(int flags) {
        CompletableFuture<String> future = new CompletableFuture<>();
        Handler handler = getWorkerHandler();
        if (handler == null) {
            future.completeExceptionally(new IllegalStateException("Terminal worker is stopped"));
            return future;
        }
        mPendingSelectionCopies.add(future);
        future.whenComplete((result, error) -> mPendingSelectionCopies.remove(future));
        handler.obtainMessage(MSG_SELECTION_COPY, flags, 0, future).sendToTarget();
        return future;
    }

    void clearSelectionOnTyping() {
        Handler handler = getWorkerHandler();
        if (handler != null) {
            handler.obtainMessage(MSG_SELECTION_CLEAR_ON_TYPING).sendToTarget();
        }
    }

    /** Called from the UI thread when geometry changed synchronously in native content. */
    CompletableFuture<Integer> scrollToPrompt(int delta) {
        CompletableFuture<Integer> future = new CompletableFuture<>();
        Handler handler = getWorkerHandler();
        boolean queued = handler != null && handler.post(() -> {
            try {
                future.complete(handleScrollToPrompt(delta));
            } catch (RuntimeException error) {
                future.completeExceptionally(error);
            }
        });
        if (!queued) {
            future.completeExceptionally(new IllegalStateException("Terminal worker is stopped"));
        }
        return future;
    }

    /**
     * Routes a scroll through the live terminal state and reports which route it chose. The
     * session does not take the worker's absolute top row here: the view still owns output
     * compensation, so the result tells it only whether the scroll became mouse input, alternate
     * buffer keys, or a transcript movement.
     */
    CompletableFuture<Integer> sendScrollEventAwaitingRoute(GhosttyScrollEvent event) {
        CompletableFuture<Integer> future = new CompletableFuture<>();
        Handler handler = getWorkerHandler();
        boolean queued = handler != null && handler.post(() -> {
            try {
                future.complete(handleScrollEvent(event));
            } catch (RuntimeException error) {
                future.completeExceptionally(error);
            }
        });
        if (!queued) {
            future.completeExceptionally(new IllegalStateException("Terminal worker is stopped"));
        }
        return future;
    }

    void sendTerminalFocus(boolean focused) {
        Handler handler = getWorkerHandler();
        if (handler != null) {
            handler.obtainMessage(MSG_FOCUS_EVENT, focused ? 1 : 0, 0).sendToTarget();
        }
    }

    void setCursorBlinkingEnabled(boolean enabled) {
        Handler handler = getWorkerHandler();
        if (handler == null) {
            return;
        }
        handler.removeMessages(MSG_SET_CURSOR_BLINKING_ENABLED);
        handler.obtainMessage(MSG_SET_CURSOR_BLINKING_ENABLED, enabled ? 1 : 0, 0).sendToTarget();
    }

    void setCursorBlinkState(boolean visible) {
        Handler handler = getWorkerHandler();
        if (handler == null) {
            return;
        }
        handler.removeMessages(MSG_SET_CURSOR_BLINK_STATE);
        handler.obtainMessage(MSG_SET_CURSOR_BLINK_STATE, visible ? 1 : 0, 0).sendToTarget();
    }

    void shutdown() {
        mSshShellHandle = 0L;
        Handler workerHandler;
        boolean neverStarted;
        synchronized (this) {
            mShutdownRequested = true;
            workerHandler = mWorkerHandler;
            neverStarted = getState() == State.NEW;
            if (workerHandler != null) {
                workerHandler.sendMessageAtFrontOfQueue(
                    workerHandler.obtainMessage(MSG_SHUTDOWN));
            }
            notifyAll();
        }
        if (neverStarted) {
            releaseWorkerResources();
            return;
        }
        if (Thread.currentThread() == this) {
            return;
        }

        try {
            join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        // The worker run() releases on exit; this also covers a thread that failed before
        // reaching its finally block or had already terminated.
        releaseWorkerResources();
    }

    /**
     * Releases every worker-owned snapshot, buffer and queued message exactly once. Called
     * after the worker loop exits (or when shutdown is requested before the thread started),
     * so a closed terminal session does not retain its staging buffers, payloads or messages.
     */
    private void releaseWorkerResources() {
        mShutdownRequested = true;
        if (!mResourcesReleased.compareAndSet(false, true)) {
            return;
        }
        mPublishedSnapshot.set(null);
        mPublishedFrameDelta.set(null);
        mSnapshotA.release();
        mSnapshotB.release();
        mViewportLinksA.release();
        mViewportLinksB.release();
        if (mVerifyShadow != null) {
            mVerifyShadow.dispose();
            mVerifyShadow = null;
        }
        if (mVerifyFull != null) {
            mVerifyFull.release();
            mVerifyFull = null;
        }
        mPromptRowsScratch = EMPTY_INTS;
        mPromptRows = EMPTY_INTS;
        mPromptMarksSnapshotRows = EMPTY_INTS;
        mPromptMarksSnapshot = PromptMarksSnapshot.empty();
        mVerifyLastMillis = 0L;
        mVerifyMismatchLogMillis = 0L;
        mVerifyStatsMillis = 0L;
        Handler handler;
        synchronized (this) {
            handler = mWorkerHandler;
            mWorkerHandler = null;
            notifyAll();
        }
        if (handler != null) {
            handler.removeCallbacksAndMessages(null);
        }
        if (!mPendingSelectionCopies.isEmpty()) {
            IllegalStateException stopped = new IllegalStateException("Terminal worker is stopped");
            for (CompletableFuture<String> future : mPendingSelectionCopies.toArray(new CompletableFuture[0])) {
                future.completeExceptionally(stopped);
            }
            mPendingSelectionCopies.clear();
        }
    }

    void appendDirect(byte[] data) {
        Handler handler = getWorkerHandler();
        if (handler != null) {
            handler.obtainMessage(MSG_APPEND_DIRECT, data).sendToTarget();
        }
    }

    public void onNativeSshOutput(byte[] data) {
        if (data == null || data.length == 0 || mSshShellHandle == 0L) {
            return;
        }
        Handler handler = getWorkerHandler();
        if (handler != null) {
            handler.obtainMessage(MSG_APPEND_DIRECT, data).sendToTarget();
        }
    }

    public void onNativeSshClosed() {
        long sshShellHandle = mSshShellHandle;
        if (sshShellHandle != 0L) {
            postShellEnd(readShellEnd(sshShellHandle));
        }
    }

    void requestFullSnapshotRefresh() {
        Handler handler = getWorkerHandler();
        if (handler == null) {
            return;
        }
        if (handler.hasMessages(MSG_REQUEST_FULL_SNAPSHOT_REFRESH)) {
            return;
        }
        handler.sendEmptyMessage(MSG_REQUEST_FULL_SNAPSHOT_REFRESH);
    }

    /** Re-send one image generation that the Java payload store can no longer provide. */
    void invalidateImagePayload(int imageId, long generation) {
        Handler handler = getWorkerHandler();
        if (handler != null) {
            handler.obtainMessage(MSG_INVALIDATE_IMAGE_PAYLOAD, imageId, 0, generation)
                .sendToTarget();
        }
    }

    /** Drop every sent-image record and publish a frame that carries all visible payloads. */
    void resetImagePayloads() {
        Handler handler = getWorkerHandler();
        if (handler != null) {
            handler.sendEmptyMessage(MSG_RESET_IMAGE_PAYLOADS);
        }
    }

    /** Enable or pause the Kitty animation timer; paused terminals do no animation work. */
    void setImageAnimationEnabled(boolean enabled) {
        Handler handler = getWorkerHandler();
        if (handler == null) {
            return;
        }
        handler.removeMessages(MSG_SET_IMAGE_ANIMATION_ENABLED);
        handler.obtainMessage(MSG_SET_IMAGE_ANIMATION_ENABLED, enabled ? 1 : 0, 0).sendToTarget();
    }

    /**
     * Lock held by the UI thread across a synchronous content mutation. Snapshot builds take it
     * when they capture the revision before reading content and again when they publish. A build
     * that read the old content therefore cannot publish after the UI replaced it, and a build that
     * starts after the mutation reads the new content.
     */
    Object getContentRevisionLock() {
        return mContentRevisionLock;
    }

    /** Must be called while holding {@link #getContentRevisionLock()}. */
    void advanceContentRevisionLocked() {
        mContentRevision++;
    }

    /** Must be called while holding {@link #getContentRevisionLock()}. */
    long getPublishedFrameSequenceLocked() {
        return mPublishedFrameCount;
    }

    CompletableFuture<byte[]> captureStateSnapshot() {
        CompletableFuture<byte[]> future = new CompletableFuture<>();
        Handler handler = getWorkerHandler();
        if (handler == null) {
            future.completeExceptionally(new IllegalStateException("Terminal worker is stopped"));
            return future;
        }
        handler.obtainMessage(MSG_CAPTURE_STATE_SNAPSHOT, future).sendToTarget();
        return future;
    }

    CompletableFuture<Void> restoreStateSnapshot(byte[] snapshot) {
        CompletableFuture<Void> future = new CompletableFuture<>();
        if (snapshot == null || snapshot.length == 0) {
            future.completeExceptionally(new IllegalArgumentException("snapshot must not be empty"));
            return future;
        }
        Handler handler = getWorkerHandler();
        if (handler == null) {
            future.completeExceptionally(new IllegalStateException("Terminal worker is stopped"));
            return future;
        }
        handler.obtainMessage(
            MSG_RESTORE_STATE_SNAPSHOT,
            new StateSnapshotRestore(snapshot.clone(), future)
        ).sendToTarget();
        return future;
    }

    void applyColorScheme(int[] colors) {
        if (colors == null) {
            return;
        }

        Handler handler = getWorkerHandler();
        if (handler == null) {
            return;
        }
        if (handler.hasMessages(MSG_APPLY_COLOR_SCHEME)) {
            handler.removeMessages(MSG_APPLY_COLOR_SCHEME);
        }
        handler.obtainMessage(MSG_APPLY_COLOR_SCHEME, colors.clone()).sendToTarget();
    }

    FrameDelta getPublishedFrameDelta() {
        // The published transport snapshot aliases a mutable staging buffer. While a UI update
        // is pending the worker cannot start another build, so that buffer is stable and safe to
        // copy. Outside that window the buffer is recyclable and must not be handed out.
        if (!mFramePublicationGate.isUIUpdatePending()) {
            return null;
        }
        return mPublishedFrameDelta.get();
    }

    /**
     * Re-delivers the current publication to the main thread without rebuilding a snapshot.
     *
     * <p>Lets a host that wants a frame outside the publication window read the transport
     * snapshot safely: the read then happens inside the replay's own window.
     */
    void requestFrameReplay() {
        // A pending notification already delivers the newest publication to every reader.
        if (!mFramePublicationGate.tryScheduleUIUpdate()) {
            return;
        }
        mMainThreadHandler.post(() -> {
            try {
                mSession.notifyFrameAvailable();
            } finally {
                // A build skipped while this replay was pending must be rescheduled, or an idle
                // session stays on the stale frame until its next output.
                if (mFramePublicationGate.completeUIUpdate()) {
                    Handler handler = getWorkerHandler();
                    if (handler != null) {
                        handler.post(() -> scheduleSnapshotBuild());
                    }
                }
            }
        });
    }

    /**
     * Background colour of the most recently published frame.
     *
     * <p>Worker-published display metadata, safe to read from any thread at any time. Reading
     * the transport snapshot instead would be a cold read of a buffer that is only valid inside
     * the publication window.
     */
    int getLastPublishedBackgroundColor() {
        return mLastPublishedBackgroundColor;
    }

    private void handleAppend() {
        boolean changed = false;
        int bytesProcessed = 0;
        long deadline = SystemClock.uptimeMillis() + MAX_APPEND_TIME_MILLIS;

        while (bytesProcessed < MAX_APPEND_BYTES_PER_SLICE && SystemClock.uptimeMillis() < deadline) {
            int read = mQueue.read(mReadBuffer, false);
            if (read <= 0) {
                break;
            }

            appendToNative(mReadBuffer, 0, read);
            bytesProcessed += read;
            changed = true;
        }

        int queuedBytes = mQueue.available();
        mAppendMessageQueued.set(false);
        if (queuedBytes > 0) {
            onOutputAvailable();
        }

        if (!changed) {
            return;
        }

        addPendingFrameReason(FrameDelta.REASON_APPEND);
        mFramePublicationGate.markSnapshotDirty();
        scheduleSnapshotBuild();
    }

    private void appendToNative(byte[] buffer, int offset, int length) {
        mOsc99Scanner.feed(buffer, offset, length);
        int previousTranscriptRows = mSession.mLastKnownGhosttyTranscriptRows;
        long previousSelectionRevision = mContent.selectionRevision();
        int appendResult = mContent.append(buffer, offset, length);
        if (mContent.selectionRevision() != previousSelectionRevision) {
            addPendingFrameReason(FrameDelta.REASON_SELECTION);
        }
        updateCachedState();
        if (mSession.mLastKnownGhosttyTranscriptRows > previousTranscriptRows) {
            int addedRows = mSession.mLastKnownGhosttyTranscriptRows - previousTranscriptRows;
            mSession.mScrollCounter.addAndGet(addedRows);
            mPromptRowOffset -= addedRows;
            mPromptTranscriptRows = mSession.mLastKnownGhosttyTranscriptRows;
            if (mCurrentTopRow < 0) {
                // Keep the viewport over the same history rows while output streams.
                mCurrentTopRow = Math.max(-mSession.mLastKnownGhosttyTranscriptRows, mCurrentTopRow - addedRows);
            }
        }

        processAppendResult(appendResult);
    }

    private void updateCachedState() {
        int previousModeBits = mSession.mGhosttyModeBits;
        boolean previousCursorVisible = mSession.mGhosttyCursorVisible;
        mSession.mLastKnownGhosttyTranscriptRows = mContent.getActiveTranscriptRows();
        mSession.mLastKnownActiveRows = mContent.getActiveRows();
        int modeBits = mContent.getModeBits();
        mSession.mGhosttyModeBits = modeBits;
        mSession.mGhosttyKittyKeyboardFlags = mContent.getKittyKeyboardFlags();
        mSession.mGhosttyKittyKeyboardExplicit = mContent.isKittyKeyboardExplicit();
        mSession.mGhosttyAlternateBufferActive = mContent.isAlternateBufferActive();
        mSession.mGhosttyReverseVideo = mContent.isReverseVideo();
        final boolean cursorVisible = mContent.isCursorEnabled();
        mSession.mGhosttyCursorVisible = cursorVisible;
        mSession.mGhosttyCursorRow = mContent.getCursorRow();
        mSession.mGhosttyCursorCol = mContent.getCursorCol();
        mSession.mGhosttyCursorStyle = mContent.getCursorStyle();
        mSession.mGhosttyCursorOverrideColor = mContent.getCursorOverrideColor();
        mSession.mGhosttyPromptStartRow = mContent.getPromptStartRow();
        mSession.mGhosttyLastCommandExitCode = mContent.getLastCommandExitCode();
        long previousCommandGeneration = mSession.mGhosttyLastCommandGeneration;
        long commandGeneration = mContent.getLastCommandGeneration();
        if (commandGeneration < previousCommandGeneration) {
            mSession.mGhosttyCommandDispatchEpoch++;
        }
        mSession.mGhosttyLastCommandGeneration = commandGeneration;
        mSession.mGhosttyLastCommandHadStart = mContent.getLastCommandHadStart();
        long previousStartGeneration = mSession.mGhosttyCommandStartGeneration;
        long startGeneration = mContent.getCommandStartGeneration();
        if (startGeneration < previousStartGeneration) {
            mSession.mGhosttyCommandDispatchEpoch++;
        }
        mSession.mGhosttyCommandStartGeneration = startGeneration;
        mSession.mGhosttyCommandStartTimeMillis = mContent.getCommandStartTimeMillis();
        boolean alternate = (modeBits & GhosttyNative.MODE_ALTERNATE_BUFFER) != 0;
        boolean previousAlternate = (previousModeBits & GhosttyNative.MODE_ALTERNATE_BUFFER) != 0;
        if (alternate != previousAlternate) {
            // The marks list belongs to the primary screen. Refill on either edge:
            // entering yields an empty list, leaving restores the primary prompts.
            mPromptRowsDirty = true;
            mSelectionGeneration.incrementAndGet();
            // Kitty image ids are screen-local and native resends active-screen payloads.
            mSession.invalidateGhosttyImageState();
        }
        final int changedModeBits = modeBits ^ previousModeBits;
        if (alternate != previousAlternate
                || (changedModeBits & GhosttyNative.MODE_MOUSE_TRACKING) != 0
                || cursorVisible != previousCursorVisible) {
            // The chrome hides a running command's spinner while a terminal app owns the
            // screen through alternate buffer, mouse capture or a hidden cursor.
            mMainThreadHandler.post(mSession::dispatchCommandStatusDisplayChanged);
        }
        boolean synchronizedOutputSet =
            (modeBits & GhosttyNative.MODE_SYNCHRONIZED_OUTPUT) != 0
                && mContent.takeSynchronizedOutputSet();
        updateSynchronizedOutputHold(previousModeBits, modeBits, synchronizedOutputSet);
    }

    private void handleResize() {
        int columns;
        int rows;
        int cellWidthPixels;
        int cellHeightPixels;
        // Read the pending grid and apply it in one critical section. The UI thread also sets the
        // pending grid here before it resizes the native content synchronously; without this, a
        // resize that read an older pending size could run after the newer native resize and move
        // the terminal back a grid.
        synchronized (this) {
            columns = mPendingColumns;
            rows = mPendingRows;
            cellWidthPixels = mPendingCellWidthPixels;
            cellHeightPixels = mPendingCellHeightPixels;

            boolean sizeUnchanged = columns == mContent.getColumns()
                && rows == mContent.getRows()
                && cellWidthPixels == mCurrentCellWidthPixels
                && cellHeightPixels == mCurrentCellHeightPixels;
            if (sizeUnchanged) {
                return;
            }

            addPendingFrameReason(FrameDelta.REASON_RESIZE);
            long previousSelectionRevision = mContent.selectionRevision();
            mContent.resize(columns, rows, cellWidthPixels, cellHeightPixels);
            if (mContent.selectionRevision() != previousSelectionRevision) {
                addPendingFrameReason(FrameDelta.REASON_SELECTION);
            }
            mCurrentTopRow = mContent.getViewportTopRow();
            mCurrentCellWidthPixels = cellWidthPixels;
            mCurrentCellHeightPixels = cellHeightPixels;
        }

        mContent.requestFullSnapshotRefresh();
        updateCachedState();
        mPromptRowsDirty = true;
        mFramePublicationGate.markSnapshotDirty();
        scheduleSnapshotBuild();
    }

    private void handleReset() {
        addPendingFrameReason(FrameDelta.REASON_RESET);
        long previousSelectionRevision = mContent.selectionRevision();
        mOsc99Scanner.reset();
        mContent.reset();
        if (mContent.selectionRevision() != previousSelectionRevision) {
            addPendingFrameReason(FrameDelta.REASON_SELECTION);
        }
        mSelectionGeneration.incrementAndGet();
        mCurrentTopRow = 0;
        mSession.invalidateGhosttyImageState();
        cancelAnimationTick();
        mContent.applyColorScheme(TerminalColors.COLOR_SCHEME.mDefaultColors);
        mContent.requestFullSnapshotRefresh();
        updateCachedState();
        long resetEpoch = mSession.mGhosttyCommandDispatchEpoch;
        long resetStartGeneration = mSession.mGhosttyCommandStartGeneration;
        mMainThreadHandler.post(() -> mSession.dispatchCommandReset(
            resetEpoch, resetStartGeneration));
        invalidatePromptMarks(false);
        handleProgressUpdate();
        handleProgramStatusUpdate();
        mFramePublicationGate.markSnapshotDirty();
        buildAndPublishSnapshot();
        mMainThreadHandler.post(mSession::onColorsChanged);
    }

    private void handleApplyColorScheme(int[] colors) {
        addPendingFrameReason(FrameDelta.REASON_COLOR_SCHEME);
        mContent.applyColorScheme(colors);
        // Re-reading the scheme resets the OSC 12 cursor override on the native side, so refresh
        // the cached render state before the UI can read it.
        updateCachedState();
        mContent.requestFullSnapshotRefresh();
        mFramePublicationGate.markSnapshotDirty();
        buildAndPublishSnapshot();
        mMainThreadHandler.post(mSession::onColorsChanged);
    }

    private void handleViewportScroll(int requestedTopRow) {
        boolean selectionChanged = false;
        if (requestedTopRow != mCurrentTopRow) {
            long before = mContent.selectionRevision();
            mContent.selectionResetGesture();
            selectionChanged = mContent.selectionRevision() != before;
        }
        int updatedTopRow = mContent.setViewportTopRow(requestedTopRow);
        if (updatedTopRow == mCurrentTopRow) {
            if (selectionChanged) {
                publishSelectionUpdate(true, false, false);
            }
            return;
        }

        mCurrentTopRow = updatedTopRow;
        addPendingFrameReason(FrameDelta.REASON_VIEWPORT_SCROLL);
        if (selectionChanged) {
            addPendingFrameReason(FrameDelta.REASON_SELECTION);
        }
        mFramePublicationGate.markSnapshotDirty();
        if ((mPendingFrameReasonFlags.get()
                & ~(FrameDelta.REASON_VIEWPORT_SCROLL | FrameDelta.REASON_SELECTION)) == 0) {
            buildAndPublishSnapshot();
        } else {
            scheduleSnapshotBuild();
        }
    }

    private int handleScrollEvent(GhosttyScrollEvent event) {
        boolean appendedOutput = appendQueuedOutputBeforeInput();
        int modeBits = mContent.getModeBits();
        int route = resolveScrollRoute(modeBits, mContent.isAlternateBufferActive());
        if (route == SCROLL_ROUTE_MOUSE) {
            repeatMouseScroll(event);
        } else if (route == SCROLL_ROUTE_KEYS) {
            sendAlternateBufferScrollKeys(event.rowsDown, modeBits);
        } else {
            handleViewportScroll(mCurrentTopRow + event.rowsDown);
        }
        publishPredrainedOutput(appendedOutput);
        return route;
    }

    /** Parses PTY bytes that happened-before this input before consulting native input modes. */
    private boolean appendQueuedOutputBeforeInput() {
        int queuedBeforeInput = mQueue.available();
        int processedBytes = 0;
        while (processedBytes < queuedBeforeInput) {
            int read = mQueue.read(mReadBuffer, false);
            if (read <= 0) {
                break;
            }
            appendToNative(mReadBuffer, 0, read);
            processedBytes += read;
        }
        return processedBytes > 0;
    }

    private void repeatMouseScroll(GhosttyScrollEvent event) {
        GhosttyMouseEvent mouseEvent = event.toMouseEvent();
        for (int index = 0; index < Math.abs(event.rowsDown); index++) {
            queueMouseEvent(mouseEvent);
        }
    }

    private void sendAlternateBufferScrollKeys(int rowsDown, int modeBits) {
        boolean applicationCursor = (modeBits & GhosttyNative.MODE_CURSOR_KEYS_APPLICATION) != 0;
        boolean applicationKeypad = (modeBits & GhosttyNative.MODE_KEYPAD_APPLICATION) != 0;
        int keyCode = rowsDown < 0 ? KeyEvent.KEYCODE_DPAD_UP : KeyEvent.KEYCODE_DPAD_DOWN;
        String sequence = KeyHandler.getCode(keyCode, 0, applicationCursor, applicationKeypad);
        if (sequence == null) {
            return;
        }
        StringBuilder input = new StringBuilder(sequence.length() * Math.abs(rowsDown));
        for (int index = 0; index < Math.abs(rowsDown); index++) {
            input.append(sequence);
        }
        {
            byte[] scrollInput = input.toString().getBytes(StandardCharsets.UTF_8);
            mSession.writeOutputFromWorker(scrollInput, 0, scrollInput.length);
        }
    }

    static int resolveScrollRoute(int modeBits, boolean alternateBufferActive) {
        if ((modeBits & GhosttyNative.MODE_MOUSE_TRACKING) != 0) {
            return SCROLL_ROUTE_MOUSE;
        }
        if (alternateBufferActive) {
            return SCROLL_ROUTE_KEYS;
        }
        return SCROLL_ROUTE_VIEWPORT;
    }

    private void handleMouseEvent(GhosttyMouseEvent event) {
        boolean appendedOutput = appendQueuedOutputBeforeInput();
        queueMouseEvent(event);
        publishPredrainedOutput(appendedOutput);
    }

    private void queueMouseEvent(GhosttyMouseEvent event) {
        int appendedBytes = mContent.queueMouseEvent(event);
        if (appendedBytes < 0) {
            GhosttyLog.error("Ghostty mouse event failed session=" + mSession.mHandle + " action=" + event.action + " button=" + event.button);
            return;
        }
        if (appendedBytes > 0) {
            drainPendingOutput();
        }
    }

    private void handlePromptClick(int column, int externalRow) {
        boolean appendedOutput = appendQueuedOutputBeforeInput();
        int result = mContent.tryPromptClick(column, externalRow);
        if (result < 0) {
            GhosttyLog.error("Ghostty prompt click failed session=" + mSession.mHandle
                + " column=" + column + " row=" + externalRow + " result=" + result);
        } else if (result > 0) {
            drainPendingOutput();
        }
        publishPredrainedOutput(appendedOutput);
    }

    private int handleScrollToPrompt(int delta) {
        boolean appendedOutput = appendQueuedOutputBeforeInput();
        long before = mContent.selectionRevision();
        mContent.selectionResetGesture();
        boolean selectionChanged = mContent.selectionRevision() != before;
        int updatedTopRow = mContent.scrollToPrompt(delta);
        if (updatedTopRow != mCurrentTopRow) {
            mCurrentTopRow = updatedTopRow;
            addPendingFrameReason(FrameDelta.REASON_VIEWPORT_SCROLL);
            mFramePublicationGate.markSnapshotDirty();
        }
        if (selectionChanged) {
            addPendingFrameReason(FrameDelta.REASON_SELECTION);
        }
        int pending = mPendingFrameReasonFlags.get();
        if (pending != 0) {
            if ((pending & ~(FrameDelta.REASON_VIEWPORT_SCROLL | FrameDelta.REASON_SELECTION)) == 0
                    && (pending & (FrameDelta.REASON_VIEWPORT_SCROLL | FrameDelta.REASON_SELECTION)) != 0) {
                buildAndPublishSnapshot();
            } else {
                publishPredrainedOutput(appendedOutput);
            }
        }
        return updatedTopRow;
    }

    /**
     * Parses output queued before this input, then encodes keys from the live modes of this turn.
     * A batch that the active protocol suppresses entirely produces no write; a press that cannot
     * be encoded is reported and sends nothing.
     */
    private void handleInput(TerminalInputItem[] items) {
        boolean appendedOutput = appendQueuedOutputBeforeInput();
        boolean selectionChanged = false;
        try {
            byte[] bytes = encodeInput(
                items,
                mContent.isCursorKeysApplicationMode(),
                mContent.isKeypadApplicationMode(),
                mContent.getKittyKeyboardFlags(),
                mContent.isKittyKeyboardExplicit());
            if (bytes != null && bytes.length > 0) {
                selectionChanged = clearSelectionForTyping();
                mSession.writeInputFromWorker(bytes, 0, bytes.length);
            }
        } catch (IllegalArgumentException error) {
            GhosttyLog.error("Ghostty input sequence has a key with no encoding session="
                + mSession.mHandle + " keyCode=" + error.getMessage());
        }
        publishSelectionUpdate(selectionChanged, false, appendedOutput);
    }

    private boolean clearSelectionForTyping() {
        long before = mContent.selectionRevision();
        mContent.selectionClear();
        return mContent.selectionRevision() != before;
    }

    /**
     * Encodes one input batch. Returns null when the active protocol suppresses every item,
     * for example a release the current Kitty flags do not report.
     *
     * @throws IllegalArgumentException when a press or repeat cannot be encoded.
     */
    private static byte[] encodeInput(TerminalInputItem[] items, boolean cursorApp, boolean keypadApp,
                                      int kittyFlags, boolean kittyExplicit) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (TerminalInputItem item : items) {
            if (!item.isKey()) {
                byte[] text = item.text.getBytes(StandardCharsets.UTF_8);
                out.write(text, 0, text.length);
                continue;
            }
            if (kittyExplicit && kittyFlags != 0) {
                byte[] keyText = item.keyText == null ? null : item.keyText.getBytes(StandardCharsets.UTF_8);
                byte[] encoded = GhosttyNative.nativeEncodeKey(
                        item.keyCode,
                        item.keyModifiers,
                        item.action,
                        item.unshiftedCodepoint,
                        keyText,
                        cursorApp,
                        keypadApp,
                        kittyFlags);
                if (encoded == null) {
                    // A release that the encoder cannot represent must not drop a press in the
                    // same batch. Presses and repeats still fail loudly for the caller to report.
                    if (item.action == TerminalInputItem.ACTION_RELEASE) {
                        continue;
                    }
                    throw new IllegalArgumentException(Integer.toString(item.keyCode));
                }
                out.write(encoded, 0, encoded.length);
                continue;
            }
            // Legacy encoding has no release events. This also covers a release whose flags
            // changed to 0 after the matching press.
            if (item.action == TerminalInputItem.ACTION_RELEASE) {
                continue;
            }
            String sequence = KeyHandler.getCode(item.keyCode, item.keyModifiers, cursorApp, keypadApp, kittyFlags);
            if (sequence == null) {
                throw new IllegalArgumentException(Integer.toString(item.keyCode));
            }
            byte[] bytes = sequence.getBytes(StandardCharsets.UTF_8);
            out.write(bytes, 0, bytes.length);
        }
        return out.size() == 0 ? null : out.toByteArray();
    }

    private void handleFocusEvent(boolean focused) {
        boolean appendedOutput = appendQueuedOutputBeforeInput();
        int result = mContent.setFocus(focused);
        if (result < 0) {
            GhosttyLog.error("Ghostty focus event failed session=" + mSession.mHandle + " focused=" + focused);
        } else if (result > 0) {
            drainPendingOutput();
        }
        publishPredrainedOutput(appendedOutput);
    }

    private void publishPredrainedOutput(boolean appendedOutput) {
        if (appendedOutput) {
            addPendingFrameReason(FrameDelta.REASON_APPEND);
        }
        if (mPendingFrameReasonFlags.get() == 0) {
            return;
        }
        mFramePublicationGate.markSnapshotDirty();
        scheduleSnapshotBuild();
    }

    private void processAppendResult(int result) {
        if ((result & GhosttyNative.APPEND_RESULT_PROMPT_ROWS_CHANGED) != 0) {
            mPromptRowsDirty = true;
        }
        if ((result & GhosttyNative.APPEND_RESULT_REPLY_BYTES_AVAILABLE) != 0) {
            drainPendingOutput();
        }
        if ((result & GhosttyNative.APPEND_RESULT_TITLE_CHANGED) != 0) {
            String title = mContent.consumePendingTitle();
            mMainThreadHandler.post(() -> mSession.titleChanged(null, title));
        }
        if ((result & GhosttyNative.APPEND_RESULT_CLIPBOARD_COPY) != 0) {
            String text = mContent.consumePendingClipboardText();
            mMainThreadHandler.post(() -> mSession.onCopyTextToClipboard(text));
        }
        if ((result & GhosttyNative.APPEND_RESULT_PWD_CHANGED) != 0) {
            String path = ReportedCwd.parse(mContent.consumePendingReportedPwd());
            if (path != null) {
                mSession.setReportedCwd(path);
                mMainThreadHandler.post(mSession::dispatchCwdChanged);
            }
        }
        if ((result & GhosttyNative.APPEND_RESULT_DESKTOP_NOTIFICATION) != 0) {
            handleDesktopNotification();
        }
        if ((result & GhosttyNative.APPEND_RESULT_BELL) != 0) {
            mMainThreadHandler.post(mSession::onBell);
        }
        if ((result & GhosttyNative.APPEND_RESULT_COLORS_CHANGED) != 0) {
            mMainThreadHandler.post(mSession::onColorsChanged);
        }
        if ((result & GhosttyNative.APPEND_RESULT_PROGRESS) != 0) {
            handleProgressUpdate();
        }
        if ((result & GhosttyNative.APPEND_RESULT_PROGRAM_STATUS) != 0) {
            handleProgramStatusUpdate();
        }
        if ((result & GhosttyNative.APPEND_RESULT_COMMAND_END) != 0) {
            int exitCode = mContent.getLastCommandExitCode();
            long generation = mContent.getLastCommandGeneration();
            long dispatchEpoch = mSession.mGhosttyCommandDispatchEpoch;
            String commandLine = mContent.getLastCommandLine();
            String error = mContent.getLastCommandError();
            mMainThreadHandler.post(() -> mSession.dispatchCommandFinished(
                dispatchEpoch, exitCode, generation, commandLine, error));
        }
        // Post starts after finishes: a repeated C without D cancels the old command and starts
        // the new one in the same append, and the UI must end on RUNNING.
        if ((result & GhosttyNative.APPEND_RESULT_COMMAND_START) != 0) {
            long generation = mContent.getCommandStartGeneration();
            long startedAtMillis = mContent.getCommandStartTimeMillis();
            long dispatchEpoch = mSession.mGhosttyCommandDispatchEpoch;
            mMainThreadHandler.post(() -> mSession.dispatchCommandStarted(
                dispatchEpoch, generation, startedAtMillis));
        }
    }

    private void handleDesktopNotification() {
        String title = mContent.consumePendingNotificationTitle();
        String body = mContent.consumePendingNotificationBody();
        if (title == null && body == null) {
            return;
        }

        mMainThreadHandler.post(() -> mSession.onTerminalProtocolNotification(title, body));
    }

    private void handleProgramStatusUpdate() {
        List<ProgramStatusRecord> records = ProgramStatusRecord.parseSnapshot(mContent.getProgramStatusSnapshot());
        GhosttyLog.debug("OSC7501 java publish session=" + mSession.mHandle + " records=" + records.size());
        mSession.updateProgramStatusRecords(records);
        mMainThreadHandler.post(mSession::dispatchProgramStatusChanged);
    }

    void onProcessEnded() {
        // Non-blocking: teardown can reach here before the worker starts, and then there are no records.
        Handler handler;
        synchronized (this) {
            handler = mWorkerHandler;
        }
        GhosttyLog.debug("OSC7501 java processEnded session=" + mSession.mHandle + " workerReady=" + (handler != null));
        if (handler != null) {
            handler.sendEmptyMessage(MSG_PROGRAM_STATUS_PROCESS_ENDED);
        }
    }

    private void handleProgressUpdate() {
        int previousState = mSession.mGhosttyProgressState;
        int previousValue = mSession.mGhosttyProgressValue;
        long previousGeneration = mSession.mGhosttyProgressGeneration;

        int state = mContent.getProgressState();
        int value = mContent.getProgressValue();
        long generation = mContent.getProgressGeneration();
        if (previousState == state && previousValue == value && previousGeneration == generation) {
            return;
        }

        mSession.updateGhosttyProgressState(state, value, generation);
        if (state == TerminalSession.GHOSTTY_PROGRESS_STATE_NONE) {
            cancelProgressTimeout();
        } else {
            scheduleProgressTimeout(generation);
        }

        mMainThreadHandler.post(() -> mSession.dispatchGhosttyProgressChanged(generation));
    }

    private void scheduleProgressTimeout(long generation) {
        Handler handler = getWorkerHandler();
        if (handler == null) {
            return;
        }
        handler.removeMessages(MSG_PROGRESS_TIMEOUT);
        handler.sendMessageDelayed(handler.obtainMessage(MSG_PROGRESS_TIMEOUT, Long.valueOf(generation)), PROGRESS_TIMEOUT_MILLIS);
    }

    private void cancelProgressTimeout() {
        Handler handler = getWorkerHandler();
        if (handler != null) {
            handler.removeMessages(MSG_PROGRESS_TIMEOUT);
        }
    }

    private void handleProgressTimeout(long expectedGeneration) {
        if (mContent.getProgressGeneration() != expectedGeneration) {
            return;
        }
        if (mContent.getProgressState() == TerminalSession.GHOSTTY_PROGRESS_STATE_NONE) {
            return;
        }

        GhosttyLog.debug("Clearing stale Ghostty progress session=" + mSession.mHandle + " generation=" + expectedGeneration);
        mContent.clearProgress();
        handleProgressUpdate();
    }

    private void handleRequestFullSnapshotRefresh() {
        GhosttyLog.debug("Forcing full Ghostty snapshot refresh session=" + mSession.mHandle);
        mContent.requestFullSnapshotRefresh();
        mFramePublicationGate.markSnapshotDirty();
        buildAndPublishSnapshot();
    }

    private void handleInvalidateImagePayload(int imageId, long generation) {
        mContent.invalidateImagePayload(imageId, generation);
        mFramePublicationGate.markSnapshotDirty();
        scheduleSnapshotBuild();
    }

    private void handleResetImagePayloads() {
        mContent.resetImagePayloads();
        mFramePublicationGate.markSnapshotDirty();
        scheduleSnapshotBuild();
    }

    private void handleSetImageAnimationEnabled(boolean enabled) {
        if (mImageAnimationEnabled == enabled) {
            return;
        }
        mImageAnimationEnabled = enabled;
        if (!enabled) {
            cancelAnimationTick();
            return;
        }
        scheduleAnimationTick(0L);
    }

    /**
     * Advance the native Kitty animation clock and schedule the next tick from the delay Ghostty
     * returns. Only one tick message is ever pending: animation frames change image generations,
     * the payload path resends the new frame, and the normal publication gate decides whether a
     * snapshot goes out (synchronized output keeps intermediate frames back).
     */
    private void handleAnimationTick() {
        mAnimationTickScheduled = false;
        if (!mImageAnimationEnabled) {
            return;
        }
        final long delay = mContent.animationTick(SystemClock.uptimeMillis());
        if (delay < 0L) {
            return;
        }
        mFramePublicationGate.markSnapshotDirty();
        scheduleSnapshotBuild();
        scheduleAnimationTick(Math.max(MIN_ANIMATION_TICK_DELAY_MILLIS,
            Math.min(delay, MAX_ANIMATION_TICK_DELAY_MILLIS)));
    }

    private void scheduleAnimationTick(long delayMillis) {
        if (!mImageAnimationEnabled) {
            return;
        }
        Handler handler = getWorkerHandler();
        if (handler == null) {
            return;
        }
        handler.removeMessages(MSG_ANIMATION_TICK);
        mAnimationTickScheduled = true;
        handler.sendEmptyMessageDelayed(MSG_ANIMATION_TICK, Math.max(0L, delayMillis));
    }

    private void cancelAnimationTick() {
        mAnimationTickScheduled = false;
        Handler handler = getWorkerHandler();
        if (handler != null) {
            handler.removeMessages(MSG_ANIMATION_TICK);
        }
    }

    private void noteCompressionActivity() {
        if (!mCompressionSupported) {
            return;
        }
        long activity = mContent.getCompressionActivity();
        if (activity == mCompressionActivity) {
            return;
        }
        mCompressionActivity = activity;
        Handler handler = getWorkerHandler();
        if (handler == null) {
            return;
        }
        handler.removeMessages(MSG_COMPRESS_SCROLLBACK);
        handler.sendEmptyMessageDelayed(MSG_COMPRESS_SCROLLBACK, COMPRESSION_IDLE_MILLIS);
    }

    private void handleCompressScrollback() {
        if (!mCompressionSupported) {
            return;
        }
        long activity = mContent.getCompressionActivity();
        if (activity != mCompressionActivity) {
            mCompressionActivity = activity;
            mCompressionInProgress = false;
            Handler handler = getWorkerHandler();
            if (handler != null) {
                handler.sendEmptyMessageDelayed(MSG_COMPRESS_SCROLLBACK, COMPRESSION_IDLE_MILLIS);
            }
            return;
        }

        if (!mCompressionInProgress) {
            mCompressionInProgress = true;
            mCompressionStartNanos = System.nanoTime();
        }
        int result = mContent.compressScrollback();
        if (result == GhosttyNative.COMPRESSION_RESULT_PENDING) {
            Handler handler = getWorkerHandler();
            if (handler != null) {
                handler.sendEmptyMessageDelayed(MSG_COMPRESS_SCROLLBACK, COMPRESSION_STEP_MILLIS);
            }
            return;
        }
        mCompressionInProgress = false;
        long elapsedMillis = (System.nanoTime() - mCompressionStartNanos) / 1_000_000L;
        if (result == GhosttyNative.COMPRESSION_RESULT_UNSUPPORTED) {
            mCompressionSupported = false;
            GhosttyLog.debug("Scrollback compression result=COMPRESSION_RESULT_UNSUPPORTED session="
                + mSession.mHandle);
            return;
        }
        GhosttyLog.debug("Scrollback compression result=COMPRESSION_RESULT_COMPLETE session="
            + mSession.mHandle + " elapsedMs=" + elapsedMillis);
    }

    private void handleCaptureStateSnapshot(CompletableFuture<byte[]> future) {
        boolean appendedOutput = appendQueuedOutputBeforeInput();
        try {
            byte[] snapshot = mContent.captureStateSnapshot();
            mMainThreadHandler.post(() -> future.complete(snapshot));
        } catch (RuntimeException error) {
            mMainThreadHandler.post(() -> future.completeExceptionally(error));
        }
        publishPredrainedOutput(appendedOutput);
    }

    private void handleRestoreStateSnapshot(StateSnapshotRestore request) {
        try {
            appendQueuedOutputBeforeInput();
            mOsc99Scanner.reset();
            long previousSelectionRevision = mContent.selectionRevision();
            mContent.restoreStateSnapshot(request.snapshot);
            mSelectionGeneration.incrementAndGet();
            mSession.invalidateGhosttyImageState();
            mCurrentTopRow = 0;
            mSession.mScrollCounter.set(0);
            updateCachedState();
            invalidatePromptMarks(true);
            mPendingFrameReasonFlags.set(0);
            addPendingFrameReason(FrameDelta.REASON_STATE_RESTORE);
            if (mContent.selectionRevision() != previousSelectionRevision) {
                addPendingFrameReason(FrameDelta.REASON_SELECTION);
            }
            mContent.requestFullSnapshotRefresh();
            mFramePublicationGate.markSnapshotDirty();
            buildAndPublishSnapshot();
            mMainThreadHandler.post(() -> request.future.complete(null));
        } catch (RuntimeException error) {
            mMainThreadHandler.post(() -> request.future.completeExceptionally(error));
        }
    }

    private void drainPendingOutput() {
        while (true) {
            int written = mContent.drainPendingOutput(mDrainBuffer, 0, mDrainBuffer.length);
            if (written <= 0) {
                break;
            }
            mSession.writeOutputFromWorker(mDrainBuffer, 0, written);
        }
    }

    private void scheduleSnapshotBuild() {
        if (!mFramePublicationGate.isSnapshotDirty()) {
            return;
        }

        long now = SystemClock.uptimeMillis();
        long delay = Math.max(0, (mLastSnapshotTime + SNAPSHOT_INTERVAL_MILLIS) - now);

        Handler handler = getWorkerHandler();
        if (handler == null) {
            return;
        }
        if (handler.hasMessages(MSG_BUILD_SNAPSHOT)) {
            mCoalescedBuildRequestCount++;
            handler.removeMessages(MSG_BUILD_SNAPSHOT);
        }
        if (delay == 0) {
            handler.sendEmptyMessage(MSG_BUILD_SNAPSHOT);
            return;
        }
        handler.sendEmptyMessageDelayed(MSG_BUILD_SNAPSHOT, delay);
    }

    private void invalidatePromptMarks(boolean refill) {
        mPromptRows = mEmptyPromptRows;
        mPromptRowOffset = 0;
        mPromptTranscriptRows = mSession.mLastKnownGhosttyTranscriptRows;
        mPromptScreenRows = mContent.getRows();
        if (refill) {
            mPromptGeneration = -1L;
            mPromptRowsDirty = GhosttyNative.PROMPT_MARKS_APIS_AVAILABLE;
        } else {
            // A full reset cleared the terminal. The empty list is already correct,
            // so do not walk the (possibly huge) empty history to confirm it.
            mPromptGeneration = GhosttyNative.PROMPT_MARKS_APIS_AVAILABLE
                ? mContent.getPromptRowsGeneration() : -1L;
            mPromptRowsDirty = false;
        }
        mPromptMarksSnapshot = PromptMarksSnapshot.empty();
        mPromptMarksSnapshotRows = mEmptyPromptRows;
        mPromptMarksSnapshotOffset = 0;
        mPromptMarksSnapshotTranscriptRows = 0;
        mPromptMarksSnapshotScreenRows = 0;
        mPromptMarksSnapshotGeneration = -1L;
    }

    /**
     * Keeps the mark list aligned with the current transcript range. Growth is
     * normally already accounted for by {@link #appendToNative}; resize and
     * scrollback trim can still move the range without a prompt event.
     */
    private void syncPromptMarksRange() {
        int currentTranscriptRows = mSession.mLastKnownGhosttyTranscriptRows;
        if (currentTranscriptRows == mPromptTranscriptRows) {
            return;
        }
        if (currentTranscriptRows > mPromptTranscriptRows) {
            mPromptRowOffset -= currentTranscriptRows - mPromptTranscriptRows;
            mPromptTranscriptRows = currentTranscriptRows;
            return;
        }

        mPromptTranscriptRows = currentTranscriptRows;
        if (mPromptRows.length == 0) {
            return;
        }

        int minimumEffectiveRow = -currentTranscriptRows;
        int keep = 0;
        for (int row : mPromptRows) {
            if (row + mPromptRowOffset >= minimumEffectiveRow) {
                keep++;
            }
        }
        if (keep == mPromptRows.length) {
            return;
        }
        if (keep == 0) {
            mPromptRows = mEmptyPromptRows;
            return;
        }

        int[] compacted = new int[keep];
        int write = 0;
        for (int row : mPromptRows) {
            if (row + mPromptRowOffset >= minimumEffectiveRow) {
                compacted[write++] = row;
            }
        }
        mPromptRows = compacted;
    }

    /**
     * Refills the native prompt list at most once per snapshot build. Several
     * append chunks in one frame set the dirty flag, but the full iterator walk
     * happens only here.
     */
    private void updatePromptMarksIfNeeded() {
        if (!GhosttyNative.PROMPT_MARKS_APIS_AVAILABLE) {
            return;
        }

        syncPromptMarksRange();
        long generation = mContent.getPromptRowsGeneration();
        if (!mPromptRowsDirty && generation == mPromptGeneration) {
            return;
        }

        int total = mContent.fillPromptRows(mPromptRowsScratch, PromptMarksSnapshot.MAX_ROWS);
        mPromptRowsDirty = false;
        mPromptGeneration = generation;
        if (total < 0) {
            // Keep the previous list. A native failure must not turn into an
            // infinite refill loop on every frame.
            return;
        }

        int count = Math.min(total, PromptMarksSnapshot.MAX_ROWS);
        if (count == 0) {
            mPromptRows = mEmptyPromptRows;
        } else {
            int[] rows = new int[count];
            System.arraycopy(mPromptRowsScratch, 0, rows, 0, count);
            mPromptRows = rows;
        }
        // The native list was filled against the current transcript, so any
        // accumulated offset has already been applied to the row values.
        mPromptRowOffset = 0;
        mPromptTranscriptRows = mSession.mLastKnownGhosttyTranscriptRows;
        mPromptScreenRows = mContent.getRows();
    }

    private PromptMarksSnapshot currentPromptMarksSnapshot() {
        if (mPromptRows.length == 0) {
            return PromptMarksSnapshot.empty();
        }
        if (mPromptMarksSnapshotRows != mPromptRows
            || mPromptMarksSnapshotOffset != mPromptRowOffset
            || mPromptMarksSnapshotTranscriptRows != mPromptTranscriptRows
            || mPromptMarksSnapshotScreenRows != mPromptScreenRows
            || mPromptMarksSnapshotGeneration != mPromptGeneration) {
            mPromptMarksSnapshot = new PromptMarksSnapshot(
                mPromptRows,
                mPromptRowOffset,
                mPromptTranscriptRows,
                mPromptScreenRows,
                mPromptGeneration);
            mPromptMarksSnapshotRows = mPromptRows;
            mPromptMarksSnapshotOffset = mPromptRowOffset;
            mPromptMarksSnapshotTranscriptRows = mPromptTranscriptRows;
            mPromptMarksSnapshotScreenRows = mPromptScreenRows;
            mPromptMarksSnapshotGeneration = mPromptGeneration;
        }
        return mPromptMarksSnapshot;
    }

    private void buildAndPublishSnapshot() {
        // DECSET 2026: the renderer keeps the last published frame while the
        // program redraws. Dirty stays set, so `l` (or the safety timeout)
        // publishes one final frame instead of a series of partial ones.
        if (isSynchronizedOutputHeld()) {
            return;
        }

        if (!mFramePublicationGate.tryStartSnapshotBuild()) {
            if (mFramePublicationGate.isUIUpdatePending()
                && mFramePublicationGate.isSnapshotDirty()) {
                mCoalescedBuildRequestCount++;
            }
            return;
        }

        long contentRevision;
        synchronized (mContentRevisionLock) {
            contentRevision = mContentRevision;
        }

        ScreenSnapshot stagingSnapshot = mCurrentStaging;
        ViewportLinkSnapshot stagingViewportLinks = mCurrentViewportLinkStaging;
        ScreenSnapshot publishedSnapshot = mPublishedSnapshot.get();
        FrameDelta publishedFrame = mPublishedFrameDelta.get();
        int pendingReasonFlags = mPendingFrameReasonFlags.get();
        if (publishedSnapshot != null && publishedSnapshot != stagingSnapshot) {
            stagingSnapshot.copyPersistentMetadataFrom(publishedSnapshot);
        }

        long buildStartNanos = SystemClock.elapsedRealtimeNanos();
        mContent.fillSnapshot(stagingSnapshot);
        if (publishedFrame != null && pendingReasonFlags == FrameDelta.REASON_CURSOR_BLINK) {
            stagingViewportLinks.copyContentFrom(publishedFrame.getViewportLinkSnapshot());
        } else {
            mContent.fillViewportLinks(stagingViewportLinks);
        }
        updatePromptMarksIfNeeded();
        PromptMarksSnapshot stagingPromptMarks = currentPromptMarksSnapshot();
        long buildDurationNanos = SystemClock.elapsedRealtimeNanos() - buildStartNanos;

        mLastSnapshotTime = SystemClock.uptimeMillis();
        if (!FramePublicationDecision.shouldPublish(
            stagingSnapshot, stagingViewportLinks, stagingPromptMarks, publishedFrame)) {
            mPendingFrameReasonFlags.set(0);
            return;
        }

        FrameDelta publishedDelta;
        synchronized (mContentRevisionLock) {
            if (contentRevision != mContentRevision) {
                // A synchronous UI mutation replaced the backend content while this snapshot was
                // being built. Publishing it now would overwrite the newer frame with the old
                // grid; keep the pending reasons and rebuild from the current content instead.
                mFramePublicationGate.markSnapshotDirty();
                scheduleSnapshotBuild();
                return;
            }

            mPublishedFrameCount++;
            stagingSnapshot.setFrameSequence(mPublishedFrameCount);
            stagingViewportLinks.setFrameSequence(mPublishedFrameCount);
            mLastPublishedBackgroundColor = stagingSnapshot.getPaletteColor(TextStyle.COLOR_INDEX_BACKGROUND);
            mPublishedSnapshot.set(stagingSnapshot);
            publishedDelta = new FrameDelta(
                mPublishedFrameCount,
                mPendingFrameReasonFlags.getAndSet(0),
                stagingSnapshot,
                stagingViewportLinks,
                stagingPromptMarks
            );
            mPublishedFrameDelta.set(publishedDelta);
        }

        // A published images section can be the first frame of an animation (or the sign that
        // every image left). Keep exactly one tick pending while placements exist.
        if (stagingSnapshot.hasImageSection()) {
            if (stagingSnapshot.getImageCount() > 0) {
                if (!mAnimationTickScheduled) {
                    scheduleAnimationTick(0L);
                }
            } else {
                cancelAnimationTick();
            }
        }

        mSnapshotBuildTotalNanos += buildDurationNanos;
        logSnapshotBuildPerfIfNeeded(stagingSnapshot, buildDurationNanos);

        // Tracing only. Checked once per published frame, so the disabled path costs one isLoggable call.
        if (Log.isLoggable(TRACE_TAG, Log.DEBUG)) {
            verifyPublishedFrame(publishedDelta);
        }

        // Swap staging buffers.
        mCurrentStaging = (stagingSnapshot == mSnapshotA) ? mSnapshotB : mSnapshotA;
        mCurrentViewportLinkStaging = (stagingViewportLinks == mViewportLinksA)
            ? mViewportLinksB : mViewportLinksA;

        if (mFramePublicationGate.tryScheduleUIUpdate()) {
            mMainThreadHandler.post(() -> {
                try {
                    mSession.notifyFrameAvailable();
                } finally {
                    if (mFramePublicationGate.completeUIUpdate()) {
                        Handler handler = getWorkerHandler();
                        if (handler != null) {
                            handler.post(() -> scheduleSnapshotBuild());
                        }
                    }
                }
            });
            return;
        }

        mCoalescedUiWakeupCount++;
    }

    /**
     * Tracing-only check that the partial frame chain rebuilds the same rows as a full native fill.
     *
     * <p>Every published delta is applied to a private {@link RenderFrameCache}, the way the UI applies
     * them. A shadow with no state is seeded from a full fill of the same native state, so checking never
     * waits for a real full frame. At most every 100 ms the shadow rows are compared with a full fill.
     * A mismatch means a partial publication dropped a changed row.</p>
     */
    private void verifyPublishedFrame(FrameDelta delta) {
        if (mVerifyShadow == null) {
            mVerifyShadow = new RenderFrameCache();
            mVerifyFull = new ScreenSnapshot();
            mVerifyStatsMillis = SystemClock.uptimeMillis();
        }

        long now = SystemClock.uptimeMillis();
        if (now - mVerifyStatsMillis >= VERIFY_STATS_INTERVAL_MILLIS) {
            mVerifyStatsMillis = now;
            Log.d(TRACE_TAG, "verify stats checks=" + mVerifyChecks
                + " mismatches=" + mVerifyMismatches + " resets=" + mVerifyResets);
        }

        // An uninitialized shadow (first use, or dropped by a mismatch) is seeded from this frame now. Seeding
        // does not wait for the compare throttle, and it only runs on (re)initialization.
        if (!mVerifyShadow.isInitialized()) {
            seedShadow(delta);
            return;
        }
        // Every delta must reach the shadow, not only sampled ones, or the next one looks like a sequence gap.
        if (mVerifyShadow.apply(delta) != RenderFrameCache.ApplyResult.APPLIED) {
            // A rejected delta drops the live shadow and re-seeds it from this frame.
            dropShadow();
            seedShadow(delta);
            return;
        }
        if (now - mVerifyLastMillis < VERIFY_INTERVAL_MILLIS) {
            return;
        }
        mVerifyLastMillis = now;

        // Truth is a full fill of the same native state. The real fill just cleared the dirty flags and nothing
        // has changed since, so this fill consumes no pending changes.
        fillTruth();
        ScreenSnapshot shadow = mVerifyShadow.getSnapshotForRender(false, false);
        mVerifyChecks++;

        if (shadow.getTopRow() != mVerifyFull.getTopRow()
            || shadow.getRows() != mVerifyFull.getRows()
            || shadow.getColumns() != mVerifyFull.getColumns()) {
            mVerifyMismatches++;
            Log.d(TRACE_TAG, "verify SHAPE_MISMATCH seq=" + delta.getFrameSequence()
                + " shadowTopRow=" + shadow.getTopRow() + " shadowRows=" + shadow.getRows()
                + " shadowColumns=" + shadow.getColumns() + " truthTopRow=" + mVerifyFull.getTopRow()
                + " truthRows=" + mVerifyFull.getRows() + " truthColumns=" + mVerifyFull.getColumns());
            dropShadow();
            seedFromTruth(delta);
            return;
        }

        StringBuilder mismatchRows = new StringBuilder();
        int mismatchCount = 0;
        int firstMismatchRow = -1;
        for (int row = 0; row < shadow.getRows(); row++) {
            if (shadow.getRow(row).getContentHash() == mVerifyFull.getRow(row).getContentHash()) {
                continue;
            }
            if (mismatchCount == 0) {
                firstMismatchRow = row;
            }
            if (mismatchCount < VERIFY_MAX_LOGGED_ROWS) {
                if (mismatchCount > 0) {
                    mismatchRows.append(',');
                }
                mismatchRows.append(row);
            }
            mismatchCount++;
        }
        if (mismatchCount == 0) {
            return;
        }

        // Every mismatch is counted. Only the log line is rate limited.
        mVerifyMismatches++;
        if (now - mVerifyMismatchLogMillis >= VERIFY_MISMATCH_LOG_INTERVAL_MILLIS) {
            mVerifyMismatchLogMillis = now;
            StringBuilder dirtyRows = new StringBuilder();
            int dirtyCount = Math.min(delta.getDirtyRowCount(), VERIFY_MAX_LOGGED_DIRTY_ROWS);
            for (int index = 0; index < dirtyCount; index++) {
                if (index > 0) {
                    dirtyRows.append(',');
                }
                dirtyRows.append(delta.getDirtyRow(index));
            }
            Log.d(TRACE_TAG, "verify MISMATCH seq=" + delta.getFrameSequence()
                + " topRow=" + delta.getTopRow()
                + " rows=" + mismatchRows
                + " total=" + mismatchCount
                + " reason=" + delta.getReasonFlags()
                + " dirty=" + dirtyRows
                + " cursorRow=" + mVerifyFull.getCursorRow()
                + " cursorCol=" + mVerifyFull.getCursorCol());
            Log.d(TRACE_TAG, "verify MISMATCH row=" + firstMismatchRow
                + " shadow=\"" + excerpt(shadow.getRow(firstMismatchRow)) + "\""
                + " truth=\"" + excerpt(mVerifyFull.getRow(firstMismatchRow)) + "\"");
        }

        // Re-seed from this frame's truth, so later divergences are caught instead of this one repeating.
        // Nothing is requested from the real pipeline.
        dropShadow();
        seedFromTruth(delta);
    }

    /** Drops a live shadow. Only called while it is initialized, so the resets count matches real drops. */
    private void dropShadow() {
        mVerifyShadow.reset();
        mVerifyResets++;
    }

    /** Seeds an uninitialized shadow from a fresh full fill of this frame's native state. */
    private void seedShadow(FrameDelta delta) {
        fillTruth();
        seedFromTruth(delta);
    }

    /**
     * Applies mVerifyFull, which must hold a full fill of this frame's native state, as a full rebuild with
     * the same sequence. The next real partial frame is then contiguous with the shadow.
     */
    private void seedFromTruth(FrameDelta delta) {
        FrameDelta seed = new FrameDelta(delta.getFrameSequence(), delta.getReasonFlags(),
            mVerifyFull, delta.getViewportLinkSnapshot());
        RenderFrameCache.ApplyResult result = mVerifyShadow.apply(seed);
        if (result != RenderFrameCache.ApplyResult.APPLIED) {
            // A forced fill is always a full rebuild, so this would be an invariant violation. Logged, not silent.
            Log.d(TRACE_TAG, "verify SEED_REJECTED seq=" + delta.getFrameSequence() + " result=" + result);
        }
    }

    /** Forces a full fill of the current native state into mVerifyFull, the truth for this frame. */
    private void fillTruth() {
        mContent.requestFullSnapshotRefresh();
        mContent.fillSnapshot(mVerifyFull);
    }

    private static String excerpt(ScreenSnapshot.RowSnapshot row) {
        int length = Math.min(Math.min(row.getCharsUsed(), row.getText().length), VERIFY_MAX_TEXT_CHARS);
        return new String(row.getText(), 0, length);
    }

    void setTopRow(int topRow) {
        Handler handler = getWorkerHandler();
        if (handler != null) {
            handler.obtainMessage(MSG_VIEWPORT_SCROLL, topRow, 0).sendToTarget();
        }
    }

    private void addPendingFrameReason(int reasonFlag) {
        while (true) {
            int currentFlags = mPendingFrameReasonFlags.get();
            int updatedFlags = currentFlags | reasonFlag;
            if (mPendingFrameReasonFlags.compareAndSet(currentFlags, updatedFlags)) {
                return;
            }
        }
    }

    private void logSnapshotBuildPerfIfNeeded(ScreenSnapshot snapshot, long buildDurationNanos) {
        boolean slowFrame = buildDurationNanos >= SLOW_SNAPSHOT_BUILD_NANOS;
        boolean periodic = GhosttyLog.isEnabled() && (mPublishedFrameCount % PERF_LOG_INTERVAL_FRAMES) == 0;
        if (!slowFrame && !periodic) {
            return;
        }

        long averageBuildNanos = mPublishedFrameCount == 0 ? 0 : mSnapshotBuildTotalNanos / mPublishedFrameCount;
        String message = "Worker frame perf session=" + mSession.mHandle
            + " frame=" + mPublishedFrameCount
            + " topRow=" + snapshot.getTopRow()
            + " rows=" + snapshot.getRows()
            + " columns=" + snapshot.getColumns()
            + " requiredBytes=" + snapshot.getRequiredBytes()
            + " buildMs=" + formatDurationMillis(buildDurationNanos)
            + " avgBuildMs=" + formatDurationMillis(averageBuildNanos)

            + " coalescedBuilds=" + mCoalescedBuildRequestCount
            + " coalescedUiWakeups=" + mCoalescedUiWakeupCount;

        if (slowFrame) {
            GhosttyLog.warn(message);
            return;
        }

        GhosttyLog.debug(message);
    }
    // --- Selection handlers (worker thread only) ---

    private boolean selectionGenerationMatches(long generation) {
        return generation == mSelectionGeneration.get();
    }

    private void publishSelectionUpdate(boolean selectionChanged, boolean viewportChanged,
                                        boolean appendedOutput) {
        if (appendedOutput) {
            addPendingFrameReason(FrameDelta.REASON_APPEND);
        }
        if (viewportChanged) {
            addPendingFrameReason(FrameDelta.REASON_VIEWPORT_SCROLL);
        }
        if (selectionChanged) {
            addPendingFrameReason(FrameDelta.REASON_SELECTION);
        }
        if (mPendingFrameReasonFlags.get() == 0) {
            return;
        }
        mFramePublicationGate.markSnapshotDirty();
        buildAndPublishSnapshot();
    }

    private void handleSelectionPress(SelectionPressRequest request) {
        boolean appended = appendQueuedOutputBeforeInput();
        boolean changed = false;
        if (selectionGenerationMatches(request.generation)) {
            long before = mContent.selectionRevision();
            int result = mContent.selectionPress(request.column, request.externalRow,
                request.xpos, request.ypos, request.hasTime, request.timeNanos,
                request.maxDistance, request.repeatInterval,
                request.behavior0, request.behavior1, request.behavior2);
            if (result < 0) {
                GhosttyLog.error("Ghostty selection press failed session=" + mSession.mHandle
                    + " column=" + request.column + " row=" + request.externalRow + " result=" + result);
            }
            changed = mContent.selectionRevision() != before;
        }
        publishSelectionUpdate(changed, false, appended);
    }

    private void handleSelectionDrag(SelectionDragRequest request) {
        boolean appended = appendQueuedOutputBeforeInput();
        boolean changed = false;
        if (selectionGenerationMatches(request.generation)) {
            long before = mContent.selectionRevision();
            int result = mContent.selectionDrag(request.column, request.externalRow,
                request.xpos, request.ypos, request.rectangle, request.columns,
                request.cellWidth, request.paddingLeft, request.screenHeight);
            if (result < 0) {
                GhosttyLog.error("Ghostty selection drag failed session=" + mSession.mHandle
                    + " column=" + request.column + " row=" + request.externalRow + " result=" + result);
            }
            changed = mContent.selectionRevision() != before;
        }
        publishSelectionUpdate(changed, false, appended);
    }

    private void handleSelectionAutoscrollTick(SelectionAutoscrollRequest request) {
        boolean appended = appendQueuedOutputBeforeInput();
        boolean changed = false;
        boolean viewportChanged = false;
        if (selectionGenerationMatches(request.generation)) {
            long before = mContent.selectionRevision();
            int previousTopRow = mCurrentTopRow;
            int result = mContent.selectionAutoscrollTick(request.viewportX, request.viewportY,
                request.xpos, request.ypos, request.rectangle, request.columns,
                request.cellWidth, request.paddingLeft, request.screenHeight);
            if (result < 0) {
                GhosttyLog.error("Ghostty selection autoscroll failed session=" + mSession.mHandle
                    + " result=" + result);
            }
            changed = mContent.selectionRevision() != before;
            int updatedTopRow = mContent.getViewportTopRow();
            if (updatedTopRow != previousTopRow) {
                mCurrentTopRow = updatedTopRow;
                viewportChanged = true;
            }
        }
        publishSelectionUpdate(changed, viewportChanged, appended);
    }

    private void handleSelectionRelease(SelectionReleaseRequest request) {
        boolean appended = appendQueuedOutputBeforeInput();
        boolean changed = false;
        if (selectionGenerationMatches(request.generation)) {
            long before = mContent.selectionRevision();
            mContent.selectionRelease(request.hasPin, request.column, request.externalRow);
            changed = mContent.selectionRevision() != before;
        }
        publishSelectionUpdate(changed, false, appended);
    }

    private void handleSelectionDeepPress(long generation) {
        boolean appended = appendQueuedOutputBeforeInput();
        boolean changed = false;
        if (selectionGenerationMatches(generation)) {
            long before = mContent.selectionRevision();
            int result = mContent.selectionDeepPress();
            if (result < 0) {
                GhosttyLog.error("Ghostty selection deep press failed session=" + mSession.mHandle
                    + " result=" + result);
            }
            changed = mContent.selectionRevision() != before;
        }
        publishSelectionUpdate(changed, false, appended);
    }

    private void handleSelectionClear() {
        boolean appended = appendQueuedOutputBeforeInput();
        long before = mContent.selectionRevision();
        mContent.selectionClear();
        boolean changed = mContent.selectionRevision() != before;
        publishSelectionUpdate(changed, false, appended);
    }

    private void handleSelectionResetGesture() {
        boolean appended = appendQueuedOutputBeforeInput();
        long before = mContent.selectionRevision();
        mContent.selectionResetGesture();
        boolean changed = mContent.selectionRevision() != before;
        publishSelectionUpdate(changed, false, appended);
    }

    private void handleSelectionSelectWord(int column, int externalRow, long generation) {
        handleSelectionPointOperation(generation, column, externalRow, false);
    }

    private void handleSelectionSelectLine(int column, int externalRow, long generation) {
        handleSelectionPointOperation(generation, column, externalRow, true);
    }

    private void handleSelectionPointOperation(long generation, int column, int externalRow,
                                              boolean line) {
        boolean appended = appendQueuedOutputBeforeInput();
        boolean changed = false;
        if (selectionGenerationMatches(generation)) {
            long before = mContent.selectionRevision();
            int result = line
                ? mContent.selectionSelectLine(column, externalRow)
                : mContent.selectionSelectWord(column, externalRow);
            if (result < 0) {
                GhosttyLog.error("Ghostty selection point operation failed session=" + mSession.mHandle
                    + " column=" + column + " row=" + externalRow + " result=" + result);
            }
            changed = mContent.selectionRevision() != before;
        }
        publishSelectionUpdate(changed, false, appended);
    }

    private void handleSelectionSelectAll(long generation) {
        boolean appended = appendQueuedOutputBeforeInput();
        boolean changed = false;
        if (selectionGenerationMatches(generation)) {
            long before = mContent.selectionRevision();
            int result = mContent.selectionSelectAll();
            if (result < 0) {
                GhosttyLog.error("Ghostty selection select all failed session=" + mSession.mHandle
                    + " result=" + result);
            }
            changed = mContent.selectionRevision() != before;
        }
        publishSelectionUpdate(changed, false, appended);
    }

    private void handleSelectionSelectOutput(long generation, int column, int externalRow) {
        boolean appended = appendQueuedOutputBeforeInput();
        boolean changed = false;
        if (selectionGenerationMatches(generation)) {
            long before = mContent.selectionRevision();
            int result = mContent.selectionSelectOutput(column, externalRow);
            if (result < 0) {
                GhosttyLog.error("Ghostty selection select output failed session=" + mSession.mHandle
                    + " column=" + column + " row=" + externalRow + " result=" + result);
            }
            changed = mContent.selectionRevision() != before;
        }
        publishSelectionUpdate(changed, false, appended);
    }

    private void handleSelectionMoveEndpoint(SelectionEndpointRequest request) {
        boolean appended = appendQueuedOutputBeforeInput();
        boolean changed = false;
        boolean viewportChanged = false;
        if (selectionGenerationMatches(request.generation)) {
            long before = mContent.selectionRevision();
            int previousTopRow = mCurrentTopRow;
            int result = mContent.selectionSetEndpoint(request.which, request.column, request.externalRow, request.edge);
            if (result < 0) {
                GhosttyLog.error("Ghostty selection endpoint failed session=" + mSession.mHandle
                    + " which=" + request.which + " column=" + request.column
                    + " row=" + request.externalRow + " result=" + result);
            }
            changed = mContent.selectionRevision() != before;
            int updatedTopRow = mContent.getViewportTopRow();
            if (updatedTopRow != previousTopRow) {
                mCurrentTopRow = updatedTopRow;
                viewportChanged = true;
            }
        }
        publishSelectionUpdate(changed, viewportChanged, appended);
    }

    private void handleSelectionAdjust(long generation, int adjustment) {
        boolean appended = appendQueuedOutputBeforeInput();
        boolean changed = false;
        if (selectionGenerationMatches(generation)) {
            long before = mContent.selectionRevision();
            int result = mContent.selectionAdjust(adjustment);
            if (result < 0) {
                GhosttyLog.error("Ghostty selection adjust failed session=" + mSession.mHandle
                    + " adjustment=" + adjustment + " result=" + result);
            }
            changed = mContent.selectionRevision() != before;
        }
        publishSelectionUpdate(changed, false, appended);
    }

    private void handleSelectionCopy(int flags, CompletableFuture<String> future) {
        boolean appended = appendQueuedOutputBeforeInput();
        String text = null;
        boolean changed = false;
        try {
            long before = mContent.selectionRevision();
            text = mContent.formatSelection(flags);
            if (text != null) {
                mContent.selectionClear();
                changed = mContent.selectionRevision() != before;
            }
        } catch (RuntimeException error) {
            publishSelectionUpdate(false, false, appended);
            mMainThreadHandler.post(() -> future.completeExceptionally(error));
            return;
        }
        publishSelectionUpdate(changed, false, appended);
        final String result = text;
        mMainThreadHandler.post(() -> future.complete(result));
    }

    private void handleSelectionClearOnTyping() {
        boolean appended = appendQueuedOutputBeforeInput();
        boolean changed = clearSelectionForTyping();
        publishSelectionUpdate(changed, false, appended);
    }

    private void publishCursorBlinkChange() {
        addPendingFrameReason(FrameDelta.REASON_CURSOR_BLINK);
        mFramePublicationGate.markSnapshotDirty();
        scheduleSnapshotBuild();
    }

    private boolean isSynchronizedOutputHeld() {
        return (mSession.mGhosttyModeBits & GhosttyNative.MODE_SYNCHRONIZED_OUTPUT) != 0;
    }

    /**
     * Tracks the DECSET 2026 hold edges and timer restarts. Ghostty starts a
     * fresh 1 s timer on every `h`, including repeated `h` while already held;
     * resize and full reset clear the mode in native and end the hold here.
     */
    private void updateSynchronizedOutputHold(
            int previousModeBits,
            int modeBits,
            boolean setRequested) {
        boolean wasHeld = (previousModeBits & GhosttyNative.MODE_SYNCHRONIZED_OUTPUT) != 0;
        boolean held = (modeBits & GhosttyNative.MODE_SYNCHRONIZED_OUTPUT) != 0;
        if (!held) {
            if (wasHeld) {
                cancelSynchronizedOutputTimeout();
            }
            return;
        }
        if (!wasHeld || setRequested) {
            scheduleSynchronizedOutputTimeout();
        }
    }

    private void scheduleSynchronizedOutputTimeout() {
        Handler handler = getWorkerHandler();
        if (handler == null) {
            return;
        }
        handler.removeMessages(MSG_SYNC_OUTPUT_TIMEOUT);
        handler.sendEmptyMessageDelayed(MSG_SYNC_OUTPUT_TIMEOUT, SYNC_OUTPUT_TIMEOUT_MILLIS);
    }

    private void cancelSynchronizedOutputTimeout() {
        Handler handler = getWorkerHandler();
        if (handler != null) {
            handler.removeMessages(MSG_SYNC_OUTPUT_TIMEOUT);
        }
    }

    /** Ghostty's syncResetCallback: release a hold the program never released. */
    private void handleSynchronizedOutputTimeout() {
        if (!isSynchronizedOutputHeld()) {
            return;
        }

        mContent.clearSynchronizedOutput();
        updateCachedState();
        mFramePublicationGate.markSnapshotDirty();
        buildAndPublishSnapshot();
    }

    private static String formatDurationMillis(long durationNanos) {
        return Double.toString(durationNanos / 1_000_000.0d);
    }

    private static final class SelectionPressRequest {
        final long generation;
        final int column;
        final int externalRow;
        final double xpos;
        final double ypos;
        final boolean hasTime;
        final long timeNanos;
        final double maxDistance;
        final long repeatInterval;
        final int behavior0;
        final int behavior1;
        final int behavior2;

        SelectionPressRequest(long generation, int column, int externalRow, double xpos, double ypos,
                              boolean hasTime, long timeNanos, double maxDistance, long repeatInterval,
                              int behavior0, int behavior1, int behavior2) {
            this.generation = generation;
            this.column = column;
            this.externalRow = externalRow;
            this.xpos = xpos;
            this.ypos = ypos;
            this.hasTime = hasTime;
            this.timeNanos = timeNanos;
            this.maxDistance = maxDistance;
            this.repeatInterval = repeatInterval;
            this.behavior0 = behavior0;
            this.behavior1 = behavior1;
            this.behavior2 = behavior2;
        }
    }

    private static final class SelectionDragRequest {
        final long generation;
        final int column;
        final int externalRow;
        final double xpos;
        final double ypos;
        final boolean rectangle;
        final int columns;
        final int cellWidth;
        final int paddingLeft;
        final int screenHeight;

        SelectionDragRequest(long generation, int column, int externalRow, double xpos, double ypos,
                             boolean rectangle, int columns, int cellWidth, int paddingLeft,
                             int screenHeight) {
            this.generation = generation;
            this.column = column;
            this.externalRow = externalRow;
            this.xpos = xpos;
            this.ypos = ypos;
            this.rectangle = rectangle;
            this.columns = columns;
            this.cellWidth = cellWidth;
            this.paddingLeft = paddingLeft;
            this.screenHeight = screenHeight;
        }
    }

    private static final class SelectionAutoscrollRequest {
        final long generation;
        final int viewportX;
        final int viewportY;
        final double xpos;
        final double ypos;
        final boolean rectangle;
        final int columns;
        final int cellWidth;
        final int paddingLeft;
        final int screenHeight;

        SelectionAutoscrollRequest(long generation, int viewportX, int viewportY, double xpos,
                                   double ypos, boolean rectangle, int columns, int cellWidth,
                                   int paddingLeft, int screenHeight) {
            this.generation = generation;
            this.viewportX = viewportX;
            this.viewportY = viewportY;
            this.xpos = xpos;
            this.ypos = ypos;
            this.rectangle = rectangle;
            this.columns = columns;
            this.cellWidth = cellWidth;
            this.paddingLeft = paddingLeft;
            this.screenHeight = screenHeight;
        }
    }

    private static final class SelectionReleaseRequest {
        final long generation;
        final boolean hasPin;
        final int column;
        final int externalRow;

        SelectionReleaseRequest(long generation, boolean hasPin, int column, int externalRow) {
            this.generation = generation;
            this.hasPin = hasPin;
            this.column = column;
            this.externalRow = externalRow;
        }
    }

    private static final class SelectionPointRequest {
        final long generation;
        final int column;
        final int externalRow;

        SelectionPointRequest(long generation, int column, int externalRow) {
            this.generation = generation;
            this.column = column;
            this.externalRow = externalRow;
        }
    }

    private static final class SelectionEndpointRequest {
        final long generation;
        final int which;
        final int column;
        final int externalRow;
        final int edge;

        SelectionEndpointRequest(long generation, int which, int column, int externalRow, int edge) {
            this.generation = generation;
            this.which = which;
            this.column = column;
            this.externalRow = externalRow;
            this.edge = edge;
        }
    }

    private static final class StateSnapshotRestore {
        final byte[] snapshot;
        final CompletableFuture<Void> future;

        StateSnapshotRestore(byte[] snapshot, CompletableFuture<Void> future) {
            this.snapshot = snapshot;
            this.future = future;
        }
    }

    private class WorkerHandler extends Handler {
        WorkerHandler(Looper looper) {
            super(looper);
        }

        @Override
        public void handleMessage(@NonNull Message msg) {
            switch (msg.what) {
                case MSG_APPEND:
                    handleAppend();
                    break;
                case MSG_APPEND_DIRECT:
                    byte[] data = (byte[]) msg.obj;
                    appendToNative(data, 0, data.length);
                    addPendingFrameReason(FrameDelta.REASON_APPEND_DIRECT);
                    mFramePublicationGate.markSnapshotDirty();
                    scheduleSnapshotBuild();
                    break;
                case MSG_BUILD_SNAPSHOT:
                    buildAndPublishSnapshot();
                    break;
                case MSG_RESIZE:
                    handleResize();
                    break;
                case MSG_RESET:
                    handleReset();
                    break;
                case MSG_VIEWPORT_SCROLL:
                    handleViewportScroll(msg.arg1);
                    break;
                case MSG_REQUEST_FULL_SNAPSHOT_REFRESH:
                    handleRequestFullSnapshotRefresh();
                    break;
                case MSG_MOUSE_EVENT:
                    handleMouseEvent((GhosttyMouseEvent) msg.obj);
                    break;
                case MSG_PROMPT_CLICK:
                    handlePromptClick(msg.arg1, msg.arg2);
                    break;
                case MSG_INVALIDATE_IMAGE_PAYLOAD:
                    handleInvalidateImagePayload(msg.arg1, (Long) msg.obj);
                    break;
                case MSG_RESET_IMAGE_PAYLOADS:
                    handleResetImagePayloads();
                    break;
                case MSG_ANIMATION_TICK:
                    handleAnimationTick();
                    break;
                case MSG_SET_IMAGE_ANIMATION_ENABLED:
                    handleSetImageAnimationEnabled(msg.arg1 != 0);
                    break;
                case MSG_FOCUS_EVENT:
                    handleFocusEvent(msg.arg1 != 0);
                    break;
                case MSG_INPUT:
                    handleInput((TerminalInputItem[]) msg.obj);
                    break;
                case MSG_PROGRESS_TIMEOUT:
                    handleProgressTimeout((Long) msg.obj);
                    break;
                case MSG_SYNC_OUTPUT_TIMEOUT:
                    handleSynchronizedOutputTimeout();
                    break;
                case MSG_APPLY_COLOR_SCHEME:
                    handleApplyColorScheme((int[]) msg.obj);
                    break;
                case MSG_SET_CURSOR_BLINKING_ENABLED:
                    mContent.setCursorBlinkingEnabled(msg.arg1 != 0);
                    publishCursorBlinkChange();
                    break;
                case MSG_SET_CURSOR_BLINK_STATE:
                    mContent.setCursorBlinkState(msg.arg1 != 0);
                    publishCursorBlinkChange();
                    break;
                case MSG_COMPRESS_SCROLLBACK:
                    handleCompressScrollback();
                    return;
                case MSG_CAPTURE_STATE_SNAPSHOT:
                    handleCaptureStateSnapshot((CompletableFuture<byte[]>) msg.obj);
                    break;
                case MSG_RESTORE_STATE_SNAPSHOT:
                    handleRestoreStateSnapshot((StateSnapshotRestore) msg.obj);
                    break;
                case MSG_PROGRAM_STATUS_PROCESS_ENDED:
                    mContent.onProgramStatusProcessEnded();
                    handleProgramStatusUpdate();
                    break;
                case MSG_SELECTION_PRESS:
                    handleSelectionPress((SelectionPressRequest) msg.obj);
                    break;
                case MSG_SELECTION_DRAG:
                    handleSelectionDrag((SelectionDragRequest) msg.obj);
                    break;
                case MSG_SELECTION_AUTOSCROLL_TICK:
                    handleSelectionAutoscrollTick((SelectionAutoscrollRequest) msg.obj);
                    break;
                case MSG_SELECTION_RELEASE:
                    handleSelectionRelease((SelectionReleaseRequest) msg.obj);
                    break;
                case MSG_SELECTION_DEEP_PRESS:
                    handleSelectionDeepPress((Long) msg.obj);
                    break;
                case MSG_SELECTION_CLEAR:
                    handleSelectionClear();
                    break;
                case MSG_SELECTION_RESET_GESTURE:
                    handleSelectionResetGesture();
                    break;
                case MSG_SELECTION_SELECT_WORD: {
                    SelectionPointRequest request = (SelectionPointRequest) msg.obj;
                    handleSelectionSelectWord(request.column, request.externalRow, request.generation);
                    break;
                }
                case MSG_SELECTION_SELECT_LINE: {
                    SelectionPointRequest request = (SelectionPointRequest) msg.obj;
                    handleSelectionSelectLine(request.column, request.externalRow, request.generation);
                    break;
                }
                case MSG_SELECTION_SELECT_ALL:
                    handleSelectionSelectAll((Long) msg.obj);
                    break;
                case MSG_SELECTION_SELECT_OUTPUT: {
                    SelectionPointRequest request = (SelectionPointRequest) msg.obj;
                    handleSelectionSelectOutput(request.generation, request.column, request.externalRow);
                    break;
                }
                case MSG_SELECTION_MOVE_ENDPOINT:
                case MSG_SELECTION_MOVE_ENDPOINT_END:
                    handleSelectionMoveEndpoint((SelectionEndpointRequest) msg.obj);
                    break;
                case MSG_SELECTION_ADJUST:
                    handleSelectionAdjust((Long) msg.obj, msg.arg1);
                    break;
                case MSG_SELECTION_COPY:
                    handleSelectionCopy(msg.arg1, (CompletableFuture<String>) msg.obj);
                    break;
                case MSG_SELECTION_CLEAR_ON_TYPING:
                    handleSelectionClearOnTyping();
                    break;
                case MSG_SHUTDOWN:
                    cancelProgressTimeout();
                    removeMessages(MSG_SYNC_OUTPUT_TIMEOUT);
                    removeMessages(MSG_COMPRESS_SCROLLBACK);
                    removeMessages(MSG_ANIMATION_TICK);
                    removeCallbacksAndMessages(null);
                    getLooper().quit();
                    return;
                default:
                    break;
            }
            noteCompressionActivity();
        }
    }
}
