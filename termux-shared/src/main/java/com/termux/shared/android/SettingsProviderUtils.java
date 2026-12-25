package com.termux.shared.android;

import android.content.ContentResolver;
import android.content.Context;
import android.net.Uri;
import android.provider.Settings;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.shared.logger.Logger;

public class SettingsProviderUtils {

    private static final String LOG_TAG = "SettingsProviderUtils";

    /** The namespaces for {@link Settings} provider. */
    public enum SettingNamespace {
        /** The {@link Settings.Global} namespace */
        GLOBAL,

        /** The {@link Settings.Secure} namespace */
        SECURE,

        /** The {@link Settings.System} namespace */
        SYSTEM
    }

    /** The type of values for {@link Settings} provider. */
    public enum SettingType {
        FLOAT,
        INT,
        LONG,
        STRING,
        URI
    }

    /**
     * Get settings key value from {@link SettingNamespace} namespace and of {@link SettingType} type.
     *
     * @param context The {@link Context} for operations.
     * @param namespace The {@link SettingNamespace} in which to get key value from.
     * @param type The {@link SettingType} for the key.
     * @param key The {@link String} name for key.
     * @param def The {@link Object} default value for key.
     * @return the value, or {@code def} when missing or on error.
     */
    @Nullable
    public static Object getSettingsValue(@NonNull Context context, @NonNull SettingNamespace namespace,
                                          @NonNull SettingType type, @NonNull String key, @Nullable Object def) {
        try {
            final NamespaceReader reader = readerFor(namespace);
            if (reader != null) {
                return readValue(reader, context.getContentResolver(), type, key, def);
            }
        } catch (Settings.SettingNotFoundException e) {
            // Ignore
        } catch (Exception e) {
            Logger.logError(LOG_TAG, "Failed to get \"" + key + "\" key value from settings \"" + namespace.name() + "\" namespace of type \"" + type.name() + "\"");
        }
        return def;
    }

    private interface NamespaceReader {
        float getFloat(ContentResolver resolver, String key) throws Settings.SettingNotFoundException;
        int getInt(ContentResolver resolver, String key) throws Settings.SettingNotFoundException;
        long getLong(ContentResolver resolver, String key) throws Settings.SettingNotFoundException;
        @Nullable String getString(ContentResolver resolver, String key);
        @Nullable Uri getUriFor(String key);
    }

    private static final NamespaceReader GLOBAL_READER = new NamespaceReader() {
        @Override public float getFloat(ContentResolver r, String key) throws Settings.SettingNotFoundException { return Settings.Global.getFloat(r, key); }
        @Override public int getInt(ContentResolver r, String key) throws Settings.SettingNotFoundException { return Settings.Global.getInt(r, key); }
        @Override public long getLong(ContentResolver r, String key) throws Settings.SettingNotFoundException { return Settings.Global.getLong(r, key); }
        @Nullable @Override public String getString(ContentResolver r, String key) { return Settings.Global.getString(r, key); }
        @Nullable @Override public Uri getUriFor(String key) { return Settings.Global.getUriFor(key); }
    };

    private static final NamespaceReader SECURE_READER = new NamespaceReader() {
        @Override public float getFloat(ContentResolver r, String key) throws Settings.SettingNotFoundException { return Settings.Secure.getFloat(r, key); }
        @Override public int getInt(ContentResolver r, String key) throws Settings.SettingNotFoundException { return Settings.Secure.getInt(r, key); }
        @Override public long getLong(ContentResolver r, String key) throws Settings.SettingNotFoundException { return Settings.Secure.getLong(r, key); }
        @Nullable @Override public String getString(ContentResolver r, String key) { return Settings.Secure.getString(r, key); }
        @Nullable @Override public Uri getUriFor(String key) { return Settings.Secure.getUriFor(key); }
    };

    private static final NamespaceReader SYSTEM_READER = new NamespaceReader() {
        @Override public float getFloat(ContentResolver r, String key) throws Settings.SettingNotFoundException { return Settings.System.getFloat(r, key); }
        @Override public int getInt(ContentResolver r, String key) throws Settings.SettingNotFoundException { return Settings.System.getInt(r, key); }
        @Override public long getLong(ContentResolver r, String key) throws Settings.SettingNotFoundException { return Settings.System.getLong(r, key); }
        @Nullable @Override public String getString(ContentResolver r, String key) { return Settings.System.getString(r, key); }
        @Nullable @Override public Uri getUriFor(String key) { return Settings.System.getUriFor(key); }
    };

    private static NamespaceReader readerFor(SettingNamespace namespace) {
        switch (namespace) {
            case GLOBAL:
                return GLOBAL_READER;
            case SECURE:
                return SECURE_READER;
            case SYSTEM:
                return SYSTEM_READER;
            default:
                return null;
        }
    }

    @Nullable
    private static Object readValue(NamespaceReader reader, ContentResolver resolver,
                                    SettingType type, String key, @Nullable Object def)
            throws Settings.SettingNotFoundException {
        switch (type) {
            case FLOAT:
                return reader.getFloat(resolver, key);
            case INT:
                return reader.getInt(resolver, key);
            case LONG:
                return reader.getLong(resolver, key);
            case STRING:
                return reader.getString(resolver, key);
            case URI:
                return reader.getUriFor(key);
            default:
                return def;
        }
    }

    private SettingsProviderUtils() {}
}
