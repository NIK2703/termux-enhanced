package com.termux.terminal;

import androidx.annotation.Nullable;

import java.nio.ByteBuffer;
import java.util.concurrent.locks.ReentrantLock;

public final class GhosttyTerminalContent implements TerminalContent, AutoCloseable {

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

    private volatile long mNativeHandle;
    private boolean mCursorBlinkingEnabled;
    private boolean mCursorBlinkState = true;
    /**
     * Guards scene buffer/token state and native attach/detach. Kept separate from this content
     * monitor so UI scene reads never wait behind the worker's snapshot serialization; UI callers
     * use tryLock and fall back to the temporary renderer while a cold attach/detach is running.
     */
    private final ReentrantLock mSceneLock = new ReentrantLock();
    /** S4: direct scene buffers currently attached to the presenter, or null. Guarded by mSceneLock. */
    @Nullable
    private ByteBuffer[] mSceneBuffers;
    /** Incremented on every scene buffer attach/detach; guards stale UI slot releases. Guarded by mSceneLock. */
    private long mSceneBufferToken;
    /**
     * Guards preview scene buffers, preview slot ownership and the full
     * native-render + Canvas-replay step, so two raster lanes never overwrite a
     * preview buffer while it is being replayed.
     */
    final ReentrantLock mPreviewLock = new ReentrantLock();
    @Nullable
    private ByteBuffer[] mPreviewBuffers;
    private long mPreviewBufferToken;
    private int mPreviewSlot = -1;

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
        // The preview context is owned by the native session and destroyed with it;
        // do not take mPreviewLock inside this synchronized close() to avoid a lock
        // order inversion with in-flight preview raster lanes.
        mPreviewSlot = -1;
        mPreviewBuffers = null;
        mPreviewBufferToken++;
        mSceneLock.lock();
        try {
            mSceneBuffers = null;
            mSceneBufferToken++;
            try {
                GhosttyNative.removeScenePublishedListeners(nativeHandle);
                GhosttyNative.nativeSceneDetach(nativeHandle);
            } catch (UnsatisfiedLinkError ignored) {
                // Older libraries without the S4 scene entry points have no presenter to destroy.
            }
            GhosttyNative.nativeDestroy(nativeHandle);
        } finally {
            mSceneLock.unlock();
        }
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

    /**
     * S2: publish the Java-authoritative layout snapshot to the native renderer.
     * Returns 0 on success or a negative result code.
     */
    public synchronized int setRendererLayout(TerminalLayout layout) {
        if (mNativeHandle == 0) {
            return -1;
        }
        if (layout == null) {
            return -1;
        }
        return GhosttyNative.nativeSetLayout(
            mNativeHandle,
            layout.generation,
            layout.columns,
            layout.rows,
            layout.textSizePx,
            layout.density,
            layout.naturalCellWidthPx,
            layout.naturalRowHeightPx,
            layout.ascentPx,
            layout.lineSpacingAndAscentPx,
            layout.viewWidthPx,
            layout.viewHeightPx,
            layout.visualCellWidthPx,
            layout.visualRowHeightPx,
            layout.gridOriginXPx,
            layout.gridOriginYPx,
            layout.scaleX,
            layout.scaleY,
            layout.baselineOffsetPx,
            layout.stretched
        );
    }

    /**
     * S2: publish the ordered font descriptor set. Paths stay owned by Java; native
     * copies them before returning. Cold path only (font change / initial attach).
     */
    public synchronized int setRendererFonts(TerminalFontSet fontSet, int pixelSize) {
        if (mNativeHandle == 0) {
            return -1;
        }
        if (fontSet == null) {
            return -1;
        }
        final int count = fontSet.size();
        final String[] paths = new String[count];
        final int[] metadata = new int[count * 7];
        for (int i = 0; i < count; i++) {
            final TerminalFontDesc desc = fontSet.get(i);
            paths[i] = desc.path;
            final int base = i * 7;
            metadata[base] = desc.faceIndex;
            metadata[base + 1] = desc.style;
            metadata[base + 2] = desc.fallback ? 1 : 0;
            metadata[base + 3] = desc.order;
            metadata[base + 4] = desc.weight;
            metadata[base + 5] = desc.italic ? 1 : 0;
            metadata[base + 6] = desc.source;
        }
        return GhosttyNative.nativeSetFonts(
            mNativeHandle,
            fontSet.revision,
            pixelSize,
            paths,
            metadata
        );
    }

