package com.termux.shared.net.socket.local;

import androidx.annotation.NonNull;

import com.termux.shared.errors.Error;
import com.termux.shared.file.FileUtils;
import com.termux.shared.jni.models.JniResult;
import com.termux.shared.logger.Logger;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/** The server socket for {@link LocalSocketManager}. */
public class LocalServerSocket implements Closeable {

    public static final String LOG_TAG = "LocalServerSocket";

    @NonNull protected final LocalSocketManager mLocalSocketManager;
    @NonNull protected final LocalSocketRunConfig mLocalSocketRunConfig;
    @NonNull protected final ILocalSocketManager mLocalSocketManagerClient;
    @NonNull protected final Thread mClientSocketListener;

    /**
     * The required permissions for server socket file parent directory.
     * Creation of a new socket will fail if the server starter app process does not have
     * write and search (execute) permission on the directory in which the socket is created.
     */
    public static final String SERVER_SOCKET_PARENT_DIRECTORY_PERMISSIONS = "rwx";

    protected LocalServerSocket(@NonNull LocalSocketManager localSocketManager) {
        mLocalSocketManager = localSocketManager;
        mLocalSocketRunConfig = localSocketManager.getLocalSocketRunConfig();
        mLocalSocketManagerClient = mLocalSocketRunConfig.getLocalSocketManagerClient();
        mClientSocketListener = new Thread(new ClientSocketListener());
    }

    /** Start server by creating server socket. */
    public synchronized Error start() {
        Logger.logDebug(LOG_TAG, "start");

        final String path = mLocalSocketRunConfig.getPath();
        if (path == null || path.isEmpty()) {
            return LocalSocketErrno.ERRNO_SERVER_SOCKET_PATH_NULL_OR_EMPTY.getError(mLocalSocketRunConfig.getTitle());
        }
        final String socketPath = mLocalSocketRunConfig.isAbstractNamespaceSocket()
                ? path : FileUtils.getCanonicalPath(path, null);
        final int backlog = mLocalSocketRunConfig.getBacklog();

        final Error configError = validateStartConfig(socketPath, backlog);
        if (configError != null) {
            return configError;
        }

        if (!mLocalSocketRunConfig.isAbstractNamespaceSocket()) {
            final Error fileError = prepareServerSocketFile(socketPath);
            if (fileError != null) {
                return fileError;
            }
        }

        return bindServerSocket(socketPath, backlog);
    }

    private Error validateStartConfig(String path, int backlog) {
        // On Linux, sun_path is 108 bytes (UNIX_PATH_MAX) in size, so do an early check here to
        // prevent useless parent directory creation since createServerSocket() call will fail since
        // there is a native check as well.
        if (path.getBytes(StandardCharsets.UTF_8).length > 108) {
            return LocalSocketErrno.ERRNO_SERVER_SOCKET_PATH_TOO_LONG.getError(mLocalSocketRunConfig.getTitle(), path);
        }
        if (backlog <= 0) {
            return LocalSocketErrno.ERRNO_SERVER_SOCKET_BACKLOG_INVALID.getError(mLocalSocketRunConfig.getTitle(), backlog);
        }
        if (!mLocalSocketRunConfig.isAbstractNamespaceSocket() && !path.startsWith("/")) {
            return LocalSocketErrno.ERRNO_SERVER_SOCKET_PATH_NOT_ABSOLUTE.getError(mLocalSocketRunConfig.getTitle(), path);
        }
        return null;
    }

    private Error prepareServerSocketFile(String path) {
        // Create the server socket file parent directory and set SERVER_SOCKET_PARENT_DIRECTORY_PERMISSIONS if missing
        final String socketParentPath = new File(path).getParent();
        final Error error = FileUtils.validateDirectoryFileExistenceAndPermissions(mLocalSocketRunConfig.getTitle() + " server socket file parent",
            socketParentPath,
            null, true,
            SERVER_SOCKET_PARENT_DIRECTORY_PERMISSIONS, true, true,
            false, false);
        if (error != null) {
            return error;
        }
        // Delete the server socket file to stop any existing servers and for bind() to succeed
        return deleteServerSocketFile();
    }

