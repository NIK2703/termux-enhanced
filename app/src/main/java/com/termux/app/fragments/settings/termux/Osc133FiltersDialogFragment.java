package com.termux.app.fragments.settings.termux;

import android.app.Dialog;
import android.content.Context;
import android.content.DialogInterface;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.BaseAdapter;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.TextView;

import androidx.annotation.Keep;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.fragment.app.DialogFragment;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.termux.R;
import com.termux.app.terminal.shared.Osc133TabFilter;
import com.termux.app.terminal.ui.TermuxActivityBroadcastManager;
import com.termux.shared.termux.settings.preferences.TermuxAppSharedPreferences;

import java.util.ArrayList;
import java.util.List;

/**
 * Lists the tab prefix rules that suppress OSC 133 notifications and/or the OSC 133 tab status
 * and edits one rule. Adding, changing or deleting a rule saves it immediately.
 */
@Keep
public class Osc133FiltersDialogFragment extends DialogFragment {

    public static final String TAG = "osc133_filters";

    private final List<Osc133TabFilter> mFilters = new ArrayList<>();
    private TermuxAppSharedPreferences mPrefs;
    private BaseAdapter mAdapter;

    @NonNull
    @Override
    public Dialog onCreateDialog(@Nullable Bundle savedInstanceState) {
        Context context = requireContext();
        mPrefs = TermuxAppSharedPreferences.build(context);
        if (mPrefs != null)
        {
            mFilters.addAll(Osc133TabFilter.parse(
                mPrefs.getOsc133PrefixFilters(false)));
        }

        mAdapter = new BaseAdapter() {
            @Override
            public boolean areAllItemsEnabled() {
                return false;
            }

            @Override
            public int getCount() {
                // One row for the empty state.
                return mFilters.isEmpty() ? 1 : mFilters.size();
            }

            @Override
            public Object getItem(int position) {
                return mFilters.isEmpty() ? null : mFilters.get(position);
            }

            @Override
            public long getItemId(int position) {
                return position;
            }

            @Override
            public boolean isEnabled(int position) {
                return !mFilters.isEmpty();
            }

            @Override
            public View getView(int position, View convertView, ViewGroup parent) {
                View row = convertView != null ? convertView
                    : getLayoutInflater().inflate(R.layout.item_notification_filter, parent, false);
                TextView modeText = row.findViewById(R.id.notification_filter_mode);
                TextView prefixText = row.findViewById(R.id.notification_filter_prefix);
                ImageButton delete = row.findViewById(R.id.notification_filter_delete);

                if (mFilters.isEmpty()) {
                    modeText.setVisibility(View.GONE);
                    prefixText.setText(R.string.termux_osc133_filters_empty);
                    prefixText.setGravity(Gravity.CENTER);
                    delete.setVisibility(View.GONE);
                    delete.setOnClickListener(null);
                    row.setClickable(false);
                    row.setOnClickListener(null);
                    return row;
                }

                Osc133TabFilter filter = mFilters.get(position);
                modeText.setVisibility(View.VISIBLE);
                modeText.setText(modeSummary(filter));
                prefixText.setText(filter.getPrefix());
                prefixText.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
                delete.setVisibility(View.VISIBLE);
                delete.setOnClickListener(v -> deleteFilter(filter));
                // The row itself opens the editor: the delete button's click handling makes the
                // list skip its own item-click path for rows that contain focusable children.
                row.setClickable(true);
                row.setOnClickListener(v -> openFilterDialog(position));
                return row;
            }
        };

        MaterialAlertDialogBuilder builder = new MaterialAlertDialogBuilder(context,
            R.style.ThemeOverlay_TermuxActivity_Dialog)
            .setTitle(R.string.termux_osc133_filters_dialog_title)
            .setAdapter(mAdapter, null)
            .setPositiveButton(R.string.termux_osc133_filter_add, null)
            .setNegativeButton(R.string.termux_osc133_filters_close, null);

        AlertDialog dialog = builder.create();
        dialog.setOnShowListener(d -> {
            // The add button opens another dialog, so it must not dismiss this one first.
            dialog.getButton(DialogInterface.BUTTON_POSITIVE)
                .setOnClickListener(v -> openFilterDialog(-1));
            // Rows carry their own click listener and spacing; the dialog's default separators
            // would double the spacing.
            dialog.getListView().setDivider(null);
            dialog.getListView().setDividerHeight(0);
        });
        return dialog;
    }

