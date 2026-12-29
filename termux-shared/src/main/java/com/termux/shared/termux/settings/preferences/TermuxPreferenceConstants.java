package com.termux.shared.termux.settings.preferences;

/*
 * Version: v0.18.0
 *
 * Changelog
 *
 * - 0.1.0 (2021-03-12)
 *      - Initial Release.
 *
 * - 0.2.0 (2021-03-13)
 *      - Added `KEY_LOG_LEVEL` and `KEY_TERMINAL_VIEW_LOGGING_ENABLED`.
 *
 * - 0.3.0 (2021-03-16)
 *      - Changed to per app scoping of variables so that the same file can store all constants of
 *          Termux app and its plugins. This will allow {@link com.termux.app.TermuxSettings} to
 *          manage preferences of plugins as well if they don't have launcher activity themselves
 *          and also allow plugin apps to make changes to preferences from background.
 *      - Added following to `TERMUX_TASKER_APP`:
 *           `KEY_LOG_LEVEL`.
 *
 * - 0.4.0 (2021-03-13)
 *      - Added following to `TERMUX_APP`:
 *          `KEY_PLUGIN_ERROR_NOTIFICATIONS_ENABLED` and `DEFAULT_VALUE_PLUGIN_ERROR_NOTIFICATIONS_ENABLED`.
 *
 * - 0.5.0 (2021-03-24)
 *      - Added following to `TERMUX_APP`:
 *          `KEY_LAST_NOTIFICATION_ID` and `DEFAULT_VALUE_KEY_LAST_NOTIFICATION_ID`.
 *
 * - 0.6.0 (2021-03-24)
 *      - Change `DEFAULT_VALUE_KEEP_SCREEN_ON` value to `false` in `TERMUX_APP`.
 *
 * - 0.7.0 (2021-03-27)
 *      - Added following to `TERMUX_APP`:
 *          `KEY_SOFT_KEYBOARD_ENABLED` and `DEFAULT_VALUE_KEY_SOFT_KEYBOARD_ENABLED`.
 *
 * - 0.8.0 (2021-04-06)
 *      - Added following to `TERMUX_APP`:
 *          `KEY_CRASH_REPORT_NOTIFICATIONS_ENABLED` and `DEFAULT_VALUE_CRASH_REPORT_NOTIFICATIONS_ENABLED`.
 *
 * - 0.9.0 (2021-04-07)
 *      - Updated javadocs.
 *
 * - 0.10.0 (2021-05-12)
 *      - Added following to `TERMUX_APP`:
 *          `KEY_SOFT_KEYBOARD_ENABLED_ONLY_IF_NO_HARDWARE` and `DEFAULT_VALUE_KEY_SOFT_KEYBOARD_ENABLED_ONLY_IF_NO_HARDWARE`.
 *
 * - 0.11.0 (2021-07-08)
 *      - Added following to `TERMUX_APP`:
 *          `KEY_DISABLE_TERMINAL_MARGIN_ADJUSTMENT`.
 *
 * - 0.12.0 (2021-08-27)
 *      - Added `TERMUX_API_APP.KEY_LOG_LEVEL`, `TERMUX_BOOT_APP.KEY_LOG_LEVEL`,
 *          `TERMUX_FLOAT_APP.KEY_LOG_LEVEL`, `TERMUX_STYLING_APP.KEY_LOG_LEVEL`,
 *          `TERMUX_Widget_APP.KEY_LOG_LEVEL`.
 *
 * - 0.13.0 (2021-09-02)
 *      - Added following to `TERMUX_FLOAT_APP`:
 *          `KEY_WINDOW_X`, `KEY_WINDOW_Y`, `KEY_WINDOW_WIDTH`, `KEY_WINDOW_HEIGHT`, `KEY_FONTSIZE`,
 *          `KEY_TERMINAL_VIEW_KEY_LOGGING_ENABLED`.
 *
 * - 0.14.0 (2021-09-04)
 *      - Added `TERMUX_WIDGET_APP.KEY_TOKEN`.
 *
 * - 0.15.0 (2021-09-05)
 *      - Added following to `TERMUX_TASKER_APP`:
 *          `KEY_LAST_PENDING_INTENT_REQUEST_CODE` and `DEFAULT_VALUE_KEY_LAST_PENDING_INTENT_REQUEST_CODE`.
 *
 * - 0.16.0 (2022-06-11)
 *      - Added following to `TERMUX_APP`:
 *          `KEY_APP_SHELL_NUMBER_SINCE_BOOT` and `KEY_TERMINAL_SESSION_NUMBER_SINCE_BOOT`.
 *
 * - 0.17.0 (2026-11-24)
 *      - Added following to `TERMUX_APP`:
 *          `KEY_SESSION_OVERVIEW_PREVIEW_FPS`, `DEFAULT_VALUE_SESSION_OVERVIEW_PREVIEW_FPS`,
 *          `MIN_SESSION_OVERVIEW_PREVIEW_FPS` and `MAX_SESSION_OVERVIEW_PREVIEW_FPS`.
 *          A value of `0` disables the throttle; `1..20` caps preview passes per second.
 *
 * - 0.18.0 (2026-12-01)
 *      - Added following to `TERMUX_APP`:
 *          `KEY_FONTSIZE_LANDSCAPE`, `DEFAULT_VALUE_KEY_FONTSIZE_LANDSCAPE`,
 *          `KEY_FONTSIZE_OVERVIEW` and `DEFAULT_VALUE_KEY_FONTSIZE_OVERVIEW`.
 *          A value of `0` disables the override: landscape follows the base font size, while
 *          session-overview previews follow the effective terminal size.
 */

import com.termux.shared.shell.command.ExecutionCommand;
import com.termux.shared.termux.settings.properties.TermuxPropertyConstants;

/**
 * A class that defines shared constants of the SharedPreferences used by Termux app and its plugins.
 * This class will be hosted by termux-shared lib and should be imported by other termux plugin
 * apps as is instead of copying constants to random classes. The 3rd party apps can also import
 * it for interacting with termux apps. If changes are made to this file, increment the version number
 * and add an entry in the Changelog section above.
 */
public final class TermuxPreferenceConstants {

    /**
     * Termux app constants.
     */
    public static final class TERMUX_APP {

        /**
         * Defines the key for whether the legacy {@code ~/.termux/termux.properties} file has
         * already been imported into the SharedPreferences.
         *
         * <p>The migration is a one time operation and this flag is how "already done" is
         * recorded. The legacy file is deliberately left untouched - older builds renamed it to
         * {@code termux.properties.migrated}, which threw away the only copy of settings that
         * were still being written to that file (notably the colour scheme).
         */
        public static final String KEY_TERMUX_PROPERTIES_MIGRATED = "termux_properties_migrated";
        public static final boolean DEFAULT_VALUE_TERMUX_PROPERTIES_MIGRATED = false;

        /**
         * Defines the key for whether to show terminal toolbar containing extra keys and text input field.
         */
        public static final String KEY_SHOW_TERMINAL_TOOLBAR = "show_extra_keys";
        public static final boolean DEFAULT_VALUE_SHOW_TERMINAL_TOOLBAR = true;

