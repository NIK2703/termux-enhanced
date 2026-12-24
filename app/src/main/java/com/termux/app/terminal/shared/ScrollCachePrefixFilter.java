package com.termux.app.terminal.shared;

import android.content.Context;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.terminal.TerminalSession;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * A rule that keeps the heavy scroll caches disabled for tabs whose displayed name starts with
 * the prefix. Covers row pictures, shaped glyph runs and emoji batches while the matching tab is
 * being scrolled.
 */
public final class ScrollCachePrefixFilter {

    private static final String JSON_PREFIX = "prefix";

    private static final class CachedFilters {
        @Nullable
        final String serialized;
        @NonNull
        final List<ScrollCachePrefixFilter> filters;

        CachedFilters(@Nullable String serialized,
                      @NonNull List<ScrollCachePrefixFilter> filters) {
            this.serialized = serialized;
            this.filters = filters;
        }
    }

    private static volatile CachedFilters sCache =
        new CachedFilters(null, Collections.emptyList());

    private final String mPrefix;

    public ScrollCachePrefixFilter(@NonNull String prefix) {
        mPrefix = prefix.trim();
    }

    @NonNull
    public String getPrefix() {
        return mPrefix;
    }

    /** True when the tab name starts with this rule's prefix. */
    public boolean matches(@Nullable String tabLabel) {
        return !mPrefix.isEmpty() && tabLabel != null && tabLabel.startsWith(mPrefix);
    }

    /**
     * Whether any stored rule matches the session's displayed tab name. Mirrors the OSC 133 tab
     * filter matching so the same tab label drives both sets of rules.
     */
    public static boolean isExcluded(@NonNull Context context, @Nullable TerminalSession session,
                                     @Nullable String serialized) {
        if (session == null) {
            return false;
        }
        List<ScrollCachePrefixFilter> filters = parseCached(serialized);
        if (filters.isEmpty()) {
            return false;
        }
        String tabLabel = SessionTitleUtils.resolveDisplayName(context,
            session.mSessionName, session.getTitle());
        for (ScrollCachePrefixFilter filter : filters) {
            if (filter.matches(tabLabel)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Read the stored JSON array. Unreadable data means no filters, so a corrupt preference
     * cannot suppress scroll caching.
     */
    @NonNull
    public static List<ScrollCachePrefixFilter> parse(@Nullable String serialized) {
        if (serialized == null || serialized.isEmpty() || "[]".equals(serialized)) {
            return Collections.emptyList();
        }

        List<ScrollCachePrefixFilter> filters = new ArrayList<>();
        try {
            JSONArray array = new JSONArray(serialized);
            for (int i = 0; i < array.length(); i++) {
                JSONObject object = array.optJSONObject(i);
                if (object == null) {
                    continue;
                }
                ScrollCachePrefixFilter filter =
                    new ScrollCachePrefixFilter(object.optString(JSON_PREFIX));
                if (!filter.getPrefix().isEmpty()) {
                    filters.add(filter);
                }
            }
        } catch (JSONException e) {
            // See the method contract.
        }
        return filters.isEmpty() ? Collections.emptyList()
            : Collections.unmodifiableList(filters);
    }

    /**
     * Like {@link #parse(String)} but reuses the previous immutable list when the serialized
     * preference has not changed, which keeps the per-frame render gate allocation-free.
     */
    @NonNull
    public static List<ScrollCachePrefixFilter> parseCached(@Nullable String serialized) {
        final CachedFilters cached = sCache;
        if (serialized != null ? serialized.equals(cached.serialized)
                : cached.serialized == null) {
            return cached.filters;
        }
        final List<ScrollCachePrefixFilter> parsed = parse(serialized);
        sCache = new CachedFilters(serialized, parsed);
        return parsed;
    }

    @NonNull
    public static String serialize(@NonNull List<ScrollCachePrefixFilter> filters) {
        JSONArray array = new JSONArray();
        for (ScrollCachePrefixFilter filter : filters) {
            try {
                array.put(new JSONObject().put(JSON_PREFIX, filter.mPrefix));
            } catch (JSONException e) {
                // put() only rejects non-finite numbers, which this object never holds.
            }
        }
        return array.toString();
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof ScrollCachePrefixFilter)) {
            return false;
        }
        return mPrefix.equals(((ScrollCachePrefixFilter) other).mPrefix);
    }

    @Override
    public int hashCode() {
        return mPrefix.hashCode();
    }
}
