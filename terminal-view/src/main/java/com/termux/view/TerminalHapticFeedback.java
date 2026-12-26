package com.termux.view;

import android.content.Context;
import android.os.Build;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;
import android.view.HapticFeedbackConstants;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/**
 * Single implementation of the soft tick feedback shared by terminal and overview gestures.
 *
 * <p>Devices with the API 34 segment tick and an amplitude-controlled vibrator play that modern
 * haptic. Older or fixed-strength devices fall back to a plain 5 ms vibration pulse, so the tick
 * behaves the same everywhere without a separate user switch.</p>
 */
public final class TerminalHapticFeedback {

    private static final long LEGACY_TICK_MS = 5L;

    /** 0 = not checked yet, 1 = modern tick available, 2 = legacy fallback only. */
    private static volatile int sModernTickSupport;

    private TerminalHapticFeedback() {
    }

    /** Plays one soft tick, choosing the modern haptic or the legacy pulse automatically. */
    public static void performTick(View view) {
        if (view == null) {
            return;
        }
        Context context = view.getContext();
        if (supportsModernTick(context)) {
            view.performHapticFeedback(HapticFeedbackConstants.SEGMENT_FREQUENT_TICK);
        } else {
            vibrateLegacyTick(context);
        }
    }

    /**
     * Soft segment ticks need both the API 34 semantic constant and a vibrator that can vary its
     * strength; a fixed-strength motor would turn the gentle tick into a coarse buzz.
     */
    private static boolean supportsModernTick(Context context) {
        int cached = sModernTickSupport;
        if (cached != 0) {
            return cached == 1;
        }
        boolean supported = false;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            Vibrator vibrator = getVibrator(context);
            supported = vibrator != null && vibrator.hasVibrator()
                && vibrator.hasAmplitudeControl();
        }
        sModernTickSupport = supported ? 1 : 2;
        return supported;
    }

    /** Returns the app-wide vibrator service, or {@code null} when unavailable. */
    @Nullable
    public static Vibrator getVibrator(@NonNull Context context) {
        Context appContext = context.getApplicationContext();
        if (appContext == null) {
            appContext = context;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            VibratorManager manager = (VibratorManager) appContext.getSystemService(
                Context.VIBRATOR_MANAGER_SERVICE);
            if (manager != null) {
                return manager.getDefaultVibrator();
            }
        }
        return (Vibrator) appContext.getSystemService(Context.VIBRATOR_SERVICE);
    }

    @SuppressWarnings("deprecation")
    private static void vibrateLegacyTick(Context context) {
        Vibrator vibrator = getVibrator(context);
        if (vibrator == null || !vibrator.hasVibrator()) {
            return;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            vibrator.vibrate(VibrationEffect.createOneShot(
                LEGACY_TICK_MS, VibrationEffect.DEFAULT_AMPLITUDE));
        } else {
            vibrator.vibrate(LEGACY_TICK_MS);
        }
    }
}