        /**
         * Defines the key for whether sending text from the text input field also appends a
         * carriage return ("Enter") to submit the line, instead of writing the raw text only.
         */
        public static final String KEY_TEXT_INPUT_APPEND_ENTER = "text_input_append_enter";
        public static final boolean DEFAULT_VALUE_TEXT_INPUT_APPEND_ENTER = true;

        /**
         * Defines the key for how the input panel is placed: <b>true</b> — it floats over the
         * terminal, as a strip of its own drawn on top of the terminal's bottom rows and above the
         * extra-keys panel, at the resting size of the button that opens it and growing upwards
         * with the text; <b>false</b> — it takes the extra keys' place in their strip, and the
         * terminal is resized to make room for it. On by default: the overlay keeps the terminal
         * from resizing when the panel opens.
         */
        public static final String KEY_TEXT_INPUT_OVER_TERMINAL = "text-input-over-terminal";
        public static final boolean DEFAULT_VALUE_TEXT_INPUT_OVER_TERMINAL = true;

        /**
         * Defines the key for whether the open input panel shows extra paste, attach and history
         * buttons. When off, the toggle button's swipes still provide those actions.
         */
        public static final String KEY_INPUT_PANEL_QUICK_ACTIONS = "input-panel-quick-actions";
        public static final boolean DEFAULT_VALUE_INPUT_PANEL_QUICK_ACTIONS = true;

        /**
         * Defines the key for what should happen after sending a message from the text
         * input field (e.g. by pressing Enter on the keyboard). It is a single choice
         * that replaces the previously separate "hide input panel" and "hide keyboard"
         * toggles.
         * Allowed values are the {@code TEXT_INPUT_ACTION_ON_SEND_*} constants:
         * <ul>
         *   <li>{@code "none"} — do nothing, keep the panel and keyboard as-is.</li>
         *   <li>{@code "hide_panel"} — hide the input panel and move focus to the terminal.</li>
         *   <li>{@code "hide_keyboard"} — hide the soft keyboard; the input panel is
         *       hidden automatically as part of this.</li>
         * </ul>
         */
        public static final String KEY_TEXT_INPUT_ACTION_ON_SEND = "text_input_action_on_send";
        public static final String DEFAULT_VALUE_TEXT_INPUT_ACTION_ON_SEND = TERMUX_APP.TEXT_INPUT_ACTION_ON_SEND_HIDE_KEYBOARD;

        public static final String TEXT_INPUT_ACTION_ON_SEND_NONE = "none";
        public static final String TEXT_INPUT_ACTION_ON_SEND_HIDE_PANEL = "hide_panel";
        public static final String TEXT_INPUT_ACTION_ON_SEND_HIDE_KEYBOARD = "hide_keyboard";

        /**
         * Defines the key for whether the soft keyboard will be enabled, for cases where users want
         * to use a hardware keyboard instead.
         */
        public static final String KEY_SOFT_KEYBOARD_ENABLED = "soft_keyboard_enabled";
        public static final boolean DEFAULT_VALUE_KEY_SOFT_KEYBOARD_ENABLED = true;

        /**
         * Defines the key for whether switching tabs changes the soft keyboard state to match
         * the per-session remembered state of the target session (true), or leaves the
         * keyboard exactly as it currently is (false). When false, switching to a tab whose
         * input panel was open while the keyboard is hidden closes that panel instead of
         * opening it without a keyboard.
         */
        public static final String KEY_KEYBOARD_STATE_FOLLOW_TAB_SWITCH = "keyboard_state_follow_tab_switch";
        public static final boolean DEFAULT_VALUE_KEYBOARD_STATE_FOLLOW_TAB_SWITCH = false;

        /**
         * Defines the key for whether a double tap opens the soft keyboard, for applications that
         * consume a single tap as a mouse click. Off by default; single taps are still delivered
         * immediately, and the keyboard is shown after the second tap's action.
         */
        public static final String KEY_DOUBLE_TAP_TERMINAL_OPENS_KEYBOARD = "double_tap_terminal_opens_keyboard";
        public static final boolean DEFAULT_VALUE_DOUBLE_TAP_TERMINAL_OPENS_KEYBOARD = false;

        /**
         * Defines the key for whether the soft keyboard will be enabled only if no hardware keyboard
         * attached, for cases where users want to use a hardware keyboard instead.
         */
        public static final String KEY_SOFT_KEYBOARD_ENABLED_ONLY_IF_NO_HARDWARE = "soft_keyboard_enabled_only_if_no_hardware";
        public static final boolean DEFAULT_VALUE_KEY_SOFT_KEYBOARD_ENABLED_ONLY_IF_NO_HARDWARE = false;

        /**
         * Defines the key for whether extra keys should be hidden when the soft keyboard is hidden
         * and shown when the soft keyboard is opened.
         */
        public static final String KEY_HIDE_EXTRA_KEYS_WITH_KEYBOARD = "hide_extra_keys_with_keyboard";
        public static final boolean DEFAULT_VALUE_HIDE_EXTRA_KEYS_WITH_KEYBOARD = true;

        /**
         * Defines the key for whether extra keys should always be shown in portrait orientation but
         * only while the soft keyboard is open in landscape orientation.
         */
        public static final String KEY_EXTRA_KEYS_KEYBOARD_LANDSCAPE = "extra_keys_keyboard_landscape";
        public static final boolean DEFAULT_VALUE_EXTRA_KEYS_KEYBOARD_LANDSCAPE = false;

        /**
         * Defines the key for the maximum number of auto-complete suggestions to show
         * in the text input popup, based on message history. Range 1-10, default 4.
         */
        public static final String KEY_SUGGESTIONS_MAX_COUNT = "suggestions_max_count";
        public static final int DEFAULT_VALUE_SUGGESTIONS_MAX_COUNT = 4;
        public static final int SUGGESTIONS_MAX_COUNT_MIN = 0;
        public static final int SUGGESTIONS_MAX_COUNT_MAX = 10;

        /**
         * Defines the key for whether to always keep screen on.
         */
        public static final String KEY_KEEP_SCREEN_ON = "screen_always_on";
        public static final boolean DEFAULT_VALUE_KEEP_SCREEN_ON = false;

        /**
         * Defines the key for font size of termux terminal view, in density-independent pixels.
         */
        public static final String KEY_FONTSIZE = "fontsize";

        /**
         * Defines the key for whether {@link #KEY_FONTSIZE} is stored in density-independent
         * pixels ({@code true}) rather than the legacy physical pixels ({@code false}).
         *
         * <p>Set by the one-time migration that runs when the preferences are constructed, so an
         * old pixel value is converted exactly once and is never mistaken for a dp value after a
         * restart.
         */
        public static final String KEY_FONTSIZE_IN_DP = "fontsize_in_dp";
        public static final boolean DEFAULT_VALUE_KEY_FONTSIZE_IN_DP = false;

