package com.termux.app.terminal.shared;

import android.content.Context;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.terminal.TerminalSession;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.List;

/**
 * A rule that keeps the heavy scroll caches disabled for tabs whose displayed name starts with
 * the prefix. Covers row pictures, shaped glyph runs and emoji batches while the matching tab is
 * being scrolled.
 */
public final class ScrollCachePrefixFilter {

    private static final String JSON_PREFIX = "prefix";

    private static final PrefixFilterStore<ScrollCachePrefixFilter> STORE =
        new PrefixFilterStore<>(ScrollCachePrefixFilter::fromJson,
            ScrollCachePrefixFilter::toJson);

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

    @Nullable
    private static ScrollCachePrefixFilter fromJson(@NonNull JSONObject object) {
        ScrollCachePrefixFilter filter =
            new ScrollCachePrefixFilter(object.optString(JSON_PREFIX));
        return filter.getPrefix().isEmpty() ? null : filter;
    }

    private static void toJson(@NonNull JSONObject object,
                               @NonNull ScrollCachePrefixFilter filter) throws JSONException {
        object.put(JSON_PREFIX, filter.mPrefix);
    }

    /**
     * Read the stored JSON array. Unreadable data means no filters, so a corrupt preference
     * cannot suppress scroll caching.
     */
    @NonNull
    public static List<ScrollCachePrefixFilter> parse(@Nullable String serialized) {
        return STORE.parse(serialized);
    }

    /**
     * Like {@link #parse(String)} but reuses the previous immutable list when the serialized
     * preference has not changed.
     */
    @NonNull
    public static List<ScrollCachePrefixFilter> parseCached(@Nullable String serialized) {
        return STORE.parseCached(serialized);
    }

    @NonNull
    public static String serialize(@NonNull List<ScrollCachePrefixFilter> filters) {
        return STORE.serialize(filters);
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
