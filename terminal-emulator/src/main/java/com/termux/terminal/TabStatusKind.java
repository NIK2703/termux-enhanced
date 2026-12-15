package com.termux.terminal;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/**
 * Visual state shared by every protocol that can drive a session's tab indicator.
 *
 * <p>OSC 133 command status and OSC 7501 program status both resolve into this one set of
 * states. The tab renderers only consume the resolved kind, colour and shape, so the two
 * protocols cannot drift into separate drawing or lifecycle rules. OSC 7501 maps
 * working/blocked/error/done/idle directly; OSC 133 maps running to {@link #WORKING}, success
 * to {@link #DONE}, error to {@link #ERROR}, and cancelled to {@link #IDLE}.</p>
 */
public enum TabStatusKind {
    NONE,
    WORKING,
    BLOCKED,
    ERROR,
    DONE,
    IDLE;

    /** Map one raw OSC 7501 state name onto the shared visual state. */
    @NonNull
    public static TabStatusKind fromProgramState(@Nullable String state) {
        if (state == null) {
            return NONE;
        }
        switch (state) {
            case "working":
                return WORKING;
            case "blocked":
                return BLOCKED;
            case "error":
                return ERROR;
            case "done":
                return DONE;
            case "idle":
                return IDLE;
            default:
                return NONE;
        }
    }

    /** Map one raw OSC 133 command status onto the same shared visual state. */
    @NonNull
    public static TabStatusKind fromCommandStatus(int status) {
        switch (status) {
            case TerminalSession.GHOSTTY_COMMAND_STATUS_RUNNING:
                return WORKING;
            case TerminalSession.GHOSTTY_COMMAND_STATUS_SUCCESS:
                return DONE;
            case TerminalSession.GHOSTTY_COMMAND_STATUS_ERROR:
                return ERROR;
            case TerminalSession.GHOSTTY_COMMAND_STATUS_CANCELLED:
                return IDLE;
            default:
                return NONE;
        }
    }
}
