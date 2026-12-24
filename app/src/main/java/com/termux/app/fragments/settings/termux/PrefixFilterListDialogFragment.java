package com.termux.app.fragments.settings.termux;

import android.app.Dialog;
import android.content.Context;
import android.content.DialogInterface;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.ImageButton;
import android.widget.TextView;

import androidx.annotation.Keep;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.StringRes;
import androidx.appcompat.app.AlertDialog;
import androidx.fragment.app.DialogFragment;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.termux.R;
import com.termux.shared.termux.settings.preferences.TermuxAppSharedPreferences;

import java.util.ArrayList;
import java.util.List;

/**
 * Shared list dialog for prefix-based filter rules. Subclasses supply the rule model, its
 * persistence and the editor; the list row layout, empty state, add/close buttons and delete
 * behavior stay in one place.
 */
@Keep
abstract class PrefixFilterListDialogFragment<T> extends DialogFragment {

    protected final List<T> mFilters = new ArrayList<>();
    @Nullable
    protected TermuxAppSharedPreferences mPrefs;
    @Nullable
    protected BaseAdapter mAdapter;

    @StringRes
    protected abstract int emptyTextRes();

    @StringRes
    protected abstract int dialogTitleRes();

    @StringRes
    protected abstract int addButtonRes();

    @StringRes
    protected abstract int closeButtonRes();

    @NonNull
    protected abstract List<T> loadFilters(@NonNull TermuxAppSharedPreferences prefs);

    protected abstract void persistFilters(@NonNull TermuxAppSharedPreferences prefs,
                                           @NonNull List<T> filters);

    @NonNull
    protected abstract String prefixOf(@NonNull T filter);

    @NonNull
    protected abstract CharSequence modeSummary(@NonNull T filter);

    /** Open the editor for the rule at {@code position}, or add one when {@code position < 0}. */
    protected abstract void openFilterDialog(int position);

    /** Called after the list has been persisted; subclasses may broadcast the change. */
    protected void onFiltersChanged() { }

    @NonNull
    @Override
    public Dialog onCreateDialog(@Nullable Bundle savedInstanceState) {
        Context context = requireContext();
        mPrefs = TermuxAppSharedPreferences.build(context);
        if (mPrefs != null) {
            mFilters.addAll(loadFilters(mPrefs));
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
                    prefixText.setText(emptyTextRes());
                    prefixText.setGravity(Gravity.CENTER);
                    delete.setVisibility(View.GONE);
                    delete.setOnClickListener(null);
                    row.setClickable(false);
                    row.setOnClickListener(null);
                    return row;
                }

                T filter = mFilters.get(position);
                CharSequence summary = modeSummary(filter);
                if (summary.length() == 0) {
                    modeText.setVisibility(View.GONE);
                } else {
                    modeText.setVisibility(View.VISIBLE);
                    modeText.setText(summary);
                }
                prefixText.setText(prefixOf(filter));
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
            .setTitle(dialogTitleRes())
            .setAdapter(mAdapter, null)
            .setPositiveButton(addButtonRes(), null)
            .setNegativeButton(closeButtonRes(), null);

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

    protected final void saveFilters() {
        if (mPrefs != null) {
            persistFilters(mPrefs, mFilters);
        }
        onFiltersChanged();
    }

    protected final void deleteFilter(@NonNull T filter) {
        mFilters.remove(filter);
        saveFilters();
        if (mAdapter != null) {
            mAdapter.notifyDataSetChanged();
        }
    }

    protected final void notifyFiltersChanged() {
        if (mAdapter != null) {
            mAdapter.notifyDataSetChanged();
        }
    }
}
