package com.termux.shared.termux.settings.preferences;

import android.content.Context;

import androidx.annotation.NonNull;

import com.termux.shared.settings.preferences.AppSharedPreferences;
import com.termux.shared.settings.preferences.SharedPreferenceUtils;

/**
 * Shared preference plumbing for the Termux plugin apps: the private and multi-process stores
 * are both opened from the plugin's preferences file basename, and the plugin's log level lives
 * under the supplied key.
 */
public abstract class TermuxPluginAppSharedPreferences extends AppSharedPreferences
    implements TermuxPluginDebuggingPreferences {

    private final String mLogLevelKey;

    protected TermuxPluginAppSharedPreferences(@NonNull Context context,
                                               @NonNull String preferencesFileBasename,
                                               @NonNull String logLevelKey) {
        super(context,
            SharedPreferenceUtils.getPrivateSharedPreferences(context, preferencesFileBasename),
            SharedPreferenceUtils.getPrivateAndMultiProcessSharedPreferences(context,
                preferencesFileBasename));
        mLogLevelKey = logLevelKey;
    }

    @Override
    public int getLogLevel(boolean readFromFile) {
        return TermuxPluginDebuggingPreferences.readLogLevel(readFromFile,
            mSharedPreferences, mMultiProcessSharedPreferences, mLogLevelKey);
    }

    @Override
    public void setLogLevel(Context context, int logLevel, boolean commitToFile) {
        TermuxPluginDebuggingPreferences.writeLogLevel(context, mSharedPreferences,
            mLogLevelKey, logLevel, commitToFile);
    }

}
