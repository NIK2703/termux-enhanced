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
         * True when selecting the tab acknowledges this resolved status. This is derived from
         * the shared {@link TabStatusKind}: every visible kind except {@link TabStatusKind#WORKING}
         * is dismissible, so both protocols follow one rule.
         */
        public final boolean dismissible;
        /** Accessibility description resource, or 0 when the status has no label. */
        @StringRes public final int descriptionResId;

        private Status(@NonNull TabStatusKind kind, int color, boolean running, boolean ring,
                       boolean visible, boolean dismissible, @StringRes int descriptionResId) {
            this.kind = kind;
            this.color = color;
            this.running = running;
            this.ring = ring;
            this.visible = visible;
            this.dismissible = dismissible;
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
                programDescription(program), colors);
        }

        final int commandStatus = session.getGhosttyCommandStatusForDisplay();
        return create(TabStatusKind.fromCommandStatus(commandStatus),
            commandDescription(commandStatus), colors);
    }

    /**
     * True when selecting this session should acknowledge the resolved status through
     * {@link #dismissDismissibleStatuses(TerminalSession)}.
     */
    public static boolean hasDismissibleStatus(@Nullable TerminalSession session) {
        return resolve(session).dismissible;
    }

    /**
     * Dismiss the resolved status when its tab is selected. The same resolved-status rule gates
     * both protocols, so a working OSC 7501 status can never cause an underlying finished
     * OSC 133 status to fade the working ink. Both stores are acknowledged so a dismissed
     * OSC 7501 completion cannot fall back to an older finished shell command; OSC 7501 advances
     * its seen watermark and OSC 133 resets its finished command status. Working state stays
     * untouched, and a newer report from either protocol becomes visible again.
     *
     * @return true when session state changed and callers should re-resolve the status
     */
    public static boolean dismissDismissibleStatuses(@Nullable TerminalSession session) {
        if (!hasDismissibleStatus(session)) {
            return false;
        }
        boolean dismissed = session.markProgramStatusSeen();
        dismissed |= session.dismissFinishedCommandStatus();
        return dismissed;
    }

    @NonNull
    private static Status create(@NonNull TabStatusKind kind, @StringRes int descriptionResId,
                                 @Nullable TerminalColors colors) {
        if (kind == TabStatusKind.NONE) {
            return NONE;
        }
        return new Status(kind, TerminalColors.getTabStatusColor(kind, colors),
            kind == TabStatusKind.WORKING, kind == TabStatusKind.BLOCKED, true,
            kind != TabStatusKind.WORKING, descriptionResId);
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
