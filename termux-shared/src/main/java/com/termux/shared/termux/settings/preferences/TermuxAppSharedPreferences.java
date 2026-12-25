package com.termux.shared.termux.settings.preferences;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.TypedValue;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.shared.android.PackageUtils;
import com.termux.shared.settings.preferences.AppSharedPreferences;
import com.termux.shared.settings.preferences.SharedPreferenceUtils;
import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.logger.Logger;
import com.termux.shared.data.DataUtils;
import com.termux.shared.termux.TermuxUtils;
import com.termux.shared.termux.settings.properties.TermuxPropertyConstants;
import com.termux.shared.termux.settings.preferences.TermuxPreferenceConstants.TERMUX_APP;

public class TermuxAppSharedPreferences extends AppSharedPreferences {

    /** Default terminal font size, in density-independent pixels. */
    private static final int DEFAULT_FONTSIZE_DP = 12;
    /** Smallest terminal font size, in density-independent pixels. */
    private static final int MIN_FONTSIZE_DP = 8;
    /** Largest terminal font size, in density-independent pixels. */
    private static final int MAX_FONTSIZE_DP = 16;

    private TermuxAppSharedPreferences(@NonNull Context context) {
        super(context,
            SharedPreferenceUtils.getPrivateSharedPreferences(context,
                TermuxConstants.TERMUX_DEFAULT_PREFERENCES_FILE_BASENAME_WITHOUT_EXTENSION),
            SharedPreferenceUtils.getPrivateAndMultiProcessSharedPreferences(context,
                TermuxConstants.TERMUX_DEFAULT_PREFERENCES_FILE_BASENAME_WITHOUT_EXTENSION));

        migrateFontSizeToDp();
    }

    /**
     * Get {@link TermuxAppSharedPreferences}.
     *
     * @param context context used to resolve the {@link TermuxConstants#TERMUX_PACKAGE_NAME} package context.
     * @return the preferences, or {@code null} if an exception is raised.
     */
    @Nullable
    public static TermuxAppSharedPreferences build(@NonNull final Context context) {
        Context termuxPackageContext;
        if (TermuxConstants.TERMUX_PACKAGE_NAME.equals(context.getPackageName())) {
            termuxPackageContext = PackageUtils.getContextForPackage(context, TermuxConstants.TERMUX_PACKAGE_NAME);
        } else {
            termuxPackageContext = context;
        }
        if (termuxPackageContext == null)
        {
            return null;
        }
        else
        {
            return new TermuxAppSharedPreferences(termuxPackageContext);
        }
    }

    /**
     * Get {@link TermuxAppSharedPreferences}.
     *
     * @param context context used to resolve the {@link TermuxConstants#TERMUX_PACKAGE_NAME} package context.
     * @param exitAppOnError if {@code true} and the package context cannot be obtained, show a
     *                       dialog whose dismissal exits the app.
     * @return the preferences, or {@code null} if an exception is raised.
     */
    public static TermuxAppSharedPreferences build(@NonNull final Context context, final boolean exitAppOnError) {
        Context termuxPackageContext;
        if (TermuxConstants.TERMUX_PACKAGE_NAME.equals(context.getPackageName())) {
            termuxPackageContext = TermuxUtils.getContextForPackageOrExitApp(context, TermuxConstants.TERMUX_PACKAGE_NAME, exitAppOnError);
        } else {
            termuxPackageContext = context;
        }
        if (termuxPackageContext == null)
        {
            return null;
        }
        else
        {
            return new TermuxAppSharedPreferences(termuxPackageContext);
        }
    }

    private static boolean isOneOf(String value, String first, String second, String third) {
        return first.equals(value) || second.equals(value) || third.equals(value);
    }

    private static String validOr(String value, String defaultValue,
                                  String first, String second, String third) {
        return isOneOf(value, first, second, third) ? value : defaultValue;
    }

    private int getInt(String key, int def) {
        return SharedPreferenceUtils.getInt(mSharedPreferences, key, def);
    }

    private String getString(String key, String def) {
        return SharedPreferenceUtils.getString(mSharedPreferences, key, def, true);
    }

    private void setIntClamped(String key, int value, int min, int max) {
        SharedPreferenceUtils.setInt(mSharedPreferences, key, DataUtils.clamp(value, min, max), false);
    }

    private void setFloatClamped(String key, float value, float min, float max) {
        SharedPreferenceUtils.setFloat(mSharedPreferences, key, clampFloat(value, min, max), false);
    }

    private static float clampFloat(float value, float min, float max) {
        if (value < min) {
            return min;
        }
        if (value > max) {
            return max;
        }
        return value;
    }

    private static boolean isTablet(Context context) {
        return context.getResources().getConfiguration().smallestScreenWidthDp >= 600;
    }

    public boolean shouldShowTerminalToolbar() {
        return getBooleanByKey(TERMUX_APP.KEY_SHOW_TERMINAL_TOOLBAR, TERMUX_APP.DEFAULT_VALUE_SHOW_TERMINAL_TOOLBAR);
    }

    public void setShowTerminalToolbar(boolean value) {
        setGenericBoolean(TERMUX_APP.KEY_SHOW_TERMINAL_TOOLBAR, value);
    }

    public boolean toogleShowTerminalToolbar() {
        boolean currentValue = shouldShowTerminalToolbar();
        setShowTerminalToolbar(!currentValue);
        return !currentValue;
    }

    public boolean shouldHideExtraKeysWithKeyboard() {
        if (!SharedPreferenceUtils.isKeyPresent(mSharedPreferences, TERMUX_APP.KEY_HIDE_EXTRA_KEYS_WITH_KEYBOARD)) {
            setHideExtraKeysWithKeyboard(TERMUX_APP.DEFAULT_VALUE_HIDE_EXTRA_KEYS_WITH_KEYBOARD);
        }
        return getBooleanByKey(TERMUX_APP.KEY_HIDE_EXTRA_KEYS_WITH_KEYBOARD, TERMUX_APP.DEFAULT_VALUE_HIDE_EXTRA_KEYS_WITH_KEYBOARD);
    }

    public void setHideExtraKeysWithKeyboard(boolean value) {
        setGenericBoolean(TERMUX_APP.KEY_HIDE_EXTRA_KEYS_WITH_KEYBOARD, value);
    }

    /**
     * Whether the extra keys are always shown in portrait orientation but only while the keyboard
     * is open in landscape orientation.
     */
    public boolean isExtraKeysKeyboardOnlyInLandscape() {
        return getBooleanByKey(TERMUX_APP.KEY_EXTRA_KEYS_KEYBOARD_LANDSCAPE,
            TERMUX_APP.DEFAULT_VALUE_EXTRA_KEYS_KEYBOARD_LANDSCAPE);
    }

    public void setExtraKeysKeyboardOnlyInLandscape(boolean value) {
        setGenericBoolean(TERMUX_APP.KEY_EXTRA_KEYS_KEYBOARD_LANDSCAPE, value);
    }

    public boolean shouldTextInputAppendEnter() {
        return getBooleanByKey(TERMUX_APP.KEY_TEXT_INPUT_APPEND_ENTER, TERMUX_APP.DEFAULT_VALUE_TEXT_INPUT_APPEND_ENTER);
    }

    public void setTextInputAppendEnter(boolean value) {
        setGenericBoolean(TERMUX_APP.KEY_TEXT_INPUT_APPEND_ENTER, value);
    }

    /**
     * Whether the input panel floats over the terminal instead of taking the extra-keys panel's
     * place in its strip.
     */
    public boolean isTextInputOverTerminalEnabled() {
        return getBooleanByKey(TERMUX_APP.KEY_TEXT_INPUT_OVER_TERMINAL,
            TERMUX_APP.DEFAULT_VALUE_TEXT_INPUT_OVER_TERMINAL);
    }

    public void setTextInputOverTerminalEnabled(boolean value) {
        setGenericBoolean(TERMUX_APP.KEY_TEXT_INPUT_OVER_TERMINAL, value);
    }

    /** Whether the open input panel shows its extra paste, attach and history buttons. */
    public boolean areInputPanelQuickActionsEnabled() {
        return getBooleanByKey(TERMUX_APP.KEY_INPUT_PANEL_QUICK_ACTIONS,
            TERMUX_APP.DEFAULT_VALUE_INPUT_PANEL_QUICK_ACTIONS);
    }

    public void setInputPanelQuickActionsEnabled(boolean value) {
        setGenericBoolean(TERMUX_APP.KEY_INPUT_PANEL_QUICK_ACTIONS, value);
    }

    public boolean shouldTextInputHideOnSend() {
        String action = getTextInputActionOnSend();
        return action.equals(TERMUX_APP.TEXT_INPUT_ACTION_ON_SEND_HIDE_PANEL)
            || action.equals(TERMUX_APP.TEXT_INPUT_ACTION_ON_SEND_HIDE_KEYBOARD);
    }

    public boolean shouldTextInputHideKeyboardOnSend() {
        return getTextInputActionOnSend().equals(TERMUX_APP.TEXT_INPUT_ACTION_ON_SEND_HIDE_KEYBOARD);
    }

    @NonNull
    public String getTextInputActionOnSend() {
        String value = SharedPreferenceUtils.getString(mSharedPreferences, TERMUX_APP.KEY_TEXT_INPUT_ACTION_ON_SEND, TERMUX_APP.DEFAULT_VALUE_TEXT_INPUT_ACTION_ON_SEND, false);
        if (value == null) {
            value = TERMUX_APP.DEFAULT_VALUE_TEXT_INPUT_ACTION_ON_SEND;
        }
        switch (value) {
            case TERMUX_APP.TEXT_INPUT_ACTION_ON_SEND_NONE:
            case TERMUX_APP.TEXT_INPUT_ACTION_ON_SEND_HIDE_PANEL:
            case TERMUX_APP.TEXT_INPUT_ACTION_ON_SEND_HIDE_KEYBOARD:
                return value;
            default:
                return TERMUX_APP.DEFAULT_VALUE_TEXT_INPUT_ACTION_ON_SEND;
        }
    }

    public void setTextInputActionOnSend(@NonNull String value) {
        setGenericString(TERMUX_APP.KEY_TEXT_INPUT_ACTION_ON_SEND, value);
    }

    public boolean isSoftKeyboardEnabled() {
        return getBooleanByKey(TERMUX_APP.KEY_SOFT_KEYBOARD_ENABLED, TERMUX_APP.DEFAULT_VALUE_KEY_SOFT_KEYBOARD_ENABLED);
    }

    public void setSoftKeyboardEnabled(boolean value) {
        setGenericBoolean(TERMUX_APP.KEY_SOFT_KEYBOARD_ENABLED, value);
    }