    private Error bindServerSocket(String path, int backlog) {
        final JniResult result = LocalSocketManager.createServerSocket(mLocalSocketRunConfig.getLogTitle() + " (server)",
            path.getBytes(StandardCharsets.UTF_8), backlog);
        if (JniResult.isFailure(result)) {
            return LocalSocketErrno.ERRNO_CREATE_SERVER_SOCKET_FAILED.getError(mLocalSocketRunConfig.getTitle(), JniResult.getErrorString(result));
        }

        final int fd = result.intData;
        if (fd < 0) {
            return LocalSocketErrno.ERRNO_SERVER_SOCKET_FD_INVALID.getError(fd, mLocalSocketRunConfig.getTitle());
        }

        // Update fd to signify that server socket has been created successfully
        mLocalSocketRunConfig.setFD(fd);

        mClientSocketListener.setUncaughtExceptionHandler(mLocalSocketManager.getLocalSocketManagerClientThreadUEH());

        try {
            mClientSocketListener.start();
        } catch (Exception e) {
            Logger.logStackTraceWithMessage(LOG_TAG, "mClientSocketListener start failed", e);
        }

        return null;
    }

    public synchronized Error stop() {
        Logger.logDebug(LOG_TAG, "stop");

        try {
            mClientSocketListener.interrupt();
        } catch (Exception ignored) { /* Ignored. */ }

        Error error = closeServerSocket(false);
        if (error != null)
        {
            return error;
        }

        return deleteServerSocketFile();
    }

    public synchronized Error closeServerSocket(boolean logErrorMessage) {
        Logger.logDebug(LOG_TAG, "closeServerSocket");

        try {
            close();
        } catch (IOException e) {
            Error error = LocalSocketErrno.ERRNO_CLOSE_SERVER_SOCKET_FAILED_WITH_EXCEPTION.getError(e, mLocalSocketRunConfig.getTitle(), e.getMessage());
            if (logErrorMessage)
            {
                Logger.logErrorExtended(LOG_TAG, error.getErrorLogString());
            }
            return error;
        }

        return null;
    }

    @Override
    public synchronized void close() throws IOException {
        Logger.logDebug(LOG_TAG, "close");

        int fd = mLocalSocketRunConfig.getFD();

        if (fd >= 0) {
            JniResult result = LocalSocketManager.closeSocket(mLocalSocketRunConfig.getLogTitle() + " (server)", fd);
            if (JniResult.isFailure(result)) {
                throw new IOException(JniResult.getErrorString(result));
            }
            // Update fd to signify that server socket has been closed
            mLocalSocketRunConfig.setFD(-1);
        }
    }

    /**
     * Delete server socket file if not an abstract namespace socket. This will cause any existing
     * running server to stop.
     */
    private Error deleteServerSocketFile() {
        if (!mLocalSocketRunConfig.isAbstractNamespaceSocket())
        {
            return FileUtils.deleteSocketFile(mLocalSocketRunConfig.getTitle() + " server socket file", mLocalSocketRunConfig.getPath(), true);
        }
        else
        {
            return null;
        }
    }

