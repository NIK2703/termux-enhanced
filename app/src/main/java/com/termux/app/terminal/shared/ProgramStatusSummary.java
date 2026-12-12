package com.termux.app.terminal.shared;

import androidx.annotation.Nullable;

import com.termux.terminal.ProgramStatusRecord;
import com.termux.terminal.TerminalSession;

import java.util.List;

/**
 * Shared OSC 7501 presentation rules: the card summary, display-safe text, state labels and the
 * urgency ordering used by the agent sheet and the key-bar button.
 *
 * <p>Only the root record (empty id) is used for the card line: a program can publish a tree of
 * sub-tasks under ids such as {@code build/compile}, and showing every one of them would make the
 * tab summary depend on whichever sub-task happened to update last. The root record is the
 * program's own summary of itself.</p>
 *
 * <p>All strings come from the program and are therefore sanitized here: control characters are
 * replaced with spaces, runs of whitespace are collapsed, and the result is bounded to one short
 * line. The text is plain data, never markup.</p>
 */
public final class ProgramStatusSummary {

    /** Hard limit for the card line, before the TextView's own ellipsis. */
    private static final int MAX_CHARS = 96;

    public static final class Summary {
        public final String text;
        public final String state;
        public final String kind;
        public final int progress;

        Summary(String text, String state, String kind, int progress) {
            this.text = text;
            this.state = state;
            this.kind = kind;
            this.progress = progress;
        }
    }
    private ProgramStatusSummary() {
    }

    /** The root record's one-line summary, or {@code null} when there is nothing to show. */
    @Nullable
    public static Summary root(@Nullable List<ProgramStatusRecord> records) {
        if (records == null || records.isEmpty()) {
            return null;
        }
        ProgramStatusRecord root = null;
        for (ProgramStatusRecord record : records) {
            if (record.id.isEmpty()) {
                root = record;
                break;
            }
        }
        if (root == null || root.state == null || root.state.isEmpty()) {
            return null;
        }

        final String app = clean(root.app);
        final String title = clean(root.title);
        final String message = clean(root.msg);
        // The reference agent list makes the title the headline and falls back to app, then a
        // generic label. Keep the same order on the one line the card has.
        final String headline = title != null ? title : app != null ? app : "Program";
        String text = headline;
        if (message != null && !message.equals(headline)) {
            text = text + " · " + message;
        }
        if (root.progress >= 0
            && ("working".equals(root.state) || "blocked".equals(root.state))) {
            text = text + " " + root.progress + "%";
        }
        text = text + " · " + statusLabel(root.state, clean(root.kind));
        text = bound(text);
        if (text.isEmpty()) {
            return null;
        }
        return new Summary(text, root.state, clean(root.kind), root.progress);
    }

    /**
     * The same state across every live terminal, for the key-bar button. It follows the global
     * reference {@code AgentsUiState.mostUrgent}: the most urgent record wins, not the active
     * session's record.
     */
    @Nullable
    public static String mostUrgentStateAcrossSessions(@Nullable List<TerminalSession> sessions) {
        if (sessions == null) {
            return null;
        }
        String bestState = null;
        int bestRank = 0;
        long bestUpdated = Long.MIN_VALUE;
        for (TerminalSession session : sessions) {
            if (session == null) {
                continue;
            }
            final long seenThrough = session.getProgramStatusSeenThrough();
            for (ProgramStatusRecord record : session.getProgramStatusRecords()) {
                final int rank = urgencyRank(record.state, record.updated, seenThrough);
                if (rank > bestRank
                    || (rank == bestRank && rank > 0 && record.updated > bestUpdated)) {
                    bestState = record.state;
                    bestRank = rank;
                    bestUpdated = record.updated;
                }
            }
        }
        return bestRank > 0 ? bestState : null;
    }

    /** Higher ranks need attention first. Done records only rank while unseen. */
    public static int urgencyRank(@Nullable String state, long updated, long seenThrough) {
        if ("blocked".equals(state)) {
            return 4;
        }
        if ("error".equals(state)) {
            return 3;
        }
        if ("done".equals(state)) {
            return updated > seenThrough ? 2 : 0;
        }
        if ("working".equals(state)) {
            return 1;
        }
        return 0;
    }

    /** The same labels the reference agent sheet uses. */
    public static String statusLabel(@Nullable String state, @Nullable String kind) {
        if (state == null || state.isEmpty()) {
            return "";
        }
        if ("idle".equals(state)) {
            return "Idle";
        }
        if ("working".equals(state)) {
            return "Working";
        }
        if ("done".equals(state)) {
            return "Done";
        }
        if ("error".equals(state)) {
            return "Failed";
        }
        if ("blocked".equals(state)) {
            if ("permission".equals(kind)) {
                return "Needs approval";
            }
            if ("question".equals(kind)) {
                return "Needs an answer";
            }
            if ("auth".equals(kind)) {
                return "Needs sign-in";
            }
            return "Needs you";
        }
        return state;
    }

    /**
     * Sanitize one field for display without the card line's length bound. The reference strips
     * bidi overrides and isolates, which the OSC 7501 spec says terminals MUST disarm, and
     * replaces other control characters and runs of whitespace.
     */
    @Nullable
    public static String displaySafe(@Nullable String value) {
        return clean(value);
    }

    /** Replace bidi overrides, control characters and runs of whitespace, then trim. */
    @Nullable
    private static String clean(@Nullable String value) {
        if (value == null || value.isEmpty()) {
            return null;
        }
        final StringBuilder cleaned = new StringBuilder(value.length());
        boolean pendingSpace = false;
        for (int index = 0; index < value.length(); ) {
            final int codePoint = value.codePointAt(index);
            index += Character.charCount(codePoint);
            // U+202A..U+202E (embedding/override) and U+2066..U+2069 (isolates) can reorder the
            // surrounding UI, so they never reach a TextView.
            if ((codePoint >= 0x202A && codePoint <= 0x202E)
                || (codePoint >= 0x2066 && codePoint <= 0x2069)) {
                continue;
            }
            if (Character.isISOControl(codePoint) || Character.isWhitespace(codePoint)) {
                pendingSpace = cleaned.length() > 0;
                continue;
            }
            if (pendingSpace) {
                cleaned.append(' ');
                pendingSpace = false;
            }
            cleaned.appendCodePoint(codePoint);
        }
        return cleaned.length() == 0 ? null : cleaned.toString();
    }

    private static String bound(String value) {
        if (value.codePointCount(0, value.length()) <= MAX_CHARS) {
            return value;
        }
        final int end = value.offsetByCodePoints(0, MAX_CHARS - 1);
        return value.substring(0, end) + "…";
    }
}