        /**
         * Defines the key for the optional terminal font size used in landscape orientation, in
         * density-independent pixels. {@code 0} means "off": the landscape size follows
         * {@link #KEY_FONTSIZE}.
         */
        public static final String KEY_FONTSIZE_LANDSCAPE = "fontsize_landscape";
        public static final int DEFAULT_VALUE_KEY_FONTSIZE_LANDSCAPE = 0;

        /**
         * Defines the key for the optional terminal font size used inside the session overview,
         * in density-independent pixels. {@code 0} means "off": the overview previews follow the
         * effective terminal font size for the current orientation.
         */
        public static final String KEY_FONTSIZE_OVERVIEW = "fontsize_overview";
        public static final int DEFAULT_VALUE_KEY_FONTSIZE_OVERVIEW = 0;

        /**
         * Defines the key for current termux terminal session.
         */
        public static final String KEY_CURRENT_SESSION = "current_session";

        /**
         * Defines the key for current log level.
         */
        public static final String KEY_LOG_LEVEL = "log_level";

        /**
         * Defines the key for last used notification id.
         */
        public static final String KEY_LAST_NOTIFICATION_ID = "last_notification_id";
        public static final int DEFAULT_VALUE_KEY_LAST_NOTIFICATION_ID = 0;

        /**
         * The {@link ExecutionCommand.Runner#APP_SHELL} number after termux app process since boot.
         */
        public static final String KEY_APP_SHELL_NUMBER_SINCE_BOOT = "app_shell_number_since_boot";
        public static final int DEFAULT_VALUE_APP_SHELL_NUMBER_SINCE_BOOT = 0;

        /**
         * The {@link ExecutionCommand.Runner#TERMINAL_SESSION} number after termux app process since boot.
         */
        public static final String KEY_TERMINAL_SESSION_NUMBER_SINCE_BOOT = "terminal_session_number_since_boot";
        public static final int DEFAULT_VALUE_TERMINAL_SESSION_NUMBER_SINCE_BOOT = 0;

        /**
         * Defines the key for whether flashes and notifications for plugin errors are enabled or not.
         */
        public static final String KEY_PLUGIN_ERROR_NOTIFICATIONS_ENABLED = "plugin_error_notifications_enabled";
        public static final boolean DEFAULT_VALUE_PLUGIN_ERROR_NOTIFICATIONS_ENABLED = true;

        /**
         * Defines the key for whether notifications for crash reports are enabled or not.
         */
        public static final String KEY_CRASH_REPORT_NOTIFICATIONS_ENABLED = "crash_report_notifications_enabled";
        public static final boolean DEFAULT_VALUE_CRASH_REPORT_NOTIFICATIONS_ENABLED = true;

        /** Defines the key for whether a terminal notification may carry an inline reply field.
         * It types into a shell, and is the one part a program cannot ask for. */
        public static final String KEY_NOTIFICATION_INLINE_REPLY_ENABLED = "notification_inline_reply_enabled";
        public static final boolean DEFAULT_VALUE_NOTIFICATION_INLINE_REPLY_ENABLED = false;

        /** Defines the key for whether a notification arriving within
         * {@code TermuxTerminalNotificationDispatcher.DUPLICATE_WINDOW_MS} of the last one posted
         * is discarded. It throws notifications away. */
        public static final String KEY_NOTIFICATION_DEDUPLICATION_ENABLED = "notification_deduplication_enabled";
        public static final boolean DEFAULT_VALUE_NOTIFICATION_DEDUPLICATION_ENABLED = false;

        /** JSON list of title/body prefix rules that suppress terminal notifications. */
        public static final String KEY_NOTIFICATION_PREFIX_FILTERS = "notification_prefix_filters";
        public static final String DEFAULT_VALUE_NOTIFICATION_PREFIX_FILTERS = "[]";

        /**
         * JSON list of tab-name prefix rules that suppress OSC 133 notifications and/or the
         * OSC 133 tab status for matching tabs.
         */
        public static final String KEY_OSC133_PREFIX_FILTERS = "osc133_prefix_filters";
        public static final String DEFAULT_VALUE_OSC133_PREFIX_FILTERS = "[]";

        /** Whether vertical scrolling may use the heavy renderer scroll caches. */
        public static final String KEY_SCROLL_CACHE_ENABLED = "scroll_cache_enabled";
        public static final boolean DEFAULT_VALUE_SCROLL_CACHE_ENABLED = true;

        /**
         * Defines how a terminal notification (kitty OSC 99) is delivered: as an Android system
         * notification, as a system toast drawn over whatever is on screen, or ignored. No extra
         * permission is involved either way.
         *
         * <p>The toast's signal is not a setting of its own: it follows the existing bell
         * behaviour ({@link #KEY_BELL_BEHAVIOUR}).
         */
        public static final String KEY_NOTIFICATION_DELIVERY_MODE = "notification_delivery_mode";
        public static final String DEFAULT_VALUE_NOTIFICATION_DELIVERY_MODE = "notification";
        public static final String VALUE_NOTIFICATION_DELIVERY_MODE_NOTIFICATION = "notification";
        public static final String VALUE_NOTIFICATION_DELIVERY_MODE_TOAST = "toast";
        /** Drop the notification before any delivery work, parsing or alert. */
        public static final String VALUE_NOTIFICATION_DELIVERY_MODE_IGNORE = "ignore";

        /**
         * Same delivery choice for OSC 133 command completion notifications, kept separate from
         * OSC 99. Defaults to the toast so a finished command is announced unobtrusively.
         */
        public static final String KEY_NOTIFICATION_OSC133_DELIVERY_MODE = "notification_osc133_delivery_mode";
        public static final String DEFAULT_VALUE_NOTIFICATION_OSC133_DELIVERY_MODE = VALUE_NOTIFICATION_DELIVERY_MODE_TOAST;

        /**
         * Defines the key for the background transparency (alpha) of inactive panel elements
         * (bottom buttons, scrollbar thumb). Stored as an integer percentage 0–10, where 5 means
         * ~5% alpha (0x0D = ~13/255). Applied ONCE when the setting changes.
         */
        public static final String KEY_BUTTON_BG_INACTIVE_ALPHA = "button_bg_inactive_alpha";
        public static final int DEFAULT_BUTTON_BG_INACTIVE_ALPHA = 5;

        /**
         * Defines the key for the background transparency (alpha) of active / pressed panel
         * elements. Stored as an integer percentage 10–20, where 12 means ~12% alpha
         * (0x1F = ~31/255). Applied ONCE when the setting changes.
         */
        public static final String KEY_BUTTON_BG_ACTIVE_ALPHA = "button_bg_active_alpha";
        public static final int DEFAULT_BUTTON_BG_ACTIVE_ALPHA = 12;

        /* ###################################################################
         * Keys migrated from the ~/.termux/termux.properties file.
         * The string values intentionally match the legacy termux.properties keys
         * (see {@link TermuxPropertyConstants}) so that values can be migrated on
         * first launch.
         * ################################################################### */

        /* boolean */

