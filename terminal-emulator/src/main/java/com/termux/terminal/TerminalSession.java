package com.termux.terminal;

import android.annotation.SuppressLint;
import android.os.Handler;
import android.os.Message;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.io.File;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

/**
 * A terminal session, consisting of a process coupled to a terminal interface.
 * <p>
 * The subprocess will be executed after the first successful call to
 * {@link #updateSize(int, int, int, int)}. At that point the Ghostty backend is initialized and
 * threads are spawned to handle subprocess I/O.
 * <p>
 * Terminal mutation happens on the Ghostty worker thread. UI callbacks are posted back to the main
 * thread.
 * <p>
 * The child process may be exited forcefully by using the {@link #finishIfRunning()} method.
 * <p>
 * NOTE: The terminal session may outlive the terminal view, so be careful with callbacks!
 */
public final class TerminalSession extends TerminalOutput implements AutoCloseable {

    interface BackendResources {
        boolean isActive();
        void appendDirect(byte[] data);
        void shutdownWorker();
        void closeNativeContent();
    }

    private static final int MSG_PROCESS_EXITED = 4;
    /** A custom-IO session was detached locally. Nothing is printed and no exit status is reported. */
    private static final int MSG_LOCAL_DETACHED = 5;

    public static final int GHOSTTY_PROGRESS_STATE_NONE = GhosttyNative.PROGRESS_STATE_NONE;
    public static final int GHOSTTY_PROGRESS_STATE_SET = GhosttyNative.PROGRESS_STATE_SET;
    public static final int GHOSTTY_PROGRESS_STATE_ERROR = GhosttyNative.PROGRESS_STATE_ERROR;
    public static final int GHOSTTY_PROGRESS_STATE_INDETERMINATE = GhosttyNative.PROGRESS_STATE_INDETERMINATE;
    public static final int GHOSTTY_PROGRESS_STATE_PAUSE = GhosttyNative.PROGRESS_STATE_PAUSE;

    /** No OSC 133 command state is known for this session. */
    public static final int GHOSTTY_COMMAND_STATUS_UNKNOWN = 0;
    /** OSC 133;C was received and the shell has not reported a finish yet. */
    public static final int GHOSTTY_COMMAND_STATUS_RUNNING = 1;
    /** OSC 133;D reported exit code 0 and no error text. */
    public static final int GHOSTTY_COMMAND_STATUS_SUCCESS = 2;
    /** OSC 133;D reported a non-zero exit code or non-empty error text. */
    public static final int GHOSTTY_COMMAND_STATUS_ERROR = 3;
    /** The command ended without a matching OSC 133;C, or a new prompt cancelled it. */
    public static final int GHOSTTY_COMMAND_STATUS_CANCELLED = 4;

    public final String mHandle = UUID.randomUUID().toString();

    private volatile GhosttyTerminalContent mGhosttyTerminalContent;
    private volatile GhosttySessionWorker mGhosttySessionWorker;
    private volatile TerminalLayout mTerminalLayout;
    private final Object mTerminalLayoutLock = new Object();
    /** Preview-owned direct scene buffers and generations, guarded by this monitor. */
    @Nullable
    private ByteBuffer[] mPreviewSceneBuffers;
    @Nullable
    private TerminalLayout mPreviewLayout;
    private long mPreviewLayoutGeneration;
    private int mPreviewFontPixelSize;
    private long mPreviewFontRevision;
    private long mPreviewConfigGeneration = 1L;
    private int mPreviewBackgroundAlpha = 255;
    private int mPreviewColumns;
    private int mPreviewRows;
    private boolean mPreviewSceneAttached;
    private volatile TerminalRendererConfig mRendererConfig;
    private final Object mRendererConfigLock = new Object();
    private volatile boolean mRendererVisible = true;
    private volatile TerminalFontSet mTerminalFontSet;
    private final Object mTerminalFontSetLock = new Object();
    private volatile BackendResources mBackendResources;
    /**
     * Serializes one-shot backend initialization without holding {@code this}. The UI thread
     * calls synchronized session methods such as {@link #isRunning()} and write paths while the
     * forking initializer runs off the main thread, so reusing the instance monitor here would
     * reintroduce UI stalls. A {@link ReentrantLock} also lets {@link #updateSize} detect an
     * in-progress background initializer without blocking the UI thread on the fork.
     */
    private final ReentrantLock mBackendInitLock = new ReentrantLock();
    /** True once the backend, worker and process (if any) are fully initialized. */
    private volatile boolean mBackendReady;
    /**
     * Latest size requested while another thread was initializing the backend. The initializer
     * applies it on the main thread once the backend is ready, so layout during a deferred cold
     * start never blocks on the subprocess fork and never claims a size the pty did not receive.
     */
    private final Object mPendingSizeLock = new Object();
    private boolean mHasPendingSize;
    private int mPendingSizeColumns;
    private int mPendingSizeRows;
    private int mPendingSizeCellWidthPixels;
    private int mPendingSizeCellHeightPixels;
    private volatile TerminalEmulator mEmulator;
    /** Scratch frame reused by the synchronous Ghostty resize path; UI-thread only. */
    @Nullable
    /**
     * Set when a synchronous resize could not prepare a scene for the requested grid.
     * The session fields already hold the requested size, so {@link #hasSize} alone would make
     * the next synchronous update a no-op and strand the view on its old grid.
     */
    private boolean mSynchronousResizeIncomplete;
    /** Monotonic publication sequence assigned to synchronous resize states. */
    private long mSynchronousResizeSequence;
    private final ByteBuffer mSynchronousResizeLiveStateBuffer =
        ByteBuffer.allocateDirect(TerminalLiveState.BUFFER_BYTES).order(ByteOrder.nativeOrder());
    private final ByteBuffer mSynchronousResizeViewportLinkBuffer =
        ByteBuffer.allocateDirect(ViewportLinkSnapshot.DEFAULT_CAPACITY_BYTES).order(ByteOrder.nativeOrder());
    private long mSshShellHandle = 0L;

    private volatile TerminalSessionIO mIoHandler;
    private boolean mIsCustomIO = false;

    /**
     * A queue written to from a separate thread when the process outputs and read by the Ghostty worker.
     */
    final ByteQueue mProcessToTerminalIOQueue = new ByteQueue(64 * 1024);
    /**
     * A queue written to from the main thread due to user interaction, and read by another thread which forwards by
     * writing to the {@link #mTerminalFileDescriptor}.
     */
    final ByteQueue mTerminalToProcessIOQueue = new ByteQueue(4096);
    /** Buffer to write translate code points into utf8 before writing to mTerminalToProcessIOQueue */
    private final byte[] mUtf8InputBuffer = new byte[5];

    /** Callback which gets notified when a session finishes or changes title. */
    TerminalSessionClient mClient;

    public interface FrameCallback {
        void onFrameAvailable();
    }

    /** Main-thread scene publication callback carrying changed pixel bounds. */
    public interface SceneFrameCallback {
        void onSceneFrameAvailable(int left, int top, int right, int bottom);
    }

    private final List<FrameCallback> mFrameCallbacks = new CopyOnWriteArrayList<>();
    private final List<SceneFrameCallback> mSceneFrameCallbacks = new CopyOnWriteArrayList<>();
    private final AtomicBoolean mSceneCallbackPending = new AtomicBoolean(false);
    private final Object mSceneDamageLock = new Object();
    private boolean mSceneDamageValid;
    private int mSceneDamageLeft;
    private int mSceneDamageTop;
    private int mSceneDamageRight;
    private int mSceneDamageBottom;
    private final Runnable mSceneCallbackRunnable = new Runnable() {
        @Override
        public void run() {
            mSceneCallbackPending.set(false);
            final int left;
            final int top;
            final int right;
            final int bottom;
            synchronized (mSceneDamageLock) {
                if (!mSceneDamageValid) {
                    return;
                }
                left = mSceneDamageLeft;
                top = mSceneDamageTop;
                right = mSceneDamageRight;
                bottom = mSceneDamageBottom;
                mSceneDamageValid = false;
            }
            if (mClosed || !mRendererVisible) {
                return;
            }
            for (SceneFrameCallback callback : mSceneFrameCallbacks) {
                callback.onSceneFrameAvailable(left, top, right, bottom);
            }
        }
    };
    private final GhosttyNative.ScenePublishedListener mScenePublishedListener =
        new GhosttyNative.ScenePublishedListener() {
            @Override
            public void onScenePublished(int left, int top, int right, int bottom) {
                if (mClosed || !mRendererVisible || right <= left || bottom <= top) {
                    return;
                }
                synchronized (mSceneDamageLock) {
                    if (!mSceneDamageValid) {
                        mSceneDamageLeft = left;
                        mSceneDamageTop = top;
                        mSceneDamageRight = right;
                        mSceneDamageBottom = bottom;
                        mSceneDamageValid = true;
                    } else {
                        mSceneDamageLeft = Math.min(mSceneDamageLeft, left);
                        mSceneDamageTop = Math.min(mSceneDamageTop, top);
                        mSceneDamageRight = Math.max(mSceneDamageRight, right);
                        mSceneDamageBottom = Math.max(mSceneDamageBottom, bottom);
                    }
                }
                if (mSceneCallbackPending.compareAndSet(false, true)) {
                    mMainThreadHandler.post(mSceneCallbackRunnable);
                }
            }

            @Override
            public void onSceneDropped() {
                if (mClosed || !mRendererVisible) {
                    return;
                }
                GhosttySessionWorker worker = mGhosttySessionWorker;
                if (worker != null) {
                    worker.requestSceneRetry();
                }
            }
        };

    public void addFrameCallback(@NonNull FrameCallback callback) {
        if (callback == null) {
            return;
        }
        mFrameCallbacks.add(callback);
    }

    public void removeFrameCallback(@Nullable FrameCallback callback) {
        if (callback == null) {
            return;
        }
        mFrameCallbacks.remove(callback);
    }

    /** Subscribe to native CanvasScene publications delivered on the main thread. */
    public void addSceneFrameCallback(@NonNull SceneFrameCallback callback) {
        if (callback == null) {
            return;
        }
        mSceneFrameCallbacks.remove(callback);
        mSceneFrameCallbacks.add(callback);
    }

    public void removeSceneFrameCallback(@Nullable SceneFrameCallback callback) {
        if (callback == null) {
            return;
        }
        mSceneFrameCallbacks.remove(callback);
    }

    /**
     * S4: one cheap UI-thread slot acquisition. Copies the current direct scene buffers into
     * {@code outBuffers} and writes the buffer token into {@code outToken[0]}. Returns the slot
     * index or -1 when no scene is available.
     */
    public int acquireScene(ByteBuffer[] outBuffers, long[] outToken) {
        GhosttyTerminalContent content = mGhosttyTerminalContent;
        return content == null ? -1 : content.acquireSceneFrame(outBuffers, outToken);
    }

    /** S4: token-guarded slot release on view detach/buffer replacement. */
    public void releaseScene(int slot, long token) {
        GhosttyTerminalContent content = mGhosttyTerminalContent;
        if (content != null) {
            content.releaseScene(slot, token);
        }
    }

    /** S4 cold path: packed dimensions of an immutable atlas page or Kitty image generation. */
    public long sceneBitmapInfo(int kind, long id, int generation) {
        GhosttyTerminalContent content = mGhosttyTerminalContent;
        return content == null ? 0L : content.sceneBitmapInfo(kind, id, generation);
    }

    /** S4 cold path: copy immutable atlas/image pixels into a direct scratch buffer. */
    public long sceneCopyBitmap(int kind, long id, int generation, ByteBuffer dst) {
        GhosttyTerminalContent content = mGhosttyTerminalContent;
        return content == null ? 0L : content.sceneCopyBitmap(kind, id, generation, dst);
    }

    /** Preview: install Java-owned direct preview scene buffers. */
    public int attachPreviewScene(ByteBuffer[] buffers) {
        GhosttyTerminalContent content = mGhosttyTerminalContent;
        return content == null ? -1 : content.attachPreviewScene(buffers);
    }

