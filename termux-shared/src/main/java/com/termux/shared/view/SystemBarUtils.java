package com.termux.shared.view;

import android.graphics.Color;
import android.os.Build;
import android.view.View;
import android.view.Window;

import androidx.annotation.NonNull;

/**
 * Version-aware status-bar appearance shared by all Termux screens.
 *
 * <p>Android 6+ (API 23+) can draw dark status-bar icons and supports a transparent status bar
 * over the content, so the status bar can behave like on recent Android versions: the content
 * shows through and the icon colour follows the background lightness.</p>
 *
 * <p>Android 5.0-5.1 (API 21-22) only has white status-bar icons. On a dark background the bar
 * stays transparent; on a light background a 50% black scrim keeps the white icons readable while
 * the content underneath is still visible through the bar.</p>
 */
public final class SystemBarUtils {

    /** 50% black scrim used over light backgrounds on API 21-22, where dark icons are unavailable. */
    public static final int LEGACY_SCRIM_COLOR = 0x80000000;

    private SystemBarUtils() {}

    /**
     * Colour for a status bar that overlays {@code background} edge-to-edge (the content or
     * window surface is drawn underneath it).
     *
     * @param lightBackground whether the background behind the status bar is light.
     */
    public static int overlayStatusBarColor(boolean lightBackground) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            return Color.TRANSPARENT;
        }
        // API 21-22: white icons are readable on dark backgrounds without any tint, while a
        // light background needs the translucent scrim so the background still shows through.
        return lightBackground ? LEGACY_SCRIM_COLOR : Color.TRANSPARENT;
    }

    /**
     * Colour for the navigation bar that overlays {@code background} edge-to-edge.
     *
     * <p>Android 8+ (API 26+) can draw dark navigation icons, so the bar stays transparent and the
     * icon shade follows the background lightness. API 21-25 only has white navigation icons:
     * transparent on dark backgrounds, and the same translucent scrim over light backgrounds.</p>
     */
    public static int overlayNavigationBarColor(boolean lightBackground) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            return Color.TRANSPARENT;
        }
        return lightBackground ? LEGACY_SCRIM_COLOR : Color.TRANSPARENT;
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
