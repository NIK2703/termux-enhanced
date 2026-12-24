package com.termux.app.notification;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.app.terminal.shared.PrefixFilterStore;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.List;

/**
 * A blocklist rule that suppresses a terminal notification when the selected field starts with
 * the prefix. Title and body are separate modes so a rule for one field does not affect the other.
 */
public final class NotificationPrefixFilter {

    private static final String JSON_MODE = "mode";
    private static final String JSON_PREFIX = "prefix";
    private static final String MODE_TITLE_KEY = "title";
    private static final String MODE_BODY_KEY = "body";

    private static final PrefixFilterStore<NotificationPrefixFilter> STORE =
        new PrefixFilterStore<>(NotificationPrefixFilter::fromJson,
            NotificationPrefixFilter::toJson);

    /** Which field of the notification the prefix is compared against. */
    public enum Mode {
        TITLE(MODE_TITLE_KEY),
        BODY(MODE_BODY_KEY);

        private final String mKey;

        Mode(String key) {
            mKey = key;
        }
    }

    private final Mode mMode;
    private final String mPrefix;

    public NotificationPrefixFilter(@NonNull Mode mode, @NonNull String prefix) {
        mMode = mode;
        mPrefix = prefix.trim();
    }

    @NonNull
    public Mode getMode() {
        return mMode;
    }

    @NonNull
    public String getPrefix() {
        return mPrefix;
    }

    /** Whether the field selected by the mode starts with the prefix. */
    public boolean matches(@Nullable CharSequence title, @Nullable CharSequence body) {
        if (mPrefix.isEmpty()) {
            return false;
        }
        CharSequence field = mMode == Mode.TITLE ? title : body;
        return field != null && field.toString().startsWith(mPrefix);
    }

    /** Whether any stored rule matches the given notification text. */
    public static boolean matchesAny(@Nullable String serialized,
                                     @Nullable CharSequence title, @Nullable CharSequence body) {
        for (NotificationPrefixFilter filter : STORE.parseCached(serialized)) {
            if (filter.matches(title, body)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Read the stored JSON array. Unreadable data means no filters, so a corrupt preference
     * cannot block notifications.
     */
    @NonNull
    public static List<NotificationPrefixFilter> parse(@Nullable String serialized) {
        return STORE.parse(serialized);
    }

    @NonNull
    public static String serialize(@NonNull List<NotificationPrefixFilter> filters) {
        return STORE.serialize(filters);
    }

    @Nullable
    private static NotificationPrefixFilter fromJson(@NonNull JSONObject object) {
        Mode mode = modeFromKey(object.optString(JSON_MODE));
        String prefix = object.optString(JSON_PREFIX);
        if (mode == null || prefix.trim().isEmpty()) {
            return null;
        }
        return new NotificationPrefixFilter(mode, prefix);
    }

    private static void toJson(@NonNull JSONObject object,
                               @NonNull NotificationPrefixFilter filter) throws JSONException {
        object.put(JSON_MODE, filter.mMode.mKey)
            .put(JSON_PREFIX, filter.mPrefix);
    }

    @Nullable
    private static Mode modeFromKey(@Nullable String key) {
        if (MODE_TITLE_KEY.equals(key)) {
            return Mode.TITLE;
        }
        if (MODE_BODY_KEY.equals(key)) {
            return Mode.BODY;
        }
        return null;
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof NotificationPrefixFilter)) {
            return false;
        }
        NotificationPrefixFilter filter = (NotificationPrefixFilter) other;
        return mMode == filter.mMode && mPrefix.equals(filter.mPrefix);
    }

    @Override
    public int hashCode() {
        return 31 * mMode.hashCode() + mPrefix.hashCode();
    }
}
