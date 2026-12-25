package com.termux.app.terminal.ui;

import com.termux.app.TermuxAppConstants;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;

import androidx.annotation.NonNull;

import com.termux.app.TermuxActivity;
import com.termux.shared.receiver.SafeBroadcastReceiver;
import com.termux.shared.termux.TermuxConstants.TERMUX_APP.TERMUX_ACTIVITY;
import com.termux.shared.termux.crash.TermuxCrashUtils;

import java.lang.ref.WeakReference;

public class TermuxActivityBroadcastManager {

    private static final String LOG_TAG = "TermuxActivity";

    /**
     * The input panel was switched between the two arrangements: floating over the terminal, or
     * taking the extra-keys panel's place with the terminal resized for it.
     */
    /**
     * The input panel's extra paste/attach/history buttons were switched on or off; off restores
     * the toggle button's swipes.
     */
    /** Input-panel auto-complete settings changed; re-read them without recreating the activity. */
    /**
     * A terminal font size was changed outside the activity (any Display font-size slider).
     *
     * <p>A dedicated action rather than a styling reload: {@code ACTION_RELOAD_STYLE} would run a
     * full property reload, an extra-keys rebuild and a colour-scheme re-apply just to carry one
     * number across, and the terminal only has to re-apply the size to the pages it keeps bound.
     * The overview is refreshed too because its OFF position follows the effective terminal size.
     */

    private final Activity mActivity;
    private final BroadcastReceiver mReceiver;

    public TermuxActivityBroadcastManager(Activity activity) {
        mActivity = activity;
        mReceiver = new TermuxActivityBroadcastReceiver(activity);
    }

    public void register() {
        mActivity.registerReceiver(mReceiver, createIntentFilter());
    }

    public void unregister() {
        mActivity.unregisterReceiver(mReceiver);
    }

    /** Send an app-scoped broadcast to live TermuxActivity receivers. */
    public static void sendAppBroadcast(@NonNull Context context, @NonNull String action) {
        Intent intent = new Intent(action);
        intent.setPackage(context.getPackageName());
        context.sendBroadcast(intent);
    }

    /**
     * Ask a live {@link TermuxActivity} to re-apply the terminal font size in force for its current
     * orientation to every page its pager keeps bound, and to refresh an open session overview.
     *
     * <p>Sent by every Display font-size slider. Loss-free by design: if no activity is alive the
     * broadcast is simply not received, and the pages pick the size up from the preferences the
     * next time they are bound — which is also what happens after an activity recreate.
     */
    public static void notifyFontSizeChanged(@NonNull Context context) {
        sendAppBroadcast(context, TermuxAppConstants.Broadcasts.FONT_SIZE_CHANGED);
    }

    public static void notifyAutoCompleteSettingsChanged(@NonNull Context context) {
        sendAppBroadcast(context, TermuxAppConstants.Broadcasts.AUTOCOMPLETE_SETTINGS_CHANGED);
    }

    public static void notifyOsc133FiltersChanged(@NonNull Context context) {
        sendAppBroadcast(context, TermuxAppConstants.Broadcasts.OSC133_FILTERS_CHANGED);
    }

    public IntentFilter createIntentFilter() {
        IntentFilter intentFilter = new IntentFilter();
        // A window that stayed visible behind the keyguard does not stop, so its resume alone
        // would miss the unlock and leave the transient strip hidden.
        intentFilter.addAction(Intent.ACTION_USER_PRESENT);
        intentFilter.addAction(TERMUX_ACTIVITY.ACTION_NOTIFY_APP_CRASH);
        intentFilter.addAction(TERMUX_ACTIVITY.ACTION_RELOAD_STYLE);
        intentFilter.addAction(TERMUX_ACTIVITY.ACTION_REQUEST_PERMISSIONS);
        intentFilter.addAction(TermuxAppConstants.Broadcasts.TEXT_INPUT_VISIBILITY_CHANGED);
        intentFilter.addAction(
                TermuxAppConstants.Broadcasts.TEXT_INPUT_TOGGLE_BUTTON_ENABLED_CHANGED);
        intentFilter.addAction(TermuxAppConstants.Broadcasts.TEXT_INPUT_OVER_TERMINAL_CHANGED);
        intentFilter.addAction(TermuxAppConstants.Broadcasts.INPUT_PANEL_QUICK_ACTIONS_CHANGED);
        intentFilter.addAction(TermuxAppConstants.Broadcasts.AUTOCOMPLETE_SETTINGS_CHANGED);
        intentFilter.addAction(TermuxAppConstants.Broadcasts.TAB_PANEL_POSITION_CHANGED);
        intentFilter.addAction(TermuxAppConstants.Broadcasts.TAB_PANEL_OVER_TERMINAL_CHANGED);
        intentFilter.addAction(TermuxAppConstants.Broadcasts.TAB_HEIGHT_MODE_CHANGED);
        intentFilter.addAction(TermuxAppConstants.Broadcasts.TAB_STRIP_SCROLLS_PAGER_CHANGED);
        intentFilter.addAction(TermuxAppConstants.Broadcasts.FONT_SIZE_CHANGED);
        intentFilter.addAction(TermuxAppConstants.Broadcasts.OSC133_FILTERS_CHANGED);
        return intentFilter;
    }

