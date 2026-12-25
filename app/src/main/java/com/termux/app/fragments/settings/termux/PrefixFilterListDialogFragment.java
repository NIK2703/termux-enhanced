package com.termux.app.fragments.settings.termux;

import android.app.Dialog;
import android.content.Context;
import android.content.DialogInterface;
import android.os.Bundle;
import android.view.Gravity;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.EditText;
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
import java.util.function.BiConsumer;
import java.util.function.Function;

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

    /** Chrome strings shared by the list dialog and the rule editor. */
    protected static final class DialogStrings {
        @StringRes final int emptyText;
        @StringRes final int dialogTitle;
        @StringRes final int addButton;
        @StringRes final int closeButton;
        @StringRes final int filterDialogTitle;
        @StringRes final int saveButton;
        @StringRes final int prefixRequired;
        @StringRes final int duplicateFilter;

        DialogStrings(@StringRes int emptyText, @StringRes int dialogTitle,
                      @StringRes int addButton, @StringRes int closeButton,
                      @StringRes int filterDialogTitle, @StringRes int saveButton,
                      @StringRes int prefixRequired, @StringRes int duplicateFilter) {
            this.emptyText = emptyText;
            this.dialogTitle = dialogTitle;
            this.addButton = addButton;
            this.closeButton = closeButton;
            this.filterDialogTitle = filterDialogTitle;
            this.saveButton = saveButton;
            this.prefixRequired = prefixRequired;
            this.duplicateFilter = duplicateFilter;
        }
    }

    private final DialogStrings mStrings;
    private final Function<TermuxAppSharedPreferences, List<T>> mLoader;
    private final BiConsumer<TermuxAppSharedPreferences, List<T>> mSaver;
    private final Function<T, String> mPrefixOf;

    protected PrefixFilterListDialogFragment(@NonNull DialogStrings strings,
                                             @NonNull Function<TermuxAppSharedPreferences, List<T>> loader,
                                             @NonNull BiConsumer<TermuxAppSharedPreferences, List<T>> saver,
                                             @NonNull Function<T, String> prefixOf) {
        mStrings = strings;
        mLoader = loader;
        mSaver = saver;
        mPrefixOf = prefixOf;
    }

    @NonNull
    protected final String prefixOf(@NonNull T filter) {
        return mPrefixOf.apply(filter);
    }

    @NonNull
    protected abstract CharSequence modeSummary(@NonNull T filter);

    /** Open the editor for the rule at {@code position}, or add one when {@code position < 0}. */
    protected abstract void openFilterDialog(int position);

    /** The rule being edited at {@code position}, or {@code null} when adding a new one. */
    @Nullable
    protected final T filterAt(int position) {
        return position >= 0 && position < mFilters.size() ? mFilters.get(position) : null;
    }

    /** Fill the prefix field from an existing rule and put the caret at its end. */
    protected final void setPrefixInput(@NonNull EditText prefixInput, @Nullable T filter) {
        if (filter == null) {
            return;
        }
        prefixInput.setText(prefixOf(filter));
        prefixInput.setSelection(prefixInput.length());
    }

    /** Called after the list has been persisted; subclasses may broadcast the change. */
    protected void onFiltersChanged() { }

    @NonNull
    @Override
    public Dialog onCreateDialog(@Nullable Bundle savedInstanceState) {
        Context context = requireContext();
        mPrefs = TermuxAppSharedPreferences.build(context);
        if (mPrefs != null) {
            mFilters.addAll(mLoader.apply(mPrefs));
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
                    prefixText.setText(mStrings.emptyText);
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
            .setTitle(mStrings.dialogTitle)
            .setAdapter(mAdapter, null)
            .setPositiveButton(mStrings.addButton, null)
            .setNegativeButton(mStrings.closeButton, null);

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

    /**
     * Duplicate check for a candidate rule. Defaults to model equality; subclasses whose rules
     * allow the same prefix with different modes can override by prefix.
     */
    protected int findDuplicateIndex(@NonNull T filter, int editingPosition) {
        int existing = mFilters.indexOf(filter);
        return existing >= 0 && existing != editingPosition ? existing : -1;
    }

    /**
     * Show the prefilled editor view common to prefix rules: validates prefix presence and
     * duplicates, saves immediately and opens the keyboard on the prefix field.
     */
    protected final void showFilterEditorDialog(int position, @NonNull View view,
                                                @NonNull EditText prefixInput,
                                                @NonNull Function<String, T> factory) {
        final boolean editing = position >= 0 && position < mFilters.size();
        final Context context = requireContext();
        final AlertDialog dialog = new MaterialAlertDialogBuilder(context,
            R.style.ThemeOverlay_TermuxActivity_Dialog)
            .setTitle(mStrings.filterDialogTitle)
            .setView(view)
            .setPositiveButton(editing ? mStrings.saveButton : mStrings.addButton, null)
            .setNegativeButton(android.R.string.cancel, null)
            .create();

        dialog.setOnShowListener(d -> {
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener(v -> {
                String prefix = prefixInput.getText().toString().trim();
                if (prefix.isEmpty()) {
                    prefixInput.setError(getString(mStrings.prefixRequired));
                    return;
                }
                T filter = factory.apply(prefix);
                if (filter == null) {
                    return;
                }
                if (findDuplicateIndex(filter, position) >= 0) {
                    prefixInput.setError(getString(mStrings.duplicateFilter));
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
            prefixInput.setOnEditorActionListener((v, actionId, event) -> {
                if (actionId == EditorInfo.IME_ACTION_DONE) {
                    dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick();
                    return true;
                }
                return false;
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

    protected final void saveFilters() {
        if (mPrefs != null) {
            mSaver.accept(mPrefs, mFilters);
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
