package com.termux.app.fragments.settings;

import com.termux.app.TermuxAppConstants;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Bundle;

import androidx.annotation.Keep;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.preference.ListPreference;
import androidx.preference.Preference;
import androidx.preference.SeekBarPreference;
import androidx.preference.SwitchPreferenceCompat;

import com.termux.R;
import com.termux.app.TermuxActivity;
import com.termux.app.activities.SettingsActivity;
import com.termux.app.fragments.settings.termux.ScrollCacheFiltersDialogFragment;
import com.termux.app.bubble.TermuxBubbleManager;
import com.termux.app.terminal.overview.preview.SessionOverviewPreviewThrottle;
import com.termux.app.terminal.shared.TabPanelOverTerminalMode;
import com.termux.app.terminal.ui.TermuxActivityBroadcastManager;
import com.termux.shared.interact.ToastUtils;
import com.termux.shared.termux.extrakeys.ColorSchemeUtils;
import com.termux.shared.termux.settings.preferences.TermuxAppSharedPreferences;
import com.termux.shared.termux.settings.preferences.TermuxPreferenceConstants;
import com.termux.shared.theme.NightMode;

import android.text.InputType;
import android.widget.EditText;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * The single "Display" screen. Subsections:
 * Appearance (theme, colors and panel transparency), Tabs, Terminal, and Window.
 *
 * No global PreferenceDataStore is used — every persisted key is wired with an
 * explicit OnPreferenceChangeListener (and setPersistent(false) where needed) so
 * values land in the correct backing store (termux.properties / termux_prefs /
 * TermuxAppSharedPreferences) without relying on the framework's default persist.
 */
@Keep
public class DisplayPreferencesFragment extends TermuxPreferenceFragmentBase {

    /** The blur-radius slider. A radius of 0 disables the wallpaper blur; any positive value
     *  enables it. Kept as a field so the transparency slider can enable or disable it (blur is
     *  meaningless behind an opaque terminal background). */
    private SeekBarPreference mBlurRadiusPref;

    @Override
    public void onCreatePreferences(Bundle savedInstanceState, String rootKey) {
        Context context = getContext();
        if (context == null) {
            return;
        }

        setPreferencesFromResource(R.xml.termux_display_preferences, rootKey);

        // --- Theme ---
        final TermuxAppSharedPreferences prefs = TermuxAppSharedPreferences.build(context, true);

        configureColorSchemePreference("color_scheme_light", false);
        configureColorSchemePreference("color_scheme_dark", true);
        configureThemePreference(prefs);

        // --- Transparency ---
        configureTransparencyPreferences(context);

        configureOrientationPreference();
        configureFullscreenPreference(prefs);

        // --- Window: extend into the display cutout ---
        configureSwitch("extend-into-cutout", prefs != null && prefs.isExtendIntoCutout(),
            value -> { if (prefs != null) {
                prefs.setExtendIntoCutout(value);
            } }, true);

        // --- Window: bubble on background ---
        configureSwitch("bubble-on-background", prefs != null && prefs.isBubbleOnBackgroundEnabled(),
            value -> { if (prefs != null) {
                prefs.setBubbleOnBackgroundEnabled(value);
            } });
        configureBubbleOnBackgroundSupport();
        configureBubbleWindowHeightPreference(prefs);

        // --- Terminal appearance (moved from Terminal screen) ---
        configureTerminalAppearancePreferences(prefs);
        configureScrollCachePreferences(prefs);
        configureSessionOverviewPreviewThrottle(prefs);
        configureSessionOverviewActiveTerminalHighlight(prefs);

        configureTabPreferences();
    }

    private void configureThemePreference(@Nullable TermuxAppSharedPreferences prefs) {
        final ListPreference themePref = findPreference("theme_mode");
        if (themePref == null) {
            return;
        }
        themePref.setPersistent(false);
        String currentValue = prefs != null ? prefs.getNightMode() : "system";
        themePref.setValue(!android.text.TextUtils.isEmpty(currentValue) ? currentValue : "system");

        themePref.setOnPreferenceChangeListener((preference, newValue) -> {
            String val = (String) newValue;
            if (prefs != null) {
                prefs.setNightMode(val);
            }
            NightMode.setAppNightMode(val);
            Context ctx = getContext();
            if (ctx != null) {
                TermuxActivity.updateTermuxActivityStyling(ctx, true);
            }
            AppCompatActivity activity = (AppCompatActivity) getActivity();
            if (activity != null) {
                activity.recreate();
            }
            return true;
        });
    }

    private void configureTransparencyPreferences(@NonNull Context context) {
        SeekBarPreference inactiveSlider = findPreference("button_bg_inactive_alpha");
        if (inactiveSlider != null) {
            inactiveSlider.setMin(0);
            inactiveSlider.setMax(10);
        }
        SeekBarPreference activeSlider = findPreference("button_bg_active_alpha");
        if (activeSlider != null) {
            activeSlider.setMin(10);
            activeSlider.setMax(20);
        }
        wireSliderListener("button_bg_inactive_alpha", context);
        wireSliderListener("button_bg_active_alpha", context);
    }

