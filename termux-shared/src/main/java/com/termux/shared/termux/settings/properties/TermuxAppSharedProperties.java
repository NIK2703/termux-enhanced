package com.termux.shared.termux.settings.properties;

import android.content.Context;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.common.collect.ImmutableBiMap;
import com.termux.shared.logger.Logger;
import com.termux.shared.data.DataUtils;
import com.termux.shared.settings.properties.SharedProperties;
import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.termux.extrakeys.KeyCombination;
import com.termux.shared.termux.settings.preferences.TermuxAppSharedPreferences;
import com.termux.shared.termux.settings.preferences.TermuxPreferenceConstants;

import java.io.File;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.Properties;
import java.util.Set;

/**
 * A facade over {@link TermuxAppSharedPreferences} that exposes the settings that used to be
 * read from the {@code ~/.termux/termux.properties} file. The file based configuration has been
 * removed; all the values are now stored in the app {@link android.content.SharedPreferences}.
 *
 * The package-private {@code getInternalPropertyValue} / {@code getPropertyValue} helpers are kept
 * for backwards compatibility with the few callers that read raw keys, but they now resolve the
 * values from {@link TermuxAppSharedPreferences} instead of an on-disk properties file.
 */
public class TermuxAppSharedProperties {

    private static final String LOG_TAG = "TermuxAppSharedProperties";

    private static TermuxAppSharedProperties properties;

    private final TermuxAppSharedPreferences mPreferences;
    /** Property key to its value reader, built once per properties instance. */
    private final Map<String, Supplier<Object>> mPropertyReaders;

    private TermuxAppSharedProperties(@NonNull Context context) {
        mPreferences = TermuxAppSharedPreferences.build(context, true);
        mPropertyReaders = createPropertyReaders();
    }

    /**
     * Initialize the {@link #properties} and load properties.
     *
     * @param context The {@link Context} for operations.
     * @return Returns the {@link TermuxAppSharedProperties}.
     */
    public static TermuxAppSharedProperties init(@NonNull Context context) {
        if (properties == null)
        {
            properties = new TermuxAppSharedProperties(context);
        }

        return properties;
    }

    /**
     * Get the {@link #properties}.
     *
     * @return Returns the {@link TermuxAppSharedProperties}.
     */
    public static TermuxAppSharedProperties getProperties() {
        return properties;
    }

    /**
     * The process-wide {@link TermuxAppSharedPreferences} this facade reads its values from, or
     * {@code null} when {@link #init(Context)} has not run in this process yet.
     *
     * <p>Used by the settings that are not exposed through this facade (the per-theme colour
     * scheme and the {@code monet-*} tunables) so that everything lives in the same
     * {@link android.content.SharedPreferences} file.
     */
    @Nullable
    public static TermuxAppSharedPreferences getPreferences() {
        TermuxAppSharedProperties instance = properties;
        return instance == null ? null : instance.mPreferences;
    }

    private TermuxAppSharedPreferences prefs() {
        return mPreferences;
    }

    /**
     * No-op kept for API compatibility with callers that used to trigger a reload from disk.
     * Values now come from {@link android.content.SharedPreferences} which are always up to date.
     */
    public void loadTermuxPropertiesFromDisk() {
    }

    /**
     * Keys whose legacy file value always wins over the stored SharedPreferences value.
     *
     * <p>These are the settings that older builds kept writing to
     * {@code ~/.termux/termux.properties} while everything else had already moved to the
     * SharedPreferences. Their preference entry is therefore a stale snapshot taken by an earlier
     * migration run (typically {@code Default}), whereas the file still holds what the user
     * actually picked last. Importing them unconditionally is what restores a Monet selection
     * that the buggy migration used to throw away.
     */
    private static final Set<String> FORCE_MIGRATED_KEYS = new HashSet<>(Arrays.asList(
            TermuxPropertyConstants.KEY_COLOR_SCHEME_LIGHT,
            TermuxPropertyConstants.KEY_COLOR_SCHEME_DARK,
            TermuxPropertyConstants.KEY_MONET_VARIANT,
            TermuxPropertyConstants.KEY_MONET_BACKGROUND,
            TermuxPropertyConstants.KEY_MONET_ACCENT_SOURCE,
            TermuxPropertyConstants.KEY_MONET_ACCENT_CONTRAST,
            TermuxPropertyConstants.KEY_MONET_CHROMA,
            TermuxPropertyConstants.KEY_MONET_TONE,
            TermuxPropertyConstants.KEY_MONET_COLOR0));