    /**
     * Ensure the preview context has buffers, fonts, layout and config matching
     * this render request. Returns false when the session or fonts are not ready.
     */
    public synchronized boolean preparePreviewScene(@NonNull TerminalLayout candidate,
                                                    @NonNull TerminalFontSet fontSet,
                                                    int backgroundAlpha) {
        GhosttyTerminalContent content = mGhosttyTerminalContent;
        if (content == null) {
            return false;
        }
        if (candidate.columns <= 0 || candidate.rows <= 0 || candidate.textSizePx <= 0) {
            return false;
        }
        if (!mPreviewSceneAttached || mPreviewSceneBuffers == null
                || candidate.columns > mPreviewColumns || candidate.rows > mPreviewRows) {
            final ByteBuffer[] buffers = createPreviewSceneBuffers(candidate.columns, candidate.rows);
            if (content.attachPreviewScene(buffers) != 0) {
                return false;
            }
            mPreviewSceneBuffers = buffers;
            mPreviewColumns = candidate.columns;
            mPreviewRows = candidate.rows;
            mPreviewSceneAttached = true;
            mPreviewLayout = null;
        }
        if (mPreviewLayout == null || !mPreviewLayout.sameLayout(candidate)) {
            final long generation = ++mPreviewLayoutGeneration;
            final TerminalLayout published = candidate.withGeneration(generation);
            if (content.setPreviewLayout(published) != 0) {
                return false;
            }
            mPreviewLayout = published;
        }
        if (mPreviewFontPixelSize != candidate.textSizePx
                || mPreviewFontRevision != fontSet.revision) {
            if (content.setPreviewFonts(fontSet, candidate.textSizePx) != 0) {
                return false;
            }
            mPreviewFontPixelSize = candidate.textSizePx;
            mPreviewFontRevision = fontSet.revision;
        }
        if (mPreviewBackgroundAlpha != backgroundAlpha) {
            final long generation = ++mPreviewConfigGeneration;
            if (content.setPreviewConfig(generation, backgroundAlpha) != 0) {
                return false;
            }
            mPreviewBackgroundAlpha = backgroundAlpha;
        }
        return true;
    }

    /** Layout generation currently installed in the preview context. */
    public synchronized long getPreviewLayoutGeneration() {
        return mPreviewLayoutGeneration;
    }

    /** Config generation currently installed in the preview context. */
    public synchronized long getPreviewConfigGeneration() {
        return mPreviewConfigGeneration;
    }

    /** Font revision currently installed in the preview context. */
    public synchronized long getPreviewFontRevision() {
        return mPreviewFontRevision;
    }

    @Nullable
    public synchronized ByteBuffer[] getPreviewSceneBuffers() {
        return mPreviewSceneBuffers;
    }

    private static ByteBuffer[] createPreviewSceneBuffers(int columns, int rows) {
        final long cells = Math.min((long) columns * rows, 1_000_000L);
        final long fillCapacity = Math.max(256L, cells * 8L + 256L);
        final long glyphCapacity = Math.max(512L, cells * 8L + 512L);
        final long imageCapacity = Math.max(256L, cells + 256L);
        final long tileCapacity = Math.max(64L, rows + 64L);
        final long totalBytes = 104L
            + fillCapacity * 24L
            + glyphCapacity * 44L
            + imageCapacity * 48L
            + 64L * 16L
            + tileCapacity * 32L;
        final int slotBytes = (int) Math.min(32L * 1024L * 1024L,
            Math.max(512L * 1024L, totalBytes));
        final ByteBuffer[] buffers = new ByteBuffer[3];
        for (int i = 0; i < buffers.length; i++) {
            buffers[i] = ByteBuffer.allocateDirect(slotBytes).order(ByteOrder.nativeOrder());
        }
        return buffers;
    }

    /** Preview: publish layout, fonts and config to the session's preview context. */
    public int setPreviewLayout(@NonNull TerminalLayout layout) {
        GhosttyTerminalContent content = mGhosttyTerminalContent;
        return content == null ? -1 : content.setPreviewLayout(layout);
    }

    public int setPreviewFonts(@NonNull TerminalFontSet fontSet, int pixelSize) {
        GhosttyTerminalContent content = mGhosttyTerminalContent;
        return content == null ? -1 : content.setPreviewFonts(fontSet, pixelSize);
    }

    public int setPreviewConfig(long generation, int backgroundAlpha) {
        GhosttyTerminalContent content = mGhosttyTerminalContent;
        return content == null ? -1 : content.setPreviewConfig(generation, backgroundAlpha);
    }

    /**
     * Run a native preview render and its Canvas replay while holding the
     * preview buffer lock, so two raster lanes never overwrite a slot mid-replay.
     */
    public void withPreviewLock(@NonNull Runnable action) {
        GhosttyTerminalContent content = mGhosttyTerminalContent;
        if (content == null) {
            return;
        }
        content.mPreviewLock.lock();
        try {
            action.run();
        } finally {
            content.mPreviewLock.unlock();
        }
    }

    /** Preview: build and acquire one full scene at {@code topRow}; copies buffers and token. */
    public int previewRender(int topRow, ByteBuffer[] outBuffers, long[] outToken) {
        GhosttyTerminalContent content = mGhosttyTerminalContent;
        return content == null ? -1 : content.renderPreview(topRow, outBuffers, outToken);
    }

    /** Preview cold path: packed dimensions of an atlas page / image / tile, or 0. */
    public long previewBitmapInfo(int kind, long id, int generation) {
        GhosttyTerminalContent content = mGhosttyTerminalContent;
        return content == null ? 0L : content.previewBitmapInfo(kind, id, generation);
    }

    /** Preview cold path: copy immutable atlas/image/tile pixels into a direct scratch buffer. */
    public long previewCopyBitmap(int kind, long id, int generation, ByteBuffer dst) {
        GhosttyTerminalContent content = mGhosttyTerminalContent;
        return content == null ? 0L : content.previewCopyBitmap(kind, id, generation, dst);
    }

    @Nullable
    public String getPreviewDebugInfo() {
        GhosttyTerminalContent content = mGhosttyTerminalContent;
        return content == null ? null : content.getPreviewDebugInfo();
    }

    /** S2: native renderer/layout/font diagnostics for this session. */
    @Nullable
    public String getRendererDebugInfo() {
        GhosttyTerminalContent content = mGhosttyTerminalContent;
        return content == null ? null : content.getRendererDebugInfo();
    }

    /** S3: frame-port/dirty/payload diagnostics for this session. */
    @Nullable
    public String getFrameDebugInfo() {
        GhosttyTerminalContent content = mGhosttyTerminalContent;
        return content == null ? null : content.getFrameDebugInfo();
    }

    /** S4/P6: scene presenter, atlas and drop counters for this session. */
    @Nullable
    public String getSceneDebugInfo() {
        GhosttyTerminalContent content = mGhosttyTerminalContent;
        return content == null ? null : content.getSceneDebugInfo();
    }

    /**
     * P6: one cold-path diagnostic block combining renderer availability, layout/fonts,
     * frame-port and CanvasScene presenter counters. Never call from onDraw.
     */
    @NonNull
    public String getRenderingDebugInfo() {
        StringBuilder info = new StringBuilder(512);
        info.append(GhosttyNative.getRendererInfo());
        String renderer = getRendererDebugInfo();
        if (renderer != null) info.append('\n').append(renderer);
        String frame = getFrameDebugInfo();
        if (frame != null) info.append('\n').append(frame);
        String scene = getSceneDebugInfo();
        if (scene != null) info.append('\n').append(scene);
        return info.toString();
    }

    /** The pid of the shell process. 0 if not started and -1 if finished running. */
    int mShellPid;

    /** The exit status of the shell process. Only valid if ${@link #mShellPid} is -1. */
    int mShellExitStatus;

    /**
     * The file descriptor referencing the master half of a pseudo-terminal pair, resulting from calling
     * {@link JNI#createSubprocess(String, String, String[], String[], int[], int, int, int, int)}.
     */
    private int mTerminalFileDescriptor = -1;

    /** Set by the application for user identification of session, not by terminal. */
    public String mSessionName;

    final Handler mMainThreadHandler = new MainThreadHandler();

    private final String mShellPath;
    private final String mCwd;
    private final String[] mArgs;
    private final String[] mEnv;
    private final Integer mTranscriptRows;

    final AtomicInteger mScrollCounter = new AtomicInteger(0);
    /**
     * Incremented when the native image state is replaced discontinuously (reset, state restore,
     * alternate-screen switch), so decoded-bitmap and raw-payload caches can drop stale entries.
     */
    private final AtomicLong mGhosttyImageStateEpoch = new AtomicLong();
    volatile int mLastKnownGhosttyTranscriptRows;
    volatile int mLastKnownActiveRows;
    volatile int mGhosttyModeBits;
    volatile int mGhosttyKittyKeyboardFlags;
    volatile boolean mGhosttyKittyKeyboardExplicit;
    volatile boolean mGhosttyAlternateBufferActive;
    volatile boolean mGhosttyReverseVideo;
    volatile boolean mGhosttyCursorVisible;
    volatile int mGhosttyCursorRow;
    volatile int mGhosttyCursorCol;
    volatile int mGhosttyCursorStyle;
    /** Explicit OSC 12 cursor colour override (ARGB), or 0 when none is active. */
    volatile int mGhosttyCursorOverrideColor;
    volatile int mGhosttyPromptStartRow = GhosttyNative.NO_PROMPT_START_ROW;
    volatile int mGhosttyLastCommandExitCode = GhosttyNative.NO_COMMAND_EXIT_CODE;
    volatile long mGhosttyLastCommandGeneration;
    /** Whether the last finished command had a matching OSC 133;C. */
    volatile boolean mGhosttyLastCommandHadStart;
    /** OSC 133 command lifecycle state, one of the GHOSTTY_COMMAND_STATUS_* values. */
    volatile int mGhosttyCommandStatus = GHOSTTY_COMMAND_STATUS_UNKNOWN;
    /**
     * App-level display filter: hides the OSC 133 tab status while a prefix rule matches the
     * tab. The stored status is left untouched.
     */
    volatile boolean mOsc133CommandStatusSuppressed;
    /**
     * App-level display filter: hides the OSC 133 scrollbar prompt marks (and their drag labels
     * and crossing feedback) while a prefix rule matches the tab. The stored prompt-mark
     * snapshot is left untouched, so removing the rule restores the marks immediately.
     */
    volatile boolean mOsc133ScrollbarMarksSuppressed;
    /** App-level delivery filter: drop OSC 99 notifications before parsing or posting them. */
    volatile boolean mOsc99NotificationsSuppressed;
    volatile long mGhosttyCommandStartGeneration;
    volatile long mGhosttyCommandStartTimeMillis;
    volatile long mGhosttyLastCommandDurationMillis;
    /**
     * Incremented when the native command generation moves backwards. A reset or state restore
     * resets the generation to zero, so a completion posted before it could otherwise match a
     * new command that reuses generation 1.
     */
    volatile long mGhosttyCommandDispatchEpoch;
    volatile int mGhosttyProgressState = GHOSTTY_PROGRESS_STATE_NONE;
    volatile int mGhosttyProgressValue = -1;
    volatile long mGhosttyProgressGeneration;
    volatile List<ProgramStatusRecord> mProgramStatusRecords = Collections.emptyList();
    /** Newest OSC 7501 update the user has opened the agent sheet for. */
    volatile long mProgramStatusSeenThrough;
    /**
     * UI-owned copy of the last published viewport links. Immutable segment array, replaced
     * wholesale on the main thread after each publication.
     */
    private final ViewportLinkSnapshot mGhosttyViewportLinks = new ViewportLinkSnapshot();
    /**
     * UI-owned copy of the last published prompt starts for the scrollbar marks.
     * The snapshot and its row array are immutable, so the view can retain it for
     * the current draw without copying.
     */
    private volatile PromptMarksSnapshot mGhosttyPromptMarks = PromptMarksSnapshot.empty();
    volatile boolean mGhosttyCursorBlinkingEnabled;
    volatile boolean mGhosttyCursorBlinkState = true;
    volatile int mColumns;
    volatile int mRows;
    volatile int mCellWidthPixels;
    volatile int mCellHeightPixels;
    volatile long mGhosttyProtocolNotificationGeneration;
    @Nullable
    volatile String mGhosttyProtocolNotificationTitle;
    @Nullable
    volatile String mGhosttyProtocolNotificationBody;
    @Nullable
    private String mTitle;
    @Nullable
    private volatile String mReportedCwd;