    /** S2 diagnostics for the native renderer state attached to this session. */
    @Nullable
    public synchronized String getRendererDebugInfo() {
        if (mNativeHandle == 0) {
            return null;
        }
        return GhosttyNative.nativeRendererDebugInfo(mNativeHandle);
    }

    /** S3: publish view-level renderer config (generation + background alpha). */
    public synchronized int setRendererConfig(long generation, int backgroundAlpha) {
        if (mNativeHandle == 0) {
            return -1;
        }
        return GhosttyNative.nativeSetRendererConfig(mNativeHandle, generation, backgroundAlpha);
    }

    /** S3: pause or resume native frame publication and Kitty animation ticks. */
    public synchronized void setPaused(boolean paused) {
        long nativeHandle = mNativeHandle;
        if (nativeHandle != 0) {
            GhosttyNative.nativeSetPaused(nativeHandle, paused);
        }
    }

    @Nullable
    public synchronized String getFrameDebugInfo() {
        if (mNativeHandle == 0) {
            return null;
        }
        return GhosttyNative.nativeFrameDebugInfo(mNativeHandle);
    }

    /** S4: attach the scene presenter to Java-owned direct scene buffers. */
    public synchronized int attachScene(ByteBuffer[] buffers) {
        if (buffers == null) {
            return -1;
        }
        mSceneLock.lock();
        try {
            long nativeHandle = mNativeHandle;
            if (nativeHandle == 0) {
                return -1;
            }
            int result = GhosttyNative.nativeSceneAttach(nativeHandle, buffers);
            if (result == 0) {
                mSceneBuffers = buffers;
                mSceneBufferToken++;
            }
            return result;
        } finally {
            mSceneLock.unlock();
        }
    }

    /** S4: stop the scene presenter and release its buffers. */
    public synchronized void detachScene() {
        mSceneLock.lock();
        try {
            long nativeHandle = mNativeHandle;
            if (nativeHandle != 0) {
                GhosttyNative.nativeSceneDetach(nativeHandle);
            }
            mSceneBuffers = null;
            mSceneBufferToken++;
        } finally {
            mSceneLock.unlock();
        }
    }

    /** S4: register the native scene-thread publish callback for this handle. */
    public synchronized void addScenePublishedListener(GhosttyNative.ScenePublishedListener listener) {
        long nativeHandle = mNativeHandle;
        if (nativeHandle != 0) {
            GhosttyNative.addScenePublishedListener(nativeHandle, listener);
        }
    }

    /** S4: unregister the native scene-thread publish callback for this handle. */
    public synchronized void removeScenePublishedListener(GhosttyNative.ScenePublishedListener listener) {
        long nativeHandle = mNativeHandle;
        if (nativeHandle != 0) {
            GhosttyNative.removeScenePublishedListener(nativeHandle, listener);
        }
    }

    /** S4: prepare one frame for the scene presenter. Returns 1 when a pending frame is still held. */
    public synchronized int prepareSceneFrame() {
        long nativeHandle = mNativeHandle;
        if (nativeHandle == 0) {
            return -1;
        }
        return GhosttyNative.nativeScenePrepareFrame(nativeHandle);
    }

    /** S4: wake the scene thread to consume the prepared frame. */
    public synchronized int requestSceneFrame() {
        long nativeHandle = mNativeHandle;
        if (nativeHandle == 0) {
            return -1;
        }
        return GhosttyNative.nativeSceneRequestFrame(nativeHandle);
    }

    /** S4: one cheap per-draw slot acquisition. */
    public int acquireScene() {
        long nativeHandle = mNativeHandle;
        if (nativeHandle == 0) {
            return -1;
        }
        return GhosttyNative.nativeSceneAcquire(nativeHandle);
    }