    private void configureOrientationPreference() {
        // --- Window: screen orientation ---
        final ListPreference orientationPref = findPreference(TermuxAppConstants.Preferences.SCREEN_ORIENTATION);
        if (orientationPref == null) {
            return;
        }
        orientationPref.setPersistent(false);
        final SharedPreferences termuxPrefs = termuxPrefs();
        final boolean isTablet = requireContext().getResources()
                .getConfiguration().smallestScreenWidthDp >= 600;
        orientationPref.setValue(termuxPrefs.getString(
                TermuxAppConstants.Preferences.SCREEN_ORIENTATION,
                isTablet ? TermuxAppConstants.ScreenOrientation.SENSOR
                        : TermuxAppConstants.ScreenOrientation.PORTRAIT));
        orientationPref.setOnPreferenceChangeListener((preference, newValue) -> {
            termuxPrefs.edit().putString(TermuxAppConstants.Preferences.SCREEN_ORIENTATION, (String) newValue).apply();
            final androidx.fragment.app.FragmentActivity activity = getActivity();
            if (activity != null) {
                // Applied to the window this screen is drawn in — in the bubble that means no
                // preference, so the display is not rotated under it.
                TermuxActivity.applyScreenOrientation(activity);
            }
            return true;
        });
    }

    private void configureFullscreenPreference(@Nullable TermuxAppSharedPreferences prefs) {
        // --- Window: fullscreen ---
        final ListPreference fullScreenPref =
            findPreference(TermuxPreferenceConstants.TERMUX_APP.KEY_FULLSCREEN_MODE);
        if (fullScreenPref == null) {
            return;
        }
        fullScreenPref.setPersistent(false);
        fullScreenPref.setValue(prefs != null
            ? prefs.getFullScreenMode()
            : TermuxPreferenceConstants.TERMUX_APP.DEFAULT_VALUE_FULLSCREEN_MODE);
        fullScreenPref.setOnPreferenceChangeListener((preference, newValue) -> {
            if (prefs != null) {
                prefs.setFullScreenMode((String) newValue);
            }
            updateStyling();
            // The mode applies to this window too, which the terminal-only styling reload
            // does not reach.
            if (getActivity() instanceof SettingsActivity) {
                getActivity().recreate();
            }
            return true;
        });
    }

    private void configureTabPreferences() {
        // --- Tabs ---
        configureTabListPrefWithBroadcast(TermuxAppConstants.Preferences.TAB_PANEL_POSITION, "top", TermuxAppConstants.Broadcasts.TAB_PANEL_POSITION_CHANGED);
        configureTabPanelOverTerminalPreference();
        configureTabListPrefWithBroadcast(TermuxAppConstants.Preferences.TAB_HEIGHT_MODE,
            TermuxAppConstants.Preferences.TAB_HEIGHT_MODE_SINGLE,
            TermuxAppConstants.Broadcasts.TAB_HEIGHT_MODE_CHANGED);
        configureTermuxPrefsSwitch(TermuxAppConstants.Preferences.SWIPE_RIGHTMOST_NEW_TAB, true);
        configureTermuxPrefsSwitch(TermuxAppConstants.Preferences.TAB_STRIP_SCROLLS_PAGER, false,
            TermuxAppConstants.Broadcasts.TAB_STRIP_SCROLLS_PAGER_CHANGED);
        configureTermuxPrefsSwitch(TermuxAppConstants.Preferences.GESTURE_DIRECTORY_HISTORY_ENABLED, true);
        configureTermuxPrefsSwitch("restore_sessions", false);
        configureTermuxPrefsSwitch(TermuxAppConstants.Preferences.NEW_TAB_IN_ACTIVE_SESSION_DIRECTORY, false);
        configureDirectoryHistoryMaxPreference();
    }

    // Session-overview preferences

    private void configureSessionOverviewPreviewThrottle(@Nullable TermuxAppSharedPreferences prefs) {
        final SeekBarPreference pref = findPreference(
            TermuxPreferenceConstants.TERMUX_APP.KEY_SESSION_OVERVIEW_PREVIEW_FPS);
        if (pref == null) {
            return;
        }

        // Detach the framework store before touching min/max: setMin/setMax may clamp and
        // persist the current value, which must go through the explicit listener below.
        pref.setPersistent(false);
        pref.setMin(TermuxPreferenceConstants.TERMUX_APP.MIN_SESSION_OVERVIEW_PREVIEW_FPS);
        pref.setMax(TermuxPreferenceConstants.TERMUX_APP.MAX_SESSION_OVERVIEW_PREVIEW_FPS);
        pref.setSeekBarIncrement(1);

        final int fps = prefs != null
            ? prefs.getSessionOverviewPreviewFps()
            : TermuxPreferenceConstants.TERMUX_APP.DEFAULT_VALUE_SESSION_OVERVIEW_PREVIEW_FPS;
        // Slider value is the FPS: 0 means no limit, 1..20 are the supported rates.
        pref.setValue(SessionOverviewPreviewThrottle.clampFps(fps));

        pref.setOnPreferenceChangeListener((preference, newValue) -> {
            final int newFps = SessionOverviewPreviewThrottle.clampFps((Integer) newValue);
            if (prefs != null) {
                prefs.setSessionOverviewPreviewFps(newFps);
            }
            return true;
        });
    }

