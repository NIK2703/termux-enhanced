package com.termux.app.terminal.agents;

import android.app.Activity;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.android.material.bottomsheet.BottomSheetDialog;
import com.google.android.material.color.MaterialColors;
import com.google.android.material.progressindicator.LinearProgressIndicator;
import com.termux.R;
import com.termux.app.terminal.shared.ProgramStatusSummary;
import com.termux.terminal.ProgramStatusRecord;
import com.termux.terminal.TerminalSession;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Global OSC 7501 agent list for the key-bar button.
 *
 * <p>The reference {@code AgentsSheet} lists every record across all live terminals, ordered by
 * urgency, and tapping a row switches to that terminal. This is the XML counterpart: when more
 * than one session reports, each session gets a small header (the reference groups by workspace;
 * this app has one workspace and several sessions). Opening the sheet marks every session's
 * records seen, which also retires Done dots on the key-bar button.</p>
 */
public final class GlobalAgentsSheet {

    public interface OnSelectListener {
        void onSelect(@NonNull TerminalSession session);
    }

    private final Activity mActivity;
    private final LayoutInflater mInflater;
    private final BottomSheetDialog mDialog;
    private final LinearLayout mList;
    private final OnSelectListener mOnSelect;

    /** Cheap guard so unrelated refreshes do not rebuild the list and reset scroll. */
    private long mRenderedSignature;
    private boolean mRendered;

    public GlobalAgentsSheet(@NonNull Activity activity, @NonNull OnSelectListener onSelect) {
        mActivity = activity;
        mInflater = LayoutInflater.from(activity);
        mOnSelect = onSelect;
        mDialog = new BottomSheetDialog(activity);
        mDialog.setContentView(R.layout.dialog_agents);
        mDialog.setOnDismissListener(dialog -> {
            mRenderedSignature = 0L;
            mRendered = false;
        });
        mList = mDialog.findViewById(R.id.agents_list);
    }

    /** Show every record, marking all sessions seen first as the reference openAgents does. */
    public void show(@NonNull List<TerminalSession> sessions) {
        if (mActivity.isFinishing() || mActivity.isDestroyed()) {
            return;
        }
        for (TerminalSession session : sessions) {
            if (session != null) {
                session.markProgramStatusSeen();
            }
        }
        mRenderedSignature = 0L;
        mRendered = false;
        render(sessions);
        if (!mDialog.isShowing()) {
            mDialog.show();
        }
    }

    /** Re-read the live record lists. A no-op while the sheet is closed. */
    public void refresh(@NonNull List<TerminalSession> sessions) {
        if (!mDialog.isShowing()) {
            return;
        }
        render(sessions);
    }

    public boolean isShowing() {
        return mDialog.isShowing();
    }

    public void dismiss() {
        if (mDialog.isShowing()) {
            mDialog.dismiss();
        }
    }

    private void render(@NonNull List<TerminalSession> sessions) {
        final List<Entry> entries = entries(sessions);
        final long signature = signature(entries);
        if (mRendered && signature == mRenderedSignature) {
            return;
        }
        mRenderedSignature = signature;
        mRendered = true;

        mList.removeAllViews();
        if (entries.isEmpty()) {
            final TextView empty = new TextView(mList.getContext());
            empty.setText(R.string.session_overview_no_agents);
            empty.setTextColor(MaterialColors.getColor(mList,
                    com.google.android.material.R.attr.colorOnSurfaceVariant));
            final int horizontal = dp(24);
            empty.setPadding(horizontal, dp(16), horizontal, dp(16));
            mList.addView(empty, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT));
            return;
        }

        final Map<TerminalSession, List<Entry>> groups = new LinkedHashMap<>();
        for (Entry entry : entries) {
            List<Entry> group = groups.get(entry.session);
            if (group == null) {
                group = new ArrayList<>();
                groups.put(entry.session, group);
            }
            group.add(entry);
        }

