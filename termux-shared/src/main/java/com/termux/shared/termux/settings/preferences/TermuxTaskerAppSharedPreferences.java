package com.termux.shared.termux.settings.preferences;

import android.content.Context;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.shared.settings.preferences.SharedPreferenceUtils;
import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.termux.TermuxUtils;
import com.termux.shared.termux.settings.preferences.TermuxPreferenceConstants.TERMUX_TASKER_APP;

public class TermuxTaskerAppSharedPreferences extends TermuxPluginAppSharedPreferences {

    private TermuxTaskerAppSharedPreferences(@NonNull Context context) {
        super(context, TermuxConstants.TERMUX_TASKER_DEFAULT_PREFERENCES_FILE_BASENAME_WITHOUT_EXTENSION, TERMUX_TASKER_APP.KEY_LOG_LEVEL);
    }

    /**
     * Get {@link TermuxTaskerAppSharedPreferences}.
     *
     * @param context context, used to get the {@link TermuxConstants#TERMUX_TASKER_PACKAGE_NAME}
     *                package context.
     * @return the preferences, or {@code null} if getting the package context failed.
     */
    @Nullable
    public static TermuxTaskerAppSharedPreferences build(@NonNull final Context context) {
        return TermuxUtils.buildPluginPreferences(context, TermuxConstants.TERMUX_TASKER_PACKAGE_NAME,
            false, TermuxTaskerAppSharedPreferences::new);
    }

    /**
     * Get {@link TermuxTaskerAppSharedPreferences}.
     *
     * @param context context, used to get the {@link TermuxConstants#TERMUX_TASKER_PACKAGE_NAME}
     *                package context.
     * @param exitAppOnError If {@code true} and failed to get package context, a dialog is shown
     *                       which exits the app when dismissed.
     * @return the preferences, or {@code null} if getting the package context failed.
     */
    public static TermuxTaskerAppSharedPreferences build(@NonNull final Context context, final boolean exitAppOnError) {
        return TermuxUtils.buildPluginPreferences(context, TermuxConstants.TERMUX_TASKER_PACKAGE_NAME,
            exitAppOnError, TermuxTaskerAppSharedPreferences::new);
    }

    public int getLastPendingIntentRequestCode() {
        return SharedPreferenceUtils.getInt(mSharedPreferences, TERMUX_TASKER_APP.KEY_LAST_PENDING_INTENT_REQUEST_CODE, TERMUX_TASKER_APP.DEFAULT_VALUE_KEY_LAST_PENDING_INTENT_REQUEST_CODE);
    }

    public void setLastPendingIntentRequestCode(int lastPendingIntentRequestCode) {
        SharedPreferenceUtils.setInt(mSharedPreferences, TERMUX_TASKER_APP.KEY_LAST_PENDING_INTENT_REQUEST_CODE, lastPendingIntentRequestCode, false);
    }

}
