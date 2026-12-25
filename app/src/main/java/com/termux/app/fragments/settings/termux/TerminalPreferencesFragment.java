package com.termux.app.fragments.settings.termux;

import android.content.Context;
import android.os.Bundle;

import androidx.annotation.Keep;
import androidx.preference.EditTextPreference;
import androidx.preference.ListPreference;
import androidx.preference.Preference;
import androidx.preference.SwitchPreferenceCompat;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.termux.R;
import com.termux.app.TermuxActivity;
import com.termux.app.fragments.settings.TermuxPreferenceFragmentBase;
import com.termux.app.notification.TermuxTerminalNotificationDispatcher;
import com.termux.shared.termux.settings.preferences.TermuxAPIAppSharedPreferences;
import com.termux.shared.termux.settings.preferences.TermuxAppSharedPreferences;
import com.termux.shared.termux.settings.preferences.TermuxFloatAppSharedPreferences;
import com.termux.shared.termux.settings.preferences.TermuxTaskerAppSharedPreferences;
import com.termux.shared.termux.settings.preferences.TermuxWidgetAppSharedPreferences;

/**
 * The "Terminal" screen. Every migrated {@code termux.properties} key now lives in
 * {@link TermuxAppSharedPreferences}. No {@link androidx.preference.PreferenceDataStore}
 * is used — each preference is wired with a non-persistent backing (setPersistent(false))
 * plus an explicit OnPreferenceChangeListener that writes through to
 * TermuxAppSharedPreferences and refreshes the activity styling where relevant.
 */
@Keep
public class TerminalPreferencesFragment extends TermuxPreferenceFragmentBase {

    @Override
    public void onCreatePreferences(Bundle savedInstanceState, String rootKey) {
        Context context = getContext();
        if (context == null) {
            return;
        }

        setPreferencesFromResource(R.xml.termux_terminal_preferences, rootKey);

        TermuxAppSharedPreferences prefs = TermuxAppSharedPreferences.build(context, true);
        if (prefs == null) {
            return;
        }

        // --- Terminal: View ---
        configureIntEditText("delete-tmpdir-files-older-than-x-days-on-exit",
            prefs.getDeleteTMPDIRFilesOlderThanXDaysOnExit(),
            value -> prefs.setDeleteTMPDIRFilesOlderThanXDaysOnExit(value), false);

        configureListPreference("bell-character",
            bellBehaviourToString(prefs.getBellBehaviour()),
            R.array.bell_character_values,
            value -> prefs.setBellBehaviour(stringToBellBehaviour(value)), true);

        configureHapticFeedbackDialog(prefs);

        configureStringEditText("default-working-directory", prefs.getDefaultWorkingDirectory(),
            value -> prefs.setDefaultWorkingDirectory(value), false);

        // --- Key behaviour ---
        // Back/Volume/keyboard/shortcut toggles etc. migrated to the "Input" screen
        // (TerminalIOPreferencesDataStore).

        // Night/theme mode is configured on the Display screen (theme_mode) to avoid a duplicate.

        // --- Misc ---
        configureSwitch("allow-external-apps", prefs.shouldAllowExternalApps(),
            value -> prefs.setAllowExternalApps(value), false);

        configureSwitch("disable-file-share-receiver", prefs.isFileShareReceiverDisabled(),
            value -> prefs.setFileShareReceiverDisabled(value), false);

        configureSwitch("disable-file-view-receiver", prefs.isFileViewReceiverDisabled(),
            value -> prefs.setFileViewReceiverDisabled(value), false);

        configureSwitch("run-termux-am-socket-server", prefs.shouldRunTermuxAmSocketServer(),
            value -> prefs.setRunTermuxAmSocketServer(value), false);

        // --- Diagnostics (migrated from the deleted Debugging screen) ---
        configureSwitch("plugin_error_notifications_enabled", prefs.arePluginErrorNotificationsEnabled(false),
            value -> prefs.setPluginErrorNotificationsEnabled(value), false);

        configureSwitch("crash_report_notifications_enabled", prefs.areCrashReportNotificationsEnabled(false),
            value -> prefs.setCrashReportNotificationsEnabled(value), false);

        // --- Notifications a program in the terminal asked for ---
        // Delivery mode only. The toast's signal is the existing bell behaviour ("bell-character")
        // above, so there is no second place to configure vibration or sound.
        configureListPreference("notification_delivery_mode",
            prefs.getNotificationDeliveryMode(false),
            R.array.notification_delivery_mode_values,
            value -> prefs.setNotificationDeliveryMode(value), false);

        configureListPreference("notification_osc133_delivery_mode",
            prefs.getNotificationOsc133DeliveryMode(false),
            R.array.notification_delivery_mode_values,
            value -> prefs.setNotificationOsc133DeliveryMode(value), false);

        configureSwitch("notification_inline_reply_enabled", prefs.areNotificationInlineRepliesEnabled(false),
            value -> prefs.setNotificationInlineRepliesEnabled(value), false);

        // The summary names the window, so its number is formatted in here from the dispatcher's own
        // constant rather than repeated as a literal in every translation.
        SwitchPreferenceCompat dedupPref = findPreference("notification_deduplication_enabled");
        if (dedupPref != null)
        {
            dedupPref.setSummary(getString(R.string.termux_notification_deduplication_summary,
                TermuxTerminalNotificationDispatcher.DUPLICATE_WINDOW_MS));
        }
        configureSwitch("notification_deduplication_enabled", prefs.isNotificationDeduplicationEnabled(false),
            value -> prefs.setNotificationDeduplicationEnabled(value), false);

        Preference prefixFiltersPref = findPreference("notification_prefix_filters");
        if (prefixFiltersPref != null) {
            prefixFiltersPref.setPersistent(false);
            prefixFiltersPref.setOnPreferenceClickListener(preference -> {
                new NotificationFiltersDialogFragment()
                    .show(getParentFragmentManager(), NotificationFiltersDialogFragment.TAG);
                return true;
            });
        }

        Preference osc133FiltersPref = findPreference("osc133_prefix_filters");
        if (osc133FiltersPref != null) {
            osc133FiltersPref.setPersistent(false);
            osc133FiltersPref.setOnPreferenceClickListener(preference -> {
                new Osc133FiltersDialogFragment()
                    .show(getParentFragmentManager(), Osc133FiltersDialogFragment.TAG);
                return true;
            });
        }

        configureOsc94ProgressDisplayPreference(prefs);

        ListPreference logLevelPref = findPreference("log_level");
        if (logLevelPref != null) {
            setLogLevelListPreferenceData(logLevelPref, context, prefs.getLogLevel());
            logLevelPref.setPersistent(false);
            logLevelPref.setOnPreferenceChangeListener((preference, newValue) -> {
                prefs.setLogLevel(context, Integer.parseInt((String) newValue));
                return true;
            });
        }

        // --- Add-ons (Termux:API, Termux:Float, Termux:Tasker, Termux:Widget) ---
        // Shown only when the corresponding add-on app is installed.
        new Thread() {
            @Override
            public void run() {
                configureTermuxAPIPreference(context);
                configureTermuxFloatPreference(context);
                configureTermuxTaskerPreference(context);
                configureTermuxWidgetPreference(context);
            }
        }.start();
    }