    private volatile boolean mGhosttyFocusKnown;
    private volatile boolean mGhosttyFocused = true;

    /** True after an explicit finish request has started. Access under this object's monitor. */
    private boolean mFinishRequested;
    /** Admits the first end of a custom-IO session: a remote shell end or a local detach. */
    private final ShellEnd.Gate mShellEndGate = new ShellEnd.Gate();

    /** True after the process exit callback has been handled. Access under this object's monitor. */
    private volatile boolean mProcessExited;

    /** True after the process-owned resources have been released. Access under this object's monitor. */
    private boolean mProcessResourcesClosed;

    /** True after the terminal session and its backend have been disposed. Access under this object's monitor. */
    private volatile boolean mClosed;

    private static final String LOG_TAG = "TerminalSession";

    private static final class GhosttyBackendResources implements BackendResources {
        private final GhosttySessionWorker mWorker;
        private final GhosttyTerminalContent mContent;
        private volatile boolean mContentClosed;

        GhosttyBackendResources(GhosttySessionWorker worker, GhosttyTerminalContent content) {
            mWorker = worker;
            mContent = content;
        }

        @Override
        public boolean isActive() {
            return !mContentClosed;
        }

        @Override
        public void appendDirect(byte[] data) {
            if (!mContentClosed) {
                mWorker.appendDirect(data);
            }
        }

        @Override
        public void shutdownWorker() {
            mWorker.shutdown();
        }

        @Override
        public void closeNativeContent() {
            if (mContentClosed) {
                return;
            }
            mContentClosed = true;
            mContent.close();
        }
    }

    public TerminalSession(String shellPath, String cwd, String[] args, String[] env, Integer transcriptRows, TerminalSessionClient client) {
        this.mShellPath = shellPath;
        this.mCwd = cwd;
        this.mArgs = args;
        this.mEnv = env;
        this.mTranscriptRows = transcriptRows;
        this.mClient = client;
    }

    private TerminalSession(Integer transcriptRows, TerminalSessionClient client) {
        this.mShellPath = null;
        this.mCwd = null;
        this.mArgs = null;
        this.mEnv = null;
        this.mTranscriptRows = transcriptRows;
        this.mClient = client;
    }

    public TerminalSession(Integer transcriptRows, TerminalSessionClient client, TerminalSessionIO ioHandler) {
        this(transcriptRows, client);
        this.mIoHandler = ioHandler;
        this.mIsCustomIO = true;
        // Until a remote end is recorded, no exit status exists. Reporting the field default 0 would read as success.
        this.mShellExitStatus = ShellEnd.EXIT_STATUS_UNKNOWN;
    }

    TerminalSession(TerminalSessionClient client, BackendResources backendResources) {
        this(null, client);
        this.mBackendResources = backendResources;
        this.mShellPid = -1;
    }

    /**
     * @param client The {@link TerminalSessionClient} interface implementation to allow
     *               for communication between {@link TerminalSession} and its client.
     */
    public void updateTerminalSessionClient(TerminalSessionClient client) {
        mClient = client;
        if (mGhosttySessionWorker != null) {
            applyTerminalCursorDefaultsFromClient();
        }
    }

    /** Re-read the client's cursor style and blink preference for all live sessions. */
    public void reloadTerminalCursorDefaults() {
        applyTerminalCursorDefaultsFromClient();
    }

    private void applyCursorDefaultsToContent(@NonNull GhosttyTerminalContent content,
                                              @Nullable TerminalSessionClient client) {
        if (client == null) {
            return;
        }
        Integer style = client.getTerminalCursorStyle();
        if (style != null && style >= TerminalConstants.TERMINAL_CURSOR_STYLE_BLOCK
                && style <= TerminalConstants.TERMINAL_CURSOR_STYLE_BLOCK_HOLLOW) {
            content.setDefaultCursorStyle(style);
        }
        Boolean blinkEnabled = client.getTerminalCursorBlinkEnabled();
        if (blinkEnabled != null) {
            content.setDefaultCursorBlink(blinkEnabled);
        }
    }

    private void applyTerminalCursorDefaultsFromClient() {
        GhosttySessionWorker worker = mGhosttySessionWorker;
        TerminalSessionClient client = mClient;
        if (worker == null || client == null) {
            return;
        }
        Integer style = client.getTerminalCursorStyle();
        if (style != null && style >= TerminalConstants.TERMINAL_CURSOR_STYLE_BLOCK
                && style <= TerminalConstants.TERMINAL_CURSOR_STYLE_BLOCK_HOLLOW) {
            worker.setDefaultCursorStyle(style);
        }
        Boolean blinkEnabled = client.getTerminalCursorBlinkEnabled();
        if (blinkEnabled != null) {
            worker.setDefaultCursorBlink(blinkEnabled);
        }
    }

    public void setSshShellHandle(long handle) {
        mSshShellHandle = handle;
        if (mGhosttySessionWorker != null) {
            mGhosttySessionWorker.setSshShell(handle);
        }
    }

    public long getSshShellHandle() {
        return mSshShellHandle;
    }

    public void appendOutput(byte[] data, int offset, int count) {
        if (mProcessToTerminalIOQueue.write(data, offset, count)) {
            if (mGhosttySessionWorker != null) {
                mGhosttySessionWorker.onOutputAvailable();
            }
        }
    }

    private void applyTerminalSize(int columns, int rows, int cellWidthPixels, int cellHeightPixels) {
        this.mColumns = columns;
        this.mRows = rows;
        this.mCellWidthPixels = cellWidthPixels;
        this.mCellHeightPixels = cellHeightPixels;
        this.mLastKnownActiveRows = rows;
    }

    /** Inform the attached pty of the new size or initialize the Ghostty backend. */
    public void updateSize(int columns, int rows, int cellWidthPixels, int cellHeightPixels) {
        updateSizeInternal(columns, rows, cellWidthPixels, cellHeightPixels, true);
    }

    /**
     * Request a new pty grid and let the Ghostty worker resize and publish the frame
     * asynchronously, instead of blocking the calling thread on the native resize and full
     * snapshot fill.
     *
     * <p>Used by the overview flight's midpoint hand-off so the animation callback does not run
     * a terminal reflow. The session fields immediately describe the requested grid, which keeps
     * later {@link #updateSize} calls idempotent, while the emulator adopts the published grid
     * when {@code notifyFrameAvailable()} applies the worker's frame.</p>
     *
     * @return true when the resize was queued for asynchronous publication; false when it
     *         completed synchronously, was a no-op, or the backend had to be initialized inline.
     */
    public boolean updateSizeDeferred(int columns, int rows, int cellWidthPixels,
                                      int cellHeightPixels) {
        return updateSizeInternal(columns, rows, cellWidthPixels, cellHeightPixels, false);
    }

