package com.termux.app.fragments.settings.termux;

import android.content.Context;
import android.content.DialogInterface;
import android.view.View;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.TextView;

import androidx.annotation.Keep;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.termux.R;
import com.termux.app.terminal.shared.Osc133TabFilter;
import com.termux.app.terminal.ui.TermuxActivityBroadcastManager;
import com.termux.shared.termux.settings.preferences.TermuxAppSharedPreferences;

import java.util.List;

/**
 * Lists the tab prefix rules that suppress OSC 133 notifications, the OSC 133 tab status and/or
 * the scrollbar prompt marks, and edits one rule. Adding, changing or deleting a rule saves it
 * immediately.
 */
@Keep
public class Osc133FiltersDialogFragment extends PrefixFilterListDialogFragment<Osc133TabFilter> {

    public static final String TAG = "osc133_filters";

    @Override
    protected int emptyTextRes() {
        return R.string.termux_osc133_filters_empty;
    }

    @Override
    protected int dialogTitleRes() {
        return R.string.termux_osc133_filters_dialog_title;
    }

    @Override
    protected int addButtonRes() {
        return R.string.termux_osc133_filter_add;
    }

    @Override
    protected int closeButtonRes() {
        return R.string.termux_osc133_filters_close;
    }

    @NonNull
    @Override
    protected List<Osc133TabFilter> loadFilters(@NonNull TermuxAppSharedPreferences prefs) {
        return Osc133TabFilter.parse(prefs.getOsc133PrefixFilters(false));
    }

    @Override
    protected void persistFilters(@NonNull TermuxAppSharedPreferences prefs,
                                  @NonNull List<Osc133TabFilter> filters) {
        prefs.setOsc133PrefixFilters(Osc133TabFilter.serialize(filters));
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
    protected String prefixOf(@NonNull Osc133TabFilter filter) {
        return filter.getPrefix();
    }

    @NonNull
    @Override
    protected CharSequence modeSummary(@NonNull Osc133TabFilter filter) {
        if (filter.excludesScrollbarMarks()) {
            final String separator = getString(R.string.termux_osc133_filter_modes_separator);
            final String marks = getString(R.string.termux_osc133_filter_mode_scrollbar_marks);
            if (filter.excludesNotifications() && filter.excludesStatuses()) {
                return getString(R.string.termux_osc133_filter_modes_both) + separator + marks;
            }
            if (filter.excludesNotifications()) {
                return getString(R.string.termux_osc133_filter_mode_notifications)
                    + separator + marks;
            }
            if (filter.excludesStatuses()) {
                return getString(R.string.termux_osc133_filter_mode_statuses)
                    + separator + marks;
            }
            return marks;
        }
        if (filter.excludesNotifications() && filter.excludesStatuses()) {
            return getString(R.string.termux_osc133_filter_modes_both);
        }
        return getString(filter.excludesNotifications()
            ? R.string.termux_osc133_filter_mode_notifications
            : R.string.termux_osc133_filter_mode_statuses);
    }

    private int indexOfPrefix(@NonNull String prefix) {
        for (int i = 0; i < mFilters.size(); i++) {
            if (mFilters.get(i).getPrefix().equals(prefix)) {
                return i;
            }
        }
        return -1;
    }

    private static void prefillFilter(Osc133TabFilter current, CheckBox notificationsBox,
                                      CheckBox statusesBox, CheckBox scrollbarMarksBox,
                                      EditText prefixInput) {
        if (current == null) {
            return;
        }
        notificationsBox.setChecked(current.excludesNotifications());
        statusesBox.setChecked(current.excludesStatuses());
        scrollbarMarksBox.setChecked(current.excludesScrollbarMarks());
        prefixInput.setText(current.getPrefix());
        prefixInput.setSelection(prefixInput.length());
    }

    @Override
    protected void openFilterDialog(int position) {
        boolean editing = position >= 0 && position < mFilters.size();
        Osc133TabFilter current = editing ? mFilters.get(position) : null;

        Context context = requireContext();
        View view = getLayoutInflater().inflate(R.layout.dialog_osc133_filter, null);
        CheckBox notificationsBox = view.findViewById(R.id.osc133_filter_notifications);
        CheckBox statusesBox = view.findViewById(R.id.osc133_filter_statuses);
        CheckBox scrollbarMarksBox = view.findViewById(R.id.osc133_filter_scrollbar_marks);
        EditText prefixInput = view.findViewById(R.id.osc133_filter_prefix);
        TextView errorText = view.findViewById(R.id.osc133_filter_error);

        prefillFilter(current, notificationsBox, statusesBox, scrollbarMarksBox, prefixInput);

        AlertDialog dialog = new MaterialAlertDialogBuilder(context,
            R.style.ThemeOverlay_TermuxActivity_Dialog)
            .setTitle(R.string.termux_osc133_filter_dialog_title)
            .setView(view)
            .setPositiveButton(editing ? R.string.termux_osc133_filter_save
                : R.string.termux_osc133_filter_add, null)
            .setNegativeButton(android.R.string.cancel, null)
            .create();

        notificationsBox.setOnCheckedChangeListener((button, checked) ->
            errorText.setVisibility(View.GONE));
        statusesBox.setOnCheckedChangeListener((button, checked) ->
            errorText.setVisibility(View.GONE));
        scrollbarMarksBox.setOnCheckedChangeListener((button, checked) ->
            errorText.setVisibility(View.GONE));

        dialog.setOnShowListener(d -> {
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener(v -> {
                String prefix = prefixInput.getText().toString().trim();
                if (prefix.isEmpty()) {
                    prefixInput.setError(getString(R.string.termux_osc133_filter_prefix_required));
                    return;
                }
                boolean notifications = notificationsBox.isChecked();
                boolean statuses = statusesBox.isChecked();
                boolean scrollbarMarks = scrollbarMarksBox.isChecked();
                if (!notifications && !statuses && !scrollbarMarks) {
                    errorText.setText(R.string.termux_osc133_filter_mode_required);
                    errorText.setVisibility(View.VISIBLE);
                    return;
                }
                errorText.setVisibility(View.GONE);

                Osc133TabFilter filter = new Osc133TabFilter(prefix, notifications, statuses,
                    scrollbarMarks);
                int existing = indexOfPrefix(prefix);
                if (existing >= 0 && existing != position) {
                    prefixInput.setError(getString(R.string.termux_osc133_filter_duplicate));
                    return;
                }

                if (editing) {
                    mFilters.set(position, filter);
                } else {
                    mFilters.add(filter);
                }
                saveFilters();
                notifyFiltersChanged();
                dialog.dismiss();
            });

            prefixInput.requestFocus();
            dialog.getWindow().setSoftInputMode(
                WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE
                    | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
            InputMethodManager imm =
                (InputMethodManager) context.getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) {
                imm.showSoftInput(prefixInput, InputMethodManager.SHOW_IMPLICIT);
            }
        });

        dialog.show();
    }

    public Osc133FiltersDialogFragment() {}
}
