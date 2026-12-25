package com.termux.shared.termux.settings.preferences;

import android.content.Context;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.shared.data.DataUtils;
import com.termux.shared.settings.preferences.SharedPreferenceUtils;
import com.termux.shared.termux.TermuxUtils;
import com.termux.shared.termux.settings.preferences.TermuxPreferenceConstants.TERMUX_FLOAT_APP;
import com.termux.shared.termux.TermuxConstants;

public class TermuxFloatAppSharedPreferences extends TermuxPluginAppSharedPreferences {

    private int mMinFontsize;
    private int mMaxFontsize;
    private int mDefaultFontsize;

    private TermuxFloatAppSharedPreferences(@NonNull Context context) {
        super(context, TermuxConstants.TERMUX_FLOAT_DEFAULT_PREFERENCES_FILE_BASENAME_WITHOUT_EXTENSION, TERMUX_FLOAT_APP.KEY_LOG_LEVEL);

        setFontVariables(context);
    }

    /**
     * Build from the Termux:Float package context.
     *
     * @return the prefs, or {@code null} if the package context could not be obtained.
     */
    @Nullable
    public static TermuxFloatAppSharedPreferences build(@NonNull final Context context) {
        return TermuxUtils.buildPluginPreferences(context, TermuxConstants.TERMUX_FLOAT_PACKAGE_NAME,
            false, TermuxFloatAppSharedPreferences::new);
    }

    /**
     * Build from the Termux:Float package context.
     *
     * @param exitAppOnError show an error dialog and exit the app if the context cannot be obtained.
     * @return the prefs, or {@code null} if the package context could not be obtained.
     */
    public static TermuxFloatAppSharedPreferences build(@NonNull final Context context, final boolean exitAppOnError) {
        return TermuxUtils.buildPluginPreferences(context, TermuxConstants.TERMUX_FLOAT_PACKAGE_NAME,
            exitAppOnError, TermuxFloatAppSharedPreferences::new);
    }

    public void setFontVariables(Context context) {
        int[] sizes = TermuxAppSharedPreferences.getDefaultFontSizes(context);

        mDefaultFontsize = sizes[0];
        mMinFontsize = sizes[1];
        mMaxFontsize = sizes[2];
    }

    public int getFontSize() {
        int fontSize = SharedPreferenceUtils.getIntStoredAsString(mSharedPreferences, TERMUX_FLOAT_APP.KEY_FONTSIZE, mDefaultFontsize);
        return DataUtils.clamp(fontSize, mMinFontsize, mMaxFontsize);
    }

    public void setFontSize(int value) {
        SharedPreferenceUtils.setIntStoredAsString(mSharedPreferences, TERMUX_FLOAT_APP.KEY_FONTSIZE, value, false);
    }

    public void changeFontSize(boolean increase) {
        int fontSize = getFontSize();

        fontSize += (increase ? 1 : -1) * 2;
        fontSize = Math.max(mMinFontsize, Math.min(fontSize, mMaxFontsize));

        setFontSize(fontSize);
    }

    public boolean isTerminalViewKeyLoggingEnabled(boolean readFromFile) {
        return SharedPreferenceUtils.getBoolean(getSharedPreferences(readFromFile),
            TERMUX_FLOAT_APP.KEY_TERMINAL_VIEW_KEY_LOGGING_ENABLED,
            TERMUX_FLOAT_APP.DEFAULT_VALUE_TERMINAL_VIEW_KEY_LOGGING_ENABLED);
    }

    public void setTerminalViewKeyLoggingEnabled(boolean value, boolean commitToFile) {
        SharedPreferenceUtils.setBoolean(mSharedPreferences, TERMUX_FLOAT_APP.KEY_TERMINAL_VIEW_KEY_LOGGING_ENABLED, value, commitToFile);
    }

}
