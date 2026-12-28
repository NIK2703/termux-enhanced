package com.termux.terminal;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Small completion future used for Ghostty worker requests.
 *
 * <p>{@link java.util.concurrent.CompletableFuture} is only available on Android API 24+, while
 * the terminal modules support API 21. This class provides the subset needed by the worker bridge:
 * one-shot completion with a value or an exception and completion listeners.</p>
 */
public final class TerminalFuture<T> {

    /** Listener invoked once when the future completes, with either a value or an error. */
    public interface CompletionListener<T> {
        /**
         * Called when the future completes.
         *
         * @param value result value, or {@code null} when the future completed with an error.
         * @param error failure cause, or {@code null} when the future completed normally.
         */
        void onComplete(@Nullable T value, @Nullable Throwable error);
    }

    private final Object mLock = new Object();
    private boolean mDone;
    @Nullable private T mValue;
    @Nullable private Throwable mError;
    @Nullable private List<CompletionListener<? super T>> mListeners;

    /** Returns a future that is already completed with {@code value}. */
    @NonNull
    public static <T> TerminalFuture<T> completedFuture(@Nullable T value) {
        final TerminalFuture<T> future = new TerminalFuture<>();
        future.complete(value);
        return future;
    }

    /** Returns a future that is already completed with {@code error}. */
    @NonNull
    public static <T> TerminalFuture<T> failedFuture(@NonNull Throwable error) {
        final TerminalFuture<T> future = new TerminalFuture<>();
        future.completeExceptionally(error);
        return future;
    }

    /** Completes the future with {@code value}; returns false if it was already completed. */
    public boolean complete(@Nullable T value) {
        final List<CompletionListener<? super T>> listeners;
        synchronized (mLock) {
            if (mDone) {
                return false;
            }
            mDone = true;
            mValue = value;
            listeners = mListeners;
            mListeners = null;
        }
        notifyListeners(listeners, value, null);
        return true;
    }

    /** Completes the future with {@code error}; returns false if it was already completed. */
    public boolean completeExceptionally(@NonNull Throwable error) {
        final List<CompletionListener<? super T>> listeners;
        synchronized (mLock) {
            if (mDone) {
                return false;
            }
            mDone = true;
            mError = error;
            listeners = mListeners;
            mListeners = null;
        }
        notifyListeners(listeners, null, error);
        return true;
    }

    /**
     * Registers {@code listener} to run when the future completes. If it is already complete, the
     * listener runs immediately on the calling thread.
     */
    @NonNull
    public TerminalFuture<T> whenComplete(@NonNull CompletionListener<? super T> listener) {
        final boolean runNow;
        final T value;
        final Throwable error;
        synchronized (mLock) {
            if (mDone) {
                runNow = true;
                value = mValue;
                error = mError;
            } else {
                runNow = false;
                value = null;
                error = null;
                if (mListeners == null) {
                    mListeners = new ArrayList<>(1);
                }
                mListeners.add(listener);
            }
        }
        if (runNow) {
            notifyListener(listener, value, error);
        }
        return this;
    }

    public boolean isDone() {
        synchronized (mLock) {
            return mDone;
        }
    }

    public boolean isCompletedExceptionally() {
        synchronized (mLock) {
            return mDone && mError != null;
        }
    }

    /**
     * Waits for completion and returns the value.
     *
     * @throws ExecutionException if the future completed with an error.
     */
    @Nullable
    public T get() throws InterruptedException, ExecutionException {
        synchronized (mLock) {
            while (!mDone) {
                mLock.wait();
            }
            if (mError != null) {
                throw new ExecutionException(mError);
            }
            return mValue;
        }
    }

    /**
     * Waits up to {@code timeout} for completion and returns the value.
     *
     * @throws TimeoutException if the future did not complete in time.
     * @throws ExecutionException if the future completed with an error.
     */
    @Nullable
    public T get(long timeout, @NonNull TimeUnit unit)
            throws InterruptedException, ExecutionException, TimeoutException {
        final long deadlineNanos = System.nanoTime() + unit.toNanos(timeout);
        synchronized (mLock) {
            while (!mDone) {
                final long remainingNanos = deadlineNanos - System.nanoTime();
                if (remainingNanos <= 0L) {
                    throw new TimeoutException();
                }
                final long millis = remainingNanos / 1_000_000L;
                final int nanos = (int) (remainingNanos % 1_000_000L);
                mLock.wait(millis, nanos);
            }
            if (mError != null) {
                throw new ExecutionException(mError);
            }
            return mValue;
        }
    }

    private static <T> void notifyListeners(
            @Nullable List<CompletionListener<? super T>> listeners,
            @Nullable T value,
            @Nullable Throwable error) {
        if (listeners == null) {
            return;
        }
        for (int i = 0, size = listeners.size(); i < size; i++) {
            notifyListener(listeners.get(i), value, error);
        }
    }

    private static <T> void notifyListener(
            @NonNull CompletionListener<? super T> listener,
            @Nullable T value,
            @Nullable Throwable error) {
        try {
            listener.onComplete(value, error);
        } catch (RuntimeException ignored) {
            // Completion must not be disrupted by a listener failure.
        }
    }
}
