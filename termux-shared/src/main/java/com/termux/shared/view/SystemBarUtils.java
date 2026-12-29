package com.termux.shared.view;

import android.graphics.Color;
import android.os.Build;
import android.view.View;
import android.view.Window;

import androidx.annotation.NonNull;

/**
 * Version-aware status- and navigation-bar appearance shared by all Termux screens.
 *
 * <p>Android 6+ (API 23+) can draw dark status-bar icons, and Android 8+ (API 26+) can draw dark
 * navigation-bar icons. Where supported, an overlaid bar stays transparent and its icon shade
 * follows the background lightness, matching modern Android. Until dark status-bar icons exist
 * (API 21-22) or dark navigation-bar icons exist (API 21-25), a light background gets a 50% black
 * scrim that keeps the white icons readable while the content underneath still shows through; a
 * dark background keeps the bar transparent.</p>
 */
public final class SystemBarUtils {

    /** 50% black scrim used over light backgrounds where dark icons are unavailable. */
    private static final int LEGACY_SCRIM_COLOR = 0x80000000;

    private SystemBarUtils() {}

    private static int overlayBarColor(boolean lightBackground, int darkIconsApi) {
        if (Build.VERSION.SDK_INT >= darkIconsApi) {
            return Color.TRANSPARENT;
        }
        return lightBackground ? LEGACY_SCRIM_COLOR : Color.TRANSPARENT;
    }

    /**
     * Colour for a status bar that overlays {@code background} edge-to-edge (the content or
     * window surface is drawn underneath it).
     *
     * @param lightBackground whether the background behind the status bar is light.
     */
    public static int overlayStatusBarColor(boolean lightBackground) {
        return overlayBarColor(lightBackground, Build.VERSION_CODES.M);
    }

    /**
     * Colour for the navigation bar that overlays {@code background} edge-to-edge.
     *
     * @param lightBackground whether the background behind the navigation bar is light.
     */
    public static int overlayNavigationBarColor(boolean lightBackground) {
        return overlayBarColor(lightBackground, Build.VERSION_CODES.O);
    }

    /**
     * Colour for a status bar that sits above an opaque surface of {@code surfaceColor} on
     * API 23+ (matching the surface, with icons shaded separately). On API 21-22 a light surface
     * gets the translucent dark scrim; a dark surface keeps its colour because white icons are
     * already readable.
     */
    public static int surfaceStatusBarColor(int surfaceColor, boolean lightSurface) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M || !lightSurface) {
            return surfaceColor;
        }
        return LEGACY_SCRIM_COLOR;
    }

    /** Apply the API 23+ light status-bar flag to a system-ui visibility bitmask. */
    public static int withLightStatusBar(int flags, boolean light) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            return flags;
        }
        return light
                ? flags | View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                : flags & ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
    }

    /** Apply the API 26+ light navigation-bar flag to a system-ui visibility bitmask. */
    public static int withLightNavigationBar(int flags, boolean light) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return flags;
        }
        return light
                ? flags | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
                : flags & ~View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
    }

    /** Set or clear the API 23+ light status-bar flag, preserving all other flags. */
    public static void setLightStatusBar(@NonNull Window window, boolean light) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            return;
        }
        final View decor = window.getDecorView();
        final int flags = decor.getSystemUiVisibility();
        final int updated = withLightStatusBar(flags, light);
        if (updated != flags) {
            decor.setSystemUiVisibility(updated);
        }
    }
}
