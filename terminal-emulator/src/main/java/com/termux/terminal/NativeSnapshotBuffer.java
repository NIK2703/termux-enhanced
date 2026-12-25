package com.termux.terminal;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * A direct-buffer target for native snapshot serialization.
 *
 * <p>Screen and viewport-link snapshots both follow the same native fill protocol: write into
 * the direct buffer, grow it and retry when the native side reports a larger requirement. This
 * contract keeps that protocol in one place in {@link GhosttyTerminalContent}.</p>
 */
abstract class NativeSnapshotBuffer {

    protected ByteBuffer mBuffer;
    private ByteBuffer mCachedBuffer;

    protected NativeSnapshotBuffer(int capacityBytes) {
        if (capacityBytes <= 0) {
            throw new IllegalArgumentException("capacityBytes must be > 0");
        }

        mBuffer = ByteBuffer.allocateDirect(capacityBytes).order(ByteOrder.nativeOrder());
    }

    /**
     * Replace the direct buffer with a private empty one, leaving callers free to still
     * {@code clear()}/{@code duplicate()} the buffer of a released snapshot.
     */
    void releaseBuffer() {
        mBuffer = ByteBuffer.allocateDirect(0).order(ByteOrder.nativeOrder());
        mCachedBuffer = null;
    }

    public void ensureCapacity(int minCapacity) {
        if (minCapacity <= 0) {
            throw new IllegalArgumentException("minCapacity must be > 0");
        }
        if (mBuffer.capacity() >= minCapacity) {
            return;
        }
        int newCapacity = Math.max(minCapacity, mBuffer.capacity() * 2);
        mBuffer = ByteBuffer.allocateDirect(newCapacity).order(ByteOrder.nativeOrder());
        mCachedBuffer = null;
    }

    ByteBuffer getBuffer() {
        return mBuffer;
    }

    int getCapacityBytes() {
        return mBuffer.capacity();
    }

    ByteBuffer duplicateBuffer() {
        if (mCachedBuffer == null) {
            mCachedBuffer = mBuffer.duplicate().order(ByteOrder.nativeOrder());
        }
        return mCachedBuffer;
    }

    abstract void markNativeSnapshot(int requiredBytes);
}
