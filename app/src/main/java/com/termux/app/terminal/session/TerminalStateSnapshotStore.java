package com.termux.app.terminal.session;

import android.os.Handler;
import android.os.Looper;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.app.TermuxAppConstants;
import com.termux.shared.logger.Logger;
import com.termux.terminal.TerminalSession;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * Process-local store of serialized Ghostty VT state snapshots.
 * <p>
 * Snapshots are never written to disk: the bytes can contain terminal contents such as tokens or
 * keys. They exist only so a session rebuilt from the persisted tab snapshot in the same process
 * can restore its last screen instead of starting blank. After process death the store is empty
 * and restore falls back to a clean terminal.
 * <p>
 * Captures are asynchronous and bounded by both a timeout and a memory budget. The key is the
 * source session's {@link TerminalSession#mHandle}, which is also stored as an opaque token in the
 * persisted tab snapshot.
 */
public final class TerminalStateSnapshotStore {

    private static final String LOG_TAG = "TerminalStateSnapshotStore";

    private static final long CAPTURE_TIMEOUT_MS = 2000L;
    private static final int MAX_ENTRY_BYTES = 16 * 1024 * 1024;
    private static final long MAX_TOTAL_BYTES = 32L * 1024 * 1024;
    private static final int MAX_ENTRIES = TermuxAppConstants.MAX_SESSIONS;

    private static final TerminalStateSnapshotStore sShared = new TerminalStateSnapshotStore();

    public static TerminalStateSnapshotStore shared() {
        return sShared;
    }

    private static final class Entry {
        final long generation;
        @Nullable byte[] bytes;
        @Nullable Runnable timeout;

        Entry(long generation) {
            this.generation = generation;
        }
    }

    private final Handler mTimeoutHandler = new Handler(Looper.getMainLooper());
    private final Map<String, Entry> mEntries = new LinkedHashMap<>();
    private long mGeneration;

    private TerminalStateSnapshotStore() {}

    /**
     * Start an asynchronous VT snapshot capture for {@code session}, replacing any previous
     * snapshot for that session. Must not block the caller; failures and timeouts simply drop the
     * entry so restore falls back to a clean terminal.
     */
    public void capture(@Nullable TerminalSession session) {
        if (session == null) {
            return;
        }
        final String key = session.mHandle;
        final CompletableFuture<byte[]> future;
        try {
            future = session.captureStateSnapshot();
        } catch (RuntimeException e) {
            remove(key);
            Logger.logWarn(LOG_TAG, "Failed to start state snapshot capture: " + e.getMessage());
            return;
        }

        final long generation;
        final Runnable timeout;
        synchronized (this) {
            generation = ++mGeneration;
            final Entry previous = mEntries.remove(key);
            if (previous != null && previous.timeout != null) {
                mTimeoutHandler.removeCallbacks(previous.timeout);
            }
            final Entry entry = new Entry(generation);
            timeout = () -> dropCapture(key, generation);
            entry.timeout = timeout;
            mEntries.put(key, entry);
            trimToBudgetLocked();
            mTimeoutHandler.postDelayed(timeout, CAPTURE_TIMEOUT_MS);
        }

        future.whenComplete((bytes, error) -> {
            if (error != null || bytes == null || bytes.length == 0) {
                dropCapture(key, generation);
                return;
            }
            synchronized (this) {
                final Entry entry = mEntries.get(key);
                if (entry == null || entry.generation != generation) {
                    return;
                }
                if (entry.timeout != null) {
                    mTimeoutHandler.removeCallbacks(entry.timeout);
                    entry.timeout = null;
                }
                if (bytes.length > MAX_ENTRY_BYTES) {
                    mEntries.remove(key);
                    return;
                }
                entry.bytes = bytes;
                trimToBudgetLocked();
            }
        });
    }

    /** Consume and return the snapshot for {@code key}, or {@code null} if none is ready. */
    @Nullable
    public synchronized byte[] take(@Nullable String key) {
        if (key == null) {
            return null;
        }
        final Entry entry = mEntries.remove(key);
        if (entry == null) {
            return null;
        }
        if (entry.timeout != null) {
            mTimeoutHandler.removeCallbacks(entry.timeout);
        }
        return entry.bytes;
    }

    /** Drop the snapshot belonging to {@code session}, e.g. after the session closes. */
    public void removeForSession(@Nullable TerminalSession session) {
        if (session != null) {
            remove(session.mHandle);
        }
    }

    public synchronized void remove(@Nullable String key) {
        if (key == null) {
            return;
        }
        final Entry entry = mEntries.remove(key);
        if (entry != null && entry.timeout != null) {
            mTimeoutHandler.removeCallbacks(entry.timeout);
        }
    }

    public synchronized void clear() {
        for (Entry entry : mEntries.values()) {
            if (entry.timeout != null) {
                mTimeoutHandler.removeCallbacks(entry.timeout);
            }
        }
        mEntries.clear();
    }

    private synchronized void dropCapture(@NonNull String key, long generation) {
        final Entry entry = mEntries.get(key);
        if (entry == null || entry.generation != generation) {
            return;
        }
        mEntries.remove(key);
        if (entry.timeout != null) {
            mTimeoutHandler.removeCallbacks(entry.timeout);
        }
    }

    private void trimToBudgetLocked() {
        long totalBytes = 0;
        for (Entry entry : mEntries.values()) {
            if (entry.bytes != null) {
                totalBytes += entry.bytes.length;
            }
        }
        final Iterator<Map.Entry<String, Entry>> iterator = mEntries.entrySet().iterator();
        while ((totalBytes > MAX_TOTAL_BYTES || mEntries.size() > MAX_ENTRIES)
                && iterator.hasNext()) {
            final Entry victim = iterator.next().getValue();
            if (victim.timeout != null) {
                mTimeoutHandler.removeCallbacks(victim.timeout);
            }
            if (victim.bytes != null) {
                totalBytes -= victim.bytes.length;
            }
            iterator.remove();
        }
    }
}
