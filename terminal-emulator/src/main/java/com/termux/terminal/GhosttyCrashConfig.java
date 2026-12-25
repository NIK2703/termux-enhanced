package com.termux.terminal;

import androidx.annotation.Nullable;

/**
 * Java-side configuration for {@link libtermux-ghostty.so}'s native crash reporter.
 *
 * <p>The class intentionally does not reference {@link GhosttyNative} unless the native library
 * has already been loaded, so the app can register the crash log path at startup without forcing
 * the Ghostty native library to load earlier than before.
 */
public final class GhosttyCrashConfig {

    @Nullable
    private static volatile String sCrashLogFilePath;
    private static volatile boolean sNativeLoaded;

    private GhosttyCrashConfig() {
    }

    /**
     * Set the crash log file written by native Ghostty panics and fatal signal handlers.
     * Callers should use the same path as the Java crash handler so a native crash is
     * reported by the existing crash log / notification flow on the next app start.
     */
    public static void setCrashLogFilePath(@Nullable String path) {
        sCrashLogFilePath = path;
        if (sNativeLoaded) {
            GhosttyNative.nativeSetCrashLogFilePath(path);
        }
    }

    static void onNativeLoaded() {
        GhosttyNative.nativeSetCrashLogFilePath(sCrashLogFilePath);
        sNativeLoaded = true;
    }
}
