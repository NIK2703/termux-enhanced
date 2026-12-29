package com.termux.app.terminal.shared;

import android.graphics.Color;
import android.graphics.Paint;
import android.widget.TextView;

import androidx.annotation.NonNull;

public final class SessionAppearanceUtils {
    private SessionAppearanceUtils() {}

    /** Alpha applied to a finished session's title: the normal title colour at 50% opacity. */
    private static final int FINISHED_TITLE_ALPHA = 0x80;

    /**
     * Applies the styling of a session title: {@code defaultColor} while running, and the same
     * colour at 50% alpha with strike-through once the session has finished (regardless of exit
     * status).
     */
    public static void applyFinishedSessionStyling(@NonNull TextView textView,
            boolean running, int defaultColor) {
        if (running) {
            textView.setTextColor(defaultColor);
            textView.setPaintFlags(textView.getPaintFlags() & ~Paint.STRIKE_THRU_TEXT_FLAG);
        } else {
            textView.setTextColor(Color.argb(FINISHED_TITLE_ALPHA,
                    Color.red(defaultColor), Color.green(defaultColor), Color.blue(defaultColor)));
            textView.setPaintFlags(textView.getPaintFlags() | Paint.STRIKE_THRU_TEXT_FLAG);
        }
    }
}
