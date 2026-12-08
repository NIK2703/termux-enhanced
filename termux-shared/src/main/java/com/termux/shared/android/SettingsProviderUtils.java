package com.termux.shared.android;

import android.content.Context;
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
            final android.content.ContentResolver resolver = context.getContentResolver();
            switch (namespace) {
                case GLOBAL:
                    return getGlobalValue(resolver, type, key, def);
                case SECURE:
                    return getSecureValue(resolver, type, key, def);
                case SYSTEM:
                    return getSystemValue(resolver, type, key, def);
                default:
                    break;
            }
        } catch (Settings.SettingNotFoundException e) {
            // Ignore
        } catch (Exception e) {
            Logger.logError(LOG_TAG, "Failed to get \"" + key + "\" key value from settings \"" + namespace.name() + "\" namespace of type \"" + type.name() + "\"");
        }
        return def;
    }

    @Nullable
    private static Object getGlobalValue(android.content.ContentResolver resolver,
                                         SettingType type, String key, @Nullable Object def)
            throws Settings.SettingNotFoundException {
        switch (type) {
            case FLOAT:
                return Settings.Global.getFloat(resolver, key);
            case INT:
                return Settings.Global.getInt(resolver, key);
            case LONG:
                return Settings.Global.getLong(resolver, key);
            case STRING:
                return Settings.Global.getString(resolver, key);
            case URI:
                return Settings.Global.getUriFor(key);
            default:
                return def;
        }
    }

    @Nullable
    private static Object getSecureValue(android.content.ContentResolver resolver,
                                         SettingType type, String key, @Nullable Object def)
            throws Settings.SettingNotFoundException {
        switch (type) {
            case FLOAT:
                return Settings.Secure.getFloat(resolver, key);
            case INT:
                return Settings.Secure.getInt(resolver, key);
            case LONG:
                return Settings.Secure.getLong(resolver, key);
            case STRING:
                return Settings.Secure.getString(resolver, key);
            case URI:
                return Settings.Secure.getUriFor(key);
            default:
                return def;
        }
    }

    @Nullable
    private static Object getSystemValue(android.content.ContentResolver resolver,
                                         SettingType type, String key, @Nullable Object def)
            throws Settings.SettingNotFoundException {
        switch (type) {
            case FLOAT:
                return Settings.System.getFloat(resolver, key);
            case INT:
                return Settings.System.getInt(resolver, key);
            case LONG:
                return Settings.System.getLong(resolver, key);
            case STRING:
                return Settings.System.getString(resolver, key);
            case URI:
                return Settings.System.getUriFor(key);
            default:
                return def;
        }
    }

    private SettingsProviderUtils() {}
}
