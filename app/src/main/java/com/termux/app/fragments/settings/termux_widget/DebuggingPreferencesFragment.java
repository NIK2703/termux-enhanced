package com.termux.app.fragments.settings.termux_widget;

import android.content.Context;

import androidx.annotation.Keep;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.R;
import com.termux.app.fragments.settings.DebuggingPreferencesFragmentBase;
import com.termux.shared.termux.settings.preferences.TermuxWidgetAppSharedPreferences;
import com.termux.shared.termux.settings.preferences.TermuxPluginDebuggingPreferences;

@Keep
public class DebuggingPreferencesFragment extends DebuggingPreferencesFragmentBase {

    @Override
    protected int getPreferencesResId() {
        return R.xml.termux_widget_debugging_preferences;
    }

    @Nullable
    @Override
    protected TermuxPluginDebuggingPreferences buildPreferences(@NonNull Context context) {
        return TermuxWidgetAppSharedPreferences.build(context, true);
    }

    public DebuggingPreferencesFragment() {}
}
