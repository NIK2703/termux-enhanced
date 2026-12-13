package com.termux.app.fragments.settings.termux;

import com.termux.app.TermuxAppConstants;

import android.content.Context;
import android.os.Bundle;
import android.view.View;

import androidx.annotation.Keep;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.preference.ListPreference;
import androidx.preference.Preference;
import androidx.preference.PreferenceGroup;
import androidx.preference.PreferenceManager;
import androidx.preference.SeekBarPreference;
import androidx.preference.SwitchPreferenceCompat;

import com.termux.R;
import com.termux.app.TermuxActivity;
import com.termux.app.fragments.settings.TermuxPreferenceFragmentBase;
import com.termux.app.terminal.io.autocomplete.MessageHistoryController;
import com.termux.shared.termux.extrakeys.KeyCombination;
import com.termux.shared.termux.settings.preferences.TermuxAppSharedPreferences;

import java.util.ArrayList;
import java.util.List;

/**
 * The single "Input" screen. Routes I/O preferences through
 * {@link TerminalIOPreferencesDataStore} and extra-keys visibility/hide-with-keyboard
 * through {@link TermuxAppSharedPreferences}.
 */
@Keep
public class TerminalIOPreferencesFragment extends TermuxPreferenceFragmentBase {

    /** The session shortcuts, in the order they are shown. */
    private static final String[] SESSION_SHORTCUT_KEYS = {
        "shortcut.create-session",
        "shortcut.next-session",
        "shortcut.previous-session",
        "shortcut.rename-session",
        "shortcut.previous-prompt",
        "shortcut.next-prompt"
    };

    private static final int HISTORY_MAX_MIN = 0;
    private static final int HISTORY_MAX_STEP = 10;

    @Override
    public void onCreatePreferences(Bundle savedInstanceState, String rootKey) {
        Context context = getContext();
        if (context == null) {
            return;
        }

        PreferenceManager preferenceManager = getPreferenceManager();
        preferenceManager.setPreferenceDataStore(new TerminalIOPreferencesDataStore(context));

        setPreferencesFromResource(R.xml.termux_terminal_io_preferences, rootKey);

        // "Never" greys out the rest of the section — see configureNeverDisablesSection.
        ListPreference extraKeysVisibility = findPreference("extra_keys_visibility");
        if (extraKeysVisibility != null) {
            configureNeverDisablesSection(extraKeysVisibility, "never");
        }

        configureSwitchListeners(context);

        final TermuxAppSharedPreferences appPrefs = TermuxAppSharedPreferences.build(context, true);

        configureHistorySlider(TermuxAppConstants.Preferences.MESSAGE_HISTORY_MAX, HISTORY_MAX_MIN,
            MessageHistoryController.MESSAGE_HISTORY_MAX_LIMIT, HISTORY_MAX_STEP);

        // Session shortcuts are combinations, not free text, so they are picked with the same
        // dialog the extra-keys editor uses (minus the delay entry) instead of being typed.
        for (String key : SESSION_SHORTCUT_KEYS) {
            Preference shortcutPref = findPreference(key);
            if (shortcutPref == null || appPrefs == null) {
                continue;
            }
            shortcutPref.setPersistent(false);
            shortcutPref.setSummary(sessionShortcutSummary(appPrefs, key));
            shortcutPref.setOnPreferenceClickListener(pref -> {
                showSessionShortcutPicker(appPrefs, key, pref.getTitle());
                return true;
            });
        }
    }

    /**
     * Wire the switches whose change only needs to rebroadcast a preference to the terminal
     * window. Each is looked up defensively because the XML layout is the source of truth.
     */
    private void configureSwitchListeners(@NonNull Context context) {
        SwitchPreferenceCompat textInputPref = findPreference(
                TermuxAppConstants.Preferences.TEXT_INPUT_TOGGLE_BUTTON_ENABLED);
        if (textInputPref != null) {
            textInputPref.setOnPreferenceChangeListener((preference, newValue) -> {
                android.content.Intent intent = new android.content.Intent(
                        TermuxAppConstants.Broadcasts.TEXT_INPUT_TOGGLE_BUTTON_ENABLED_CHANGED);
                intent.setPackage(context.getPackageName());
                context.sendBroadcast(intent);
                return true;
            });
        }

        // The placement is read live by the terminal window, which has to move the panel between
        // the two arrangements — hence a dedicated broadcast, not just a stored value.
        SwitchPreferenceCompat overTerminalPref = findPreference("text-input-over-terminal");
        if (overTerminalPref != null) {
            overTerminalPref.setOnPreferenceChangeListener((preference, newValue) -> {
                android.content.Intent intent =
                    new android.content.Intent(TermuxAppConstants.Broadcasts.TEXT_INPUT_OVER_TERMINAL_CHANGED);
                intent.setPackage(context.getPackageName());
                context.sendBroadcast(intent);
                return true;
            });
        }

        // The terminal window creates the row, so notify it to remove or restore the row promptly.
        SwitchPreferenceCompat quickActionsPref = findPreference("input-panel-quick-actions");
        if (quickActionsPref != null) {
            // The summary names the gesture fallback only while the row is off.
            quickActionsPref.setSummary(quickActionsPref.isChecked()
                ? null : getString(R.string.input_panel_quick_actions_disabled_summary));
            quickActionsPref.setOnPreferenceChangeListener((preference, newValue) -> {
                preference.setSummary(Boolean.TRUE.equals(newValue)
                    ? null : getString(R.string.input_panel_quick_actions_disabled_summary));
                android.content.Intent intent =
                    new android.content.Intent(TermuxAppConstants.Broadcasts.INPUT_PANEL_QUICK_ACTIONS_CHANGED);
                intent.setPackage(context.getPackageName());
                context.sendBroadcast(intent);
                return true;
            });
        }
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);

