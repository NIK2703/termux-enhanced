package com.termux.terminal;

import java.nio.ByteBuffer;

/**
 * A direct-buffer target for native snapshot serialization.
 *
 * <p>Screen and viewport-link snapshots both follow the same native fill protocol: write into
 * the direct buffer, grow it and retry when the native side reports a larger requirement. This
 * contract keeps that protocol in one place in {@link GhosttyTerminalContent}.</p>
 */
abstract class NativeSnapshotBuffer {
    abstract ByteBuffer getBuffer();

    abstract int getCapacityBytes();

    abstract void ensureCapacity(int minCapacity);

    abstract void markNativeSnapshot(int requiredBytes);
}
