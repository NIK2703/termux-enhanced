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
 * <p>The toast is a compact card with the notification title in bold above its body, sized to its
 * text rather than to a fixed system template. A notification without an explicit title uses the
 * title of the session that produced it. Its signal reuses the existing {@code bell-character}
 * setting instead of a second option of its own: vibrate, beep or ignore.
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

    /**
     * A hard tick is one short pulse at the strongest amplitude the vibrator can produce. The
     * error variant repeats it once, with a short gap so the two pulses are felt separately.
     */
    private static final long HARD_TICK_DURATION_MS = 12;
    private static final long HARD_TICK_GAP_MS = 70;
    private static final int HARD_TICK_AMPLITUDE = 255;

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
     * <p>An explicit notification title wins; when it is absent or blank the session's title is
     * used instead, so a body-only notification still has the same heading context in the toast
     * that the system card shows as its subtext.
     *
     * <p>{@code bellBehaviour} is the existing {@code bell-character} value
     * ({@link TermuxPropertyConstants#IVALUE_BELL_BEHAVIOUR_VIBRATE}, {@code ..._BEEP}, {@code
     * ..._IGNORE}). Vibration uses a hard tick, doubled for an error notification, and falls back
     * to the normal bell vibration when the vibrator has no amplitude control.
     */
    public static void show(@NonNull Context context, @NonNull TerminalSession session,
                            @NonNull TerminalNotification notification, int bellBehaviour,
                            boolean error) {
        CharSequence title = notification.getTitle();
        if (isBlank(title)) {
            String sessionTitle = session.getTitle();
            title = isBlank(sessionTitle) ? null : sessionTitle;
        }
        CharSequence body = notification.getBody();
        if (isBlank(title) && isBlank(body)) {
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
        toast.setGravity(Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL, 0, 0);
        toast.show();
    }

    /** A blank field collapses, so a body-only notification does not leave an empty first line. */
    private static void bind(@NonNull TextView view, @Nullable CharSequence text) {
        if (isBlank(text)) {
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
            // No amplitude control means the hard tick would be flattened into an ordinary buzz.
            // Keep the existing bell vibration there instead of pretending the effect was honoured.
            BellHandler.getInstance(context).doBell();
        }
        // The protocol's `s=silent` asks for no sound; the toast is still shown, and the bell's
        // vibration choice is not a sound, so it is left alone.
        if (sound && !silent) {
            playSound(context);
        }
    }

    /**
     * Play one hard tick, or two for an error. Returns {@code false} when this device cannot
     * express the amplitude, so the caller can use the normal bell vibration instead.
     */
    private static boolean playHardTick(@NonNull Context context, boolean error) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return false;
        }
        Vibrator vibrator = (Vibrator) context.getApplicationContext()
            .getSystemService(Context.VIBRATOR_SERVICE);
        if (vibrator == null || !vibrator.hasVibrator() || !vibrator.hasAmplitudeControl()) {
            return false;
        }
        try {
            VibrationEffect effect;
            if (error) {
                effect = VibrationEffect.createWaveform(
                    new long[] {0, HARD_TICK_DURATION_MS, HARD_TICK_GAP_MS, HARD_TICK_DURATION_MS},
                    new int[] {0, HARD_TICK_AMPLITUDE, 0, HARD_TICK_AMPLITUDE}, -1);
            } else {
                effect = VibrationEffect.createOneShot(HARD_TICK_DURATION_MS, HARD_TICK_AMPLITUDE);
            }
            vibrator.vibrate(effect);
            return true;
        } catch (Exception e) {
            Logger.logStackTraceWithMessage(LOG_TAG, "Failed to run hard tick", e);
            return false;
        }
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

    private static boolean isBlank(@Nullable CharSequence text) {
        return text == null || text.toString().trim().isEmpty();
    }
}
