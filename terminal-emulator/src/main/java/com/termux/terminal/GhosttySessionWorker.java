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
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.List;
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
    private static final int MSG_BUILD_FRAME = 6;
    private static final int MSG_VIEWPORT_SCROLL = 7;
    private static final int MSG_REQUEST_FULL_FRAME_REFRESH = 8;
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
    private static final int MSG_SELECTION_CLEAR = 31;
    private static final int MSG_SELECTION_RESET_GESTURE = 32;
    private static final int MSG_SELECTION_MOVE_ENDPOINT = 33;
    private static final int MSG_SELECTION_COPY = 34;
    private static final int MSG_SELECTION_CLEAR_ON_TYPING = 35;
    private static final int MSG_SELECTION_MOVE_ENDPOINT_END = 36;
    private static final int MSG_SET_DEFAULT_CURSOR_STYLE = 37;
    private static final int MSG_SET_DEFAULT_CURSOR_BLINK = 38;
    private static final int MSG_SET_RENDERER_LAYOUT = 39;
    private static final int MSG_SET_RENDERER_FONTS = 40;
    private static final int MSG_SET_RENDERER_CONFIG = 41;
    private static final int MSG_SET_RENDERER_VISIBLE = 42;
    private static final int MSG_SCENE_DROP_RETRY = 43;

    /** Worker-local publication reasons; native scene dirty tracking is authoritative for cells. */
    private static final int REASON_APPEND = 1;
    private static final int REASON_APPEND_DIRECT = 1 << 1;
    private static final int REASON_RESIZE = 1 << 2;
    private static final int REASON_RESET = 1 << 3;
    private static final int REASON_VIEWPORT_SCROLL = 1 << 4;
    private static final int REASON_COLOR_SCHEME = 1 << 5;
    private static final int REASON_CURSOR_BLINK = 1 << 6;
    private static final int REASON_STATE_RESTORE = 1 << 7;
    private static final int REASON_SELECTION = 1 << 8;
    /** Lower bound between Kitty animation ticks; avoids a busy loop on a zero-delay result. */
    private static final long MIN_ANIMATION_TICK_DELAY_MILLIS = 8;
    /** Upper bound so a wrong native delay cannot park the timer for long. */
    private static final long MAX_ANIMATION_TICK_DELAY_MILLIS = 1000;
    static final int SCROLL_ROUTE_VIEWPORT = GhosttyScrollEvent.ROUTE_VIEWPORT;
    static final int SCROLL_ROUTE_KEYS = GhosttyScrollEvent.ROUTE_KEYS;
    static final int SCROLL_ROUTE_MOUSE = GhosttyScrollEvent.ROUTE_MOUSE;
    private static final long FRAME_INTERVAL_MILLIS = 16; // ~60fps
    /** Safety timeout for DECSET 2026, same bound as Ghostty's sync_reset_ms. */
    private static final long SYNC_OUTPUT_TIMEOUT_MILLIS = 1000;
    private static final int MAX_APPEND_BYTES_PER_SLICE = 64 * 1024;
    private static final long MAX_APPEND_TIME_MILLIS = 8;
    private static final int PERF_LOG_INTERVAL_FRAMES = 120;
    private static final long SLOW_FRAME_BUILD_NANOS = 8_000_000L;
    private static final long PROGRESS_TIMEOUT_MILLIS = 15_000L;
    private static final long COMPRESSION_IDLE_MILLIS = 250L;
    private static final long COMPRESSION_STEP_MILLIS = 1L;


    private final TerminalSession mSession;
    private final GhosttyTerminalContent mContent;
    /** S2 renderer publications; worker-thread owned after startup, guarded by this. */
    private TerminalLayout mRendererLayout;
    private TerminalRendererConfig mRendererConfig;
    private boolean mRendererVisible = true;
    private TerminalFontSet mRendererFontSet;
    private TerminalFontSet mAppliedRendererFontSet;
    private int mAppliedRendererFontPixelSize;
    /** S4 scene presenter lifecycle; worker-thread owned. */
    private boolean mSceneAttached;
    private int mSceneColumns;
    private int mSceneRows;
    private boolean mSceneUnsupported;
    private final ByteQueue mQueue;
    private final Handler mMainThreadHandler;
    private final Osc99Scanner mOsc99Scanner;

    private volatile Handler mWorkerHandler;
    private volatile boolean mShutdownRequested;
    private final AtomicBoolean mResourcesReleased = new AtomicBoolean(false);
    private final byte[] mReadBuffer = new byte[32 * 1024];
    private final byte[] mDrainBuffer = new byte[4096];

    private volatile long mSshShellHandle = 0L;

    /** Immutable lightweight publications read by the main thread after notifyFrameAvailable(). */
    private volatile TerminalLiveState mPublishedLiveState = TerminalLiveState.empty();
    private volatile ViewportLinkSnapshot mPublishedViewportLinks = new ViewportLinkSnapshot();
    private volatile PromptMarksSnapshot mPublishedPromptMarks = PromptMarksSnapshot.empty();
    /** Worker-owned scratch direct buffers for native fills. */
    private final ByteBuffer mLiveStateBuffer =
        ByteBuffer.allocateDirect(TerminalLiveState.BUFFER_BYTES).order(ByteOrder.nativeOrder());
    private final ByteBuffer mViewportLinkBuffer =
        ByteBuffer.allocateDirect(ViewportLinkSnapshot.DEFAULT_CAPACITY_BYTES).order(ByteOrder.nativeOrder());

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

    private final AtomicBoolean mAppendMessageQueued = new AtomicBoolean(false);
    private final AtomicInteger mPendingFrameReasonFlags = new AtomicInteger(0);

    private int mPendingColumns;
    private int mPendingRows;
    private int mPendingCellWidthPixels;
    private int mPendingCellHeightPixels;
    private int mCurrentCellWidthPixels;
    private int mCurrentCellHeightPixels;
    private int mCurrentTopRow;
    private long mLastFrameTime;
    private volatile long mPublishedFrameCount;
    private final Object mContentRevisionLock = new Object();
    private long mContentRevision;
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
    private final java.util.Set<TerminalFuture<String>> mPendingSelectionCopies =
        java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<>());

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
        mRendererLayout = session.getTerminalLayout();
        mRendererConfig = session.getRendererConfig();
        mRendererVisible = session.isRendererVisible();
        mRendererFontSet = session.getTerminalFontSet();
        mQueue = queue;
        mMainThreadHandler = mainThreadHandler;
        mOsc99Scanner = new Osc99Scanner(
            notification -> mMainThreadHandler.post(
                () -> mSession.onTerminalProtocolNotification(notification)),
            reply -> {
                byte[] bytes = reply.getBytes(StandardCharsets.UTF_8);
                mSession.writeFromWorker(bytes, 0, bytes.length);
            });
        mOsc99Scanner.setEnabled(!mSession.isOsc99NotificationsSuppressed());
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

    /** When OSC 99 notifications are ignored, stop capturing their bytes from the PTY. */
    void setOsc99NotificationsSuppressed(boolean suppressed) {
        mOsc99Scanner.setEnabled(!suppressed);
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
                        // S2: publish the current layout/fonts before the initial scene so the
                        // renderer never starts with a stale or missing descriptor set.
                        if (mRendererLayout != null) {
                            mWorkerHandler.obtainMessage(MSG_SET_RENDERER_LAYOUT, mRendererLayout).sendToTarget();
                        }
                        if (mRendererFontSet != null) {
                            mWorkerHandler.obtainMessage(MSG_SET_RENDERER_FONTS, mRendererFontSet).sendToTarget();
                        }
                        if (mRendererConfig != null) {
                            mWorkerHandler.obtainMessage(MSG_SET_RENDERER_CONFIG, mRendererConfig).sendToTarget();
                        }
                        if (!mRendererVisible) {
                            mWorkerHandler.obtainMessage(MSG_SET_RENDERER_VISIBLE, 0, 0).sendToTarget();
                        }
                        initializeWorkerStartup(
                            mSshShellHandle != 0L,
                            () -> mWorkerHandler.sendEmptyMessage(MSG_REQUEST_FULL_FRAME_REFRESH),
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
        Runnable requestInitialFrame,
        Runnable registerSshOutputCallback
    ) {
        if (hasSshSession) {
            // Registration synchronously delivers output buffered during SSH setup. Queue that
            // append before the initial full scene so the first visible frame contains it.
            registerSshOutputCallback.run();
        }
        // Publish an initial frame even when the PTY is idle. Registration comes first for SSH;
        // otherwise a blank frame can win the attach race until the next resize forces a rebuild.
        requestInitialFrame.run();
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

    private void sendWorkerMessage(int what) {
        sendWorkerMessage(what, 0, 0, null);
    }

    private void sendWorkerMessage(int what, @Nullable Object obj) {
        sendWorkerMessage(what, 0, 0, obj);
    }

    private void sendWorkerMessage(int what, int arg1, int arg2) {
        sendWorkerMessage(what, arg1, arg2, null);
    }

    private void sendWorkerMessage(int what, int arg1, int arg2, @Nullable Object obj) {
        Handler handler = getWorkerHandler();
        if (handler != null) {
            handler.obtainMessage(what, arg1, arg2, obj).sendToTarget();
        }
    }

    private void sendWorkerMessageDelayed(int what, long delayMillis) {
        Handler handler = getWorkerHandler();
        if (handler != null) {
            handler.sendEmptyMessageDelayed(what, delayMillis);
        }
    }

    private void sendWorkerMessageIfAbsent(int what) {
        Handler handler = getWorkerHandler();
        if (handler == null || handler.hasMessages(what)) {
            return;
        }
        handler.sendEmptyMessage(what);
    }

    private void replaceWorkerMessage(int what) {
        replaceWorkerMessage(what, 0, 0, null, -1L);
    }

    private void replaceWorkerMessage(int what, int arg1, int arg2) {
        replaceWorkerMessage(what, arg1, arg2, null, -1L);
    }

    private void replaceWorkerMessageDelayed(int what, @Nullable Object obj, long delayMillis) {
        replaceWorkerMessage(what, 0, 0, obj, delayMillis);
    }

    private boolean replaceWorkerMessageDelayed(int what, long delayMillis) {
        return replaceWorkerMessage(what, 0, 0, null, delayMillis);
    }

    private boolean replaceWorkerMessage(int what, int arg1, int arg2, @Nullable Object obj,
                                         long delayMillis) {
        Handler handler = getWorkerHandler();
        if (handler == null) {
            return false;
        }
        handler.removeMessages(what);
        Message message = handler.obtainMessage(what, arg1, arg2, obj);
        if (delayMillis < 0L) {
            message.sendToTarget();
        } else {
            handler.sendMessageDelayed(message, delayMillis);
        }
        return true;
    }

    private void removeWorkerMessages(int what) {
        Handler handler = getWorkerHandler();
        if (handler != null) {
            handler.removeMessages(what);
        }
    }

    void onOutputAvailable() {
        if (!mAppendMessageQueued.compareAndSet(false, true)) {
            return;
        }
        sendWorkerMessage(MSG_APPEND);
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

        replaceWorkerMessage(MSG_RESIZE);
    }

    void reset() {
        sendWorkerMessage(MSG_RESET);
    }

    /** S2: publish a new layout without blocking the UI on worker startup. */
    void setRendererLayout(TerminalLayout layout) {
        if (layout == null) {
            return;
        }
        synchronized (this) {
            mRendererLayout = layout;
            if (mWorkerHandler == null) {
                return;
            }
            if (mWorkerHandler.hasMessages(MSG_SET_RENDERER_LAYOUT)) {
                mWorkerHandler.removeMessages(MSG_SET_RENDERER_LAYOUT);
            }
            mWorkerHandler.obtainMessage(MSG_SET_RENDERER_LAYOUT, layout).sendToTarget();
        }
    }

    /** S2: publish a new font descriptor set without blocking the UI on worker startup. */
    void setRendererFonts(TerminalFontSet fontSet) {
        if (fontSet == null) {
            return;
        }
        synchronized (this) {
            mRendererFontSet = fontSet;
            if (mWorkerHandler == null) {
                return;
            }
            if (mWorkerHandler.hasMessages(MSG_SET_RENDERER_FONTS)) {
                mWorkerHandler.removeMessages(MSG_SET_RENDERER_FONTS);
            }
            mWorkerHandler.obtainMessage(MSG_SET_RENDERER_FONTS, fontSet).sendToTarget();
        }
    }

    /** S3: publish the view-level renderer config without blocking on worker startup. */
    void setRendererConfig(TerminalRendererConfig config) {
        if (config == null) {
            return;
        }
        synchronized (this) {
            mRendererConfig = config;
            if (mWorkerHandler == null) {
                return;
            }
            if (mWorkerHandler.hasMessages(MSG_SET_RENDERER_CONFIG)) {
                mWorkerHandler.removeMessages(MSG_SET_RENDERER_CONFIG);
            }
            mWorkerHandler.obtainMessage(MSG_SET_RENDERER_CONFIG, config).sendToTarget();
        }
    }

    /** S3: pause/resume frame publication and animation ticks with view visibility. */
    void setRendererVisible(boolean visible) {
        synchronized (this) {
            mRendererVisible = visible;
            if (mWorkerHandler == null) {
                return;
            }
            if (mWorkerHandler.hasMessages(MSG_SET_RENDERER_VISIBLE)) {
                mWorkerHandler.removeMessages(MSG_SET_RENDERER_VISIBLE);
            }
            mWorkerHandler.obtainMessage(MSG_SET_RENDERER_VISIBLE, visible ? 1 : 0, 0).sendToTarget();
        }
    }

    void sendInput(TerminalInputItem[] items) {
        sendWorkerMessage(MSG_INPUT, items);
    }

    private interface WorkerOperation<T> {
        T run();
    }

    private interface IntWorkerOperation {
        int run();
    }

    @Nullable
    private Handler workerHandlerForFuture(TerminalFuture<?> future) {
        Handler handler = getWorkerHandler();
        if (handler == null) {
            future.completeExceptionally(new IllegalStateException("Terminal worker is stopped"));
        }
        return handler;
    }

    /**
     * Run {@code operation} on the worker and complete the returned future with its result. A
     * stopped worker or a rejected post fails the future instead of leaving it pending.
     */
    private <T> TerminalFuture<T> postOnWorker(@NonNull WorkerOperation<T> operation) {
        TerminalFuture<T> future = new TerminalFuture<>();
        Handler handler = workerHandlerForFuture(future);
        if (handler == null) {
            return future;
        }
        boolean queued = handler.post(() -> {
            try {
                future.complete(operation.run());
            } catch (RuntimeException error) {
                future.completeExceptionally(error);
            }
        });
        if (!queued) {
            future.completeExceptionally(new IllegalStateException("Terminal worker is stopped"));
        }
        return future;
    }

    TerminalFuture<byte[]> encodeInputSequence(TerminalInputItem[] items) {
        return postOnWorker(() -> {
            boolean appendedOutput = appendQueuedOutputBeforeInput();
            try {
                byte[] bytes = encodeInput(items, mContent.isCursorKeysApplicationMode(),
                    mContent.isKeypadApplicationMode(), mContent.getKittyKeyboardFlags(),
                    mContent.isKittyKeyboardExplicit());
                return bytes == null ? new byte[0] : bytes;
            } finally {
                publishPredrainedOutput(appendedOutput);
            }
        });
    }

    void sendMouseEvent(GhosttyMouseEvent event) {
        sendWorkerMessage(MSG_MOUSE_EVENT, event);
    }

    void sendPromptClick(int column, int externalRow) {
        sendWorkerMessage(MSG_PROMPT_CLICK, column, externalRow);
    }

    // --- Selection requests (worker-thread state machine) ---

    private void sendSelectionRequest(int what, boolean replacePending,
                                      @Nullable Object request) {
        Handler handler = getWorkerHandler();
        if (handler == null) {
            return;
        }
        if (replacePending) {
            handler.removeMessages(what);
        }
        handler.obtainMessage(what, request).sendToTarget();
    }

    void selectionPress(int column, int externalRow, double xpos, double ypos,
                        boolean hasTime, long timeNanos, double maxDistance, long repeatInterval,
                        int behavior0, int behavior1, int behavior2) {
        sendSelectionRequest(MSG_SELECTION_PRESS, false, new SelectionPressRequest(
            mSelectionGeneration.get(), column, externalRow, xpos, ypos, hasTime, timeNanos,
            maxDistance, repeatInterval, behavior0, behavior1, behavior2));
    }

    void selectionDrag(int column, int externalRow, double xpos, double ypos, boolean rectangle,
                       int columns, int cellWidth, int paddingLeft, int screenHeight) {
        sendSelectionRequest(MSG_SELECTION_DRAG, true, new SelectionDragRequest(
            mSelectionGeneration.get(), column, externalRow, xpos, ypos, rectangle,
            columns, cellWidth, paddingLeft, screenHeight));
    }

    void selectionAutoscrollTick(int viewportX, int viewportY, double xpos, double ypos,
                                 boolean rectangle, int columns, int cellWidth,
                                 int paddingLeft, int screenHeight) {
        sendSelectionRequest(MSG_SELECTION_AUTOSCROLL_TICK, true, new SelectionAutoscrollRequest(
            mSelectionGeneration.get(), viewportX, viewportY, xpos, ypos, rectangle,
            columns, cellWidth, paddingLeft, screenHeight));
    }

    void selectionRelease(boolean hasPin, int column, int externalRow) {
        sendSelectionRequest(MSG_SELECTION_RELEASE, false, new SelectionReleaseRequest(
            mSelectionGeneration.get(), hasPin, column, externalRow));
    }

    void selectionClear() {
        sendSelectionRequest(MSG_SELECTION_CLEAR, false, null);
    }

    void selectionResetGesture() {
        sendSelectionRequest(MSG_SELECTION_RESET_GESTURE, false, null);
    }

    void selectionMoveEndpoint(int which, int column, int externalRow, int edge) {
        final int what = which == GhosttyNative.SELECTION_ENDPOINT_END
            ? MSG_SELECTION_MOVE_ENDPOINT_END : MSG_SELECTION_MOVE_ENDPOINT;
        sendSelectionRequest(what, true, new SelectionEndpointRequest(
            mSelectionGeneration.get(), which, column, externalRow, edge));
    }

    TerminalFuture<String> requestSelectionText(int flags) {
        TerminalFuture<String> future = new TerminalFuture<>();
        Handler handler = workerHandlerForFuture(future);
        if (handler == null) {
            return future;
        }
        mPendingSelectionCopies.add(future);
        future.whenComplete((result, error) -> mPendingSelectionCopies.remove(future));
        handler.obtainMessage(MSG_SELECTION_COPY, flags, 0, future).sendToTarget();
        return future;
    }

    void clearSelectionOnTyping() {
        sendWorkerMessage(MSG_SELECTION_CLEAR_ON_TYPING);
    }

    /** Called from the UI thread when geometry changed synchronously in native content. */
    TerminalFuture<Integer> scrollToPrompt(int delta) {
        return postScrollOperation(() -> handleScrollToPrompt(delta));
    }

    /**
     * Routes a scroll through the live terminal state and reports which route it chose. The
     * session does not take the worker's absolute top row here: the view still owns output
     * compensation, so the result tells it only whether the scroll became mouse input, alternate
     * buffer keys, or a transcript movement.
     */
    TerminalFuture<Integer> sendScrollEventAwaitingRoute(GhosttyScrollEvent event) {
        return postScrollOperation(() -> handleScrollEvent(event));
    }

    private TerminalFuture<Integer> postScrollOperation(@NonNull IntWorkerOperation operation) {
        return postOnWorker(operation::run);
    }

    void sendTerminalFocus(boolean focused) {
        sendWorkerMessage(MSG_FOCUS_EVENT, focused ? 1 : 0, 0);
    }

    void setCursorBlinkingEnabled(boolean enabled) {
        replaceWorkerMessage(MSG_SET_CURSOR_BLINKING_ENABLED, enabled ? 1 : 0, 0);
    }

    void setCursorBlinkState(boolean visible) {
        replaceWorkerMessage(MSG_SET_CURSOR_BLINK_STATE, visible ? 1 : 0, 0);
    }

    void setDefaultCursorStyle(int style) {
        replaceWorkerMessage(MSG_SET_DEFAULT_CURSOR_STYLE, style, 0);
    }

    void setDefaultCursorBlink(boolean enabled) {
        replaceWorkerMessage(MSG_SET_DEFAULT_CURSOR_BLINK, enabled ? 1 : 0, 0);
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
     * Releases every worker-owned buffer and queued message exactly once. Called
     * after the worker loop exits (or when shutdown is requested before the thread started),
     * so a closed terminal session does not retain its staging buffers, payloads or messages.
     */
    private void releaseWorkerResources() {
        mShutdownRequested = true;
        if (!mResourcesReleased.compareAndSet(false, true)) {
            return;
        }
        mPublishedLiveState = TerminalLiveState.empty();
        mPublishedViewportLinks.release();
        mPublishedPromptMarks = PromptMarksSnapshot.empty();
        mPromptRowsScratch = EMPTY_INTS;
        mPromptRows = EMPTY_INTS;
        mPromptMarksSnapshotRows = EMPTY_INTS;
        mPromptMarksSnapshot = PromptMarksSnapshot.empty();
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
            for (TerminalFuture<String> future : mPendingSelectionCopies.toArray(new TerminalFuture[0])) {
                future.completeExceptionally(stopped);
            }
            mPendingSelectionCopies.clear();
        }
    }

    void appendDirect(byte[] data) {
        sendWorkerMessage(MSG_APPEND_DIRECT, data);
    }

    public void onNativeSshOutput(byte[] data) {
        if (data == null || data.length == 0 || mSshShellHandle == 0L) {
            return;
        }
        sendWorkerMessage(MSG_APPEND_DIRECT, data);
    }

    public void onNativeSshClosed() {
        long sshShellHandle = mSshShellHandle;
        if (sshShellHandle != 0L) {
            postShellEnd(readShellEnd(sshShellHandle));
        }
    }

    void requestFullFrameRefresh() {
        sendWorkerMessageIfAbsent(MSG_REQUEST_FULL_FRAME_REFRESH);
    }

    /**
     * Cold-path notice from the native scene thread that a frame was dropped or overflowed.
     * Coalesced and delayed by one frame interval; the native presenter bounds consecutive
     * notifications until a successful publish so a persistent overflow cannot spin.
     */
    void requestSceneRetry() {
        Handler handler = getWorkerHandler();
        if (handler == null || handler.hasMessages(MSG_SCENE_DROP_RETRY)) {
            return;
        }
        handler.sendEmptyMessageDelayed(MSG_SCENE_DROP_RETRY, FRAME_INTERVAL_MILLIS);
    }

    /** Re-send one image generation that the Java payload store can no longer provide. */
    void invalidateImagePayload(int imageId, long generation) {
        sendWorkerMessage(MSG_INVALIDATE_IMAGE_PAYLOAD, imageId, 0, generation);
    }

    /** Drop every sent-image record and publish a frame that carries all visible payloads. */
    void resetImagePayloads() {
        sendWorkerMessage(MSG_RESET_IMAGE_PAYLOADS);
    }

    /** Enable or pause the Kitty animation timer; paused terminals do no animation work. */
    void setImageAnimationEnabled(boolean enabled) {
        replaceWorkerMessage(MSG_SET_IMAGE_ANIMATION_ENABLED, enabled ? 1 : 0, 0);
    }

    /**
     * Lock held by the UI thread across a synchronous content mutation. Frame builds take it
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

    private <T> TerminalFuture<T> requestOnWorker(int what) {
        TerminalFuture<T> future = new TerminalFuture<>();
        Handler handler = workerHandlerForFuture(future);
        if (handler != null) {
            handler.obtainMessage(what, future).sendToTarget();
        }
        return future;
    }

    TerminalFuture<byte[]> captureStateSnapshot() {
        return requestOnWorker(MSG_CAPTURE_STATE_SNAPSHOT);
    }

    TerminalFuture<Void> restoreStateSnapshot(byte[] snapshot) {
        TerminalFuture<Void> future = new TerminalFuture<>();
        if (snapshot == null || snapshot.length == 0) {
            future.completeExceptionally(new IllegalArgumentException("snapshot must not be empty"));
            return future;
        }
        Handler handler = workerHandlerForFuture(future);
        if (handler == null) {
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

    /** Immutable lightweight state of the last worker publication. */
    TerminalLiveState getPublishedLiveState() {
        return mPublishedLiveState;
    }

    ViewportLinkSnapshot getPublishedViewportLinks() {
        return mPublishedViewportLinks;
    }

    PromptMarksSnapshot getPublishedPromptMarks() {
        return mPublishedPromptMarks;
    }

    /** Re-deliver the current publication to the main thread without rebuilding a scene. */
    void requestFrameReplay() {
        postFrameAvailableToMainThread();
    }

    private void postFrameAvailableToMainThread() {
        mMainThreadHandler.post(mSession::notifyFrameAvailable);
    }

    /** Background colour of the most recently published frame, for host chrome. */
    int getLastPublishedBackgroundColor() {
        return mPublishedLiveState.palette[TextStyle.COLOR_INDEX_BACKGROUND];
    }

    private void handleAppend() {
        final long deadline = SystemClock.uptimeMillis() + MAX_APPEND_TIME_MILLIS;
        final boolean changed = drainQueue(MAX_APPEND_BYTES_PER_SLICE, deadline) > 0;

        int queuedBytes = mQueue.available();
        mAppendMessageQueued.set(false);
        if (queuedBytes > 0) {
            onOutputAvailable();
        }

        if (!changed) {
            return;
        }

        addPendingFrameReason(REASON_APPEND);
        scheduleFrameBuild();
    }

    /**
     * Append queued PTY bytes until {@code maxBytes} or {@code deadlineMillis} is reached.
     * A zero deadline means no time limit; the input path takes it so it never reads the clock.
     */
    private int drainQueue(int maxBytes, long deadlineMillis) {
        int bytesProcessed = 0;
        while (bytesProcessed < maxBytes
                && (deadlineMillis == 0L || SystemClock.uptimeMillis() < deadlineMillis)) {
            int read = mQueue.read(mReadBuffer, false);
            if (read <= 0) {
                break;
            }

            appendToNative(mReadBuffer, 0, read);
            bytesProcessed += read;
        }
        return bytesProcessed;
    }

    private void appendToNative(byte[] buffer, int offset, int length) {
        mOsc99Scanner.feed(buffer, offset, length);
        int previousTranscriptRows = mSession.mLastKnownGhosttyTranscriptRows;
        long previousSelectionRevision = mContent.selectionRevision();
        int appendResult = mContent.append(buffer, offset, length);
        if (mContent.selectionRevision() != previousSelectionRevision) {
            addPendingFrameReason(REASON_SELECTION);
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
        long previousCommandGeneration = mSession.mGhosttyLastCommandGeneration;
        long previousStartGeneration = mSession.mGhosttyCommandStartGeneration;
        mSession.syncGhosttyContentState(mContent);
        int modeBits = mContent.getModeBits();
        mSession.mGhosttyModeBits = modeBits;
        mSession.mGhosttyKittyKeyboardFlags = mContent.getKittyKeyboardFlags();
        mSession.mGhosttyKittyKeyboardExplicit = mContent.isKittyKeyboardExplicit();
        mSession.mGhosttyAlternateBufferActive = mContent.isAlternateBufferActive();
        mSession.mGhosttyReverseVideo = mContent.isReverseVideo();
        final boolean cursorVisible = mSession.mGhosttyCursorVisible;
        long commandGeneration = mSession.mGhosttyLastCommandGeneration;
        if (commandGeneration < previousCommandGeneration) {
            mSession.mGhosttyCommandDispatchEpoch++;
        }
        mSession.mGhosttyLastCommandHadStart = mContent.getLastCommandHadStart();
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
        if (cursorVisible != previousCursorVisible) {
            // DECSET/DECRST 25 must start or stop the host blinker on the main thread.
            mMainThreadHandler.post(() -> mSession.dispatchTerminalCursorStateChange(cursorVisible));
        }
        boolean synchronizedOutputSet =
            (modeBits & GhosttyNative.MODE_SYNCHRONIZED_OUTPUT) != 0
                && mContent.takeSynchronizedOutputSet();
        updateSynchronizedOutputHold(previousModeBits, modeBits, synchronizedOutputSet);
    }

    private void handleRendererLayout(TerminalLayout layout) {
        if (layout == null) {
            return;
        }
        synchronized (this) {
            mRendererLayout = layout;
        }
        int result = mContent.setRendererLayout(layout);
        if (result != 0) {
            GhosttyLog.warn("nativeSetLayout failed result=" + result
                + " generation=" + layout.generation);
        }
        if (result == 0) {
            scheduleFrameBuild();
        }
        applyRendererFontsIfNeeded();
        if (result == 0) {
            maybeAttachScene();
        }
    }

    private void handleRendererConfig(TerminalRendererConfig config) {
        if (config == null) {
            return;
        }
        synchronized (this) {
            mRendererConfig = config;
        }
        int result = mContent.setRendererConfig(config.configGeneration, config.backgroundAlpha);
        if (result != 0) {
            GhosttyLog.warn("nativeSetRendererConfig failed result=" + result
                + " generation=" + config.configGeneration + " alpha=" + config.backgroundAlpha);
            return;
        }
        scheduleFrameBuild();
    }

    private void handleRendererVisible(boolean visible) {
        synchronized (this) {
            mRendererVisible = visible;
        }
        if (!visible) {
            cancelAnimationTick();
            mContent.setPaused(true);
            return;
        }
        mContent.setPaused(false);
        mContent.requestFullFrameRefresh();
        scheduleFrameBuild();
        if (mImageAnimationEnabled) {
            scheduleAnimationTick(0L);
        }
    }

    private void handleRendererFonts(TerminalFontSet fontSet) {
        if (fontSet == null) {
            return;
        }
        synchronized (this) {
            mRendererFontSet = fontSet;
        }
        applyRendererFontsIfNeeded();
    }

    private void applyRendererFontsIfNeeded() {
        final TerminalLayout layout;
        final TerminalFontSet fontSet;
        synchronized (this) {
            layout = mRendererLayout;
            fontSet = mRendererFontSet;
        }
        if (layout == null || fontSet == null) {
            return;
        }
        if (fontSet == mAppliedRendererFontSet) {
            // setRendererLayout already resized the open faces when textSizePx changed.
            mAppliedRendererFontPixelSize = layout.textSizePx;
            return;
        }
        int result = mContent.setRendererFonts(fontSet, layout.textSizePx);
        if (result == 0) {
            mAppliedRendererFontSet = fontSet;
            mAppliedRendererFontPixelSize = layout.textSizePx;
            scheduleFrameBuild();
            maybeAttachScene();
        } else {
            GhosttyLog.warn("nativeSetFonts failed result=" + result
                + " count=" + fontSet.size() + " pixelSize=" + layout.textSizePx);
        }
    }

    /**
     * S4: attach the scene presenter once the native layout and fonts are published, and
     * re-attach with fresh direct buffers whenever the terminal grid size changes.
     */
    private void maybeAttachScene() {
        if (mSceneUnsupported) {
            return;
        }
        final TerminalLayout layout;
        final TerminalFontSet appliedFonts;
        synchronized (this) {
            layout = mRendererLayout;
            appliedFonts = mAppliedRendererFontSet;
        }
        if (layout == null || appliedFonts == null || layout.columns <= 0 || layout.rows <= 0) {
            clearSceneAttachmentOnWorker("layout or fonts unavailable");
            return;
        }
        if (mSceneAttached && mSceneColumns == layout.columns && mSceneRows == layout.rows) {
            return;
        }
        ByteBuffer[] buffers = createSceneBuffers(layout.columns, layout.rows);
        int result;
        try {
            result = mContent.attachScene(buffers);
        } catch (UnsatisfiedLinkError error) {
            mSceneUnsupported = true;
            GhosttyLog.warn("native scene entry points unavailable");
            clearSceneAttachmentOnWorker("scene entry points unavailable");
            return;
        } catch (RuntimeException error) {
            GhosttyLog.warn("scene attach failed", error);
            clearSceneAttachmentOnWorker("scene attach exception");
            return;
        }
        if (result == 0) {
            mSceneAttached = true;
            mSceneColumns = layout.columns;
            mSceneRows = layout.rows;
            scheduleFrameBuild();
            GhosttyLog.debug("Attached CanvasScene buffers columns=" + layout.columns
                + " rows=" + layout.rows + " slotBytes=" + buffers[0].capacity());
        } else {
            GhosttyLog.warn("nativeSceneAttach failed result=" + result
                + " columns=" + layout.columns + " rows=" + layout.rows);
            clearSceneAttachmentOnWorker("attach failed result=" + result);
        }
    }

    /**
     * Drop the worker-side scene attachment and request a fresh attachment on the next frame.
     */
    private void clearSceneAttachmentOnWorker(String reason) {
        final boolean wasAttached = mSceneAttached;
        mSceneAttached = false;
        mSceneColumns = -1;
        mSceneRows = -1;
        try {
            mContent.detachScene();
        } catch (RuntimeException | UnsatisfiedLinkError error) {
            GhosttyLog.warn("scene detach failed after " + reason, error);
        }
        if (wasAttached) {
            GhosttyLog.debug("Detached CanvasScene buffers reason=" + reason);
            scheduleFrameBuild();
        }
    }

    private static ByteBuffer[] createSceneBuffers(int columns, int rows) {
        final long cells = Math.min((long) columns * rows, 1_000_000L);
        final long fillCapacity = Math.max(256L, cells * 8L + 256L);
        final long glyphCapacity = Math.max(512L, cells * 8L + 512L);
        final long imageCapacity = Math.max(256L, cells + 256L);
        final long clipCapacity = 64L;
        final long tileCapacity = Math.max(64L, rows + 64L);
        final long totalBytes = 104L
            + fillCapacity * 24L
            + glyphCapacity * 44L
            + imageCapacity * 48L
            + clipCapacity * 16L
            + tileCapacity * 32L;
        final long maxSlotBytes = 32L * 1024L * 1024L;
        final int slotBytes = (int) Math.min(maxSlotBytes,
            Math.max(512L * 1024L, totalBytes));
        ByteBuffer[] buffers = new ByteBuffer[3];
        for (int i = 0; i < buffers.length; i++) {
            buffers[i] = ByteBuffer.allocateDirect(slotBytes).order(ByteOrder.nativeOrder());
        }
        return buffers;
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

            addPendingFrameReason(REASON_RESIZE);
            long previousSelectionRevision = mContent.selectionRevision();
            mContent.resize(columns, rows, cellWidthPixels, cellHeightPixels);
            if (mContent.selectionRevision() != previousSelectionRevision) {
                addPendingFrameReason(REASON_SELECTION);
            }
            mCurrentTopRow = mContent.getViewportTopRow();
            mCurrentCellWidthPixels = cellWidthPixels;
            mCurrentCellHeightPixels = cellHeightPixels;
        }

        mContent.requestFullFrameRefresh();
        updateCachedState();
        mPromptRowsDirty = true;
        scheduleFrameBuild();
    }

    private void handleReset() {
        addPendingFrameReason(REASON_RESET);
        long previousSelectionRevision = mContent.selectionRevision();
        mOsc99Scanner.reset();
        mContent.reset();
        if (mContent.selectionRevision() != previousSelectionRevision) {
            addPendingFrameReason(REASON_SELECTION);
        }
        mSelectionGeneration.incrementAndGet();
        mCurrentTopRow = 0;
        mSession.invalidateGhosttyImageState();
        cancelAnimationTick();
        mContent.applyColorScheme(TerminalColors.COLOR_SCHEME.mDefaultColors);
        mContent.requestFullFrameRefresh();
        updateCachedState();
        long resetEpoch = mSession.mGhosttyCommandDispatchEpoch;
        long resetStartGeneration = mSession.mGhosttyCommandStartGeneration;
        mMainThreadHandler.post(() -> mSession.dispatchCommandReset(
            resetEpoch, resetStartGeneration));
        invalidatePromptMarks(false);
        handleProgressUpdate();
        handleProgramStatusUpdate();
        buildAndPublishSceneFrame();
        mMainThreadHandler.post(mSession::onColorsChanged);
    }

    private void handleApplyColorScheme(int[] colors) {
        addPendingFrameReason(REASON_COLOR_SCHEME);
        mContent.applyColorScheme(colors);
        // Re-reading the scheme resets the OSC 12 cursor override on the native side, so refresh
        // the cached render state before the UI can read it.
        updateCachedState();
        mContent.requestFullFrameRefresh();
        buildAndPublishSceneFrame();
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
        addPendingFrameReason(REASON_VIEWPORT_SCROLL);
        if (selectionChanged) {
            addPendingFrameReason(REASON_SELECTION);
        }
        if ((mPendingFrameReasonFlags.get()
                & ~(REASON_VIEWPORT_SCROLL | REASON_SELECTION)) == 0) {
            buildAndPublishSceneFrame();
        } else {
            scheduleFrameBuild();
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
        return drainQueue(mQueue.available(), 0L) > 0;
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
            mSession.writeFromWorker(scrollInput, 0, scrollInput.length);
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
            addPendingFrameReason(REASON_VIEWPORT_SCROLL);
        }
        if (selectionChanged) {
            addPendingFrameReason(REASON_SELECTION);
        }
        int pending = mPendingFrameReasonFlags.get();
        if (pending != 0) {
            if ((pending & ~(REASON_VIEWPORT_SCROLL | REASON_SELECTION)) == 0
                    && (pending & (REASON_VIEWPORT_SCROLL | REASON_SELECTION)) != 0) {
                buildAndPublishSceneFrame();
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
                mSession.writeFromWorker(bytes, 0, bytes.length);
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
        // Focus changes the cursor shape even when the program does not request DECSET 1004
        // reports and no output was queued, so always republish metadata/frame for the scene.
        if (result >= 0) {
            if (appendedOutput) {
                addPendingFrameReason(REASON_APPEND);
            }
            publishCursorBlinkChange();
        } else {
            publishPredrainedOutput(appendedOutput);
        }
    }

    private void publishPredrainedOutput(boolean appendedOutput) {
        if (appendedOutput) {
            addPendingFrameReason(REASON_APPEND);
        }
        if (mPendingFrameReasonFlags.get() == 0) {
            return;
        }
        scheduleFrameBuild();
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
        // Always consume the native values so they cannot become stale if notifications are
        // re-enabled later, but do not post anything while they are ignored.
        String title = mContent.consumePendingNotificationTitle();
        String body = mContent.consumePendingNotificationBody();
        if (mSession.isOsc99NotificationsSuppressed() || title == null && body == null) {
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
        replaceWorkerMessageDelayed(MSG_PROGRESS_TIMEOUT, Long.valueOf(generation),
            PROGRESS_TIMEOUT_MILLIS);
    }

    private void cancelProgressTimeout() {
        removeWorkerMessages(MSG_PROGRESS_TIMEOUT);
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

    private void handleRequestFullFrameRefresh() {
        GhosttyLog.debug("Forcing full Ghostty scene refresh session=" + mSession.mHandle);
        requestFullFrameRefreshAndPublish();
    }

    private void requestFullFrameRefreshAndPublish() {
        mContent.requestFullFrameRefresh();
        buildAndPublishSceneFrame();
    }

    private void handleSceneDropRetry() {
        if (!isRendererVisible()) {
            return;
        }
        GhosttyLog.debug("Retrying full Ghostty scene after drop session=" + mSession.mHandle);
        mContent.requestFullFrameRefresh();
        buildAndPublishSceneFrame();
    }

    private void handleInvalidateImagePayload(int imageId, long generation) {
        mContent.invalidateImagePayload(imageId, generation);
        scheduleFrameBuild();
    }

    private void handleResetImagePayloads() {
        mContent.resetImagePayloads();
        scheduleFrameBuild();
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
        if (!isRendererVisible()) {
            return;
        }
        scheduleAnimationTick(0L);
    }

    /**
     * Advance the native Kitty animation clock and schedule the next tick from the delay Ghostty
     * returns. Only one tick message is ever pending: animation frames change image generations,
     * the payload path resends the new frame, and the normal publication gate decides whether a
     * scene goes out (synchronized output keeps intermediate frames back).
     */
    private void handleAnimationTick() {
        mAnimationTickScheduled = false;
        if (!mImageAnimationEnabled || !isRendererVisible()) {
            return;
        }
        final long delay = mContent.animationTick(SystemClock.uptimeMillis());
        if (delay < 0L) {
            return;
        }
        scheduleFrameBuild();
        scheduleAnimationTick(Math.max(MIN_ANIMATION_TICK_DELAY_MILLIS,
            Math.min(delay, MAX_ANIMATION_TICK_DELAY_MILLIS)));
    }

    private void scheduleAnimationTick(long delayMillis) {
        if (!mImageAnimationEnabled || !isRendererVisible()) {
            return;
        }
        if (replaceWorkerMessageDelayed(MSG_ANIMATION_TICK, Math.max(0L, delayMillis))) {
            mAnimationTickScheduled = true;
        }
    }

    private void cancelAnimationTick() {
        mAnimationTickScheduled = false;
        removeWorkerMessages(MSG_ANIMATION_TICK);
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
        replaceWorkerMessageDelayed(MSG_COMPRESS_SCROLLBACK, COMPRESSION_IDLE_MILLIS);
    }

    private void handleCompressScrollback() {
        if (!mCompressionSupported) {
            return;
        }
        long activity = mContent.getCompressionActivity();
        if (activity != mCompressionActivity) {
            mCompressionActivity = activity;
            mCompressionInProgress = false;
            sendWorkerMessageDelayed(MSG_COMPRESS_SCROLLBACK, COMPRESSION_IDLE_MILLIS);
            return;
        }

        if (!mCompressionInProgress) {
            mCompressionInProgress = true;
            mCompressionStartNanos = System.nanoTime();
        }
        int result = mContent.compressScrollback();
        if (result == GhosttyNative.COMPRESSION_RESULT_PENDING) {
            sendWorkerMessageDelayed(MSG_COMPRESS_SCROLLBACK, COMPRESSION_STEP_MILLIS);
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

    private void handleCaptureStateSnapshot(TerminalFuture<byte[]> future) {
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
            addPendingFrameReason(REASON_STATE_RESTORE);
            if (mContent.selectionRevision() != previousSelectionRevision) {
                addPendingFrameReason(REASON_SELECTION);
            }
            requestFullFrameRefreshAndPublish();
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
            mSession.writeFromWorker(mDrainBuffer, 0, written);
        }
    }

    private void scheduleFrameBuild() {
        long now = SystemClock.uptimeMillis();
        long delay = Math.max(0, (mLastFrameTime + FRAME_INTERVAL_MILLIS) - now);

        Handler handler = getWorkerHandler();
        if (handler == null) {
            return;
        }
        if (handler.hasMessages(MSG_BUILD_FRAME)) {
            mCoalescedBuildRequestCount++;
            handler.removeMessages(MSG_BUILD_FRAME);
        }
        if (delay == 0) {
            handler.sendEmptyMessage(MSG_BUILD_FRAME);
            return;
        }
        handler.sendEmptyMessageDelayed(MSG_BUILD_FRAME, delay);
    }

    private void scheduleFrameBuildDelayed(long delayMillis) {
        Handler handler = getWorkerHandler();
        if (handler == null) {
            return;
        }
        handler.removeMessages(MSG_BUILD_FRAME);
        handler.sendEmptyMessageDelayed(MSG_BUILD_FRAME, Math.max(1L, delayMillis));
    }

    private void resetPromptMarkedRange() {
        mPromptRowOffset = 0;
        mPromptTranscriptRows = mSession.mLastKnownGhosttyTranscriptRows;
        mPromptScreenRows = mContent.getRows();
    }

    private void invalidatePromptMarks(boolean refill) {
        mPromptRows = mEmptyPromptRows;
        resetPromptMarkedRange();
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
     * Refills the native prompt list at most once per frame build. Several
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
        resetPromptMarkedRange();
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

    /**
     * Prepare the native scene frame and publish only lightweight state for overlays and
     * selection handles. After P8 there is no Java snapshot fallback: a scene failure is
     * logged and retried on a bounded worker delay, never by a second renderer.
     */
    private void buildAndPublishSceneFrame() {
        if (!isRendererVisible()) {
            return;
        }
        // DECSET 2026: the renderer keeps the last published frame while the program redraws.
        if (isSynchronizedOutputHeld()) {
            return;
        }

        long contentRevision;
        synchronized (mContentRevisionLock) {
            contentRevision = mContentRevision;
        }

        if (!mSceneAttached) {
            GhosttyLog.warn("scene not attached; retrying session=" + mSession.mHandle);
            maybeAttachScene();
            scheduleFrameBuildDelayed(FRAME_INTERVAL_MILLIS);
            return;
        }

        int scenePrepareResult;
        try {
            scenePrepareResult = mContent.prepareSceneFrame();
        } catch (RuntimeException | UnsatisfiedLinkError error) {
            GhosttyLog.warn("scene prepare failed; retrying session=" + mSession.mHandle, error);
            scheduleFrameBuildDelayed(FRAME_INTERVAL_MILLIS);
            return;
        }
        if (scenePrepareResult == 1) {
            // The presenter still holds the previous frame. Wake it and retry after a frame
            // interval instead of busy-looping the worker.
            mContent.requestSceneFrame();
            scheduleFrameBuildDelayed(FRAME_INTERVAL_MILLIS);
            return;
        }
        if (scenePrepareResult < 0) {
            GhosttyLog.warn("scene prepare error result=" + scenePrepareResult
                + " session=" + mSession.mHandle + "; retrying");
            mContent.requestFullFrameRefresh();
            scheduleFrameBuildDelayed(FRAME_INTERVAL_MILLIS);
            return;
        }
        long buildStartNanos = SystemClock.elapsedRealtimeNanos();
        int liveBytes = mContent.fillLiveState(mLiveStateBuffer);
        TerminalLiveState liveState = TerminalLiveState.parse(mLiveStateBuffer, liveBytes);
        if (liveState == null) {
            GhosttyLog.warn("live state fill failed result=" + liveBytes
                + " session=" + mSession.mHandle + "; retrying");
            mContent.requestSceneFrame();
            scheduleFrameBuildDelayed(FRAME_INTERVAL_MILLIS);
            return;
        }
        ViewportLinkSnapshot links;
        if (mPendingFrameReasonFlags.get() == REASON_CURSOR_BLINK) {
            links = mPublishedViewportLinks;
        } else {
            int linkBytes = mContent.fillViewportLinks(mViewportLinkBuffer);
            ViewportLinkSnapshot parsed = ViewportLinkSnapshot.parse(mViewportLinkBuffer, linkBytes);
            if (parsed == null) {
                GhosttyLog.warn("viewport links fill failed result=" + linkBytes
                    + " session=" + mSession.mHandle);
                links = mPublishedViewportLinks;
            } else if (mPublishedViewportLinks.hasSameContent(parsed)) {
                links = mPublishedViewportLinks;
            } else {
                links = parsed;
            }
        }
        updatePromptMarksIfNeeded();
        PromptMarksSnapshot promptMarks = currentPromptMarksSnapshot();

        synchronized (mContentRevisionLock) {
            if (contentRevision != mContentRevision) {
                // A synchronous UI mutation replaced the backend content while this publication
                // was being built; release the prepared frame and rebuild from current content.
                mContent.requestSceneFrame();
                scheduleFrameBuild();
                return;
            }
            final long sequence = ++mPublishedFrameCount;
            liveState.frameSequence = sequence;
            links.setFrameSequence(sequence);
            mPublishedLiveState = liveState;
            mPublishedViewportLinks = links;
            mPublishedPromptMarks = promptMarks;
            mPendingFrameReasonFlags.set(0);
        }

        // Wake the native presenter only after the lightweight state belongs to this publication.
        mContent.requestSceneFrame();
        mLastFrameTime = SystemClock.uptimeMillis();
        if (mImageAnimationEnabled && !mAnimationTickScheduled) {
            scheduleAnimationTick(0L);
        }
        long buildDurationNanos = SystemClock.elapsedRealtimeNanos() - buildStartNanos;
        if (GhosttyLog.isEnabled() && buildDurationNanos >= SLOW_FRAME_BUILD_NANOS) {
            GhosttyLog.warn("Worker frame perf session=" + mSession.mHandle
                + " frame=" + mPublishedFrameCount
                + " buildMs=" + formatDurationMillis(buildDurationNanos));
        }
        postFrameAvailableToMainThread();
    }

    void setTopRow(int topRow) {
        sendWorkerMessage(MSG_VIEWPORT_SCROLL, topRow, 0);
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

    // --- Selection handlers (worker thread only) ---

    private boolean selectionGenerationMatches(long generation) {
        return generation == mSelectionGeneration.get();
    }

    private void publishSelectionUpdate(boolean selectionChanged, boolean viewportChanged,
                                        boolean appendedOutput) {
        if (appendedOutput) {
            addPendingFrameReason(REASON_APPEND);
        }
        if (viewportChanged) {
            addPendingFrameReason(REASON_VIEWPORT_SCROLL);
        }
        if (selectionChanged) {
            addPendingFrameReason(REASON_SELECTION);
        }
        if (mPendingFrameReasonFlags.get() == 0) {
            return;
        }
        buildAndPublishSceneFrame();
    }

    /** A native selection mutation run by one of the worker-thread request helpers. */
    private interface SelectionMutation {
        void run();
    }

    private void logSelectionRequestFailure(int result, String action, int column, int externalRow) {
        if (result < 0) {
            GhosttyLog.error("Ghostty selection " + action + " failed session=" + mSession.mHandle
                + " column=" + column + " row=" + externalRow + " result=" + result);
        }
    }

    /**
     * Run a generation-guarded selection mutation and publish the resulting frame reasons.
     * The viewport is compared only when the mutation can scroll the buffer.
     */
    private void runSelectionRequest(long generation, boolean syncViewport,
                                     SelectionMutation mutation) {
        boolean appended = appendQueuedOutputBeforeInput();
        boolean changed = false;
        boolean viewportChanged = false;
        if (selectionGenerationMatches(generation)) {
            final long before = mContent.selectionRevision();
            final int previousTopRow = mCurrentTopRow;
            mutation.run();
            changed = mContent.selectionRevision() != before;
            if (syncViewport) {
                viewportChanged = syncSelectionViewport(previousTopRow);
            }
        }
        publishSelectionUpdate(changed, viewportChanged, appended);
    }

    /** Run an unguarded selection mutation and publish the resulting frame reasons. */
    private void runSelectionMutation(SelectionMutation mutation) {
        final boolean appended = appendQueuedOutputBeforeInput();
        final long before = mContent.selectionRevision();
        mutation.run();
        final boolean changed = mContent.selectionRevision() != before;
        publishSelectionUpdate(changed, false, appended);
    }

    private void handleSelectionPress(SelectionPressRequest request) {
        runSelectionRequest(request.generation, false, () -> {
            final int result = mContent.selectionPress(request.column, request.externalRow,
                request.xpos, request.ypos, request.hasTime, request.timeNanos,
                request.maxDistance, request.repeatInterval,
                request.behavior0, request.behavior1, request.behavior2);
            logSelectionRequestFailure(result, "press", request.column, request.externalRow);
        });
    }

    private void handleSelectionDrag(SelectionDragRequest request) {
        runSelectionRequest(request.generation, false, () -> {
            final int result = mContent.selectionDrag(request.column, request.externalRow,
                request.xpos, request.ypos, request.rectangle, request.columns,
                request.cellWidth, request.paddingLeft, request.screenHeight);
            logSelectionRequestFailure(result, "drag", request.column, request.externalRow);
        });
    }

    private boolean syncSelectionViewport(int previousTopRow) {
        final int updatedTopRow = mContent.getViewportTopRow();
        if (updatedTopRow == previousTopRow) {
            return false;
        }
        mCurrentTopRow = updatedTopRow;
        return true;
    }

    private void handleSelectionAutoscrollTick(SelectionAutoscrollRequest request) {
        runSelectionRequest(request.generation, true, () -> {
            final int result = mContent.selectionAutoscrollTick(request.viewportX,
                request.viewportY, request.xpos, request.ypos, request.rectangle,
                request.columns, request.cellWidth, request.paddingLeft, request.screenHeight);
            if (result < 0) {
                GhosttyLog.error("Ghostty selection autoscroll failed session=" + mSession.mHandle
                    + " result=" + result);
            }
        });
    }

    private void handleSelectionRelease(SelectionReleaseRequest request) {
        runSelectionRequest(request.generation, false,
            () -> mContent.selectionRelease(request.hasPin, request.column, request.externalRow));
    }

    private void handleSelectionClear() {
        runSelectionMutation(mContent::selectionClear);
    }

    private void handleSelectionResetGesture() {
        runSelectionMutation(mContent::selectionResetGesture);
    }

    private void handleSelectionMoveEndpoint(SelectionEndpointRequest request) {
        runSelectionRequest(request.generation, true, () -> {
            final int result = mContent.selectionSetEndpoint(request.which, request.column,
                request.externalRow, request.edge);
            if (result < 0) {
                GhosttyLog.error("Ghostty selection endpoint failed session=" + mSession.mHandle
                    + " which=" + request.which + " column=" + request.column
                    + " row=" + request.externalRow + " result=" + result);
            }
        });
    }

    private void handleSelectionCopy(int flags, TerminalFuture<String> future) {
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
        runSelectionMutation(mContent::selectionClear);
    }

    private void publishCursorBlinkChange() {
        addPendingFrameReason(REASON_CURSOR_BLINK);
        scheduleFrameBuild();
    }

    private void handleSetDefaultCursorStyle(int style) {
        mContent.setDefaultCursorStyle(style);
        updateCachedState();
        mContent.requestFullFrameRefresh();
        buildAndPublishSceneFrame();
    }

    private void handleSetDefaultCursorBlink(boolean enabled) {
        mContent.setDefaultCursorBlink(enabled);
        updateCachedState();
        mContent.requestFullFrameRefresh();
        buildAndPublishSceneFrame();
    }

    private synchronized boolean isRendererVisible() {
        return mRendererVisible;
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
        replaceWorkerMessageDelayed(MSG_SYNC_OUTPUT_TIMEOUT, SYNC_OUTPUT_TIMEOUT_MILLIS);
    }

    private void cancelSynchronizedOutputTimeout() {
        removeWorkerMessages(MSG_SYNC_OUTPUT_TIMEOUT);
    }

    /** Ghostty's syncResetCallback: release a hold the program never released. */
    private void handleSynchronizedOutputTimeout() {
        if (!isSynchronizedOutputHeld()) {
            return;
        }

        mContent.clearSynchronizedOutput();
        updateCachedState();
        buildAndPublishSceneFrame();
    }

    private static String formatDurationMillis(long durationNanos) {
        return Double.toString(durationNanos / 1_000_000.0d);
    }

    private static class SelectionRequest {
        final long generation;
        final double xpos;
        final double ypos;

        SelectionRequest(long generation, double xpos, double ypos) {
            this.generation = generation;
            this.xpos = xpos;
            this.ypos = ypos;
        }
    }

    private static class SelectionGridRequest extends SelectionRequest {
        final boolean rectangle;
        final int columns;
        final int cellWidth;
        final int paddingLeft;
        final int screenHeight;

        SelectionGridRequest(long generation, double xpos, double ypos, boolean rectangle,
                             int columns, int cellWidth, int paddingLeft, int screenHeight) {
            super(generation, xpos, ypos);
            this.rectangle = rectangle;
            this.columns = columns;
            this.cellWidth = cellWidth;
            this.paddingLeft = paddingLeft;
            this.screenHeight = screenHeight;
        }
    }

    private static final class SelectionPressRequest extends SelectionRequest {
        final int column;
        final int externalRow;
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
            super(generation, xpos, ypos);
            this.column = column;
            this.externalRow = externalRow;
            this.hasTime = hasTime;
            this.timeNanos = timeNanos;
            this.maxDistance = maxDistance;
            this.repeatInterval = repeatInterval;
            this.behavior0 = behavior0;
            this.behavior1 = behavior1;
            this.behavior2 = behavior2;
        }
    }

    private static final class SelectionDragRequest extends SelectionGridRequest {
        final int column;
        final int externalRow;

        SelectionDragRequest(long generation, int column, int externalRow, double xpos, double ypos,
                             boolean rectangle, int columns, int cellWidth, int paddingLeft,
                             int screenHeight) {
            super(generation, xpos, ypos, rectangle, columns, cellWidth, paddingLeft, screenHeight);
            this.column = column;
            this.externalRow = externalRow;
        }
    }

    private static final class SelectionAutoscrollRequest extends SelectionGridRequest {
        final int viewportX;
        final int viewportY;

        SelectionAutoscrollRequest(long generation, int viewportX, int viewportY, double xpos,
                                   double ypos, boolean rectangle, int columns, int cellWidth,
                                   int paddingLeft, int screenHeight) {
            super(generation, xpos, ypos, rectangle, columns, cellWidth, paddingLeft, screenHeight);
            this.viewportX = viewportX;
            this.viewportY = viewportY;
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
        final TerminalFuture<Void> future;

        StateSnapshotRestore(byte[] snapshot, TerminalFuture<Void> future) {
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
                    addPendingFrameReason(REASON_APPEND_DIRECT);
                    scheduleFrameBuild();
                    break;
                case MSG_BUILD_FRAME:
                    buildAndPublishSceneFrame();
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
                case MSG_REQUEST_FULL_FRAME_REFRESH:
                    handleRequestFullFrameRefresh();
                    break;
                case MSG_SCENE_DROP_RETRY:
                    handleSceneDropRetry();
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
                case MSG_SET_RENDERER_LAYOUT:
                    handleRendererLayout((TerminalLayout) msg.obj);
                    break;
                case MSG_SET_RENDERER_FONTS:
                    handleRendererFonts((TerminalFontSet) msg.obj);
                    break;
                case MSG_SET_RENDERER_CONFIG:
                    handleRendererConfig((TerminalRendererConfig) msg.obj);
                    break;
                case MSG_SET_RENDERER_VISIBLE:
                    handleRendererVisible(msg.arg1 != 0);
                    break;
                case MSG_SET_CURSOR_BLINKING_ENABLED:
                    mContent.setCursorBlinkingEnabled(msg.arg1 != 0);
                    publishCursorBlinkChange();
                    break;
                case MSG_SET_CURSOR_BLINK_STATE:
                    mContent.setCursorBlinkState(msg.arg1 != 0);
                    publishCursorBlinkChange();
                    break;
                case MSG_SET_DEFAULT_CURSOR_STYLE:
                    handleSetDefaultCursorStyle(msg.arg1);
                    break;
                case MSG_SET_DEFAULT_CURSOR_BLINK:
                    handleSetDefaultCursorBlink(msg.arg1 != 0);
                    break;
                case MSG_COMPRESS_SCROLLBACK:
                    handleCompressScrollback();
                    return;
                case MSG_CAPTURE_STATE_SNAPSHOT:
                    handleCaptureStateSnapshot((TerminalFuture<byte[]>) msg.obj);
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
                case MSG_SELECTION_CLEAR:
                    handleSelectionClear();
                    break;
                case MSG_SELECTION_RESET_GESTURE:
                    handleSelectionResetGesture();
                    break;
                case MSG_SELECTION_MOVE_ENDPOINT:
                case MSG_SELECTION_MOVE_ENDPOINT_END:
                    handleSelectionMoveEndpoint((SelectionEndpointRequest) msg.obj);
                    break;
                case MSG_SELECTION_COPY:
                    handleSelectionCopy(msg.arg1, (TerminalFuture<String>) msg.obj);
                    break;
                case MSG_SELECTION_CLEAR_ON_TYPING:
                    handleSelectionClearOnTyping();
                    break;
                case MSG_SHUTDOWN:
                    cancelProgressTimeout();
                    removeMessages(MSG_SYNC_OUTPUT_TIMEOUT);
                    removeMessages(MSG_COMPRESS_SCROLLBACK);
                    removeMessages(MSG_ANIMATION_TICK);
                    if (mSceneAttached) {
                        mSceneAttached = false;
                        try {
                            mContent.detachScene();
                        } catch (RuntimeException | UnsatisfiedLinkError error) {
                            GhosttyLog.warn("scene detach failed during shutdown", error);
                        }
                    }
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
