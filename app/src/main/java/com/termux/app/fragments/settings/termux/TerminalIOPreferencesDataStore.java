package com.termux.app.fragments.settings.termux;

import android.content.Context;

import androidx.preference.PreferenceDataStore;

import com.termux.app.TermuxActivity;
import com.termux.app.TermuxAppConstants;
import com.termux.app.terminal.ui.TermuxActivityBroadcastManager;
import com.termux.shared.termux.settings.preferences.TermuxAppSharedPreferences;
import com.termux.shared.termux.settings.preferences.TermuxPreferenceConstants;
import com.termux.shared.termux.settings.properties.TermuxPropertyConstants;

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
        if (mPreferences == null) {
            return;
        }
        if (key == null) {
            return;
        }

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
                if (mPreferences != null) {
                    mPreferences.setTextInputOverTerminalEnabled(value);
                }
                break;
            case "input-panel-quick-actions":
                if (mPreferences != null) {
                    mPreferences.setInputPanelQuickActionsEnabled(value);
                }
                break;
            case "text_input_append_enter":
                if (mPreferences != null) {
                    mPreferences.setTextInputAppendEnter(value);
                }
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
        if (key == null) {
            return;
        }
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
        if (mPreferences == null) {
            return false;
        }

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
        if (key == null) {
            return defValue;
        }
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
        if (key == null || mPreferences == null) {
            return defValue;
        }
        switch (key) {
            case TermuxPropertyConstants.KEY_EXTRA_KEYS_SPECIAL_BUTTON_MODE:
                return mPreferences.getExtraKeysSpecialButtonMode();
            case "extra-keys-haptic":
                int hapticVal = mPreferences.getExtraKeysHaptic();
                String hapticStr = TermuxPropertyConstants.MAP_EXTRA_KEYS_HAPTIC.inverse().get(hapticVal);
                return hapticStr != null ? hapticStr : TermuxPropertyConstants.DEFAULT_VALUE_EXTRA_KEYS_HAPTIC;
            case "extra_keys_visibility":
                if (mPreferences == null) {
                    return "keyboard";
                }
                if (!mPreferences.shouldShowTerminalToolbar()) {
                    return "never";
                }
                if (mPreferences.shouldHideExtraKeysWithKeyboard()) {
                    return "keyboard";
                }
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
        if (key == null || mPreferences == null) {
            return;
        }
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
                if (mPreferences != null) {
                    mPreferences.setTextInputActionOnSend(String.valueOf(value));
                }
                break;
            case "soft-keyboard-toggle-behaviour":
                if (mPreferences != null) {
                    mPreferences.setSoftKeyboardToggleBehaviour(value);
                }
                break;
            default:
                break;
        }
    }

}
