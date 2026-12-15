package com.termux.app.terminal.shared;

import android.graphics.Color;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.StringRes;

import com.termux.R;
import com.termux.terminal.TabStatusKind;
import com.termux.terminal.TerminalColors;
import com.termux.terminal.TerminalSession;

/**
 * Resolves the single leading status ink a session tab can show.
 *
 * <p>OSC 7501 program status has priority over OSC 133 command status. When any report from a
 * program is still relevant, the most urgent record wins: blocked, then error, then unseen done,
 * then working, then idle. A record tree that only contains an already-seen done report is not
 * an indicator, so the tab falls back to the shell's OSC 133 command status.</p>
 *
 * <p>Both protocols resolve into the same {@link TabStatusKind} and the same status object, so
 * the tab strip and overview card render, colour and describe them through one path. The only
 * protocol-specific work is mapping each protocol's state name onto that shared kind and its
 * accessibility label.</p>
 */
public final class TabStatusResolver {

    public static final class Status {
        @NonNull public final TabStatusKind kind;
        public final int color;
        /** True for the animated loading arc (working/running). */
        public final boolean running;
        /** A blocked program uses a ring instead of a filled finished dot. */
        public final boolean ring;
        public final boolean visible;
        /**
         * True for a completion report that is dismissed when its tab is selected:
         * OSC 7501 done/error and a finished OSC 133 command. Working stays put; blocked and
         * idle are also acknowledged by selecting their tab.
         */
        public final boolean completion;
        /** Accessibility description resource, or 0 when the status has no label. */
        @StringRes public final int descriptionResId;

        private Status(@NonNull TabStatusKind kind, int color, boolean running, boolean ring,
                       boolean visible, boolean completion, @StringRes int descriptionResId) {
            this.kind = kind;
            this.color = color;
            this.running = running;
            this.ring = ring;
            this.visible = visible;
            this.completion = completion;
            this.descriptionResId = descriptionResId;
        }
    }

    private static final Status NONE = new Status(
        TabStatusKind.NONE, Color.TRANSPARENT, false, false, false, false, 0);

    private TabStatusResolver() {
    }

    @NonNull
    public static Status resolve(@Nullable TerminalSession session) {
        if (session == null) {
            return NONE;
        }
        final TerminalColors colors = session.getEmulator() == null
            ? null : session.getEmulator().mColors;

        // OSC 7501 wins whenever it has an active record. Resolve it completely before looking
        // at OSC 133 so a selected or non-urgent program status never lets the shell status
        // leak into the same slot.
        final ProgramStatusSummary.Status program = ProgramStatusSummary.mostUrgent(
            session.getProgramStatusRecords(), session.getProgramStatusSeenThrough());
        if (program != null) {
            return create(TabStatusKind.fromProgramState(program.state),
                programDescription(program), colors,
                ProgramStatusSummary.isCompletionState(program.state));
        }

        final int commandStatus = session.getGhosttyCommandStatusForDisplay();
        return create(TabStatusKind.fromCommandStatus(commandStatus),
            commandDescription(commandStatus), colors,
            commandStatus == TerminalSession.GHOSTTY_COMMAND_STATUS_SUCCESS
                || commandStatus == TerminalSession.GHOSTTY_COMMAND_STATUS_ERROR
                || commandStatus == TerminalSession.GHOSTTY_COMMAND_STATUS_CANCELLED);
    }

    /**
     * True when selecting this session should dismiss a status report through
     * {@link #dismissDismissibleStatuses(TerminalSession)}.
     */
    public static boolean hasDismissibleStatus(@Nullable TerminalSession session) {
        if (session == null) {
            return false;
        }
        if (ProgramStatusSummary.hasUnseenDismissibleStatus(session.getProgramStatusRecords(),
                session.getProgramStatusSeenThrough())) {
            return true;
        }
        final int status = session.getGhosttyCommandStatus();
        return status == TerminalSession.GHOSTTY_COMMAND_STATUS_SUCCESS
            || status == TerminalSession.GHOSTTY_COMMAND_STATUS_ERROR
            || status == TerminalSession.GHOSTTY_COMMAND_STATUS_CANCELLED;
    }

    /**
     * Dismiss every dismissible report this session currently carries when its tab is selected.
     * Both protocols share this lifecycle path: OSC 7501 done/error, blocked and idle records
     * advance the seen watermark and a finished OSC 133 command resets to unknown. Working state
     * is left alone, and a newer report from either protocol becomes visible again.
     *
     * @return true when session state changed and callers should re-resolve the status
     */
    public static boolean dismissDismissibleStatuses(@Nullable TerminalSession session) {
        if (session == null) {
            return false;
        }
        boolean dismissed = false;
        if (ProgramStatusSummary.hasUnseenDismissibleStatus(session.getProgramStatusRecords(),
                session.getProgramStatusSeenThrough())) {
            dismissed |= session.markProgramStatusSeen();
        }
        dismissed |= session.dismissFinishedCommandStatus();
        return dismissed;
    }

    @NonNull
    private static Status create(@NonNull TabStatusKind kind, @StringRes int descriptionResId,
                                 @Nullable TerminalColors colors, boolean completion) {
        if (kind == TabStatusKind.NONE) {
            return NONE;
        }
        return new Status(kind, TerminalColors.getTabStatusColor(kind, colors),
            kind == TabStatusKind.WORKING, kind == TabStatusKind.BLOCKED, true, completion,
            descriptionResId);
    }

    @StringRes
    private static int programDescription(@NonNull ProgramStatusSummary.Status status) {
        switch (status.state) {
            case "idle":
                return R.string.tab_program_idle;
            case "working":
                return R.string.tab_program_working;
            case "done":
                return R.string.tab_program_done;
            case "error":
                return R.string.tab_program_error;
            case "blocked":
                return blockedProgramDescription(status.kind);
            default:
                return 0;
        }
    }

    @StringRes
    private static int blockedProgramDescription(@Nullable String kind) {
        if ("permission".equals(kind)) {
            return R.string.tab_program_blocked_permission;
        }
        if ("question".equals(kind)) {
            return R.string.tab_program_blocked_question;
        }
        if ("auth".equals(kind)) {
            return R.string.tab_program_blocked_auth;
        }
        return R.string.tab_program_blocked;
    }

    @StringRes
    private static int commandDescription(int status) {
        switch (status) {
            case TerminalSession.GHOSTTY_COMMAND_STATUS_RUNNING:
                return R.string.tab_command_running;
            case TerminalSession.GHOSTTY_COMMAND_STATUS_SUCCESS:
                return R.string.tab_command_success;
            case TerminalSession.GHOSTTY_COMMAND_STATUS_ERROR:
                return R.string.tab_command_error;
            case TerminalSession.GHOSTTY_COMMAND_STATUS_CANCELLED:
                return R.string.tab_command_cancelled;
            default:
                return 0;
        }
    }
}
