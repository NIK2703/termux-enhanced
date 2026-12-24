package com.termux.app;

import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.res.Resources;
import android.net.wifi.WifiManager;
import android.os.Binder;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.PowerManager;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.R;
import com.termux.app.bubble.TermuxBubbleManager;
import com.termux.app.bubble.TermuxBubbleReceiver;
import com.termux.app.event.SystemEventReceiver;
import com.termux.app.notification.TermuxTerminalNotificationDispatcher;
import com.termux.app.terminal.io.SessionUiStateStore;
import com.termux.app.terminal.session.TerminalStateSnapshotStore;
import com.termux.shared.termux.plugins.TermuxPluginUtils;
import com.termux.shared.data.IntentUtils;
import com.termux.shared.net.uri.UriUtils;
import com.termux.shared.errors.Errno;
import com.termux.shared.shell.ShellUtils;
import com.termux.shared.shell.command.runner.app.AppShell;
import com.termux.shared.termux.settings.properties.TermuxAppSharedProperties;
import com.termux.shared.termux.shell.command.environment.TermuxShellEnvironment;
import com.termux.shared.termux.shell.TermuxShellUtils;
import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.termux.TermuxConstants.TERMUX_APP.TERMUX_ACTIVITY;
import com.termux.shared.termux.TermuxConstants.TERMUX_APP.TERMUX_SERVICE;
import com.termux.shared.termux.settings.preferences.TermuxAppSharedPreferences;
import com.termux.shared.termux.shell.TermuxShellManager;
import com.termux.shared.termux.shell.command.runner.terminal.TermuxSession;
import com.termux.shared.termux.terminal.TermuxTerminalSessionClientBase;
import com.termux.shared.logger.Logger;
import com.termux.shared.notification.NotificationUtils;
import com.termux.shared.android.PermissionUtils;
import com.termux.shared.data.DataUtils;
import com.termux.shared.shell.command.ExecutionCommand;
import com.termux.shared.shell.command.ExecutionCommand.Runner;
import com.termux.shared.shell.command.ExecutionCommand.ShellCreateMode;
import com.termux.terminal.TerminalNotification;
import com.termux.terminal.TerminalSession;
import com.termux.terminal.TerminalSessionClient;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import com.termux.app.terminal.session.TermuxTerminalSessionActivityClient;
import com.termux.app.terminal.shared.Osc133TabFilter;

/**
 * A service holding a list of {@link TermuxSession} in {@link TermuxShellManager#mTermuxSessions} and background {@link AppShell}
 * in {@link TermuxShellManager#mTermuxTasks}, showing a foreground notification while running so that it is not terminated.
 * The user interacts with the session through {@link TermuxActivity}, but this service may outlive
 * the activity when the user or the system disposes of the activity. In that case the user may
 * restart {@link TermuxActivity} later to yet again access the sessions.
 * <p/>
 * In order to keep both terminal sessions and spawned processes (who may outlive the terminal sessions) alive as long
 * as wanted by the user this service is a foreground service, {@link Service#startForeground(int, Notification)}.
 * <p/>
 * Optionally may hold a wake and a wifi lock, in which case that is shown in the notification - see
 * {@link ServiceNotifications#build()}.
 */
public final class TermuxService extends Service implements AppShell.AppShellClient, TermuxSession.TermuxSessionClient {

    /** This service is only bound from inside the same process and never uses IPC. */
    public class LocalBinder extends Binder {
        public final TermuxService service = TermuxService.this;
        public LocalBinder() {}
    }

    private final IBinder mBinder = new LocalBinder();

    private final Handler mHandler = new Handler();

    /**
     * Full {@link TerminalSessionClient} implementations holding activity references.
     *
     * <p>A <em>list</em>, not a single field: the full-screen {@link TermuxActivity} and the
     * floating bubble window are two independent windows over one service, and a single field
     * would let the second window steal the reference from the first (its terminal would then
     * silently stop repainting). Non-{@link TerminalSessionClient} notifications are delivered to
     * all bound windows; references must be cleared on unbind since the service outlives activities.
     */
    private final CopyOnWriteArrayList<TermuxTerminalSessionActivityClient> mTermuxTerminalSessionActivityClients = new CopyOnWriteArrayList<>();

    /** The basic implementation of the {@link TerminalSessionClient} interface to be used by {@link TerminalSession}
     * that does not hold activity references and only a service reference.
     */
    private final TermuxTerminalSessionServiceClient mTermuxTerminalSessionServiceClient = new TermuxTerminalSessionServiceClient(this);

    /** The {@link TerminalSessionClient} implementation that may require a {@link Service}. */
    public static final class TermuxTerminalSessionServiceClient extends TermuxTerminalSessionClientBase {

        private final TermuxService mService;

        public TermuxTerminalSessionServiceClient(TermuxService service) {
            mService = service;
        }

        @Override
        public void setTerminalShellPid(@NonNull TerminalSession terminalSession, int pid) {
            TermuxSession termuxSession = mService.getTermuxSessionForTerminalSession(terminalSession);
            if (termuxSession != null)
            {
                termuxSession.getExecutionCommand().mPid = pid;
            }
        }

        /**
         * Post a notification a terminal program asked for (kitty OSC 99). Here rather than on the
         * activity client because this is the mux's primary: it lives as long as the service, so a
         * notification still arrives when Termux is backgrounded with no activity bound.
         */
        @Override
        public void onNotification(@NonNull TerminalSession terminalSession, @NonNull TerminalNotification notification) {
            TermuxTerminalNotificationDispatcher.post(mService, terminalSession, notification);
        }

        /**
         * Post an OSC 133 command result notification. Only a genuinely completed command is
         * announced: cancelled and unknown completions are ignored, while success and error use
         * the same dispatcher, channel and notification settings as OSC 99.
         */
        @Override
        public void onTerminalCommandFinished(@NonNull TerminalSession session, int exitCode,
                                              long generation, @Nullable String commandLine,
                                              @Nullable String error) {
            final int status = session.getGhosttyCommandStatus();
            if (status != TerminalSession.GHOSTTY_COMMAND_STATUS_SUCCESS
                    && status != TerminalSession.GHOSTTY_COMMAND_STATUS_ERROR) {
                return;
            }
            TermuxTerminalNotificationDispatcher.postCommandFinished(
                mService, session, commandLine,
                status == TerminalSession.GHOSTTY_COMMAND_STATUS_ERROR);
        }

        /**
         * The displayed tab name (shell title or user rename) drives the OSC 133 tab prefix
         * rules, so re-evaluate the status rule whenever it changes.
         */
        @Override
        public void onTitleChanged(@NonNull TerminalSession updatedSession) {
            mService.applyOsc133Filters(updatedSession);
        }
    }

    /**
     * The single {@link TerminalSessionClient} handed to every {@link TerminalSession}: a session
     * holds exactly one client, so a second surface (the bubble) cannot replace it without
     * freezing whichever surface lost the slot. The mux fans every callback out to
     * {@link #mTermuxTerminalSessionServiceClient} (primary, owns pid bookkeeping, works with no
     * window bound) plus every window registered as a secondary via
     * {@link #setTermuxTerminalSessionClient}.
     */
    private final MuxClient mMuxClient = new MuxClient();

    private TermuxAppSharedProperties mProperties;

    private TermuxShellManager mShellManager;

    /**
     * Parsed OSC 133 tab prefix rules. Refreshed when the rules change rather than read on every
     * shell title update (titles can fire 10-30 times a second).
     */
    private volatile List<Osc133TabFilter> mOsc133Filters = Collections.emptyList();

    /** The wake lock and Wi-Fi lock are always acquired and released together. */
    private final WakeLocks mWakeLocks = new WakeLocks();

    /** Builds and updates the foreground notification. */
    private final ServiceNotifications mNotifications = new ServiceNotifications();

    /** If the user has executed the {@link TERMUX_SERVICE#ACTION_STOP_SERVICE} intent. */
    boolean mWantsToStop = false;

    /** @return true while the service is shutting down (Exit action was fired). */
    public boolean isWantsToStop() {
        return mWantsToStop;
    }

    private static final String LOG_TAG = "TermuxService";

    /** Outcome of {@link #resolveExistingShell}: abort means the command already failed. */
    private static final class ShellReuseResult<T> {
        final boolean abort;
        @Nullable
        final T existing;

        ShellReuseResult(boolean abort, @Nullable T existing) {
            this.abort = abort;
            this.existing = existing;
        }
    }