        final boolean multipleSessions = groups.size() > 1;
        for (Map.Entry<TerminalSession, List<Entry>> group : groups.entrySet()) {
            if (multipleSessions) {
                addSessionHeader(sessionTitle(group.getKey()));
            }
            for (Entry entry : group.getValue()) {
                final View row = mInflater.inflate(
                        R.layout.item_program_status_record, mList, false);
                bind(row, entry);
                mList.addView(row);
            }
        }
    }

    private List<Entry> entries(@NonNull List<TerminalSession> sessions) {
        final List<Entry> entries = new ArrayList<>();
        for (TerminalSession session : sessions) {
            if (session == null) {
                continue;
            }
            final long seenThrough = session.getProgramStatusSeenThrough();
            for (ProgramStatusRecord record : session.getProgramStatusRecords()) {
                entries.add(new Entry(session, record, ProgramStatusSummary.urgencyRank(
                        record.state, record.updated, seenThrough)));
            }
        }
        entries.sort((left, right) -> {
            final int byRank = Integer.compare(right.rank, left.rank);
            if (byRank != 0) {
                return byRank;
            }
            return Long.compare(right.record.updated, left.record.updated);
        });
        return entries;
    }

    private void addSessionHeader(@NonNull String title) {
        final TextView header = new TextView(mList.getContext());
        header.setText(title);
        header.setTextSize(12);
        header.setTextColor(MaterialColors.getColor(mList,
                com.google.android.material.R.attr.colorOnSurfaceVariant));
        final int horizontal = dp(24);
        header.setPadding(horizontal, dp(8), horizontal, dp(8));
        mList.addView(header, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
    }

    private void bind(@NonNull View rowView, @NonNull Entry entry) {
        final ProgramStatusRecord record = entry.record;
        final TextView mark = rowView.findViewById(R.id.program_status_record_mark);
        final TextView headline = rowView.findViewById(R.id.program_status_record_headline);
        final TextView supporting = rowView.findViewById(R.id.program_status_record_supporting);
        final TextView state = rowView.findViewById(R.id.program_status_record_state);
        final LinearProgressIndicator progress =
                rowView.findViewById(R.id.program_status_record_progress);

        final String app = ProgramStatusSummary.displaySafe(record.app);
        final String title = ProgramStatusSummary.displaySafe(record.title);
        final String message = ProgramStatusSummary.displaySafe(record.msg);
        final String sessionTitle = sessionTitle(entry.session);
        final String headlineText = title != null ? title
                : app != null ? app
                : rowView.getContext().getString(R.string.session_overview_program_fallback);
        final String supportingText = message != null ? message
                : app != null && !app.equals(headlineText) ? app
                : sessionTitle;
        final String stateText = ProgramStatusSummary.statusLabel(record.state, record.kind);
        final int statusColor = statusColor(record.state, rowView);

        final int onSurface = MaterialColors.getColor(rowView,
                com.google.android.material.R.attr.colorOnSurface);
        final int onSurfaceVariant = MaterialColors.getColor(rowView,
                com.google.android.material.R.attr.colorOnSurfaceVariant);

        mark.setTextColor(statusColor);
        headline.setText(headlineText);
        headline.setTextColor("working".equals(record.state) ? statusColor : onSurface);
        if (supportingText == null) {
            supporting.setVisibility(View.GONE);
        } else {
            supporting.setText(supportingText);
            supporting.setTextColor(onSurfaceVariant);
            supporting.setVisibility(View.VISIBLE);
        }

        state.setText(stateText);
        state.setTextColor(statusColor);
        state.setVisibility(stateText.isEmpty() ? View.GONE : View.VISIBLE);

        if (record.progress >= 0) {
            progress.setIndicatorColor(statusColor);
            progress.setProgressCompat(record.progress, false);
            progress.setVisibility(View.VISIBLE);
        } else {
            progress.setVisibility(View.GONE);
        }

        final StringBuilder description = new StringBuilder(headlineText);
        if (supportingText != null) {
            description.append(", ").append(supportingText);
        }
        if (!stateText.isEmpty()) {
            description.append(", ").append(stateText);
        }
        description.append(", ").append(sessionTitle);
        rowView.setContentDescription(description);

        rowView.setOnClickListener(view -> {
            dismiss();
            mOnSelect.onSelect(entry.session);
        });
    }

    private int statusColor(@Nullable String state, @NonNull View view) {
        if ("blocked".equals(state) || "error".equals(state)) {
            return MaterialColors.getColor(view,
                    com.google.android.material.R.attr.colorError);
        }
        if ("done".equals(state)) {
            return MaterialColors.getColor(view,
                    com.google.android.material.R.attr.colorSecondary);
        }
        if ("working".equals(state)) {
            return MaterialColors.getColor(view,
                    com.google.android.material.R.attr.colorPrimary);
        }
        return MaterialColors.getColor(view,
                com.google.android.material.R.attr.colorOnSurfaceVariant);
    }

    /** The tab title the reference uses for an entry: session name, then OSC title. */
    @NonNull
    private static String sessionTitle(@NonNull TerminalSession session) {
        final String name = session.mSessionName;
        if (name != null && !name.isEmpty()) {
            return name;
        }
        final String title = session.getTitle();
        return title != null && !title.isEmpty() ? title : "Terminal";
    }

    /** Everything the rows display, so a refresh with the same state keeps scroll position. */
    private static long signature(@NonNull List<Entry> entries) {
        long hash = 17L;
        for (Entry entry : entries) {
            hash = 31L * hash + valueHash(entry.session.mHandle);
            hash = 31L * hash + valueHash(sessionTitle(entry.session));
            hash = 31L * hash + entry.rank;
            hash = 31L * hash + valueHash(entry.record.id);
            hash = 31L * hash + valueHash(entry.record.state);
            hash = 31L * hash + valueHash(entry.record.kind);
            hash = 31L * hash + entry.record.progress;
            hash = 31L * hash + entry.record.updated;
            hash = 31L * hash + valueHash(entry.record.app);
            hash = 31L * hash + valueHash(entry.record.title);
            hash = 31L * hash + valueHash(entry.record.msg);
        }
        return hash;
    }

    private static int valueHash(@Nullable String value) {
        return value == null ? 0 : value.hashCode();
    }

    private int dp(int value) {
        return Math.round(value * mList.getResources().getDisplayMetrics().density);
    }

    private static final class Entry {
        final TerminalSession session;
        final ProgramStatusRecord record;
        final int rank;

        Entry(TerminalSession session, ProgramStatusRecord record, int rank) {
            this.session = session;
            this.record = record;
            this.rank = rank;
        }
    }
}