    private boolean updateSizeInternal(int columns, int rows, int cellWidthPixels,
                                       int cellHeightPixels, boolean synchronousGhosttyResize) {
        if (mClosed) {
            return false;
        }
        if (!mBackendReady) {
            if (!mBackendInitLock.tryLock()) {
                // Another thread is performing the one-shot initialization (cold start runs the
                // fork off the UI thread). Record the latest UI-requested grid instead of
                // blocking the UI; initializeTerminalBackendLocked() applies it on the main
                // thread once the backend and pty exist. A concurrent temporary background
                // request (the 80x24 init grid) must not replace the visible viewport size.
                // The readiness check and pending record share mPendingSizeLock with the
                // initializer's ready hand-off, or a request racing the unlock would be lost.
                boolean applyNow = false;
                synchronized (mPendingSizeLock) {
                    if (mBackendReady) {
                        applyNow = true;
                    } else if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
                        mHasPendingSize = true;
                        mPendingSizeColumns = columns;
                        mPendingSizeRows = rows;
                        mPendingSizeCellWidthPixels = cellWidthPixels;
                        mPendingSizeCellHeightPixels = cellHeightPixels;
                    }
                }
                if (!applyNow) {
                    return false;
                }
            } else {
                try {
                    if (mClosed) {
                        return false;
                    }
                    if (!mBackendReady) {
                        GhosttyLog.info("Initializing terminal backend columns=" + columns + " rows=" + rows + " cellWidth=" + cellWidthPixels + " cellHeight=" + cellHeightPixels);
                        initializeTerminalBackendLocked(columns, rows, cellWidthPixels, cellHeightPixels);
                        return false;
                    }
                } finally {
                    mBackendInitLock.unlock();
                }
            }
        }
        mBackendInitLock.lock();
        try {
            if (mClosed || !mBackendReady) {
                return false;
            }
            return resizeActiveTerminalBackend(columns, rows, cellWidthPixels, cellHeightPixels,
                    synchronousGhosttyResize);
        } finally {
            mBackendInitLock.unlock();
        }
    }

    private void clearPendingSizeRequest() {
        synchronized (mPendingSizeLock) {
            mHasPendingSize = false;
        }
    }

    private void applyPendingSizeOnMainThread() {
        int columns;
        int rows;
        int cellWidthPixels;
        int cellHeightPixels;
        synchronized (mPendingSizeLock) {
            if (!mHasPendingSize) {
                return;
            }
            columns = mPendingSizeColumns;
            rows = mPendingSizeRows;
            cellWidthPixels = mPendingSizeCellWidthPixels;
            cellHeightPixels = mPendingSizeCellHeightPixels;
            mHasPendingSize = false;
        }
        updateSize(columns, rows, cellWidthPixels, cellHeightPixels);
    }

    private void markBackendReadyAndFlushPendingSize() {
        boolean hasPending;
        synchronized (mPendingSizeLock) {
            mBackendReady = true;
            hasPending = mHasPendingSize;
        }
        if (hasPending) {
            // Synchronous Ghostty resize and the emulator frame cache are main-thread owned.
            // The initializer may be the background TermSessionInit thread, so hand the
            // deferred grid back to the main looper; a newer active request clears the pending
            // flag and this runnable becomes a no-op.
            mMainThreadHandler.post(this::applyPendingSizeOnMainThread);
        }
    }

    private boolean resizeActiveTerminalBackend(int columns, int rows, int cellWidthPixels,
                                                int cellHeightPixels, boolean synchronousGhosttyResize) {
        clearPendingSizeRequest();
        android.util.Log.w("TerminalSession", "TerminalSession.updateSize: pid=" + mShellPid + " columns=" + columns + " rows=" + rows + " cellWidth=" + cellWidthPixels + " cellHeight=" + cellHeightPixels);
        // Session fields can run ahead of the emulator after an incomplete synchronous
        // publication. Retry then instead of treating the requested size as already applied;
        // otherwise the stale emulator grid survives until some unrelated resize.
        if (hasSize(columns, rows, cellWidthPixels, cellHeightPixels)
            && !mSynchronousResizeIncomplete) {
            return false;
        }
        if (mIsCustomIO) {
            applyTerminalSize(columns, rows, cellWidthPixels, cellHeightPixels);
            boolean queued = false;
            if (mGhosttySessionWorker != null) {
                queued = enqueueGhosttyResize(columns, rows, cellWidthPixels, cellHeightPixels,
                        synchronousGhosttyResize);
            }
            if (mIoHandler != null) {
                mIoHandler.onResize(columns, rows, cellWidthPixels, cellHeightPixels);
            }
            return queued;
        }

        applyTerminalSize(columns, rows, cellWidthPixels, cellHeightPixels);

        synchronized (this) {
            if (!mProcessResourcesClosed && mTerminalFileDescriptor >= 0) {
                JNI.setPtyWindowSize(mTerminalFileDescriptor, rows, columns, cellWidthPixels, cellHeightPixels);
            }
        }
        if (mGhosttySessionWorker != null) {
            GhosttyLog.debug("Enqueuing Ghostty resize pid=" + mShellPid + " columns=" + columns + " rows=" + rows + " cellWidth=" + cellWidthPixels + " cellHeight=" + cellHeightPixels);
            return enqueueGhosttyResize(columns, rows, cellWidthPixels, cellHeightPixels,
                    synchronousGhosttyResize);
        }
        return false;
    }

    /** Feed a resize to the Ghostty worker and apply it synchronously when requested. */
    private boolean enqueueGhosttyResize(int columns, int rows, int cellWidthPixels,
                                         int cellHeightPixels, boolean synchronousGhosttyResize) {
        mGhosttySessionWorker.resize(columns, rows, cellWidthPixels, cellHeightPixels);
        if (synchronousGhosttyResize) {
            applySynchronousGhosttyResize(columns, rows, cellWidthPixels, cellHeightPixels);
            return false;
        }
        return true;
    }

    /**
     * Apply a Ghostty pty resize on the calling thread, the way the Java emulator's {@code resize}
     * does.
     *
     * <p>The view calls {@link #updateSize} while laying out and then immediately reads
     * {@code mEmulator.mColumns/mRows} to build the glyph geometry. Leaving the backend resize on
     * the worker means those fields still describe the previous grid, so the view paints the old
     * frame with the new cell pitch for as long as the worker takes to publish — the visible
     * wrong-size frame. Resizing the synchronized native content and publishing the matching
     * lightweight state here keeps content and geometry in the same layout pass.</p>
     *
     * <p>Only the UI thread touches the published lightweight state. The worker is still told
     * about the resize and asked for a full rebuild afterwards.</p>
     */
    private void applySynchronousGhosttyResize(int columns, int rows, int cellWidthPixels, int cellHeightPixels) {
        GhosttyTerminalContent content = mGhosttyTerminalContent;
        GhosttySessionWorker worker = mGhosttySessionWorker;
        TerminalEmulator emulator = mEmulator;
        if (content == null || worker == null || emulator == null
            || android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            mSynchronousResizeIncomplete = true;
            return;
        }

        try {
            Object revisionLock = worker.getContentRevisionLock();
            synchronized (revisionLock) {
                // Mark the mutation before resizing so a worker publication that already read the
                // old grid cannot overwrite the state adopted below.
                worker.advanceContentRevisionLocked();
                // Resize and scene preparation must be atomic against worker publications.
                synchronized (content) {
                    if (content.resize(columns, rows, cellWidthPixels, cellHeightPixels) != 0) {
                        mSynchronousResizeIncomplete = true;
                        return;
                    }
                    // Reflow can move every prompt; do not keep old prompt marks across the resize.
                    mGhosttyPromptMarks = PromptMarksSnapshot.empty();
                    content.requestFullFrameRefresh();
                    int prepared = content.prepareSceneFrame();
                    if (prepared < 0) {
                        content.requestFullFrameRefresh();
                        mSynchronousResizeIncomplete = true;
                        return;
                    }
                    content.requestSceneFrame();

                    int liveBytes = content.fillLiveState(mSynchronousResizeLiveStateBuffer);
                    TerminalLiveState liveState = TerminalLiveState.parse(
                        mSynchronousResizeLiveStateBuffer, liveBytes);
                    if (liveState == null) {
                        content.requestFullFrameRefresh();
                        mSynchronousResizeIncomplete = true;
                        return;
                    }
                    int linkBytes = content.fillViewportLinks(mSynchronousResizeViewportLinkBuffer);
                    ViewportLinkSnapshot links = ViewportLinkSnapshot.parse(
                        mSynchronousResizeViewportLinkBuffer, linkBytes);
                    if (links == null) {
                        links = new ViewportLinkSnapshot();
                    }
                    mSynchronousResizeSequence = Math.max(
                        Math.max(worker.getPublishedFrameSequenceLocked(), mSynchronousResizeSequence) + 1L,
                        liveState.frameSequence + 1L);
                    final long frameSequence = mSynchronousResizeSequence;
                    liveState.frameSequence = frameSequence;
                    links.setFrameSequence(frameSequence);
                    emulator.publishLiveState(liveState);
                    mGhosttyViewportLinks.copyContentFrom(links);
                    // The emulator's cursor and transcript getters read these session fields.
                    // Refresh them from the same native state so layout uses the new grid.
                    // Mode and kitty flags stay with the worker for its synchronized-output tracking.
                    syncGhosttyContentState(content);
                    content.requestFullFrameRefresh();
                    mSynchronousResizeIncomplete = false;
                }
            }
            worker.requestFullFrameRefresh();
        } catch (RuntimeException error) {
            mSynchronousResizeIncomplete = true;
            GhosttyLog.error("Synchronous Ghostty resize failed session=" + mHandle, error);
        }
    }

    /**
     * Refresh the session-visible cursor, prompt and transcript fields from a content backend.
     * Mode and kitty flags are intentionally not touched here: callers decide whether their
     * synchronized-output transition tracking needs to observe the previous bits.
     */
    void syncGhosttyContentState(@NonNull GhosttyTerminalContent content) {
        mLastKnownGhosttyTranscriptRows = content.getActiveTranscriptRows();
        mLastKnownActiveRows = content.getActiveRows();
        mGhosttyCursorVisible = content.isCursorEnabled();
        mGhosttyCursorRow = content.getCursorRow();
        mGhosttyCursorCol = content.getCursorCol();
        mGhosttyCursorStyle = content.getCursorStyle();
        mGhosttyCursorOverrideColor = content.getCursorOverrideColor();
        mGhosttyPromptStartRow = content.getPromptStartRow();
        mGhosttyLastCommandExitCode = content.getLastCommandExitCode();
        mGhosttyLastCommandGeneration = content.getLastCommandGeneration();
    }

    /** Compatibility alias for the legacy Java emulator entry point. */
    public void initializeEmulator(int columns, int rows, int cellWidthPixels, int cellHeightPixels) {
        initializeTerminalBackend(columns, rows, cellWidthPixels, cellHeightPixels);
    }

    /**
     * Compatibility facade for the view and app code written against the Java emulator.
     * Returns null until {@link #updateSize(int, int, int, int)} initialized the backend.
     */
    @Nullable
    public TerminalEmulator getEmulator() {
        return mEmulator;
    }

    /** Compatibility alias for the old focus hook. */
    public void setTerminalFocused(boolean focused) {
        sendTerminalFocus(focused);
    }

    /** The terminal title as set through escape sequences or null if none set. */
    @Nullable
    public String getTitle() {
        return mTitle;
    }

    /** Last working directory the shell reported with OSC 7, or null. Safe to read from any thread. */
    @Nullable
    public String getReportedCwd() {
        return mReportedCwd;
    }

    void setReportedCwd(String cwd) {
        mReportedCwd = cwd;
    }

    /** OSC 7501 program status records for this terminal, most recent snapshot, immutable. */
    public List<ProgramStatusRecord> getProgramStatusRecords() {
        return mProgramStatusRecords;
    }

    /** Newest OSC 7501 update already shown in the agent sheet. */
    public long getProgramStatusSeenThrough() {
        return mProgramStatusSeenThrough;
    }

    /**
     * Mark every record currently known to the session as seen and notify clients when the
     * watermark advances. Completion states stay suppressed until a newer report arrives.
     *
     * @return true when the seen watermark changed
     */
    public boolean markProgramStatusSeen() {
        long newest = mProgramStatusSeenThrough;
        for (ProgramStatusRecord record : mProgramStatusRecords) {
            newest = Math.max(newest, record.updated);
        }
        if (newest <= mProgramStatusSeenThrough) {
            return false;
        }
        mProgramStatusSeenThrough = newest;
        TerminalSessionClient client = mClient;
        if (client != null) {
            client.onTerminalProgramStatusChanged(this);
        }
        return true;
    }

    public int getGhosttyProgressState() {
        return mGhosttyProgressState;
    }

    public int getGhosttyProgressValue() {
        return mGhosttyProgressValue;
    }

    public long getGhosttyProgressGeneration() {
        return mGhosttyProgressGeneration;
    }

    public long getGhosttyProtocolNotificationGeneration() {
        return mGhosttyProtocolNotificationGeneration;
    }

    @Nullable
    public String getGhosttyProtocolNotificationTitle() {
        return mGhosttyProtocolNotificationTitle;
    }

    @Nullable
    public String getGhosttyProtocolNotificationBody() {
        return mGhosttyProtocolNotificationBody;
    }

    /**
     * Set the terminal backend's window size and start terminal emulation.
     *
     * @param columns The number of columns in the terminal window.
     * @param rows    The number of rows in the terminal window.
     */
    public void initializeTerminalBackend(int columns, int rows, int cellWidthPixels, int cellHeightPixels) {
        mBackendInitLock.lock();
        try {
            initializeTerminalBackendLocked(columns, rows, cellWidthPixels, cellHeightPixels);
        } finally {
            mBackendInitLock.unlock();
        }
    }

    private void initializeTerminalBackendLocked(int columns, int rows, int cellWidthPixels, int cellHeightPixels) {
        if (mClosed) {
            return;
        }
        // updateSize() can be reached from both the UI thread and the off-main-thread session
        // initializer. Without this guard the second caller overwrites mGhosttySessionWorker
        // between creation and start(), so the first caller starts a worker that is already
        // running and Thread.start() throws IllegalThreadStateException.
        if (mBackendReady) {
            if (hasActiveTerminalBackend() && mEmulator != null) {
                resizeActiveTerminalBackend(columns, rows, cellWidthPixels, cellHeightPixels, true);
            }
            return;
        }
        if (!GhosttyNative.isLibraryLoaded()) {
            String message = "Ghostty native library is not loaded";
            mShellPid = -1;
            mShellExitStatus = 1;
            GhosttyLog.error(message + " for session " + mHandle);
            Logger.logError(mClient, LOG_TAG, message);
            throw new IllegalStateException(message);
        }

        GhosttyLog.info("initializeTerminalBackend columns=" + columns + " rows=" + rows + " transcriptRows=" + resolveTranscriptRows());

        applyTerminalSize(columns, rows, cellWidthPixels, cellHeightPixels);

        try {
            mGhosttyTerminalContent = new GhosttyTerminalContent(columns, rows, resolveTranscriptRows(), cellWidthPixels, cellHeightPixels);
            applyCursorDefaultsToContent(mGhosttyTerminalContent, mClient);
            syncGhosttyContentState(mGhosttyTerminalContent);
            mGhosttyTerminalContent.addScenePublishedListener(mScenePublishedListener);
            mGhosttyModeBits = mGhosttyTerminalContent.getModeBits();
            mGhosttyKittyKeyboardFlags = mGhosttyTerminalContent.getKittyKeyboardFlags();
            mGhosttyKittyKeyboardExplicit = mGhosttyTerminalContent.isKittyKeyboardExplicit();
            mGhosttyAlternateBufferActive = mGhosttyTerminalContent.isAlternateBufferActive();
            mGhosttyReverseVideo = mGhosttyTerminalContent.isReverseVideo();
            mGhosttySessionWorker = new GhosttySessionWorker(this, mGhosttyTerminalContent, mProcessToTerminalIOQueue, mMainThreadHandler, cellWidthPixels, cellHeightPixels);
            mBackendResources = new GhosttyBackendResources(mGhosttySessionWorker, mGhosttyTerminalContent);
            mEmulator = new TerminalEmulator(this, columns, rows);
            if (mIsCustomIO) {
                mShellPid = 1; // Dummy positive PID to pass isRunning() check
            }
            if (mSshShellHandle != 0L) {
                mGhosttySessionWorker.setSshShell(mSshShellHandle);
            }
            // Start the object just published, not a re-read of the field that another thread
            // could have replaced. The initialization lock already prevents that race, but the
            // local keeps the start/assignment obviously paired.
            final GhosttySessionWorker worker = mGhosttySessionWorker;
            worker.start();
            if (mGhosttyFocusKnown) {
                mGhosttySessionWorker.sendTerminalFocus(mGhosttyFocused);
            }
            GhosttyLog.info("Ghostty backend selected for session " + mHandle);
            if (mClient != null) {
                mClient.onTerminalReady(this);
            }
        } catch (Throwable error) {
            if (mGhosttyTerminalContent != null) {
                try {
                    mGhosttyTerminalContent.close();
                } catch (Exception ignored) {
                    // Ignored.
                }
                mGhosttyTerminalContent = null;
            }
            mGhosttySessionWorker = null;
            mBackendResources = null;
            mEmulator = null;
            mBackendReady = false;
            mShellPid = -1;
            mShellExitStatus = 1;
            GhosttyLog.error("Ghostty backend creation failed for session " + mHandle, error);
            Logger.logError(mClient, LOG_TAG, "Failed to initialize Ghostty backend: " + error.getMessage());
            throw new IllegalStateException("Failed to initialize Ghostty backend", error);
        }

        if (mIsCustomIO) {
            if (mIoHandler != null) {
                mIoHandler.onResize(columns, rows, cellWidthPixels, cellHeightPixels);
            }
            markBackendReadyAndFlushPendingSize();
            return;
        }

        int[] processId = new int[1];
        mTerminalFileDescriptor = JNI.createSubprocess(mShellPath, mCwd, mArgs, mEnv, processId, rows, columns, cellWidthPixels, cellHeightPixels);
        mShellPid = processId[0];
        GhosttyLog.info("Subprocess created session=" + mHandle + " pid=" + mShellPid + " fd=" + mTerminalFileDescriptor + " backend=ghostty");
        final TerminalSessionClient client = mClient;
        if (client != null) {
            client.setTerminalShellPid(this, mShellPid);
        }
        final FileDescriptor terminalFileDescriptorWrapped = wrapFileDescriptor(mTerminalFileDescriptor, client);

        new Thread(() -> {
            try (InputStream termIn = new FileInputStream(terminalFileDescriptorWrapped)) {
                final byte[] buffer = new byte[4096];
                while (true) {
                    int read = termIn.read(buffer);
                    if (read == -1) {
                        return;
                    }
                    if (!mProcessToTerminalIOQueue.write(buffer, 0, read)) {
                        return;
                    }
                    if (mGhosttySessionWorker != null) {
                        mGhosttySessionWorker.onOutputAvailable();
                    }
                }
            } catch (Exception e) {
                // Ignore, just shutting down.
            }
        }, "TermSessionInputReader[pid=" + mShellPid + "]").start();

        new Thread(() -> {
            final byte[] buffer = new byte[4096];
            try (FileOutputStream termOut = new FileOutputStream(terminalFileDescriptorWrapped)) {
                while (true) {
                    int bytesToWrite = mTerminalToProcessIOQueue.read(buffer, true);
                    if (bytesToWrite == -1) {
                        return;
                    }
                    termOut.write(buffer, 0, bytesToWrite);
                }
            } catch (IOException e) {
                // Ignore.
            }
        }, "TermSessionOutputWriter[pid=" + mShellPid + "]").start();

        new Thread(() -> {
            int processExitCode = JNI.waitFor(mShellPid);
            mMainThreadHandler.sendMessage(mMainThreadHandler.obtainMessage(MSG_PROCESS_EXITED, processExitCode));
        }, "TermSessionWaiter[pid=" + mShellPid + "]").start();
        markBackendReadyAndFlushPendingSize();
    }

    public boolean hasActiveTerminalBackend() {
        if (mClosed) {
            return false;
        }
        BackendResources backendResources = mBackendResources;
        return backendResources == null ? mGhosttyTerminalContent != null : backendResources.isActive();
    }

    @Nullable
    public TerminalContent getTerminalContent() {
        return mGhosttyTerminalContent;
    }

    /**
     * Current kitty keyboard protocol flags (0 = disabled). Used by the input
     * layer to decide whether to encode keys (notably ESC) as CSI-u so the
     * remote does not wait an escape-sequence disambiguation timeout.
     */
    public int getKittyKeyboardFlags() {
        return mGhosttyKittyKeyboardFlags;
    }

    /** True once the running program opted into Kitty keyboard flags itself. */
    public boolean isKittyKeyboardExplicit() {
        return mGhosttyKittyKeyboardExplicit;
    }

    /** Write data to the shell process. */
    @Override
    public void write(byte[] data, int offset, int count) {
        if (mClosed || mProcessExited) {
            return;
        }
        clearSelectionOnTyping();
        writeRaw(data, offset, count);
    }

    /** Write bytes produced by the worker without treating them as typing. */
    void writeFromWorker(byte[] data, int offset, int count) {
        if (mClosed || mProcessExited) {
            return;
        }
        writeRaw(data, offset, count);
    }

    /** Write paste bytes after paste already requested clear-on-typing once. */
    private void writePasteChunk(String data) {
        if (data == null || data.isEmpty()) {
            return;
        }
        byte[] bytes = data.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        if (mClosed || mProcessExited) {
            return;
        }
        writeRaw(bytes, 0, bytes.length);
    }

    private void writeRaw(byte[] data, int offset, int count) {
        long sshHandle = mSshShellHandle;
        if (sshHandle != 0L) {
            GhosttyNative.nativeSshWrite(sshHandle, data, offset, count);
            return;
        }
        if (mIsCustomIO) {
            if (mIoHandler != null) {
                mIoHandler.write(data, offset, count);
            }
        } else if (mShellPid > 0) {
            mTerminalToProcessIOQueue.write(data, offset, count);
        }
    }

    /** Write the Unicode code point to the terminal encoded in UTF-8. */
    public void writeCodePoint(boolean prependEscape, int codePoint) {
        if (codePoint > 1114111 || codePoint >= 0xD800 && codePoint <= 0xDFFF) {
            throw new IllegalArgumentException("Invalid code point: " + codePoint);
        }

        int bufferPosition = 0;
        if (prependEscape) {
            mUtf8InputBuffer[bufferPosition++] = 27;
        }

        if (codePoint <= /* 7 bits */0b1111111) {
            mUtf8InputBuffer[bufferPosition++] = (byte) codePoint;
        } else if (codePoint <= /* 11 bits */0b11111111111) {
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b11000000 | (codePoint >> 6));
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b10000000 | (codePoint & 0b111111));
        } else if (codePoint <= /* 16 bits */0b1111111111111111) {
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b11100000 | (codePoint >> 12));
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b10000000 | ((codePoint >> 6) & 0b111111));
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b10000000 | (codePoint & 0b111111));
        } else {
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b11110000 | (codePoint >> 18));
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b10000000 | ((codePoint >> 12) & 0b111111));
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b10000000 | ((codePoint >> 6) & 0b111111));
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b10000000 | (codePoint & 0b111111));
        }
        write(mUtf8InputBuffer, 0, bufferPosition);
    }

    @Nullable
    public String getSelectedText(int startColumn, int startRow, int endColumn, int endRow) {
        return mGhosttyTerminalContent == null
            ? null
            : mGhosttyTerminalContent.getSelectedText(startColumn, startRow, endColumn, endRow);
    }

    /**
     * Returns the full logical prompt line at {@code externalRow}, following
     * soft-wrapped continuation rows. Returns {@code null} when the native API
     * is unavailable or the row has no text.
     */
    @Nullable
    public String getPromptLabelText(int externalRow) {
        return mGhosttyTerminalContent == null
            ? null
            : mGhosttyTerminalContent.getPromptLabelText(externalRow);
    }

    public int getActiveRows() {
        return mGhosttyTerminalContent == null ? 0 : mLastKnownActiveRows;
    }

    public int getRows() {
        return mRows;
    }

    public int getColumns() {
        return mColumns;
    }

    /**
     * Latest layout published by the view. Java owns cols/rows and the visual transform;
     * the native backend only consumes this snapshot.
     */
    @Nullable
    public TerminalLayout getTerminalLayout() {
        return mTerminalLayout;
    }

    public void setTerminalLayout(@NonNull TerminalLayout layout) {
        final TerminalLayout published;
        synchronized (mTerminalLayoutLock) {
            final TerminalLayout previous = mTerminalLayout;
            if (previous != null && previous.sameLayout(layout)) {
                return;
            }
            final long generation = previous == null ? 1L : previous.generation + 1L;
            published = layout.withGeneration(generation);
            mTerminalLayout = published;
        }
        final GhosttySessionWorker worker = mGhosttySessionWorker;
        if (worker != null) {
            worker.setRendererLayout(published);
        }
    }

    /**
     * Latest view-level renderer configuration published by the bound view. Logical terminal
     * colours stay in frames; this snapshot carries only parameters such as background alpha.
     */
    @Nullable
    public TerminalRendererConfig getRendererConfig() {
        return mRendererConfig;
    }

    public void setRendererConfig(@NonNull TerminalRendererConfig config) {
        final TerminalRendererConfig published;
        synchronized (mRendererConfigLock) {
            final TerminalRendererConfig previous = mRendererConfig;
            if (previous != null && previous.sameConfig(config)) {
                return;
            }
            final long generation = previous == null ? 1L : previous.configGeneration + 1L;
            published = config.withGeneration(generation);
            mRendererConfig = published;
        }
        final GhosttySessionWorker worker = mGhosttySessionWorker;
        if (worker != null) {
            worker.setRendererConfig(published);
        }
    }

    /** Whether the attached view currently wants frames and animation ticks. */
    public boolean isRendererVisible() {
        return mRendererVisible;
    }

    /** Pause/resume frame publication and Kitty animation ticks while the view is hidden. */
    public void setRendererVisible(boolean visible) {
        if (mRendererVisible == visible) {
            return;
        }
        mRendererVisible = visible;
        final GhosttySessionWorker worker = mGhosttySessionWorker;
        if (worker != null) {
            worker.setRendererVisible(visible);
        }
    }

    /**
     * Latest ordered font-face set published by the app/view. Native opens these paths through
     * FreeType instead of discovering or embedding fonts itself.
     */
    @Nullable
    public TerminalFontSet getTerminalFontSet() {
        return mTerminalFontSet;
    }

    public void setTerminalFontSet(@NonNull TerminalFontSet fontSet) {
        final TerminalFontSet published;
        synchronized (mTerminalFontSetLock) {
            final TerminalFontSet previous = mTerminalFontSet;
            if (previous != null && previous.sameFonts(fontSet)) {
                return;
            }
            final long revision = previous == null ? 1L : previous.revision + 1L;
            published = fontSet.withRevision(revision);
            mTerminalFontSet = published;
        }
        final GhosttySessionWorker worker = mGhosttySessionWorker;
        if (worker != null) {
            worker.setRendererFonts(published);
        }
    }

    /** Whether the session has already been asked for exactly this pty grid. */
    public boolean hasSize(int columns, int rows, int cellWidthPixels, int cellHeightPixels) {
        return columns == mColumns && rows == mRows
            && cellWidthPixels == mCellWidthPixels && cellHeightPixels == mCellHeightPixels;
    }

    public int getCellWidthPixels() {
        return mCellWidthPixels;
    }

    public int getCellHeightPixels() {
        return mCellHeightPixels;
    }

    public int getCursorRow() {
        return mGhosttyCursorRow;
    }

    public int getCursorCol() {
        return mGhosttyCursorCol;
    }

    public int getCursorStyle() {
        return mGhosttyCursorStyle;
    }

    public boolean shouldCursorBeVisible() {
        return mGhosttyCursorVisible && (!mGhosttyCursorBlinkingEnabled || mGhosttyCursorBlinkState);
    }

    public boolean isReverseVideo() {
        return mGhosttyReverseVideo;
    }

    /** Explicit OSC 12 cursor colour override, or 0 when none is active. */
    public int getCursorOverrideColor() {
        return mGhosttyCursorOverrideColor;
    }

    public boolean isMouseTrackingActive() {
        return (mGhosttyModeBits & GhosttyNative.MODE_MOUSE_TRACKING) != 0;
    }

    public boolean isAlternateBufferActive() {
        return mGhosttyAlternateBufferActive;
    }

    public boolean isCursorKeysApplicationMode() {
        return (mGhosttyModeBits & GhosttyNative.MODE_CURSOR_KEYS_APPLICATION) != 0;
    }

    public boolean isKeypadApplicationMode() {
        return (mGhosttyModeBits & GhosttyNative.MODE_KEYPAD_APPLICATION) != 0;
    }

    public boolean isBracketedPasteMode() {
        return (mGhosttyModeBits & GhosttyNative.MODE_BRACKETED_PASTE) != 0;
    }

    /** True while ghostty's cursor sits on a semantic prompt or prompt input row. */
    public boolean isCursorAtPrompt() {
        return (mGhosttyModeBits & GhosttyNative.MODE_CURSOR_AT_PROMPT) != 0;
    }

    /**
     * True when clicking inside the prompt can be delegated to the shell. The
     * shell must both advertise OSC 133 click handling and currently be at a
     * prompt; otherwise the tap keeps its normal selection/URL behavior.
     */
    public boolean isPromptClickActive() {
        return (mGhosttyModeBits & GhosttyNative.MODE_PROMPT_CLICK) != 0
            && mGhosttyPromptStartRow != GhosttyNative.NO_PROMPT_START_ROW;
    }

    public int getPromptStartRow() {
        return mGhosttyPromptStartRow;
    }

    /** Routes a tap at {@code column}/{@code externalRow} to the shell prompt. */
    public void sendPromptClick(int column, int externalRow) {
        GhosttySessionWorker worker = mGhosttySessionWorker;
        if (worker != null) {
            worker.sendPromptClick(column, externalRow);
        }
    }

    /**
     * Moves the viewport to the previous/next semantic prompt and completes
     * with the new top row. Negative {@code delta} walks toward older prompts.
     */
    public TerminalFuture<Integer> scrollToPromptAwaitingTopRow(int delta) {
        if (!GhosttyNative.OSC133_APIS_AVAILABLE) {
            return TerminalFuture.completedFuture(null);
        }
        GhosttySessionWorker worker = mGhosttySessionWorker;
        if (worker != null) {
            return worker.scrollToPrompt(delta);
        }
        return TerminalFuture.completedFuture(null);
    }

    /** Exit status from the last OSC 133;D, or {@link GhosttyNative#NO_COMMAND_EXIT_CODE}. */
    public int getLastCommandExitCode() {
        return mGhosttyLastCommandExitCode;
    }

    /** Counter changed for each OSC 133;D; resets to zero with the terminal state. */
    public long getLastCommandGeneration() {
        return mGhosttyLastCommandGeneration;
    }

    /** One of the {@link #GHOSTTY_COMMAND_STATUS_UNKNOWN} and related constants. */
    public int getGhosttyCommandStatus() {
        return mGhosttyCommandStatus;
    }

    /**
     * Hide or show the OSC 133 command status ink without clearing the stored status. Used by
     * the tab prefix filters; a change repaints through the command status display callback.
     */
    public void setOsc133CommandStatusSuppressed(boolean suppressed) {
        if (mOsc133CommandStatusSuppressed == suppressed) {
            return;
        }
        mOsc133CommandStatusSuppressed = suppressed;
        dispatchCommandStatusDisplayChanged();
    }

    /**
     * Hide or show the OSC 133 scrollbar prompt marks without clearing the stored snapshot.
     * Used by the tab prefix filters; the view refreshes its marks overlay on the callback.
     */
    public void setOsc133ScrollbarMarksSuppressed(boolean suppressed) {
        if (mOsc133ScrollbarMarksSuppressed == suppressed) {
            return;
        }
        mOsc133ScrollbarMarksSuppressed = suppressed;
        TerminalSessionClient client = mClient;
        if (client != null) {
            client.onTerminalPromptMarksDisplayChanged(this);
        }
    }

    /**
     * Turn OSC 99 notification handling on or off. The worker stops capturing the escape
     * sequences entirely while suppressed, so neither parsing nor delivery runs.
     */
    public void setOsc99NotificationsSuppressed(boolean suppressed) {
        if (mOsc99NotificationsSuppressed == suppressed) {
            return;
        }
        mOsc99NotificationsSuppressed = suppressed;
        GhosttySessionWorker worker = mGhosttySessionWorker;
        if (worker != null) {
            worker.setOsc99NotificationsSuppressed(suppressed);
        }
    }

    public boolean isOsc99NotificationsSuppressed() {
        return mOsc99NotificationsSuppressed;
    }

    /**
     * Command status for the tab and overview chrome.
     *
     * <p>A running command is hidden while a terminal application owns the screen: alternate
     * buffer ({@code opencode}, {@code vim}, {@code less}), mouse capture, or a hidden cursor
     * ({@code top}). Fish sends {@code OSC 133;C} before it starts an external program and only
     * sends {@code D} when that program exits, so those apps would otherwise spin the tab
     * indicator for their entire lifetime. A tab prefix rule that excludes OSC 133 statuses also
     * hides the whole command status, running and finished alike. The stored status stays for
     * OSC 133 consumers; this is only a display filter.</p>
     */
    public int getGhosttyCommandStatusForDisplay() {
        if (mOsc133CommandStatusSuppressed) {
            return GHOSTTY_COMMAND_STATUS_UNKNOWN;
        }
        final int status = mGhosttyCommandStatus;
        if (status == GHOSTTY_COMMAND_STATUS_RUNNING
                && (mGhosttyAlternateBufferActive
                    || !mGhosttyCursorVisible
                    || (mGhosttyModeBits & GhosttyNative.MODE_MOUSE_TRACKING) != 0)) {
            return GHOSTTY_COMMAND_STATUS_UNKNOWN;
        }
        return status;
    }

    /**
     * Clear a finished command status once its tab has been selected. A running command or an
     * unknown shell status is left alone; the command line and duration stay available.
     *
     * @return true when the stored status was cleared and clients were notified
     */
    public boolean dismissFinishedCommandStatus() {
        final int status = mGhosttyCommandStatus;
        if (status != GHOSTTY_COMMAND_STATUS_SUCCESS
                && status != GHOSTTY_COMMAND_STATUS_ERROR
                && status != GHOSTTY_COMMAND_STATUS_CANCELLED) {
            return false;
        }
        mGhosttyCommandStatus = GHOSTTY_COMMAND_STATUS_UNKNOWN;
        TerminalSessionClient client = mClient;
        if (client != null) {
            client.onTerminalCommandStatusReset(this);
        }
        return true;
    }

    /** Counter changed for each OSC 133;C; resets to zero with the terminal state. */
    public long getGhosttyCommandStartGeneration() {
        return mGhosttyCommandStartGeneration;
    }

    /** Wall-clock time of the current or last OSC 133;C, or 0 when unknown. */
    public long getGhosttyCommandStartTimeMillis() {
        return mGhosttyCommandStartTimeMillis;
    }

    /** Duration of the last finished command, or 0 when no start time was recorded. */
    public long getGhosttyLastCommandDurationMillis() {
        return mGhosttyLastCommandDurationMillis;
    }

    /** Whether the last finished command had a matching OSC 133;C. */
    public boolean getGhosttyLastCommandHadStart() {
        return mGhosttyLastCommandHadStart;
    }

    public void sendGhosttyMouseEvent(GhosttyMouseEvent event) {
        if (mGhosttySessionWorker == null) {
            return;
        }

        mGhosttySessionWorker.sendMouseEvent(event);
    }

    public void sendSelectionPress(int column, int externalRow, double xpos, double ypos,
                                   boolean hasTime, long timeNanos, double maxDistance,
                                   long repeatInterval, int behavior0, int behavior1,
                                   int behavior2) {
        GhosttySessionWorker worker = mGhosttySessionWorker;
        if (worker != null) {
            worker.selectionPress(column, externalRow, xpos, ypos, hasTime, timeNanos,
                maxDistance, repeatInterval, behavior0, behavior1, behavior2);
        }
    }

    public void sendSelectionDrag(int column, int externalRow, double xpos, double ypos,
                                  boolean rectangle, int columns, int cellWidth,
                                  int paddingLeft, int screenHeight) {
        GhosttySessionWorker worker = mGhosttySessionWorker;
        if (worker != null) {
            worker.selectionDrag(column, externalRow, xpos, ypos, rectangle, columns,
                cellWidth, paddingLeft, screenHeight);
        }
    }

    public void sendSelectionAutoscrollTick(int viewportX, int viewportY, double xpos,
                                            double ypos, boolean rectangle, int columns,
                                            int cellWidth, int paddingLeft,
                                            int screenHeight) {
        GhosttySessionWorker worker = mGhosttySessionWorker;
        if (worker != null) {
            worker.selectionAutoscrollTick(viewportX, viewportY, xpos, ypos, rectangle,
                columns, cellWidth, paddingLeft, screenHeight);
        }
    }

    public void sendSelectionRelease(boolean hasPin, int column, int externalRow) {
        GhosttySessionWorker worker = mGhosttySessionWorker;
        if (worker != null) {
            worker.selectionRelease(hasPin, column, externalRow);
        }
    }

    public void sendSelectionClear() {
        GhosttySessionWorker worker = mGhosttySessionWorker;
        if (worker != null) {
            worker.selectionClear();
        }
    }

    public void sendSelectionResetGesture() {
        GhosttySessionWorker worker = mGhosttySessionWorker;
        if (worker != null) {
            worker.selectionResetGesture();
        }
    }

    public void sendSelectionMoveEndpoint(int which, int column, int externalRow, int edge) {
        GhosttySessionWorker worker = mGhosttySessionWorker;
        if (worker != null) {
            worker.selectionMoveEndpoint(which, column, externalRow, edge);
        }
    }

    private static <T> TerminalFuture<T> backendUnavailableFuture() {
        return TerminalFuture.failedFuture(
            new IllegalStateException("Terminal backend is unavailable"));
    }

    public TerminalFuture<String> requestSelectionText(int flags) {
        GhosttySessionWorker worker = mGhosttySessionWorker;
        if (worker != null) {
            return worker.requestSelectionText(flags);
        }
        return backendUnavailableFuture();
    }

    private void clearSelectionOnTyping() {
        GhosttySessionWorker worker = mGhosttySessionWorker;
        if (worker != null) {
            worker.clearSelectionOnTyping();
        }
    }

    /**
     * Routes a scroll through the worker and completes with the route it selected, so the view
     * can reconcile a scroll that was decided as mouse tracking or alternate-buffer keys instead
     * of assuming every wheel or drag moved the transcript.
     */
    public TerminalFuture<Integer> sendGhosttyScrollEventAwaitingRoute(GhosttyScrollEvent event) {
        GhosttySessionWorker worker = mGhosttySessionWorker;
        if (worker == null) {
            return backendUnavailableFuture();
        }
        return worker.sendScrollEventAwaitingRoute(event);
    }

    public void sendTerminalFocus(boolean focused) {
        mGhosttyFocusKnown = true;
        mGhosttyFocused = focused;
        if (mGhosttySessionWorker != null) {
            mGhosttySessionWorker.sendTerminalFocus(focused);
        }
    }

    public void paste(String text) {
        if (text == null || mGhosttyTerminalContent == null) {
            return;
        }

        setGhosttyTopRow(0);
        clearSelectionOnTyping();

        text = text.replaceAll("(\u001B|[\u0080-\u009F])", "");
        text = text.replaceAll("\r?\n", "\r");

        boolean bracketedPasteMode = isBracketedPasteMode();
        GhosttyLog.debug("paste textLength=" + text.length() + " bracketed=" + bracketedPasteMode);
        if (bracketedPasteMode) {
            writePasteChunk("\033[200~");
        }
        writePasteChunk(text);
        if (bracketedPasteMode) {
            writePasteChunk("\033[201~");
        }
    }

    public void setCursorBlinkingEnabled(boolean cursorBlinkingEnabled) {
        mGhosttyCursorBlinkingEnabled = cursorBlinkingEnabled;
        GhosttySessionWorker worker = mGhosttySessionWorker;
        if (worker != null) {
            worker.setCursorBlinkingEnabled(cursorBlinkingEnabled);
        }
    }

    public void setCursorBlinkState(boolean cursorBlinkState) {
        mGhosttyCursorBlinkState = cursorBlinkState;
        GhosttySessionWorker worker = mGhosttySessionWorker;
        if (worker != null) {
            worker.setCursorBlinkState(cursorBlinkState);
        }
    }

    public boolean isCursorEnabled() {
        return mGhosttyCursorVisible;
    }

    /**
     * Writes {@code items} in order as one input write. Special keys are encoded on the Ghostty worker, after output
     * already queued for parsing, from the terminal's live cursor, keypad and Kitty modes. Returns false, and sends
     * nothing, when no worker is running.
     */
    public boolean sendInputSequence(List<TerminalInputItem> items) {
        GhosttySessionWorker worker = mGhosttySessionWorker;
        if (worker == null) {
            return false;
        }
        worker.sendInput(items.toArray(new TerminalInputItem[0]));
        return true;
    }

    /**
     * Encodes input on the native-state owner thread without writing it. Remote transports can reserve an ordered
     * input slot before awaiting this result, keeping text and structured keys in the same transport queue. The
     * result is empty when the active protocol suppresses the whole sequence.
     */
    public TerminalFuture<byte[]> encodeInputSequence(List<TerminalInputItem> items) {
        GhosttySessionWorker worker = mGhosttySessionWorker;
        if (worker != null) {
            return worker.encodeInputSequence(items.toArray(new TerminalInputItem[0]));
        }
        return backendUnavailableFuture();
    }

    public void setGhosttyTopRow(int topRow) {
        if (mGhosttySessionWorker != null) {
            mGhosttySessionWorker.setTopRow(topRow);
        }
    }

    public void requestGhosttyFullSnapshotRefresh() {
        if (mGhosttySessionWorker != null) {
            mGhosttySessionWorker.requestFullFrameRefresh();
        }
    }

    /** Ask Ghostty to resend one image's raw pixels in a later snapshot. */
    public void invalidateGhosttyImagePayload(int imageId, long generation) {
        if (mGhosttySessionWorker != null) {
            mGhosttySessionWorker.invalidateImagePayload(imageId, generation);
        }
    }

    /** Discontinuous native image-state epoch; changed on reset, restore and alt-screen switches. */
    public long getGhosttyImageStateEpoch() {
        return mGhosttyImageStateEpoch.get();
    }

    void invalidateGhosttyImageState() {
        mGhosttyImageStateEpoch.incrementAndGet();
    }

    /** Start or stop Kitty animation ticks for this session's worker. */
    public void setImageAnimationEnabled(boolean enabled) {
        if (mGhosttySessionWorker != null) {
            mGhosttySessionWorker.setImageAnimationEnabled(enabled);
        }
    }

    /** Capture the complete Ghostty VT state after all output currently queued for parsing. */
    public TerminalFuture<byte[]> captureStateSnapshot() {
        GhosttySessionWorker worker = mGhosttySessionWorker;
        if (worker != null) {
            return worker.captureStateSnapshot();
        }
        return backendUnavailableFuture();
    }

    /** Transactionally restore a Ghostty VT state snapshot on the native-state owner thread. */
    public TerminalFuture<Void> restoreStateSnapshot(byte[] snapshot) {
        GhosttySessionWorker worker = mGhosttySessionWorker;
        if (worker != null) {
            mGhosttyPromptMarks = PromptMarksSnapshot.empty();
            return worker.restoreStateSnapshot(snapshot);
        }
        return backendUnavailableFuture();
    }

    public void reloadColorScheme() {
        if (mGhosttySessionWorker != null) {
            mGhosttySessionWorker.applyColorScheme(TerminalColors.COLOR_SCHEME.mDefaultColors);
        }
    }

    void updateGhosttyProgressState(int state, int value, long generation) {
        mGhosttyProgressState = state;
        mGhosttyProgressValue = value;
        mGhosttyProgressGeneration = generation;
    }

    void dispatchGhosttyProgressChanged(long expectedGeneration) {
        if (mGhosttyProgressGeneration != expectedGeneration) {
            return;
        }

        TerminalSessionClient client = mClient;
        if (client != null) {
            client.onTerminalProgressChanged(this);
        }
    }

    void updateProgramStatusRecords(List<ProgramStatusRecord> records) {
        mProgramStatusRecords = records;
    }

    void dispatchProgramStatusChanged() {
        GhosttyLog.debug("OSC7501 java dispatch session=" + mHandle + " records=" + mProgramStatusRecords.size());
        TerminalSessionClient client = mClient;
        if (client != null) {
            client.onTerminalProgramStatusChanged(this);
        }
    }

    void dispatchCwdChanged() {
        TerminalSessionClient client = mClient;
        if (client != null) {
            client.onTerminalCwdChanged(this);
        }
    }

    void dispatchCommandStarted(long dispatchEpoch, long generation, long startedAtMillis) {
        if (mGhosttyCommandDispatchEpoch != dispatchEpoch
                || mGhosttyCommandStartGeneration != generation) {
            return;
        }
        mGhosttyCommandStatus = GHOSTTY_COMMAND_STATUS_RUNNING;
        mGhosttyCommandStartTimeMillis = startedAtMillis;
        mGhosttyLastCommandDurationMillis = 0L;
        TerminalSessionClient client = mClient;
        if (client != null) {
            client.onTerminalCommandStarted(this, generation, startedAtMillis);
        }
    }

    void dispatchCommandFinished(long dispatchEpoch, int exitCode, long generation,
                                 @Nullable String commandLine, @Nullable String error) {
        if (mGhosttyCommandDispatchEpoch != dispatchEpoch
                || mGhosttyLastCommandGeneration != generation) {
            return;
        }
        mGhosttyCommandStatus = classifyCommandStatus(exitCode, mGhosttyLastCommandHadStart, error);
        if (mGhosttyCommandStartTimeMillis > 0L) {
            mGhosttyLastCommandDurationMillis = Math.max(0L,
                System.currentTimeMillis() - mGhosttyCommandStartTimeMillis);
        } else {
            mGhosttyLastCommandDurationMillis = 0L;
        }
        TerminalSessionClient client = mClient;
        if (client != null) {
            client.onTerminalCommandFinished(this, exitCode, generation, commandLine, error);
        }
    }

    void dispatchCommandReset(long dispatchEpoch, long startGeneration) {
        if (mGhosttyCommandDispatchEpoch != dispatchEpoch
                || mGhosttyCommandStartGeneration != startGeneration) {
            return;
        }
        mGhosttyCommandStatus = GHOSTTY_COMMAND_STATUS_UNKNOWN;
        mGhosttyCommandStartTimeMillis = 0L;
        mGhosttyLastCommandDurationMillis = 0L;
        mGhosttyLastCommandHadStart = false;
        TerminalSessionClient client = mClient;
        if (client != null) {
            client.onTerminalCommandStatusReset(this);
        }
    }

    /** Recompute chrome-only status visibility after a non-OSC 133 terminal mode change. */
    void dispatchCommandStatusDisplayChanged() {
        TerminalSessionClient client = mClient;
        if (client != null) {
            client.onTerminalCommandStatusDisplayChanged(this);
        }
    }

    private static int classifyCommandStatus(int exitCode, boolean hadStart,
                                             @Nullable String error) {
        if (!hadStart || exitCode == GhosttyNative.NO_COMMAND_EXIT_CODE) {
            return GHOSTTY_COMMAND_STATUS_CANCELLED;
        }
        if (exitCode != 0 || error != null && !error.isEmpty()) {
            return GHOSTTY_COMMAND_STATUS_ERROR;
        }
        return GHOSTTY_COMMAND_STATUS_SUCCESS;
    }

    void onTerminalProtocolNotification(@Nullable String title, @Nullable String body) {
        if (mOsc99NotificationsSuppressed) {
            return;
        }
        onTerminalProtocolNotification(new TerminalNotification(TerminalNotification.DEFAULT_ID,
            title, body, TerminalNotification.OCCASION_ALWAYS, false, false, true));
    }

    /**
     * Deliver a fully assembled terminal notification, keeping the kitty OSC 99 metadata
     * (identifier, occasions, silence, activation actions) that a title/body pair cannot carry.
     */
    void onTerminalProtocolNotification(@NonNull TerminalNotification notification) {
        if (mOsc99NotificationsSuppressed) {
            return;
        }
        CharSequence titleText = notification.getTitle();
        CharSequence bodyText = notification.getBody();
        mGhosttyProtocolNotificationTitle = titleText == null ? null : titleText.toString();
        mGhosttyProtocolNotificationBody = bodyText == null ? null : bodyText.toString();
        mGhosttyProtocolNotificationGeneration++;
        TerminalSessionClient client = mClient;
        if (client != null) {
            client.onTerminalProtocolNotification(this,
                mGhosttyProtocolNotificationTitle, mGhosttyProtocolNotificationBody);
            if (titleText != null || bodyText != null) {
                client.onNotification(this, notification);
            }
        }
    }

    /** Notify the {@link #mClient} that a new frame is ready to draw. */
    protected void notifyFrameAvailable() {
        if (mClosed) {
            return;
        }
        GhosttySessionWorker worker = mGhosttySessionWorker;
        TerminalEmulator emulator = mEmulator;
        if (worker != null && emulator != null) {
            TerminalLiveState state = worker.getPublishedLiveState();
            if (state.frameSequence != 0L) {
                emulator.publishLiveState(state);
                mGhosttyViewportLinks.copyContentFrom(worker.getPublishedViewportLinks());
                mGhosttyPromptMarks = worker.getPublishedPromptMarks();
            }
        }
        TerminalSessionClient client = mClient;
        if (client != null) {
            client.onFrameAvailable(this);
        }
        for (FrameCallback callback : mFrameCallbacks) {
            callback.onFrameAvailable();
        }
    }

    /** Reset state for the active terminal backend. */
    public void reset() {
        if (mGhosttySessionWorker == null) {
            return;
        }

        GhosttyLog.debug("Resetting Ghostty session via worker " + mHandle);
        mGhosttyPromptMarks = PromptMarksSnapshot.empty();
        applyTerminalCursorDefaultsFromClient();
        mGhosttySessionWorker.reset();
    }

    /** Main-thread delivery of a native cursor visibility change. */
    void dispatchTerminalCursorStateChange(boolean visible) {
        TerminalSessionClient client = mClient;
        if (client != null) {
            client.onTerminalCursorStateChange(visible);
        }
    }

    /** Finish this terminal session by sending SIGKILL to the shell. */
    public void finishIfRunning() {
        synchronized (this) {
            if (mClosed || mShellPid <= 0 || mFinishRequested) {
                return;
            }
            mFinishRequested = true;

            if (mIsCustomIO) {
                // Local detach only. The remote shell is not killed and no exit status is synthesized.
                mMainThreadHandler.sendMessage(mMainThreadHandler.obtainMessage(MSG_LOCAL_DETACHED));
                return;
            }
            try {
                Os.kill(mShellPid, OsConstants.SIGKILL);
            } catch (ErrnoException e) {
                Logger.logWarn(mClient, LOG_TAG, "Failed sending SIGKILL: " + e.getMessage());
            }
        }
    }

    /** Release process-owned resources without destroying the terminal backend. */
    private void closeProcessResources() {
        TerminalSessionIO ioHandler;
        int terminalFileDescriptor;
        synchronized (this) {
            if (mProcessResourcesClosed) {
                return;
            }
            mProcessResourcesClosed = true;
            ioHandler = mIoHandler;
            mIoHandler = null;
            terminalFileDescriptor = mTerminalFileDescriptor;
            mTerminalFileDescriptor = -1;
        }

        GhosttySessionWorker worker = mGhosttySessionWorker;
        if (worker != null) {
            worker.onProcessEnded();
        }
        mTerminalToProcessIOQueue.close();
        mProcessToTerminalIOQueue.close();

        if (mIsCustomIO) {
            if (ioHandler == null) {
                return;
            }
            try {
                ioHandler.onClose();
            } catch (Exception error) {
                Logger.logStackTraceWithMessage(mClient, LOG_TAG, "Failed closing custom terminal IO", error);
            }
            return;
        }

        if (terminalFileDescriptor >= 0) {
            JNI.close(terminalFileDescriptor);
        }
    }

    /**
     * Dispose of the terminal backend and all remaining session resources.
     *
     * Process termination and terminal destruction are intentionally separate: a finished process
     * keeps the backend alive until its owner explicitly closes the session so the final screen can
     * still be rendered and interacted with.
     */
    @Override
    public void close() {
        finishIfRunning();

        GhosttySessionWorker worker;
        GhosttyTerminalContent content;
        BackendResources backendResources;
        synchronized (this) {
            if (mClosed) {
                return;
            }
            mClosed = true;
            mBackendReady = false;
            clearPendingSizeRequest();
            mShellPid = -1;
            worker = mGhosttySessionWorker;
            content = mGhosttyTerminalContent;
            backendResources = mBackendResources;
            mGhosttySessionWorker = null;
            mGhosttyTerminalContent = null;
            mBackendResources = null;
        }

        mSceneFrameCallbacks.clear();
        mSceneCallbackPending.set(false);
        if (content != null) {
            try {
                content.removeScenePublishedListener(mScenePublishedListener);
            } catch (RuntimeException ignored) {
                // Closing still detaches the native scene below.
            }
        }
        closeProcessResources();

        try {
            if (backendResources != null) {
                try {
                    backendResources.shutdownWorker();
                } finally {
                    backendResources.closeNativeContent();
                }
                return;
            }

            try {
                if (worker != null) {
                    worker.shutdown();
                }
            } finally {
                if (content != null) {
                    try {
                        content.close();
                    } catch (Exception ignored) {
                        // Ignored.
                    }
                }
            }
        } finally {
            releaseClosedSessionResources();
        }
    }

    /**
     * Drops all UI-side state owned by a closed session. Runs after the worker has stopped (or
     * immediately for a session whose worker never started) so queued frame notifications can no
     * longer race the released snapshots.
     */
    private void releaseClosedSessionResources() {
        TerminalEmulator emulator;
        synchronized (this) {
            emulator = mEmulator;
            mEmulator = null;
            mClient = null;
        }

        if (emulator != null) {
            emulator.dispose();
        }
        mGhosttyViewportLinks.release();
        mGhosttyPromptMarks = PromptMarksSnapshot.empty();
        mFrameCallbacks.clear();
        mMainThreadHandler.removeCallbacksAndMessages(null);
    }

    /**
     * The remote shell ended, as reported by native state. Main thread. Only the first end is admitted,
     * so a disconnect and a late exit notification cannot both print or report.
     */
    void onRemoteShellEnded(ShellEnd end) {
        finishCustomIo(end);
    }

    /** The end recorded for a custom-IO session, or null while it is still running or was never ended. */
    @Nullable
    public ShellEnd getShellEnd() {
        return mShellEndGate.get();
    }

    /**
     * The local side detached. A remote exit that native state already holds wins over the detach, so the detach
     * cannot mask it. Nothing is read from the native shell once the session is closed.
     */
    private void finishLocalDetach() {
        GhosttySessionWorker worker;
        synchronized (this) {
            if (mClosed) {
                return;
            }
            worker = mGhosttySessionWorker;
        }
        ShellEnd known = worker != null ? worker.peekRemoteEnd() : null;
        finishCustomIo(ShellEnd.forLocalDetach(known));
    }

    private void finishCustomIo(ShellEnd end) {
        if (!mShellEndGate.tryAdmit(end)) {
            return;
        }
        synchronized (this) {
            mProcessExited = true;
            mShellPid = -1;
            mShellExitStatus = end.getKind() == ShellEnd.Kind.EXITED
                ? end.getExitCode()
                : ShellEnd.EXIT_STATUS_UNKNOWN;
        }

        GhosttyLog.info("Custom IO session " + mHandle + " ended: " + end);
        closeProcessResources();

        synchronized (this) {
            if (mClosed) {
                return;
            }
            String line = end.describe();
            if (line != null) {
                appendDirectToTerminalLocked(line.getBytes(StandardCharsets.UTF_8));
            }
            if (mClient != null) {
                mClient.onSessionFinished(this);
            }
        }
    }

    /** Handle process termination while keeping the terminal backend alive. */
    void onProcessExited(int exitStatus) {
        synchronized (this) {
            if (mProcessExited) {
                return;
            }
            mProcessExited = true;
            mShellPid = -1;
            mShellExitStatus = exitStatus;
        }

        GhosttyLog.info("Process exited for session " + mHandle + " exitStatus=" + exitStatus);
        closeProcessResources();

        String exitDescription = "\r\n[Process completed";
        if (exitStatus > 0) {
            exitDescription += " (code " + exitStatus + ")";
        } else if (exitStatus < 0) {
            exitDescription += " (signal " + (-exitStatus) + ")";
        }
        exitDescription += " - press Enter]";

        synchronized (this) {
            if (mClosed) {
                return;
            }
            appendDirectToTerminalLocked(exitDescription.getBytes(StandardCharsets.UTF_8));
            if (mClient != null) {
                mClient.onSessionFinished(this);
            }
        }
    }

    /** Append raw bytes to the live backend; caller must hold the session lock. */
    private void appendDirectToTerminalLocked(byte[] data) {
        BackendResources backendResources = mBackendResources;
        if (backendResources != null) {
            backendResources.appendDirect(data);
        } else {
            GhosttySessionWorker worker = mGhosttySessionWorker;
            if (worker != null) {
                worker.appendDirect(data);
            }
        }
    }

    @Override
    public void titleChanged(String oldTitle, String newTitle) {
        mTitle = newTitle;
        TerminalSessionClient client = mClient;
        if (client != null) {
            client.onTitleChanged(this);
        }
    }

    public int getActiveTranscriptRows() {
        return mGhosttyTerminalContent == null ? 0 : mLastKnownGhosttyTranscriptRows;
    }

    /** Last published lightweight state, or null before the first worker publication. */
    @Nullable
    public TerminalLiveState getPublishedLiveState() {
        GhosttySessionWorker worker = mGhosttySessionWorker;
        TerminalLiveState state = worker == null ? null : worker.getPublishedLiveState();
        return state != null && state.frameSequence != 0L ? state : null;
    }

    /**
     * Last published OSC 8 link snapshot, copied out of the worker transport buffer.
     *
     * <p>Safe to read from the UI thread after {@link #notifyFrameAvailable()} returns. The
     * snapshot is replaced wholesale on every successful publication, so callers must not retain
     * it across frames; use it for the current draw/tap only.</p>
     */
    @NonNull
    public ViewportLinkSnapshot getGhosttyViewportLinks() {
        return mGhosttyViewportLinks;
    }

    /** Last published prompt starts for the scrollbar marks. Never null. */
    @NonNull
    public PromptMarksSnapshot getGhosttyPromptMarks() {
        return mOsc133ScrollbarMarksSuppressed ? PromptMarksSnapshot.empty()
            : mGhosttyPromptMarks;
    }

    /** Coalesced bounded scene retry requested by the view when no valid scene is available. */
    public void requestSceneRetry() {
        GhosttySessionWorker worker = mGhosttySessionWorker;
        if (!mClosed && worker != null) {
            worker.requestSceneRetry();
        }
    }

    /** Asks the worker to re-deliver the current lightweight publication on the main thread. */
    public void requestGhosttyFrameReplay() {
        if (mClosed || mGhosttySessionWorker == null) {
            return;
        }
        mGhosttySessionWorker.requestFrameReplay();
    }

    public boolean isGhosttyCursorBlinkingEnabled() {
        return mGhosttySessionWorker != null && mGhosttyCursorBlinkingEnabled;
    }

    public boolean getGhosttyCursorBlinkState() {
        return mGhosttySessionWorker == null || mGhosttyCursorBlinkState;
    }

    public synchronized boolean isRunning() {
        return mShellPid != -1;
    }

    /**
     * Command name of the process in the foreground of this session's terminal, such as "vim", or the
     * shell's name when it is idle. Null for sessions without a local shell. Reads /proc, so call it
     * off the main thread.
     */
    @Nullable
    public String getForegroundProcessName() {
        int pid;
        synchronized (this) {
            pid = mShellPid;
        }
        // Custom IO sessions use a dummy pid of 1.
        if (pid <= 1) {
            return null;
        }
        return ForegroundProcess.name(pid);
    }

    /** Only valid if not {@link #isRunning()}. */
    public synchronized int getExitStatus() {
        return mShellExitStatus;
    }

    @Override
    public void onCopyTextToClipboard(String text) {
        TerminalSessionClient client = mClient;
        if (client != null) {
            client.onCopyTextToClipboard(this, text);
        }
    }

    @Override
    public void onPasteTextFromClipboard() {
        TerminalSessionClient client = mClient;
        if (client != null) {
            client.onPasteTextFromClipboard(this);
        }
    }

    @Override
    public void onBell() {
        TerminalSessionClient client = mClient;
        if (client != null) {
            client.onBell(this);
        }
    }

    @Override
    public void onNotification(TerminalNotification notification) {
        TerminalSessionClient client = mClient;
        if (client != null) {
            client.onNotification(this, notification);
        }
    }

    @Override
    public void onColorsChanged() {
        TerminalSessionClient client = mClient;
        if (client != null) {
            client.onColorsChanged(this);
        }
    }

    public int getPid() {
        return mShellPid;
    }

    /** Returns the shell's working directory or null if it was unavailable. */
    public String getCwd() {
        // The shell's OSC 7 report is the cheapest and most direct source. Ghostty parses it on
        // the worker, so this avoids a /proc readlink on the UI thread for shells that publish it.
        // Fall back to /proc for shells that do not.
        String reportedCwd = mReportedCwd;
        if (reportedCwd != null && !reportedCwd.isEmpty()) {
            return reportedCwd;
        }
        if (mShellPid < 1) {
            return null;
        }
        try {
            final String cwdSymlink = String.format("/proc/%s/cwd/", mShellPid);
            String outputPath = new File(cwdSymlink).getCanonicalPath();
            String outputPathWithTrailingSlash = outputPath;
            if (!outputPath.endsWith("/")) {
                outputPathWithTrailingSlash += '/';
            }
            if (!cwdSymlink.equals(outputPathWithTrailingSlash)) {
                return outputPath;
            }
        } catch (IOException | SecurityException e) {
            Logger.logStackTraceWithMessage(mClient, LOG_TAG, "Error getting current directory", e);
        }
        return null;
    }

    public int getScrollCounter() {
        return mGhosttySessionWorker == null ? 0 : mScrollCounter.get();
    }

    public void clearScrollCounter() {
        if (mGhosttySessionWorker != null) {
            mScrollCounter.set(0);
        }
    }

    public int getBackgroundColor() {
        // Worker-published display metadata for the last published frame. Reading the transport
        // snapshot would be a read of a buffer that is only valid inside the publication window.
        if (mGhosttySessionWorker != null) {
            return mGhosttySessionWorker.getLastPublishedBackgroundColor();
        }
        return TerminalColors.COLOR_SCHEME.mDefaultColors[TextStyle.COLOR_INDEX_BACKGROUND];
    }

    static int resolveTranscriptRows(@Nullable Integer transcriptRows) {
        if (transcriptRows == null) {
            return TerminalConstants.DEFAULT_TERMINAL_TRANSCRIPT_ROWS;
        }
        if (transcriptRows < TerminalConstants.TERMINAL_TRANSCRIPT_ROWS_MIN) {
            return TerminalConstants.DEFAULT_TERMINAL_TRANSCRIPT_ROWS;
        }
        if (transcriptRows > TerminalConstants.TERMINAL_TRANSCRIPT_ROWS_MAX) {
            return TerminalConstants.DEFAULT_TERMINAL_TRANSCRIPT_ROWS;
        }
        return transcriptRows;
    }

    private int resolveTranscriptRows() {
        return resolveTranscriptRows(mTranscriptRows);
    }

    private static FileDescriptor wrapFileDescriptor(int fileDescriptor, TerminalSessionClient client) {
        FileDescriptor result = new FileDescriptor();
        try {
            Field descriptorField;
            try {
                descriptorField = FileDescriptor.class.getDeclaredField("descriptor");
            } catch (NoSuchFieldException e) {
                descriptorField = FileDescriptor.class.getDeclaredField("fd");
            }
            descriptorField.setAccessible(true);
            descriptorField.set(result, fileDescriptor);
        } catch (NoSuchFieldException | IllegalAccessException | IllegalArgumentException e) {
            Logger.logStackTraceWithMessage(client, LOG_TAG, "Error accessing FileDescriptor#descriptor private field", e);
            System.exit(1);
        }
        return result;
    }

    @SuppressLint("HandlerLeak")
    class MainThreadHandler extends Handler {

        MainThreadHandler() {
        }

        @Override
        public void handleMessage(Message msg) {
            if (msg.what == MSG_LOCAL_DETACHED) {
                finishLocalDetach();
                return;
            }
            if (msg.what != MSG_PROCESS_EXITED) {
                return;
            }

            int exitCode = (Integer) msg.obj;
            onProcessExited(exitCode);
        }

    }

}
