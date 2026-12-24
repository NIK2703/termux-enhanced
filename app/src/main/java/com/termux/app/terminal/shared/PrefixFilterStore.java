package com.termux.app.terminal.shared;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Shared JSON persistence and cached parsing for prefix filter rules.
 *
 * <p>Each filter class owns one store with its JSON codec. The store hides the array encoding,
 * corrupt-data fallback and the last-parsed immutable list keyed by the serialized preference,
 * so hot callers avoid re-parsing JSON and reallocating while the preference is unchanged.</p>
 */
public final class PrefixFilterStore<T> {

    /** Decodes one stored JSON object, returning {@code null} for an inactive or invalid rule. */
    public interface Reader<T> {
        @Nullable
        T fromJson(@NonNull JSONObject object);
    }

    /** Writes one rule into a fresh JSON object. */
    public interface Writer<T> {
        void toJson(@NonNull JSONObject object, @NonNull T filter) throws JSONException;
    }

    private static final class Cached<T> {
        @Nullable
        final String serialized;
        @NonNull
        final List<T> filters;

        Cached(@Nullable String serialized, @NonNull List<T> filters) {
            this.serialized = serialized;
            this.filters = filters;
        }
    }

    private final Reader<T> mReader;
    private final Writer<T> mWriter;
    private volatile Cached<T> mCache = new Cached<>(null, Collections.emptyList());

    public PrefixFilterStore(@NonNull Reader<T> reader, @NonNull Writer<T> writer) {
        mReader = reader;
        mWriter = writer;
    }

    /**
     * Read the stored JSON array. Unreadable data means no filters, so a corrupt preference
     * cannot change behaviour.
     */
    @NonNull
    public List<T> parse(@Nullable String serialized) {
        if (serialized == null || serialized.isEmpty() || "[]".equals(serialized)) {
            return Collections.emptyList();
        }

        List<T> filters = new ArrayList<>();
        try {
            JSONArray array = new JSONArray(serialized);
            for (int i = 0; i < array.length(); i++) {
                JSONObject object = array.optJSONObject(i);
                if (object == null) {
                    continue;
                }
                T filter = mReader.fromJson(object);
                if (filter != null) {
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
     * preference has not changed, avoiding repeated parsing and list allocation on cache hits.
     */
    @NonNull
    public List<T> parseCached(@Nullable String serialized) {
        final Cached<T> cached = mCache;
        if (serialized != null ? serialized.equals(cached.serialized)
                : cached.serialized == null) {
            return cached.filters;
        }
        final List<T> parsed = parse(serialized);
        mCache = new Cached<>(serialized, parsed);
        return parsed;
    }

    @NonNull
    public String serialize(@NonNull List<T> filters) {
        JSONArray array = new JSONArray();
        for (T filter : filters) {
            try {
                JSONObject object = new JSONObject();
                mWriter.toJson(object, filter);
                array.put(object);
            } catch (JSONException e) {
                // put() only rejects non-finite numbers, which filter objects never hold.
            }
        }
        return array.toString();
    }
}
