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
 * A blocklist rule that suppresses OSC 133 handling for tabs whose displayed name starts with
 * the prefix. Notifications, statuses and scrollbar marks are separate flags, so a rule can
 * silence completion alerts, the tab status ink, the scrollbar prompt marks, or any combination.
 */
public final class Osc133TabFilter {

    private static final String JSON_PREFIX = "prefix";
    private static final String JSON_NOTIFICATIONS = "notifications";
    private static final String JSON_STATUSES = "statuses";
    private static final String JSON_SCROLLBAR_MARKS = "scrollbarMarks";

    /**
     * Last parsed rules keyed by their serialized preference string. Hot callers (notification
     * dispatch and status refresh) evaluate the same preference on every event and title change,
     * so re-parsing JSON each time is avoided while callers that edit rules can still use
     * {@link #parse(String)} directly.
     */
    private static final class CachedFilters {
        @Nullable
        final String serialized;
        @NonNull
        final List<Osc133TabFilter> filters;

        CachedFilters(@Nullable String serialized, @NonNull List<Osc133TabFilter> filters) {
            this.serialized = serialized;
            this.filters = filters;
        }
    }

    private static volatile CachedFilters sCache =
        new CachedFilters(null, Collections.emptyList());

    /** Which part of OSC 133 handling the rule suppresses. */
    public enum Effect {
        NOTIFICATIONS,
        STATUSES,
        SCROLLBAR_MARKS
    }

    private final String mPrefix;
    private final boolean mExcludeNotifications;
    private final boolean mExcludeStatuses;
    private final boolean mExcludeScrollbarMarks;

    public Osc133TabFilter(@NonNull String prefix, boolean excludeNotifications,
                           boolean excludeStatuses, boolean excludeScrollbarMarks) {
        mPrefix = prefix.trim();
        mExcludeNotifications = excludeNotifications;
        mExcludeStatuses = excludeStatuses;
        mExcludeScrollbarMarks = excludeScrollbarMarks;
    }

    @NonNull
    public String getPrefix() {
        return mPrefix;
    }

    public boolean excludesNotifications() {
        return mExcludeNotifications;
    }

    public boolean excludesStatuses() {
        return mExcludeStatuses;
    }

    public boolean excludesScrollbarMarks() {
        return mExcludeScrollbarMarks;
    }

    /** True when the rule carries at least one effect. */
    public boolean isActive() {
        return !mPrefix.isEmpty() && (mExcludeNotifications || mExcludeStatuses
            || mExcludeScrollbarMarks);
    }

    /** Whether the tab name starts with the prefix and the rule covers the given effect. */
    public boolean matches(@Nullable String tabLabel, @NonNull Effect effect) {
        if (mPrefix.isEmpty() || tabLabel == null || !tabLabel.startsWith(mPrefix)) {
            return false;
        }
        if (effect == Effect.NOTIFICATIONS) {
            return mExcludeNotifications;
        }
        if (effect == Effect.STATUSES) {
            return mExcludeStatuses;
        }
        return mExcludeScrollbarMarks;
    }

    /**
     * Whether any stored rule suppresses the given effect for the session, matching against the
     * same displayed tab name the tab strip shows.
     */
    public static boolean isExcluded(@NonNull Context context, @Nullable TerminalSession session,
                                     @Nullable String serialized, @NonNull Effect effect) {
        return isExcluded(context, session, parseCached(serialized), effect);
    }

    /**
     * Same check against an already parsed rule list, for callers that evaluate many sessions
     * or react to frequent title updates and must not parse the preference each time.
     */
    public static boolean isExcluded(@NonNull Context context, @Nullable TerminalSession session,
                                     @NonNull List<Osc133TabFilter> filters,
                                     @NonNull Effect effect) {
        if (session == null || filters.isEmpty()) {
            return false;
        }
        String tabLabel = SessionTitleUtils.resolveDisplayName(context,
            session.mSessionName, session.getTitle());
        for (Osc133TabFilter filter : filters) {
            if (filter.matches(tabLabel, effect)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Read the stored JSON array. Unreadable data means no filters, so a corrupt preference
     * cannot block OSC 133 handling.
     */
    @NonNull
    public static List<Osc133TabFilter> parse(@Nullable String serialized) {
        if (serialized == null || serialized.isEmpty() || "[]".equals(serialized)) {
            return Collections.emptyList();
        }

        List<Osc133TabFilter> filters = new ArrayList<>();
        try {
            JSONArray array = new JSONArray(serialized);
            for (int i = 0; i < array.length(); i++) {
                JSONObject object = array.optJSONObject(i);
                if (object == null) {
                    continue;
                }

                String prefix = object.optString(JSON_PREFIX);
                boolean notifications = object.optBoolean(JSON_NOTIFICATIONS, false);
                boolean statuses = object.optBoolean(JSON_STATUSES, false);
                boolean scrollbarMarks = object.optBoolean(JSON_SCROLLBAR_MARKS, false);
                Osc133TabFilter filter = new Osc133TabFilter(prefix, notifications, statuses,
                    scrollbarMarks);
                if (!filter.isActive()) {
                    continue;
                }
                filters.add(filter);
            }
        } catch (JSONException e) {
            // See the method contract.
        }
        return filters.isEmpty() ? Collections.emptyList()
            : Collections.unmodifiableList(filters);
    }

    /**
     * Like {@link #parse(String)} but reuses the previous immutable list when the serialized
     * preference has not changed. Returns the same list instance for the same input, so callers
     * comparing identity can skip work.
     */
    @NonNull
    public static List<Osc133TabFilter> parseCached(@Nullable String serialized) {
        final CachedFilters cached = sCache;
        if (serialized != null ? serialized.equals(cached.serialized)
                : cached.serialized == null) {
            return cached.filters;
        }
        final List<Osc133TabFilter> parsed = parse(serialized);
        sCache = new CachedFilters(serialized, parsed);
        return parsed;
    }

    @NonNull
    public static String serialize(@NonNull List<Osc133TabFilter> filters) {
        JSONArray array = new JSONArray();
        for (Osc133TabFilter filter : filters) {
            try {
                array.put(new JSONObject()
                    .put(JSON_PREFIX, filter.mPrefix)
                    .put(JSON_NOTIFICATIONS, filter.mExcludeNotifications)
                    .put(JSON_STATUSES, filter.mExcludeStatuses)
                    .put(JSON_SCROLLBAR_MARKS, filter.mExcludeScrollbarMarks));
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
        if (!(other instanceof Osc133TabFilter)) {
            return false;
        }
        Osc133TabFilter filter = (Osc133TabFilter) other;
        return mExcludeNotifications == filter.mExcludeNotifications
            && mExcludeStatuses == filter.mExcludeStatuses
            && mExcludeScrollbarMarks == filter.mExcludeScrollbarMarks
            && mPrefix.equals(filter.mPrefix);
    }

    @Override
    public int hashCode() {
        int result = mPrefix.hashCode();
        result = 31 * result + (mExcludeNotifications ? 1 : 0);
        result = 31 * result + (mExcludeStatuses ? 1 : 0);
        return 31 * result + (mExcludeScrollbarMarks ? 1 : 0);
    }
}
