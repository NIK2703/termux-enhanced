package com.termux.app.terminal.shared;

import android.content.SharedPreferences;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import static com.termux.app.TermuxAppConstants.Preferences.TAB_PANEL_OVER_TERMINAL;

/**
 * The three-state preference that decides when the session tab strip floats over the terminal.
 *
 * <p>The key used to hold a boolean before the landscape mode was added. {@link #read} migrates
 * that value once, preserving the previous behaviour instead of making the key unreadable as a
 * string.</p>
 */
public final class TabPanelOverTerminalMode {

    public static final String OFF = "off";
    public static final String LANDSCAPE = "landscape";
    public static final String ON = "on";
    public static final String DEFAULT = OFF;

    private TabPanelOverTerminalMode() {}

    /**
     * Read the mode from {@code termux_prefs}, migrating the old boolean once.
     *
     * <p>A typed lookup is deliberate: {@link SharedPreferences#getAll()} would copy the entire
     * preference map on every call, and this method is reached from the activity's layout and
     * colour paths several times per rotation.</p>
     */
    @NonNull
    public static String read(@Nullable SharedPreferences preferences) {
        if (preferences == null) {
            return DEFAULT;
        }

        final String stored;
        try {
            stored = preferences.getString(TAB_PANEL_OVER_TERMINAL, null);
        } catch (ClassCastException legacyBoolean) {
            final boolean enabled;
            try {
                enabled = preferences.getBoolean(TAB_PANEL_OVER_TERMINAL, false);
            } catch (ClassCastException unsupported) {
                return DEFAULT;
            }
            final String migrated = enabled ? ON : OFF;
            preferences.edit().putString(TAB_PANEL_OVER_TERMINAL, migrated).apply();
            return migrated;
        }
        return normalize(stored);
    }

    /** Whether the strip floats over the terminal for the current window shape. */
    public static boolean isEnabled(@Nullable String mode, boolean landscape) {
        return ON.equals(mode) || LANDSCAPE.equals(mode) && landscape;
    }

    public static void write(@Nullable SharedPreferences preferences, @Nullable String mode) {
        if (preferences == null) {
            return;
        }
        preferences.edit().putString(TAB_PANEL_OVER_TERMINAL, normalize(mode)).apply();
    }

    private static String normalize(@Nullable String mode) {
        return OFF.equals(mode) || LANDSCAPE.equals(mode) || ON.equals(mode)
            ? mode : DEFAULT;
    }
}