    /**
     * Outline highlight strength for the selected session's overview card. Read when the
     * overview is shown, so saving the value does not require an activity recreate.
     */
    private void configureSessionOverviewActiveTerminalHighlight(
        @Nullable TermuxAppSharedPreferences prefs) {
        final SeekBarPreference pref = findPreference(
            TermuxPreferenceConstants.TERMUX_APP.KEY_SESSION_OVERVIEW_ACTIVE_TERMINAL_HIGHLIGHT);
        if (pref == null) {
            return;
        }

        pref.setPersistent(false);
        pref.setMin(TermuxPreferenceConstants.TERMUX_APP
            .MIN_SESSION_OVERVIEW_ACTIVE_TERMINAL_HIGHLIGHT);
        pref.setMax(TermuxPreferenceConstants.TERMUX_APP
            .MAX_SESSION_OVERVIEW_ACTIVE_TERMINAL_HIGHLIGHT);
        pref.setValue(prefs != null
            ? prefs.getSessionOverviewActiveTerminalHighlight()
            : TermuxPreferenceConstants.TERMUX_APP
                .DEFAULT_VALUE_SESSION_OVERVIEW_ACTIVE_TERMINAL_HIGHLIGHT);

        pref.setOnPreferenceChangeListener((preference, newValue) -> {
            if (prefs != null) {
                prefs.setSessionOverviewActiveTerminalHighlight((Integer) newValue);
            }
            return true;
        });
    }

    // Terminal appearance

    private void configureScrollCachePreferences(@Nullable TermuxAppSharedPreferences prefs) {
        final Preference exceptionsPref = findPreference("scroll_cache_excluded_prefixes");
        if (exceptionsPref != null) {
            exceptionsPref.setPersistent(false);
            exceptionsPref.setOnPreferenceClickListener(preference -> {
                new ScrollCacheFiltersDialogFragment()
                    .show(getParentFragmentManager(), ScrollCacheFiltersDialogFragment.TAG);
                return true;
            });
        }

        final SwitchPreferenceCompat cacheSwitch = findPreference("scroll_cache_enabled");
        if (cacheSwitch == null) {
            return;
        }
        final boolean enabled = prefs == null
            ? TermuxPreferenceConstants.TERMUX_APP.DEFAULT_VALUE_SCROLL_CACHE_ENABLED
            : prefs.isScrollCacheEnabled(false);
        cacheSwitch.setPersistent(false);
        cacheSwitch.setChecked(enabled);
        if (exceptionsPref != null) {
            exceptionsPref.setEnabled(enabled);
        }
        cacheSwitch.setOnPreferenceChangeListener((preference, newValue) -> {
            final boolean value = (Boolean) newValue;
            if (prefs != null) {
                prefs.setScrollCacheEnabled(value);
            }
            if (exceptionsPref != null) {
                exceptionsPref.setEnabled(value);
            }
            return true;
        });
    }

