package com.termux.shared.net.socket.local;

import com.termux.shared.markdown.MarkdownUtils;

import android.content.Context;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.shared.errors.Error;
import com.termux.shared.jni.models.JniResult;
import com.termux.shared.logger.Logger;

/**
 * Manager for an AF_UNIX/SOCK_STREAM local server.
 *
 * Usage:
 * 1. Implement the {@link ILocalSocketManager} that will receive call backs from the server including
 *    when client connects via {@link ILocalSocketManager#onClientAccepted(LocalSocketManager, LocalClientSocket)}.
 *    Optionally extend the {@link LocalSocketManagerClientBase} class that provides base implementation.
 * 2. Create a {@link LocalSocketRunConfig} instance with the run config of the server.
 * 3. Create a {@link LocalSocketManager} instance and call {@link #start()}.
 * 4. Stop server if needed with a call to {@link #stop()}.
 */
public class LocalSocketManager {

    public static final String LOG_TAG = "LocalSocketManager";

    /** The native JNI local socket library. */
    protected static String localSocketLibrary = "local-socket";

    /** Whether {@link #localSocketLibrary} has been loaded. */
    protected static boolean localSocketLibraryLoaded;

    @NonNull protected final Context mContext;
    @NonNull protected final LocalSocketRunConfig mLocalSocketRunConfig;
    @NonNull protected final LocalServerSocket mServerSocket;
    @NonNull protected final ILocalSocketManager mLocalSocketManagerClient;
    @NonNull protected final Thread.UncaughtExceptionHandler mLocalSocketManagerClientThreadUEH;
    protected boolean mIsRunning;

    public LocalSocketManager(@NonNull Context context, @NonNull LocalSocketRunConfig localSocketRunConfig) {
        mContext = context.getApplicationContext();
        mLocalSocketRunConfig = localSocketRunConfig;
        mServerSocket = new LocalServerSocket(this);
        mLocalSocketManagerClient = mLocalSocketRunConfig.getLocalSocketManagerClient();
        mLocalSocketManagerClientThreadUEH = getLocalSocketManagerClientThreadUEHOrDefault();
        mIsRunning = false;
    }

    /**
     * Create the {@link LocalServerSocket} and start listening for new {@link LocalClientSocket}.
     */
    public synchronized Error start() {
        Logger.logDebugExtended(LOG_TAG, "start\n" + mLocalSocketRunConfig);

        if (!localSocketLibraryLoaded) {
            try {
                Logger.logDebug(LOG_TAG, "Loading \"" + localSocketLibrary + "\" library");
                System.loadLibrary(localSocketLibrary);
                localSocketLibraryLoaded = true;
            } catch (java.lang.Error t) {
                Error error = LocalSocketErrno.ERRNO_START_LOCAL_SOCKET_LIB_LOAD_FAILED_WITH_EXCEPTION.getError(t, localSocketLibrary,  t.getMessage());
                Logger.logErrorExtended(LOG_TAG, error.getErrorLogString());
                return error;
            }
        }

        mIsRunning = true;
        return mServerSocket.start();
    }

    /**
     * Stop the {@link LocalServerSocket} and stop listening for new {@link LocalClientSocket}.
     */
    public synchronized Error stop() {
        if (mIsRunning) {
            Logger.logDebugExtended(LOG_TAG, "stop\n" + mLocalSocketRunConfig);
            mIsRunning = false;
            return mServerSocket.stop();
        }
        return null;
    }

    /*
     Note: Exceptions thrown from JNI must be caught with Throwable class instead of Exception,
     otherwise exception will be sent to UncaughtExceptionHandler of the thread.
    */

    /**
     * Creates an AF_UNIX/SOCK_STREAM local server socket at {@code path}, with the specified backlog.
     *
     * @param path absolute filesystem path, or abstract-namespace name (leading {@code \0}); max 108 bytes (sun_path).
     * @param backlog pending-connection queue length; must be greater than 0 (may be ignored by the kernel).
     * @return {@link JniResult} with {@link JniResult#intData} = server fd on success.
     */
    @Nullable
    public static JniResult createServerSocket(@NonNull String serverTitle, @NonNull byte[] path, int backlog) {
        return callNativeMethod("createServerSocketNative", () -> createServerSocketNative(serverTitle, path, backlog));
    }

    /**
     * Closes the socket with fd.
     *
     * @return {@link JniResult} with {@link JniResult#retval} 0 on success.
     */
    @Nullable
    public static JniResult closeSocket(@NonNull String serverTitle, int fd) {
        return callNativeMethod("closeSocketNative", () -> closeSocketNative(serverTitle, fd));
    }

