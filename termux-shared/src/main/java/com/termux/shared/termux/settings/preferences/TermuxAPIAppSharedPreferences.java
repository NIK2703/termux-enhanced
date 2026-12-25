package com.termux.shared.termux.settings.preferences;

import android.content.Context;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.shared.settings.preferences.SharedPreferenceUtils;
import com.termux.shared.termux.TermuxUtils;
import com.termux.shared.termux.settings.preferences.TermuxPreferenceConstants.TERMUX_API_APP;
import com.termux.shared.termux.TermuxConstants;

public class TermuxAPIAppSharedPreferences extends TermuxPluginAppSharedPreferences {

    private TermuxAPIAppSharedPreferences(@NonNull Context context) {
        super(context, TermuxConstants.TERMUX_API_DEFAULT_PREFERENCES_FILE_BASENAME_WITHOUT_EXTENSION, TERMUX_API_APP.KEY_LOG_LEVEL);
    }

    /**
     * Get {@link TermuxAPIAppSharedPreferences} for the Termux:API package context, or {@code null}
     * if that package's context is unavailable.
     */
    @Nullable
    public static TermuxAPIAppSharedPreferences build(@NonNull final Context context) {
        return TermuxUtils.buildPluginPreferences(context, TermuxConstants.TERMUX_API_PACKAGE_NAME,
            false, TermuxAPIAppSharedPreferences::new);
    }

    /**
     * Like {@link #build(Context)}, but if the Termux:API package context cannot be obtained, a
     * dialog is shown that exits the app when dismissed ({@code exitAppOnError}). Still returns
     * {@code null} if the context ends up unavailable.
     */
    public static TermuxAPIAppSharedPreferences build(@NonNull final Context context, final boolean exitAppOnError) {
        return TermuxUtils.buildPluginPreferences(context, TermuxConstants.TERMUX_API_PACKAGE_NAME,
            exitAppOnError, TermuxAPIAppSharedPreferences::new);
    }

    public int getLastPendingIntentRequestCode() {
        return SharedPreferenceUtils.getInt(mSharedPreferences, TERMUX_API_APP.KEY_LAST_PENDING_INTENT_REQUEST_CODE, TERMUX_API_APP.DEFAULT_VALUE_KEY_LAST_PENDING_INTENT_REQUEST_CODE);
    }

    public void setLastPendingIntentRequestCode(int lastPendingIntentRequestCode) {
        SharedPreferenceUtils.setInt(mSharedPreferences, TERMUX_API_APP.KEY_LAST_PENDING_INTENT_REQUEST_CODE, lastPendingIntentRequestCode, true);
    }

}