    /**
     * Import an existing {@code ~/.termux/termux.properties} file (or the secondary
     * {@code ~/.config/termux/termux.properties}) into the app
     * {@link android.content.SharedPreferences}.
     *
     * <p>This is a one time operation, guarded by the
     * {@link TermuxPreferenceConstants.TERMUX_APP#KEY_TERMUX_PROPERTIES_MIGRATED} flag: values are
     * only copied for keys that are not already present in the SharedPreferences, except for
     * {@link #FORCE_MIGRATED_KEYS} which always win.
     *
     * <p>The file is <b>never</b> renamed and <b>never</b> deleted. It used to be renamed to
     * {@code termux.properties.migrated}, which threw away the only copy of the settings that were
     * still being kept in that file - the per-theme colour scheme and the {@code monet-*} tunables
     * - so the selection was silently reset on every restart. A file left behind as
     * {@code termux.properties.migrated} by an older build is picked up here as a fallback, so
     * that damage is repaired rather than permanent.
     *
     * @param context The {@link Context} for operations.
     */
    public static void migrateLegacyTermuxProperties(@NonNull Context context) {
        TermuxAppSharedPreferences prefs = TermuxAppSharedPreferences.build(context, false);
        if (prefs == null) {
            return;
        }

        if (prefs.getBooleanByKey(TermuxPreferenceConstants.TERMUX_APP.KEY_TERMUX_PROPERTIES_MIGRATED,
                TermuxPreferenceConstants.TERMUX_APP.DEFAULT_VALUE_TERMUX_PROPERTIES_MIGRATED)) {
            return;
        }

        File file = getLegacyPropertiesFile();
        if (file == null) {
            // No legacy file at all - remember that so we never look again.
            setPropertiesMigrated(prefs);
            return;
        }

        Properties properties = SharedProperties.getPropertiesFromFile(context, file, null);
        if (properties == null || properties.isEmpty()) {
            // Nothing to migrate, just mark the (empty) file as processed.
            setPropertiesMigrated(prefs);
            return;
        }

        Logger.logInfo(LOG_TAG, "Migrating legacy termux.properties from " + file.getAbsolutePath());

        for (String key : TermuxPropertyConstants.TERMUX_APP_PROPERTIES_LIST) {
            migrateProperty(prefs, properties, key);
        }

        // The file itself is left exactly where it is: it is the user's, and older builds still
        // read from it. The flag below is what makes this a one time operation.
        setPropertiesMigrated(prefs);
    }

    private static void migrateProperty(TermuxAppSharedPreferences prefs, Properties properties,
                                        String key) {
        if (!properties.containsKey(key)) {
            return;
        }
        if (!FORCE_MIGRATED_KEYS.contains(key) && prefs.isKeyPresentByKey(key)) {
            return;
        }

        final String value = properties.getProperty(key);
        if (value == null) {
            return;
        }
        applyMigratedValue(prefs, key, value);
    }

    private static void applyMigratedValue(TermuxAppSharedPreferences prefs, String key,
                                           String value) {
        if (TermuxPropertyConstants.isBooleanKey(key)) {
            prefs.setGenericBoolean(key, SharedProperties.getBooleanValueForStringValue(key, value, false, false, LOG_TAG));
        } else if (TermuxPropertyConstants.KEY_BELL_BEHAVIOUR.equals(key)) {
            setMappedInt(prefs, key, value, TermuxPropertyConstants.MAP_BELL_BEHAVIOUR, TermuxPropertyConstants.DEFAULT_IVALUE_BELL_BEHAVIOUR);
        } else if (TermuxPropertyConstants.KEY_EXTRA_KEYS_HAPTIC.equals(key)) {
            setMappedInt(prefs, key, value, TermuxPropertyConstants.MAP_EXTRA_KEYS_HAPTIC, TermuxPropertyConstants.DEFAULT_IVALUE_EXTRA_KEYS_HAPTIC);
        } else if (TermuxPropertyConstants.KEY_TERMINAL_CURSOR_STYLE.equals(key)) {
            setMappedInt(prefs, key, value, TermuxPropertyConstants.MAP_TERMINAL_CURSOR_STYLE, TermuxPropertyConstants.DEFAULT_IVALUE_TERMINAL_CURSOR_STYLE);
        } else if (TermuxPropertyConstants.isIntKey(key)) {
            prefs.setGenericInt(key, DataUtils.getIntFromString(value, 0));
        } else if (TermuxPropertyConstants.isFloatKey(key)) {
            prefs.setGenericFloat(key, DataUtils.getFloatFromString(value, 0f));
        } else {
            prefs.setGenericString(key, value);
        }
    }

