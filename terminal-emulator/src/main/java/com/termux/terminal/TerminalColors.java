package com.termux.terminal;

import android.graphics.Color;

import androidx.annotation.Nullable;

/** Current terminal colors (if different from default). */
public final class TerminalColors {

    /** Perceived-brightness threshold above which a terminal background counts as light. */
    public static final int LIGHT_BACKGROUND_BRIGHTNESS_THRESHOLD = 130;

    public static final TerminalColorScheme COLOR_SCHEME = new TerminalColorScheme();

    /** Standard palette slot used for the normal OSC 9;4 progress ink (ANSI blue). */
    private static final int COLOR_INDEX_PROGRESS_NORMAL = 4;
    /** Standard palette slot used for the blocked OSC 7501/133 status ink (ANSI yellow). */
    private static final int COLOR_INDEX_PROGRESS_BLOCKED = 3;
    /** Standard palette slot used for the OSC 9;4 error ink and error status ink. */
    private static final int COLOR_INDEX_PROGRESS_ERROR = 1;
    /** Standard palette slot used for the OSC 9;4 paused/warning ink. */
    private static final int COLOR_INDEX_PROGRESS_PAUSE = 8;
    /** Standard palette slot used for a successfully completed tab status. */
    private static final int COLOR_INDEX_STATUS_SUCCESS = 2;

    /**
     * The current terminal colors, which are normally set from the color theme, but may be set dynamically with the OSC
     * 4 control sequence.
     */
    public final int[] mCurrentColors = new int[TextStyle.NUM_INDEXED_COLORS];

    /** Notified when the palette is changed outside the backend, so it can be pushed to Ghostty. */
    private Runnable mChangeListener;

    /** Bumped on every mutation so renderers can cache the palette hash across frames. */
    private long mVersion;

    public TerminalColors() {
        reset();
    }

    void setChangeListener(Runnable listener) {
        mChangeListener = listener;
    }

    /** Reset a particular indexed color with the default color from the color theme. */
    public void reset(int index) {
        mCurrentColors[index] = COLOR_SCHEME.mDefaultColors[index];
        notifyChanged();
    }

    /** Reset all indexed colors with the default color from the color theme. */
    public void reset() {
        System.arraycopy(COLOR_SCHEME.mDefaultColors, 0, mCurrentColors, 0, TextStyle.NUM_INDEXED_COLORS);
        notifyChanged();
    }

    private void notifyChanged() {
        markPaletteChanged();
        if (mChangeListener != null) {
            mChangeListener.run();
        }
    }

    /**
     * Mark the palette contents as changed after direct writes to {@link #mCurrentColors}.
     * Renderer-side palette-hash caches key on {@link #getVersion()} so they stay in sync
     * without hashing every colour on each frame.
     */
    void markPaletteChanged() {
        mVersion++;
    }

    long getVersion() {
        return mVersion;
    }

    /**
     * Parse color according to http://manpages.ubuntu.com/manpages/intrepid/man3/XQueryColor.3.html
     * <p/>
     * Highest bit is set if successful, so return value is 0xFF${R}${G}${B}. Return 0 if failed.
     */
    static int parse(String c) {
        try {
            int skipInitial;
            int skipBetween;
            if (c.charAt(0) == '#') {
                // #RGB, #RRGGBB, #RRRGGGBBB or #RRRRGGGGBBBB. Most significant bits.
                skipInitial = 1;
                skipBetween = 0;
            } else if (c.startsWith("rgb:")) {
                // rgb:<red>/<green>/<blue> where <red>, <green>, <blue> := h | hh | hhh | hhhh. Scaled.
                skipInitial = 4;
                skipBetween = 1;
            } else {
                return 0;
            }
            int charsForColors = c.length() - skipInitial - 2 * skipBetween;
            if (charsForColors % 3 != 0) {
                return 0;
            } // Unequal lengths.
            int componentLength = charsForColors / 3;
            double mult = 255 / (Math.pow(2, componentLength * 4) - 1);

            int currentPosition = skipInitial;
            String rString = c.substring(currentPosition, currentPosition + componentLength);
            currentPosition += componentLength + skipBetween;
            String gString = c.substring(currentPosition, currentPosition + componentLength);
            currentPosition += componentLength + skipBetween;
            String bString = c.substring(currentPosition, currentPosition + componentLength);

            int r = (int) (Integer.parseInt(rString, 16) * mult);
            int g = (int) (Integer.parseInt(gString, 16) * mult);
            int b = (int) (Integer.parseInt(bString, 16) * mult);
            return 0xFF << 24 | r << 16 | g << 8 | b;
        } catch (NumberFormatException | IndexOutOfBoundsException e) {
            return 0;
        }
    }

