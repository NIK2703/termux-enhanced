package com.termux.app.terminal;

import android.content.SharedPreferences;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.app.TermuxAppConstants;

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

    @NonNull
    public static String read(@Nullable SharedPreferences preferences) {
        if (preferences == null) return DEFAULT;

        final Object stored = preferences.getAll()
            .get(TermuxAppConstants.Preferences.TAB_PANEL_OVER_TERMINAL);
        if (stored instanceof Boolean) {
            final String migrated = (Boolean) stored ? ON : OFF;
            preferences.edit()
                .putString(TermuxAppConstants.Preferences.TAB_PANEL_OVER_TERMINAL, migrated)
                .apply();
            return migrated;
        }
        if (stored instanceof String) {
            final String mode = (String) stored;
            if (OFF.equals(mode) || LANDSCAPE.equals(mode) || ON.equals(mode)) return mode;
        }
        return DEFAULT;
    }

    /** Whether the strip floats over the terminal for the current window shape. */
    public static boolean isEnabled(@Nullable String mode, boolean landscape) {
        return ON.equals(mode) || (LANDSCAPE.equals(mode) && landscape);
    }

    public static void write(@Nullable SharedPreferences preferences, @Nullable String mode) {
        if (preferences == null) return;
        final String normalized = OFF.equals(mode) || LANDSCAPE.equals(mode) || ON.equals(mode)
            ? mode : DEFAULT;
        preferences.edit()
            .putString(TermuxAppConstants.Preferences.TAB_PANEL_OVER_TERMINAL, normalized)
            .apply();
    }
}
