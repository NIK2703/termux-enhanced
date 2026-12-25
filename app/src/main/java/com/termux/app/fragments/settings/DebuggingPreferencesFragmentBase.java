package com.termux.app.fragments.settings;

import android.content.Context;
import android.os.Bundle;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.XmlRes;
import androidx.preference.PreferenceDataStore;

import com.termux.shared.termux.settings.preferences.TermuxPluginDebuggingPreferences;

/**
 * Shared debugging/logging settings screen for the Termux plugin apps. Subclasses only supply
 * their XML resource and preference factory; the data store, log-level binding and optional
 * terminal-view key logging preference live here once.
 */
public abstract class DebuggingPreferencesFragmentBase extends TermuxPreferenceFragmentBase {

    private static final String KEY_LOG_LEVEL = "log_level";
    private static final String KEY_TERMINAL_VIEW_KEY_LOGGING = "terminal_view_key_logging_enabled";

    @XmlRes
    protected abstract int getPreferencesResId();

    @Nullable
    protected abstract TermuxPluginDebuggingPreferences buildPreferences(@NonNull Context context);

    @Override
    public void onCreatePreferences(Bundle savedInstanceState, String rootKey) {
        Context context = getContext();
        if (context == null) {
            return;
        }

        TermuxPluginDebuggingPreferences preferences = buildPreferences(context);
        setupPreferences(new DebuggingPreferencesDataStore(context, preferences),
            getPreferencesResId(), rootKey);

        if (preferences != null) {
            configureLoggingPreferences(context, preferences.getLogLevel(true));
        }
    }

    private static final class DebuggingPreferencesDataStore extends PreferenceDataStore {

        private final Context mContext;
        @Nullable
        private final TermuxPluginDebuggingPreferences mPreferences;

        DebuggingPreferencesDataStore(@NonNull Context context,
                                      @Nullable TermuxPluginDebuggingPreferences preferences) {
            mContext = context;
            mPreferences = preferences;
        }

        @Override
        @Nullable
        public String getString(String key, @Nullable String defValue) {
            if (mPreferences == null || key == null) {
                return null;
            }
            if (KEY_LOG_LEVEL.equals(key)) {
                return String.valueOf(mPreferences.getLogLevel(true));
            }
            return null;
        }

        @Override
        public void putString(String key, @Nullable String value) {
            if (mPreferences == null || key == null) {
                return;
            }
            if (KEY_LOG_LEVEL.equals(key) && value != null) {
                mPreferences.setLogLevel(mContext, Integer.parseInt(value), true);
            }
        }

        @Override
        public void putBoolean(String key, boolean value) {
            if (mPreferences == null || key == null) {
                return;
            }
            if (KEY_TERMINAL_VIEW_KEY_LOGGING.equals(key)) {
                mPreferences.setTerminalViewKeyLoggingEnabled(value, true);
            }
        }

        @Override
        public boolean getBoolean(String key, boolean defValue) {
            if (mPreferences == null) {
                return false;
            }
            if (KEY_TERMINAL_VIEW_KEY_LOGGING.equals(key)) {
                return mPreferences.isTerminalViewKeyLoggingEnabled(true);
            }
            return false;
        }
    }
}