    public boolean isKeyboardStateFollowTabSwitch() {
        return getBooleanByKey(TERMUX_APP.KEY_KEYBOARD_STATE_FOLLOW_TAB_SWITCH, TERMUX_APP.DEFAULT_VALUE_KEYBOARD_STATE_FOLLOW_TAB_SWITCH);
    }

    public void setKeyboardStateFollowTabSwitch(boolean value) {
        setGenericBoolean(TERMUX_APP.KEY_KEYBOARD_STATE_FOLLOW_TAB_SWITCH, value);
    }

    public boolean shouldDoubleTapTerminalOpenKeyboard() {
        return getBooleanByKey(TERMUX_APP.KEY_DOUBLE_TAP_TERMINAL_OPENS_KEYBOARD, TERMUX_APP.DEFAULT_VALUE_DOUBLE_TAP_TERMINAL_OPENS_KEYBOARD);
    }

    public void setDoubleTapTerminalOpenKeyboard(boolean value) {
        setGenericBoolean(TERMUX_APP.KEY_DOUBLE_TAP_TERMINAL_OPENS_KEYBOARD, value);
    }

    public boolean isSoftKeyboardEnabledOnlyIfNoHardware() {
        return getBooleanByKey(TERMUX_APP.KEY_SOFT_KEYBOARD_ENABLED_ONLY_IF_NO_HARDWARE, TERMUX_APP.DEFAULT_VALUE_KEY_SOFT_KEYBOARD_ENABLED_ONLY_IF_NO_HARDWARE);
    }

    public void setSoftKeyboardEnabledOnlyIfNoHardware(boolean value) {
        setGenericBoolean(TERMUX_APP.KEY_SOFT_KEYBOARD_ENABLED_ONLY_IF_NO_HARDWARE, value);
    }

    public boolean shouldKeepScreenOn() {
        return getBooleanByKey(TERMUX_APP.KEY_KEEP_SCREEN_ON, TERMUX_APP.DEFAULT_VALUE_KEEP_SCREEN_ON);
    }

    public void setKeepScreenOn(boolean value) {
        setGenericBoolean(TERMUX_APP.KEY_KEEP_SCREEN_ON, value);
    }

    /**
     * Default font sizes for consumers that still render in physical pixels (Termux:Float).
     *
     * <p>Termux itself persists its size in dp and converts at the renderer boundary, so it does
     * not use this method. Kept for the float app, whose terminal still feeds the returned sizes
     * straight into {@code Paint.setTextSize()}.
     */
    public static int[] getDefaultFontSizes(Context context) {
        float dipInPixels = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 1, context.getResources().getDisplayMetrics());

        int[] sizes = new int[3];

        // Absolute rather than density-derived (the original 4dp floor was ~10px and made the lower
        // half of the slider travel point at sizes no one wants). 20px keeps a useful floor.
        sizes[1] = 20; // min

        // http://www.google.com/design/spec/style/typography.html#typography-line-height
        int defaultFontSize = Math.round(12 * dipInPixels);
        // Make it divisible by 2 since that is the minimal adjustment step:
        if (defaultFontSize % 2 == 1) {
            defaultFontSize--;
        }

        sizes[0] = defaultFontSize; // default

        // Absolute rather than density-derived (the original cap was 256px, which made the Display
        // settings slider useless over most of its travel). 40px keeps the whole range usable — the
        // density-derived default (12dp) sits comfortably inside it — and because the pinch gesture,
        // the fontsize preference and the slider all clamp to this same bound, the slider still
        // cannot reach a size the gesture cannot.
        sizes[2] = 40; // max

        // Guards: on a very high-density display the density-derived default can exceed the absolute
        // max, and on a low-density one it can fall below the absolute min. Either way the slider must
        // be able to represent the current size, so clamp the default into [min, max].
        if (sizes[0] > sizes[2]) {
            sizes[0] = sizes[2];
        }
        if (sizes[0] < sizes[1]) {
            sizes[0] = sizes[1];
        }

