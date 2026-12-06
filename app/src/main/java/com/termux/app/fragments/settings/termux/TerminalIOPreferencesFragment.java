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
import androidx.preference.PreferenceDataStore;
import androidx.preference.PreferenceGroup;
import androidx.preference.PreferenceManager;
import androidx.preference.SeekBarPreference;
import androidx.preference.SwitchPreferenceCompat;

import com.termux.R;
import com.termux.shared.termux.settings.preferences.TermuxPreferenceConstants;
import com.termux.app.TermuxActivity;
import com.termux.app.fragments.settings.TermuxPreferenceFragmentBase;
import com.termux.app.terminal.ui.TermuxActivityBroadcastManager;
import com.termux.app.terminal.io.autocomplete.MessageHistoryController;
import com.termux.shared.termux.extrakeys.KeyCombination;
import com.termux.shared.termux.settings.preferences.TermuxAppSharedPreferences;
import com.termux.shared.termux.settings.properties.TermuxPropertyConstants;

import java.util.ArrayList;
import java.util.List;

/**
 * The single "Input" screen. Routes I/O preferences through
 * {@link TerminalIOPreferencesDataStore} and extra-keys visibility/hide-with-keyboard
 * through {@link TermuxAppSharedPreferences}.
 */
@Keep
public class TerminalIOPreferencesFragment extends TermuxPreferenceFragmentBase {

    /** The four session shortcuts, in the order they are shown. */
    private static final String[] SESSION_SHORTCUT_KEYS = {
        "shortcut.create-session",
        "shortcut.next-session",
        "shortcut.previous-session",
        "shortcut.rename-session"
    };

    private static final int HISTORY_MAX_MIN = 0;
    private static final int HISTORY_MAX_STEP = 10;

