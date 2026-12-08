package com.termux.app.terminal.io;

import android.util.LruCache;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.app.TermuxActivity;

import com.termux.app.terminal.session.TermuxTerminalViewClient;
import com.termux.shared.logger.Logger;
import com.termux.shared.termux.extrakeys.ExtraKeysConstants;
import com.termux.shared.termux.extrakeys.ExtraKeysInfo;
import com.termux.shared.termux.settings.properties.TermuxPropertyConstants;
import com.termux.shared.termux.terminal.io.TerminalExtraKeys;
import com.termux.view.TerminalView;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import com.termux.app.terminal.session.TermuxTerminalSessionActivityClient;

public class TermuxTerminalExtraKeys extends TerminalExtraKeys {

    private ExtraKeysInfo mExtraKeysInfo;

    final TermuxActivity mActivity;
    final TermuxTerminalViewClient mTermuxTerminalViewClient;
    final TermuxTerminalSessionActivityClient mTermuxTerminalSessionActivityClient;

    private static final String LOG_TAG = "TermuxTerminalExtraKeys";

    /** Session-name prefix → extra-keys JSON string, from the "extra-keys-session" property. */
    private Map<String, String> mSessionLayouts = new HashMap<>();
    /** The session profile currently logically active (null = default layout). */
    @Nullable private String mCurrentSessionContext;
    /** Last known active session name (used to re-assert the profile after a process context ends). */
    @Nullable private String mLastSessionName;

    /** Raw JSON of the layout currently applied to the view (null until first apply). */
    @Nullable private String mCurrentJson;
    /** Style string of the layout currently applied to the view. */
    @Nullable private String mCurrentStyle;
    /** Memoizes parsed session layouts keyed by "json|style" to avoid re-parsing on tab switches. */
    private final LruCache<String, ExtraKeysInfo> mLayoutCache = new LruCache<>(8);

    public TermuxTerminalExtraKeys(TermuxActivity activity, @NonNull TerminalView terminalView,
                                    TermuxTerminalViewClient termuxTerminalViewClient,
                                    TermuxTerminalSessionActivityClient termuxTerminalSessionActivityClient) {
        super(terminalView);

        mActivity = activity;
        mTermuxTerminalViewClient = termuxTerminalViewClient;
        mTermuxTerminalSessionActivityClient = termuxTerminalSessionActivityClient;

        setExtraKeys();
        parseSessionMap();
    }

    /**
     * Re-read the {@code extra-keys-session} property into {@link #mSessionLayouts} without
     * touching the currently displayed layout or {@link #mCurrentSessionContext}.
     *
     * Recovery path for profiles saved while this activity was stopped and the
     * ACTION_RELOAD_STYLE broadcast was not delivered. Re-parsing right before session-name
     * resolution guarantees the freshest profile set on the next tab switch.
     */
    public void reloadSessionMap() {
        parseSessionMap();
    }

    /**
     * Re-read the {@code extra-keys} and {@code extra-keys-style} properties from disk and rebuild
     * the {@link ExtraKeysInfo}. Call this after those properties change at runtime so the panel
     * updates without restarting the app.
     *
     * <p>Unlike the original implementation, the active session profile is re-asserted AFTER the
     * reload instead of being dropped — otherwise a styling reload (theme change, returning from
     * settings, {@code reload_style} broadcast) would silently reset the panel to the default
     * layout until the next manual tab switch.</p>
     *
     * @return {@code true} if a session-specific layout was (re)applied to the view by this call,
     *         {@code false} if the default layout should be reloaded by the caller.
     */
    public boolean reloadExtraKeys() {
        setExtraKeys();
        parseSessionMap();
        String target = (mCurrentSessionContext != null
            && mSessionLayouts.containsKey(mCurrentSessionContext))
            ? mCurrentSessionContext : resolveSessionForPrefix(mLastSessionName);
        if (target != null) {
            applySessionLayout(target, mLastSessionName);
            return true;
        } else {
            mCurrentSessionContext = null;
            return false;
        }
    }

    /**
     * Route extra-key input to the live active pager page rather than the cached
     * {@code mTerminalView}. The cached pointer can stay {@code null} in a window where
     * {@code onPageSelected} is not re-fired (e.g. the first session added to an empty pager:
     * {@code setCurrentItem(0, false)} is a no-op) — without this fallback every extra-keys press
     * hits the {@code null} guard and is silently dropped ("buttons don't send").
     */
    @Override
    @Nullable
    protected TerminalView getTerminalViewForInput() {
        TerminalView active = mActivity.getActiveTerminalView();
        return active != null ? active : super.getTerminalViewForInput();
    }

