package com.termux.app.terminal.shared;

import android.graphics.Paint;
import android.widget.TextView;

import androidx.annotation.NonNull;

public final class SessionAppearanceUtils {
    private SessionAppearanceUtils() {}

    /**
     * Applies the styling of a finished/failed session: red color when
     * {@code !running && exitStatus != 0}, otherwise defaultColor, and
     * strike-through when {@code !running}.
     */
    public static void applyFinishedSessionStyling(@NonNull TextView textView,
            boolean running, int exitStatus, int errorColor, int defaultColor) {
        if (!running && exitStatus != 0) {
            textView.setTextColor(errorColor);
        } else {
            textView.setTextColor(defaultColor);
        }
        if (!running) {
            textView.setPaintFlags(textView.getPaintFlags() | Paint.STRIKE_THRU_TEXT_FLAG);
        } else {
            textView.setPaintFlags(textView.getPaintFlags() & ~Paint.STRIKE_THRU_TEXT_FLAG);
        }
    }
}
