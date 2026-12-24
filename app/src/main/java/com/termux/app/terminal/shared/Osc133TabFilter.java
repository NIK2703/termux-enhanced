package com.termux.app.terminal.shared;

import android.content.Context;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.terminal.TerminalSession;

import org.json.JSONException;
import org.json.JSONObject;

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

    private static final PrefixFilterStore<Osc133TabFilter> STORE =
        new PrefixFilterStore<>(Osc133TabFilter::fromJson, Osc133TabFilter::toJson);

    /** Which part of OSC 133 handling the rule suppresses. */
    public enum Effect {
        NOTIFICATIONS,
        STATUSES,
        SCROLLBAR_MARKS;

        int bit() {
            return 1 << ordinal();
        }
    }

    private static final int ALL_EFFECTS = (1 << Effect.values().length) - 1;

    private final String mPrefix;
    private final int mExcludedEffects;

    public Osc133TabFilter(@NonNull String prefix, boolean excludeNotifications,
                           boolean excludeStatuses, boolean excludeScrollbarMarks) {
        mPrefix = prefix.trim();
        int effects = 0;
        if (excludeNotifications) {
            effects |= Effect.NOTIFICATIONS.bit();
        }
        if (excludeStatuses) {
            effects |= Effect.STATUSES.bit();
        }
        if (excludeScrollbarMarks) {
            effects |= Effect.SCROLLBAR_MARKS.bit();
        }
        mExcludedEffects = effects;
    }

    @NonNull
    public String getPrefix() {
        return mPrefix;
    }

    public boolean excludesNotifications() {
        return isEffectExcluded(mExcludedEffects, Effect.NOTIFICATIONS);
    }

    public boolean excludesStatuses() {
        return isEffectExcluded(mExcludedEffects, Effect.STATUSES);
    }

    public boolean excludesScrollbarMarks() {
        return isEffectExcluded(mExcludedEffects, Effect.SCROLLBAR_MARKS);
    }

    /** True when the rule carries at least one effect. */
    public boolean isActive() {
        return !mPrefix.isEmpty() && mExcludedEffects != 0;
    }

    /** Whether the tab name starts with the prefix and the rule covers the given effect. */
    public boolean matches(@Nullable String tabLabel, @NonNull Effect effect) {
        return matchesPrefix(tabLabel) && isEffectExcluded(mExcludedEffects, effect);
    }

    private boolean matchesPrefix(@Nullable String tabLabel) {
        return !mPrefix.isEmpty() && tabLabel != null && tabLabel.startsWith(mPrefix);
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
        return resolveExcludedEffects(context, session, filters, effect.bit()) != 0;
    }

    /**
     * Bitmask of all effects excluded by any rule for the session. Resolves the displayed tab
     * name once and scans the rules once, so callers applying several effects do not repeat the
     * work. Test bits with {@link #isEffectExcluded(int, Effect)}.
     */
    public static int resolveExcludedEffects(@NonNull Context context,
                                             @Nullable TerminalSession session,
                                             @NonNull List<Osc133TabFilter> filters) {
        return resolveExcludedEffects(context, session, filters, ALL_EFFECTS);
    }

    public static boolean isEffectExcluded(int excludedEffects, @NonNull Effect effect) {
        return (excludedEffects & effect.bit()) != 0;
    }

    private static int resolveExcludedEffects(@NonNull Context context,
                                              @Nullable TerminalSession session,
                                              @NonNull List<Osc133TabFilter> filters,
                                              int wantedEffects) {
        if (session == null || filters.isEmpty()) {
            return 0;
        }
        String tabLabel = SessionTitleUtils.resolveDisplayName(context,
            session.mSessionName, session.getTitle());
        int excludedEffects = 0;
        for (Osc133TabFilter filter : filters) {
            if (filter.matchesPrefix(tabLabel)) {
                excludedEffects |= filter.mExcludedEffects & wantedEffects;
                if (excludedEffects == wantedEffects) {
                    break;
                }
            }
        }
        return excludedEffects;
    }

    /**
     * Read the stored JSON array. Unreadable data means no filters, so a corrupt preference
     * cannot block OSC 133 handling.
     */
    @NonNull
    public static List<Osc133TabFilter> parse(@Nullable String serialized) {
        return STORE.parse(serialized);
    }

    /**
     * Like {@link #parse(String)} but reuses the previous immutable list when the serialized
     * preference has not changed. Returns the same list instance for the same input, so callers
     * comparing identity can skip work.
     */
    @NonNull
    public static List<Osc133TabFilter> parseCached(@Nullable String serialized) {
        return STORE.parseCached(serialized);
    }

    @NonNull
    public static String serialize(@NonNull List<Osc133TabFilter> filters) {
        return STORE.serialize(filters);
    }

    @Nullable
    private static Osc133TabFilter fromJson(@NonNull JSONObject object) {
        String prefix = object.optString(JSON_PREFIX);
        boolean notifications = object.optBoolean(JSON_NOTIFICATIONS, false);
        boolean statuses = object.optBoolean(JSON_STATUSES, false);
        boolean scrollbarMarks = object.optBoolean(JSON_SCROLLBAR_MARKS, false);
        Osc133TabFilter filter = new Osc133TabFilter(prefix, notifications, statuses,
            scrollbarMarks);
        return filter.isActive() ? filter : null;
    }

    private static void toJson(@NonNull JSONObject object,
                               @NonNull Osc133TabFilter filter) throws JSONException {
        object.put(JSON_PREFIX, filter.mPrefix)
            .put(JSON_NOTIFICATIONS, filter.excludesNotifications())
            .put(JSON_STATUSES, filter.excludesStatuses())
            .put(JSON_SCROLLBAR_MARKS, filter.excludesScrollbarMarks());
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
        return mExcludedEffects == filter.mExcludedEffects
            && mPrefix.equals(filter.mPrefix);
    }

    @Override
    public int hashCode() {
        return 31 * mPrefix.hashCode() + mExcludedEffects;
    }
}