    private void setExtraKeys() {
        mExtraKeysInfo = null;
        String extrakeys = (String) mActivity.getProperties().getInternalPropertyValue(TermuxPropertyConstants.KEY_EXTRA_KEYS, true);
        String extraKeysStyle = (String) mActivity.getProperties().getInternalPropertyValue(TermuxPropertyConstants.KEY_EXTRA_KEYS_STYLE, true);

        try {
            ExtraKeysConstants.ExtraKeyDisplayMap extraKeyDisplayMap = ExtraKeysInfo.getCharDisplayMapForStyle(extraKeysStyle);
            if (ExtraKeysConstants.EXTRA_KEY_DISPLAY_MAPS.DEFAULT_CHAR_DISPLAY.equals(extraKeyDisplayMap) && !TermuxPropertyConstants.DEFAULT_IVALUE_EXTRA_KEYS_STYLE.equals(extraKeysStyle)) {
                Logger.logError(LOG_TAG, "The style \"" + extraKeysStyle + "\" for the key \"" + TermuxPropertyConstants.KEY_EXTRA_KEYS + "\" is invalid. Using default style instead.");
                extraKeysStyle = TermuxPropertyConstants.DEFAULT_IVALUE_EXTRA_KEYS_STYLE;
            }

            mExtraKeysInfo = new ExtraKeysInfo(extrakeys, extraKeysStyle, ExtraKeysConstants.CONTROL_CHARS_ALIASES);
        } catch (JSONException e) {
            Logger.showToast(mActivity, mActivity.getString(com.termux.R.string.msg_extra_keys_load_failed, TermuxPropertyConstants.KEY_EXTRA_KEYS, e.toString()), true);
            Logger.logStackTraceWithMessage(LOG_TAG, "Could not load and set the \"" + TermuxPropertyConstants.KEY_EXTRA_KEYS + "\" property from the properties file: ", e);

            try {
                mExtraKeysInfo = new ExtraKeysInfo(TermuxPropertyConstants.DEFAULT_IVALUE_EXTRA_KEYS, TermuxPropertyConstants.DEFAULT_IVALUE_EXTRA_KEYS_STYLE, ExtraKeysConstants.CONTROL_CHARS_ALIASES);
                extrakeys = TermuxPropertyConstants.DEFAULT_IVALUE_EXTRA_KEYS;
                extraKeysStyle = TermuxPropertyConstants.DEFAULT_IVALUE_EXTRA_KEYS_STYLE;
            } catch (JSONException e2) {
                Logger.showToast(mActivity, mActivity.getString(com.termux.R.string.msg_extra_keys_create_failed), true);
                Logger.logStackTraceWithMessage(LOG_TAG, "Could create default extra keys: ", e);
                mExtraKeysInfo = null;
            }
        }

        // Track the raw JSON + style of the layout we just built so applySessionLayout can skip
        // re-parsing when the same layout is re-applied (C3).
        mCurrentJson = (mExtraKeysInfo != null) ? extrakeys : null;
        mCurrentStyle = extraKeysStyle;
    }

    public ExtraKeysInfo getExtraKeysInfo() {
        return mExtraKeysInfo;
    }

    @Override
    public void onTerminalExtraKeyButtonClick(View view, String key, boolean ctrlDown, boolean altDown, boolean shiftDown, boolean fnDown) {
        // Every extra-key press, including panel actions that do not send a key, is a terminal
        // interaction and dismisses the transient tab strip.
        mActivity.onTerminalInteraction();
        if (!handlePanelAction(key)) {
            super.onTerminalExtraKeyButtonClick(view, key, ctrlDown, altDown, shiftDown, fnDown);
        }
    }

