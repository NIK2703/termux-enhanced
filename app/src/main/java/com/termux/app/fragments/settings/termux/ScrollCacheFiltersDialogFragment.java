package com.termux.app.fragments.settings.termux;

import android.view.View;
import android.widget.EditText;

import androidx.annotation.Keep;
import androidx.annotation.NonNull;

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

    @Override
    protected int filterDialogTitleRes() {
        return R.string.termux_scroll_cache_filter_dialog_title;
    }

    @Override
    protected int saveButtonRes() {
        return R.string.termux_scroll_cache_filter_save;
    }

    @Override
    protected int prefixRequiredRes() {
        return R.string.termux_scroll_cache_filter_prefix_required;
    }

    @Override
    protected int duplicateFilterRes() {
        return R.string.termux_scroll_cache_filter_duplicate;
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

        View view = getLayoutInflater().inflate(R.layout.dialog_scroll_cache_filter, null);
        EditText prefixInput = view.findViewById(R.id.scroll_cache_filter_prefix);
        if (current != null) {
            prefixInput.setText(current.getPrefix());
            prefixInput.setSelection(prefixInput.length());
        }
        showFilterEditorDialog(position, view, prefixInput, ScrollCachePrefixFilter::new);
    }

    public ScrollCacheFiltersDialogFragment() {}
}