    /**
     * Accepts a connection on the supplied server socket fd.
     *
     * @return {@link JniResult} with {@link JniResult#intData} = client fd on success.
     */
    @Nullable
    public static JniResult accept(@NonNull String serverTitle, int fd) {
        return callNativeMethod("acceptNative", () -> acceptNative(serverTitle, fd));
    }

    /**
     * Read up to {@code data.length} bytes; short reads are not errors (EOF yields 0). On error
     * {@link JniResult#errno}/{@link JniResult#errmsg} are set. Fails if the deadline elapses
     * before all available data is read.
     *
     * @param deadline milliseconds since epoch.
     * @return {@link JniResult} with {@link JniResult#intData} = bytes read on success.
     */
    @Nullable
    public static JniResult read(@NonNull String serverTitle, int fd, @NonNull byte[] data, long deadline) {
        return callNativeMethod("readNative", () -> readNative(serverTitle, fd, data, deadline));
    }

    /**
     * Send {@code data}; on error {@link JniResult#errno}/{@link JniResult#errmsg} are set. Fails
     * if the deadline elapses before all data is sent.
     *
     * @param deadline milliseconds since epoch.
     * @return {@link JniResult} with {@link JniResult#retval} 0 on success.
     */
    @Nullable
    public static JniResult send(@NonNull String serverTitle, int fd, @NonNull byte[] data, long deadline) {
        return callNativeMethod("sendNative", () -> sendNative(serverTitle, fd, data, deadline));
    }

    /**
     * Bytes available to read on the socket.
     *
     * @return {@link JniResult} with {@link JniResult#intData} = bytes available on success.
     */
    @Nullable
    public static JniResult available(@NonNull String serverTitle, int fd) {
        return callNativeMethod("availableNative", () -> availableNative(serverTitle, fd));
    }

    /**
     * Set receiving (SO_RCVTIMEO) timeout in milliseconds for socket.
     *
     * @return {@link JniResult} with {@link JniResult#retval} 0 on success.
     */
    @Nullable
    public static JniResult setSocketReadTimeout(@NonNull String serverTitle, int fd, int timeout) {
        return callNativeMethod("setSocketReadTimeoutNative", () -> setSocketReadTimeoutNative(serverTitle, fd, timeout));
    }

    /**
     * Set sending (SO_SNDTIMEO) timeout in milliseconds for fd.
     *
     * @return {@link JniResult} with {@link JniResult#retval} 0 on success.
     */
    @Nullable
    public static JniResult setSocketSendTimeout(@NonNull String serverTitle, int fd, int timeout) {
        return callNativeMethod("setSocketSendTimeoutNative", () -> setSocketSendTimeoutNative(serverTitle, fd, timeout));
    }

    /**
     * Fill {@code peerCred} with the peer credentials of the socket.
     *
     * @return {@link JniResult} with {@link JniResult#retval} 0 on success.
     */
    @Nullable
    public static JniResult getPeerCred(@NonNull String serverTitle, int fd, PeerCred peerCred) {
        return callNativeMethod("getPeerCredNative", () -> getPeerCredNative(serverTitle, fd, peerCred));
    }

    /** Wrapper for {@link #onError(LocalClientSocket, Error)} for {@code null} {@link LocalClientSocket}. */
    public void onError(@NonNull Error error) {
        onError(null, error);
    }

    /** Wrapper to call {@link ILocalSocketManager#onError(LocalSocketManager, LocalClientSocket, Error)} in a new thread. */
    public void onError(@Nullable LocalClientSocket clientSocket, @NonNull Error error) {
        startLocalSocketManagerClientThread(() ->
            mLocalSocketManagerClient.onError(this, clientSocket, error));
    }

    /** Wrapper to call {@link ILocalSocketManager#onDisallowedClientConnected(LocalSocketManager, LocalClientSocket, Error)} in a new thread. */
    public void onDisallowedClientConnected(@NonNull LocalClientSocket clientSocket, @NonNull Error error) {
        startLocalSocketManagerClientThread(() ->
            mLocalSocketManagerClient.onDisallowedClientConnected(this, clientSocket, error));
    }

    /** Wrapper to call {@link ILocalSocketManager#onClientAccepted(LocalSocketManager, LocalClientSocket)} in a new thread. */
    public void onClientAccepted(@NonNull LocalClientSocket clientSocket) {
        startLocalSocketManagerClientThread(() ->
            mLocalSocketManagerClient.onClientAccepted(this, clientSocket));
    }