        // Registered on the view lifecycle owner so the result is not delivered to a dead view.
        // The picker is shown on the parent manager, which is the manager it reports back on.
        getParentFragmentManager().setFragmentResultListener(
            SignalPickerDialogFragment.REQUEST_KEY,
            getViewLifecycleOwner(),
            (requestKey, result) -> onSessionShortcutPicked(result));
    }

    // Session shortcuts

    /** The row summary: the bound combination, or the "not set" hint when nothing is bound. */
    @NonNull
    private String sessionShortcutSummary(@NonNull TermuxAppSharedPreferences prefs, @NonNull String key) {
        List<String> tokens = KeyCombination.parse(prefs.getShortcutString(key));
        if (tokens.isEmpty()) {
            return getString(R.string.shortcut_empty_summary);
        }
        return KeyCombination.toDisplayString(tokens);
    }

    private void showSessionShortcutPicker(@NonNull TermuxAppSharedPreferences prefs,
                                           @NonNull String key, @Nullable CharSequence title) {
        List<String> current = KeyCombination.parse(prefs.getShortcutString(key));
        SignalPickerDialogFragment.newInstanceForSessionShortcut(
                key, title != null ? title.toString() : key, current)
            .show(getParentFragmentManager(), "session_shortcut_picker");
    }

    private void onSessionShortcutPicked(@NonNull Bundle result) {
        String key = result.getString(SignalPickerDialogFragment.RESULT_REQUEST_ID);
        if (key == null || key.isEmpty()) {
            return;
        }

        Context context = getContext();
        if (context == null) {
            return;
        }
        TermuxAppSharedPreferences prefs = TermuxAppSharedPreferences.build(context, true);
        if (prefs == null) {
            return;
        }

        ArrayList<String> signals = result.getStringArrayList(SignalPickerDialogFragment.RESULT_SIGNALS);
        // An empty selection clears the binding — that is how a shortcut is turned off.
        prefs.setShortcutString(key, signals == null || signals.isEmpty() ? "" : KeyCombination.format(signals));

        Preference row = findPreference(key);
        if (row != null) {
            row.setSummary(sessionShortcutSummary(prefs, key));
        }

        // Shortcuts are re-read by setSessionShortcuts without recreating the Activity.
        TermuxActivity.updateTermuxActivityStyling(context, false);
    }

    /**
     * Greys out every other row of a section while its master row holds {@code neverValue}.
     * A ListPreference cannot drive app:dependency - that only reacts to a switch's checked
     * state - so value-based disabling has to be done here. The master row itself is always
     * left enabled, since it is the only way back out of the disabled state.
     */
    private void configureNeverDisablesSection(@NonNull ListPreference master,
                                               @NonNull String neverValue) {
        PreferenceGroup section = master.getParent();
        if (section == null) {
            return;
        }

        setSectionRowsEnabled(section, master, !neverValue.equals(master.getValue()));
        master.setOnPreferenceChangeListener((preference, newValue) -> {
            setSectionRowsEnabled(section, master, !neverValue.equals(String.valueOf(newValue)));
            return true;
        });
    }

    private static void setSectionRowsEnabled(@NonNull PreferenceGroup section,
                                              @NonNull Preference master, boolean enabled) {
        for (int i = 0; i < section.getPreferenceCount(); i++) {
            Preference row = section.getPreference(i);
            if (row == master) {
                continue;
            }
            row.setEnabled(enabled);
        }
    }

    private void configureHistorySlider(String key, int min, int max, int step) {
        SeekBarPreference slider = findPreference(key);
        if (slider == null) {
            return;
        }

        slider.setMin(min);
        slider.setMax(max);
        slider.setSeekBarIncrement(step);
        // seekBarIncrement only affects arrow keys. Continuous updates let the change listener
        // snap the thumb back to the step while the finger is still dragging.

        int initial = snapToStep(slider.getValue(), min, max, step);
        if (initial != slider.getValue()) {
            slider.setValue(initial);
        }
        updateHistorySliderSummary(slider, initial);

        slider.setOnPreferenceChangeListener((preference, newValue) -> {
            int requested = (Integer) newValue;
            int value = snapToStep(requested, min, max, step);
            updateHistorySliderSummary(slider, value);
            if (value != requested) {
                slider.setValue(value);
                return false;
            }
            return true;
        });
    }

    private static int snapToStep(int value, int min, int max, int step) {
        int snapped = Math.round((float) value / step) * step;
        return Math.max(min, Math.min(max, snapped));
    }

    private void updateHistorySliderSummary(@NonNull SeekBarPreference slider, int value) {
        slider.setSummary(value > TermuxAppConstants.History.MESSAGE_POPUP_LIMIT
            ? getString(R.string.input_history_max_popup_limit_summary,
                TermuxAppConstants.History.MESSAGE_POPUP_LIMIT)
            : null);
    }

    public TerminalIOPreferencesFragment() {}
}
