package com.termux.app.fragments.settings.termux;

import android.view.View;
import android.widget.EditText;

import androidx.annotation.Keep;
import androidx.annotation.NonNull;

import com.termux.R;
import com.termux.app.terminal.shared.ScrollCachePrefixFilter;

/**
 * Lists the tab prefix rules that keep the heavy scroll caches disabled and edits one rule.
 * Adding, changing or deleting a rule saves it immediately.
 */
@Keep
public class ScrollCacheFiltersDialogFragment
    extends PrefixFilterListDialogFragment<ScrollCachePrefixFilter> {

    public static final String TAG = "scroll_cache_filters";

    private static final DialogStrings STRINGS = new DialogStrings(
        R.string.termux_scroll_cache_filters_empty,
        R.string.termux_scroll_cache_filters_dialog_title,
        R.string.termux_scroll_cache_filter_add,
        R.string.termux_scroll_cache_filters_close,
        R.string.termux_scroll_cache_filter_dialog_title,
        R.string.termux_scroll_cache_filter_save,
        R.string.termux_scroll_cache_filter_prefix_required,
        R.string.termux_scroll_cache_filter_duplicate);

    public ScrollCacheFiltersDialogFragment() {
        super(STRINGS,
            prefs -> ScrollCachePrefixFilter.parse(prefs.getScrollCacheExcludedPrefixes(false)),
            (prefs, filters) -> prefs.setScrollCacheExcludedPrefixes(
                ScrollCachePrefixFilter.serialize(filters)),
            ScrollCachePrefixFilter::getPrefix);
    }

    @NonNull
    @Override
    protected CharSequence modeSummary(@NonNull ScrollCachePrefixFilter filter) {
        return "";
    }

    @Override
    protected void openFilterDialog(int position) {
        ScrollCachePrefixFilter current = filterAt(position);

        View view = getLayoutInflater().inflate(R.layout.dialog_scroll_cache_filter, null);
        EditText prefixInput = view.findViewById(R.id.scroll_cache_filter_prefix);
        setPrefixInput(prefixInput, current);
        showFilterEditorDialog(position, view, prefixInput, ScrollCachePrefixFilter::new);
    }

}