    private static void setMappedInt(@NonNull TermuxAppSharedPreferences prefs, @NonNull String key,
                                     @NonNull String value,
                                     @NonNull ImmutableBiMap<String, Integer> map,
                                     int defValue) {
        Integer mapped = map.get(value);
        prefs.setGenericInt(key, mapped != null ? mapped : defValue);
    }

    /** Remember that the legacy file has been imported, so it is not processed again. */
    private static void setPropertiesMigrated(@NonNull TermuxAppSharedPreferences prefs) {
        prefs.setGenericBoolean(TermuxPreferenceConstants.TERMUX_APP.KEY_TERMUX_PROPERTIES_MIGRATED, true);
    }

    /**
     * The legacy {@code termux.properties} file, or {@code null} when the user never had one.
     *
     * <p>Looks for {@code termux.properties.migrated} as a fallback so configuration that an older
     * build renamed away is imported instead of lost.
     */
    @Nullable
    private static File getLegacyPropertiesFile() {
        File file = SharedProperties.getPropertiesFileFromList(
                TermuxConstants.TERMUX_PROPERTIES_FILE_PATHS_LIST, LOG_TAG);
        if (file != null) {
            return file;
        }

        for (String path : TermuxConstants.TERMUX_PROPERTIES_FILE_PATHS_LIST) {
            File renamed = new File(path + ".migrated");
            if (renamed.isFile() && renamed.canRead()) {
                Logger.logInfo(LOG_TAG, "Recovering the settings from the renamed file " + renamed.getAbsolutePath());
                return renamed;
            }
        }

        return null;
    }

    /* boolean */

    public boolean shouldAllowExternalApps() {
        return prefs().shouldAllowExternalApps();
    }

    public boolean isFileShareReceiverDisabled() {
        return prefs().isFileShareReceiverDisabled();
    }

    public boolean isFileViewReceiverDisabled() {
        return prefs().isFileViewReceiverDisabled();
    }

    public boolean areHardwareKeyboardShortcutsDisabled() {
        return prefs().areHardwareKeyboardShortcutsDisabled();
    }

    public boolean areTerminalSessionChangeToastsDisabled() {
        return prefs().areTerminalSessionChangeToastsDisabled();
    }

    public boolean isEnforcingCharBasedInput() {
        return prefs().isEnforcingCharBasedInput();
    }

    public boolean shouldExtraKeysTextBeAllCaps() {
        return prefs().shouldExtraKeysTextBeAllCaps();
    }

    public boolean shouldSoftKeyboardBeHiddenOnStartup() {
        return prefs().shouldSoftKeyboardBeHiddenOnStartup();
    }

    public boolean shouldRunTermuxAmSocketServer() {
        return prefs().shouldRunTermuxAmSocketServer();
    }

    public boolean shouldOpenTerminalTranscriptURLOnClick() {
        return prefs().shouldOpenTerminalTranscriptURLOnClick();
    }

    public boolean isUsingCtrlSpaceWorkaround() {
        return prefs().isUsingCtrlSpaceWorkaround();
    }

    public boolean isUsingFullScreen() {
        return prefs().isUsingFullScreen();
    }

    /* int */

    public int getBellBehaviour() {
        return prefs().getBellBehaviour();
    }

    public int getExtraKeysHaptic() {
        return prefs().getExtraKeysHaptic();
    }

    public int getDeleteTMPDIRFilesOlderThanXDaysOnExit() {
        return prefs().getDeleteTMPDIRFilesOlderThanXDaysOnExit();
    }

    public int getTerminalCursorBlinkRate() {
        return prefs().getTerminalCursorBlinkRate();
    }

    public boolean getTerminalCursorBlinkEnabled() {
        return prefs().getTerminalCursorBlinkEnabled();
    }

    public int getTerminalCursorStyle() {
        return prefs().getTerminalCursorStyle();
    }

    public int getTerminalMarginLeft() {
        return prefs().getTerminalMarginLeft();
    }

    public int getTerminalMarginTop() {
        return prefs().getTerminalMarginTop();
    }