    private static void fixTermuxActivityBroadcastReceiverIntent(Intent intent) {
        if (intent == null) {
            return;
        }

        String extraReloadStyle = intent.getStringExtra(TERMUX_ACTIVITY.EXTRA_RELOAD_STYLE);
        if ("storage".equals(extraReloadStyle)) {
            intent.removeExtra(TERMUX_ACTIVITY.EXTRA_RELOAD_STYLE);
            intent.setAction(TERMUX_ACTIVITY.ACTION_REQUEST_PERMISSIONS);
        }
    }

    private static class TermuxActivityBroadcastReceiver extends SafeBroadcastReceiver {

        private final WeakReference<Activity> mActivityRef;

        TermuxActivityBroadcastReceiver(Activity activity) {
            mActivityRef = new WeakReference<>(activity);
        }

        @Override
        protected void onReceiveNonNull(Context context, @NonNull Intent intent) {
            Activity activity = mActivityRef.get();
            if (!(activity instanceof TermuxActivity)) {
                return;
            }
            TermuxActivity termuxActivity = (TermuxActivity) activity;

            if (handleUiAction(termuxActivity, intent, intent.getAction())
                    || handleSettingsAction(termuxActivity, intent.getAction())) {
                return;
            }

            fixTermuxActivityBroadcastReceiverIntent(intent);
            handleCommandAction(context, termuxActivity, intent, intent.getAction());
        }

        private boolean handleUiAction(TermuxActivity termuxActivity, Intent intent,
                                       String action) {
            if (Intent.ACTION_USER_PRESENT.equals(action)) {
                termuxActivity.onScreenUnlocked();
                return true;
            }
            return handleTextInputAction(termuxActivity, intent, action);
        }

        private boolean handleTextInputAction(TermuxActivity termuxActivity, Intent intent,
                                              String action) {
            if (TermuxAppConstants.Broadcasts.TEXT_INPUT_VISIBILITY_CHANGED.equals(action)) {
                boolean visible = intent.getBooleanExtra("visible", true);
                termuxActivity.setTextInputVisible(visible);
                return true;
            }

            if (TermuxAppConstants.Broadcasts.TEXT_INPUT_TOGGLE_BUTTON_ENABLED_CHANGED
                    .equals(action)) {
                termuxActivity.updateToggleTextInputButtonIcon();
                return true;
            }

            if (TermuxAppConstants.Broadcasts.TEXT_INPUT_OVER_TERMINAL_CHANGED.equals(action)) {
                termuxActivity.applyTextInputPanelPlacement();
                return true;
            }

            if (TermuxAppConstants.Broadcasts.INPUT_PANEL_QUICK_ACTIONS_CHANGED.equals(action)) {
                termuxActivity.applyInputPanelQuickActionsPreference();
                return true;
            }

            if (TermuxAppConstants.Broadcasts.AUTOCOMPLETE_SETTINGS_CHANGED.equals(action)) {
                termuxActivity.reloadAutoCompletePreferences();
                return true;
            }

            return false;
        }

        private boolean handleSettingsAction(TermuxActivity termuxActivity, String action) {
            if (TermuxAppConstants.Broadcasts.TAB_PANEL_POSITION_CHANGED.equals(action)) {
                termuxActivity.applyTabPanelPosition();
                return true;
            }

            if (TermuxAppConstants.Broadcasts.TAB_PANEL_OVER_TERMINAL_CHANGED.equals(action)) {
                termuxActivity.applyTabPanelOverTerminalSetting();
                return true;
            }

            if (TermuxAppConstants.Broadcasts.TAB_HEIGHT_MODE_CHANGED.equals(action)) {
                termuxActivity.applyTabHeightMode();
                return true;
            }

            if (TermuxAppConstants.Broadcasts.TAB_STRIP_SCROLLS_PAGER_CHANGED.equals(action)) {
                termuxActivity.applyTabStripScrollsPagerSetting();
                return true;
            }

            if (TermuxAppConstants.Broadcasts.FONT_SIZE_CHANGED.equals(action)) {
                termuxActivity.applyTerminalFontSize();
                termuxActivity.applySessionOverviewFontSize();
                return true;
            }

            if (TermuxAppConstants.Broadcasts.OSC133_FILTERS_CHANGED.equals(action)) {
                termuxActivity.refreshOsc133Filters();
                return true;
            }

            return false;
        }

        private void handleCommandAction(Context context, TermuxActivity termuxActivity,
                                         Intent intent, String action) {
            if (TERMUX_ACTIVITY.ACTION_REQUEST_PERMISSIONS.equals(action)) {
                termuxActivity.requestStoragePermission(false);
                return;
            }

            if (TERMUX_ACTIVITY.ACTION_RELOAD_STYLE.equals(action)) {
                termuxActivity.reloadActivityStyling(intent.getBooleanExtra(TERMUX_ACTIVITY.EXTRA_RECREATE_ACTIVITY, false));
                return;
            }

            switch (action) {
                case TERMUX_ACTIVITY.ACTION_NOTIFY_APP_CRASH:
                    TermuxCrashUtils.notifyAppCrashFromCrashLogFile(context, LOG_TAG);
                    return;
                default:
            }
        }
    }
}