    private String modeSummary(@NonNull Osc133TabFilter filter) {
        if (filter.excludesNotifications() && filter.excludesStatuses()) {
            return getString(R.string.termux_osc133_filter_modes_both);
        }
        return getString(filter.excludesNotifications()
            ? R.string.termux_osc133_filter_mode_notifications
            : R.string.termux_osc133_filter_mode_statuses);
    }

    private void saveFilters() {
        if (mPrefs != null)
        {
            mPrefs.setOsc133PrefixFilters(Osc133TabFilter.serialize(mFilters));
        }
        Context context = getContext();
        if (context != null) {
            TermuxActivityBroadcastManager.notifyOsc133FiltersChanged(context);
        }
    }

    private void deleteFilter(@NonNull Osc133TabFilter filter) {
        mFilters.remove(filter);
        saveFilters();
        mAdapter.notifyDataSetChanged();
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
                                      CheckBox statusesBox, EditText prefixInput) {
        if (current == null) {
            return;
        }
        notificationsBox.setChecked(current.excludesNotifications());
        statusesBox.setChecked(current.excludesStatuses());
        prefixInput.setText(current.getPrefix());
        prefixInput.setSelection(prefixInput.length());
    }

    /** {@code position < 0} adds a rule; otherwise edits the one at that position. */
    private void openFilterDialog(int position) {
        boolean editing = position >= 0 && position < mFilters.size();
        Osc133TabFilter current = editing ? mFilters.get(position) : null;

        Context context = requireContext();
        View view = getLayoutInflater().inflate(R.layout.dialog_osc133_filter, null);
        CheckBox notificationsBox = view.findViewById(R.id.osc133_filter_notifications);
        CheckBox statusesBox = view.findViewById(R.id.osc133_filter_statuses);
        EditText prefixInput = view.findViewById(R.id.osc133_filter_prefix);
        TextView errorText = view.findViewById(R.id.osc133_filter_error);

        prefillFilter(current, notificationsBox, statusesBox, prefixInput);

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

        dialog.setOnShowListener(d -> {
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener(v -> {
                String prefix = prefixInput.getText().toString().trim();
                if (prefix.isEmpty()) {
                    prefixInput.setError(getString(R.string.termux_osc133_filter_prefix_required));
                    return;
                }
                boolean notifications = notificationsBox.isChecked();
                boolean statuses = statusesBox.isChecked();
                if (!notifications && !statuses) {
                    errorText.setText(R.string.termux_osc133_filter_mode_required);
                    errorText.setVisibility(View.VISIBLE);
                    return;
                }
                errorText.setVisibility(View.GONE);

                Osc133TabFilter filter = new Osc133TabFilter(prefix, notifications, statuses);
                int existing = indexOfPrefix(prefix);
                if (existing >= 0 && existing != position) {
                    prefixInput.setError(getString(R.string.termux_osc133_filter_duplicate));
                    return;
                }

                if (editing) {
                    mFilters.set(position, filter);
                }
                else {
                    mFilters.add(filter);
                }
                saveFilters();
                mAdapter.notifyDataSetChanged();
                dialog.dismiss();
            });

            prefixInput.requestFocus();
            dialog.getWindow().setSoftInputMode(
                WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE
                    | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
            InputMethodManager imm = (InputMethodManager) context.getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) {
                imm.showSoftInput(prefixInput, InputMethodManager.SHOW_IMPLICIT);
            }
        });

        dialog.show();
    }

    public Osc133FiltersDialogFragment() {}
}