    private void configureTerminalAppearancePreferences(TermuxAppSharedPreferences prefs) {
        configureIntEditDialog("terminal-transcript-rows",
            prefs.getTerminalTranscriptRows(),
            value -> prefs.setTerminalTranscriptRows(value),
            R.string.terminal_transcript_rows_title,
            TermuxPreferenceConstants.TERMUX_APP.MIN_TERMINAL_TRANSCRIPT_ROWS,
            TermuxPreferenceConstants.TERMUX_APP.MAX_TERMINAL_TRANSCRIPT_ROWS);

        final ListPreference cursorPref = findPreference("terminal-cursor-style");
        if (cursorPref != null) {
            cursorPref.setPersistent(false);
            cursorPref.setValue(cursorStyleToString(prefs.getTerminalCursorStyle()));
            cursorPref.setOnPreferenceChangeListener((preference, newValue) -> {
                prefs.setTerminalCursorStyle(stringToCursorStyle((String) newValue));
                updateStyling();
                return true;
            });
        }

        // --- Cursor blink enabled ---
        final SwitchPreferenceCompat blinkPref = findPreference("terminal-cursor-blink-enabled");
        if (blinkPref != null) {
            blinkPref.setPersistent(false);
            blinkPref.setChecked(prefs.getTerminalCursorBlinkEnabled());
            blinkPref.setOnPreferenceChangeListener((preference, newValue) -> {
                boolean enabled = (Boolean) newValue;
                prefs.setTerminalCursorBlinkEnabled(enabled);
                Preference ratePref = findPreference("terminal-cursor-blink-rate");
                if (ratePref != null) {
                    ratePref.setEnabled(enabled);
                }
                updateStyling();
                return true;
            });
        }

        configureIntEditDialog("terminal-cursor-blink-rate",
            prefs.getTerminalCursorBlinkRate(),
            value -> prefs.setTerminalCursorBlinkRate(value),
            R.string.terminal_cursor_blink_rate_title,
            TermuxPreferenceConstants.TERMUX_APP.MIN_TERMINAL_CURSOR_BLINK_RATE,
            TermuxPreferenceConstants.TERMUX_APP.MAX_TERMINAL_CURSOR_BLINK_RATE);

        // Sync initial rate pref enabled state
        Preference ratePref = findPreference("terminal-cursor-blink-rate");
        if (ratePref != null) {
            ratePref.setEnabled(prefs.getTerminalCursorBlinkEnabled());
        }

        configureSwitch(TermuxPreferenceConstants.TERMUX_APP.KEY_TERMINAL_STRETCH_GLYPH_GRID,
            prefs.isTerminalStretchGlyphGridEnabled(),
            prefs::setTerminalStretchGlyphGridEnabled);

        configureSwitch(
            TermuxPreferenceConstants.TERMUX_APP.KEY_TERMINAL_SELECT_LINE_ON_LONG_PRESS,
            prefs.isTerminalSelectLineOnLongPressEnabled(),
            prefs::setTerminalSelectLineOnLongPressEnabled);

        configureLongPressDragActionPreference(prefs);

        configureSeekBarInt(
            TermuxPreferenceConstants.TERMUX_APP.KEY_TERMINAL_LONG_PRESS_ARROW_GESTURE_HORIZONTAL_STEP,
            prefs.getTerminalLongPressArrowGestureHorizontalStepDp(),
            prefs::setTerminalLongPressArrowGestureHorizontalStepDp);

        configureSeekBarInt(
            TermuxPreferenceConstants.TERMUX_APP.KEY_TERMINAL_LONG_PRESS_ARROW_GESTURE_VERTICAL_STEP,
            prefs.getTerminalLongPressArrowGestureVerticalStepDp(),
            prefs::setTerminalLongPressArrowGestureVerticalStepDp);

        configureLongPressArrowStepDependencies(prefs);

        configureSeekBarInt("terminal-margin-left", prefs.getTerminalMarginLeft(),
            value -> prefs.setTerminalMarginLeft(value));

        configureSeekBarInt("terminal-margin-top", prefs.getTerminalMarginTop(),
            value -> prefs.setTerminalMarginTop(value));

        configureSeekBarInt("terminal-margin-right", prefs.getTerminalMarginRight(),
            value -> prefs.setTerminalMarginRight(value));

        configureSeekBarInt("terminal-margin-bottom", prefs.getTerminalMarginBottom(),
            value -> prefs.setTerminalMarginBottom(value));

        configureBackgroundTransparencySeekBar(prefs);
        configureBackgroundBlurRadiusSeekBar(prefs);
        updateBackgroundBlurPrefState(prefs);

        configureFontSizeSeekBar(prefs);
        configureLandscapeFontSizeSeekBar(prefs);
        configureOverviewFontSizeSeekBar(prefs);

        configureSwitch("scroll-on-new-output", prefs.isScrollOnNewOutputEnabled(),
            value -> prefs.setScrollOnNewOutputEnabled(value));
    }

    /**
     * Base font-size slider: the size used in portrait and the fallback when landscape has no
     * override. Same {@code fontsize} dp bounds as the pinch gesture, so the slider cannot reach a
     * size the gesture cannot. {@link TermuxAppSharedPreferences#FONT_SIZE_STEP} only affects
     * keyboard/DPAD stepping — a finger drag stays at full resolution so thumb and number cannot
     * desync. Deliberately <em>not</em> {@link #configureSeekBarInt}: that helper recreates the
     * activity on every value; here one broadcast is sent on finger release (default
     * {@code updatesContinuously = false}), not per frame.
     */
    private void configureFontSizeSeekBar(TermuxAppSharedPreferences prefs) {
        final SeekBarPreference pref = findPreference("terminal-font-size");
        if (pref == null) {
            return;
        }

        pref.setMin(prefs.getMinFontSize());
        pref.setMax(prefs.getMaxFontSize());
        pref.setSeekBarIncrement(TermuxAppSharedPreferences.FONT_SIZE_STEP);
        pref.setPersistent(false);
        pref.setValue(prefs.getFontSize());

        pref.setOnPreferenceChangeListener((preference, newValue) -> {
            prefs.setFontSize((Integer) newValue);
            TermuxActivityBroadcastManager.notifyFontSizeChanged(requireContext());
            return true;
        });
    }

    /**
     * Landscape font-size slider. Position {@code 0} is OFF and follows the base size; positions
     * {@code 1..N} map to the same dp range as the base slider. The preference stores the real dp
     * value (or {@code 0}), while {@link UnitSeekBarPreference#setValueOffset(int)} makes the label
     * show dp instead of the raw position.
     */
    private void configureLandscapeFontSizeSeekBar(TermuxAppSharedPreferences prefs) {
        final UnitSeekBarPreference pref = findPreference("terminal-font-size-landscape");
        if (pref == null) {
            return;
        }

        final int minFontSize = prefs.getMinFontSize();
        final int maxSliderValue = prefs.getMaxFontSize() - minFontSize + 1;

        pref.setPersistent(false);
        pref.setMin(0);
        pref.setMax(maxSliderValue);
        pref.setSeekBarIncrement(TermuxAppSharedPreferences.FONT_SIZE_STEP);
        pref.setValueOffset(minFontSize - 1);

        final int currentFontSize = prefs.getLandscapeFontSize();
        pref.setValue(currentFontSize == 0 ? 0 : currentFontSize - minFontSize + 1);

        pref.setOnPreferenceChangeListener((preference, newValue) -> {
            final int sliderValue = (Integer) newValue;
            final int fontSizeDp = sliderValue == 0 ? 0 : sliderValue + minFontSize - 1;
            prefs.setLandscapeFontSize(fontSizeDp);
            TermuxActivityBroadcastManager.notifyFontSizeChanged(requireContext());
            return true;
        });
    }

