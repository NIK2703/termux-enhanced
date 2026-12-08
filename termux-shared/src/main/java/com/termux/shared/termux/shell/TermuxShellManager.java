package com.termux.shared.termux.shell;

import android.content.Context;
import android.content.Intent;
import android.widget.ArrayAdapter;

import androidx.annotation.NonNull;

import com.termux.shared.shell.command.ExecutionCommand;
import com.termux.shared.shell.command.runner.app.AppShell;
import com.termux.shared.termux.settings.preferences.TermuxAppSharedPreferences;
import com.termux.shared.termux.shell.command.runner.terminal.TermuxSession;

import java.util.ArrayList;
import java.util.List;

public class TermuxShellManager {

    private static TermuxShellManager shellManager;

    private static int shellId = 0;

    protected final Context mContext;

    /**
     * The foreground TermuxSessions which this service manages.
     * Note that this list is observed by an activity, like TermuxActivity.mTermuxSessionListViewController,
     * so any changes must be made on the UI thread and followed by a call to
     * {@link ArrayAdapter#notifyDataSetChanged()}.
     */
    public final List<TermuxSession> mTermuxSessions = new ArrayList<>();

    /**
     * The background TermuxTasks which this service manages.
     */
    public final List<AppShell> mTermuxTasks = new ArrayList<>();

    /**
     * The pending plugin ExecutionCommands that have yet to be processed by this service.
     */
    public final List<ExecutionCommand> mPendingPluginExecutionCommands = new ArrayList<>();

    /**
     * The {@link ExecutionCommand.Runner#APP_SHELL} number after app process was started/restarted.
     */
    public static int appShellNumberSinceAppStart;

    /**
     * The {@link ExecutionCommand.Runner#TERMINAL_SESSION} number after app process was started/restarted.
     */
    public static int terminalSessionNumberSinceAppStart;

    public TermuxShellManager(@NonNull Context context) {
        mContext = context.getApplicationContext();
    }

    public static TermuxShellManager init(@NonNull Context context) {
        if (shellManager == null)
        {
            shellManager = new TermuxShellManager(context);
        }

        return shellManager;
    }

    public static TermuxShellManager getShellManager() {
        return shellManager;
    }

    public synchronized static void onActionBootCompleted(@NonNull Context context, @NonNull Intent intent) {
        TermuxAppSharedPreferences preferences = TermuxAppSharedPreferences.build(context);
        if (preferences == null) {
            return;
        }

        // Ensure any shells started after boot have valid ENV_SHELL_CMD__APP_SHELL_NUMBER_SINCE_BOOT and
        // ENV_SHELL_CMD__TERMINAL_SESSION_NUMBER_SINCE_BOOT exported
        preferences.resetAppShellNumberSinceBoot();
        preferences.resetTerminalSessionNumberSinceBoot();
    }

    public static void onAppExit(@NonNull Context context) {
        // Ensure any shells started after boot have valid ENV_SHELL_CMD__appShellNumberSinceAppStart and
        // ENV_SHELL_CMD__terminalSessionNumberSinceAppStart exported
        appShellNumberSinceAppStart = 0;
        terminalSessionNumberSinceAppStart = 0;
    }

    public static synchronized int getNextShellId() {
        return shellId++;
    }

    public static synchronized int getAndIncrementAppShellNumberSinceAppStart() {
        // Keep value at MAX_VALUE on integer overflow and not 0, since not first shell
        int curValue = appShellNumberSinceAppStart;
        if (curValue < 0) {
            curValue = Integer.MAX_VALUE;
        }

        appShellNumberSinceAppStart = curValue + 1;
        if (appShellNumberSinceAppStart < 0) {
            appShellNumberSinceAppStart = Integer.MAX_VALUE;
        }
        return curValue;
    }

    public static synchronized int getAndIncrementTerminalSessionNumberSinceAppStart() {
        // Keep value at MAX_VALUE on integer overflow and not 0, since not first shell
        int curValue = terminalSessionNumberSinceAppStart;
        if (curValue < 0) {
            curValue = Integer.MAX_VALUE;
        }

        terminalSessionNumberSinceAppStart = curValue + 1;
        if (terminalSessionNumberSinceAppStart < 0) {
            terminalSessionNumberSinceAppStart = Integer.MAX_VALUE;
        }
        return curValue;
    }

}