        /** @see TermuxPropertyConstants#KEY_ALLOW_EXTERNAL_APPS legacy "allow-external-apps" */
        public static final String KEY_ALLOW_EXTERNAL_APPS = "allow-external-apps";
        public static final boolean DEFAULT_VALUE_ALLOW_EXTERNAL_APPS = false;

        public static final String KEY_DISABLE_FILE_SHARE_RECEIVER = "disable-file-share-receiver";
        public static final boolean DEFAULT_VALUE_DISABLE_FILE_SHARE_RECEIVER = false;

        public static final String KEY_DISABLE_FILE_VIEW_RECEIVER = "disable-file-view-receiver";
        public static final boolean DEFAULT_VALUE_DISABLE_FILE_VIEW_RECEIVER = false;

        public static final String KEY_DISABLE_HARDWARE_KEYBOARD_SHORTCUTS = "disable-hardware-keyboard-shortcuts";
        public static final boolean DEFAULT_VALUE_DISABLE_HARDWARE_KEYBOARD_SHORTCUTS = false;

        public static final String KEY_DISABLE_TERMINAL_SESSION_CHANGE_TOAST = "disable-terminal-session-change-toast";
        public static final boolean DEFAULT_VALUE_DISABLE_TERMINAL_SESSION_CHANGE_TOAST = false;

        public static final String KEY_ENFORCE_CHAR_BASED_INPUT = "enforce-char-based-input";
        public static final boolean DEFAULT_VALUE_ENFORCE_CHAR_BASED_INPUT = false;

        public static final String KEY_EXTRA_KEYS_TEXT_ALL_CAPS = "extra-keys-text-all-caps";
        public static final boolean DEFAULT_VALUE_EXTRA_KEYS_TEXT_ALL_CAPS = true;

        // Whether dynamic font size (based on column count and macro bind count) is enabled
        public static final String KEY_EXTRA_KEYS_DYNAMIC_FONT_SIZE = "extra-keys-dynamic-font-size";

        // Whether swipe-direction edge indicators are shown on extra keys
        public static final String KEY_EXTRA_KEYS_EDGE_INDICATORS = "extra-keys-edge-indicators";
        public static final boolean DEFAULT_VALUE_EXTRA_KEYS_EDGE_INDICATORS = true;

        /**
         * Whether the extra keys panel is folded into one or two rows when the window is wider than
         * it is tall (landscape). See {@code ExtraKeysCompaction} for the exact rules.
         *
         * <p>The default is <em>device-dependent</em> — on for phones, off for tablets, the same
         * split {@link #KEY_EXTRA_KEYS_DYNAMIC_FONT_SIZE} uses — so it is computed by
         * {@code TermuxAppSharedPreferences.isExtraKeysCompactLandscapeEnabled(Context)}, which needs
         * a {@code Context} to measure the device.
         */
        public static final String KEY_EXTRA_KEYS_COMPACT_LANDSCAPE = "extra-keys-compact-landscape";

        /**
         * Order of keys inside a folded row: {@code "rows"} (element by element of the first row,
         * then of the second, …) or {@code "columns"} (top to bottom inside a column, then the next
         * column). The latter keeps the keys of one stored column next to each other, which reads
         * most like the keyboard the stored layout was written for.
         */
        public static final String KEY_EXTRA_KEYS_COMPACT_MODE = "extra-keys-compact-mode";
        public static final String DEFAULT_VALUE_EXTRA_KEYS_COMPACT_MODE = "columns";

        public static final String KEY_HIDE_SOFT_KEYBOARD_ON_STARTUP = "hide-soft-keyboard-on-startup";
        public static final boolean DEFAULT_VALUE_HIDE_SOFT_KEYBOARD_ON_STARTUP = false;

        public static final String KEY_RUN_TERMUX_AM_SOCKET_SERVER = "run-termux-am-socket-server";
        public static final boolean DEFAULT_VALUE_RUN_TERMUX_AM_SOCKET_SERVER = false;

        public static final String KEY_TERMINAL_ONCLICK_URL_OPEN = "terminal-onclick-url-open";
        public static final boolean DEFAULT_VALUE_TERMINAL_ONCLICK_URL_OPEN = false;

        public static final String KEY_USE_CTRL_SPACE_WORKAROUND = "ctrl-space-workaround";
        public static final boolean DEFAULT_VALUE_USE_CTRL_SPACE_WORKAROUND = false;

        /** Legacy boolean key. Still read as a fallback (and written by {@code setFullScreen}) so
         *  existing installs and older callers keep working. */
        public static final String KEY_USE_FULLSCREEN = "fullscreen";
        public static final boolean DEFAULT_VALUE_USE_FULLSCREEN = false;

        /**
         * Fullscreen mode:
         * <ul>
         *   <li>{@link #FULLSCREEN_MODE_OFF} — never hide the system bars;</li>
         *   <li>{@link #FULLSCREEN_MODE_LANDSCAPE} — hide them only while the window is landscape;</li>
         *   <li>{@link #FULLSCREEN_MODE_ON} — always hide them.</li>
         * </ul>
         * Supersedes {@link #KEY_USE_FULLSCREEN}; the boolean is only a fallback when no mode has
         * been picked yet.
         */
        public static final String KEY_FULLSCREEN_MODE = "fullscreen-mode";
        public static final String FULLSCREEN_MODE_OFF = "off";
        public static final String FULLSCREEN_MODE_LANDSCAPE = "landscape";
        public static final String FULLSCREEN_MODE_ON = "on";
        public static final String DEFAULT_VALUE_FULLSCREEN_MODE = FULLSCREEN_MODE_OFF;

        /**
         * Whether the terminal content, not just the window, may be laid out in the display cutout.
         * The window always takes the cutout — otherwise that strip is outside it and shows as a
         * black gap — so this only decides whether the content follows in, or is held clear of it
         * and leaves the terminal background there. Off by default: content under the cutout can be
         * hidden by the camera, and the background alone already removes the black gap.
         */
        public static final String KEY_EXTEND_INTO_CUTOUT = "extend-into-cutout";
        public static final boolean DEFAULT_VALUE_EXTEND_INTO_CUTOUT = false;

        /**
         * Whether the app moves itself into a bubble window when the user leaves it, and takes it
         * back down when they return. It changes what happens every time the user presses Home, so
         * it has to be asked for rather than discovered.
         */
        public static final String KEY_BUBBLE_ON_BACKGROUND = "bubble-on-background";
        public static final boolean DEFAULT_VALUE_BUBBLE_ON_BACKGROUND = false;

        /**
         * How tall the expanded bubble window is, as a percentage of the screen height.
         *
         * <p>100% is the ceiling: the platform hands out less than the whole screen regardless (it
         * keeps the insets, the bubble's pointer and its manage button), so more only overstates the
         * request. The floor is the user's call — 30% is a cramped terminal but a usable strip.
         *
         * <p>The default is device-dependent, see {@code getDefaultBubbleWindowHeightPercent(Context)}.
         */
        public static final String KEY_BUBBLE_WINDOW_HEIGHT_PERCENT = "bubble-window-height-percent";
        public static final int DEFAULT_VALUE_BUBBLE_WINDOW_HEIGHT_PERCENT_PHONE = 100;
        public static final int DEFAULT_VALUE_BUBBLE_WINDOW_HEIGHT_PERCENT_TABLET = 60;
        public static final int MIN_BUBBLE_WINDOW_HEIGHT_PERCENT = 30;
        public static final int MAX_BUBBLE_WINDOW_HEIGHT_PERCENT = 100;

