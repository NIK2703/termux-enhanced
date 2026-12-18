package com.termux.app.notification;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioAttributes;
import android.media.Ringtone;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.R;
import com.termux.shared.logger.Logger;
import com.termux.shared.termux.extrakeys.ColorSchemeUtils;
import com.termux.shared.termux.settings.properties.TermuxPropertyConstants;
import com.termux.shared.termux.terminal.io.BellHandler;
import com.termux.terminal.TerminalColors;
import com.termux.terminal.TerminalNotification;
import com.termux.terminal.TerminalSession;
import com.termux.terminal.TextStyle;

/**
 * Shows a terminal notification (kitty OSC 99) as a system toast, as an alternative to an Android
 * system notification.
 *
 * <p>A {@link Toast} is the popup Termux already uses elsewhere: the system draws it over whatever
 * is on screen, so it needs no "display over other apps" permission. That also defines what it can
 * do — a toast cannot be tapped, so this mode is a signal, not a link to the session: no activation
 * report is sent and the terminal is not opened.
 *
 * <p>The toast is a compact card with a bold heading above one content line, sized to its text
 * rather than to a fixed system template. A notification with both a title and a body uses the
 * title as the heading and the body as the content; a notification with only one field shows that
 * text as the content and the sending session's title as the heading. Its signal reuses the
 * existing {@code bell-character} setting instead of a second option of its own: vibrate, beep or
 * ignore.
 */
public final class TerminalNotificationToast {

    private static final String LOG_TAG = "TerminalNotificationToast";

    /**
     * How long a toast with exactly the same notification id and text is suppressed. A program that
     * repeats the same progress line should not queue toast after toast; a {@code LENGTH_LONG} toast
     * is roughly 3.5 s.
     */
    private static final long SAME_TEXT_SUPPRESS_MS = 3_500;

    /** Corner radius and vertical/horizontal breathing room of the card, in dp. */
    private static final int CORNER_RADIUS_DP = 14;
    /** Gap between the toast card and the bottom screen edge, in dp. */
    private static final int BOTTOM_MARGIN_DP = 24;

