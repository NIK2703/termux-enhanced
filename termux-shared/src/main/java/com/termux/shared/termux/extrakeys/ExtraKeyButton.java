package com.termux.shared.termux.extrakeys;

import android.text.TextUtils;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

public class ExtraKeyButton {

    /** The key name for the name of the extra key if using a dict to define the extra key. {key: name, ...} */
    public static final String KEY_KEY_NAME = "key";

    /** The key name for the macro value of the extra key if using a dict to define the extra key. {macro: value, ...} */
    public static final String KEY_MACRO = "macro";

    /** The key name for the alternate display name of the extra key if using a dict to define the extra key. {display: name, ...} */
    public static final String KEY_DISPLAY_NAME = "display";

    /** The key name for the nested dict to define popup extra key info if using a dict to define the extra key. {popup: {key: name, ...}, ...} */
    public static final String KEY_POPUP = "popup";

    /** The key name for the nested dict to define swipe up extra key info. */
    public static final String KEY_SWIPE_UP = "swipeUp";

    /** The key name for the nested dict to define swipe down extra key info. */
    public static final String KEY_SWIPE_DOWN = "swipeDown";

    /** The key name for the nested dict to define swipe left extra key info. */
    public static final String KEY_SWIPE_LEFT = "swipeLeft";

    /** The key name for the nested dict to define swipe right extra key info. */
    public static final String KEY_SWIPE_RIGHT = "swipeRight";

    /**
     * The key that will be sent to the terminal, either a control character, like defined in
     * {@link ExtraKeysConstants#PRIMARY_KEY_CODES_FOR_STRINGS} (LEFT, RIGHT, PGUP...) or some text.
     */
    private final String key;

    /**
     * If the key is a macro, i.e. a sequence of keys separated by space.
     */
    private final boolean macro;

    private final String display;

    /**
     * The {@link ExtraKeyButton} containing the information of the popup button (triggered by
     * swipe up).
     */
    @Nullable
    private final ExtraKeyButton popup;

    @Nullable
    private final ExtraKeyButton swipeUp;

    @Nullable
    private final ExtraKeyButton swipeDown;

    @Nullable
    private final ExtraKeyButton swipeLeft;

    @Nullable
    private final ExtraKeyButton swipeRight;

    private List<String> mParsedTokens;
    private boolean mHasDelay;

    /**
     * @param config button configuration.
     * @param extraKeyDisplayMap display text mapping when {@link #KEY_DISPLAY_NAME} is absent.
     * @param extraKeyAliasMap aliases for the actual key names.
     */
    public ExtraKeyButton(@NonNull JSONObject config,
                          @NonNull ExtraKeysConstants.ExtraKeyDisplayMap extraKeyDisplayMap,
                          @NonNull ExtraKeysConstants.ExtraKeyDisplayMap extraKeyAliasMap) throws JSONException {
        this(config, null, null, null, null, extraKeyDisplayMap, extraKeyAliasMap);
    }

    /**
     * @param config button configuration.
     * @param popup optional popup button (legacy alias of swipe up).
     * @param extraKeyDisplayMap display text mapping when {@link #KEY_DISPLAY_NAME} is absent.
     * @param extraKeyAliasMap aliases for the actual key names.
     */
    public ExtraKeyButton(@NonNull JSONObject config, @Nullable ExtraKeyButton popup,
                          @NonNull ExtraKeysConstants.ExtraKeyDisplayMap extraKeyDisplayMap,
                          @NonNull ExtraKeysConstants.ExtraKeyDisplayMap extraKeyAliasMap) throws JSONException {
        this(config, popup, null, null, null, extraKeyDisplayMap, extraKeyAliasMap);
    }

