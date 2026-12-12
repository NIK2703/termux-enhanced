package com.termux.app.terminal.overview;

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
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Bottom sheet listing every OSC 7501 record for one terminal.
 *
 * <p>This is the XML counterpart of the reference {@code ProgramStatusSheet}: records nest by
 * their id path ({@code build} contains {@code build/compile}), each level sorts by urgency and
 * then recency, and a row shows the title, supporting text, optional progress and the state label.
 * The sheet follows the terminal's record list while it is open; the controller calls
 * {@link #refresh()} from the overview's title refresh path.</p>
 *
 * <p>The transcript line on the card stays the root record. Only this sheet exposes the full
 * tree, so the compact line never depends on whichever sub-task updated last.</p>
 */
public final class ProgramStatusSheet {

    private static final int INDENT_DP = 16;

    private final Activity mActivity;
    private final LayoutInflater mInflater;
    private final BottomSheetDialog mDialog;
    private final LinearLayout mList;

    @Nullable
    private TerminalSession mSession;
    /** Newest record update the user has already looked at, for Done ordering. */
    private long mSeenThrough;
    /** Cheap guard so unrelated overview refreshes do not rebuild the list and reset scroll. */
    private long mRenderedSignature;

    public ProgramStatusSheet(@NonNull Activity activity) {
        mActivity = activity;
        mInflater = LayoutInflater.from(activity);
        mDialog = new BottomSheetDialog(activity);
        mDialog.setContentView(R.layout.dialog_program_status);
        mDialog.setOnDismissListener(dialog -> {
            mSession = null;
            mSeenThrough = 0L;
        });
        mList = mDialog.findViewById(R.id.program_status_list);
    }

    /** Show the sheet for {@code session}, or switch the open sheet to it. */
    public void show(@NonNull TerminalSession session) {
        if (mActivity.isFinishing() || mActivity.isDestroyed()) {
            return;
        }

        if (mDialog.isShowing() && mSession == session) {
            render(session.getProgramStatusRecords());
            return;
        }

        mSession = session;
        mSeenThrough = 0L;
        mSeenThrough = maxUpdated(session.getProgramStatusRecords());
        session.markProgramStatusSeen();
        render(session.getProgramStatusRecords());
        if (!mDialog.isShowing()) {
            mDialog.show();
        }
    }

    /** Re-read the open session's records. A no-op while the sheet is closed. */
    public void refresh() {
        if (!mDialog.isShowing() || mSession == null) {
            return;
        }
        render(mSession.getProgramStatusRecords());
    }

    public boolean isShowingFor(@NonNull TerminalSession session) {
        return mDialog.isShowing() && mSession == session;
    }

    public void dismiss() {
        if (mDialog.isShowing()) {
            mDialog.dismiss();
        }
    }

    private void render(@Nullable List<ProgramStatusRecord> records) {
        final List<ProgramStatusRecord> source = records == null
                ? Collections.emptyList() : records;
        final long signature = signature(source, mSeenThrough);
        if (signature == mRenderedSignature && mList.getChildCount() > 0) {
            return;
        }
        mRenderedSignature = signature;

        mList.removeAllViews();
        final List<Row> rows = orderedRows(source, mSeenThrough);
        if (rows.isEmpty()) {
            final TextView empty = new TextView(mList.getContext());
            empty.setText(R.string.session_overview_no_agents);
            empty.setTextColor(MaterialColors.getColor(mList,
                    com.google.android.material.R.attr.colorOnSurfaceVariant));
            final int padding = dp(16);
            empty.setPadding(padding, padding, padding, padding);
            mList.addView(empty, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT));
            return;
        }

        for (Row row : rows) {
            final View item = mInflater.inflate(R.layout.item_program_status_record, mList, false);
            bind(item, row);
            mList.addView(item);
        }
    }

    private void bind(@NonNull View rowView, @NonNull Row row) {
        final ProgramStatusRecord record = row.record;
        final TextView mark = rowView.findViewById(R.id.program_status_record_mark);
        final TextView headline = rowView.findViewById(R.id.program_status_record_headline);
        final TextView supporting = rowView.findViewById(R.id.program_status_record_supporting);
        final TextView state = rowView.findViewById(R.id.program_status_record_state);
        final LinearProgressIndicator progress =
                rowView.findViewById(R.id.program_status_record_progress);

        final String app = ProgramStatusSummary.displaySafe(record.app);
        final String title = ProgramStatusSummary.displaySafe(record.title);
        final String message = ProgramStatusSummary.displaySafe(record.msg);
        final String headlineText = title != null ? title
                : app != null ? app
                : rowView.getContext().getString(R.string.session_overview_program_fallback);
        final String supportingText = message != null ? message
                : app != null && !app.equals(headlineText) ? app : null;
        final String stateText = ProgramStatusSummary.statusLabel(record.state, record.kind);
        final int statusColor = statusColor(record.state, rowView);

        final int onSurface = MaterialColors.getColor(rowView,
                com.google.android.material.R.attr.colorOnSurface);
        final int onSurfaceVariant = MaterialColors.getColor(rowView,
                com.google.android.material.R.attr.colorOnSurfaceVariant);

        // The reference indents children by 16dp per path segment under their parent.
        rowView.setPaddingRelative(
                rowView.getPaddingStart() + dp(INDENT_DP) * row.depth,
                rowView.getPaddingTop(),
                rowView.getPaddingEnd(),
                rowView.getPaddingBottom());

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

        final boolean showProgress = record.progress >= 0
                && ("working".equals(record.state) || "blocked".equals(record.state));
        if (showProgress) {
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
        rowView.setContentDescription(description);

        // The reference closes the sheet when a row is tapped; the terminal is already the card
        // the sheet was opened from.
        rowView.setOnClickListener(view -> dismiss());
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

    /** Records nested under their parent path. Each level is ordered by urgency, then recency. */
    private static List<Row> orderedRows(@NonNull List<ProgramStatusRecord> records,
                                         long seenThrough) {
        final Set<String> ids = new HashSet<>();
        for (ProgramStatusRecord record : records) {
            ids.add(record.id);
        }

        final Map<String, List<ProgramStatusRecord>> childrenByParent = new HashMap<>();
        final List<ProgramStatusRecord> topLevel = new ArrayList<>();
        for (ProgramStatusRecord record : records) {
            final String id = record.id;
            final String parent = parentOf(id);
            if (id.indexOf('/') >= 0 && ids.contains(parent)) {
                List<ProgramStatusRecord> children = childrenByParent.get(parent);
                if (children == null) {
                    children = new ArrayList<>();
                    childrenByParent.put(parent, children);
                }
                children.add(record);
            } else {
                topLevel.add(record);
            }
        }

        final Comparator<ProgramStatusRecord> byUrgency = (left, right) -> {
            final int leftRank = ProgramStatusSummary.urgencyRank(
                    left.state, left.updated, seenThrough);
            final int rightRank = ProgramStatusSummary.urgencyRank(
                    right.state, right.updated, seenThrough);
            if (leftRank != rightRank) {
                return Integer.compare(rightRank, leftRank);
            }
            return Long.compare(right.updated, left.updated);
        };

        final List<Row> rows = new ArrayList<>(records.size());
        topLevel.sort(byUrgency);
        for (ProgramStatusRecord record : topLevel) {
            visit(record, 0, childrenByParent, byUrgency, rows);
        }
        return rows;
    }

    private static void visit(@NonNull ProgramStatusRecord record, int depth,
                              @NonNull Map<String, List<ProgramStatusRecord>> childrenByParent,
                              @NonNull Comparator<ProgramStatusRecord> byUrgency,
                              @NonNull List<Row> rows) {
        rows.add(new Row(record, depth));
        final List<ProgramStatusRecord> children = childrenByParent.get(record.id);
        if (children == null) {
            return;
        }
        children.sort(byUrgency);
        for (ProgramStatusRecord child : children) {
            visit(child, depth + 1, childrenByParent, byUrgency, rows);
        }
    }

    private static String parentOf(@NonNull String id) {
        final int slash = id.lastIndexOf('/');
        return slash < 0 ? "" : id.substring(0, slash);
    }

    private long maxUpdated(@NonNull List<ProgramStatusRecord> records) {
        long max = mSeenThrough;
        for (ProgramStatusRecord record : records) {
            max = Math.max(max, record.updated);
        }
        return max;
    }

    /** Everything the rows display, so a refresh with the same state keeps scroll position. */
    private static long signature(@NonNull List<ProgramStatusRecord> records, long seenThrough) {
        long hash = 17L;
        hash = 31L * hash + seenThrough;
        for (ProgramStatusRecord record : records) {
            hash = 31L * hash + valueHash(record.id);
            hash = 31L * hash + valueHash(record.state);
            hash = 31L * hash + valueHash(record.kind);
            hash = 31L * hash + record.progress;
            hash = 31L * hash + record.updated;
            hash = 31L * hash + valueHash(record.app);
            hash = 31L * hash + valueHash(record.title);
            hash = 31L * hash + valueHash(record.msg);
        }
        return hash;
    }

    private static int valueHash(@Nullable String value) {
        return value == null ? 0 : value.hashCode();
    }

    private int dp(int value) {
        return Math.round(value * mList.getResources().getDisplayMetrics().density);
    }

    private static final class Row {
        final ProgramStatusRecord record;
        final int depth;

        Row(ProgramStatusRecord record, int depth) {
            this.record = record;
            this.depth = depth;
        }
    }
}