    /**
     * A hard tick is a flat, maximum-amplitude drive of the actuator, not a predefined click.
     *
     * <p>A linear resonant actuator is a mass on a spring: it needs tens of milliseconds at full
     * drive to reach its maximum travel. A 12 ms pulse only starts that movement, which is why it
     * reads as a faint buzz. {@link #HARD_TICK_DRIVE_MS} is long enough to land the full stroke and
     * then cuts the drive dead, so the mass is stopped by its own suspension: the result is the
     * sharp thock of a heavy switch rather than a soft hum. The error variant repeats it once, with
     * a silent gap long enough for the first hit to decay before the second starts.
     */
    private static final long HARD_TICK_DRIVE_MS = 50;
    private static final long HARD_TICK_TAIL_MS = 10;
    private static final int HARD_TICK_GAP_MS = 70;
    private static final int HARD_TICK_AMPLITUDE = 255;
    private static final float HARD_TICK_SCALE = 1.0f;

    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());
    private static final Object SOUND_LOCK = new Object();

    /** The sound started for the previous toast, so two notifications do not layer their sounds. */
    @Nullable private static Ringtone sRingtone;

    private static final Object LAST_TEXT_LOCK = new Object();
    @Nullable private static String sLastText;
    private static long sLastTextShownAt;

    private TerminalNotificationToast() {
    }

    /**
     * Show the notification as a toast.
     *
     * <p>This is the only delivery this mode has: the caller must not fall back to a system
     * notification, or the same alert would arrive twice. A repeated identical notification is
     * dropped here instead.
     *
     * <p>The two lines use the same composition as the system card: with a title and a body the
     * title is the bold heading and the body follows; with only one field, that text becomes the
     * content and the sending session's name is the heading.
     *
     * <p>{@code bellBehaviour} is the existing {@code bell-character} value
     * ({@link TermuxPropertyConstants#IVALUE_BELL_BEHAVIOUR_VIBRATE}, {@code ..._BEEP}, {@code
     * ..._IGNORE}). Vibration is a hard tick: the click primitive where the vibrator exposes one,
     * otherwise a full-amplitude drive long enough to move the actuator through its whole stroke.
     * An error notification plays it twice. Devices with neither a primitive nor amplitude control
     * fall back to a predefined click, then to the normal bell vibration.
     */
    public static void show(@NonNull Context context, @NonNull TerminalSession session,
                            @NonNull TerminalNotification notification, int bellBehaviour,
                            boolean error) {
        TermuxTerminalNotificationDispatcher.DisplayContent display =
            TermuxTerminalNotificationDispatcher.resolveDisplayContent(notification, session);
        CharSequence title = display.title;
        CharSequence body = display.text;
        if (title == null && body == null) {
            return;
        }
        if (isRepeat(notification.getId() + "\n" + title + "\n" + body)) {
            return;
        }

        final CharSequence resolvedTitle = title;
        MAIN_HANDLER.post(() -> showOnMainThread(context, resolvedTitle, body));
        playSignal(context, bellBehaviour, notification.isSilent(), error);
        Logger.logDebug(LOG_TAG, "Showed toast for notification " + notification.getId()
            + " in session " + session.mHandle);
    }

    private static void showOnMainThread(@NonNull Context context, @Nullable CharSequence title,
                                         @Nullable CharSequence body) {
        View view = LayoutInflater.from(context).inflate(R.layout.notification_toast, null, false);

        TextView titleView = view.findViewById(R.id.notification_toast_title);
        TextView bodyView = view.findViewById(R.id.notification_toast_body);
        bind(titleView, title);
        bind(bodyView, body);

        // Painted here rather than in the layout: these colours come from the active terminal
        // scheme, which a resource cannot reference, and the pair is guaranteed to contrast.
        int background = 0xFF000000
            | (TerminalColors.COLOR_SCHEME.mDefaultColors[TextStyle.COLOR_INDEX_BACKGROUND] & 0x00FFFFFF);
        int foreground = ColorSchemeUtils.getSchemeForeground();
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(background);
        drawable.setCornerRadius(CORNER_RADIUS_DP * context.getResources().getDisplayMetrics().density);
        view.setBackground(drawable);
        titleView.setTextColor(foreground);
        bodyView.setTextColor(foreground);

        Toast toast = new Toast(context.getApplicationContext());
        toast.setDuration(Toast.LENGTH_LONG);
        toast.setView(view);
        int bottomMargin = Math.round(BOTTOM_MARGIN_DP
            * context.getResources().getDisplayMetrics().density);
        toast.setGravity(Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL, 0, bottomMargin);
        toast.show();
    }

    /** A missing field collapses, so a one-field notification does not leave an empty line. */
    private static void bind(@NonNull TextView view, @Nullable CharSequence text) {
        if (text == null) {
            view.setVisibility(View.GONE);
        } else {
            view.setText(text);
        }
    }

    /** Drop an identical toast repeated while the previous one is still on screen. */
    private static boolean isRepeat(@NonNull String key) {
        synchronized (LAST_TEXT_LOCK) {
            long now = SystemClock.uptimeMillis();
            if (key.equals(sLastText) && now - sLastTextShownAt < SAME_TEXT_SUPPRESS_MS) {
                return true;
            }
            sLastText = key;
            sLastTextShownAt = now;
            return false;
        }
    }

    /** The signal reuses {@code bell-character}; an unknown value falls back to vibration. */
    private static void playSignal(@NonNull Context context, int bellBehaviour, boolean silent,
                                   boolean error) {
        boolean vibrate;
        boolean sound;
        switch (bellBehaviour) {
            case TermuxPropertyConstants.IVALUE_BELL_BEHAVIOUR_BEEP:
                vibrate = false;
                sound = true;
                break;
            case TermuxPropertyConstants.IVALUE_BELL_BEHAVIOUR_IGNORE:
                vibrate = false;
                sound = false;
                break;
            case TermuxPropertyConstants.IVALUE_BELL_BEHAVIOUR_VIBRATE:
            default:
                vibrate = true;
                sound = false;
                break;
        }

        if (vibrate && !playHardTick(context, error)) {
            // No usable vibrator: keep the existing bell vibration instead of silently dropping
            // the alert.
            BellHandler.getInstance(context).doBell();
        }
        // The protocol's `s=silent` asks for no sound; the toast is still shown, and the bell's
        // vibration choice is not a sound, so it is left alone.
        if (sound && !silent) {
            playSound(context);
        }
    }

    /**
     * Play one hard tick, or two for an error. Returns {@code false} when there is no usable
     * vibrator, so the caller can use the normal bell vibration instead.
     *
     * <p>The order is by how much control each path gives over the strength of the hit: a click
     * primitive, then a hand-shaped full-amplitude waveform, then a predefined system click. Many
     * vendor HALs, including the one on the Xiaomi device this was tuned on, expose no primitives
     * at all, and their predefined {@code HEAVY_CLICK} is a short, soft tap.
     */
    private static boolean playHardTick(@NonNull Context context, boolean error) {
        Vibrator vibrator = getVibrator(context);
        if (vibrator == null || !vibrator.hasVibrator()) {
            return false;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                && vibrator.areAllPrimitivesSupported(
                    VibrationEffect.Composition.PRIMITIVE_CLICK)) {
            try {
                // The delay belongs to the preceding primitive, placing it between the clicks.
                VibrationEffect.Composition composition = VibrationEffect.startComposition()
                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK,
                        HARD_TICK_SCALE, error ? HARD_TICK_GAP_MS : 0);
                if (error) {
                    composition.addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK,
                        HARD_TICK_SCALE);
                }
                vibrator.vibrate(composition.compose());
                return true;
            } catch (Exception e) {
                Logger.logStackTraceWithMessage(LOG_TAG, "Failed to run hard tick", e);
            }
        }
        if (playAmplitudeTick(vibrator, error)) {
            return true;
        }
        if (playPredefinedTick(vibrator, error)) {
            return true;
        }
        return playPulseFallback(vibrator, error);
    }

    /**
     * The strongest tick the vibrator can produce through the waveform API: full amplitude for the
     * whole stroke, then zero. Amplitude control is what makes the difference — without it the
     * vibrator can only run at its one fixed strength, so a predefined click is a better bet.
     */
    private static boolean playAmplitudeTick(@NonNull Vibrator vibrator, boolean error) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || !vibrator.hasAmplitudeControl()) {
            return false;
        }
        try {
            long[] timings;
            int[] amplitudes;
            if (error) {
                timings = new long[] {HARD_TICK_DRIVE_MS, HARD_TICK_GAP_MS,
                    HARD_TICK_DRIVE_MS, HARD_TICK_TAIL_MS};
                amplitudes = new int[] {HARD_TICK_AMPLITUDE, 0,
                    HARD_TICK_AMPLITUDE, 0};
            } else {
                timings = new long[] {HARD_TICK_DRIVE_MS, HARD_TICK_TAIL_MS};
                amplitudes = new int[] {HARD_TICK_AMPLITUDE, 0};
            }
            vibrator.vibrate(VibrationEffect.createWaveform(timings, amplitudes, -1));
            return true;
        } catch (Exception e) {
            Logger.logStackTraceWithMessage(LOG_TAG, "Failed to run amplitude tick", e);
            return false;
        }
    }

    /**
     * Prebaked system effect for vibrators that expose haptic effects but neither a click primitive
     * nor amplitude control. {@link VibrationEffect#createPredefined} still falls back to the
     * platform's generic effect when a specific prebaked effect is missing.
     */
    private static boolean playPredefinedTick(@NonNull Vibrator vibrator, boolean error) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return false;
        }
        try {
            int effect = error
                ? VibrationEffect.EFFECT_DOUBLE_CLICK
                : VibrationEffect.EFFECT_HEAVY_CLICK;
            vibrator.vibrate(VibrationEffect.createPredefined(effect));
            return true;
        } catch (Exception e) {
            Logger.logStackTraceWithMessage(LOG_TAG, "Failed to run predefined hard tick", e);
            return false;
        }
    }

    /** Last resort for a vibrator with neither amplitude control nor prebaked effects. */
    private static boolean playPulseFallback(@NonNull Vibrator vibrator, boolean error) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                VibrationEffect effect;
                if (error) {
                    effect = VibrationEffect.createWaveform(
                        new long[] {HARD_TICK_DRIVE_MS, HARD_TICK_GAP_MS,
                            HARD_TICK_DRIVE_MS},
                        new int[] {HARD_TICK_AMPLITUDE, 0, HARD_TICK_AMPLITUDE}, -1);
                } else {
                    effect = VibrationEffect.createOneShot(
                        HARD_TICK_DRIVE_MS, HARD_TICK_AMPLITUDE);
                }
                vibrator.vibrate(effect);
            } else if (error) {
                vibrator.vibrate(new long[] {0, HARD_TICK_DRIVE_MS, HARD_TICK_GAP_MS,
                    HARD_TICK_DRIVE_MS}, -1);
            } else {
                vibrator.vibrate(HARD_TICK_DRIVE_MS);
            }
            return true;
        } catch (Exception e) {
            Logger.logStackTraceWithMessage(LOG_TAG, "Failed to run fallback pulse", e);
            return false;
        }
    }

    @Nullable
    private static Vibrator getVibrator(@NonNull Context context) {
        Context appContext = context.getApplicationContext();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            VibratorManager manager = (VibratorManager) appContext
                .getSystemService(Context.VIBRATOR_MANAGER_SERVICE);
            if (manager != null) {
                return manager.getDefaultVibrator();
            }
        }
        return (Vibrator) appContext.getSystemService(Context.VIBRATOR_SERVICE);
    }

    private static void playSound(@NonNull Context context) {
        try {
            Uri uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION);
            if (uri == null) {
                return;
            }
            Ringtone ringtone = RingtoneManager.getRingtone(context, uri);
            if (ringtone == null) {
                return;
            }
            ringtone.setAudioAttributes(new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build());
            synchronized (SOUND_LOCK) {
                stopSoundLocked();
                ringtone.play();
                sRingtone = ringtone;
            }
        } catch (Exception e) {
            Logger.logStackTraceWithMessage(LOG_TAG, "Failed to play notification toast sound", e);
        }
    }

    /** Stop the sound started for the previous toast; must be called with {@link #SOUND_LOCK} held. */
    private static void stopSoundLocked() {
        if (sRingtone == null) {
            return;
        }
        try {
            sRingtone.stop();
        } catch (Exception e) {
            Logger.logStackTraceWithMessage(LOG_TAG, "Failed to stop notification toast sound", e);
        }
        sRingtone = null;
    }
}