    /** All client accept logic runs on separate threads so incoming accepts are not blocked. */
    public void startLocalSocketManagerClientThread(@NonNull Runnable runnable) {
        Thread thread = new Thread(runnable);
        thread.setUncaughtExceptionHandler(getLocalSocketManagerClientThreadUEH());
        try {
            thread.start();
        } catch (Exception e) {
            Logger.logStackTraceWithMessage(LOG_TAG, "LocalSocketManagerClientThread start failed", e);
        }
    }

    public Context getContext() {
        return mContext;
    }

    public LocalSocketRunConfig getLocalSocketRunConfig() {
        return mLocalSocketRunConfig;
    }

    public Thread.UncaughtExceptionHandler getLocalSocketManagerClientThreadUEH() {
        return mLocalSocketManagerClientThreadUEH;
    }

    /** Client-provided UEH, or a default that just logs the exception. */
    protected Thread.UncaughtExceptionHandler getLocalSocketManagerClientThreadUEHOrDefault() {
        Thread.UncaughtExceptionHandler uncaughtExceptionHandler =
            mLocalSocketManagerClient.getLocalSocketManagerClientThreadUEH(this);
        if (uncaughtExceptionHandler == null)
        {
            uncaughtExceptionHandler = (t, e) ->
                Logger.logStackTraceWithMessage(LOG_TAG, "Uncaught exception for " + t + " in " + mLocalSocketRunConfig.getTitle() + " server", e);
        }
        return uncaughtExceptionHandler;
    }

    public boolean isRunning() {
        return mIsRunning;
    }

    /** Log a socket close error when requested and return it unchanged. */
    @NonNull
    static Error logSocketCloseErrorIfNeeded(@NonNull Error error, boolean logErrorMessage,
                                             @NonNull String logTag) {
        if (logErrorMessage) {
            Logger.logErrorExtended(logTag, error.getErrorLogString());
        }
        return error;
    }

    /** Get an error log {@link String} for the {@link LocalSocketManager}. */
    public static String getErrorLogString(@NonNull Error error,
                                           @NonNull LocalSocketRunConfig localSocketRunConfig,
                                           @Nullable LocalClientSocket clientSocket) {
        StringBuilder logString = new StringBuilder();

        logString.append(localSocketRunConfig.getTitle()).append(" Socket Server Error:\n");
        logString.append(error.getErrorLogString());
        logString.append(MarkdownUtils.SUBSECTION_SEPARATOR);

        logString.append(localSocketRunConfig.getLogString());

        if (clientSocket != null) {
            logString.append(MarkdownUtils.SUBSECTION_SEPARATOR);
            logString.append(clientSocket.getLogString());
        }

        return logString.toString();
    }

    /** Get an error markdown {@link String} for the {@link LocalSocketManager}. */
    public static String getErrorMarkdownString(@NonNull Error error,
                                                @NonNull LocalSocketRunConfig localSocketRunConfig,
                                                @Nullable LocalClientSocket clientSocket) {
        StringBuilder markdownString = new StringBuilder();

        markdownString.append(error.getErrorMarkdownString());
        markdownString.append("\n##\n\n\n");

        markdownString.append(localSocketRunConfig.getMarkdownString());

        if (clientSocket != null) {
            markdownString.append(MarkdownUtils.SUBSECTION_SEPARATOR);
            markdownString.append(clientSocket.getMarkdownString());
        }

        return markdownString.toString();
    }

    private interface NativeCall {
        JniResult call();
    }

    private static JniResult callNativeMethod(String nativeMethodName, NativeCall nativeCall) {
        try {
            return nativeCall.call();
        } catch (Exception | java.lang.Error t) {
            String message = "Exception in " + nativeMethodName + "()";
            Logger.logStackTraceWithMessage(LOG_TAG, message, t);
            return new JniResult(message, t);
        }
    }

    @Nullable private static native JniResult createServerSocketNative(@NonNull String serverTitle, @NonNull byte[] path, int backlog);

    @Nullable private static native JniResult closeSocketNative(@NonNull String serverTitle, int fd);

    @Nullable private static native JniResult acceptNative(@NonNull String serverTitle, int fd);

    @Nullable private static native JniResult readNative(@NonNull String serverTitle, int fd, @NonNull byte[] data, long deadline);

    @Nullable private static native JniResult sendNative(@NonNull String serverTitle, int fd, @NonNull byte[] data, long deadline);

    @Nullable private static native JniResult availableNative(@NonNull String serverTitle, int fd);

    private static native JniResult setSocketReadTimeoutNative(@NonNull String serverTitle, int fd, int timeout);

    @Nullable private static native JniResult setSocketSendTimeoutNative(@NonNull String serverTitle, int fd, int timeout);

    @Nullable private static native JniResult getPeerCredNative(@NonNull String serverTitle, int fd, PeerCred peerCred);

}