    public int getTerminalMarginRight() {
        return prefs().getTerminalMarginRight();
    }

    public int getTerminalMarginBottom() {
        return prefs().getTerminalMarginBottom();
    }

    public int getTerminalTranscriptRows() {
        return prefs().getTerminalTranscriptRows();
    }

    /**
     * Terminal background transparency in percent: 0 = opaque (the device wallpaper is not
     * shown behind the terminal at all), 50 = maximum transparency (background alpha 128).
     */
    public int getTerminalBackgroundTransparency() {
        return prefs().getTerminalBackgroundTransparency();
    }

    /**
     * Wallpaper blur radius behind the terminal, in pixels (0 = sharp). See
     * {@link TermuxAppSharedPreferences#getTerminalBackgroundBlurRadius()}.
     */
    public int getTerminalBackgroundBlurRadius() {
        return prefs().getTerminalBackgroundBlurRadius();
    }

    /* float */

    public float getTerminalToolbarHeightScaleFactor() {
        return prefs().getTerminalToolbarHeightScaleFactor();
    }

    /* int */

    public int getExtraKeysCornerRadius() {
        return prefs().getExtraKeysCornerRadius();
    }

    /* float */

    public float getExtraKeysButtonMargin() {
        return prefs().getExtraKeysButtonMargin();
    }

    /* int */

    public int getExtraKeysFontSize() {
        return prefs().getExtraKeysFontSize();
    }

    /* String */

    public boolean isBackKeyTheEscapeKey() {
        return prefs().isBackKeyTheEscapeKey();
    }

    public String getDefaultWorkingDirectory() {
        return prefs().getDefaultWorkingDirectory();
    }

    public String getNightMode() {
        return prefs().getNightMode();
    }

    /** Get the {@link TermuxPropertyConstants#KEY_NIGHT_MODE} value from SharedPreferences. */
    public static String getNightMode(Context context) {
        TermuxAppSharedPreferences prefs = TermuxAppSharedPreferences.build(context, false);
        if (prefs == null) {
            return TermuxPropertyConstants.DEFAULT_IVALUE_NIGHT_MODE;
        }
        return prefs.getNightMode();
    }

    public boolean shouldEnableDisableSoftKeyboardOnToggle() {
        return prefs().shouldEnableDisableSoftKeyboardOnToggle();
    }

    public boolean areVirtualVolumeKeysDisabled() {
        return prefs().areVirtualVolumeKeysDisabled();
    }

    /**
     * Resolve a raw key to its internal value from {@link TermuxAppSharedPreferences}.
     * This mirrors the old {@code TermuxSharedProperties#getInternalPropertyValue} behaviour but
     * reads the stored SharedPreferences value instead of an on-disk properties file.
     *
     * The mapped values for bell behaviour, cursor style, night mode, etc. are applied via the
     * {@code MAP_*} tables in {@link TermuxPropertyConstants} so that the stored SharedPreferences
     * String values are converted consistently with the legacy file based loader.
     */
    public Object getInternalPropertyValue(String key, boolean cached) {
        if (key == null) {
            return null;
        }

        final Supplier<Object> reader = mPropertyReaders.get(key);
        return reader != null ? reader.get() : getLegacyPropertyValue(key);
    }

    /** Legacy behavioural properties and raw stored strings, read when no typed getter exists. */
    private Object getLegacyPropertyValue(String key) {
        if (TermuxPropertyConstants.TERMUX_DEFAULT_FALSE_BOOLEAN_BEHAVIOUR_PROPERTIES_LIST.contains(key))
        {
            return prefs().getBooleanByKey(key, false);
        }
        if (TermuxPropertyConstants.TERMUX_DEFAULT_TRUE_BOOLEAN_BEHAVIOUR_PROPERTIES_LIST.contains(key))
        {
            return prefs().getBooleanByKey(key, true);
        }
        return prefs().getStringByKey(key);
    }