    /** Try parse a color from a text parameter and into a specified index. */
    public void tryParseColor(int intoIndex, String textParameter) {
        int c = parse(textParameter);
        if (c != 0) {
            mCurrentColors[intoIndex] = c;
            notifyChanged();
        }
    }

    /**
     * Get the perceived brightness of the color based on its RGB components.
     *
     * https://www.nbdtech.com/Blog/archive/2008/04/27/Calculating-the-Perceived-Brightness-of-a-Color.aspx
     * http://alienryderflex.com/hsp.html
     *
     * @param color The color code int.
     * @return Returns value between 0-255.
     */
    public static int getPerceivedBrightnessOfColor(int color) {
        return (int)
            Math.floor(Math.sqrt(
                Math.pow(Color.red(color), 2) * 0.241 +
                    Math.pow(Color.green(color), 2) * 0.691 +
                    Math.pow(Color.blue(color), 2) * 0.068
            ));
    }

    /**
     * Resolve the OSC 9;4 progress ink from the palette that is currently in use.
     *
     * <p>Normal progress uses the palette's ANSI blue (index 4), error uses its dim red and pause
     * uses its neutral grey, so all states follow custom colour schemes and OSC 4 overrides. Pass
     * the session's palette for a live terminal, or {@code null} for the active scheme.</p>
     */
    public static int getProgressColor(int state, @Nullable TerminalColors colors) {
        final int[] palette = colors == null ? COLOR_SCHEME.mDefaultColors : colors.mCurrentColors;
        if (state == TerminalSession.GHOSTTY_PROGRESS_STATE_ERROR) {
            return palette[COLOR_INDEX_PROGRESS_ERROR];
        }
        if (state == TerminalSession.GHOSTTY_PROGRESS_STATE_PAUSE) {
            return palette[COLOR_INDEX_PROGRESS_PAUSE];
        }
        return palette[COLOR_INDEX_PROGRESS_NORMAL];
    }

    /**
     * Resolve the OSC 9;4 progress ink from a live session's palette, falling back to the active
     * scheme when the session or its emulator is unavailable.
     */
    public static int getProgressColorForSession(int state, @Nullable TerminalSession session) {
        final TerminalColors colors = session == null || session.getEmulator() == null
            ? null : session.getEmulator().mColors;
        return getProgressColor(state, colors);
    }

    /**
     * Resolve the shared tab-status ink from the live terminal palette.
     *
     * <p>Both OSC 133 command status and OSC 7501 program status use this one colour mapping:
     * working uses the foreground, blocked uses the ANSI yellow slot, error uses the error slot,
     * done uses the success slot, and idle uses the neutral pause slot.
     * {@link TabStatusKind#NONE} is transparent.</p>
     */
    public static int getTabStatusColor(@Nullable TabStatusKind kind,
                                        @Nullable TerminalColors colors) {
        if (kind == null || kind == TabStatusKind.NONE) {
            return Color.TRANSPARENT;
        }
        final int[] palette = colors == null ? COLOR_SCHEME.mDefaultColors : colors.mCurrentColors;
        switch (kind) {
            case WORKING:
                return palette[TextStyle.COLOR_INDEX_FOREGROUND];
            case DONE:
                return palette[COLOR_INDEX_STATUS_SUCCESS];
            case BLOCKED:
                return palette[COLOR_INDEX_PROGRESS_BLOCKED];
            case ERROR:
                return palette[COLOR_INDEX_PROGRESS_ERROR];
            case IDLE:
                return palette[COLOR_INDEX_PROGRESS_PAUSE];
            default:
                return Color.TRANSPARENT;
        }
    }

}