        /* int */

        public static final String KEY_BELL_BEHAVIOUR = "bell-character";
        public static final int DEFAULT_VALUE_BELL_BEHAVIOUR = TermuxPropertyConstants.DEFAULT_IVALUE_BELL_BEHAVIOUR;

        public static final String KEY_EXTRA_KEYS_HAPTIC = "extra-keys-haptic";
        public static final int DEFAULT_VALUE_EXTRA_KEYS_HAPTIC = TermuxPropertyConstants.DEFAULT_IVALUE_EXTRA_KEYS_HAPTIC;

        public static final String KEY_DELETE_TMPDIR_FILES_OLDER_THAN_X_DAYS_ON_EXIT = "delete-tmpdir-files-older-than-x-days-on-exit";
        public static final int DEFAULT_VALUE_DELETE_TMPDIR_FILES_OLDER_THAN_X_DAYS_ON_EXIT = TermuxPropertyConstants.DEFAULT_IVALUE_DELETE_TMPDIR_FILES_OLDER_THAN_X_DAYS_ON_EXIT;
        public static final int MIN_DELETE_TMPDIR_FILES_OLDER_THAN_X_DAYS_ON_EXIT = TermuxPropertyConstants.IVALUE_DELETE_TMPDIR_FILES_OLDER_THAN_X_DAYS_ON_EXIT_MIN;
        public static final int MAX_DELETE_TMPDIR_FILES_OLDER_THAN_X_DAYS_ON_EXIT = TermuxPropertyConstants.IVALUE_DELETE_TMPDIR_FILES_OLDER_THAN_X_DAYS_ON_EXIT_MAX;

        public static final String KEY_TERMINAL_CURSOR_BLINK_RATE = "terminal-cursor-blink-rate";
        public static final int DEFAULT_VALUE_TERMINAL_CURSOR_BLINK_RATE = TermuxPropertyConstants.DEFAULT_IVALUE_TERMINAL_CURSOR_BLINK_RATE;
        public static final int MIN_TERMINAL_CURSOR_BLINK_RATE = TermuxPropertyConstants.IVALUE_TERMINAL_CURSOR_BLINK_RATE_MIN;
        public static final int MAX_TERMINAL_CURSOR_BLINK_RATE = TermuxPropertyConstants.IVALUE_TERMINAL_CURSOR_BLINK_RATE_MAX;

        public static final String KEY_TERMINAL_CURSOR_BLINK_ENABLED = "terminal-cursor-blink-enabled";
        public static final boolean DEFAULT_VALUE_TERMINAL_CURSOR_BLINK_ENABLED = TermuxPropertyConstants.DEFAULT_IVALUE_TERMINAL_CURSOR_BLINK_ENABLED;

        public static final String KEY_SCROLL_ON_NEW_OUTPUT = "scroll-on-new-output";
        public static final boolean DEFAULT_VALUE_SCROLL_ON_NEW_OUTPUT = false;

        /**
         * Maximum number of session-overview preview passes per second. A value of {@code 0}
         * means no limit (throttling is disabled); {@code 1..20} limits previews to that many
         * passes per second.
         */
        public static final String KEY_SESSION_OVERVIEW_PREVIEW_FPS = "session-overview-preview-fps";
        public static final int DEFAULT_VALUE_SESSION_OVERVIEW_PREVIEW_FPS = 5;
        public static final int MIN_SESSION_OVERVIEW_PREVIEW_FPS = 0;
        public static final int MAX_SESSION_OVERVIEW_PREVIEW_FPS = 20;

        /**
         * How strongly the selected session's overview card outline is tinted towards the
         * scheme's text colour. {@code 0} uses the same outline as every other card; {@code 100}
         * gives the active card the full highlight colour.
         */
        public static final String KEY_SESSION_OVERVIEW_ACTIVE_TERMINAL_HIGHLIGHT = "session-overview-active-terminal-highlight";
        public static final int DEFAULT_VALUE_SESSION_OVERVIEW_ACTIVE_TERMINAL_HIGHLIGHT = 50;
        public static final int MIN_SESSION_OVERVIEW_ACTIVE_TERMINAL_HIGHLIGHT = 0;
        public static final int MAX_SESSION_OVERVIEW_ACTIVE_TERMINAL_HIGHLIGHT = 100;

        public static final String KEY_TERMINAL_CURSOR_STYLE = "terminal-cursor-style";
        public static final int DEFAULT_VALUE_TERMINAL_CURSOR_STYLE = TermuxPropertyConstants.DEFAULT_IVALUE_TERMINAL_CURSOR_STYLE;

        public static final String KEY_TERMINAL_MARGIN_LEFT = "terminal-margin-left";
        public static final int DEFAULT_VALUE_TERMINAL_MARGIN_LEFT = TermuxPropertyConstants.DEFAULT_IVALUE_TERMINAL_MARGIN_LEFT;
        public static final int MIN_TERMINAL_MARGIN_LEFT = TermuxPropertyConstants.IVALUE_TERMINAL_MARGIN_LEFT_MIN;
        public static final int MAX_TERMINAL_MARGIN_LEFT = TermuxPropertyConstants.IVALUE_TERMINAL_MARGIN_LEFT_MAX;

        public static final String KEY_TERMINAL_MARGIN_TOP = "terminal-margin-top";
        public static final int DEFAULT_VALUE_TERMINAL_MARGIN_TOP = TermuxPropertyConstants.DEFAULT_IVALUE_TERMINAL_MARGIN_TOP;
        public static final int MIN_TERMINAL_MARGIN_TOP = TermuxPropertyConstants.IVALUE_TERMINAL_MARGIN_TOP_MIN;
        public static final int MAX_TERMINAL_MARGIN_TOP = TermuxPropertyConstants.IVALUE_TERMINAL_MARGIN_TOP_MAX;

        public static final String KEY_TERMINAL_MARGIN_RIGHT = "terminal-margin-right";
        public static final int DEFAULT_VALUE_TERMINAL_MARGIN_RIGHT = TermuxPropertyConstants.DEFAULT_IVALUE_TERMINAL_MARGIN_RIGHT;
        public static final int MIN_TERMINAL_MARGIN_RIGHT = TermuxPropertyConstants.IVALUE_TERMINAL_MARGIN_RIGHT_MIN;
        public static final int MAX_TERMINAL_MARGIN_RIGHT = TermuxPropertyConstants.IVALUE_TERMINAL_MARGIN_RIGHT_MAX;