    /**
     * Shared preamble of {@link #executeTermuxTaskCommand} / {@link #executeTermuxSessionCommand}:
     * log, default {@code shellName}, resolve the shell create mode, and reuse an existing shell
     * when the mode requires a name match.
     */
    @Nullable
    private <T> ShellReuseResult<T> resolveExistingShell(@NonNull ExecutionCommand executionCommand,
                                                         String modality, String kind,
                                                         Function<String, T> finder) {
        Logger.logDebug(LOG_TAG, "Executing " + modality + " \"" + executionCommand.getCommandIdAndLabelLogString() + "\" " + kind + " command");

        // Transform executable path to shell/session name, e.g. "/bin/do-something.sh" => "do-something.sh".
        if (executionCommand.shellName == null && executionCommand.executable != null)
        {
            executionCommand.shellName = ShellUtils.getExecutableBasename(executionCommand.executable);
        }

        ShellCreateMode shellCreateMode = processShellCreateMode(executionCommand);
        if (shellCreateMode == null)
        {
            return new ShellReuseResult<>(true, null);
        }

        T existing = null;
        if (ShellCreateMode.NO_SHELL_WITH_NAME.equals(shellCreateMode)) {
            existing = finder.apply(executionCommand.shellName);
            if (existing != null)
            {
                Logger.logVerbose(LOG_TAG, "Existing " + kind + " with \"" + executionCommand.shellName + "\" shell name found for shell create mode \"" + shellCreateMode.getMode() + "\"");
            }
            else
            {
                Logger.logVerbose(LOG_TAG, "No existing " + kind + " with \"" + executionCommand.shellName + "\" shell name found for shell create mode \"" + shellCreateMode.getMode() + "\"");
            }
        }
        return new ShellReuseResult<>(false, existing);
    }

    private void reportExecutionCommandFailure(@NonNull ExecutionCommand executionCommand, String kind) {
        Logger.logError(LOG_TAG, "Failed to execute new " + kind + " command for:\n" + executionCommand.getCommandIdAndLabelLogString());
        if (executionCommand.isPluginExecutionCommand)
        {
            TermuxPluginUtils.processPluginExecutionCommandError(this, LOG_TAG, executionCommand, false);
        }
        else {
            Logger.logError(LOG_TAG, "Set log level to debug or higher to see error in logs");
            Logger.logErrorPrivateExtended(LOG_TAG, executionCommand.toString());
        }
    }

    /** Remove the execution command from the pending plugin execution commands list since it has now been processed. */
    private void removePendingPluginExecutionCommand(@NonNull ExecutionCommand executionCommand) {
        if (executionCommand.isPluginExecutionCommand)
        {
            mShellManager.mPendingPluginExecutionCommands.remove(executionCommand);
        }
    }

    @Nullable
    private synchronized <T> T findShellForName(List<T> shells, String name, Function<T, String> shellNameOf) {
        if (DataUtils.isNullOrEmpty(name)) {
            return null;
        }
        for (int i = 0, len = shells.size(); i < len; i++) {
            T shell = shells.get(i);
            String shellName = shellNameOf.apply(shell);
            if (shellName != null && shellName.equals(name))
            {
                return shell;
            }
        }
        return null;
    }

    private static int indexOfTerminalSession(List<TermuxSession> sessions, @Nullable TerminalSession terminalSession) {
        if (terminalSession == null) {
            return -1;
        }

        for (int i = 0; i < sessions.size(); i++) {
            if (sessions.get(i).getTerminalSession().equals(terminalSession))
            {
                return i;
            }
        }
        return -1;
    }

    @Override
    public void onCreate() {
        Logger.logVerbose(LOG_TAG, "onCreate");

        // Until an activity binds, the service client is the primary delegate.
        mMuxClient.setPrimary(mTermuxTerminalSessionServiceClient);

        // Get Termux app SharedProperties without loading from disk since TermuxApplication handles
        // load and TermuxActivity handles reloads
        mProperties = TermuxAppSharedProperties.getProperties();

        mShellManager = TermuxShellManager.getShellManager();

        mOsc133Filters = loadOsc133Filters();

        runStartForeground();

        SystemEventReceiver.registerPackageUpdateEvents(this);
    }

    @SuppressLint("Wakelock")
    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        Logger.logDebug(LOG_TAG, "onStartCommand");

        // Run again in case service is already started and onCreate() is not called. Skipped once
        // the service has begun stopping: a command arriving on that path (the bubble state
        // refresh, for one) is delivered after the Exit action tore the notification down, and
        // publishing it again would re-post a foreground notification reporting the sessions the
        // same teardown killed.
        if (!mWantsToStop) {
            runStartForeground();
        }

        String action = null;
        if (intent != null) {
            Logger.logVerboseExtended(LOG_TAG, "Intent Received:\n" + IntentUtils.getIntentString(intent));
            action = intent.getAction();
        }

        if (action != null) {
            switch (action) {
                case TERMUX_SERVICE.ACTION_STOP_SERVICE:
                    Logger.logDebug(LOG_TAG, "ACTION_STOP_SERVICE intent received");
                    actionStopService();
                    break;
                case TERMUX_SERVICE.ACTION_WAKE_LOCK:
                    Logger.logDebug(LOG_TAG, "ACTION_WAKE_LOCK intent received");
                    mWakeLocks.acquire();
                    break;
                case TERMUX_SERVICE.ACTION_WAKE_UNLOCK:
                    Logger.logDebug(LOG_TAG, "ACTION_WAKE_UNLOCK intent received");
                    mWakeLocks.release(true);
                    break;
                case TERMUX_SERVICE.ACTION_SERVICE_EXECUTE:
                    Logger.logDebug(LOG_TAG, "ACTION_SERVICE_EXECUTE intent received");
                    actionServiceExecute(intent);
                    break;
                case TERMUX_SERVICE.ACTION_REFRESH_NOTIFICATION:
                    // runStartForeground() above only re-posts the notification; it does not force
                    // the shade to re-read its contents. mNotifications.republish() is the rebuild the
                    // service already uses for every session change and is known to re-render
                    // (build() reads the bubble state live, so no parameters needed).
                    Logger.logDebug(LOG_TAG, "ACTION_REFRESH_NOTIFICATION intent received");
                    mNotifications.republish();
                    break;
                default:
                    Logger.logError(LOG_TAG, "Invalid action: \"" + action + "\"");
                    break;
            }
        }

        // If this service really does get killed, there is no point restarting it automatically —
        // let the user do so on next start.
        return Service.START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        Logger.logVerbose(LOG_TAG, "onDestroy");

        TermuxShellUtils.clearTermuxTMPDIR(true);

        mWakeLocks.release(false);
        if (!mWantsToStop)
        {
            killAllTermuxExecutionCommands();
        }

        TermuxShellManager.onAppExit(this);
        // Session handles die with this service, so their UI state can never be read again.
        SessionUiStateStore.shared().clearAll();

        SystemEventReceiver.unregisterPackageUpdateEvents(this);