    /**
     * S4 UI acquisition: promotes the latest scene slot and atomically copies the currently
     * attached buffer array plus its token so onDraw never parses buffers from another attach.
     * {@code outToken[0]} receives the buffer token. Never blocks the UI: if a cold attach/detach
     * holds the scene lock this returns -1 so onDraw falls back to the temporary renderer.
     */
    public int acquireSceneFrame(ByteBuffer[] outBuffers, long[] outToken) {
        if (outBuffers != null) {
            for (int i = 0; i < outBuffers.length; i++) {
                outBuffers[i] = null;
            }
        }
        if (!mSceneLock.tryLock()) {
            return -1;
        }
        try {
            long nativeHandle = mNativeHandle;
            ByteBuffer[] buffers = mSceneBuffers;
            if (outToken != null && outToken.length > 0) {
                outToken[0] = mSceneBufferToken;
            }
            if (nativeHandle == 0 || buffers == null || outBuffers == null
                    || outToken == null || outToken.length == 0) {
                return -1;
            }
            int slot = GhosttyNative.nativeSceneAcquire(nativeHandle);
            if (slot < 0 || slot >= buffers.length) {
                return -1;
            }
            int copyCount = Math.min(buffers.length, outBuffers.length);
            for (int i = 0; i < copyCount; i++) {
                outBuffers[i] = buffers[i];
            }
            return slot;
        } finally {
            mSceneLock.unlock();
        }
    }

    /** S4: release the displayed slot on UI detach/buffer replacement. */
    public void releaseScene(int slot) {
        if (!mSceneLock.tryLock()) {
            return;
        }
        try {
            long nativeHandle = mNativeHandle;
            if (nativeHandle != 0) {
                GhosttyNative.nativeSceneRelease(nativeHandle, slot);
            }
        } finally {
            mSceneLock.unlock();
        }
    }

    /** S4: token-guarded release; stale tokens belong to a replaced/detached buffer set. */
    public void releaseScene(int slot, long token) {
        if (!mSceneLock.tryLock()) {
            return;
        }
        try {
            long nativeHandle = mNativeHandle;
            if (nativeHandle != 0 && token == mSceneBufferToken) {
                GhosttyNative.nativeSceneRelease(nativeHandle, slot);
            }
        } finally {
            mSceneLock.unlock();
        }
    }

    /** S4 cold path: packed dimensions of an atlas page or Kitty image generation. */
    public long sceneBitmapInfo(int kind, long id, int generation) {
        if (!mSceneLock.tryLock()) {
            return -1L;
        }
        try {
            long nativeHandle = mNativeHandle;
            if (nativeHandle == 0) {
                return 0L;
            }
            return GhosttyNative.nativeSceneBitmapInfo(nativeHandle, kind, id, generation);
        } finally {
            mSceneLock.unlock();
        }
    }

    /** S4 cold path: copy immutable pixels into a direct scratch buffer. */
    public long sceneCopyBitmap(int kind, long id, int generation, ByteBuffer dst) {
        if (!mSceneLock.tryLock()) {
            return -1L;
        }
        try {
            long nativeHandle = mNativeHandle;
            if (nativeHandle == 0) {
                return 0L;
            }
            return GhosttyNative.nativeSceneCopyBitmap(nativeHandle, kind, id, generation, dst);
        } finally {
            mSceneLock.unlock();
        }
    }

