package com.termux.app.fragments.settings.termux;

import android.content.Context;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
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
        if (mPreferences == null || key == null) {
            return;
        }
        if (putKeyboardBoolean(key, value)) {
            return;
        }
        if (putInputBehaviourBoolean(key, value)) {
            return;
        }
        putAppPrefBoolean(key, value);
    }

    private boolean putKeyboardBoolean(String key, boolean value) {
        switch (key) {
            case "soft_keyboard_enabled":
                mPreferences.setSoftKeyboardEnabled(value);
                return true;
            case "soft_keyboard_enabled_only_if_no_hardware":
                mPreferences.setSoftKeyboardEnabledOnlyIfNoHardware(value);
                return true;
            case "keyboard_state_follow_tab_switch":
                mPreferences.setKeyboardStateFollowTabSwitch(value);
                return true;
            case "double_tap_terminal_opens_keyboard":
                mPreferences.setDoubleTapTerminalOpenKeyboard(value);
                return true;
            case "hide-soft-keyboard-on-startup":
                mPreferences.setSoftKeyboardHiddenOnStartup(value);
                return true;
            case "text-input-over-terminal":
                mPreferences.setTextInputOverTerminalEnabled(value);
                return true;
            case "input-panel-quick-actions":
                mPreferences.setInputPanelQuickActionsEnabled(value);
                return true;
            case "text_input_append_enter":
                mPreferences.setTextInputAppendEnter(value);
                return true;
            default:
                return false;
        }
    }

    private boolean putInputBehaviourBoolean(String key, boolean value) {
        switch (key) {
            case "back-key":
                mPreferences.setBackKeyBehaviour(value
                    ? TermuxPropertyConstants.IVALUE_BACK_KEY_BEHAVIOUR_ESCAPE
                    : TermuxPropertyConstants.IVALUE_BACK_KEY_BEHAVIOUR_BACK);
                return true;
            case "volume-keys":
                mPreferences.setVolumeKeysBehaviour(value
                    ? TermuxPropertyConstants.IVALUE_VOLUME_KEY_BEHAVIOUR_VIRTUAL
                    : TermuxPropertyConstants.IVALUE_VOLUME_KEY_BEHAVIOUR_VOLUME);
                return true;
            case "ctrl-space-workaround":
                mPreferences.setCtrlSpaceWorkaround(value);
                return true;
            case "enforce-char-based-input":
                mPreferences.setEnforceCharBasedInput(value);
                return true;
            case "disable-hardware-keyboard-shortcuts":
                mPreferences.setHardwareKeyboardShortcutsDisabled(value);
                return true;
            case "terminal-onclick-url-open":
                mPreferences.setOpenTerminalTranscriptURLOnClick(value);
                return true;
            default:
                return false;
        }
    }

    private void putAppPrefBoolean(String key, boolean value) {
        switch (key) {
            case TermuxAppConstants.Preferences.TEXT_INPUT_TOGGLE_BUTTON_ENABLED:
                getTermuxPrefs().edit().putBoolean(key, value).apply();
                break;
            case TermuxAppConstants.Preferences.PER_DIRECTORY_MESSAGE_HISTORY:
                getTermuxPrefs().edit().putBoolean(key, value).apply();
                break;
            case TermuxAppConstants.Preferences.MESSAGE_HISTORY_ABSORB_PREFIXES:
                getTermuxPrefs().edit().putBoolean(key, value).apply();
                break;
            case TermuxAppConstants.Preferences.AUTOCOMPLETE_SENTENCES_ENABLED:
                getTermuxPrefs().edit().putBoolean(key, value).apply();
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
        Boolean value = getKeyboardBoolean(key);
        if (value == null) {
            value = getInputBehaviourBoolean(key);
        }
        if (value == null) {
            value = getAppPrefBoolean(key);
        }
        return value != null ? value : false;
    }

    @Nullable
    private Boolean getKeyboardBoolean(String key) {
        switch (key) {
            case "soft_keyboard_enabled":
                return mPreferences.isSoftKeyboardEnabled();
            case "soft_keyboard_enabled_only_if_no_hardware":
                return mPreferences.isSoftKeyboardEnabledOnlyIfNoHardware();
            case "keyboard_state_follow_tab_switch":
                return mPreferences.isKeyboardStateFollowTabSwitch();
            case "double_tap_terminal_opens_keyboard":
                return mPreferences.shouldDoubleTapTerminalOpenKeyboard();
            case "hide-soft-keyboard-on-startup":
                return mPreferences.shouldSoftKeyboardBeHiddenOnStartup();
            case "text-input-over-terminal":
                return mPreferences.isTextInputOverTerminalEnabled();
            case "input-panel-quick-actions":
                return mPreferences.areInputPanelQuickActionsEnabled();
            case "text_input_append_enter":
                return mPreferences.shouldTextInputAppendEnter();
            default:
                return null;
        }
    }

    @Nullable
    private Boolean getInputBehaviourBoolean(String key) {
        switch (key) {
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
            default:
                return null;
        }
    }

    @Nullable
    private Boolean getAppPrefBoolean(String key) {
        switch (key) {
            case TermuxAppConstants.Preferences.TEXT_INPUT_TOGGLE_BUTTON_ENABLED:
                return getTermuxPrefs().getBoolean(key, true);
            case TermuxAppConstants.Preferences.PER_DIRECTORY_MESSAGE_HISTORY:
                return getTermuxPrefs().getBoolean(key, false);
            case TermuxAppConstants.Preferences.MESSAGE_HISTORY_ABSORB_PREFIXES:
                return getTermuxPrefs().getBoolean(key, false);
            case TermuxAppConstants.Preferences.AUTOCOMPLETE_SENTENCES_ENABLED:
                return getTermuxPrefs().getBoolean(key, true);
            default:
                return null;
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
        String value = getExtraKeysString(key);
        if (value == null) {
            value = getTextInputString(key);
        }
        return value != null ? value : defValue;
    }

    @Nullable
    private String getExtraKeysString(String key) {
        switch (key) {
            case TermuxPropertyConstants.KEY_EXTRA_KEYS_SPECIAL_BUTTON_MODE:
                return mPreferences.getExtraKeysSpecialButtonMode();
            case "extra-keys-haptic":
                return resolveHapticString();
            case "extra_keys_visibility":
                return resolveExtraKeysVisibility();
            default:
                return null;
        }
    }

    @NonNull
    private String resolveHapticString() {
        int hapticVal = mPreferences.getExtraKeysHaptic();
        String hapticStr = TermuxPropertyConstants.MAP_EXTRA_KEYS_HAPTIC.inverse().get(hapticVal);
        return hapticStr != null
            ? hapticStr : TermuxPropertyConstants.DEFAULT_VALUE_EXTRA_KEYS_HAPTIC;
    }

    @NonNull
    private String resolveExtraKeysVisibility() {
        if (!mPreferences.shouldShowTerminalToolbar()) {
            return "never";
        }
        if (mPreferences.shouldHideExtraKeysWithKeyboard()) {
            return "keyboard";
        }
        return mPreferences.isExtraKeysKeyboardOnlyInLandscape()
            ? "keyboard_landscape" : "always";
    }

    @Nullable
    private String getTextInputString(String key) {
        switch (key) {
            case "text_input_action_on_send":
                return mPreferences.getTextInputActionOnSend();
            case "soft-keyboard-toggle-behaviour":
                return mPreferences.getSoftKeyboardToggleBehaviour();
            default:
                return null;
        }
    }

    @Override
    public void putString(String key, String value) {
        if (key == null || mPreferences == null) {
            return;
        }
        if (putExtraKeysString(key, value)) {
            return;
        }
        putTextInputString(key, value);
    }

    private boolean putExtraKeysString(String key, String value) {
        switch (key) {
            case TermuxPropertyConstants.KEY_EXTRA_KEYS_SPECIAL_BUTTON_MODE:
                mPreferences.setExtraKeysSpecialButtonMode(value);
                TermuxActivity.updateTermuxActivityStyling(mContext, true);
                return true;
            case "extra-keys-haptic":
                Integer mappedHaptic = TermuxPropertyConstants.MAP_EXTRA_KEYS_HAPTIC.get(value);
                mPreferences.setExtraKeysHaptic(mappedHaptic != null
                    ? mappedHaptic : TermuxPropertyConstants.DEFAULT_IVALUE_EXTRA_KEYS_HAPTIC);
                TermuxActivity.updateTermuxActivityStyling(mContext, true);
                return true;
            case "extra_keys_visibility":
                applyExtraKeysVisibility(value);
                TermuxActivity.updateTermuxActivityStyling(mContext, true);
                return true;
            default:
                return false;
        }
    }

    private void applyExtraKeysVisibility(String value) {
        if ("never".equals(value)) {
            setToolbarVisibility(false, false, false);
            return;
        }
        if ("keyboard_landscape".equals(value)) {
            setToolbarVisibility(true, false, true);
            return;
        }
        setToolbarVisibility(true, "keyboard".equals(value), false);
    }

    private void setToolbarVisibility(boolean show, boolean hideWithKeyboard,
                                      boolean landscapeOnly) {
        mPreferences.setShowTerminalToolbar(show);
        mPreferences.setHideExtraKeysWithKeyboard(hideWithKeyboard);
        mPreferences.setExtraKeysKeyboardOnlyInLandscape(landscapeOnly);
    }

    private void putTextInputString(String key, String value) {
        switch (key) {
            case "text_input_action_on_send":
                mPreferences.setTextInputActionOnSend(String.valueOf(value));
                break;
            case "soft-keyboard-toggle-behaviour":
                mPreferences.setSoftKeyboardToggleBehaviour(value);
                break;
            default:
                break;
        }
    }

}
