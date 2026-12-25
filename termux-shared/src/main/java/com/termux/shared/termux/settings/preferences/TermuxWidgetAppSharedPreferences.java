package com.termux.shared.termux.settings.preferences;

import android.content.Context;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.shared.settings.preferences.SharedPreferenceUtils;
import com.termux.shared.termux.TermuxUtils;
import com.termux.shared.termux.settings.preferences.TermuxPreferenceConstants.TERMUX_WIDGET_APP;
import com.termux.shared.termux.TermuxConstants;

import java.util.UUID;

public class TermuxWidgetAppSharedPreferences extends TermuxPluginAppSharedPreferences {

    private TermuxWidgetAppSharedPreferences(@NonNull Context context) {
        super(context, TermuxConstants.TERMUX_WIDGET_DEFAULT_PREFERENCES_FILE_BASENAME_WITHOUT_EXTENSION, TERMUX_WIDGET_APP.KEY_LOG_LEVEL);
    }

    /**
     * Get {@link TermuxWidgetAppSharedPreferences}.
     *
     * @param context context used to get the {@link TermuxConstants#TERMUX_WIDGET_PACKAGE_NAME} package context.
     * @return the {@link TermuxWidgetAppSharedPreferences}, or {@code null} if an exception is raised.
     */
    @Nullable
    public static TermuxWidgetAppSharedPreferences build(@NonNull final Context context) {
        return TermuxUtils.buildPluginPreferences(context, TermuxConstants.TERMUX_WIDGET_PACKAGE_NAME,
            false, TermuxWidgetAppSharedPreferences::new);
    }

    /**
     * Get the {@link TermuxWidgetAppSharedPreferences}.
     *
     * @param context context used to get the {@link TermuxConstants#TERMUX_WIDGET_PACKAGE_NAME} package context.
     * @param exitAppOnError If {@code true} and failed to get package context, then a dialog will
     *                       be shown which when dismissed will exit the app.
     * @return the {@link TermuxWidgetAppSharedPreferences}, or {@code null} if an exception is raised.
     */
    public static TermuxWidgetAppSharedPreferences build(@NonNull final Context context, final boolean exitAppOnError) {
        return TermuxUtils.buildPluginPreferences(context, TermuxConstants.TERMUX_WIDGET_PACKAGE_NAME,
            exitAppOnError, TermuxWidgetAppSharedPreferences::new);
    }

    public static String getGeneratedToken(@NonNull Context context) {
        TermuxWidgetAppSharedPreferences preferences = TermuxWidgetAppSharedPreferences.build(context, true);
        if (preferences == null) {
            return null;
        }
        return preferences.getGeneratedToken();
    }

    public String getGeneratedToken() {
        String token =  SharedPreferenceUtils.getString(mSharedPreferences, TERMUX_WIDGET_APP.KEY_TOKEN, null, true);
        if (token == null) {
            token = UUID.randomUUID().toString();
            SharedPreferenceUtils.setString(mSharedPreferences, TERMUX_WIDGET_APP.KEY_TOKEN, token, true);
        }
        return token;
    }

}