    // --- Helpers ---

    private void configureHapticFeedbackDialog(TermuxAppSharedPreferences prefs) {
        Preference pref = findPreference("terminal-haptic-feedback");
        if (pref == null) {
            return;
        }
        pref.setPersistent(false);
        pref.setOnPreferenceClickListener(preference -> {
            Context ctx = getContext();
            if (ctx == null) {
                return true;
            }
            final boolean[] checked = {
                prefs.isTerminalHapticOverviewCardHoverEnabled(),
                prefs.isTerminalHapticScrollbarMarkEnabled(),
                prefs.isTerminalHapticLongPressArrowStepEnabled(),
                prefs.isTerminalHapticTabStripScrollEnabled()
            };
            final CharSequence[] labels = {
                ctx.getString(R.string.terminal_haptic_overview_card_hover_title),
                ctx.getString(R.string.terminal_haptic_scrollbar_mark_title),
                ctx.getString(R.string.terminal_haptic_long_press_arrow_step_title),
                ctx.getString(R.string.terminal_haptic_tab_strip_scroll_title)
            };

            new MaterialAlertDialogBuilder(ctx, R.style.ThemeOverlay_TermuxActivity_Dialog)
                .setTitle(R.string.terminal_haptic_feedback_title)
                .setMultiChoiceItems(labels, checked,
                    (dialog, which, isChecked) -> checked[which] = isChecked)
                .setPositiveButton(android.R.string.ok, (dialog, which) -> {
                    prefs.setTerminalHapticOverviewCardHoverEnabled(checked[0]);
                    prefs.setTerminalHapticScrollbarMarkEnabled(checked[1]);
                    prefs.setTerminalHapticLongPressArrowStepEnabled(checked[2]);
                    prefs.setTerminalHapticTabStripScrollEnabled(checked[3]);
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
            return true;
        });
    }

    private void configureSwitch(String key, boolean current,
                                 PreferenceValueSetter<Boolean> setter, boolean affectsStyling) {
        SwitchPreferenceCompat pref = findPreference(key);
        if (pref == null) {
            return;
        }
        pref.setPersistent(false);
        pref.setChecked(current);
        pref.setOnPreferenceChangeListener((preference, newValue) -> {
            boolean value = (Boolean) newValue;
            setter.set(value);
            if (affectsStyling) {
                updateStyling();
            }
            return true;
        });
    }

    private void configureListPreference(String key, String current, int valueArrayRes,
                                         PreferenceValueSetter<String> setter, boolean affectsStyling) {
        ListPreference pref = findPreference(key);
        if (pref == null) {
            return;
        }
        pref.setPersistent(false);
        if (current != null) {
            pref.setValue(current);
        }
        pref.setOnPreferenceChangeListener((preference, newValue) -> {
            String value = (String) newValue;
            setter.set(value);
            if (affectsStyling) {
                updateStyling();
            }
            return true;
        });
    }

    private void configureStringEditText(String key, String current,
                                         PreferenceValueSetter<String> setter, boolean affectsStyling) {
        EditTextPreference pref = findPreference(key);
        if (pref == null) {
            return;
        }
        pref.setPersistent(false);
        pref.setText(current);
        pref.setSummary(current != null && !current.isEmpty() ? current : getString(R.string.empty_value_summary));
        pref.setOnPreferenceChangeListener((preference, newValue) -> {
            String value = (String) newValue;
            setter.set(value);
            pref.setSummary(value != null && !value.isEmpty() ? value : getString(R.string.empty_value_summary));
            if (affectsStyling) {
                updateStyling();
            }
            return true;
        });
    }

    private void configureIntEditText(String key, int current,
                                     PreferenceValueSetter<Integer> setter, boolean affectsStyling) {
        EditTextPreference pref = findPreference(key);
        if (pref == null) {
            return;
        }
        pref.setPersistent(false);
        String currentStr = String.valueOf(current);
        pref.setText(currentStr);
        pref.setSummary(currentStr);
        pref.setOnPreferenceChangeListener((preference, newValue) -> {
            String raw = (String) newValue;
            int value;
            try {
                value = Integer.parseInt(raw);
            } catch (NumberFormatException e) {
                value = -1;
            }
            if (value < -1) {
                value = -1;
            }
            if (value > 100000) {
                value = 100000;
            }
            String normalized = String.valueOf(value);
            pref.setText(normalized);
            pref.setSummary(normalized);
            setter.set(value);
            if (affectsStyling) {
                updateStyling();
            }
            return true;
        });
    }

    private void updateStyling() {
        Context context = getContext();
        if (context != null) {
            TermuxActivity.updateTermuxActivityStyling(context, true);
        }
    }

    private interface PreferenceValueSetter<T> {
        void set(T value);
    }

    // --- TerminalEmulator bell-behaviour converters ---

    private String bellBehaviourToString(int behaviour) {
        switch (behaviour) {
            case 2: return "beep";
            case 3: return "ignore";
            default: return "vibrate";
        }
    }

    private int stringToBellBehaviour(String value) {
        if ("beep".equals(value)) {
            return 2;
        }
        if ("ignore".equals(value)) {
            return 3;
        }
        return 1;
    }

    // --- Add-on visibility (mirrors SettingsActivity.RootPreferencesFragment) ---

    private void configureTermuxAPIPreference(Context context) {
        configureAddonVisibility("termux_api",
            TermuxAPIAppSharedPreferences.build(context, false) != null);
    }

    private void configureTermuxFloatPreference(Context context) {
        configureAddonVisibility("termux_float",
            TermuxFloatAppSharedPreferences.build(context, false) != null);
    }

    private void configureTermuxTaskerPreference(Context context) {
        configureAddonVisibility("termux_tasker",
            TermuxTaskerAppSharedPreferences.build(context, false) != null);
    }

    private void configureTermuxWidgetPreference(Context context) {
        configureAddonVisibility("termux_widget",
            TermuxWidgetAppSharedPreferences.build(context, false) != null);
    }

    private void configureAddonVisibility(String key, boolean installed) {
        Preference pref = findPreference(key);
        if (pref != null) {
            pref.setVisible(installed);
        }
    }

    public TerminalPreferencesFragment() {}
}