        runStopForeground();
    }

    @Override
    public IBinder onBind(Intent intent) {
        Logger.logVerbose(LOG_TAG, "onBind");
        return mBinder;
    }

    @Override
    public boolean onUnbind(Intent intent) {
        Logger.logVerbose(LOG_TAG, "onUnbind");

        // Cannot rely on {@link TermuxActivity.onDestroy()} always completing, so unset here too
        // when the LAST client unbinds — all windows are released together.
        unsetAllTermuxTerminalSessionClients();
        return false;
    }

    private void runStartForeground() {
        mNotifications.setupChannel();
        startForeground(TermuxConstants.TERMUX_APP_NOTIFICATION_ID, mNotifications.build());
    }

    private void runStopForeground() {
        stopForeground(true);
    }

    private void requestStopService() {
        Logger.logDebug(LOG_TAG, "Requesting to stop service");
        // Take the bubble down with the service: a bubble whose sessions are gone is an empty
        // terminal floating over other apps, reachable in one step via the notification's Exit.
        // No notification rebuild: the notification goes with the service, so there is nothing for
        // the rebuild to restore, and it would only race the teardown below.
        TermuxBubbleManager.cancelForShutdown(this);
        runStopForeground();
        stopSelf();
    }

    private void actionStopService() {
        mWantsToStop = true;
        killAllTermuxExecutionCommands();
        requestStopService();
    }

    /**
     * Kill all TermuxSessions and TermuxTasks by sending SIGKILL to their processes.
     *
     * <p>All sessions are killed; tasks only when a plugin expects their result (the rest keep
     * running until Android kills the app). Results are best effort: if onDestroy() is killed
     * mid-flight some may never be sent, so plugin creators (e.g. Tasker) should use timeouts.
     * Pending plugin commands not yet in the lists are cancelled and their creators notified.
     *
     * <p>Iterates over copies since items are removed inside the loop.
     */
    private synchronized void killAllTermuxExecutionCommands() {
        boolean processResult;

        Logger.logDebug(LOG_TAG, "Killing TermuxSessions=" + mShellManager.mTermuxSessions.size() +
            ", TermuxTasks=" + mShellManager.mTermuxTasks.size() +
            ", PendingPluginExecutionCommands=" + mShellManager.mPendingPluginExecutionCommands.size());

        List<TermuxSession> termuxSessions = new ArrayList<>(mShellManager.mTermuxSessions);
        List<AppShell> termuxTasks = new ArrayList<>(mShellManager.mTermuxTasks);
        List<ExecutionCommand> pendingPluginExecutionCommands = new ArrayList<>(mShellManager.mPendingPluginExecutionCommands);

        for (int i = 0; i < termuxSessions.size(); i++) {
            TermuxSession termuxSession = termuxSessions.get(i);
            TerminalSession terminalSession = termuxSession.getTerminalSession();
            ExecutionCommand executionCommand = termuxSession.getExecutionCommand();
            processResult = mWantsToStop || executionCommand.isPluginExecutionCommandWithPendingResult();
            termuxSession.killIfExecuting(this, processResult);
            // A result callback removes the session itself; every other path (and a callback
            // skipped for an already-processed command) must drop it here so the service list
            // keeps no reference to a dead session.
            if (mShellManager.mTermuxSessions.remove(termuxSession)) {
                TerminalStateSnapshotStore.shared().removeForSession(terminalSession);
                TermuxTerminalNotificationDispatcher.forgetSession(this, terminalSession.mHandle);
            }
            closeTerminalSession(terminalSession);
        }

        for (int i = 0; i < termuxTasks.size(); i++) {
            ExecutionCommand executionCommand = termuxTasks.get(i).getExecutionCommand();
            if (executionCommand.isPluginExecutionCommandWithPendingResult())
            {
                termuxTasks.get(i).killIfExecuting(this, true);
            }
            else
            {
                mShellManager.mTermuxTasks.remove(termuxTasks.get(i));
            }
        }

        for (int i = 0; i < pendingPluginExecutionCommands.size(); i++) {
            ExecutionCommand executionCommand = pendingPluginExecutionCommands.get(i);
            if (!executionCommand.shouldNotProcessResults() && executionCommand.isPluginExecutionCommandWithPendingResult()) {
                if (executionCommand.setStateFailed(Errno.ERRNO_CANCELLED.getCode(), this.getString(com.termux.shared.R.string.error_execution_cancelled))) {
                    TermuxPluginUtils.processPluginExecutionCommandResult(this, LOG_TAG, executionCommand);
                }
            }
        }
    }

    /**
     * Owns the partial power and high-performance Wi-Fi wake locks. They are always acquired and
     * released together, and the service notification reflects whether they are held.
     */
    private final class WakeLocks {

        WakeLocks() {}

        private PowerManager.WakeLock mWakeLock;
        private WifiManager.WifiLock mWifiLock;

        boolean isHeld() {
            return mWakeLock != null;
        }

        /** Acquires both locks, then refreshes the notification that reports them. */
        @SuppressLint({"WakelockTimeout", "BatteryLife"})
        void acquire() {
            if (mWakeLock != null) {
                Logger.logDebug(LOG_TAG, "Ignoring acquiring WakeLocks since they are already held");
                return;
            }

            Logger.logDebug(LOG_TAG, "Acquiring WakeLocks");

            PowerManager pm = (PowerManager) TermuxService.this.getSystemService(Context.POWER_SERVICE);
            mWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,
                TermuxConstants.TERMUX_APP_NAME.toLowerCase() + ":service-wakelock");
            mWakeLock.acquire();

            // http://tools.android.com/tech-docs/lint-in-studio-2-3#TOC-WifiManager-Leak
            WifiManager wm = (WifiManager) TermuxService.this.getApplicationContext()
                .getSystemService(Context.WIFI_SERVICE);
            mWifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF,
                TermuxConstants.TERMUX_APP_NAME.toLowerCase());
            mWifiLock.acquire();

            if (!PermissionUtils.checkIfBatteryOptimizationsDisabled(TermuxService.this)) {
                PermissionUtils.requestDisableBatteryOptimizations(TermuxService.this);
            }

            mNotifications.update();

            Logger.logDebug(LOG_TAG, "WakeLocks acquired successfully");
        }

        /** Releases both locks, optionally refreshing the notification that reports them. */
        void release(boolean updateNotification) {
            if (mWakeLock == null && mWifiLock == null) {
                Logger.logDebug(LOG_TAG, "Ignoring releasing WakeLocks since none are already held");
                return;
            }

            Logger.logDebug(LOG_TAG, "Releasing WakeLocks");

            if (mWakeLock != null) {
                mWakeLock.release();
                mWakeLock = null;
            }

            if (mWifiLock != null) {
                mWifiLock.release();
                mWifiLock = null;
            }

            if (updateNotification) {
                mNotifications.update();
            }

            Logger.logDebug(LOG_TAG, "WakeLocks released successfully");
        }
    }

    /** Process {@link TERMUX_SERVICE#ACTION_SERVICE_EXECUTE} intent to execute a shell command in
     * a foreground TermuxSession or in a background TermuxTask. */
    private void actionServiceExecute(Intent intent) {
        if (intent == null) {
            Logger.logError(LOG_TAG, "Ignoring null intent to actionServiceExecute");
            return;
        }

        ExecutionCommand executionCommand = new ExecutionCommand(TermuxShellManager.getNextShellId());

        executionCommand.executableUri = intent.getData();
        executionCommand.isPluginExecutionCommand = true;

        executionCommand.runner = IntentUtils.getStringExtraIfSet(intent, TERMUX_SERVICE.EXTRA_RUNNER,
            intent.getBooleanExtra(TERMUX_SERVICE.EXTRA_BACKGROUND, false) ? Runner.APP_SHELL.getName() : Runner.TERMINAL_SESSION.getName());
        if (Runner.runnerOf(executionCommand.runner) == null) {
            String errmsg = this.getString(R.string.error_termux_service_invalid_execution_command_runner, executionCommand.runner);
            executionCommand.setStateFailed(Errno.ERRNO_FAILED.getCode(), errmsg);
            TermuxPluginUtils.processPluginExecutionCommandError(this, LOG_TAG, executionCommand, false);
            return;
        }

        applyExecutableExtras(intent, executionCommand);

        executionCommand.workingDirectory = IntentUtils.getStringExtraIfSet(intent, TERMUX_SERVICE.EXTRA_WORKDIR, null);
        executionCommand.isFailsafe = intent.getBooleanExtra(TERMUX_ACTIVITY.EXTRA_FAILSAFE_SESSION, false);
        executionCommand.sessionAction = intent.getStringExtra(TERMUX_SERVICE.EXTRA_SESSION_ACTION);
        executionCommand.shellName = IntentUtils.getStringExtraIfSet(intent, TERMUX_SERVICE.EXTRA_SHELL_NAME, null);
        executionCommand.shellCreateMode = IntentUtils.getStringExtraIfSet(intent, TERMUX_SERVICE.EXTRA_SHELL_CREATE_MODE, null);
        executionCommand.commandLabel = IntentUtils.getStringExtraIfSet(intent, TERMUX_SERVICE.EXTRA_COMMAND_LABEL, "Execution Intent Command");
        executionCommand.commandDescription = IntentUtils.getStringExtraIfSet(intent, TERMUX_SERVICE.EXTRA_COMMAND_DESCRIPTION, null);
        executionCommand.commandHelp = IntentUtils.getStringExtraIfSet(intent, TERMUX_SERVICE.EXTRA_COMMAND_HELP, null);
        executionCommand.pluginAPIHelp = IntentUtils.getStringExtraIfSet(intent, TERMUX_SERVICE.EXTRA_PLUGIN_API_HELP, null);
        executionCommand.resultConfig.resultPendingIntent = intent.getParcelableExtra(TERMUX_SERVICE.EXTRA_PENDING_INTENT);
        executionCommand.resultConfig.resultDirectoryPath = IntentUtils.getStringExtraIfSet(intent, TERMUX_SERVICE.EXTRA_RESULT_DIRECTORY, null);
        applyResultDirectoryExtras(intent, executionCommand);

        if (executionCommand.shellCreateMode == null)
        {
            executionCommand.shellCreateMode = ShellCreateMode.ALWAYS.getMode();
        }

        mShellManager.mPendingPluginExecutionCommands.add(executionCommand);

        if (Runner.APP_SHELL.equalsRunner(executionCommand.runner))
        {
            executeTermuxTaskCommand(executionCommand);
        }
        else if (Runner.TERMINAL_SESSION.equalsRunner(executionCommand.runner))
        {
            executeTermuxSessionCommand(executionCommand);
        }
        else {
            String errmsg = getString(R.string.error_termux_service_unsupported_execution_command_runner, executionCommand.runner);
            executionCommand.setStateFailed(Errno.ERRNO_FAILED.getCode(), errmsg);
            TermuxPluginUtils.processPluginExecutionCommandError(this, LOG_TAG, executionCommand, false);
        }
    }

    private void applyExecutableExtras(Intent intent, ExecutionCommand executionCommand) {
        if (executionCommand.executableUri == null) {
            return;
        }
        Logger.logVerbose(LOG_TAG, "uri: \"" + executionCommand.executableUri + "\", path: \"" + executionCommand.executableUri.getPath() + "\", fragment: \"" + executionCommand.executableUri.getFragment() + "\"");

        // Get full path including fragment (anything after last "#")
        executionCommand.executable = UriUtils.getUriFilePathWithFragment(executionCommand.executableUri);
        executionCommand.arguments = IntentUtils.getStringArrayExtraIfSet(intent, TERMUX_SERVICE.EXTRA_ARGUMENTS, null);
        if (Runner.APP_SHELL.equalsRunner(executionCommand.runner)) {
            executionCommand.stdin = IntentUtils.getStringExtraIfSet(intent, TERMUX_SERVICE.EXTRA_STDIN, null);
        }
        executionCommand.backgroundCustomLogLevel = IntentUtils.getIntegerExtraIfSet(intent, TERMUX_SERVICE.EXTRA_BACKGROUND_CUSTOM_LOG_LEVEL, null);
    }

    private void applyResultDirectoryExtras(Intent intent, ExecutionCommand executionCommand) {
        if (executionCommand.resultConfig.resultDirectoryPath == null) {
            return;
        }
        executionCommand.resultConfig.resultSingleFile = intent.getBooleanExtra(TERMUX_SERVICE.EXTRA_RESULT_SINGLE_FILE, false);
        executionCommand.resultConfig.resultFileBasename = IntentUtils.getStringExtraIfSet(intent, TERMUX_SERVICE.EXTRA_RESULT_FILE_BASENAME, null);
        executionCommand.resultConfig.resultFileOutputFormat = IntentUtils.getStringExtraIfSet(intent, TERMUX_SERVICE.EXTRA_RESULT_FILE_OUTPUT_FORMAT, null);
        executionCommand.resultConfig.resultFileErrorFormat = IntentUtils.getStringExtraIfSet(intent, TERMUX_SERVICE.EXTRA_RESULT_FILE_ERROR_FORMAT, null);
        executionCommand.resultConfig.resultFilesSuffix = IntentUtils.getStringExtraIfSet(intent, TERMUX_SERVICE.EXTRA_RESULT_FILES_SUFFIX, null);
    }

    private void executeTermuxTaskCommand(ExecutionCommand executionCommand) {
        if (executionCommand == null) {
            return;
        }

        ShellReuseResult<AppShell> result = resolveExistingShell(executionCommand, "background", "TermuxTask",
            this::getTermuxTaskForShellName);
        if (result.abort) {
            return;
        }

        if (result.existing == null) {
            createTermuxTask(executionCommand);
        }
    }

    @Nullable
    public synchronized AppShell createTermuxTask(ExecutionCommand executionCommand) {
        if (executionCommand == null) {
            return null;
        }

        Logger.logDebug(LOG_TAG, "Creating \"" + executionCommand.getCommandIdAndLabelLogString() + "\" TermuxTask");

        if (!Runner.APP_SHELL.equalsRunner(executionCommand.runner)) {
            Logger.logDebug(LOG_TAG, "Ignoring wrong runner \"" + executionCommand.runner + "\" command passed to createTermuxTask()");
            return null;
        }

        executionCommand.setShellCommandShellEnvironment = true;

        if (Logger.getLogLevel() >= Logger.LOG_LEVEL_VERBOSE)
        {
            Logger.logVerboseExtended(LOG_TAG, executionCommand.toString());
        }

        AppShell newTermuxTask = AppShell.execute(this, executionCommand, this,
            new TermuxShellEnvironment(), null,false);
        if (newTermuxTask == null) {
            reportExecutionCommandFailure(executionCommand, "TermuxTask");
            return null;
        }

        mShellManager.mTermuxTasks.add(newTermuxTask);

        removePendingPluginExecutionCommand(executionCommand);

        mNotifications.update();

        return newTermuxTask;
    }

    /** Callback received when a TermuxTask finishes. */
    @Override
    public void onAppShellExited(final AppShell termuxTask) {
        mHandler.post(() -> {
            if (termuxTask != null) {
                ExecutionCommand executionCommand = termuxTask.getExecutionCommand();

                Logger.logVerbose(LOG_TAG, "The onTermuxTaskExited() callback called for \"" + executionCommand.getCommandIdAndLabelLogString() + "\" TermuxTask command");

                if (executionCommand != null && executionCommand.isPluginExecutionCommand)
                {
                    TermuxPluginUtils.processPluginExecutionCommandResult(this, LOG_TAG, executionCommand);
                }

                mShellManager.mTermuxTasks.remove(termuxTask);
            }
            mNotifications.update();
        });
    }

    /** Execute a shell command in a foreground {@link TermuxSession}. */
    private void executeTermuxSessionCommand(ExecutionCommand executionCommand) {
        if (executionCommand == null) {
            return;
        }

        ShellReuseResult<TermuxSession> result = resolveExistingShell(executionCommand, "foreground", "TermuxSession",
            this::getTermuxSessionForShellName);
        if (result.abort) {
            return;
        }

        TermuxSession newTermuxSession = result.existing != null
            ? result.existing
            : createTermuxSession(executionCommand);
        if (newTermuxSession == null) {
            return;
        }

        handleSessionAction(DataUtils.getIntFromString(executionCommand.sessionAction,
            TERMUX_SERVICE.VALUE_EXTRA_SESSION_ACTION_SWITCH_TO_NEW_SESSION_AND_OPEN_ACTIVITY),
            newTermuxSession.getTerminalSession());
    }

    /**
     * Create a {@link TermuxSession}.
     * Currently called by {@link TermuxTerminalSessionActivityClient#addNewSession(boolean, String)} to add a new {@link TermuxSession}.
     */
    @Nullable
    public TermuxSession createTermuxSession(String executablePath, String[] arguments, String stdin,
                                             String workingDirectory, boolean isFailSafe, String sessionName) {
        ExecutionCommand executionCommand = new ExecutionCommand(TermuxShellManager.getNextShellId(),
            executablePath, arguments, stdin, workingDirectory, Runner.TERMINAL_SESSION.getName(), isFailSafe);
        executionCommand.shellName = sessionName;
        return createTermuxSession(executionCommand);
    }

    /** Create a {@link TermuxSession}. */
    @Nullable
    public synchronized TermuxSession createTermuxSession(ExecutionCommand executionCommand) {
        if (executionCommand == null) {
            return null;
        }

        // Nix-on-Droid: nix-on-droid switch replaces bin/login and stages a
        // fresh .login-inner.new, so re-apply the fork path patches before
        // every session (idempotent; no-op for TERMUX bootstrap type).
        TermuxInstaller.prepareNixSessionLocked(this);

        Logger.logDebug(LOG_TAG, "Creating \"" + executionCommand.getCommandIdAndLabelLogString() + "\" TermuxSession");

        if (!Runner.TERMINAL_SESSION.equalsRunner(executionCommand.runner)) {
            Logger.logDebug(LOG_TAG, "Ignoring wrong runner \"" + executionCommand.runner + "\" command passed to createTermuxSession()");
            return null;
        }

        executionCommand.setShellCommandShellEnvironment = true;
        executionCommand.terminalTranscriptRows = mProperties.getTerminalTranscriptRows();

        if (Logger.getLogLevel() >= Logger.LOG_LEVEL_VERBOSE)
        {
            Logger.logVerboseExtended(LOG_TAG, executionCommand.toString());
        }

        // If the execution command was started for a plugin, only then will the stdout be set
        // Otherwise if command was manually started by the user like by adding a new terminal session,
        // then no need to set stdout
        TermuxSession newTermuxSession = TermuxSession.execute(this, executionCommand, getTermuxTerminalSessionClient(),
            this, new TermuxShellEnvironment(), null, executionCommand.isPluginExecutionCommand);
        if (newTermuxSession == null) {
            reportExecutionCommandFailure(executionCommand, "TermuxSession");
            return null;
        }

        mShellManager.mTermuxSessions.add(newTermuxSession);

        // Set the display filters before any window builds the new tab from the session.
        applyOsc133Filters(newTermuxSession.getTerminalSession());

        removePendingPluginExecutionCommand(executionCommand);

        // Every bound window gets the notify, otherwise the session list of the window that did
        // not would go stale.
        for (TermuxTerminalSessionActivityClient client : mTermuxTerminalSessionActivityClients)
        {
            client.termuxSessionListNotifyUpdated();
        }

        mNotifications.update();

        // No need to recreate the activity since it likely just started and theme should already have applied
        TermuxActivity.updateTermuxActivityStyling(this, false);

        return newTermuxSession;
    }

    @NonNull
    private List<Osc133TabFilter> loadOsc133Filters() {
        TermuxAppSharedPreferences prefs = TermuxAppSharedPreferences.build(this);
        String serialized = prefs == null ? null : prefs.getOsc133PrefixFilters(true);
        return Osc133TabFilter.parseCached(serialized);
    }

    /** Re-evaluate the OSC 133 tab prefix rules for one session. */
    private void applyOsc133Filters(@NonNull TerminalSession session) {
        applyOsc133Filters(session, mOsc133Filters);
    }

    private void applyOsc133Filters(@NonNull TerminalSession session,
                                    @NonNull List<Osc133TabFilter> filters) {
        final int excludedEffects =
            Osc133TabFilter.resolveExcludedEffects(this, session, filters);
        session.setOsc133CommandStatusSuppressed(Osc133TabFilter.isEffectExcluded(
            excludedEffects, Osc133TabFilter.Effect.STATUSES));
        session.setOsc133ScrollbarMarksSuppressed(Osc133TabFilter.isEffectExcluded(
            excludedEffects, Osc133TabFilter.Effect.SCROLLBAR_MARKS));
    }

    /**
     * Re-evaluate the OSC 133 tab prefix rules for every session. Called after the rules
     * are edited in settings and after a tab rename; a changed flag repaints the tab,
     * overview and scrollbar marks through the session client callback.
     */
    public synchronized void refreshOsc133Filters() {
        List<Osc133TabFilter> filters = loadOsc133Filters();
        mOsc133Filters = filters;
        for (TermuxSession termuxSession : mShellManager.mTermuxSessions) {
            TerminalSession session = termuxSession.getTerminalSession();
            if (session != null) {
                applyOsc133Filters(session, filters);
            }
        }
    }

    public synchronized int removeTermuxSession(TerminalSession sessionToRemove) {
        int index = getIndexOfSession(sessionToRemove);

        if (index >= 0)
        {
            TermuxSession termuxSession = mShellManager.mTermuxSessions.get(index);
            termuxSession.finish();
            // finish() is a no-op for a running session or an already-failed execution command
            // and then never delivers onTermuxSessionExited(). Remove the finished shell here so
            // its worker thread, native content and snapshots cannot outlive the tab.
            if (!sessionToRemove.isRunning()
                    && mShellManager.mTermuxSessions.remove(termuxSession)) {
                TerminalStateSnapshotStore.shared().removeForSession(sessionToRemove);
                TermuxTerminalNotificationDispatcher.forgetSession(this, sessionToRemove.mHandle);
                closeTerminalSession(sessionToRemove);
                mNotifications.update();
            }
        }

        return index;
    }

    /** Release a session's worker/native state once it has been removed from the service list. */
    private void closeTerminalSession(@Nullable TerminalSession terminalSession) {
        if (terminalSession == null) {
            return;
        }
        try {
            terminalSession.close();
        } catch (Exception error) {
            Logger.logStackTraceWithMessage(LOG_TAG, "Failed closing terminal session", error);
        }
    }

    /**
     * Move a session in the backing list. The caller sends the pager and tab-strip updates.
     *
     * @return true when the order actually changed.
     */
    public synchronized boolean moveTermuxSession(int fromIndex, int toIndex) {
        int size = mShellManager.mTermuxSessions.size();
        if (fromIndex < 0 || fromIndex >= size || toIndex < 0 || toIndex >= size
                || fromIndex == toIndex) {
            return false;
        }
        TermuxSession session = mShellManager.mTermuxSessions.remove(fromIndex);
        mShellManager.mTermuxSessions.add(toIndex, session);
        return true;
    }

    /** Remove all TermuxSessions (used after a data restore to drop stale sessions
     * whose binaries/config no longer match the restored container). */
    public synchronized void removeAllTermuxSessions() {
        // Iterate over a copy: callbacks may mutate the list while sessions are removed.
        for (TermuxSession session : new ArrayList<>(mShellManager.mTermuxSessions)) {
            TerminalSession terminalSession = session.getTerminalSession();
            session.killIfExecuting(this, false);
            if (mShellManager.mTermuxSessions.remove(session)) {
                TerminalStateSnapshotStore.shared().removeForSession(terminalSession);
                TermuxTerminalNotificationDispatcher.forgetSession(this, terminalSession.mHandle);
            }
            closeTerminalSession(terminalSession);
        }
        mNotifications.update();
    }

    /** Callback received when a {@link TermuxSession} finishes. */
    @Override
    public void onTermuxSessionExited(final TermuxSession termuxSession) {
        if (termuxSession != null) {
            // The terminal is gone, so its in-memory VT snapshot can never be restored onto it.
            TerminalStateSnapshotStore.shared().removeForSession(termuxSession.getTerminalSession());
            ExecutionCommand executionCommand = termuxSession.getExecutionCommand();

            Logger.logVerbose(LOG_TAG, "The onTermuxSessionExited() callback called for \"" + executionCommand.getCommandIdAndLabelLogString() + "\" TermuxSession command");

            if (executionCommand != null && executionCommand.isPluginExecutionCommand)
            {
                TermuxPluginUtils.processPluginExecutionCommandResult(this, LOG_TAG, executionCommand);
            }

            mShellManager.mTermuxSessions.remove(termuxSession);

            // Its cards go with it: the reply field would type into a terminal that is gone.
            TerminalSession terminalSession = termuxSession.getTerminalSession();
            TermuxTerminalNotificationDispatcher.forgetSession(this, terminalSession.mHandle);
            closeTerminalSession(terminalSession);

            // Deliberately no activity notify here: removeFinishedSession() does a single,
            // well-timed sync AFTER adjusting the selection index. Notifying from inside this
            // callback (fired by removeTermuxSession → TermuxSession.finish()) produced a nested
            // sync that ran too early, so getCurrentSession() returned the closed session and the
            // tab strip was left with no highlighted tab.
        }

        mNotifications.update();
    }

    private ShellCreateMode processShellCreateMode(@NonNull ExecutionCommand executionCommand) {
        if (ShellCreateMode.ALWAYS.equalsMode(executionCommand.shellCreateMode))
        {
            return ShellCreateMode.ALWAYS;
        } // Default
        else if (ShellCreateMode.NO_SHELL_WITH_NAME.equalsMode(executionCommand.shellCreateMode))
        {
            if (DataUtils.isNullOrEmpty(executionCommand.shellName)) {
                TermuxPluginUtils.setAndProcessPluginExecutionCommandError(this, LOG_TAG, executionCommand, false,
                    getString(R.string.error_termux_service_execution_command_shell_name_unset, executionCommand.shellCreateMode));
                return null;
            } else {
               return ShellCreateMode.NO_SHELL_WITH_NAME;
            }
        }
        else {
            TermuxPluginUtils.setAndProcessPluginExecutionCommandError(this, LOG_TAG, executionCommand, false,
                getString(R.string.error_termux_service_unsupported_execution_command_shell_create_mode, executionCommand.shellCreateMode));
            return null;
        }
    }

    private void handleSessionAction(int sessionAction, TerminalSession newTerminalSession) {
        Logger.logDebug(LOG_TAG, "Processing sessionAction \"" + sessionAction + "\" for session \"" + newTerminalSession.mSessionName + "\"");

        switch (sessionAction) {
            case TERMUX_SERVICE.VALUE_EXTRA_SESSION_ACTION_SWITCH_TO_NEW_SESSION_AND_OPEN_ACTIVITY:
                setCurrentStoredTerminalSession(newTerminalSession);
                setCurrentSessionInAllWindows(newTerminalSession);
                startTermuxActivity();
                break;
            case TERMUX_SERVICE.VALUE_EXTRA_SESSION_ACTION_KEEP_CURRENT_SESSION_AND_OPEN_ACTIVITY:
                if (getTermuxSessionsSize() == 1)
                {
                    setCurrentStoredTerminalSession(newTerminalSession);
                }
                startTermuxActivity();
                break;
            case TERMUX_SERVICE.VALUE_EXTRA_SESSION_ACTION_SWITCH_TO_NEW_SESSION_AND_DONT_OPEN_ACTIVITY:
                setCurrentStoredTerminalSession(newTerminalSession);
                setCurrentSessionInAllWindows(newTerminalSession);
                break;
            case TERMUX_SERVICE.VALUE_EXTRA_SESSION_ACTION_KEEP_CURRENT_SESSION_AND_DONT_OPEN_ACTIVITY:
                if (getTermuxSessionsSize() == 1)
                {
                    setCurrentStoredTerminalSession(newTerminalSession);
                }
                break;
            default:
                Logger.logError(LOG_TAG, "Invalid sessionAction: \"" + sessionAction + "\". Force using default sessionAction.");
                handleSessionAction(TERMUX_SERVICE.VALUE_EXTRA_SESSION_ACTION_SWITCH_TO_NEW_SESSION_AND_OPEN_ACTIVITY, newTerminalSession);
                break;
        }
    }

    /** Launch the {@link }TermuxActivity} to bring it to foreground. */
    private void startTermuxActivity() {
        // For android >= 10, apps require Display over other apps permission to start foreground activities
        // from background (services). If it is not granted, then TermuxSessions that are started will
        // show in Termux notification but will not run until user manually clicks the notification.
        if (PermissionUtils.validateDisplayOverOtherAppsPermissionForPostAndroid10(this, true)) {
            TermuxActivity.startTermuxActivity(this);
        } else {
            TermuxAppSharedPreferences preferences = TermuxAppSharedPreferences.build(this);
            if (preferences == null) {
                return;
            }
            if (preferences.arePluginErrorNotificationsEnabled(false))
            {
                Logger.showToast(this, this.getString(R.string.error_display_over_other_apps_permission_not_granted_to_start_terminal), true);
            }
        }
    }

    /**
     * The mux handed to every {@link TerminalSession} (semantics on {@link #mMuxClient}).
     */
    public synchronized TermuxTerminalSessionClientBase getTermuxTerminalSessionClient() {
        return mMuxClient;
    }

    /**
     * Called from {@link TermuxActivity#onServiceConnected} to register a window's
     * {@link TermuxTerminalSessionActivityClient} as a mux secondary. Registration is additive —
     * a window binding later does not displace earlier ones, which is what lets the full-screen
     * activity and the bubble be alive at once.
     *
     * @param termuxTerminalSessionActivityClient the window's {@link TerminalSessionClient} implementation.
     */
    public synchronized void setTermuxTerminalSessionClient(TermuxTerminalSessionActivityClient termuxTerminalSessionActivityClient) {
        if (termuxTerminalSessionActivityClient == null) {
            return;
        }

        mTermuxTerminalSessionActivityClients.addIfAbsent(termuxTerminalSessionActivityClient);
        mMuxClient.addSecondary(termuxTerminalSessionActivityClient);

        for (int i = 0; i < mShellManager.mTermuxSessions.size(); i++)
        {
            mShellManager.mTermuxSessions.get(i).getTerminalSession().updateTerminalSessionClient(mMuxClient);
        }
    }

    /**
     * Called when a window's {@link TermuxActivity} is destroyed, so the service and sessions do
     * not hold a reference to the dead activity. Only the given window is released; the mux stays
     * installed on the sessions (its primary delegate never changes).
     */
    public synchronized void unsetTermuxTerminalSessionClient(TermuxTerminalSessionActivityClient termuxTerminalSessionActivityClient) {
        if (termuxTerminalSessionActivityClient == null) {
            return;
        }

        mTermuxTerminalSessionActivityClients.remove(termuxTerminalSessionActivityClient);
        mMuxClient.removeSecondary(termuxTerminalSessionActivityClient);
    }

    /**
     * Release every window. Called from {@link #onUnbind(Intent)} when the last client unbinds —
     * the "no windows left" path.
     */
    public synchronized void unsetAllTermuxTerminalSessionClients() {
        for (TermuxTerminalSessionActivityClient client : mTermuxTerminalSessionActivityClients)
        {
            mMuxClient.removeSecondary(client);
        }
        mTermuxTerminalSessionActivityClients.clear();
    }

    /**
     * Make {@code newTerminalSession} the current session in every bound window, so a window
     * created/switched by the service does not leave another window showing the old session.
     */
    private void setCurrentSessionInAllWindows(@NonNull TerminalSession newTerminalSession) {
        for (TermuxTerminalSessionActivityClient client : mTermuxTerminalSessionActivityClients)
        {
            client.setCurrentSession(newTerminalSession);
        }
    }

    /**
     * The foreground notification lifecycle: sets up the channel, builds the notification and its
     * actions, and updates or re-posts it. Kept next to the service because every value it reads
     * (session and task counts, held wake locks, bubble state) lives here.
     */
    private final class ServiceNotifications {

        ServiceNotifications() {}

        void setupChannel() {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
                return;
            }

            NotificationUtils.setupNotificationChannel(TermuxService.this,
                TermuxConstants.TERMUX_APP_NOTIFICATION_CHANNEL_ID,
                TermuxConstants.TERMUX_APP_NOTIFICATION_CHANNEL_NAME,
                NotificationManager.IMPORTANCE_LOW);
        }

        Notification build() {
            Resources res = getResources();

            Intent notificationIntent = TermuxActivity.newInstance(TermuxService.this);
            PendingIntent contentIntent = PendingIntent.getActivity(TermuxService.this, 0,
                notificationIntent, 0);

            int sessionCount = getTermuxSessionsSize();
            int taskCount = mShellManager.mTermuxTasks.size();
            String notificationText = getResources().getQuantityString(
                com.termux.R.plurals.notification_sessions, sessionCount, sessionCount);
            if (taskCount > 0) {
                notificationText += getResources().getQuantityString(
                    com.termux.R.plurals.notification_tasks_separator, taskCount, taskCount);
            }
            final boolean wakeLockHeld = mWakeLocks.isHeld();
            if (wakeLockHeld) {
                notificationText += getString(
                    com.termux.R.string.notification_wake_lock_held);
            }

            // If holding a wake or wifi lock consider the notification of high priority since it's
            // using power, otherwise use a low priority
            int priority = priority(wakeLockHeld);

            Notification.Builder builder = NotificationUtils.geNotificationBuilder(
                TermuxService.this, TermuxConstants.TERMUX_APP_NOTIFICATION_CHANNEL_ID, priority,
                TermuxConstants.TERMUX_APP_NAME, notificationText, null,
                contentIntent, null, NotificationUtils.NOTIFICATION_MODE_SILENT);
            if (builder == null) {
                return null;
            }

            // No need to show a timestamp:
            builder.setShowWhen(false);

            builder.setSmallIcon(R.drawable.ic_service_notification);

            builder.setColor(0xFF607D8B);

            // TermuxSessions are always ongoing
            builder.setOngoing(true);

            Intent exitIntent = new Intent(TermuxService.this, TermuxService.class)
                .setAction(TERMUX_SERVICE.ACTION_STOP_SERVICE);
            builder.addAction(android.R.drawable.ic_delete,
                res.getString(R.string.notification_action_exit),
                PendingIntent.getService(TermuxService.this, 0, exitIntent, 0));

            addWakeLockAction(builder, res, wakeLockHeld);
            addBubbleAction(builder, res, notificationText, wakeLockHeld);

            return builder.build();
        }

        private int priority(boolean wakeLockHeld) {
            return wakeLockHeld ? Notification.PRIORITY_HIGH : Notification.PRIORITY_LOW;
        }

        private void addWakeLockAction(@NonNull Notification.Builder builder,
                                       @NonNull Resources res, boolean wakeLockHeld) {
            final String newWakeAction = wakeLockHeld
                    ? TERMUX_SERVICE.ACTION_WAKE_UNLOCK : TERMUX_SERVICE.ACTION_WAKE_LOCK;
            final Intent toggleWakeLockIntent =
                    new Intent(TermuxService.this, TermuxService.class).setAction(newWakeAction);
            final String actionTitle = res.getString(wakeLockHeld
                    ? R.string.notification_action_wake_unlock
                    : R.string.notification_action_wake_lock);
            final int actionIcon = wakeLockHeld
                    ? android.R.drawable.ic_lock_idle_lock : android.R.drawable.ic_lock_lock;
            builder.addAction(actionIcon, actionTitle,
                    PendingIntent.getService(TermuxService.this, 0, toggleWakeLockIntent, 0));
        }

        private void addBubbleAction(@NonNull Notification.Builder builder,
                                     @NonNull Resources res, String notificationText,
                                     boolean wakeLockHeld) {
            // "Bubble" action, only when the system will show a bubble and none is posted already:
            // re-posting would un-collapse a bubble the user collapsed. Note the support test lives
            // inside areBubblesAvailable() — this call site must not grow an SDK_INT of its own that
            // could disagree with it. A broadcast, not an activity: the button is tapped from the
            // shade with the app backgrounded. The notification goes stale on bubble state changes,
            // so every post/cancel asks the service to rebuild it.
            if (!TermuxBubbleManager.areBubblesAvailable(TermuxService.this)
                    || TermuxBubbleManager.isBubblePosted(TermuxService.this)) {
                return;
            }
            final Intent openBubbleIntent =
                new Intent(TermuxService.this, TermuxBubbleReceiver.class)
                    .setAction(TermuxBubbleManager.ACTION_OPEN_BUBBLE)
                    // Carried in the intent because the receiver has no session to ask for a label.
                    .putExtra(TermuxBubbleManager.EXTRA_BUBBLE_TITLE, notificationText);
            builder.addAction(R.drawable.ic_bubble,
                res.getString(R.string.action_open_in_bubble),
                PendingIntent.getBroadcast(TermuxService.this, 0, openBubbleIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE));
        }

        /** Updates the shown foreground notification after changes that affect it. */
        void update() {
            synchronized (TermuxService.this) {
                if (!mWakeLocks.isHeld() && mShellManager.mTermuxSessions.isEmpty()
                        && mShellManager.mTermuxTasks.isEmpty()) {
                    // Exit if we are updating after the user disabled all locks with no sessions
                    // or tasks running.
                    requestStopService();
                } else {
                    ((NotificationManager) TermuxService.this.getSystemService(
                        Context.NOTIFICATION_SERVICE)).notify(
                            TermuxConstants.TERMUX_APP_NOTIFICATION_ID, build());
                }
            }
        }

        /**
         * Re-posts the foreground notification with freshly built contents.
         *
         * <p>Deliberately not {@link #update()}: that one also stops the service when there is
         * nothing left to keep it alive, and a bubble appearing or disappearing is not a reason
         * to end a session. Used when something outside the service changes what the notification
         * should say — see {@code TermuxBubbleManager.requestServiceNotificationRefresh()}.
         */
        void republish() {
            Notification notification = build();
            if (notification == null) {
                return;
            }
            NotificationManager notificationManager =
                TermuxService.this.getSystemService(NotificationManager.class);
            if (notificationManager == null) {
                return;
            }
            notificationManager.notify(TermuxConstants.TERMUX_APP_NOTIFICATION_ID, notification);
        }
    }

    private void setCurrentStoredTerminalSession(TerminalSession terminalSession) {
        if (terminalSession == null) {
            return;
        }
        // Make the newly created session the current one to be displayed
        TermuxAppSharedPreferences preferences = TermuxAppSharedPreferences.build(this);
        if (preferences == null) {
            return;
        }
        preferences.setCurrentSession(terminalSession.mHandle);
    }

    public synchronized boolean isTermuxSessionsEmpty() {
        return mShellManager.mTermuxSessions.isEmpty();
    }

    public synchronized int getTermuxSessionsSize() {
        return mShellManager.mTermuxSessions.size();
    }

    public synchronized List<TermuxSession> getTermuxSessions() {
        return mShellManager.mTermuxSessions;
    }

    @Nullable
    public synchronized TermuxSession getTermuxSession(int index) {
        if (index >= 0 && index < mShellManager.mTermuxSessions.size())
        {
            return mShellManager.mTermuxSessions.get(index);
        }
        else
        {
            return null;
        }
    }

    @Nullable
    public synchronized TermuxSession getTermuxSessionForTerminalSession(TerminalSession terminalSession) {
        if (terminalSession == null) {
            return null;
        }

        int index = indexOfTerminalSession(mShellManager.mTermuxSessions, terminalSession);
        return index >= 0 ? mShellManager.mTermuxSessions.get(index) : null;
    }

    public synchronized TermuxSession getLastTermuxSession() {
        return mShellManager.mTermuxSessions.isEmpty() ? null : mShellManager.mTermuxSessions.get(mShellManager.mTermuxSessions.size() - 1);
    }

    public synchronized int getIndexOfSession(TerminalSession terminalSession) {
        return indexOfTerminalSession(mShellManager.mTermuxSessions, terminalSession);
    }

    public synchronized TerminalSession getTerminalSessionForHandle(String sessionHandle) {
        TerminalSession terminalSession;
        for (int i = 0, len = mShellManager.mTermuxSessions.size(); i < len; i++) {
            terminalSession = mShellManager.mTermuxSessions.get(i).getTerminalSession();
            if (terminalSession.mHandle.equals(sessionHandle))
            {
                return terminalSession;
            }
        }
        return null;
    }

    public synchronized AppShell getTermuxTaskForShellName(String name) {
        return findShellForName(mShellManager.mTermuxTasks, name,
            task -> task.getExecutionCommand().shellName);
    }

    public synchronized TermuxSession getTermuxSessionForShellName(String name) {
        return findShellForName(mShellManager.mTermuxSessions, name,
            session -> session.getExecutionCommand().shellName);
    }

    public boolean wantsToStop() {
        return mWantsToStop;
    }

    /**
     * A {@link TerminalSessionClient} that fans every callback out to one <em>primary</em> delegate
     * plus any number of <em>secondary</em> delegates.
     *
     * <p>A {@link TerminalSession} holds exactly ONE client — the only channel through which it
     * announces screen changes ({@link TerminalSession#notifyScreenUpdate()} →
     * {@link #onTextChanged}) — so a second surface (the floating bubble window) cannot replace it
     * without freezing the main activity's terminal, and replacing it back would freeze the bubble.
     *
     * <p>Installed once in {@link TermuxService} and kept for the service's lifetime:
     * the service swaps the <em>primary</em> delegate on activity bind/unbind, secondaries come and
     * go with extra surfaces. Every fan-out is guarded — a throwing delegate is logged and the rest
     * still receive the callback.
     */
    private static final class MuxClient extends TermuxTerminalSessionClientBase {

        private static final String LOG_TAG = "TermuxTerminalSessionClientMux";

        @Nullable
        private volatile TermuxTerminalSessionClientBase mPrimary;

        private final CopyOnWriteArrayList<TerminalSessionClient> mSecondaries =
                new CopyOnWriteArrayList<>();

        /**
         * Set the primary delegate, i.e. the client that owns the "real" UI for the sessions.
         * Never {@code null} in practice: it is the service client while no activity is bound and the
         * activity client while one is.
         */
        public void setPrimary(@Nullable TermuxTerminalSessionClientBase primary) {
            mPrimary = primary;
        }

        /** Register an extra surface (e.g. the bubble window) that wants the session callbacks. */
        public void addSecondary(@NonNull TerminalSessionClient client) {
            mSecondaries.addIfAbsent(client);
        }

        /** Unregister an extra surface. Must be called before that surface is destroyed. */
        public void removeSecondary(@NonNull TerminalSessionClient client) {
            mSecondaries.remove(client);
        }

        // ── TerminalSessionClient fan-out ──

        @Override
        public void onTextChanged(@NonNull TerminalSession changedSession) {
            TermuxTerminalSessionClientBase primary = mPrimary;
            if (primary != null) {
                guard(() -> primary.onTextChanged(changedSession), "onTextChanged");
            }
            for (TerminalSessionClient client : mSecondaries) {
                guard(() -> client.onTextChanged(changedSession), "onTextChanged");
            }
        }

        @Override
        public void onTitleChanged(@NonNull TerminalSession updatedSession) {
            TermuxTerminalSessionClientBase primary = mPrimary;
            if (primary != null) {
                guard(() -> primary.onTitleChanged(updatedSession), "onTitleChanged");
            }
            for (TerminalSessionClient client : mSecondaries) {
                guard(() -> client.onTitleChanged(updatedSession), "onTitleChanged");
            }
        }

        @Override
        public void onSessionFinished(@NonNull TerminalSession finishedSession) {
            TermuxTerminalSessionClientBase primary = mPrimary;
            if (primary != null) {
                guard(() -> primary.onSessionFinished(finishedSession), "onSessionFinished");
            }
            for (TerminalSessionClient client : mSecondaries) {
                guard(() -> client.onSessionFinished(finishedSession), "onSessionFinished");
            }
        }

        @Override
        public void onCopyTextToClipboard(@NonNull TerminalSession session, String text) {
            TermuxTerminalSessionClientBase primary = mPrimary;
            if (primary != null) {
                guard(() -> primary.onCopyTextToClipboard(session, text), "onCopyTextToClipboard");
            }
            for (TerminalSessionClient client : mSecondaries) {
                guard(() -> client.onCopyTextToClipboard(session, text), "onCopyTextToClipboard");
            }
        }

        @Override
        public void onPasteTextFromClipboard(@Nullable TerminalSession session) {
            TermuxTerminalSessionClientBase primary = mPrimary;
            if (primary != null) {
                guard(() -> primary.onPasteTextFromClipboard(session), "onPasteTextFromClipboard");
            }
            for (TerminalSessionClient client : mSecondaries) {
                guard(() -> client.onPasteTextFromClipboard(session), "onPasteTextFromClipboard");
            }
        }

        @Override
        public void onBell(@NonNull TerminalSession session) {
            TermuxTerminalSessionClientBase primary = mPrimary;
            if (primary != null) {
                guard(() -> primary.onBell(session), "onBell");
            }
            for (TerminalSessionClient client : mSecondaries) {
                guard(() -> client.onBell(session), "onBell");
            }
        }

        /**
         * NOT fanned out: with the activity and bubble both registered, every delegate would post its own
         * copy. Only the primary — the service client — owns the side effect.
         */
        @Override
        public void onNotification(@NonNull TerminalSession session, @NonNull TerminalNotification notification) {
            TermuxTerminalSessionClientBase primary = mPrimary;
            if (primary != null) {
                guard(() -> primary.onNotification(session, notification), "onNotification");
            }
        }

        @Override
        public void onTerminalProtocolNotification(@NonNull TerminalSession session,
                                                   @Nullable String title,
                                                   @Nullable String body) {
            TermuxTerminalSessionClientBase primary = mPrimary;
            if (primary != null) {
                guard(() -> primary.onTerminalProtocolNotification(session, title, body),
                    "onTerminalProtocolNotification");
            }
            for (TerminalSessionClient client : mSecondaries) {
                guard(() -> client.onTerminalProtocolNotification(session, title, body),
                    "onTerminalProtocolNotification");
            }
        }

        @Override
        public void onTerminalProgressChanged(@NonNull TerminalSession session) {
            TermuxTerminalSessionClientBase primary = mPrimary;
            if (primary != null) {
                guard(() -> primary.onTerminalProgressChanged(session),
                    "onTerminalProgressChanged");
            }
            for (TerminalSessionClient client : mSecondaries) {
                guard(() -> client.onTerminalProgressChanged(session),
                    "onTerminalProgressChanged");
            }
        }

        @Override
        public void onTerminalProgramStatusChanged(@NonNull TerminalSession session) {
            TermuxTerminalSessionClientBase primary = mPrimary;
            if (primary != null) {
                guard(() -> primary.onTerminalProgramStatusChanged(session),
                    "onTerminalProgramStatusChanged");
            }
            for (TerminalSessionClient client : mSecondaries) {
                guard(() -> client.onTerminalProgramStatusChanged(session),
                    "onTerminalProgramStatusChanged");
            }
        }

        @Override
        public void onTerminalCwdChanged(@NonNull TerminalSession session) {
            TermuxTerminalSessionClientBase primary = mPrimary;
            if (primary != null) {
                guard(() -> primary.onTerminalCwdChanged(session), "onTerminalCwdChanged");
            }
            for (TerminalSessionClient client : mSecondaries) {
                guard(() -> client.onTerminalCwdChanged(session), "onTerminalCwdChanged");
            }
        }

        @Override
        public void onTerminalCommandFinished(@NonNull TerminalSession session, int exitCode,
                                              long generation, @Nullable String commandLine,
                                              @Nullable String error) {
            TermuxTerminalSessionClientBase primary = mPrimary;
            if (primary != null) {
                guard(() -> primary.onTerminalCommandFinished(
                        session, exitCode, generation, commandLine, error),
                    "onTerminalCommandFinished");
            }
            for (TerminalSessionClient client : mSecondaries) {
                guard(() -> client.onTerminalCommandFinished(
                        session, exitCode, generation, commandLine, error),
                    "onTerminalCommandFinished");
            }
        }

        @Override
        public void onTerminalCommandStarted(@NonNull TerminalSession session, long generation,
                                             long startedAtMillis) {
            TermuxTerminalSessionClientBase primary = mPrimary;
            if (primary != null) {
                guard(() -> primary.onTerminalCommandStarted(
                        session, generation, startedAtMillis),
                    "onTerminalCommandStarted");
            }
            for (TerminalSessionClient client : mSecondaries) {
                guard(() -> client.onTerminalCommandStarted(session, generation, startedAtMillis),
                    "onTerminalCommandStarted");
            }
        }

        @Override
        public void onTerminalCommandStatusReset(@NonNull TerminalSession session) {
            TermuxTerminalSessionClientBase primary = mPrimary;
            if (primary != null) {
                guard(() -> primary.onTerminalCommandStatusReset(session),
                    "onTerminalCommandStatusReset");
            }
            for (TerminalSessionClient client : mSecondaries) {
                guard(() -> client.onTerminalCommandStatusReset(session),
                    "onTerminalCommandStatusReset");
            }
        }

        @Override
        public void onTerminalCommandStatusDisplayChanged(@NonNull TerminalSession session) {
            TermuxTerminalSessionClientBase primary = mPrimary;
            if (primary != null) {
                guard(() -> primary.onTerminalCommandStatusDisplayChanged(session),
                    "onTerminalCommandStatusDisplayChanged");
            }
            for (TerminalSessionClient client : mSecondaries) {
                guard(() -> client.onTerminalCommandStatusDisplayChanged(session),
                    "onTerminalCommandStatusDisplayChanged");
            }
        }

        @Override
        public void onTerminalPromptMarksDisplayChanged(@NonNull TerminalSession session) {
            TermuxTerminalSessionClientBase primary = mPrimary;
            if (primary != null) {
                guard(() -> primary.onTerminalPromptMarksDisplayChanged(session),
                    "onTerminalPromptMarksDisplayChanged");
            }
            for (TerminalSessionClient client : mSecondaries) {
                guard(() -> client.onTerminalPromptMarksDisplayChanged(session),
                    "onTerminalPromptMarksDisplayChanged");
            }
        }

        @Override
        public void onColorsChanged(@NonNull TerminalSession session) {
            TermuxTerminalSessionClientBase primary = mPrimary;
            if (primary != null) {
                guard(() -> primary.onColorsChanged(session), "onColorsChanged");
            }
            for (TerminalSessionClient client : mSecondaries) {
                guard(() -> client.onColorsChanged(session), "onColorsChanged");
            }
        }

        @Override
        public void onTerminalCursorStateChange(boolean state) {
            TermuxTerminalSessionClientBase primary = mPrimary;
            if (primary != null) {
                guard(() -> primary.onTerminalCursorStateChange(state), "onTerminalCursorStateChange");
            }
            for (TerminalSessionClient client : mSecondaries) {
                guard(() -> client.onTerminalCursorStateChange(state), "onTerminalCursorStateChange");
            }
        }

        @Override
        public void setTerminalShellPid(@NonNull TerminalSession session, int pid) {
            TermuxTerminalSessionClientBase primary = mPrimary;
            if (primary != null) {
                guard(() -> primary.setTerminalShellPid(session, pid), "setTerminalShellPid");
            }
            for (TerminalSessionClient client : mSecondaries) {
                guard(() -> client.setTerminalShellPid(session, pid), "setTerminalShellPid");
            }
        }

        /**
         * Unlike every other callback this one returns a value, so it cannot be fanned out: the
         * primary delegate wins, and secondaries are only consulted if it has no opinion (the bubble
         * window does not set a cursor style of its own).
         */
        @Override
        public Integer getTerminalCursorStyle() {
            TermuxTerminalSessionClientBase primary = mPrimary;
            if (primary != null) {
                Integer style = primary.getTerminalCursorStyle();
                if (style != null) {
                    return style;
                }
            }
            for (TerminalSessionClient client : mSecondaries) {
                Integer style = client.getTerminalCursorStyle();
                if (style != null) {
                    return style;
                }
            }
            return null;
        }

        // ── Logging: only the primary logs, so the log is not duplicated per surface ──

        @Override
        public void logError(String tag, String message) {
            TermuxTerminalSessionClientBase primary = mPrimary;
            if (primary != null) {
                primary.logError(tag, message);
            }
            else {
                super.logError(tag, message);
            }
        }

        @Override
        public void logWarn(String tag, String message) {
            TermuxTerminalSessionClientBase primary = mPrimary;
            if (primary != null) {
                primary.logWarn(tag, message);
            }
            else {
                super.logWarn(tag, message);
            }
        }

        @Override
        public void logStackTraceWithMessage(String tag, String message, Exception e) {
            TermuxTerminalSessionClientBase primary = mPrimary;
            if (primary != null) {
                primary.logStackTraceWithMessage(tag, message, e);
            }
            else {
                super.logStackTraceWithMessage(tag, message, e);
            }
        }

        /** Run one fan-out step, isolating a broken delegate from the rest. */
        private static void guard(@NonNull Runnable action, @NonNull String callback) {
            try {
                action.run();
            } catch (Exception e) {
                Logger.logStackTraceWithMessage(LOG_TAG, "A delegate threw in " + callback, e);
            }
        }
        private MuxClient() {}
    }

    public TermuxService() {}
}
