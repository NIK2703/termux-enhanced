package com.termux.app.fragments.settings.termux;

import android.content.Context;
import android.view.View;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.TextView;

import androidx.annotation.Keep;
import androidx.annotation.NonNull;

import com.termux.R;
import com.termux.app.terminal.shared.Osc133TabFilter;
import com.termux.app.terminal.ui.TermuxActivityBroadcastManager;

/**
 * Lists the tab prefix rules that suppress OSC 133 notifications, the OSC 133 tab status and/or
 * the scrollbar prompt marks, and edits one rule. Adding, changing or deleting a rule saves it
 * immediately.
 */
@Keep
public class Osc133FiltersDialogFragment extends PrefixFilterListDialogFragment<Osc133TabFilter> {

    public static final String TAG = "osc133_filters";

    private static final DialogStrings STRINGS = new DialogStrings(
        R.string.termux_osc133_filters_empty,
        R.string.termux_osc133_filters_dialog_title,
        R.string.termux_osc133_filter_add,
        R.string.termux_osc133_filters_close,
        R.string.termux_osc133_filter_dialog_title,
        R.string.termux_osc133_filter_save,
        R.string.termux_osc133_filter_prefix_required,
        R.string.termux_osc133_filter_duplicate);

    public Osc133FiltersDialogFragment() {
        super(STRINGS,
            prefs -> Osc133TabFilter.parse(prefs.getOsc133PrefixFilters(false)),
            (prefs, filters) -> prefs.setOsc133PrefixFilters(Osc133TabFilter.serialize(filters)),
            Osc133TabFilter::getPrefix);
    }

    @Override
    protected void onFiltersChanged() {
        Context context = getContext();
        if (context != null) {
            TermuxActivityBroadcastManager.notifyOsc133FiltersChanged(context);
        }
    }

    @NonNull
    @Override
    protected CharSequence modeSummary(@NonNull Osc133TabFilter filter) {
        final StringBuilder summary = new StringBuilder();
        appendMode(summary, filter.excludesNotifications(),
            R.string.termux_osc133_filter_mode_notifications);
        appendMode(summary, filter.excludesStatuses(),
            R.string.termux_osc133_filter_mode_statuses);
        appendMode(summary, filter.excludesScrollbarMarks(),
            R.string.termux_osc133_filter_mode_scrollbar_marks);
        return summary;
    }

    private void appendMode(@NonNull StringBuilder summary, boolean enabled, int labelRes) {
        if (!enabled) {
            return;
        }
        if (summary.length() > 0) {
            summary.append(getString(R.string.termux_osc133_filter_modes_separator));
        }
        summary.append(getString(labelRes));
    }

    @Override
    protected int findDuplicateIndex(@NonNull Osc133TabFilter filter, int editingPosition) {
        String prefix = filter.getPrefix();
        for (int i = 0; i < mFilters.size(); i++) {
            if (i != editingPosition && mFilters.get(i).getPrefix().equals(prefix)) {
                return i;
            }
        }
        return -1;
    }

    private void prefillFilter(Osc133TabFilter current, CheckBox notificationsBox,
                               CheckBox statusesBox, CheckBox scrollbarMarksBox,
                               EditText prefixInput) {
        if (current == null) {
            return;
        }
        notificationsBox.setChecked(current.excludesNotifications());
        statusesBox.setChecked(current.excludesStatuses());
        scrollbarMarksBox.setChecked(current.excludesScrollbarMarks());
        setPrefixInput(prefixInput, current);
    }

    @Override
    protected void openFilterDialog(int position) {
        Osc133TabFilter current = filterAt(position);

        View view = getLayoutInflater().inflate(R.layout.dialog_osc133_filter, null);
        CheckBox notificationsBox = view.findViewById(R.id.osc133_filter_notifications);
        CheckBox statusesBox = view.findViewById(R.id.osc133_filter_statuses);
        CheckBox scrollbarMarksBox = view.findViewById(R.id.osc133_filter_scrollbar_marks);
        EditText prefixInput = view.findViewById(R.id.osc133_filter_prefix);
        TextView errorText = view.findViewById(R.id.osc133_filter_error);

        prefillFilter(current, notificationsBox, statusesBox, scrollbarMarksBox, prefixInput);

        notificationsBox.setOnCheckedChangeListener((button, checked) ->
            errorText.setVisibility(View.GONE));
        statusesBox.setOnCheckedChangeListener((button, checked) ->
            errorText.setVisibility(View.GONE));
        scrollbarMarksBox.setOnCheckedChangeListener((button, checked) ->
            errorText.setVisibility(View.GONE));

        showFilterEditorDialog(position, view, prefixInput, prefix -> {
            boolean notifications = notificationsBox.isChecked();
            boolean statuses = statusesBox.isChecked();
            boolean scrollbarMarks = scrollbarMarksBox.isChecked();
            if (!notifications && !statuses && !scrollbarMarks) {
                errorText.setText(R.string.termux_osc133_filter_mode_required);
                errorText.setVisibility(View.VISIBLE);
                return null;
            }
            errorText.setVisibility(View.GONE);
            return new Osc133TabFilter(prefix, notifications, statuses, scrollbarMarks);
        });
    }

}
