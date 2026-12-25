package com.termux.shared.termux.settings.preferences;

import android.content.Context;

/**
 * Debugging preferences exposed by the Termux plugin apps (API, Float, Tasker, Widget).
 *
 * <p>The per-plugin settings fragments share one data store and logging screen; this interface
 * is the minimal contract that data store needs from each plugin's preference class.</p>
 */
public interface TermuxPluginDebuggingPreferences {

    int getLogLevel(boolean readFromFile);

    void setLogLevel(Context context, int logLevel, boolean commitToFile);

    default boolean isTerminalViewKeyLoggingEnabled(boolean readFromFile) {
        return false;
    }

    default void setTerminalViewKeyLoggingEnabled(boolean value, boolean commitToFile) {}
}