    @Nullable
    public synchronized String getSceneDebugInfo() {
        long nativeHandle = mNativeHandle;
        if (nativeHandle == 0) {
            return null;
        }
        String nativeInfo = GhosttyNative.nativeSceneDebugInfo(nativeHandle);
        if (nativeInfo == null) {
            return null;
        }
        ByteBuffer[] buffers = mSceneBuffers;
        if (buffers == null) {
            return nativeInfo + " javaBuffers=0 token=" + mSceneBufferToken;
        }
        long totalBytes = 0L;
        int count = 0;
        for (ByteBuffer buffer : buffers) {
            if (buffer != null) {
                totalBytes += buffer.capacity();
                count++;
            }
        }
        return nativeInfo + " javaBuffers=" + count + "x" + totalBytes
            + " token=" + mSceneBufferToken;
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


    public synchronized void requestFullFrameRefresh() {
        if (mNativeHandle == 0) {
            GhosttyLog.warn("requestFullFrameRefresh called on a closed terminal content");
            return;
        }
        GhosttyNative.nativeRequestFullFrameRefresh(mNativeHandle);
    }

    /**
     * Mark one image generation as not yet delivered so the next scene frame carries its
     * payload again.
     */
    public synchronized void invalidateImagePayload(int imageId, long generation) {
        if (mNativeHandle == 0) {
            return;
        }
        GhosttyNative.nativeInvalidateImagePayload(mNativeHandle, imageId, generation);
    }

    /** Drop every delivered-image record; the next frame carries all visible image payloads. */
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
        if (mCursorBlinkingEnabled == enabled) {
            return;
        }
        mCursorBlinkingEnabled = enabled;
        long nativeHandle = mNativeHandle;
        if (nativeHandle != 0) {
            GhosttyNative.nativeSetCursorBlinkingEnabled(nativeHandle, enabled);
        }
    }