        public static final String KEY_TERMINAL_MARGIN_BOTTOM = "terminal-margin-bottom";
        public static final int DEFAULT_VALUE_TERMINAL_MARGIN_BOTTOM = TermuxPropertyConstants.DEFAULT_IVALUE_TERMINAL_MARGIN_BOTTOM;
        public static final int MIN_TERMINAL_MARGIN_BOTTOM = TermuxPropertyConstants.IVALUE_TERMINAL_MARGIN_BOTTOM_MIN;
        public static final int MAX_TERMINAL_MARGIN_BOTTOM = TermuxPropertyConstants.IVALUE_TERMINAL_MARGIN_BOTTOM_MAX;

        public static final String KEY_TERMINAL_TRANSCRIPT_ROWS = "terminal-transcript-rows";
        public static final int DEFAULT_VALUE_TERMINAL_TRANSCRIPT_ROWS = TermuxPropertyConstants.DEFAULT_IVALUE_TERMINAL_TRANSCRIPT_ROWS;
        public static final int MIN_TERMINAL_TRANSCRIPT_ROWS = TermuxPropertyConstants.IVALUE_TERMINAL_TRANSCRIPT_ROWS_MIN;
        public static final int MAX_TERMINAL_TRANSCRIPT_ROWS = TermuxPropertyConstants.IVALUE_TERMINAL_TRANSCRIPT_ROWS_MAX;

        /**
         * How transparent the terminal background is, in percent. 0 disables the feature
         * entirely (opaque background, no wallpaper behind the terminal — the historical
         * behaviour); 50 is the maximum, i.e. a background alpha of 128.
         *
         * The value lives only in SharedPreferences (there is no termux.properties
         * counterpart), so MIN/MAX are declared right here.
         */
        public static final String KEY_TERMINAL_BACKGROUND_TRANSPARENCY = "terminal-background-transparency";
        public static final int DEFAULT_VALUE_TERMINAL_BACKGROUND_TRANSPARENCY = 0;
        public static final int MIN_TERMINAL_BACKGROUND_TRANSPARENCY = 0;
        public static final int MAX_TERMINAL_BACKGROUND_TRANSPARENCY = 50;

        /**
         * Whether the glyph grid is stretched over the whole terminal view instead of keeping its
         * natural cell size and leaving margins. On by default; the visual transform does not
         * change the pty grid size.
         */
        public static final String KEY_TERMINAL_STRETCH_GLYPH_GRID = "terminal-stretch-glyph-grid";
        public static final boolean DEFAULT_VALUE_TERMINAL_STRETCH_GLYPH_GRID = true;

        /**
         * What dragging the finger after a long press does:
         * {@link #VALUE_TERMINAL_LONG_PRESS_DRAG_ACTION_TEXT_SELECTION} selects terminal buffer
         * text, {@link #VALUE_TERMINAL_LONG_PRESS_DRAG_ACTION_MOUSE_TRACKING_SELECTION} moves the
         * cursor with the left button held inside mouse-tracking applications (and falls back to
         * terminal selection in normal terminal apps), and
         * {@link #VALUE_TERMINAL_LONG_PRESS_DRAG_ACTION_ARROW_KEYS} sends arrow keys. Defaults to
         * terminal text selection.
         */
        /**
         * Whether a long press selects the whole terminal line instead of the word under
         * the finger. Defaults to word selection.
         */
        public static final String KEY_TERMINAL_SELECT_LINE_ON_LONG_PRESS = "terminal-select-line-on-long-press";
        public static final boolean DEFAULT_VALUE_TERMINAL_SELECT_LINE_ON_LONG_PRESS = false;

        public static final String KEY_TERMINAL_LONG_PRESS_DRAG_ACTION = "terminal-long-press-drag-action";
        public static final String VALUE_TERMINAL_LONG_PRESS_DRAG_ACTION_TEXT_SELECTION = "text-selection";
        public static final String VALUE_TERMINAL_LONG_PRESS_DRAG_ACTION_MOUSE_TRACKING_SELECTION = "mouse-tracking-selection";
        public static final String VALUE_TERMINAL_LONG_PRESS_DRAG_ACTION_ARROW_KEYS = "arrow-keys";
        public static final String DEFAULT_VALUE_TERMINAL_LONG_PRESS_DRAG_ACTION =
            VALUE_TERMINAL_LONG_PRESS_DRAG_ACTION_TEXT_SELECTION;

        /**
         * When the OSC 133 command-location marks on the scrollbar track are shown:
         * {@link #VALUE_TERMINAL_SCROLLBAR_MARKS_MODE_ALWAYS} (always),
         * {@link #VALUE_TERMINAL_SCROLLBAR_MARKS_MODE_SCROLLING} (only while the scrollbar thumb
         * is being dragged), or {@link #VALUE_TERMINAL_SCROLLBAR_MARKS_MODE_HIDDEN} (never).
         * Defaults to always, matching the original behaviour.
         */
        public static final String KEY_TERMINAL_SCROLLBAR_MARKS_MODE = "terminal-scrollbar-marks-mode";
        public static final String VALUE_TERMINAL_SCROLLBAR_MARKS_MODE_ALWAYS = "always";
        public static final String VALUE_TERMINAL_SCROLLBAR_MARKS_MODE_SCROLLING = "scrolling";
        public static final String VALUE_TERMINAL_SCROLLBAR_MARKS_MODE_HIDDEN = "hidden";
        public static final String DEFAULT_VALUE_TERMINAL_SCROLLBAR_MARKS_MODE =
            VALUE_TERMINAL_SCROLLBAR_MARKS_MODE_ALWAYS;

        /**
         * Legacy boolean switches replaced by {@link #KEY_TERMINAL_LONG_PRESS_DRAG_ACTION}.
         * Kept only so existing users' choices can be migrated when the new mode is unset.
         */
        public static final String KEY_TERMINAL_LONG_PRESS_ARROW_GESTURE = "terminal-long-press-arrow-gesture";
        public static final boolean DEFAULT_VALUE_TERMINAL_LONG_PRESS_ARROW_GESTURE = false;

        /**
         * Distance in dp the finger must travel along the horizontal axis for the long-press
         * gesture to emit one horizontal arrow key.
         */
        public static final String KEY_TERMINAL_LONG_PRESS_ARROW_GESTURE_HORIZONTAL_STEP = "terminal-long-press-arrow-gesture-horizontal-step";
        public static final int DEFAULT_VALUE_TERMINAL_LONG_PRESS_ARROW_GESTURE_HORIZONTAL_STEP = 16;

        /**
         * Distance in dp the finger must travel along the vertical axis for the long-press
         * gesture to emit one vertical arrow key.
         */
        public static final String KEY_TERMINAL_LONG_PRESS_ARROW_GESTURE_VERTICAL_STEP = "terminal-long-press-arrow-gesture-vertical-step";
        public static final int DEFAULT_VALUE_TERMINAL_LONG_PRESS_ARROW_GESTURE_VERTICAL_STEP = 16;

        public static final int MIN_TERMINAL_LONG_PRESS_ARROW_GESTURE_STEP = 4;
        public static final int MAX_TERMINAL_LONG_PRESS_ARROW_GESTURE_STEP = 32;