    /**
     * Session-overview font-size slider. Position {@code 0} is OFF and follows the effective
     * terminal size; positions {@code 1..N} map to the same dp range as the base slider. The
     * preference stores the real dp value (or {@code 0}), while
     * {@link UnitSeekBarPreference#setValueOffset(int)} makes the label show dp instead of the raw
     * position.
     */
    private void configureOverviewFontSizeSeekBar(TermuxAppSharedPreferences prefs) {
        final UnitSeekBarPreference pref = findPreference("terminal-font-size-overview");
        if (pref == null) {
            return;
        }

        final int minFontSize = prefs.getMinFontSize();
        final int maxSliderValue = prefs.getMaxFontSize() - minFontSize + 1;

        pref.setPersistent(false);
        pref.setMin(0);
        pref.setMax(maxSliderValue);
        pref.setSeekBarIncrement(TermuxAppSharedPreferences.FONT_SIZE_STEP);
        pref.setValueOffset(minFontSize - 1);

        final int currentFontSize = prefs.getOverviewFontSize();
        pref.setValue(currentFontSize == 0 ? 0 : currentFontSize - minFontSize + 1);

        pref.setOnPreferenceChangeListener((preference, newValue) -> {
            final int sliderValue = (Integer) newValue;
            final int fontSizeDp = sliderValue == 0 ? 0 : sliderValue + minFontSize - 1;
            prefs.setOverviewFontSize(fontSizeDp);
            TermuxActivityBroadcastManager.notifyFontSizeChanged(requireContext());
            return true;
        });
    }