    /** Handle the bindings that do not type a key into the terminal. */
    private boolean handlePanelAction(String key) {
        final boolean handled;
        if ("KEYBOARD".equals(key)) {
            if (mTermuxTerminalViewClient != null) {
                mTermuxTerminalViewClient.onToggleSoftKeyboardRequest();
            }
            handled = true;
        } else if ("PASTE".equals(key)) {
            if (mTermuxTerminalSessionActivityClient != null) {
                mTermuxTerminalSessionActivityClient.onPasteTextFromClipboard(null);
            }
            handled = true;
        } else if ("SEND_INPUT".equals(key)) {
            mActivity.sendTextInputPanelWithoutEnter();
            handled = true;
        } else if ("TOGGLE_INPUT_PANEL".equals(key)) {
            mActivity.toggleTextInputPanel();
            handled = true;
        } else if ("SCROLL".equals(key)) {
            toggleAutoScrollIfAvailable();
            handled = true;
        } else if ("AUTOFILL_USERNAME".equals(key) || "AUTOFILL_PASSWORD".equals(key)) {
            requestAutoFill(key);
            handled = true;
        } else {
            handled = false;
        }
        return handled;
    }

    private void toggleAutoScrollIfAvailable() {
        final TerminalView terminalView = mTermuxTerminalViewClient.getActivity().getActiveTerminalView();
        if (terminalView != null && terminalView.mEmulator != null) {
            terminalView.mEmulator.toggleAutoScrollDisabled();
        }
    }

    /**
     * Trigger Android's AutoFill UI for the terminal the pressed button belongs to.
     *
     * <p>These bindings carry no key, so they must be intercepted here before {@code super}:
     * otherwise the action name would be typed into the terminal as literal text, exactly like
     * KEYBOARD/PASTE/SCROLL above.</p>
     *
     * <p>AutoFill is a system feature. When it is switched off in the device settings
     * {@code requestAutoFill*()} is a silent no-op, which on a button would look like a broken
     * binding — so say why nothing happened instead.</p>
     */
    private void requestAutoFill(@NonNull String key) {
        TerminalView terminalView = getTerminalViewForInput();
        if (terminalView == null) {
            return;
        }

        if (!terminalView.isAutoFillEnabled()) {
            Logger.showToast(mActivity,
                mActivity.getString(com.termux.R.string.msg_autofill_unavailable), true);
            return;
        }

        if ("AUTOFILL_USERNAME".equals(key)) {
            terminalView.requestAutoFillUsername();
        } else {
            terminalView.requestAutoFillPassword();
        }
    }

    /**
     * Parse the {@code extra-keys-session} property into a session-name-prefix → JSON layout map.
     *
     * Two formats are supported:
     * <ul>
     *   <li>New: {@code { "ProfileName": { "prefixes": ["dev:", "ssh"], "layout": "[[...]]" } }}</li>
     *   <li>Legacy: {@code { "prefix": "[[...]]" }}</li>
     * </ul>
     * Both flatten to the same prefix → layout map used by {@link #resolveSessionForPrefix}.
     */
    private void parseSessionMap() {
        mSessionLayouts.clear();
        try {
            final Object raw = mActivity.getProperties().getInternalPropertyValue(
                    TermuxPropertyConstants.KEY_EXTRA_KEYS_SESSION, true);
            if (raw == null) {
                return;
            }
            final String rawStr = raw.toString();
            if (rawStr.isEmpty()) {
                return;
            }

            final JSONObject json = new JSONObject(rawStr);
            final Iterator<String> keys = json.keys();
            while (keys.hasNext()) {
                final String key = keys.next();
                addSessionEntry(key, json.opt(key));
            }
        } catch (JSONException e) {
            Logger.logStackTraceWithMessage(LOG_TAG,
                    "Failed to parse extra-keys-session property: ", e);
            mSessionLayouts.clear();
        }
    }

    private void addSessionEntry(String key, Object value) {
        if (value instanceof JSONObject) {
            // New format: key = profile name, value = { "prefixes": [...], "layout": "..." }
            addProfileEntry((JSONObject) value);
        } else if (value instanceof String) {
            // Legacy format: key = prefix, value = layout
            final String layout = (String) value;
            if (!key.isEmpty() && !layout.isEmpty()) {
                mSessionLayouts.put(key.toLowerCase(), layout);
            }
        }
    }

    private void addProfileEntry(JSONObject profile) {
        final String layout = profile.optString("layout", null);
        final JSONArray prefixes = profile.optJSONArray("prefixes");
        if (layout == null || layout.isEmpty() || prefixes == null) {
            return;
        }
        for (int i = 0; i < prefixes.length(); i++) {
            final String prefix = prefixes.optString(i, "");
            if (!prefix.isEmpty()) {
                mSessionLayouts.put(prefix.toLowerCase(), layout);
            }
        }
    }