        /**
         * Maximum velocity of terminal inertial scrolling, in dp/s. 8000 is the Android list
         * default from ViewConfiguration (the platform value); lower slows the fling, higher
         * speeds it up.
         */
        public static final String KEY_TERMINAL_FLING_VELOCITY_DP = "terminal-fling-velocity-dp";
        public static final int DEFAULT_VALUE_TERMINAL_FLING_VELOCITY_DP = 8000;
        public static final int MIN_TERMINAL_FLING_VELOCITY_DP = 5000;
        public static final int MAX_TERMINAL_FLING_VELOCITY_DP = 20000;
        public static final int STEP_TERMINAL_FLING_VELOCITY_DP = 1000;

        /**
         * Fling friction coefficient (inertia resistance) of terminal inertial scrolling, stored
         * in thousandths. The Android list default is 0.015 (15); 0 means no resistance at all.
         */
        public static final String KEY_TERMINAL_FLING_FRICTION_MILLI = "terminal-fling-friction-milli";
        public static final int DEFAULT_VALUE_TERMINAL_FLING_FRICTION_MILLI = 15;
        public static final int MIN_TERMINAL_FLING_FRICTION_MILLI = 0;
        public static final int MAX_TERMINAL_FLING_FRICTION_MILLI = 50;
        public static final int STEP_TERMINAL_FLING_FRICTION_MILLI = 1;

        /**
         * Whether hovering over a terminal card in the overview plays a soft haptic tick.
         */
        public static final String KEY_TERMINAL_HAPTIC_OVERVIEW_CARD_HOVER = "terminal-haptic-overview-card-hover";
        public static final boolean DEFAULT_VALUE_TERMINAL_HAPTIC_OVERVIEW_CARD_HOVER = true;

        /**
         * Whether crossing a scrollbar mark while dragging the thumb plays a soft haptic tick.
         */
        public static final String KEY_TERMINAL_HAPTIC_SCROLLBAR_MARK = "terminal-haptic-scrollbar-mark";
        public static final boolean DEFAULT_VALUE_TERMINAL_HAPTIC_SCROLLBAR_MARK = true;

        /**
         * Whether each arrow step from the long-press drag gesture plays a soft haptic tick.
         */
        public static final String KEY_TERMINAL_HAPTIC_LONG_PRESS_ARROW_STEP = "terminal-haptic-long-press-arrow-step";
        public static final boolean DEFAULT_VALUE_TERMINAL_HAPTIC_LONG_PRESS_ARROW_STEP = false;

        /**
         * Whether switching terminals by scrolling the coupled tab strip plays a soft haptic
         * tick, like crossing a mark on the scrollbar.
         */
        public static final String KEY_TERMINAL_HAPTIC_TAB_STRIP_SCROLL = "terminal-haptic-tab-strip-scroll";
        public static final boolean DEFAULT_VALUE_TERMINAL_HAPTIC_TAB_STRIP_SCROLL = true;

        /**
         * Where the OSC 9;4 progress bar is displayed outside the tab strip:
         * {@link #VALUE_OSC94_PROGRESS_DISPLAY_MODE_STATUS_BAR} (status bar when visible, terminal
         * top in fullscreen), {@link #VALUE_OSC94_PROGRESS_DISPLAY_MODE_TERMINAL_TOP} (always at
         * the top edge of the terminal), or {@link #VALUE_OSC94_PROGRESS_DISPLAY_MODE_TAB_ONLY}
         * (no separate progress bar; only the tab background shows progress). Defaults to the
         * status bar mode.
         */
        public static final String KEY_OSC94_PROGRESS_DISPLAY_MODE = "osc94-progress-display-mode";
        public static final String VALUE_OSC94_PROGRESS_DISPLAY_MODE_STATUS_BAR = "status-bar";
        public static final String VALUE_OSC94_PROGRESS_DISPLAY_MODE_TERMINAL_TOP = "terminal-top";
        public static final String VALUE_OSC94_PROGRESS_DISPLAY_MODE_TAB_ONLY = "tab-only";
        public static final String DEFAULT_VALUE_OSC94_PROGRESS_DISPLAY_MODE =
            VALUE_OSC94_PROGRESS_DISPLAY_MODE_STATUS_BAR;

        /**
         * Blur radius in pixels for the wallpaper behind-the-terminal system blur
         * ({@code FLAG_BLUR_BEHIND}). This single slider replaces the old on/off blur switch: a
         * radius of 0 disables the blur (sharp wallpaper) and any positive value enables it. Only
         * meaningful together with {@link #KEY_TERMINAL_BACKGROUND_TRANSPARENCY} &gt; 0 (with an
         * opaque background there is nothing behind the terminal to blur) and on Android 12+
         * ({@code FLAG_BLUR_BEHIND} exists at API 31; there is deliberately no custom blur
         * fallback, so the wallpaper simply stays sharp below that). AOSP discourages values above
         * 150px for a full-screen blur-behind on cost grounds. Persisted in SharedPreferences only
         * (no termux.properties counterpart), so MIN/MAX live here.
         */
        public static final String KEY_TERMINAL_BACKGROUND_BLUR_RADIUS = "terminal-background-blur-radius";
        public static final int DEFAULT_VALUE_TERMINAL_BACKGROUND_BLUR_RADIUS = 0;
        public static final int MIN_TERMINAL_BACKGROUND_BLUR_RADIUS = 0;
        public static final int MAX_TERMINAL_BACKGROUND_BLUR_RADIUS = 150;

        /* float */

        public static final String KEY_TERMINAL_TOOLBAR_HEIGHT_SCALE_FACTOR = "terminal-toolbar-height";
        public static final float DEFAULT_VALUE_TERMINAL_TOOLBAR_HEIGHT_SCALE_FACTOR = TermuxPropertyConstants.DEFAULT_IVALUE_TERMINAL_TOOLBAR_HEIGHT_SCALE_FACTOR;
        public static final float MIN_TERMINAL_TOOLBAR_HEIGHT_SCALE_FACTOR = TermuxPropertyConstants.IVALUE_TERMINAL_TOOLBAR_HEIGHT_SCALE_FACTOR_MIN;
        public static final float MAX_TERMINAL_TOOLBAR_HEIGHT_SCALE_FACTOR = TermuxPropertyConstants.IVALUE_TERMINAL_TOOLBAR_HEIGHT_SCALE_FACTOR_MAX;

        /* int (extra keys corner radius) */

        public static final String KEY_EXTRA_KEYS_CORNER_RADIUS = "extra-keys-corner-radius";
        public static final int DEFAULT_VALUE_EXTRA_KEYS_CORNER_RADIUS = TermuxPropertyConstants.DEFAULT_IVALUE_EXTRA_KEYS_CORNER_RADIUS;
        public static final int MIN_EXTRA_KEYS_CORNER_RADIUS = TermuxPropertyConstants.IVALUE_EXTRA_KEYS_CORNER_RADIUS_MIN;
        public static final int MAX_EXTRA_KEYS_CORNER_RADIUS = TermuxPropertyConstants.IVALUE_EXTRA_KEYS_CORNER_RADIUS_MAX;

        /* float (extra keys button margin in dp) */

