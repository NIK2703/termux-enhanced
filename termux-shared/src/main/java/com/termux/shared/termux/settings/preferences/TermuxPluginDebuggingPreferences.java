package com.termux.shared.termux.settings.preferences;

import android.content.Context;
import android.content.SharedPreferences;

import com.termux.shared.logger.Logger;
import com.termux.shared.settings.preferences.SharedPreferenceUtils;

/**
 * Debugging preferences exposed by the Termux plugin apps (API, Float, Tasker, Widget).
 *
 * <p>The per-plugin settings fragments share one data store and logging screen; this interface
 * is the minimal contract that data store needs from each plugin's preference class.</p>
 */
public interface TermuxPluginDebuggingPreferences {

    int getLogLevel(boolean readFromFile);

    void setLogLevel(Context context, int logLevel, boolean commitToFile);

    /** Read the log level from the multi-process store when the service must see it at once. */
    static int readLogLevel(boolean readFromFile, SharedPreferences sharedPreferences,
                            SharedPreferences multiProcessSharedPreferences, String key) {
        SharedPreferences preferences = readFromFile
            ? multiProcessSharedPreferences : sharedPreferences;
        return SharedPreferenceUtils.getInt(preferences, key, Logger.DEFAULT_LOG_LEVEL);
    }

    /** Clamp/apply the log level through {@link Logger} before persisting the plugin key. */
    static void writeLogLevel(Context context, SharedPreferences sharedPreferences, String key,
                              int logLevel, boolean commitToFile) {
        SharedPreferenceUtils.setInt(sharedPreferences, key,
            Logger.setLogLevel(context, logLevel), commitToFile);
    }

    default boolean isTerminalViewKeyLoggingEnabled(boolean readFromFile) {
        return false;
    }

    default void setTerminalViewKeyLoggingEnabled(boolean value, boolean commitToFile) {}
}