    /** Listen and accept new {@link LocalClientSocket}. */
    public LocalClientSocket accept() {
        Logger.logVerbose(LOG_TAG, "accept");

        int clientFD;
        while (true) {
            // If server socket closed
            int fd = mLocalSocketRunConfig.getFD();
            if (fd < 0) {
                return null;
            }

            JniResult result = LocalSocketManager.accept(mLocalSocketRunConfig.getLogTitle() + " (client)", fd);
            if (JniResult.isFailure(result)) {
                mLocalSocketManager.onError(
                    LocalSocketErrno.ERRNO_ACCEPT_CLIENT_SOCKET_FAILED.getError(mLocalSocketRunConfig.getTitle(), JniResult.getErrorString(result)));
                continue;
            }

            clientFD = result.intData;
            if (clientFD < 0) {
                mLocalSocketManager.onError(
                    LocalSocketErrno.ERRNO_CLIENT_SOCKET_FD_INVALID.getError(clientFD, mLocalSocketRunConfig.getTitle()));
                continue;
            }

            PeerCred peerCred = new PeerCred();
            result = LocalSocketManager.getPeerCred(mLocalSocketRunConfig.getLogTitle() + " (client)", clientFD, peerCred);
            if (JniResult.isFailure(result)) {
                reportErrorAndCloseClientFd(clientFD,
                    LocalSocketErrno.ERRNO_GET_CLIENT_SOCKET_PEER_UID_FAILED.getError(mLocalSocketRunConfig.getTitle(), JniResult.getErrorString(result)));
                continue;
            }

            int peerUid = peerCred.uid;
            if (peerUid < 0) {
                reportErrorAndCloseClientFd(clientFD,
                    LocalSocketErrno.ERRNO_CLIENT_SOCKET_PEER_UID_INVALID.getError(peerUid, mLocalSocketRunConfig.getTitle()));
                continue;
            }

            LocalClientSocket clientSocket =  new LocalClientSocket(mLocalSocketManager, clientFD, peerCred);
            Logger.logVerbose(LOG_TAG, "Client socket accept for \"" + mLocalSocketRunConfig.getTitle() + "\" server\n" + clientSocket.getLogString());

            // Only allow connection if the peer has the same uid as server app's user id or root user id
            if (peerUid != mLocalSocketManager.getContext().getApplicationInfo().uid && peerUid != 0) {
                mLocalSocketManager.onDisallowedClientConnected(clientSocket,
                    LocalSocketErrno.ERRNO_CLIENT_SOCKET_PEER_UID_DISALLOWED.getError(clientSocket.getPeerCred().getMinimalString(),
                        mLocalSocketManager.getLocalSocketRunConfig().getTitle()));
                clientSocket.closeClientSocket(true);
                continue;
            }

            return clientSocket;
        }
    }

    private void reportErrorAndCloseClientFd(int clientFD, Error error) {
        mLocalSocketManager.onError(error);
        LocalClientSocket.closeClientSocket(mLocalSocketManager, clientFD);
    }

    private boolean handleClientSocketError(LocalClientSocket clientSocket, Error error) {
        if (error == null)
        {
            return false;
        }
        mLocalSocketManager.onError(clientSocket, error);
        clientSocket.closeClientSocket(true);
        return true;
    }

    /** The {@link LocalClientSocket} listener {@link java.lang.Runnable} for {@link LocalServerSocket}. */
    protected class ClientSocketListener implements Runnable {

        @Override
        public void run() {
            try {
                Logger.logVerbose(LOG_TAG, "ClientSocketListener start");

                while (!Thread.currentThread().isInterrupted()) {
                    LocalClientSocket clientSocket = null;
                    try {
                        clientSocket = null;
                        clientSocket = accept();
                        // If server socket is closed, then stop listener thread.
                        if (clientSocket == null)
                        {
                            break;
                        }

                        if (handleClientSocketError(clientSocket, clientSocket.setReadTimeout()))
                        {
                            continue;
                        }

                        if (handleClientSocketError(clientSocket, clientSocket.setWriteTimeout()))
                        {
                            continue;
                        }

                        // Start new thread for client logic and pass control to ILocalSocketManager implementation
                        mLocalSocketManager.onClientAccepted(clientSocket);
                    } catch (Exception | java.lang.Error t) {
                        mLocalSocketManager.onError(clientSocket,
                            LocalSocketErrno.ERRNO_CLIENT_SOCKET_LISTENER_FAILED_WITH_EXCEPTION.getError(t, mLocalSocketRunConfig.getTitle(), t.getMessage()));
                        if (clientSocket != null)
                        {
                            clientSocket.closeClientSocket(true);
                        }
                    }
                }
            } catch (Exception ignored) {
                // Ignored.
            } finally {
                try {
                    close();
                } catch (Exception ignored) { /* Ignored. */ }
            }

            Logger.logVerbose(LOG_TAG, "ClientSocketListener end");
        }

        protected ClientSocketListener() {}
    }

}