    /**
     * @param config button configuration.
     * @param swipeUp optional swipe up button.
     * @param swipeDown optional swipe down button.
     * @param swipeLeft optional swipe left button.
     * @param swipeRight optional swipe right button.
     * @param extraKeyDisplayMap display text mapping when {@link #KEY_DISPLAY_NAME} is absent.
     * @param extraKeyAliasMap aliases for the actual key names.
     */
    public ExtraKeyButton(@NonNull JSONObject config,
                          @Nullable ExtraKeyButton swipeUp,
                          @Nullable ExtraKeyButton swipeDown,
                          @Nullable ExtraKeyButton swipeLeft,
                          @Nullable ExtraKeyButton swipeRight,
                          @NonNull ExtraKeysConstants.ExtraKeyDisplayMap extraKeyDisplayMap,
                          @NonNull ExtraKeysConstants.ExtraKeyDisplayMap extraKeyAliasMap) throws JSONException {
        String keyFromConfig = getStringFromJson(config, KEY_KEY_NAME);
        String macroFromConfig = getStringFromJson(config, KEY_MACRO);
        List<String> keys = resolveKeys(keyFromConfig, macroFromConfig,
            swipeUp, swipeDown, swipeLeft, swipeRight);
        this.macro = keyFromConfig == null && macroFromConfig != null;

        for (int i = 0; i < keys.size(); i++) {
            keys.set(i, replaceAlias(extraKeyAliasMap, keys.get(i)));
        }

        this.key = TextUtils.join(" ", keys);
        // Normalize the already-parsed tokens instead of re-splitting the joined key: a macro token
        // may legitimately contain spaces (a quoted literal), and splitting again would undo it.
        mParsedTokens = new ArrayList<>(keys.size());
        for (String token : keys) {
            mParsedTokens.add(BindingTokenizer.normalizeToken(token));
        }
        mHasDelay = BindingTokenizer.containsDelay(mParsedTokens);

        String displayFromConfig = getStringFromJson(config, KEY_DISPLAY_NAME);
        if (displayFromConfig != null) {
            this.display = displayFromConfig;
        } else {
            StringBuilder displayBuilder = new StringBuilder();
            for (int di = 0; di < keys.size(); di++) {
                if (di > 0) {
                    displayBuilder.append(' ');
                }
                displayBuilder.append(extraKeyDisplayMap.get(keys.get(di), keys.get(di)));
            }
            this.display = displayBuilder.toString();
        }

        this.popup = swipeUp;
        this.swipeUp = swipeUp;
        this.swipeDown = swipeDown;
        this.swipeLeft = swipeLeft;
        this.swipeRight = swipeRight;
    }

    private List<String> resolveKeys(String keyFromConfig, String macroFromConfig,
            ExtraKeyButton swipeUp, ExtraKeyButton swipeDown,
            ExtraKeyButton swipeLeft, ExtraKeyButton swipeRight) throws JSONException {
        if (keyFromConfig != null && macroFromConfig != null) {
            throw new JSONException("Both key and macro can't be set for the same key. key: \""
                + keyFromConfig + "\", macro: \"" + macroFromConfig + "\"");
        }
        if (keyFromConfig != null) {
            return singleKey(keyFromConfig);
        }
        if (macroFromConfig != null) {
            return macroKeys(macroFromConfig);
        }
        if (hasSwipe(swipeUp, swipeDown, swipeLeft, swipeRight)) {
            return singleKey("");
        }
        throw new JSONException("All keys have to specify either key or macro");
    }

    private static boolean hasSwipe(ExtraKeyButton swipeUp, ExtraKeyButton swipeDown,
            ExtraKeyButton swipeLeft, ExtraKeyButton swipeRight) {
        return swipeUp != null || swipeDown != null || swipeLeft != null || swipeRight != null;
    }

    private static List<String> singleKey(String key) {
        final List<String> keys = new ArrayList<>();
        keys.add(key);
        return keys;
    }

    private static List<String> macroKeys(String macro) {
        // Quote-aware: a literal token containing whitespace (e.g. "ls -la" ENTER) stays one token.
        final List<String> keys = BindingTokenizer.tokenizeMacro(macro);
        if (keys.isEmpty()) {
            keys.add("");
        }
        return keys;
    }

    public String getStringFromJson(@NonNull JSONObject config, @NonNull String key) {
        Object value = config.opt(key);
        return value instanceof String ? (String) value : null;
    }

    /** Get {@link #key}. */
    public String getKey() {
        return key;
    }

    /** Check whether a {@link #macro} is defined or not. */
    public boolean isMacro() {
        return macro;
    }

    /** Get {@link #display}. */
    public String getDisplay() {
        return display;
    }

    /** Get {@link #popup}. */
    @Deprecated
    @Nullable
    public ExtraKeyButton getPopup() {
        return getSwipeUp();
    }

    /** Get {@link #swipeUp}. */
    @Nullable
    public ExtraKeyButton getSwipeUp() {
        return swipeUp;
    }

    /** Get {@link #swipeDown}. */
    @Nullable
    public ExtraKeyButton getSwipeDown() {
        return swipeDown;
    }

    /** Get {@link #swipeLeft}. */
    @Nullable
    public ExtraKeyButton getSwipeLeft() {
        return swipeLeft;
    }

    /** Get {@link #swipeRight}. */
    @Nullable
    public ExtraKeyButton getSwipeRight() {
        return swipeRight;
    }

    public List<String> getParsedTokens() {
        return mParsedTokens;
    }

    public boolean hasDelay() {
        return mHasDelay;
    }

    /**
     * Replace the alias with its actual key name if found in extraKeyAliasMap.
     */
    public static String replaceAlias(@NonNull ExtraKeysConstants.ExtraKeyDisplayMap extraKeyAliasMap, String key) {
        return extraKeyAliasMap.get(key, key);
    }

}