    private Map<String, Supplier<Object>> createPropertyReaders() {
        final Map<String, Supplier<Object>> readers = new HashMap<>();

        /* int */
        readers.put(TermuxPropertyConstants.KEY_BELL_BEHAVIOUR, this::getBellBehaviour);
        readers.put(TermuxPropertyConstants.KEY_EXTRA_KEYS_HAPTIC, this::getExtraKeysHaptic);
        readers.put(TermuxPropertyConstants.KEY_TERMINAL_CURSOR_BLINK_ENABLED,
                this::getTerminalCursorBlinkEnabled);
        readers.put(TermuxPropertyConstants.KEY_DELETE_TMPDIR_FILES_OLDER_THAN_X_DAYS_ON_EXIT,
                this::getDeleteTMPDIRFilesOlderThanXDaysOnExit);
        readers.put(TermuxPropertyConstants.KEY_TERMINAL_CURSOR_BLINK_RATE,
                this::getTerminalCursorBlinkRate);
        readers.put(TermuxPropertyConstants.KEY_TERMINAL_CURSOR_STYLE, this::getTerminalCursorStyle);
        readers.put(TermuxPropertyConstants.KEY_TERMINAL_MARGIN_LEFT, this::getTerminalMarginLeft);
        readers.put(TermuxPropertyConstants.KEY_TERMINAL_MARGIN_TOP, this::getTerminalMarginTop);
        readers.put(TermuxPropertyConstants.KEY_TERMINAL_MARGIN_RIGHT, this::getTerminalMarginRight);
        readers.put(TermuxPropertyConstants.KEY_TERMINAL_MARGIN_BOTTOM,
                this::getTerminalMarginBottom);
        readers.put(TermuxPropertyConstants.KEY_TERMINAL_TRANSCRIPT_ROWS,
                this::getTerminalTranscriptRows);

        /* float */
        readers.put(TermuxPropertyConstants.KEY_TERMINAL_TOOLBAR_HEIGHT_SCALE_FACTOR,
                this::getTerminalToolbarHeightScaleFactor);
        readers.put(TermuxPropertyConstants.KEY_EXTRA_KEYS_CORNER_RADIUS,
                this::getExtraKeysCornerRadius);

        /* List<String> (session shortcut tokens, empty when unset) */
        putShortcutReader(readers, TermuxPropertyConstants.KEY_SHORTCUT_CREATE_SESSION);
        putShortcutReader(readers, TermuxPropertyConstants.KEY_SHORTCUT_NEXT_SESSION);
        putShortcutReader(readers, TermuxPropertyConstants.KEY_SHORTCUT_PREVIOUS_SESSION);
        putShortcutReader(readers, TermuxPropertyConstants.KEY_SHORTCUT_RENAME_SESSION);
        putShortcutReader(readers, TermuxPropertyConstants.KEY_SHORTCUT_PREVIOUS_PROMPT);
        putShortcutReader(readers, TermuxPropertyConstants.KEY_SHORTCUT_NEXT_PROMPT);

        /* String (may be null) */
        readers.put(TermuxPropertyConstants.KEY_BACK_KEY_BEHAVIOUR,
                () -> mPreferences.getBackKeyBehaviour());
        readers.put(TermuxPropertyConstants.KEY_DEFAULT_WORKING_DIRECTORY,
                this::getDefaultWorkingDirectory);
        readers.put(TermuxPropertyConstants.KEY_EXTRA_KEYS, () -> mPreferences.getExtraKeys());
        readers.put(TermuxPropertyConstants.KEY_EXTRA_KEYS_STYLE,
                () -> mPreferences.getExtraKeysStyle());
        readers.put(TermuxPropertyConstants.KEY_EXTRA_KEYS_SPECIAL_BUTTON_MODE,
                () -> mPreferences.getExtraKeysSpecialButtonMode());
        readers.put(TermuxPropertyConstants.KEY_NIGHT_MODE, this::getNightMode);
        readers.put(TermuxPropertyConstants.KEY_SOFT_KEYBOARD_TOGGLE_BEHAVIOUR,
                () -> mPreferences.getSoftKeyboardToggleBehaviour());
        readers.put(TermuxPropertyConstants.KEY_VOLUME_KEYS_BEHAVIOUR,
                () -> mPreferences.getVolumeKeysBehaviour());

        return readers;
    }

    private void putShortcutReader(Map<String, Supplier<Object>> readers, String key) {
        readers.put(key, () -> getShortcutBinding(key));
    }

    /**
     * Parse a stored session shortcut into its canonical token list, or an empty list when the
     * value is null/empty. Both the token form ({@code "CTRL ALT a"}) and the legacy
     * {@code "ctrl+a"} form are understood — see {@link KeyCombination#parse(String)}.
     */
    @NonNull
    private List<String> getShortcutBinding(String key) {
        return KeyCombination.parse(prefs().getShortcutString(key));
    }
}