    public synchronized void setCursorBlinkState(boolean visible) {
        if (mCursorBlinkState == visible) {
            return;
        }
        mCursorBlinkState = visible;
        long nativeHandle = mNativeHandle;
        if (nativeHandle != 0) {
            GhosttyNative.nativeSetCursorBlinkState(nativeHandle, visible);
        }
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

    /** Fill the fixed-size live state buffer; O(1) per publication, worker-thread owned. */
    public int fillLiveState(ByteBuffer buffer) {
        if (buffer == null || buffer.capacity() < TerminalLiveState.BUFFER_BYTES) {
            return -1;
        }
        synchronized (this) {
            long nativeHandle = nativeHandleOrWarn("fillLiveState");
            if (nativeHandle == 0) {
                return -1;
            }
            int bytes = GhosttyNative.nativeFillLiveState(nativeHandle, buffer, buffer.capacity());
            return bytes == TerminalLiveState.BUFFER_BYTES ? bytes : -1;
        }
    }

    /** Fill the viewport link buffer directly; O(1) records plus URI bytes. */
    public int fillViewportLinks(ByteBuffer buffer) {
        if (buffer == null || buffer.capacity() <= 0) {
            return -1;
        }
        synchronized (this) {
            long nativeHandle = nativeHandleOrWarn("fillViewportLinks");
            if (nativeHandle == 0) {
                return -1;
            }
            return GhosttyNative.nativeFillViewportLinks(nativeHandle, buffer, buffer.capacity());
        }
    }

    /** Must be called while holding this instance's lock. */
    private long nativeHandleOrWarn(String methodName) {
        if (mNativeHandle == 0) {
            GhosttyLog.warn(methodName + " called on a closed terminal content");
        }
        return mNativeHandle;
    }

    /** Preview: install direct preview scene buffers and invalidate the old slot. */
    int attachPreviewScene(ByteBuffer[] buffers) {
        if (buffers == null) {
            return -1;
        }
        mPreviewLock.lock();
        try {
            long nativeHandle = mNativeHandle;
            if (nativeHandle == 0) {
                return -1;
            }
            if (mPreviewSlot >= 0) {
                GhosttyNative.nativePreviewRelease(nativeHandle, mPreviewSlot);
                mPreviewSlot = -1;
            }
            int result = GhosttyNative.nativePreviewAttach(nativeHandle, buffers);
            if (result == 0) {
                mPreviewBuffers = buffers;
                mPreviewBufferToken++;
            }
            return result;
        } finally {
            mPreviewLock.unlock();
        }
    }

    int setPreviewLayout(TerminalLayout layout) {
        long nativeHandle = mNativeHandle;
        if (nativeHandle == 0 || layout == null) {
            return -1;
        }
        return GhosttyNative.nativePreviewSetLayout(
            nativeHandle,
            layout.generation,
            layout.columns,
            layout.rows,
            layout.textSizePx,
            layout.density,
            layout.naturalCellWidthPx,
            layout.naturalRowHeightPx,
            layout.ascentPx,
            layout.lineSpacingAndAscentPx,
            layout.viewWidthPx,
            layout.viewHeightPx,
            layout.visualCellWidthPx,
            layout.visualRowHeightPx,
            layout.gridOriginXPx,
            layout.gridOriginYPx,
            layout.scaleX,
            layout.scaleY,
            layout.baselineOffsetPx,
            layout.stretched
        );
    }

    int setPreviewFonts(TerminalFontSet fontSet, int pixelSize) {
        long nativeHandle = mNativeHandle;
        if (nativeHandle == 0 || fontSet == null) {
            return -1;
        }
        final int count = fontSet.size();
        final String[] paths = new String[count];
        final int[] metadata = new int[count * 7];
        for (int i = 0; i < count; i++) {
            final TerminalFontDesc desc = fontSet.get(i);
            paths[i] = desc.path;
            final int base = i * 7;
            metadata[base] = desc.faceIndex;
            metadata[base + 1] = desc.style;
            metadata[base + 2] = desc.fallback ? 1 : 0;
            metadata[base + 3] = desc.order;
            metadata[base + 4] = desc.weight;
            metadata[base + 5] = desc.italic ? 1 : 0;
            metadata[base + 6] = desc.source;
        }
        return GhosttyNative.nativePreviewSetFonts(nativeHandle, fontSet.revision, pixelSize, paths, metadata);
    }

    int setPreviewConfig(long generation, int backgroundAlpha) {
        long nativeHandle = mNativeHandle;
        return nativeHandle == 0 ? -1
            : GhosttyNative.nativePreviewSetConfig(nativeHandle, generation, backgroundAlpha);
    }

    /** Build one full preview scene at {@code topRow} and copy its buffers/token to the caller. */
    int renderPreview(int topRow, ByteBuffer[] outBuffers, long[] outToken) {
        if (outBuffers == null || outToken == null || outToken.length == 0) {
            return -1;
        }
        for (int i = 0; i < outBuffers.length; i++) {
            outBuffers[i] = null;
        }
        mPreviewLock.lock();
        try {
            long nativeHandle = mNativeHandle;
            ByteBuffer[] buffers = mPreviewBuffers;
            if (nativeHandle == 0 || buffers == null) {
                return -1;
            }
            if (mPreviewSlot >= 0) {
                GhosttyNative.nativePreviewRelease(nativeHandle, mPreviewSlot);
                mPreviewSlot = -1;
            }
            int slot = GhosttyNative.nativePreviewRender(nativeHandle, topRow);
            if (slot < 0 || slot >= buffers.length) {
                return -1;
            }
            mPreviewSlot = slot;
            outToken[0] = mPreviewBufferToken;
            int copyCount = Math.min(buffers.length, outBuffers.length);
            for (int i = 0; i < copyCount; i++) {
                outBuffers[i] = buffers[i];
            }
            return slot;
        } finally {
            mPreviewLock.unlock();
        }
    }

    long previewBitmapInfo(int kind, long id, int generation) {
        if (!mPreviewLock.tryLock()) {
            return -1L;
        }
        try {
            long nativeHandle = mNativeHandle;
            return nativeHandle == 0 ? 0L
                : GhosttyNative.nativePreviewBitmapInfo(nativeHandle, kind, id, generation);
        } finally {
            mPreviewLock.unlock();
        }
    }

    long previewCopyBitmap(int kind, long id, int generation, ByteBuffer dst) {
        if (!mPreviewLock.tryLock()) {
            return -1L;
        }
        try {
            long nativeHandle = mNativeHandle;
            return nativeHandle == 0 ? 0L
                : GhosttyNative.nativePreviewCopyBitmap(nativeHandle, kind, id, generation, dst);
        } finally {
            mPreviewLock.unlock();
        }
    }

    @Nullable
    String getPreviewDebugInfo() {
        long nativeHandle = mNativeHandle;
        if (nativeHandle == 0) {
            return null;
        }
        String nativeInfo = GhosttyNative.nativePreviewDebugInfo(nativeHandle);
        return nativeInfo == null ? null
            : nativeInfo + " javaBuffers=" + (mPreviewBuffers == null ? 0 : mPreviewBuffers.length)
                + " token=" + mPreviewBufferToken;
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