    /**
     * Called when the active session is switched or renamed. Resolves the name against the
     * configured prefixes and applies the matching profile, or reverts to the default layout.
     *
     * @param sessionName the (possibly null) name of the newly active session
     */
    public void onSessionNameChanged(@Nullable String sessionName) {
        mLastSessionName = sessionName;
        if (!isSessionSwitchingEnabled()) {
            return;
        }

        String sessionContext = resolveSessionForPrefix(sessionName);

        if (sessionContext == null) {
            // No prefix match — revert to the default layout if a session profile was shown.
            if (mCurrentSessionContext != null) {
                reloadDefaultLayout();
                mCurrentSessionContext = null;
            }
            return;
        }

        if (!sessionContext.equals(mCurrentSessionContext)) {
            applySessionLayout(sessionContext, sessionName);
        }
    }

    /**
     * Find the session profile whose key is a prefix of the given session name.
     * Longest matching prefix wins. Matching is case-insensitive.
     *
     * @return the profile key, or {@code null} if no prefix matches
     */
    @Nullable
    private String resolveSessionForPrefix(@Nullable String sessionName) {
        if (sessionName == null || sessionName.isEmpty() || mSessionLayouts.isEmpty()) {
            return null;
        }
        String lower = sessionName.toLowerCase();
        String bestMatch = null;
        for (String prefix : mSessionLayouts.keySet()) {
            if (lower.startsWith(prefix)) {
                if (bestMatch == null || prefix.length() > bestMatch.length()) {
                    bestMatch = prefix;
                }
            }
        }
        return bestMatch;
    }

    /**
     * Load and apply the ExtraKeys layout for the given session profile name.
     * Avoids a redundant reload via {@link ExtraKeysInfo#isSameLayout(ExtraKeysInfo, ExtraKeysInfo)}.
     */
    private void applySessionLayout(@NonNull String profileName, @Nullable String sessionName) {
        String sessionLayoutJson = mSessionLayouts.get(profileName);
        if (sessionLayoutJson == null) {
            return;
        }

        String extraKeysStyle = (String) mActivity.getProperties().getInternalPropertyValue(
                TermuxPropertyConstants.KEY_EXTRA_KEYS_STYLE, true);

        // Skip entirely if the exact same layout (raw JSON + style) is already applied — this
        // avoids re-parsing the JSON on every tab switch (C3).
        if (sessionLayoutJson.equals(mCurrentJson) && extraKeysStyle.equals(mCurrentStyle)
                && mExtraKeysInfo != null) {
            mCurrentSessionContext = profileName;
            return;
        }

        String cacheKey = sessionLayoutJson + "|" + extraKeysStyle;
        ExtraKeysInfo newInfo = mLayoutCache.get(cacheKey);
        if (newInfo == null) {
            try {
                newInfo = new ExtraKeysInfo(sessionLayoutJson, extraKeysStyle,
                        ExtraKeysConstants.CONTROL_CHARS_ALIASES);
            } catch (JSONException e) {
                Logger.logStackTraceWithMessage(LOG_TAG,
                        "Failed to create ExtraKeysInfo for session profile \"" + profileName + "\": ", e);
                mCurrentSessionContext = null;
                return;
            }
            mLayoutCache.put(cacheKey, newInfo);
        }

        mExtraKeysInfo = newInfo;
        mCurrentJson = sessionLayoutJson;
        mCurrentStyle = extraKeysStyle;
        mCurrentSessionContext = profileName;
        mActivity.setTerminalToolbarHeight();
        if (mActivity.getExtraKeysView() != null) {
            mActivity.getExtraKeysView().reload(newInfo,
                    mActivity.getTerminalToolbarDefaultHeight());
        }
    }

    /** Reload the default "extra-keys" layout into the view (no state guard). */
    private void reloadDefaultLayout() {
        ExtraKeysInfo previousInfo = mExtraKeysInfo;
        setExtraKeys(); // Re-reads the "extra-keys" property from disk
        if (mExtraKeysInfo == null || !ExtraKeysInfo.isSameLayout(previousInfo, mExtraKeysInfo)) {
            mActivity.setTerminalToolbarHeight();
            if (mActivity.getExtraKeysView() != null && mExtraKeysInfo != null) {
                mActivity.getExtraKeysView().reload(mExtraKeysInfo,
                        mActivity.getTerminalToolbarDefaultHeight());
            }
        }
    }

    /** @return {@code true} if session-based switching is configured and non-empty. */
    public boolean isSessionSwitchingEnabled() {
        return !mSessionLayouts.isEmpty();
    }
}