        return sizes;
    }

    /**
     * Convert a font size persisted by an older build from physical pixels to dp.
     *
     * <p>Until this version {@link TERMUX_APP#KEY_FONTSIZE} held pixels, which made the same
     * preference mean a different physical size on every display density. The value is now dp, so
     * an old value is divided by the current density once, clamped to the new range, and written
     * back together with {@link TERMUX_APP#KEY_FONTSIZE_IN_DP}. Writing both in one editor commit
     * means the value and the marker cannot get out of step.
     *
     * <p>A missing {@code fontsize} key still gets the marker: the default is already dp, and
     * without the marker a later {@link #setFontSize(int)} value would be mistaken for pixels on
     * the next construction.
     */
    private void migrateFontSizeToDp() {
        if (mSharedPreferences == null) {
            return;
        }
        if (getBooleanByKey(TERMUX_APP.KEY_FONTSIZE_IN_DP, TERMUX_APP.DEFAULT_VALUE_KEY_FONTSIZE_IN_DP)) {
            return;
        }

        SharedPreferences.Editor editor = mSharedPreferences.edit();
        if (isKeyPresentByKey(TERMUX_APP.KEY_FONTSIZE)) {
            int fontSizePx = SharedPreferenceUtils.getIntStoredAsString(mSharedPreferences,
                TERMUX_APP.KEY_FONTSIZE, DEFAULT_FONTSIZE_DP);
            float density = mContext.getResources().getDisplayMetrics().density;
            int fontSizeDp = density > 0f ? Math.round(fontSizePx / density) : fontSizePx;
            fontSizeDp = DataUtils.clamp(fontSizeDp, MIN_FONTSIZE_DP, MAX_FONTSIZE_DP);
            editor.putString(TERMUX_APP.KEY_FONTSIZE, Integer.toString(fontSizeDp));
        }
        editor.putBoolean(TERMUX_APP.KEY_FONTSIZE_IN_DP, true);
        editor.apply();
    }

    /**
     * The base terminal font size in density-independent pixels.
     *
     * <p>This is the persisted value and the unit every user-facing control works in. It is the
     * size used in portrait orientation and the fallback when no separate landscape size is set.
     * Pass it to {@code TerminalView#setTextSizeDp(int)}; the terminal renderer converts it to
     * pixels once at the drawing boundary.
     */
    public int getFontSize() {
        int fontSize = SharedPreferenceUtils.getIntStoredAsString(mSharedPreferences, TERMUX_APP.KEY_FONTSIZE, DEFAULT_FONTSIZE_DP);
        return DataUtils.clamp(fontSize, MIN_FONTSIZE_DP, MAX_FONTSIZE_DP);
    }

    /**
     * The optional landscape terminal font size in density-independent pixels, or {@code 0} when
     * the landscape size follows {@link #getFontSize()}.
     */
    public int getLandscapeFontSize() {
        int fontSize = SharedPreferenceUtils.getIntStoredAsString(mSharedPreferences,
            TERMUX_APP.KEY_FONTSIZE_LANDSCAPE, TERMUX_APP.DEFAULT_VALUE_KEY_FONTSIZE_LANDSCAPE);
        return fontSize <= 0 ? 0 : DataUtils.clamp(fontSize, MIN_FONTSIZE_DP, MAX_FONTSIZE_DP);
    }

    /**
     * The terminal font size in force for the given orientation, in density-independent pixels.
     *
     * <p>Landscape uses its own value only when one was configured; otherwise both orientations
     * share {@link #getFontSize()}.
     */
    public int getEffectiveFontSize(boolean landscape) {
        if (landscape) {
            int landscapeFontSize = getLandscapeFontSize();
            if (landscapeFontSize > 0) {
                return landscapeFontSize;
            }
        }
        return getFontSize();
    }

    /**
     * The base terminal font size in physical pixels, for legacy views that paint text directly.
     *
     * @deprecated Termux keeps the size in dp through the view layer and lets
     * {@code TerminalRenderer} perform the single dp-to-px conversion. Use
     * {@link #getEffectiveFontSize(boolean)} with {@code TerminalView#setTextSizeDp(int)}.
     */
    @Deprecated
    public int getFontSizePx() {
        return getFontSizePx(false);
    }

    /**
     * The effective terminal font size in physical pixels for the given orientation.
     *
     * @deprecated use {@link #getEffectiveFontSize(boolean)}.
     * @see #getEffectiveFontSize(boolean)
     */
    @Deprecated
    public int getFontSizePx(boolean landscape) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP,
            getEffectiveFontSize(landscape), mContext.getResources().getDisplayMetrics()));
    }

    /**
     * Store the base terminal font size, in density-independent pixels.
     *
     * <p>Clamped to the same bounds {@link #getFontSize()} uses, so a value from outside the app
     * (old preferences file, external UI) can never be persisted out of range; the read-side
     * clamp stays as the second line of defence.
     */
    public void setFontSize(int value) {
        value = DataUtils.clamp(value, MIN_FONTSIZE_DP, MAX_FONTSIZE_DP);
        SharedPreferenceUtils.setIntStoredAsString(mSharedPreferences, TERMUX_APP.KEY_FONTSIZE, value, false);
    }

    /**
     * Store the optional landscape terminal font size in density-independent pixels.
     *
     * <p>{@code 0} disables the override and makes landscape follow {@link #getFontSize()}. Any
     * positive value is clamped to the same range as the base size.
     */
    public void setLandscapeFontSize(int value) {
        if (value <= 0) {
            value = 0;
        } else {
            value = DataUtils.clamp(value, MIN_FONTSIZE_DP, MAX_FONTSIZE_DP);
        }
        SharedPreferenceUtils.setIntStoredAsString(mSharedPreferences,
            TERMUX_APP.KEY_FONTSIZE_LANDSCAPE, value, false);
    }

    /**
     * The optional terminal font size used inside the session overview, in density-independent
     * pixels, or {@code 0} when the previews follow the effective terminal size.
     */
    public int getOverviewFontSize() {
        int fontSize = SharedPreferenceUtils.getIntStoredAsString(mSharedPreferences,
            TERMUX_APP.KEY_FONTSIZE_OVERVIEW, TERMUX_APP.DEFAULT_VALUE_KEY_FONTSIZE_OVERVIEW);
        return fontSize <= 0 ? 0 : DataUtils.clamp(fontSize, MIN_FONTSIZE_DP, MAX_FONTSIZE_DP);
    }

    /**
     * Store the optional session-overview terminal font size in density-independent pixels.
     *
     * <p>{@code 0} disables the override and makes the overview previews follow the effective
     * terminal font size. Any positive value is clamped to the same range as the base size.
     */
    public void setOverviewFontSize(int value) {
        if (value <= 0) {
            value = 0;
        } else {
            value = DataUtils.clamp(value, MIN_FONTSIZE_DP, MAX_FONTSIZE_DP);
        }
        SharedPreferenceUtils.setIntStoredAsString(mSharedPreferences,
            TERMUX_APP.KEY_FONTSIZE_OVERVIEW, value, false);
    }

    /**
     * The font size the session overview should draw at, in density-independent pixels.
     *
     * <p>The overview override wins when set; otherwise the effective terminal size is used, so
     * the previews keep following both the base and landscape sizes until the user overrides them.
     */
    public int getEffectiveOverviewFontSize(boolean landscape) {
        int overviewFontSize = getOverviewFontSize();
        return overviewFontSize > 0 ? overviewFontSize : getEffectiveFontSize(landscape);
    }

    /**
     * The session-overview font size in physical pixels.
     *
     * @deprecated use {@link #getEffectiveOverviewFontSize(boolean)} and pass the dp value to the
     * preview renderer.
     * @see #getEffectiveOverviewFontSize(boolean)
     */
    @Deprecated
    public int getOverviewFontSizePx(boolean landscape) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP,
            getEffectiveOverviewFontSize(landscape), mContext.getResources().getDisplayMetrics()));
    }

    /**
     * The smallest terminal font size, in density-independent pixels — the lower bound the pinch
     * gesture, every terminal font-size preference and their Display settings sliders share.
     */
    public int getMinFontSize() {
        return MIN_FONTSIZE_DP;
    }

    /** The largest terminal font size, in density-independent pixels, sharing the same bounds. */
    public int getMaxFontSize() {
        return MAX_FONTSIZE_DP;
    }

    /**
     * The adjustment step of the terminal font size, in density-independent pixels — how much the
     * pinch gesture moves the size per step, and the granularity every Display font-size slider
     * snaps to. One dp keeps the physical step identical across screen densities, which a pixel
     * step could not.
     */
    public static final int FONT_SIZE_STEP = 1;

    /** Change the base font size by one step. */
    public void changeFontSize(boolean increase) {
        changeFontSize(increase, false);
    }

    /**
     * Change the font size that applies to the given orientation by one step.
     *
     * <p>In landscape with an override configured, the pinch and keyboard shortcuts move the
     * landscape value. Otherwise they move the base value, which landscape also follows.
     */
    public void changeFontSize(boolean increase, boolean landscape) {
        final int delta = (increase ? 1 : -1) * FONT_SIZE_STEP;

        if (landscape) {
            int landscapeFontSize = getLandscapeFontSize();
            if (landscapeFontSize > 0) {
                setLandscapeFontSize(landscapeFontSize + delta);
                return;
            }
        }

        setFontSize(getFontSize() + delta);
    }

    public String getCurrentSession() {
        return getStringByKey(TERMUX_APP.KEY_CURRENT_SESSION);
    }

    public void setCurrentSession(String value) {
        setGenericString(TERMUX_APP.KEY_CURRENT_SESSION, value);
    }

    public int getLogLevel() {
        return getInt(TERMUX_APP.KEY_LOG_LEVEL, Logger.DEFAULT_LOG_LEVEL);
    }

    public void setLogLevel(Context context, int logLevel) {
        logLevel = Logger.setLogLevel(context, logLevel);
        setGenericInt(TERMUX_APP.KEY_LOG_LEVEL, logLevel);
    }

    public int getLastNotificationId() {
        return getInt(TERMUX_APP.KEY_LAST_NOTIFICATION_ID, TERMUX_APP.DEFAULT_VALUE_KEY_LAST_NOTIFICATION_ID);
    }

    public void setLastNotificationId(int notificationId) {
        setGenericInt(TERMUX_APP.KEY_LAST_NOTIFICATION_ID, notificationId);
    }

    public synchronized int getAndIncrementAppShellNumberSinceBoot() {
        // Keep value at MAX_VALUE on integer overflow and not 0, since not first shell
        return SharedPreferenceUtils.getAndIncrementInt(mSharedPreferences, TERMUX_APP.KEY_APP_SHELL_NUMBER_SINCE_BOOT,
            TERMUX_APP.DEFAULT_VALUE_APP_SHELL_NUMBER_SINCE_BOOT, true, Integer.MAX_VALUE);
    }

    public synchronized void resetAppShellNumberSinceBoot() {
        SharedPreferenceUtils.setInt(mSharedPreferences, TERMUX_APP.KEY_APP_SHELL_NUMBER_SINCE_BOOT,
            TERMUX_APP.DEFAULT_VALUE_APP_SHELL_NUMBER_SINCE_BOOT, true);
    }

    public synchronized int getAndIncrementTerminalSessionNumberSinceBoot() {
        // Keep value at MAX_VALUE on integer overflow and not 0, since not first shell
        return SharedPreferenceUtils.getAndIncrementInt(mSharedPreferences, TERMUX_APP.KEY_TERMINAL_SESSION_NUMBER_SINCE_BOOT,
            TERMUX_APP.DEFAULT_VALUE_TERMINAL_SESSION_NUMBER_SINCE_BOOT, true, Integer.MAX_VALUE);
    }

    public synchronized void resetTerminalSessionNumberSinceBoot() {
        SharedPreferenceUtils.setInt(mSharedPreferences, TERMUX_APP.KEY_TERMINAL_SESSION_NUMBER_SINCE_BOOT,
            TERMUX_APP.DEFAULT_VALUE_TERMINAL_SESSION_NUMBER_SINCE_BOOT, true);
    }

    public boolean arePluginErrorNotificationsEnabled(boolean readFromFile) {
        if (readFromFile)
        {
            return SharedPreferenceUtils.getBoolean(mMultiProcessSharedPreferences, TERMUX_APP.KEY_PLUGIN_ERROR_NOTIFICATIONS_ENABLED, TERMUX_APP.DEFAULT_VALUE_PLUGIN_ERROR_NOTIFICATIONS_ENABLED);
        }
        else
        {
            return SharedPreferenceUtils.getBoolean(mSharedPreferences, TERMUX_APP.KEY_PLUGIN_ERROR_NOTIFICATIONS_ENABLED, TERMUX_APP.DEFAULT_VALUE_PLUGIN_ERROR_NOTIFICATIONS_ENABLED);
        }
    }

    public void setPluginErrorNotificationsEnabled(boolean value) {
        setGenericBoolean(TERMUX_APP.KEY_PLUGIN_ERROR_NOTIFICATIONS_ENABLED, value);
    }

    public int getButtonBgInactiveAlpha() {
        return getInt(TERMUX_APP.KEY_BUTTON_BG_INACTIVE_ALPHA, TERMUX_APP.DEFAULT_BUTTON_BG_INACTIVE_ALPHA);
    }

    public int getButtonBgActiveAlpha() {
        return getInt(TERMUX_APP.KEY_BUTTON_BG_ACTIVE_ALPHA, TERMUX_APP.DEFAULT_BUTTON_BG_ACTIVE_ALPHA);
    }

    public boolean areCrashReportNotificationsEnabled(boolean readFromFile) {
        if (readFromFile)
        {
            return SharedPreferenceUtils.getBoolean(mMultiProcessSharedPreferences, TERMUX_APP.KEY_CRASH_REPORT_NOTIFICATIONS_ENABLED, TERMUX_APP.DEFAULT_VALUE_CRASH_REPORT_NOTIFICATIONS_ENABLED);
        }
       else
        {
            return SharedPreferenceUtils.getBoolean(mSharedPreferences, TERMUX_APP.KEY_CRASH_REPORT_NOTIFICATIONS_ENABLED, TERMUX_APP.DEFAULT_VALUE_CRASH_REPORT_NOTIFICATIONS_ENABLED);
        }
    }

    public void setCrashReportNotificationsEnabled(boolean value) {
        setGenericBoolean(TERMUX_APP.KEY_CRASH_REPORT_NOTIFICATIONS_ENABLED, value);
    }

    /**
     * @param readFromFile {@code true} to read through the multi-process preferences, so a change
     *                     takes effect at once in a process outside the UI; {@code false} to read
     *                     the in-process cache.
     */
    public boolean areNotificationInlineRepliesEnabled(boolean readFromFile) {
        if (readFromFile)
        {
            return SharedPreferenceUtils.getBoolean(mMultiProcessSharedPreferences, TERMUX_APP.KEY_NOTIFICATION_INLINE_REPLY_ENABLED, TERMUX_APP.DEFAULT_VALUE_NOTIFICATION_INLINE_REPLY_ENABLED);
        }
        else
        {
            return SharedPreferenceUtils.getBoolean(mSharedPreferences, TERMUX_APP.KEY_NOTIFICATION_INLINE_REPLY_ENABLED, TERMUX_APP.DEFAULT_VALUE_NOTIFICATION_INLINE_REPLY_ENABLED);
        }
    }

    public void setNotificationInlineRepliesEnabled(boolean value) {
        setGenericBoolean(TERMUX_APP.KEY_NOTIFICATION_INLINE_REPLY_ENABLED, value);
    }

    public boolean isNotificationDeduplicationEnabled(boolean readFromFile) {
        if (readFromFile)
        {
            return SharedPreferenceUtils.getBoolean(mMultiProcessSharedPreferences, TERMUX_APP.KEY_NOTIFICATION_DEDUPLICATION_ENABLED, TERMUX_APP.DEFAULT_VALUE_NOTIFICATION_DEDUPLICATION_ENABLED);
        }
        else
        {
            return SharedPreferenceUtils.getBoolean(mSharedPreferences, TERMUX_APP.KEY_NOTIFICATION_DEDUPLICATION_ENABLED, TERMUX_APP.DEFAULT_VALUE_NOTIFICATION_DEDUPLICATION_ENABLED);
        }
    }

    public void setNotificationDeduplicationEnabled(boolean value) {
        setGenericBoolean(TERMUX_APP.KEY_NOTIFICATION_DEDUPLICATION_ENABLED, value);
    }

    /** The JSON-encoded prefix filters for terminal notifications. */
    public String getNotificationPrefixFilters(boolean readFromFile) {
        if (readFromFile)
        {
            return SharedPreferenceUtils.getString(mMultiProcessSharedPreferences, TERMUX_APP.KEY_NOTIFICATION_PREFIX_FILTERS, TERMUX_APP.DEFAULT_VALUE_NOTIFICATION_PREFIX_FILTERS, false);
        }
        else
        {
            return SharedPreferenceUtils.getString(mSharedPreferences, TERMUX_APP.KEY_NOTIFICATION_PREFIX_FILTERS, TERMUX_APP.DEFAULT_VALUE_NOTIFICATION_PREFIX_FILTERS, false);
        }
    }

    public void setNotificationPrefixFilters(String value) {
        setGenericString(TERMUX_APP.KEY_NOTIFICATION_PREFIX_FILTERS, value);
    }

    /** The JSON-encoded tab prefix filters for OSC 133 notifications and tab statuses. */
    public String getOsc133PrefixFilters(boolean readFromFile) {
        if (readFromFile)
        {
            return SharedPreferenceUtils.getString(mMultiProcessSharedPreferences, TERMUX_APP.KEY_OSC133_PREFIX_FILTERS, TERMUX_APP.DEFAULT_VALUE_OSC133_PREFIX_FILTERS, false);
        }
        else
        {
            return SharedPreferenceUtils.getString(mSharedPreferences, TERMUX_APP.KEY_OSC133_PREFIX_FILTERS, TERMUX_APP.DEFAULT_VALUE_OSC133_PREFIX_FILTERS, false);
        }
    }

    public void setOsc133PrefixFilters(String value) {
        setGenericString(TERMUX_APP.KEY_OSC133_PREFIX_FILTERS, value);
    }

    /** The JSON-encoded tab prefix rules that disable heavy scroll caches. */
    public String getScrollCacheExcludedPrefixes(boolean readFromFile) {
        if (readFromFile)
        {
            return SharedPreferenceUtils.getString(mMultiProcessSharedPreferences, TERMUX_APP.KEY_SCROLL_CACHE_EXCLUDED_PREFIXES, TERMUX_APP.DEFAULT_VALUE_SCROLL_CACHE_EXCLUDED_PREFIXES, false);
        }
        else
        {
            return SharedPreferenceUtils.getString(mSharedPreferences, TERMUX_APP.KEY_SCROLL_CACHE_EXCLUDED_PREFIXES, TERMUX_APP.DEFAULT_VALUE_SCROLL_CACHE_EXCLUDED_PREFIXES, false);
        }
    }

    public void setScrollCacheExcludedPrefixes(String value) {
        setGenericString(TERMUX_APP.KEY_SCROLL_CACHE_EXCLUDED_PREFIXES, value);
    }

    /** Whether heavy scroll caches may be enabled during vertical scrolling. */
    public boolean isScrollCacheEnabled(boolean readFromFile) {
        if (readFromFile)
        {
            return SharedPreferenceUtils.getBoolean(mMultiProcessSharedPreferences, TERMUX_APP.KEY_SCROLL_CACHE_ENABLED, TERMUX_APP.DEFAULT_VALUE_SCROLL_CACHE_ENABLED);
        }
        else
        {
            return SharedPreferenceUtils.getBoolean(mSharedPreferences, TERMUX_APP.KEY_SCROLL_CACHE_ENABLED, TERMUX_APP.DEFAULT_VALUE_SCROLL_CACHE_ENABLED);
        }
    }

    public void setScrollCacheEnabled(boolean value) {
        setGenericBoolean(TERMUX_APP.KEY_SCROLL_CACHE_ENABLED, value);
    }

    /**
     * The mode a terminal notification is delivered in: a system notification, or a toast. An
     * unknown value is treated as the system notification, so a bad or future value can never
     * silently hide notifications.
     *
     * @param readFromFile {@code true} to read through the multi-process preferences; the service
     *                     posts and must see a change made in the settings screen at once.
     */
    public String getNotificationDeliveryMode(boolean readFromFile) {
        return getNotificationDeliveryMode(TERMUX_APP.KEY_NOTIFICATION_DELIVERY_MODE,
            TERMUX_APP.DEFAULT_VALUE_NOTIFICATION_DELIVERY_MODE, readFromFile);
    }

    public boolean isNotificationToastMode(boolean readFromFile) {
        return TERMUX_APP.VALUE_NOTIFICATION_DELIVERY_MODE_TOAST
            .equals(getNotificationDeliveryMode(readFromFile));
    }

    public void setNotificationDeliveryMode(String value) {
        setGenericString(TERMUX_APP.KEY_NOTIFICATION_DELIVERY_MODE, value);
    }

    /**
     * The mode an OSC 133 command completion notification is delivered in. Separate from OSC 99
     * and defaults to the toast.
     */
    public String getNotificationOsc133DeliveryMode(boolean readFromFile) {
        return getNotificationDeliveryMode(TERMUX_APP.KEY_NOTIFICATION_OSC133_DELIVERY_MODE,
            TERMUX_APP.DEFAULT_VALUE_NOTIFICATION_OSC133_DELIVERY_MODE, readFromFile);
    }

    public boolean isNotificationOsc133ToastMode(boolean readFromFile) {
        return TERMUX_APP.VALUE_NOTIFICATION_DELIVERY_MODE_TOAST
            .equals(getNotificationOsc133DeliveryMode(readFromFile));
    }

    public void setNotificationOsc133DeliveryMode(String value) {
        setGenericString(TERMUX_APP.KEY_NOTIFICATION_OSC133_DELIVERY_MODE, value);
    }

    private String getNotificationDeliveryMode(String key, String defaultValue,
                                               boolean readFromFile) {
        String value;
        if (readFromFile)
        {
            value = SharedPreferenceUtils.getString(mMultiProcessSharedPreferences, key, defaultValue, false);
        }
        else
        {
            value = SharedPreferenceUtils.getString(mSharedPreferences, key, defaultValue, false);
        }
        // The first build of this setting called the possibility "popup". The delivery is now a
        // system toast under the value "toast"; keep a device that already chose it on that path
        // instead of silently falling back to notifications.
        if ("popup".equals(value)) {
            return TERMUX_APP.VALUE_NOTIFICATION_DELIVERY_MODE_TOAST;
        }
        return value;
    }

    /* Settings migrated from ~/.termux/termux.properties — keys intentionally match the old
     * termux.properties keys so that values can be migrated on first launch. */

    /* boolean */

    public boolean shouldAllowExternalApps() {
        return getBooleanByKey(TERMUX_APP.KEY_ALLOW_EXTERNAL_APPS, TERMUX_APP.DEFAULT_VALUE_ALLOW_EXTERNAL_APPS);
    }

    public void setAllowExternalApps(boolean value) {
        setGenericBoolean(TERMUX_APP.KEY_ALLOW_EXTERNAL_APPS, value);
    }

    public boolean isFileShareReceiverDisabled() {
        return getBooleanByKey(TERMUX_APP.KEY_DISABLE_FILE_SHARE_RECEIVER, TERMUX_APP.DEFAULT_VALUE_DISABLE_FILE_SHARE_RECEIVER);
    }

    public void setFileShareReceiverDisabled(boolean value) {
        setGenericBoolean(TERMUX_APP.KEY_DISABLE_FILE_SHARE_RECEIVER, value);
    }

    public boolean isFileViewReceiverDisabled() {
        return getBooleanByKey(TERMUX_APP.KEY_DISABLE_FILE_VIEW_RECEIVER, TERMUX_APP.DEFAULT_VALUE_DISABLE_FILE_VIEW_RECEIVER);
    }

    public void setFileViewReceiverDisabled(boolean value) {
        setGenericBoolean(TERMUX_APP.KEY_DISABLE_FILE_VIEW_RECEIVER, value);
    }

    public boolean areHardwareKeyboardShortcutsDisabled() {
        return getBooleanByKey(TERMUX_APP.KEY_DISABLE_HARDWARE_KEYBOARD_SHORTCUTS, TERMUX_APP.DEFAULT_VALUE_DISABLE_HARDWARE_KEYBOARD_SHORTCUTS);
    }

    public void setHardwareKeyboardShortcutsDisabled(boolean value) {
        setGenericBoolean(TERMUX_APP.KEY_DISABLE_HARDWARE_KEYBOARD_SHORTCUTS, value);
    }

    public boolean areTerminalSessionChangeToastsDisabled() {
        return getBooleanByKey(TERMUX_APP.KEY_DISABLE_TERMINAL_SESSION_CHANGE_TOAST, TERMUX_APP.DEFAULT_VALUE_DISABLE_TERMINAL_SESSION_CHANGE_TOAST);
    }

    public boolean isEnforcingCharBasedInput() {
        return getBooleanByKey(TERMUX_APP.KEY_ENFORCE_CHAR_BASED_INPUT, TERMUX_APP.DEFAULT_VALUE_ENFORCE_CHAR_BASED_INPUT);
    }

    public void setEnforceCharBasedInput(boolean value) {
        setGenericBoolean(TERMUX_APP.KEY_ENFORCE_CHAR_BASED_INPUT, value);
    }

    public boolean shouldExtraKeysTextBeAllCaps() {
        return getBooleanByKey(TERMUX_APP.KEY_EXTRA_KEYS_TEXT_ALL_CAPS, TERMUX_APP.DEFAULT_VALUE_EXTRA_KEYS_TEXT_ALL_CAPS);
    }

    public void setExtraKeysTextAllCaps(boolean value) {
        setGenericBoolean(TERMUX_APP.KEY_EXTRA_KEYS_TEXT_ALL_CAPS, value);
    }

    public boolean isExtraKeysDynamicFontSizeEnabled(Context context) {
        boolean tablet = isTablet(context);
        return getBooleanByKey(TERMUX_APP.KEY_EXTRA_KEYS_DYNAMIC_FONT_SIZE, !tablet);
    }

    public void setExtraKeysDynamicFontSize(boolean value) {
        setGenericBoolean(TERMUX_APP.KEY_EXTRA_KEYS_DYNAMIC_FONT_SIZE, value);
    }

    public boolean isExtraKeysEdgeIndicatorsEnabled() {
        return getBooleanByKey(TERMUX_APP.KEY_EXTRA_KEYS_EDGE_INDICATORS, TERMUX_APP.DEFAULT_VALUE_EXTRA_KEYS_EDGE_INDICATORS);
    }

    /**
     * Whether the extra keys panel may fold its rows into one or two when the window is wider than
     * it is tall. The fold itself is a derived layout — see
     * {@link com.termux.shared.termux.extrakeys.ExtraKeysCompaction} — so this is a UI preference,
     * not part of the stored {@code extra-keys} layout.
     *
     * @param context used for the device-dependent default (on for phones, off for tablets).
     */
    public boolean isExtraKeysCompactLandscapeEnabled(Context context) {
        boolean tablet = isTablet(context);
        return getBooleanByKey(TERMUX_APP.KEY_EXTRA_KEYS_COMPACT_LANDSCAPE, !tablet);
    }

    public void setExtraKeysCompactLandscapeEnabled(boolean value) {
        setGenericBoolean(TERMUX_APP.KEY_EXTRA_KEYS_COMPACT_LANDSCAPE, value);
    }

    /**
     * Order of keys inside a folded row, as a {@link com.termux.shared.termux.extrakeys.ExtraKeysCompaction.Mode}
     * preference value ({@code "rows"} or {@code "columns"}). Read it through
     * {@code ExtraKeysCompaction.modeFromPreferenceValue(...)} so an unknown value cannot break the panel.
     */
    public String getExtraKeysCompactMode() {
        return getString(TERMUX_APP.KEY_EXTRA_KEYS_COMPACT_MODE, TERMUX_APP.DEFAULT_VALUE_EXTRA_KEYS_COMPACT_MODE);
    }

    public void setExtraKeysCompactMode(String value) {
        setGenericString(TERMUX_APP.KEY_EXTRA_KEYS_COMPACT_MODE, value);
    }

    public boolean isScrollOnNewOutputEnabled() {
        return getBooleanByKey(TERMUX_APP.KEY_SCROLL_ON_NEW_OUTPUT, TERMUX_APP.DEFAULT_VALUE_SCROLL_ON_NEW_OUTPUT);
    }

    public void setScrollOnNewOutputEnabled(boolean value) {
        setGenericBoolean(TERMUX_APP.KEY_SCROLL_ON_NEW_OUTPUT, value);
    }

    public boolean shouldSoftKeyboardBeHiddenOnStartup() {
        return getBooleanByKey(TERMUX_APP.KEY_HIDE_SOFT_KEYBOARD_ON_STARTUP, TERMUX_APP.DEFAULT_VALUE_HIDE_SOFT_KEYBOARD_ON_STARTUP);
    }

    public void setSoftKeyboardHiddenOnStartup(boolean value) {
        setGenericBoolean(TERMUX_APP.KEY_HIDE_SOFT_KEYBOARD_ON_STARTUP, value);
    }

    public boolean shouldRunTermuxAmSocketServer() {
        return getBooleanByKey(TERMUX_APP.KEY_RUN_TERMUX_AM_SOCKET_SERVER, TERMUX_APP.DEFAULT_VALUE_RUN_TERMUX_AM_SOCKET_SERVER);
    }

    public void setRunTermuxAmSocketServer(boolean value) {
        setGenericBoolean(TERMUX_APP.KEY_RUN_TERMUX_AM_SOCKET_SERVER, value);
    }

    public boolean shouldOpenTerminalTranscriptURLOnClick() {
        return getBooleanByKey(TERMUX_APP.KEY_TERMINAL_ONCLICK_URL_OPEN, TERMUX_APP.DEFAULT_VALUE_TERMINAL_ONCLICK_URL_OPEN);
    }

    public void setOpenTerminalTranscriptURLOnClick(boolean value) {
        setGenericBoolean(TERMUX_APP.KEY_TERMINAL_ONCLICK_URL_OPEN, value);
    }

    public boolean isUsingCtrlSpaceWorkaround() {
        return getBooleanByKey(TERMUX_APP.KEY_USE_CTRL_SPACE_WORKAROUND, TERMUX_APP.DEFAULT_VALUE_USE_CTRL_SPACE_WORKAROUND);
    }

    public void setCtrlSpaceWorkaround(boolean value) {
        setGenericBoolean(TERMUX_APP.KEY_USE_CTRL_SPACE_WORKAROUND, value);
    }

    /**
     * The selected fullscreen mode. A mode explicitly picked in Settings wins; otherwise the
     * legacy boolean is used, so installs upgraded from the old on/off switch keep their choice.
     */
    public String getFullScreenMode() {
        String mode = getStringByKey(TERMUX_APP.KEY_FULLSCREEN_MODE);
        if (isOneOf(mode, TERMUX_APP.FULLSCREEN_MODE_OFF, TERMUX_APP.FULLSCREEN_MODE_LANDSCAPE,
                TERMUX_APP.FULLSCREEN_MODE_ON))
        {
            return mode;
        }

        if (isKeyPresentByKey(TERMUX_APP.KEY_USE_FULLSCREEN))
        {
            return getBooleanByKey(TERMUX_APP.KEY_USE_FULLSCREEN, TERMUX_APP.DEFAULT_VALUE_USE_FULLSCREEN)
                ? TERMUX_APP.FULLSCREEN_MODE_ON : TERMUX_APP.FULLSCREEN_MODE_OFF;
        }

        return TERMUX_APP.DEFAULT_VALUE_FULLSCREEN_MODE;
    }

    public void setFullScreenMode(String value) {
        final String mode;
        if (TERMUX_APP.FULLSCREEN_MODE_LANDSCAPE.equals(value))
        {
            mode = TERMUX_APP.FULLSCREEN_MODE_LANDSCAPE;
        }
        else if (TERMUX_APP.FULLSCREEN_MODE_ON.equals(value))
        {
            mode = TERMUX_APP.FULLSCREEN_MODE_ON;
        }
        else
        {
            mode = TERMUX_APP.FULLSCREEN_MODE_OFF;
        }
        setGenericString(TERMUX_APP.KEY_FULLSCREEN_MODE, mode);
    }

    /** Whether fullscreen should be on for a window of the given orientation. */
    public boolean shouldUseFullScreen(boolean isLandscape) {
        String mode = getFullScreenMode();
        return TERMUX_APP.FULLSCREEN_MODE_ON.equals(mode)
            || TERMUX_APP.FULLSCREEN_MODE_LANDSCAPE.equals(mode) && isLandscape;
    }

    /** Kept for callers that only care whether fullscreen is unconditionally enabled. */
    public boolean isUsingFullScreen() {
        return TERMUX_APP.FULLSCREEN_MODE_ON.equals(getFullScreenMode());
    }

    public void setFullScreen(boolean value) {
        setFullScreenMode(value ? TERMUX_APP.FULLSCREEN_MODE_ON : TERMUX_APP.FULLSCREEN_MODE_OFF);
    }

    public boolean isExtendIntoCutout() {
        return getBooleanByKey(TERMUX_APP.KEY_EXTEND_INTO_CUTOUT, TERMUX_APP.DEFAULT_VALUE_EXTEND_INTO_CUTOUT);
    }

    public void setExtendIntoCutout(boolean value) {
        setGenericBoolean(TERMUX_APP.KEY_EXTEND_INTO_CUTOUT, value);
    }

    public boolean isBubbleOnBackgroundEnabled() {
        return getBooleanByKey(TERMUX_APP.KEY_BUBBLE_ON_BACKGROUND, TERMUX_APP.DEFAULT_VALUE_BUBBLE_ON_BACKGROUND);
    }

    public void setBubbleOnBackgroundEnabled(boolean value) {
        setGenericBoolean(TERMUX_APP.KEY_BUBBLE_ON_BACKGROUND, value);
    }

    /**
     * Height of the expanded bubble window as a percent of the screen height, clamped on read as
     * well as on write: the stored value may predate the bounds or have been edited directly.
     *
     * @param context used for the device-dependent default.
     */
    public int getBubbleWindowHeightPercent(Context context) {
        return Math.max(TERMUX_APP.MIN_BUBBLE_WINDOW_HEIGHT_PERCENT,
            Math.min(TERMUX_APP.MAX_BUBBLE_WINDOW_HEIGHT_PERCENT,
                getInt(TERMUX_APP.KEY_BUBBLE_WINDOW_HEIGHT_PERCENT,
                    getDefaultBubbleWindowHeightPercent(context))));
    }

    /**
     * Default bubble window height: a phone fills the window, a tablet leaves it at 60%.
     *
     * <p>A phone has no room to spare next to the bubble, so taking the whole screen is what makes
     * it a terminal rather than a strip; on a tablet the same window would bury a workspace that
     * has the width to work alongside it. Static so the settings screen can reach it when its own
     * preferences object is unavailable — the same device-dependent-default shape as
     * {@link #isExtraKeysDynamicFontSizeEnabled(Context)}.
     */
    public static int getDefaultBubbleWindowHeightPercent(Context context) {
        return isTablet(context)
            ? TERMUX_APP.DEFAULT_VALUE_BUBBLE_WINDOW_HEIGHT_PERCENT_TABLET
            : TERMUX_APP.DEFAULT_VALUE_BUBBLE_WINDOW_HEIGHT_PERCENT_PHONE;
    }

    public void setBubbleWindowHeightPercent(int value) {
        setIntClamped(TERMUX_APP.KEY_BUBBLE_WINDOW_HEIGHT_PERCENT, value,
            TERMUX_APP.MIN_BUBBLE_WINDOW_HEIGHT_PERCENT, TERMUX_APP.MAX_BUBBLE_WINDOW_HEIGHT_PERCENT);
    }

    /* int */

    public int getBellBehaviour() {
        return getInt(TERMUX_APP.KEY_BELL_BEHAVIOUR, TERMUX_APP.DEFAULT_VALUE_BELL_BEHAVIOUR);
    }

    public void setBellBehaviour(int value) {
        setIntClamped(TERMUX_APP.KEY_BELL_BEHAVIOUR, value, TermuxPropertyConstants.IVALUE_BELL_BEHAVIOUR_VIBRATE, TermuxPropertyConstants.IVALUE_BELL_BEHAVIOUR_IGNORE);
    }

    public int getExtraKeysHaptic() {
        return getInt(TERMUX_APP.KEY_EXTRA_KEYS_HAPTIC, TERMUX_APP.DEFAULT_VALUE_EXTRA_KEYS_HAPTIC);
    }

    public void setExtraKeysHaptic(int value) {
        setIntClamped(TERMUX_APP.KEY_EXTRA_KEYS_HAPTIC, value, TermuxPropertyConstants.IVALUE_EXTRA_KEYS_HAPTIC_ALL, TermuxPropertyConstants.IVALUE_EXTRA_KEYS_HAPTIC_OFF);
    }

    public int getDeleteTMPDIRFilesOlderThanXDaysOnExit() {
        return getInt(TERMUX_APP.KEY_DELETE_TMPDIR_FILES_OLDER_THAN_X_DAYS_ON_EXIT, TERMUX_APP.DEFAULT_VALUE_DELETE_TMPDIR_FILES_OLDER_THAN_X_DAYS_ON_EXIT);
    }

    public void setDeleteTMPDIRFilesOlderThanXDaysOnExit(int value) {
        setIntClamped(TERMUX_APP.KEY_DELETE_TMPDIR_FILES_OLDER_THAN_X_DAYS_ON_EXIT, value, TERMUX_APP.MIN_DELETE_TMPDIR_FILES_OLDER_THAN_X_DAYS_ON_EXIT, TERMUX_APP.MAX_DELETE_TMPDIR_FILES_OLDER_THAN_X_DAYS_ON_EXIT);
    }

    public int getTerminalCursorBlinkRate() {
        return getInt(TERMUX_APP.KEY_TERMINAL_CURSOR_BLINK_RATE, TERMUX_APP.DEFAULT_VALUE_TERMINAL_CURSOR_BLINK_RATE);
    }

    public void setTerminalCursorBlinkRate(int value) {
        if (value != 0 && value < TERMUX_APP.MIN_TERMINAL_CURSOR_BLINK_RATE) {
            value = TERMUX_APP.MIN_TERMINAL_CURSOR_BLINK_RATE;
        }
        if (value > TERMUX_APP.MAX_TERMINAL_CURSOR_BLINK_RATE) {
            value = TERMUX_APP.MAX_TERMINAL_CURSOR_BLINK_RATE;
        }
        setGenericInt(TERMUX_APP.KEY_TERMINAL_CURSOR_BLINK_RATE, value);
    }

    public boolean getTerminalCursorBlinkEnabled() {
        return getBooleanByKey(TERMUX_APP.KEY_TERMINAL_CURSOR_BLINK_ENABLED, TERMUX_APP.DEFAULT_VALUE_TERMINAL_CURSOR_BLINK_ENABLED);
    }

    public void setTerminalCursorBlinkEnabled(boolean value) {
        setGenericBoolean(TERMUX_APP.KEY_TERMINAL_CURSOR_BLINK_ENABLED, value);
    }

    public int getTerminalCursorStyle() {
        return getInt(TERMUX_APP.KEY_TERMINAL_CURSOR_STYLE, TERMUX_APP.DEFAULT_VALUE_TERMINAL_CURSOR_STYLE);
    }

    public void setTerminalCursorStyle(int value) {
        setIntClamped(TERMUX_APP.KEY_TERMINAL_CURSOR_STYLE, value, TermuxPropertyConstants.IVALUE_TERMINAL_CURSOR_STYLE_BLOCK, TermuxPropertyConstants.IVALUE_TERMINAL_CURSOR_STYLE_BAR);
    }

    /**
     * Maximum session-overview preview passes per second. {@code 0} means no limit
     * (throttling is disabled).
     */
    public int getSessionOverviewPreviewFps() {
        return DataUtils.clamp(
            getInt(TERMUX_APP.KEY_SESSION_OVERVIEW_PREVIEW_FPS,
                TERMUX_APP.DEFAULT_VALUE_SESSION_OVERVIEW_PREVIEW_FPS),
            TERMUX_APP.MIN_SESSION_OVERVIEW_PREVIEW_FPS,
            TERMUX_APP.MAX_SESSION_OVERVIEW_PREVIEW_FPS);
    }

    public void setSessionOverviewPreviewFps(int value) {
        setIntClamped(TERMUX_APP.KEY_SESSION_OVERVIEW_PREVIEW_FPS, value,
            TERMUX_APP.MIN_SESSION_OVERVIEW_PREVIEW_FPS,
            TERMUX_APP.MAX_SESSION_OVERVIEW_PREVIEW_FPS);
    }

    /**
     * How strongly the selected session's overview card outline is tinted towards the scheme's
     * text colour. {@code 0} matches the other cards; {@code 100} is the full highlight.
     */
    public int getSessionOverviewActiveTerminalHighlight() {
        return DataUtils.clamp(
            getInt(TERMUX_APP.KEY_SESSION_OVERVIEW_ACTIVE_TERMINAL_HIGHLIGHT,
                TERMUX_APP.DEFAULT_VALUE_SESSION_OVERVIEW_ACTIVE_TERMINAL_HIGHLIGHT),
            TERMUX_APP.MIN_SESSION_OVERVIEW_ACTIVE_TERMINAL_HIGHLIGHT,
            TERMUX_APP.MAX_SESSION_OVERVIEW_ACTIVE_TERMINAL_HIGHLIGHT);
    }

    public void setSessionOverviewActiveTerminalHighlight(int value) {
        setIntClamped(TERMUX_APP.KEY_SESSION_OVERVIEW_ACTIVE_TERMINAL_HIGHLIGHT, value,
            TERMUX_APP.MIN_SESSION_OVERVIEW_ACTIVE_TERMINAL_HIGHLIGHT,
            TERMUX_APP.MAX_SESSION_OVERVIEW_ACTIVE_TERMINAL_HIGHLIGHT);
    }

    /**
     * Get the terminal margin for one side. For a left/right side, if the new per-side
     * key is unset, falls back to the legacy "terminal-margin-horizontal" value; for a
     * top/bottom side, to the legacy "terminal-margin-vertical" value.
     */
    private int getTerminalMarginSide(String key, String legacyKey, int defaultValue) {
        if (mSharedPreferences.contains(key)) {
            return getInt(key, defaultValue);
        }
        int legacy = getInt(legacyKey, defaultValue);
        setGenericInt(key, legacy);
        return legacy;
    }

    public int getTerminalMarginLeft() {
        return getTerminalMarginSide(TERMUX_APP.KEY_TERMINAL_MARGIN_LEFT,
                "terminal-margin-horizontal", TERMUX_APP.DEFAULT_VALUE_TERMINAL_MARGIN_LEFT);
    }

    public void setTerminalMarginLeft(int value) {
        setIntClamped(TERMUX_APP.KEY_TERMINAL_MARGIN_LEFT, value, TERMUX_APP.MIN_TERMINAL_MARGIN_LEFT, TERMUX_APP.MAX_TERMINAL_MARGIN_LEFT);
    }

    public int getTerminalMarginTop() {
        return getTerminalMarginSide(TERMUX_APP.KEY_TERMINAL_MARGIN_TOP,
                "terminal-margin-vertical", TERMUX_APP.DEFAULT_VALUE_TERMINAL_MARGIN_TOP);
    }

    public void setTerminalMarginTop(int value) {
        setIntClamped(TERMUX_APP.KEY_TERMINAL_MARGIN_TOP, value, TERMUX_APP.MIN_TERMINAL_MARGIN_TOP, TERMUX_APP.MAX_TERMINAL_MARGIN_TOP);
    }

    public int getTerminalMarginRight() {
        return getTerminalMarginSide(TERMUX_APP.KEY_TERMINAL_MARGIN_RIGHT,
                "terminal-margin-horizontal", TERMUX_APP.DEFAULT_VALUE_TERMINAL_MARGIN_RIGHT);
    }

    public void setTerminalMarginRight(int value) {
        setIntClamped(TERMUX_APP.KEY_TERMINAL_MARGIN_RIGHT, value, TERMUX_APP.MIN_TERMINAL_MARGIN_RIGHT, TERMUX_APP.MAX_TERMINAL_MARGIN_RIGHT);
    }

    public int getTerminalMarginBottom() {
        return getTerminalMarginSide(TERMUX_APP.KEY_TERMINAL_MARGIN_BOTTOM,
                "terminal-margin-vertical", TERMUX_APP.DEFAULT_VALUE_TERMINAL_MARGIN_BOTTOM);
    }

    public void setTerminalMarginBottom(int value) {
        setIntClamped(TERMUX_APP.KEY_TERMINAL_MARGIN_BOTTOM, value, TERMUX_APP.MIN_TERMINAL_MARGIN_BOTTOM, TERMUX_APP.MAX_TERMINAL_MARGIN_BOTTOM);
    }

    /**
     * Get the terminal background transparency in percent.
     *
     * @return 0 when the wallpaper feature is off (opaque background — the default and the
     * historical behaviour), up to {@link TermuxPreferenceConstants.TERMUX_APP#MAX_TERMINAL_BACKGROUND_TRANSPARENCY}.
     */
    public int getTerminalBackgroundTransparency() {
        return getInt(TERMUX_APP.KEY_TERMINAL_BACKGROUND_TRANSPARENCY, TERMUX_APP.DEFAULT_VALUE_TERMINAL_BACKGROUND_TRANSPARENCY);
    }

    public void setTerminalBackgroundTransparency(int value) {
        setIntClamped(TERMUX_APP.KEY_TERMINAL_BACKGROUND_TRANSPARENCY, value, TERMUX_APP.MIN_TERMINAL_BACKGROUND_TRANSPARENCY, TERMUX_APP.MAX_TERMINAL_BACKGROUND_TRANSPARENCY);
    }

    /**
     * Whether the terminal glyph grid is stretched over the whole view.
     *
     * <p>This is a visual transform only: the pty keeps the same columns, rows and natural cell
     * size. On by default, so the grid fills the terminal instead of leaving margins.</p>
     */
    public boolean isTerminalStretchGlyphGridEnabled() {
        return getBooleanByKey(TERMUX_APP.KEY_TERMINAL_STRETCH_GLYPH_GRID,
            TERMUX_APP.DEFAULT_VALUE_TERMINAL_STRETCH_GLYPH_GRID);
    }

    public void setTerminalStretchGlyphGridEnabled(boolean value) {
        setGenericBoolean(TERMUX_APP.KEY_TERMINAL_STRETCH_GLYPH_GRID, value);
    }

    /** Whether a long press selects the whole line instead of the word under the finger. */
    public boolean isTerminalSelectLineOnLongPressEnabled() {
        return getBooleanByKey(TERMUX_APP.KEY_TERMINAL_SELECT_LINE_ON_LONG_PRESS,
            TERMUX_APP.DEFAULT_VALUE_TERMINAL_SELECT_LINE_ON_LONG_PRESS);
    }

    public void setTerminalSelectLineOnLongPressEnabled(boolean value) {
        setGenericBoolean(TERMUX_APP.KEY_TERMINAL_SELECT_LINE_ON_LONG_PRESS, value);
    }

    /**
     * What dragging after a long press does: terminal text selection, mouse-tracking app
     * selection, or arrow keys. Migrates the legacy pair of boolean switches when the new mode
     * has not been written yet; an unknown value falls back to the default.
     */
    public String getTerminalLongPressDragAction() {
        String value = getStringByKey(TERMUX_APP.KEY_TERMINAL_LONG_PRESS_DRAG_ACTION);
        if (isOneOf(value,
                TERMUX_APP.VALUE_TERMINAL_LONG_PRESS_DRAG_ACTION_TEXT_SELECTION,
                TERMUX_APP.VALUE_TERMINAL_LONG_PRESS_DRAG_ACTION_MOUSE_TRACKING_SELECTION,
                TERMUX_APP.VALUE_TERMINAL_LONG_PRESS_DRAG_ACTION_ARROW_KEYS))
        {
            return value;
        }
        if (!isKeyPresentByKey(TERMUX_APP.KEY_TERMINAL_LONG_PRESS_DRAG_ACTION)) {
            if (getBooleanByKey(TERMUX_APP.KEY_TERMINAL_LONG_PRESS_ARROW_GESTURE,
                    TERMUX_APP.DEFAULT_VALUE_TERMINAL_LONG_PRESS_ARROW_GESTURE)) {
                return TERMUX_APP.VALUE_TERMINAL_LONG_PRESS_DRAG_ACTION_ARROW_KEYS;
            }
        }
        return TERMUX_APP.DEFAULT_VALUE_TERMINAL_LONG_PRESS_DRAG_ACTION;
    }

    public void setTerminalLongPressDragAction(String value) {
        value = validOr(value, TERMUX_APP.DEFAULT_VALUE_TERMINAL_LONG_PRESS_DRAG_ACTION,
            TERMUX_APP.VALUE_TERMINAL_LONG_PRESS_DRAG_ACTION_TEXT_SELECTION,
            TERMUX_APP.VALUE_TERMINAL_LONG_PRESS_DRAG_ACTION_MOUSE_TRACKING_SELECTION,
            TERMUX_APP.VALUE_TERMINAL_LONG_PRESS_DRAG_ACTION_ARROW_KEYS);
        setGenericString(TERMUX_APP.KEY_TERMINAL_LONG_PRESS_DRAG_ACTION, value);
    }

    /**
     * Horizontal step in dp the finger must travel to emit one left/right arrow key from the
     * long-press gesture.
     */
    public int getTerminalLongPressArrowGestureHorizontalStepDp() {
        return getTerminalLongPressArrowGestureStepDp(
            TERMUX_APP.KEY_TERMINAL_LONG_PRESS_ARROW_GESTURE_HORIZONTAL_STEP,
            TERMUX_APP.DEFAULT_VALUE_TERMINAL_LONG_PRESS_ARROW_GESTURE_HORIZONTAL_STEP);
    }

    public void setTerminalLongPressArrowGestureHorizontalStepDp(int value) {
        setIntClamped(TERMUX_APP.KEY_TERMINAL_LONG_PRESS_ARROW_GESTURE_HORIZONTAL_STEP, value,
            TERMUX_APP.MIN_TERMINAL_LONG_PRESS_ARROW_GESTURE_STEP,
            TERMUX_APP.MAX_TERMINAL_LONG_PRESS_ARROW_GESTURE_STEP);
    }

    /**
     * Vertical step in dp the finger must travel to emit one up/down arrow key from the
     * long-press gesture.
     */
    public int getTerminalLongPressArrowGestureVerticalStepDp() {
        return getTerminalLongPressArrowGestureStepDp(
            TERMUX_APP.KEY_TERMINAL_LONG_PRESS_ARROW_GESTURE_VERTICAL_STEP,
            TERMUX_APP.DEFAULT_VALUE_TERMINAL_LONG_PRESS_ARROW_GESTURE_VERTICAL_STEP);
    }

    public void setTerminalLongPressArrowGestureVerticalStepDp(int value) {
        setIntClamped(TERMUX_APP.KEY_TERMINAL_LONG_PRESS_ARROW_GESTURE_VERTICAL_STEP, value,
            TERMUX_APP.MIN_TERMINAL_LONG_PRESS_ARROW_GESTURE_STEP,
            TERMUX_APP.MAX_TERMINAL_LONG_PRESS_ARROW_GESTURE_STEP);
    }

    private int getTerminalLongPressArrowGestureStepDp(String key, int defaultValue) {
        int value = getInt(key, defaultValue);
        return Math.max(TERMUX_APP.MIN_TERMINAL_LONG_PRESS_ARROW_GESTURE_STEP,
            Math.min(TERMUX_APP.MAX_TERMINAL_LONG_PRESS_ARROW_GESTURE_STEP, value));
    }

    /**
     * Maximum terminal fling velocity in dp/s. 8000 dp/s is the Android list default; clamped
     * to the supported range so a stale value cannot reach the scroller.
     */
    public int getTerminalFlingVelocityDp() {
        int value = getInt(TERMUX_APP.KEY_TERMINAL_FLING_VELOCITY_DP,
            TERMUX_APP.DEFAULT_VALUE_TERMINAL_FLING_VELOCITY_DP);
        // Older builds persisted the raw 5..40 slider step under this key because the XML
        // preference was still persistent during inflation, which corrupted the dp/s value.
        // Convert such values back to dp/s so the setting recovers instead of clamping to min.
        if (value > 0 && value < TERMUX_APP.MIN_TERMINAL_FLING_VELOCITY_DP) {
            value *= TERMUX_APP.STEP_TERMINAL_FLING_VELOCITY_DP;
        }
        return DataUtils.clamp(value,
            TERMUX_APP.MIN_TERMINAL_FLING_VELOCITY_DP,
            TERMUX_APP.MAX_TERMINAL_FLING_VELOCITY_DP);
    }

    public void setTerminalFlingVelocityDp(int value) {
        setIntClamped(TERMUX_APP.KEY_TERMINAL_FLING_VELOCITY_DP, value,
            TERMUX_APP.MIN_TERMINAL_FLING_VELOCITY_DP,
            TERMUX_APP.MAX_TERMINAL_FLING_VELOCITY_DP);
    }

    /**
     * Terminal fling friction coefficient (inertia resistance) in thousandths: 15 is 0.015, the
     * Android list default, and 0 means no resistance at all. Clamped to 0..50.
     */
    public int getTerminalFlingFrictionMilli() {
        return DataUtils.clamp(
            getInt(TERMUX_APP.KEY_TERMINAL_FLING_FRICTION_MILLI,
                TERMUX_APP.DEFAULT_VALUE_TERMINAL_FLING_FRICTION_MILLI),
            TERMUX_APP.MIN_TERMINAL_FLING_FRICTION_MILLI,
            TERMUX_APP.MAX_TERMINAL_FLING_FRICTION_MILLI);
    }

    public void setTerminalFlingFrictionMilli(int value) {
        setIntClamped(TERMUX_APP.KEY_TERMINAL_FLING_FRICTION_MILLI, value,
            TERMUX_APP.MIN_TERMINAL_FLING_FRICTION_MILLI,
            TERMUX_APP.MAX_TERMINAL_FLING_FRICTION_MILLI);
    }

    /** Whether hovering over a terminal card in the overview plays a soft haptic tick. */
    public boolean isTerminalHapticOverviewCardHoverEnabled() {
        return getBooleanByKey(TERMUX_APP.KEY_TERMINAL_HAPTIC_OVERVIEW_CARD_HOVER,
            TERMUX_APP.DEFAULT_VALUE_TERMINAL_HAPTIC_OVERVIEW_CARD_HOVER);
    }

    public void setTerminalHapticOverviewCardHoverEnabled(boolean value) {
        setGenericBoolean(TERMUX_APP.KEY_TERMINAL_HAPTIC_OVERVIEW_CARD_HOVER, value);
    }

    /** Whether crossing a scrollbar mark while dragging the thumb plays a soft haptic tick. */
    public boolean isTerminalHapticScrollbarMarkEnabled() {
        return getBooleanByKey(TERMUX_APP.KEY_TERMINAL_HAPTIC_SCROLLBAR_MARK,
            TERMUX_APP.DEFAULT_VALUE_TERMINAL_HAPTIC_SCROLLBAR_MARK);
    }

    public void setTerminalHapticScrollbarMarkEnabled(boolean value) {
        setGenericBoolean(TERMUX_APP.KEY_TERMINAL_HAPTIC_SCROLLBAR_MARK, value);
    }

    /** Whether each arrow step from the long-press drag gesture plays a soft haptic tick. */
    public boolean isTerminalHapticLongPressArrowStepEnabled() {
        return getBooleanByKey(TERMUX_APP.KEY_TERMINAL_HAPTIC_LONG_PRESS_ARROW_STEP,
            TERMUX_APP.DEFAULT_VALUE_TERMINAL_HAPTIC_LONG_PRESS_ARROW_STEP);
    }

    public void setTerminalHapticLongPressArrowStepEnabled(boolean value) {
        setGenericBoolean(TERMUX_APP.KEY_TERMINAL_HAPTIC_LONG_PRESS_ARROW_STEP, value);
    }

    /**
     * Whether scrolling the coupled tab strip to switch terminals plays a soft haptic tick
     * whenever the strip marker moves onto another tab.
     */
    public boolean isTerminalHapticTabStripScrollEnabled() {
        return getBooleanByKey(TERMUX_APP.KEY_TERMINAL_HAPTIC_TAB_STRIP_SCROLL,
            TERMUX_APP.DEFAULT_VALUE_TERMINAL_HAPTIC_TAB_STRIP_SCROLL);
    }

    public void setTerminalHapticTabStripScrollEnabled(boolean value) {
        setGenericBoolean(TERMUX_APP.KEY_TERMINAL_HAPTIC_TAB_STRIP_SCROLL, value);
    }

    /**
     * Where the OSC 9;4 progress bar is displayed outside the tab strip. An unknown value falls
     * back to the default status-bar mode.
     */
    public String getOsc94ProgressDisplayMode() {
        return validOr(getStringByKey(TERMUX_APP.KEY_OSC94_PROGRESS_DISPLAY_MODE),
            TERMUX_APP.DEFAULT_VALUE_OSC94_PROGRESS_DISPLAY_MODE,
            TERMUX_APP.VALUE_OSC94_PROGRESS_DISPLAY_MODE_STATUS_BAR,
            TERMUX_APP.VALUE_OSC94_PROGRESS_DISPLAY_MODE_TERMINAL_TOP,
            TERMUX_APP.VALUE_OSC94_PROGRESS_DISPLAY_MODE_TAB_ONLY);
    }

    public void setOsc94ProgressDisplayMode(String value) {
        value = validOr(value, TERMUX_APP.DEFAULT_VALUE_OSC94_PROGRESS_DISPLAY_MODE,
            TERMUX_APP.VALUE_OSC94_PROGRESS_DISPLAY_MODE_STATUS_BAR,
            TERMUX_APP.VALUE_OSC94_PROGRESS_DISPLAY_MODE_TERMINAL_TOP,
            TERMUX_APP.VALUE_OSC94_PROGRESS_DISPLAY_MODE_TAB_ONLY);
        setGenericString(TERMUX_APP.KEY_OSC94_PROGRESS_DISPLAY_MODE, value);
    }

    /**
     * The wallpaper blur radius behind the terminal, in pixels. Larger values blur more; 0 is
     * a sharp wallpaper. Clamped to the documented range so a stale or out-of-range value from
     * an older build can never reach {@code WindowManager.LayoutParams#setBlurBehindRadius}.
     */
    public int getTerminalBackgroundBlurRadius() {
        return getInt(TERMUX_APP.KEY_TERMINAL_BACKGROUND_BLUR_RADIUS, TERMUX_APP.DEFAULT_VALUE_TERMINAL_BACKGROUND_BLUR_RADIUS);
    }

    public void setTerminalBackgroundBlurRadius(int value) {
        setIntClamped(TERMUX_APP.KEY_TERMINAL_BACKGROUND_BLUR_RADIUS, value, TERMUX_APP.MIN_TERMINAL_BACKGROUND_BLUR_RADIUS, TERMUX_APP.MAX_TERMINAL_BACKGROUND_BLUR_RADIUS);
    }

    public int getTerminalTranscriptRows() {
        return getInt(TERMUX_APP.KEY_TERMINAL_TRANSCRIPT_ROWS, TERMUX_APP.DEFAULT_VALUE_TERMINAL_TRANSCRIPT_ROWS);
    }

    public void setTerminalTranscriptRows(int value) {
        setIntClamped(TERMUX_APP.KEY_TERMINAL_TRANSCRIPT_ROWS, value, TERMUX_APP.MIN_TERMINAL_TRANSCRIPT_ROWS, TERMUX_APP.MAX_TERMINAL_TRANSCRIPT_ROWS);
    }

    /* float */

    public float getTerminalToolbarHeightScaleFactor() {
        return SharedPreferenceUtils.getFloat(mSharedPreferences, TERMUX_APP.KEY_TERMINAL_TOOLBAR_HEIGHT_SCALE_FACTOR, TERMUX_APP.DEFAULT_VALUE_TERMINAL_TOOLBAR_HEIGHT_SCALE_FACTOR);
    }

    public void setTerminalToolbarHeightScaleFactor(float value) {
        setFloatClamped(TERMUX_APP.KEY_TERMINAL_TOOLBAR_HEIGHT_SCALE_FACTOR, value, TERMUX_APP.MIN_TERMINAL_TOOLBAR_HEIGHT_SCALE_FACTOR, TERMUX_APP.MAX_TERMINAL_TOOLBAR_HEIGHT_SCALE_FACTOR);
    }

    /* int (extra keys corner radius) */

    public int getExtraKeysCornerRadius() {
        return getInt(TERMUX_APP.KEY_EXTRA_KEYS_CORNER_RADIUS, TERMUX_APP.DEFAULT_VALUE_EXTRA_KEYS_CORNER_RADIUS);
    }

    public void setExtraKeysCornerRadius(int value) {
        setIntClamped(TERMUX_APP.KEY_EXTRA_KEYS_CORNER_RADIUS, value, TERMUX_APP.MIN_EXTRA_KEYS_CORNER_RADIUS, TERMUX_APP.MAX_EXTRA_KEYS_CORNER_RADIUS);
    }

    /* float (extra keys button margin in dp) - stored as int (value × 10) */

    public float getExtraKeysButtonMargin() {
        int stored = getInt(TERMUX_APP.KEY_EXTRA_KEYS_BUTTON_MARGIN, Math.round(TERMUX_APP.DEFAULT_VALUE_EXTRA_KEYS_BUTTON_MARGIN * 10f));
        return stored / 10f;
    }

    public void setExtraKeysButtonMargin(float value) {
        setGenericInt(TERMUX_APP.KEY_EXTRA_KEYS_BUTTON_MARGIN, Math.round(clampFloat(value, TERMUX_APP.MIN_EXTRA_KEYS_BUTTON_MARGIN, TERMUX_APP.MAX_EXTRA_KEYS_BUTTON_MARGIN) * 10f));
    }

    /* int (extra keys base font size in sp) */

    public int getExtraKeysFontSize() {
        return getInt(TERMUX_APP.KEY_EXTRA_KEYS_FONT_SIZE, TERMUX_APP.DEFAULT_VALUE_EXTRA_KEYS_FONT_SIZE);
    }

    public void setExtraKeysFontSize(int value) {
        setIntClamped(TERMUX_APP.KEY_EXTRA_KEYS_FONT_SIZE, value, TERMUX_APP.MIN_EXTRA_KEYS_FONT_SIZE, TERMUX_APP.MAX_EXTRA_KEYS_FONT_SIZE);
    }

    /* String (session shortcuts, raw "Ctrl+KEY" form) */

    public String getShortcutString(String key) {
        return getStringByKey(key);
    }

    public void setShortcutString(String key, String value) {
        setGenericString(key, value);
    }

    /* String */

    public boolean isBackKeyTheEscapeKey() {
        return TermuxPropertyConstants.IVALUE_BACK_KEY_BEHAVIOUR_ESCAPE.equals(getBackKeyBehaviour());
    }

    public String getBackKeyBehaviour() {
        return getString(TERMUX_APP.KEY_BACK_KEY_BEHAVIOUR, TERMUX_APP.DEFAULT_VALUE_BACK_KEY_BEHAVIOUR);
    }

    public void setBackKeyBehaviour(String value) {
        setGenericString(TERMUX_APP.KEY_BACK_KEY_BEHAVIOUR, value);
    }

    public String getDefaultWorkingDirectory() {
        String value = getString(TERMUX_APP.KEY_DEFAULT_WORKING_DIRECTORY, TERMUX_APP.DEFAULT_VALUE_DEFAULT_WORKING_DIRECTORY);
        // The compile-time default TERMUX_HOME_DIR_PATH points to /data/data/com.termux/files/home.
        // If the actual package name differs (e.g. com.termux.debug), resolve to the runtime path.
        String compileTimeHome = TermuxConstants.TERMUX_HOME_DIR_PATH;
        if (value.equals(compileTimeHome)) {
            String runtimeHome = mContext.getFilesDir().getAbsolutePath() + "/home";
            if (!runtimeHome.equals(compileTimeHome)) {
                return runtimeHome;
            }
        }
        return value;
    }

    public void setDefaultWorkingDirectory(String value) {
        setGenericString(TERMUX_APP.KEY_DEFAULT_WORKING_DIRECTORY, value);
    }

    public String getExtraKeys() {
        return getString(TERMUX_APP.KEY_EXTRA_KEYS, TERMUX_APP.DEFAULT_VALUE_EXTRA_KEYS);
    }

    public void setExtraKeys(String value) {
        setGenericString(TERMUX_APP.KEY_EXTRA_KEYS, value);
    }

    /**
     * Get the {@code extra-keys-session} property: named extra-keys profiles, each with session
     * name prefixes that auto-activate its layout. Returns {@code null} when unset or empty.
     */
    public String getExtraKeysSession() {
        String value = getStringByKey(TERMUX_APP.KEY_EXTRA_KEYS_SESSION);
        return (value == null || value.isEmpty()) ? null : value;
    }

    public void setExtraKeysSession(String value) {
        setGenericString(TERMUX_APP.KEY_EXTRA_KEYS_SESSION, value);
    }

    public String getExtraKeysStyle() {
        return getString(TERMUX_APP.KEY_EXTRA_KEYS_STYLE, TERMUX_APP.DEFAULT_VALUE_EXTRA_KEYS_STYLE);
    }

    public void setExtraKeysStyle(String value) {
        setGenericString(TERMUX_APP.KEY_EXTRA_KEYS_STYLE, value);
    }

    public String getExtraKeysSpecialButtonMode() {
        return getString(TERMUX_APP.KEY_EXTRA_KEYS_SPECIAL_BUTTON_MODE, TERMUX_APP.DEFAULT_VALUE_EXTRA_KEYS_SPECIAL_BUTTON_MODE);
    }

    public void setExtraKeysSpecialButtonMode(String value) {
        setGenericString(TERMUX_APP.KEY_EXTRA_KEYS_SPECIAL_BUTTON_MODE, value);
    }

    public String getNightMode() {
        return getString(TERMUX_APP.KEY_NIGHT_MODE, TERMUX_APP.DEFAULT_VALUE_NIGHT_MODE);
    }

    public void setNightMode(String value) {
        setGenericString(TERMUX_APP.KEY_NIGHT_MODE, value);
    }

    public boolean shouldEnableDisableSoftKeyboardOnToggle() {
        return TermuxPropertyConstants.IVALUE_SOFT_KEYBOARD_TOGGLE_BEHAVIOUR_ENABLE_DISABLE.equals(getSoftKeyboardToggleBehaviour());
    }

    public String getSoftKeyboardToggleBehaviour() {
        return getString(TERMUX_APP.KEY_SOFT_KEYBOARD_TOGGLE_BEHAVIOUR, TERMUX_APP.DEFAULT_VALUE_SOFT_KEYBOARD_TOGGLE_BEHAVIOUR);
    }

    public void setSoftKeyboardToggleBehaviour(String value) {
        setGenericString(TERMUX_APP.KEY_SOFT_KEYBOARD_TOGGLE_BEHAVIOUR, value);
    }

    public boolean areVirtualVolumeKeysDisabled() {
        return TermuxPropertyConstants.IVALUE_VOLUME_KEY_BEHAVIOUR_VOLUME.equals(getVolumeKeysBehaviour());
    }

    public String getVolumeKeysBehaviour() {
        return getString(TERMUX_APP.KEY_VOLUME_KEYS_BEHAVIOUR, TERMUX_APP.DEFAULT_VALUE_VOLUME_KEYS_BEHAVIOUR);
    }

    public void setVolumeKeysBehaviour(String value) {
        setGenericString(TERMUX_APP.KEY_VOLUME_KEYS_BEHAVIOUR, value);
    }

    /* Generic key based accessors used by the properties facade. */

    public boolean getBooleanByKey(String key, boolean def) {
        return SharedPreferenceUtils.getBoolean(mSharedPreferences, key, def);
    }

    public String getStringByKey(String key) {
        return SharedPreferenceUtils.getString(mSharedPreferences, key, null, true);
    }

    public boolean isKeyPresentByKey(String key) {
        return SharedPreferenceUtils.isKeyPresent(mSharedPreferences, key);
    }

    public void setGenericBoolean(String key, boolean value) {
        SharedPreferenceUtils.setBoolean(mSharedPreferences, key, value, false);
    }

    public void setGenericInt(String key, int value) {
        SharedPreferenceUtils.setInt(mSharedPreferences, key, value, false);
    }

    public void setGenericFloat(String key, float value) {
        SharedPreferenceUtils.setFloat(mSharedPreferences, key, value, false);
    }

    public void setGenericString(String key, String value) {
        SharedPreferenceUtils.setString(mSharedPreferences, key, value, false);
    }

}