    /**
     * One dialog row replacing the old arrow-gesture and mouse-tracking-selection switches. The
     * selected radio option is persisted on OK; the row summary and the arrow step sliders follow
     * the current value.
     */
    private void configureLongPressDragActionPreference(@NonNull TermuxAppSharedPreferences prefs) {
        final Preference pref = findPreference(
            TermuxPreferenceConstants.TERMUX_APP.KEY_TERMINAL_LONG_PRESS_DRAG_ACTION);
        if (pref == null) {
            return;
        }
        pref.setPersistent(false);
        pref.setSummary(longPressDragActionLabelRes(prefs.getTerminalLongPressDragAction()));

        pref.setOnPreferenceClickListener(preference -> {
            final Context ctx = getContext();
            if (ctx == null) {
                return true;
            }
            final String[] values = {
                TermuxPreferenceConstants.TERMUX_APP.VALUE_TERMINAL_LONG_PRESS_DRAG_ACTION_TEXT_SELECTION,
                TermuxPreferenceConstants.TERMUX_APP.VALUE_TERMINAL_LONG_PRESS_DRAG_ACTION_MOUSE_TRACKING_SELECTION,
                TermuxPreferenceConstants.TERMUX_APP.VALUE_TERMINAL_LONG_PRESS_DRAG_ACTION_ARROW_KEYS
            };
            final CharSequence[] labels = {
                ctx.getString(R.string.terminal_long_press_drag_action_text_selection),
                ctx.getString(R.string.terminal_long_press_drag_action_mouse_tracking_selection),
                ctx.getString(R.string.terminal_long_press_drag_action_arrow_keys)
            };
            final String currentAction = prefs.getTerminalLongPressDragAction();
            int initialIndex = 0;
            for (int i = 0; i < values.length; i++) {
                if (values[i].equals(currentAction)) {
                    initialIndex = i;
                    break;
                }
            }
            final int[] selected = { initialIndex };
            new MaterialAlertDialogBuilder(ctx, R.style.ThemeOverlay_TermuxActivity_Dialog)
                .setTitle(R.string.terminal_long_press_drag_action_title)
                .setSingleChoiceItems(labels, initialIndex,
                    (dialog, which) -> selected[0] = which)
                .setPositiveButton(android.R.string.ok, (dialog, which) -> {
                    String action = values[selected[0]];
                    prefs.setTerminalLongPressDragAction(action);
                    pref.setSummary(longPressDragActionLabelRes(action));
                    updateLongPressArrowStepDependencies(action);
                    updateStyling();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
            return true;
        });
    }

    private static int longPressDragActionLabelRes(String action) {
        if (TermuxPreferenceConstants.TERMUX_APP
                .VALUE_TERMINAL_LONG_PRESS_DRAG_ACTION_TEXT_SELECTION.equals(action)) {
            return R.string.terminal_long_press_drag_action_text_selection;
        }
        if (TermuxPreferenceConstants.TERMUX_APP
                .VALUE_TERMINAL_LONG_PRESS_DRAG_ACTION_ARROW_KEYS.equals(action)) {
            return R.string.terminal_long_press_drag_action_arrow_keys;
        }
        return R.string.terminal_long_press_drag_action_mouse_tracking_selection;
    }

    /**
     * Step sliders only matter while the long-press drag action is the arrow gesture, so they are
     * disabled for the other actions and follow the dialog selection live.
     */
    private void configureLongPressArrowStepDependencies(@NonNull TermuxAppSharedPreferences prefs) {
        updateLongPressArrowStepDependencies(prefs.getTerminalLongPressDragAction());
    }

    private void updateLongPressArrowStepDependencies(String action) {
        final boolean enabled = TermuxPreferenceConstants.TERMUX_APP
            .VALUE_TERMINAL_LONG_PRESS_DRAG_ACTION_ARROW_KEYS.equals(action);
        final SeekBarPreference horizontalStep = findPreference(
            TermuxPreferenceConstants.TERMUX_APP.KEY_TERMINAL_LONG_PRESS_ARROW_GESTURE_HORIZONTAL_STEP);
        final SeekBarPreference verticalStep = findPreference(
            TermuxPreferenceConstants.TERMUX_APP.KEY_TERMINAL_LONG_PRESS_ARROW_GESTURE_VERTICAL_STEP);
        if (horizontalStep != null) {
            horizontalStep.setEnabled(enabled);
        }
        if (verticalStep != null) {
            verticalStep.setEnabled(enabled);
        }
    }

    private void configureSeekBarInt(String key, int current,
                                     PreferenceValueSetter<Integer> setter) {
        final SeekBarPreference pref = findPreference(key);
        if (pref == null) {
            return;
        }
        pref.setPersistent(false);
        // The seek bar max is defined in the XML preference; clamp any previously
        // stored value (e.g. from an older build with a higher max) so the terminal
        // never keeps an out-of-range margin.
        current = clampToMax(current, pref.getMax(), setter);
        pref.setValue(current);
        pref.setOnPreferenceChangeListener((preference, newValue) -> {
            setter.set((Integer) newValue);
            updateStyling();
            return true;
        });
    }

    /**
     * Enable/disable the blur-radius slider: usable only on Android 12+ with non-zero background
     * transparency (nothing behind the terminal to blur at 0%). The radius itself ({@code > 0})
     * decides whether blur is on, so no separate switch is needed.
     */
    private void updateBackgroundBlurPrefState(TermuxAppSharedPreferences prefs) {
        final boolean blurSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S;
        final boolean hasWallpaper = prefs.getTerminalBackgroundTransparency() > 0;
        final boolean blurUsable = blurSupported && hasWallpaper;

        if (mBlurRadiusPref != null) {
            mBlurRadiusPref.setEnabled(blurUsable);
        }
    }

    /**
     * Wallpaper-blur radius slider (Android 12+ {@code setBlurBehindRadius}, pixels).
     *
     * Like the blur switch, only window flags change — no activity recreate — so the reload is
     * broadcast with {@code recreate=false} and the new radius is applied live. The slider is
     * disabled unless blur is actually on (see {@link #updateBackgroundBlurPrefState}).
     */
    private void configureBackgroundBlurRadiusSeekBar(TermuxAppSharedPreferences prefs) {
        mBlurRadiusPref = findPreference(TermuxPreferenceConstants.TERMUX_APP.KEY_TERMINAL_BACKGROUND_BLUR_RADIUS);
        if (mBlurRadiusPref == null) {
            return;
        }

        mBlurRadiusPref.setPersistent(false);
        // Older build with a higher max — clamp so an out-of-range radius never reaches setBlurBehindRadius.
        int current = clampToMax(prefs.getTerminalBackgroundBlurRadius(), mBlurRadiusPref.getMax(),
            prefs::setTerminalBackgroundBlurRadius);
        mBlurRadiusPref.setValue(current);
        mBlurRadiusPref.setOnPreferenceChangeListener((preference, newValue) -> {
            prefs.setTerminalBackgroundBlurRadius((Integer) newValue);
            Context ctx = getContext();
            if (ctx != null) {
                TermuxActivity.updateTermuxActivityStyling(ctx, false);
            }
            return true;
        });
    }

    /**
     * Background-transparency slider (real device wallpaper behind the terminal).
     *
     * Deliberately <em>not</em> {@link #configureSeekBarInt}: recreating on every frame of a drag
     * is unusable. The value is written straight away and a styling reload <em>without</em>
     * recreate is broadcast, so the change is live. {@code TermuxActivity} still recreates itself
     * when the value crosses the 0% boundary, because {@code android:windowIsTranslucent} is a
     * static theme attribute.
     */
    private void configureBackgroundTransparencySeekBar(TermuxAppSharedPreferences prefs) {
        final SeekBarPreference pref =
            findPreference(TermuxPreferenceConstants.TERMUX_APP.KEY_TERMINAL_BACKGROUND_TRANSPARENCY);
        if (pref == null) {
            return;
        }

        pref.setPersistent(false);
        // Older build with a higher max — clamp so the terminal never keeps an out-of-range value.
        int current = clampToMax(prefs.getTerminalBackgroundTransparency(), pref.getMax(),
            prefs::setTerminalBackgroundTransparency);
        pref.setValue(current);

        pref.setOnPreferenceChangeListener((preference, newValue) -> {
            prefs.setTerminalBackgroundTransparency((Integer) newValue);
            // Crossing the 0% boundary also flips the usefulness of the blur switch.
            updateBackgroundBlurPrefState(prefs);
            Context ctx = getContext();
            if (ctx != null) {
                TermuxActivity.updateTermuxActivityStyling(ctx, false);
            }
            return true;
        });
    }

    private void configureIntEditDialog(String key, int current,
                                         PreferenceValueSetter<Integer> setter,
                                         int titleRes, int min, int max) {
        final Preference pref = findPreference(key);
        if (pref == null) {
            return;
        }
        pref.setPersistent(false);
        updateIntEditSummary(pref, current);

        AtomicInteger currentRef = new AtomicInteger(current);
        pref.setOnPreferenceClickListener(preference -> {
            if (!preference.isEnabled()) {
                return false;
            }
            Context ctx = getContext();
            if (ctx == null) {
                return true;
            }

            EditText input = new EditText(ctx);
            input.setInputType(InputType.TYPE_CLASS_NUMBER);
            input.setText(String.valueOf(currentRef.get()));
            input.setSelection(input.getText().length());

            new MaterialAlertDialogBuilder(ctx, R.style.ThemeOverlay_TermuxActivity_Dialog)
                .setTitle(titleRes)
                .setView(input)
                .setPositiveButton(android.R.string.ok, (dialog, which) -> {
                    try {
                        int value = Integer.parseInt(input.getText().toString());
                        if (value < min) {
                            value = min;
                        }
                        if (value > max) {
                            value = max;
                        }
                        setter.set(value);
                        currentRef.set(value);
                        updateIntEditSummary(pref, currentRef.get());
                        updateStyling();
                    } catch (NumberFormatException e) {
                        ToastUtils.showToast(ctx, ctx.getString(R.string.invalid_number), false);
                    }
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
            return true;
        });
    }

    private void updateIntEditSummary(Preference pref, int value) {
        pref.setSummary(String.valueOf(value));
    }

    private void configureSwitch(String key, boolean current,
                                  PreferenceValueSetter<Boolean> setter) {
        configureSwitch(key, current, setter, false);
    }

    /**
     * @param appliesToHostWindow the setting also applies to the window this screen is drawn in,
     *                            which the terminal-only styling reload in {@link #updateStyling()}
     *                            does not reach.
     */
    private void configureSwitch(String key, boolean current, PreferenceValueSetter<Boolean> setter,
                                 boolean appliesToHostWindow) {
        final SwitchPreferenceCompat pref = findPreference(key);
        if (pref == null) {
            return;
        }
        pref.setPersistent(false);
        pref.setChecked(current);
        pref.setOnPreferenceChangeListener((preference, newValue) -> {
            setter.set((Boolean) newValue);
            updateStyling();
            if (appliesToHostWindow && getActivity() instanceof SettingsActivity)
            {
                getActivity().recreate();
            }
            return true;
        });
    }

    private interface PreferenceValueSetter<T> {
        void set(T value);
    }

    private static int clampToMax(int current, int max, PreferenceValueSetter<Integer> setter) {
        if (current > max) {
            current = max;
            setter.set(current);
        }
        return current;
    }

    private SharedPreferences termuxPrefs() {
        return requireContext().getSharedPreferences(TermuxAppConstants.Preferences.FILE_NAME, Context.MODE_PRIVATE);
    }

    /**
     * Deactivate (not hide) the "bubble on background" switch where
     * {@link TermuxBubbleManager#isSupported} is false — Android version, the framework bubble
     * API, the Android Go / low-RAM case; deliberately <em>not</em> the user's per-app bubble
     * preference, since this switch is what turns the automatic bubble on and must stay usable on
     * the way to system settings. The stored value is left alone — the feature is gated off at
     * every entry point anyway.
     */
    private void configureBubbleOnBackgroundSupport() {
        final SwitchPreferenceCompat pref = findPreference("bubble-on-background");
        if (pref == null) {
            return;
        }
        pref.setEnabled(TermuxBubbleManager.isSupported(requireContext()));
    }

    /**
     * The "bubble window height" slider, disabled with the bubble switch beside it: the height is
     * only asked for when a bubble is posted. No styling reload — it is read when the next bubble
     * is posted, so a bubble already on screen keeps its size.
     */
    private void configureBubbleWindowHeightPreference(@Nullable TermuxAppSharedPreferences prefs) {
        final SeekBarPreference pref = findPreference("bubble-window-height-percent");
        if (pref == null) {
            return;
        }

        pref.setPersistent(false);
        pref.setValue(prefs != null
            ? prefs.getBubbleWindowHeightPercent(requireContext())
            : TermuxAppSharedPreferences.getDefaultBubbleWindowHeightPercent(requireContext()));
        pref.setEnabled(TermuxBubbleManager.isSupported(requireContext()));

        pref.setOnPreferenceChangeListener((preference, newValue) -> {
            if (prefs != null) {
                prefs.setBubbleWindowHeightPercent((Integer) newValue);
            }
            return true;
        });
    }

    private void updateStyling() {
        Context ctx = getContext();
        if (ctx != null) {
            TermuxActivity.updateTermuxActivityStyling(ctx, true);
        }
    }

    private static String cursorStyleToString(int style) {
        switch (style) {
            case 1: return "underline";
            case 2: return "bar";
            default: return "block";
        }
    }

    private static int stringToCursorStyle(String value) {
        if ("underline".equals(value)) {
            return 1;
        }
        if ("bar".equals(value)) {
            return 2;
        }
        return 0;
    }

    private void configureDirectoryHistoryMaxPreference() {
        final androidx.preference.SeekBarPreference pref = findPreference(TermuxAppConstants.Preferences.DIRECTORY_HISTORY_MAX);
        if (pref == null) {
            return;
        }

        final SharedPreferences termuxPrefs = termuxPrefs();
        pref.setPersistent(false);
        int current = termuxPrefs.getInt(TermuxAppConstants.Preferences.DIRECTORY_HISTORY_MAX, 20);
        if (current < 10) {
            current = 10;
        }
        if (current > 100) {
            current = 100;
        }
        pref.setValue(current);

        pref.setOnPreferenceChangeListener((preference, newValue) -> {
            int value = (Integer) newValue;
            if (value < 10) {
                value = 10;
                pref.setValue(value);
            }
            termuxPrefs.edit().putInt(TermuxAppConstants.Preferences.DIRECTORY_HISTORY_MAX, value).apply();
            return true;
        });
    }

    // Colour-scheme selection (light/dark)

    private void configureColorSchemePreference(String key, boolean isNight) {
        final Preference pref = findPreference(key);
        if (pref == null) {
            return;
        }

        updateColorSchemeSummary(pref, isNight);

        pref.setOnPreferenceClickListener(preference -> {
            Context ctx = getContext();
            if (ctx == null) {
                return true;
            }
            ColorSchemeUtils.showColorSchemeDialog(ctx, isNight, pref.getTitle(),
                getString(R.string.error_styling_not_installed), () -> {
                    updateColorSchemeSummary(pref, isNight);
                    TermuxActivity.updateTermuxActivityStyling(ctx, false);
                });
            return true;
        });
    }

    private void updateColorSchemeSummary(Preference pref, boolean isNight) {
        pref.setSummary(ColorSchemeUtils.schemeDisplayName(
            ColorSchemeUtils.getSelectedSchemeName(isNight)));
    }

    // Transparency-slider listeners

    private void wireSliderListener(String key, Context context) {
        SeekBarPreference slider = findPreference(key);
        if (slider == null) {
            return;
        }
        slider.setOnPreferenceChangeListener((preference, newValue) -> {
            TermuxActivity.updateTermuxActivityStyling(context, false);
            return true;
        });
    }

    // Tabs

    private void configureTermuxPrefsSwitch(String key, boolean defaultValue) {
        configureTermuxPrefsSwitch(key, defaultValue, null);
    }

    private void configureTermuxPrefsSwitch(String key, boolean defaultValue,
                                            @Nullable String broadcastAction) {
        final SwitchPreferenceCompat pref = findPreference(key);
        if (pref == null) {
            return;
        }

        final SharedPreferences termuxPrefs = termuxPrefs();
        pref.setPersistent(false);
        pref.setChecked(termuxPrefs.getBoolean(key, defaultValue));

        pref.setOnPreferenceChangeListener((preference, newValue) -> {
            termuxPrefs.edit().putBoolean(key, (Boolean) newValue).apply();
            if (broadcastAction != null) {
                final Context context = requireContext();
                final Intent intent = new Intent(broadcastAction);
                intent.setPackage(context.getPackageName());
                context.sendBroadcast(intent);
            }
            return true;
        });
    }

    /**
     * The over-terminal switch became a three-state list (off / landscape / on). The value used
     * to be stored as a boolean under the same key, so {@link TabPanelOverTerminalMode#read}
     * migrates it before the list is populated.
     */
    private void configureTabPanelOverTerminalPreference() {
        final ListPreference pref = findPreference(
            TermuxAppConstants.Preferences.TAB_PANEL_OVER_TERMINAL);
        if (pref == null) {
            return;
        }

        final SharedPreferences termuxPrefs = termuxPrefs();
        pref.setValue(TabPanelOverTerminalMode.read(termuxPrefs));

        pref.setOnPreferenceChangeListener((preference, newValue) -> {
            TabPanelOverTerminalMode.write(termuxPrefs, (String) newValue);
            final Context context = requireContext();
            final Intent intent = new Intent(
                TermuxAppConstants.Broadcasts.TAB_PANEL_OVER_TERMINAL_CHANGED);
            intent.setPackage(context.getPackageName());
            context.sendBroadcast(intent);
            return true;
        });
    }

    private void configureTabListPrefWithBroadcast(String key, String defaultValue, String action) {
        final ListPreference pref = findPreference(key);
        if (pref == null) {
            return;
        }

        final SharedPreferences termuxPrefs = termuxPrefs();
        pref.setPersistent(false);
        pref.setValue(termuxPrefs.getString(key, defaultValue));

        pref.setOnPreferenceChangeListener((preference, newValue) -> {
            termuxPrefs.edit().putString(key, (String) newValue).apply();
            final Context context = requireContext();
            final Intent intent = new Intent(action);
            intent.setPackage(context.getPackageName());
            context.sendBroadcast(intent);
            return true;
        });
    }

    public DisplayPreferencesFragment() {}
}