    @Override
    public void onCreatePreferences(Bundle savedInstanceState, String rootKey) {
        Context context = getContext();
        if (context == null) return;

        PreferenceManager preferenceManager = getPreferenceManager();
        preferenceManager.setPreferenceDataStore(new TerminalIOPreferencesDataStore(context));

        setPreferencesFromResource(R.xml.termux_terminal_io_preferences, rootKey);

        // "Never" greys out the rest of the section — see configureNeverDisablesSection.
        ListPreference extraKeysVisibility = findPreference("extra_keys_visibility");
        if (extraKeysVisibility != null) {
            configureNeverDisablesSection(extraKeysVisibility, "never");
        }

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

        final TermuxAppSharedPreferences appPrefs = TermuxAppSharedPreferences.build(context, true);

        configureHistorySlider(TermuxAppConstants.Preferences.MESSAGE_HISTORY_MAX, HISTORY_MAX_MIN,
            MessageHistoryController.MESSAGE_HISTORY_MAX_LIMIT, HISTORY_MAX_STEP);

        // Session shortcuts are combinations, not free text, so they are picked with the same
        // dialog the extra-keys editor uses (minus the delay entry) instead of being typed.
        for (String key : SESSION_SHORTCUT_KEYS) {
            Preference shortcutPref = findPreference(key);
            if (shortcutPref == null || appPrefs == null) continue;
            shortcutPref.setPersistent(false);
            shortcutPref.setSummary(sessionShortcutSummary(appPrefs, key));
            shortcutPref.setOnPreferenceClickListener(pref -> {
                showSessionShortcutPicker(appPrefs, key, pref.getTitle());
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
        if (tokens.isEmpty()) return getString(R.string.shortcut_empty_summary);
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
        if (key == null || key.isEmpty()) return;

        Context context = getContext();
        if (context == null) return;
        TermuxAppSharedPreferences prefs = TermuxAppSharedPreferences.build(context, true);
        if (prefs == null) return;

        ArrayList<String> signals = result.getStringArrayList(SignalPickerDialogFragment.RESULT_SIGNALS);
        // An empty selection clears the binding — that is how a shortcut is turned off.
        prefs.setShortcutString(key, signals == null || signals.isEmpty() ? "" : KeyCombination.format(signals));

        Preference row = findPreference(key);
        if (row != null) row.setSummary(sessionShortcutSummary(prefs, key));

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
        if (section == null) return;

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
            if (row == master) continue;
            row.setEnabled(enabled);
        }
    }

    private void configureHistorySlider(String key, int min, int max, int step) {
        SeekBarPreference slider = findPreference(key);
        if (slider == null) return;

        slider.setMin(min);
        slider.setMax(max);
        slider.setSeekBarIncrement(step);
        // seekBarIncrement only affects arrow keys. Continuous updates let the change listener
        // snap the thumb back to the step while the finger is still dragging.

        int initial = snapToStep(slider.getValue(), min, max, step);
        if (initial != slider.getValue()) slider.setValue(initial);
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

}

class TerminalIOPreferencesDataStore extends PreferenceDataStore {

    private final Context mContext;
    private final TermuxAppSharedPreferences mPreferences;

    public TerminalIOPreferencesDataStore(Context context) {
        mContext = context;
        mPreferences = TermuxAppSharedPreferences.build(context, true);
    }

    private android.content.SharedPreferences getTermuxPrefs() {
        return mContext.getSharedPreferences(TermuxAppConstants.Preferences.FILE_NAME, Context.MODE_PRIVATE);
    }

    private void notifyAutoCompleteSettingsChanged() {
        TermuxActivityBroadcastManager.notifyAutoCompleteSettingsChanged(mContext);
    }

    @Override
    public void putBoolean(String key, boolean value) {
        if (mPreferences == null) return;
        if (key == null) return;

        switch (key) {
            case "soft_keyboard_enabled":
                mPreferences.setSoftKeyboardEnabled(value);
                break;
            case "soft_keyboard_enabled_only_if_no_hardware":
                mPreferences.setSoftKeyboardEnabledOnlyIfNoHardware(value);
                break;
            case "keyboard_state_follow_tab_switch":
                mPreferences.setKeyboardStateFollowTabSwitch(value);
                break;
            case "double_tap_terminal_opens_keyboard":
                mPreferences.setDoubleTapTerminalOpenKeyboard(value);
                break;
            case "back-key":
                mPreferences.setBackKeyBehaviour(value
                    ? TermuxPropertyConstants.IVALUE_BACK_KEY_BEHAVIOUR_ESCAPE
                    : TermuxPropertyConstants.IVALUE_BACK_KEY_BEHAVIOUR_BACK);
                break;
            case "volume-keys":
                mPreferences.setVolumeKeysBehaviour(value
                    ? TermuxPropertyConstants.IVALUE_VOLUME_KEY_BEHAVIOUR_VIRTUAL
                    : TermuxPropertyConstants.IVALUE_VOLUME_KEY_BEHAVIOUR_VOLUME);
                break;
            case "ctrl-space-workaround":
                mPreferences.setCtrlSpaceWorkaround(value);
                break;
            case "enforce-char-based-input":
                mPreferences.setEnforceCharBasedInput(value);
                break;
            case "disable-hardware-keyboard-shortcuts":
                mPreferences.setHardwareKeyboardShortcutsDisabled(value);
                break;
            case "terminal-onclick-url-open":
                mPreferences.setOpenTerminalTranscriptURLOnClick(value);
                break;
            case "hide-soft-keyboard-on-startup":
                mPreferences.setSoftKeyboardHiddenOnStartup(value);
                break;
            case TermuxAppConstants.Preferences.TEXT_INPUT_TOGGLE_BUTTON_ENABLED:
                getTermuxPrefs().edit().putBoolean(
                        TermuxAppConstants.Preferences.TEXT_INPUT_TOGGLE_BUTTON_ENABLED, value).apply();
                break;
            case "text-input-over-terminal":
                if (mPreferences != null) mPreferences.setTextInputOverTerminalEnabled(value);
                break;
            case "input-panel-quick-actions":
                if (mPreferences != null) mPreferences.setInputPanelQuickActionsEnabled(value);
                break;
            case "text_input_append_enter":
                if (mPreferences != null) mPreferences.setTextInputAppendEnter(value);
                break;
            case TermuxAppConstants.Preferences.PER_DIRECTORY_MESSAGE_HISTORY:
                getTermuxPrefs().edit().putBoolean(TermuxAppConstants.Preferences.PER_DIRECTORY_MESSAGE_HISTORY, value).apply();
                break;
            case TermuxAppConstants.Preferences.MESSAGE_HISTORY_ABSORB_PREFIXES:
                getTermuxPrefs().edit().putBoolean(TermuxAppConstants.Preferences.MESSAGE_HISTORY_ABSORB_PREFIXES, value).apply();
                break;
            case TermuxAppConstants.Preferences.AUTOCOMPLETE_SENTENCES_ENABLED:
                getTermuxPrefs().edit().putBoolean(TermuxAppConstants.Preferences.AUTOCOMPLETE_SENTENCES_ENABLED, value).apply();
                notifyAutoCompleteSettingsChanged();
                break;
            default:
                break;
        }
    }

    @Override
    public void putInt(String key, int value) {
        if (key == null) return;
        switch (key) {
            case TermuxPreferenceConstants.TERMUX_APP.KEY_SUGGESTIONS_MAX_COUNT:
                getTermuxPrefs().edit().putInt(TermuxPreferenceConstants.TERMUX_APP.KEY_SUGGESTIONS_MAX_COUNT, value).apply();
                notifyAutoCompleteSettingsChanged();
                break;
            case TermuxAppConstants.Preferences.MESSAGE_HISTORY_MAX:
                getTermuxPrefs().edit().putInt(TermuxAppConstants.Preferences.MESSAGE_HISTORY_MAX, value).apply();
                break;
            default:
                break;
        }
    }

    @Override
    public boolean getBoolean(String key, boolean defValue) {
        if (mPreferences == null) return false;

        switch (key) {
            case "soft_keyboard_enabled":
                return mPreferences.isSoftKeyboardEnabled();
            case "soft_keyboard_enabled_only_if_no_hardware":
                return mPreferences.isSoftKeyboardEnabledOnlyIfNoHardware();
            case "keyboard_state_follow_tab_switch":
                return mPreferences.isKeyboardStateFollowTabSwitch();
            case "double_tap_terminal_opens_keyboard":
                return mPreferences.shouldDoubleTapTerminalOpenKeyboard();
            case "back-key":
                return mPreferences.isBackKeyTheEscapeKey();
            case "volume-keys":
                return !mPreferences.areVirtualVolumeKeysDisabled();
            case "ctrl-space-workaround":
                return mPreferences.isUsingCtrlSpaceWorkaround();
            case "enforce-char-based-input":
                return mPreferences.isEnforcingCharBasedInput();
            case "disable-hardware-keyboard-shortcuts":
                return mPreferences.areHardwareKeyboardShortcutsDisabled();
            case "terminal-onclick-url-open":
                return mPreferences.shouldOpenTerminalTranscriptURLOnClick();
            case "hide-soft-keyboard-on-startup":
                return mPreferences.shouldSoftKeyboardBeHiddenOnStartup();
            case TermuxAppConstants.Preferences.TEXT_INPUT_TOGGLE_BUTTON_ENABLED:
                return getTermuxPrefs().getBoolean(
                        TermuxAppConstants.Preferences.TEXT_INPUT_TOGGLE_BUTTON_ENABLED, true);
            case "text-input-over-terminal":
                return mPreferences == null || mPreferences.isTextInputOverTerminalEnabled();
            case "input-panel-quick-actions":
                return mPreferences == null || mPreferences.areInputPanelQuickActionsEnabled();
            case "text_input_append_enter":
                return mPreferences != null && mPreferences.shouldTextInputAppendEnter();
            case TermuxAppConstants.Preferences.PER_DIRECTORY_MESSAGE_HISTORY:
                return getTermuxPrefs().getBoolean(TermuxAppConstants.Preferences.PER_DIRECTORY_MESSAGE_HISTORY, false);
            case TermuxAppConstants.Preferences.MESSAGE_HISTORY_ABSORB_PREFIXES:
                return getTermuxPrefs().getBoolean(TermuxAppConstants.Preferences.MESSAGE_HISTORY_ABSORB_PREFIXES, false);
            case TermuxAppConstants.Preferences.AUTOCOMPLETE_SENTENCES_ENABLED:
                return getTermuxPrefs().getBoolean(TermuxAppConstants.Preferences.AUTOCOMPLETE_SENTENCES_ENABLED, true);
            default:
                return false;
        }
    }

    @Override
    public int getInt(String key, int defValue) {
        if (key == null) return defValue;
        switch (key) {
            case TermuxPreferenceConstants.TERMUX_APP.KEY_SUGGESTIONS_MAX_COUNT:
                return getTermuxPrefs().getInt(TermuxPreferenceConstants.TERMUX_APP.KEY_SUGGESTIONS_MAX_COUNT, 4);
            case TermuxAppConstants.Preferences.MESSAGE_HISTORY_MAX:
                return getTermuxPrefs().getInt(TermuxAppConstants.Preferences.MESSAGE_HISTORY_MAX,
                    TermuxAppConstants.History.MESSAGE_MAX_DEFAULT);
            default:
                return defValue;
        }
    }

    @Override
    public String getString(String key, String defValue) {
        if (key == null || mPreferences == null) return defValue;
        switch (key) {
            case TermuxPropertyConstants.KEY_EXTRA_KEYS_SPECIAL_BUTTON_MODE:
                return mPreferences.getExtraKeysSpecialButtonMode();
            case "extra-keys-haptic":
                int hapticVal = mPreferences.getExtraKeysHaptic();
                String hapticStr = TermuxPropertyConstants.MAP_EXTRA_KEYS_HAPTIC.inverse().get(hapticVal);
                return hapticStr != null ? hapticStr : TermuxPropertyConstants.DEFAULT_VALUE_EXTRA_KEYS_HAPTIC;
            case "extra_keys_visibility":
                if (mPreferences == null) return "keyboard";
                if (!mPreferences.shouldShowTerminalToolbar()) return "never";
                if (mPreferences.shouldHideExtraKeysWithKeyboard()) return "keyboard";
                return mPreferences.isExtraKeysKeyboardOnlyInLandscape()
                    ? "keyboard_landscape" : "always";
            case "text_input_action_on_send":
                return mPreferences != null ? mPreferences.getTextInputActionOnSend() : "hide_keyboard";
            case "soft-keyboard-toggle-behaviour":
                return mPreferences != null ? mPreferences.getSoftKeyboardToggleBehaviour() : "show/hide";
            default:
                return defValue;
        }
    }

    @Override
    public void putString(String key, String value) {
        if (key == null || mPreferences == null) return;
        switch (key) {
            case TermuxPropertyConstants.KEY_EXTRA_KEYS_SPECIAL_BUTTON_MODE:
                mPreferences.setExtraKeysSpecialButtonMode(value);
                TermuxActivity.updateTermuxActivityStyling(mContext, true);
                break;
            case "extra-keys-haptic":
                Integer mappedHaptic = TermuxPropertyConstants.MAP_EXTRA_KEYS_HAPTIC.get(value);
                mPreferences.setExtraKeysHaptic(mappedHaptic != null ? mappedHaptic : TermuxPropertyConstants.DEFAULT_IVALUE_EXTRA_KEYS_HAPTIC);
                TermuxActivity.updateTermuxActivityStyling(mContext, true);
                break;
            case "extra_keys_visibility":
                if ("never".equals(value)) {
                    mPreferences.setShowTerminalToolbar(false);
                } else if ("keyboard".equals(value)) {
                    mPreferences.setShowTerminalToolbar(true);
                    mPreferences.setHideExtraKeysWithKeyboard(true);
                    mPreferences.setExtraKeysKeyboardOnlyInLandscape(false);
                } else if ("keyboard_landscape".equals(value)) {
                    mPreferences.setShowTerminalToolbar(true);
                    mPreferences.setHideExtraKeysWithKeyboard(false);
                    mPreferences.setExtraKeysKeyboardOnlyInLandscape(true);
                } else {
                    mPreferences.setShowTerminalToolbar(true);
                    mPreferences.setHideExtraKeysWithKeyboard(false);
                    mPreferences.setExtraKeysKeyboardOnlyInLandscape(false);
                }
                TermuxActivity.updateTermuxActivityStyling(mContext, true);
                break;
            case "text_input_action_on_send":
                if (mPreferences != null) mPreferences.setTextInputActionOnSend(String.valueOf(value));
                break;
            case "soft-keyboard-toggle-behaviour":
                if (mPreferences != null) mPreferences.setSoftKeyboardToggleBehaviour(value);
                break;
            default:
                break;
        }
    }

}
