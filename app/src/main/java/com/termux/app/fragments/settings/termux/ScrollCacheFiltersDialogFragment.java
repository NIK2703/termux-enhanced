package com.termux.app.fragments.settings.termux;

import android.content.Context;
import android.content.DialogInterface;
import android.view.View;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;

import androidx.annotation.Keep;
import androidx.annotation.NonNull;
import androidx.appcompat.app.AlertDialog;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.termux.R;
import com.termux.app.terminal.shared.ScrollCachePrefixFilter;
import com.termux.shared.termux.settings.preferences.TermuxAppSharedPreferences;

import java.util.List;

/**
 * Lists the tab prefix rules that keep the heavy scroll caches disabled and edits one rule.
 * Adding, changing or deleting a rule saves it immediately.
 */
@Keep
public class ScrollCacheFiltersDialogFragment
    extends PrefixFilterListDialogFragment<ScrollCachePrefixFilter> {

    public static final String TAG = "scroll_cache_filters";

    @Override
    protected int emptyTextRes() {
        return R.string.termux_scroll_cache_filters_empty;
    }

    @Override
    protected int dialogTitleRes() {
        return R.string.termux_scroll_cache_filters_dialog_title;
    }

    @Override
    protected int addButtonRes() {
        return R.string.termux_scroll_cache_filter_add;
    }

    @Override
    protected int closeButtonRes() {
        return R.string.termux_scroll_cache_filters_close;
    }

    @NonNull
    @Override
    protected List<ScrollCachePrefixFilter> loadFilters(
        @NonNull TermuxAppSharedPreferences prefs) {
        return ScrollCachePrefixFilter.parse(prefs.getScrollCacheExcludedPrefixes(false));
    }

    @Override
    protected void persistFilters(@NonNull TermuxAppSharedPreferences prefs,
                                  @NonNull List<ScrollCachePrefixFilter> filters) {
        prefs.setScrollCacheExcludedPrefixes(ScrollCachePrefixFilter.serialize(filters));
    }

    @NonNull
    @Override
    protected String prefixOf(@NonNull ScrollCachePrefixFilter filter) {
        return filter.getPrefix();
    }

    @NonNull
    @Override
    protected CharSequence modeSummary(@NonNull ScrollCachePrefixFilter filter) {
        return "";
    }

    @Override
    protected void openFilterDialog(int position) {
        boolean editing = position >= 0 && position < mFilters.size();
        ScrollCachePrefixFilter current = editing ? mFilters.get(position) : null;

        Context context = requireContext();
        View view = getLayoutInflater().inflate(R.layout.dialog_scroll_cache_filter, null);
        EditText prefixInput = view.findViewById(R.id.scroll_cache_filter_prefix);
        if (current != null) {
            prefixInput.setText(current.getPrefix());
            prefixInput.setSelection(prefixInput.length());
        }

        AlertDialog dialog = new MaterialAlertDialogBuilder(context,
            R.style.ThemeOverlay_TermuxActivity_Dialog)
            .setTitle(R.string.termux_scroll_cache_filter_dialog_title)
            .setView(view)
            .setPositiveButton(editing ? R.string.termux_scroll_cache_filter_save
                : R.string.termux_scroll_cache_filter_add, null)
            .setNegativeButton(android.R.string.cancel, null)
            .create();

        dialog.setOnShowListener(d -> {
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener(v -> {
                String prefix = prefixInput.getText().toString().trim();
                if (prefix.isEmpty()) {
                    prefixInput.setError(
                        getString(R.string.termux_scroll_cache_filter_prefix_required));
                    return;
                }

                ScrollCachePrefixFilter filter = new ScrollCachePrefixFilter(prefix);
                int existing = mFilters.indexOf(filter);
                if (existing >= 0 && existing != position) {
                    prefixInput.setError(
                        getString(R.string.termux_scroll_cache_filter_duplicate));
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

    public ScrollCacheFiltersDialogFragment() {}
}
