package com.termux.app.fragments.settings;

import android.content.Context;
import android.os.Bundle;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.preference.ListPreference;
import androidx.preference.Preference;
import androidx.preference.PreferenceCategory;
import androidx.preference.PreferenceDataStore;
import androidx.preference.PreferenceFragmentCompat;
import androidx.preference.PreferenceScreen;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.termux.R;
import com.termux.app.TermuxActivity;
import com.termux.shared.logger.Logger;
import com.termux.shared.termux.settings.preferences.TermuxAppSharedPreferences;
import com.termux.shared.termux.settings.preferences.TermuxPreferenceConstants;

/**
 * Base class for all Termux settings fragments. Removes the default AndroidX
 * Preference dividers so no stray separator line is drawn at the end of each
 * preference category (sub-section) on a settings screen.
 */
public abstract class TermuxPreferenceFragmentBase extends PreferenceFragmentCompat {

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);
        setDivider(null);

        // Set the Activity title from the PreferenceScreen title if present.
        PreferenceScreen screen = getPreferenceScreen();
        if (screen != null && screen.getTitle() != null) {
            AppCompatActivity activity = (AppCompatActivity) requireActivity();
            activity.setTitle(screen.getTitle());
        }
    }

    /**
     * Populates a {@link ListPreference} with the available log levels and selects the current one.
     * Shared by every settings screen that exposes a "Log level" control (the main Diagnostics
     * screen and the per-plugin Debugging sub-screens) so the helper lives in one place.
     */
    @NonNull
    public static ListPreference setLogLevelListPreferenceData(@NonNull ListPreference logLevelListPreference,
                                                              @NonNull Context context, int logLevel) {
        CharSequence[] logLevels = Logger.getLogLevelsArray();
        CharSequence[] logLevelLabels = Logger.getLogLevelLabelsArray(context, logLevels);

        logLevelListPreference.setEntryValues(logLevels);
        logLevelListPreference.setEntries(logLevelLabels);

        logLevelListPreference.setValue(String.valueOf(logLevel));
        logLevelListPreference.setDefaultValue(Logger.DEFAULT_LOG_LEVEL);

        return logLevelListPreference;
    }

    protected void setupPreferences(@NonNull PreferenceDataStore dataStore, int preferencesResId, String rootKey) {
        getPreferenceManager().setPreferenceDataStore(dataStore);
        setPreferencesFromResource(preferencesResId, rootKey);
    }

    protected void configureLoggingPreferences(@NonNull Context context, int logLevel) {
        PreferenceCategory loggingCategory = findPreference("logging");
        if (loggingCategory == null) {
            return;
        }

        ListPreference logLevelListPreference = findPreference("log_level");
        if (logLevelListPreference != null) {
            setLogLevelListPreferenceData(logLevelListPreference, context, logLevel);
            loggingCategory.addPreference(logLevelListPreference);
        }
    }

    /**
     * Wires the OSC 9;4 progress placement row, shared by every settings screen that exposes it.
     * The row opens a single-choice dialog and saves the selected mode immediately.
     */
    protected void configureOsc94ProgressDisplayPreference(
        @Nullable TermuxAppSharedPreferences prefs) {
        final Context context = getContext();
        if (context == null) {
            return;
        }
        final Preference pref = findPreference(
            TermuxPreferenceConstants.TERMUX_APP.KEY_OSC94_PROGRESS_DISPLAY_MODE);
        if (pref == null) {
            return;
        }
        pref.setPersistent(false);

        final String[] modeValues = {
            TermuxPreferenceConstants.TERMUX_APP.VALUE_OSC94_PROGRESS_DISPLAY_MODE_STATUS_BAR,
            TermuxPreferenceConstants.TERMUX_APP.VALUE_OSC94_PROGRESS_DISPLAY_MODE_TERMINAL_TOP,
            TermuxPreferenceConstants.TERMUX_APP.VALUE_OSC94_PROGRESS_DISPLAY_MODE_TAB_ONLY
        };
        final String[] modeLabels = {
            context.getString(R.string.terminal_osc94_progress_display_status_bar),
            context.getString(R.string.terminal_osc94_progress_display_terminal_top),
            context.getString(R.string.terminal_osc94_progress_display_tab_only)
        };

        final String currentMode = prefs != null
            ? prefs.getOsc94ProgressDisplayMode()
            : TermuxPreferenceConstants.TERMUX_APP.DEFAULT_VALUE_OSC94_PROGRESS_DISPLAY_MODE;
        final int currentIndex = indexOf(modeValues, currentMode);
        pref.setSummary(modeLabels[currentIndex]);

        pref.setOnPreferenceClickListener(preference -> {
            // The preference can change outside this row (or after another surface updates it),
            // so resolve the selected item when the dialog opens instead of capturing it once.
            final String mode = prefs != null
                ? prefs.getOsc94ProgressDisplayMode()
                : TermuxPreferenceConstants.TERMUX_APP.DEFAULT_VALUE_OSC94_PROGRESS_DISPLAY_MODE;
            final int selectedIndex = indexOf(modeValues, mode);
            new MaterialAlertDialogBuilder(context,
                R.style.ThemeOverlay_TermuxActivity_Dialog)
                .setTitle(R.string.terminal_osc94_progress_display_title)
                .setSingleChoiceItems(modeLabels, selectedIndex, (dialog, which) -> {
                    if (which == selectedIndex) {
                        dialog.dismiss();
                        return;
                    }
                    if (prefs != null) {
                        prefs.setOsc94ProgressDisplayMode(modeValues[which]);
                    }
                    pref.setSummary(modeLabels[which]);
                    TermuxActivity.updateTermuxActivityStyling(context, true);
                    dialog.dismiss();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
            return true;
        });
    }

    private static int indexOf(@NonNull String[] values, @Nullable String value) {
        for (int i = 0; i < values.length; i++) {
            if (values[i].equals(value)) {
                return i;
            }
        }
        return 0;
    }
}
