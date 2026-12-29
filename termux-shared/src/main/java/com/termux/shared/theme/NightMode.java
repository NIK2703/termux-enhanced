package com.termux.shared.theme;

import android.os.Build;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatDelegate;

import com.termux.shared.logger.Logger;

/** The modes used to decide night mode for themes. */
public enum NightMode {

    /** Night theme should be enabled. */
    TRUE("true", AppCompatDelegate.MODE_NIGHT_YES),

    /** Night theme should be disabled. */
    FALSE("false", AppCompatDelegate.MODE_NIGHT_NO),

    /**
     * Use night or dark theme depending on system night mode.
     * https://developer.android.com/guide/topics/resources/providing-resources#NightQualifier
     */
    SYSTEM("system", AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM);

    /** The current app wide night mode used by various libraries. Defaults to {@link #getDefaultAppNightMode()}. */
    private static NightMode appNightMode;

    private static final String LOG_TAG = "NightMode";

    private final String name;
    private final @AppCompatDelegate.NightMode int mode;

    NightMode(final String name, int mode) {
        this.name = name;
        this.mode = mode;
    }

    public String getName() {
        return name;
    }

    public int getMode() {
        return mode;
    }

    /** Get {@link NightMode} for {@code name} if found, otherwise {@code null}. */
    @Nullable
    public static NightMode modeOf(String name) {
        for (NightMode v : NightMode.values()) {
            if (v.name.equals(name)) {
                return v;
            }
        }

        return null;
    }

    /** Get {@link NightMode} for {@code name} if found, otherwise {@code def}. */
    @NonNull
    public static NightMode modeOf(@Nullable String name, @NonNull NightMode def) {
        NightMode nightMode = modeOf(name);
        return nightMode != null ? nightMode : def;
    }

    /**
     * Default app wide night mode. Android before 8 (API < 26) has no system dark theme, so
     * "follow system" would always give a light theme there; default to dark on those versions
     * while keeping "follow system" as the default on Android 8+.
     */
    @NonNull
    public static NightMode getDefaultAppNightMode() {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.O ? TRUE : SYSTEM;
    }

    /** Set {@link #appNightMode}. */
    public static void setAppNightMode(@Nullable String name) {
        if (name == null || name.isEmpty()) {
            appNightMode = getDefaultAppNightMode();
        } else {
            NightMode nightMode = NightMode.modeOf(name);
            if (nightMode == null) {
                Logger.logError(LOG_TAG, "Invalid appNightMode \"" + name + "\"");
                return;
            }
            appNightMode = nightMode;
        }

        Logger.logVerbose(LOG_TAG, "Set appNightMode to \"" + appNightMode.getName() + "\"");
    }

    /** Get {@link #appNightMode}. */
    @NonNull
    public static NightMode getAppNightMode() {
        if (appNightMode == null)
        {
            appNightMode = getDefaultAppNightMode();
        }

        return appNightMode;
    }

}
