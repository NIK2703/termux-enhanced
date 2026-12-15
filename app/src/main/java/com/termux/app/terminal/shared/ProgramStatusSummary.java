package com.termux.app.terminal.shared;

import androidx.annotation.Nullable;

import com.termux.terminal.ProgramStatusRecord;

import java.util.List;

/**
 * Shared OSC 7501 urgency rules used by the tab status indicator.
 *
 * <p>The whole record tree matters: a blocked child must not be hidden by a working root. The
 * state and kind are display-safe before they reach a label or accessibility description.</p>
 */
public final class ProgramStatusSummary {

    /** State/kind/progress resolved for the leading status indicator. */
    public static final class Status {
        public final String state;
        @Nullable public final String kind;
        public final int progress;

        Status(String state, @Nullable String kind, int progress) {
            this.state = state;
            this.kind = kind;
            this.progress = progress;
        }
    }

    private ProgramStatusSummary() {
    }

    /**
     * The state a session's tab should carry, using the shared OSC 7501 urgency order.
     *
     * <p>The whole tree is considered. Seen completion records ({@code done} and {@code error}),
     * a seen {@code blocked} request and a seen {@code idle} record have no urgency and are
     * ignored. An unseen {@code idle} is the fallback when nothing more urgent remains. When
     * only seen dismissible records remain, {@code null} lets the tab fall back to its OSC 133
     * command status.</p>
     */
    @Nullable
    public static Status mostUrgent(@Nullable List<ProgramStatusRecord> records, long seenThrough) {
        if (records == null || records.isEmpty()) {
            return null;
        }
        final UrgentStatus urgent = new UrgentStatus(seenThrough);
        for (ProgramStatusRecord record : records) {
            urgent.accept(record);
        }
        return urgent.result();
    }

    /** Mutable accumulator for {@link #mostUrgent(List, long)}. */
    private static final class UrgentStatus {
        private final long mSeenThrough;
        @Nullable private ProgramStatusRecord mUrgent;
        private int mUrgentRank;
        @Nullable private ProgramStatusRecord mNewestIdle;

        UrgentStatus(long seenThrough) {
            mSeenThrough = seenThrough;
        }

        void accept(@Nullable ProgramStatusRecord record) {
            if (record == null || record.state == null || record.state.isEmpty()) {
                return;
            }
            final int rank = urgencyRank(record.state, record.updated, mSeenThrough);
            if (rank > 0) {
                if (isMoreUrgent(record, rank)) {
                    mUrgent = record;
                    mUrgentRank = rank;
                }
            } else if ("idle".equals(record.state) && record.updated > mSeenThrough
                && isNewer(record, mNewestIdle)) {
                mNewestIdle = record;
            }
        }

        @Nullable
        Status result() {
            if (mUrgent != null) {
                return statusOf(mUrgent);
            }
            if (mNewestIdle != null) {
                return statusOf(mNewestIdle);
            }
            return null;
        }

        private boolean isMoreUrgent(ProgramStatusRecord candidate, int candidateRank) {
            if (mUrgent == null) {
                return true;
            }
            if (candidateRank != mUrgentRank) {
                return candidateRank > mUrgentRank;
            }
            return candidate.updated > mUrgent.updated;
        }
    }

    private static boolean isNewer(@Nullable ProgramStatusRecord candidate,
                                   @Nullable ProgramStatusRecord current) {
        return candidate != null && (current == null || candidate.updated > current.updated);
    }

    private static Status statusOf(ProgramStatusRecord record) {
        return new Status(record.state, clean(record.kind), record.progress);
    }

    /** Higher ranks need attention first. Completion records only rank while unseen. */
    public static int urgencyRank(@Nullable String state, long updated, long seenThrough) {
        if ("blocked".equals(state)) {
            return updated > seenThrough ? 4 : 0;
        }
        if ("error".equals(state)) {
            return updated > seenThrough ? 3 : 0;
        }
        if ("done".equals(state)) {
            return updated > seenThrough ? 2 : 0;
        }
        if ("working".equals(state)) {
            return 1;
        }
        return 0;
    }

    /** True for OSC 7501 completion states: successful done and unsuccessful error. */
    public static boolean isCompletionState(@Nullable String state) {
        return "done".equals(state) || "error".equals(state);
    }

    /**
     * True for states acknowledged when switching to their tab: completions (done/error), a
     * blocked request waiting for the user and idle. A newer report of any of these appears
     * again.
     */
    public static boolean isDismissibleState(@Nullable String state) {
        return "blocked".equals(state) || "idle".equals(state) || isCompletionState(state);
    }

    /**
     * True when any known OSC 7501 completion record has not been acknowledged yet.
     */
    public static boolean hasUnseenCompletion(@Nullable List<ProgramStatusRecord> records,
                                              long seenThrough) {
        return hasUnseenState(records, seenThrough, false);
    }

    /**
     * True when any known OSC 7501 state dismissed on selection (done, error, blocked or idle)
     * has not been acknowledged yet. Selecting a tab advances the seen watermark so these clear
     * together while working state remains.
     */
    public static boolean hasUnseenDismissibleStatus(@Nullable List<ProgramStatusRecord> records,
                                                     long seenThrough) {
        return hasUnseenState(records, seenThrough, true);
    }

    private static boolean hasUnseenState(@Nullable List<ProgramStatusRecord> records,
                                          long seenThrough, boolean includeBlocked) {
        if (records == null) {
            return false;
        }
        for (ProgramStatusRecord record : records) {
            if (record != null && record.updated > seenThrough
                && (includeBlocked ? isDismissibleState(record.state)
                                   : isCompletionState(record.state))) {
                return true;
            }
        }
        return false;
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
            // surrounding UI, so they never reach accessibility text.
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
}