        public static final String KEY_EXTRA_KEYS_BUTTON_MARGIN = "extra-keys-button-margin";
        public static final float DEFAULT_VALUE_EXTRA_KEYS_BUTTON_MARGIN = 2.0f;
        public static final float MIN_EXTRA_KEYS_BUTTON_MARGIN = 0.1f;
        public static final float MAX_EXTRA_KEYS_BUTTON_MARGIN = 4.0f;

        /* int (extra keys base font size in sp) */

        public static final String KEY_EXTRA_KEYS_FONT_SIZE = "extra-keys-font-size";
        public static final int DEFAULT_VALUE_EXTRA_KEYS_FONT_SIZE = 14;
        public static final int MIN_EXTRA_KEYS_FONT_SIZE = 12;
        public static final int MAX_EXTRA_KEYS_FONT_SIZE = 16;

        /* Integer (session shortcuts, may be null/0) */

        public static final String KEY_SHORTCUT_CREATE_SESSION = TermuxPropertyConstants.KEY_SHORTCUT_CREATE_SESSION;
        public static final String KEY_SHORTCUT_NEXT_SESSION = TermuxPropertyConstants.KEY_SHORTCUT_NEXT_SESSION;
        public static final String KEY_SHORTCUT_PREVIOUS_SESSION = TermuxPropertyConstants.KEY_SHORTCUT_PREVIOUS_SESSION;
        public static final String KEY_SHORTCUT_RENAME_SESSION = TermuxPropertyConstants.KEY_SHORTCUT_RENAME_SESSION;
        public static final String KEY_SHORTCUT_PREVIOUS_PROMPT = TermuxPropertyConstants.KEY_SHORTCUT_PREVIOUS_PROMPT;
        public static final String KEY_SHORTCUT_NEXT_PROMPT = TermuxPropertyConstants.KEY_SHORTCUT_NEXT_PROMPT;

        /* String */

        public static final String KEY_BACK_KEY_BEHAVIOUR = "back-key";
        public static final String DEFAULT_VALUE_BACK_KEY_BEHAVIOUR = TermuxPropertyConstants.DEFAULT_IVALUE_BACK_KEY_BEHAVIOUR;

        public static final String KEY_DEFAULT_WORKING_DIRECTORY = "default-working-directory";
        public static final String DEFAULT_VALUE_DEFAULT_WORKING_DIRECTORY = TermuxPropertyConstants.DEFAULT_IVALUE_DEFAULT_WORKING_DIRECTORY;

        public static final String KEY_EXTRA_KEYS = "extra-keys";
        public static final String DEFAULT_VALUE_EXTRA_KEYS = TermuxPropertyConstants.DEFAULT_IVALUE_EXTRA_KEYS;

        public static final String KEY_EXTRA_KEYS_SESSION = "extra-keys-session";

        public static final String KEY_EXTRA_KEYS_STYLE = "extra-keys-style";
        public static final String DEFAULT_VALUE_EXTRA_KEYS_STYLE = TermuxPropertyConstants.DEFAULT_IVALUE_EXTRA_KEYS_STYLE;

        public static final String KEY_EXTRA_KEYS_SPECIAL_BUTTON_MODE = "extra-keys-special-button-mode";
        public static final String DEFAULT_VALUE_EXTRA_KEYS_SPECIAL_BUTTON_MODE = TermuxPropertyConstants.DEFAULT_IVALUE_EXTRA_KEYS_SPECIAL_BUTTON_MODE;

        public static final String KEY_NIGHT_MODE = "night-mode";
        public static final String DEFAULT_VALUE_NIGHT_MODE = TermuxPropertyConstants.DEFAULT_IVALUE_NIGHT_MODE;

        public static final String KEY_SOFT_KEYBOARD_TOGGLE_BEHAVIOUR = "soft-keyboard-toggle-behaviour";
        public static final String DEFAULT_VALUE_SOFT_KEYBOARD_TOGGLE_BEHAVIOUR = TermuxPropertyConstants.DEFAULT_IVALUE_SOFT_KEYBOARD_TOGGLE_BEHAVIOUR;

        public static final String KEY_VOLUME_KEYS_BEHAVIOUR = "volume-keys";
        public static final String DEFAULT_VALUE_VOLUME_KEYS_BEHAVIOUR = TermuxPropertyConstants.DEFAULT_IVALUE_VOLUME_KEYS_BEHAVIOUR;

        public TERMUX_APP() {}
    }

    /**
     * Termux:API app constants.
     */
    public static final class TERMUX_API_APP {

        /**
         * Defines the key for current log level.
         */
        public static final String KEY_LOG_LEVEL = "log_level";

        /**
         * Defines the key for last used PendingIntent request code.
         */
        public static final String KEY_LAST_PENDING_INTENT_REQUEST_CODE = "last_pending_intent_request_code";
        public static final int DEFAULT_VALUE_KEY_LAST_PENDING_INTENT_REQUEST_CODE = 0;

        public TERMUX_API_APP() {}
    }

    /**
     * Termux:Float app constants.
     */
    public static final class TERMUX_FLOAT_APP {

        /** The float window x coordinate. */
        public static final String KEY_WINDOW_X = "window_x";

        /** The float window y coordinate. */
        public static final String KEY_WINDOW_Y = "window_y";

        /** The float window width. */
        public static final String KEY_WINDOW_WIDTH = "window_width";

        /** The float window height. */
        public static final String KEY_WINDOW_HEIGHT = "window_height";

        /**
         * Defines the key for font size of termux terminal view.
         */
        public static final String KEY_FONTSIZE = "fontsize";

        /**
         * Defines the key for current log level.
         */
        public static final String KEY_LOG_LEVEL = "log_level";

        /**
         * Defines the key for whether termux terminal view key logging is enabled or not
         */
        public static final String KEY_TERMINAL_VIEW_KEY_LOGGING_ENABLED = "terminal_view_key_logging_enabled";
        public static final boolean DEFAULT_VALUE_TERMINAL_VIEW_KEY_LOGGING_ENABLED = false;

        public TERMUX_FLOAT_APP() {}
    }

    /**
     * Termux:Tasker app constants.
     */
    public static final class TERMUX_TASKER_APP {

        /**
         * Defines the key for current log level.
         */
        public static final String KEY_LOG_LEVEL = "log_level";

        /**
         * Defines the key for last used PendingIntent request code.
         */
        public static final String KEY_LAST_PENDING_INTENT_REQUEST_CODE = "last_pending_intent_request_code";
        public static final int DEFAULT_VALUE_KEY_LAST_PENDING_INTENT_REQUEST_CODE = 0;

        public TERMUX_TASKER_APP() {}
    }

    /**
     * Termux:Widget app constants.
     */
    public static final class TERMUX_WIDGET_APP {

        /**
         * Defines the key for current log level.
         */
        public static final String KEY_LOG_LEVEL = "log_level";

        /**
         * Defines the key for current token for shortcuts.
         */
        public static final String KEY_TOKEN = "token";

        public TERMUX_WIDGET_APP() {}
    }

    public TermuxPreferenceConstants() {}
}
