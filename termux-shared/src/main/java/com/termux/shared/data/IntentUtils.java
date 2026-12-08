package com.termux.shared.data;

import android.content.Intent;
import android.os.Bundle;
import android.os.Parcelable;

import androidx.annotation.NonNull;

import java.util.Arrays;

public class IntentUtils {

    /**
     * Get a {@link String} extra from an {@link Intent} if it is not {@code null} or empty.
     *
     * @param def default value if the extra is not set.
     * @return the extra if set, otherwise {@code null}.
     */
    public static String getStringExtraIfSet(@NonNull Intent intent, String key, String def) {
        String value = intent.getStringExtra(key);
        if (value == null || value.isEmpty()) {
            if (def != null && !def.isEmpty())
            {
                return def;
            }
            else
            {
                return null;
            }
        }
        return value;
    }

    /**
     * Get an {@link Integer} from a non-empty {@link String} extra of an {@link Intent}.
     *
     * @param def default value if the extra is not set or not parseable.
     * @return the integer if set, otherwise {@code def}.
     */
    public static Integer getIntegerExtraIfSet(@NonNull Intent intent, String key, Integer def) {
        try {
            String value = intent.getStringExtra(key);
            if (value == null || value.isEmpty()) {
                return def;
            }

            return Integer.parseInt(value);
        }
        catch (Exception e) {
            return def;
        }
    }

    /**
     * Get a {@link String[]} extra from an {@link Intent} if it is not {@code null} or empty.
     *
     * @param def default value if the extra is not set.
     * @return the extra if set, otherwise {@code null}.
     */
    public static String[] getStringArrayExtraIfSet(Intent intent, String key, String[] def) {
        String[] value = intent.getStringArrayExtra(key);
        if (value == null || value.length == 0) {
            if (def != null && def.length != 0)
            {
                return def;
            }
            else
            {
                return null;
            }
        }
        return value;
    }

    public static String getIntentString(Intent intent) {
        if (intent == null) {
            return null;
        }

        return intent.toString() + "\n" + getBundleString(intent.getExtras());
    }

    public static String getBundleString(Bundle bundle) {
        if (bundle == null || bundle.size() == 0) {
            return "Bundle[]";
        }

        StringBuilder bundleString = new StringBuilder("Bundle[\n");
        boolean first = true;
        for (String key : bundle.keySet()) {
            if (!first)
            {
                bundleString.append("\n");
            }

            bundleString.append(key).append(": `");
            bundleString.append(formatBundleValue(bundle.get(key)));
            bundleString.append("`");

            first = false;
        }

        bundleString.append("\n]");
        return bundleString.toString();
    }

    private static String formatBundleValue(Object value) {
        final String formatted;
        if (value instanceof int[]) {
            formatted = Arrays.toString((int[]) value);
        } else if (value instanceof byte[]) {
            formatted = Arrays.toString((byte[]) value);
        } else if (value instanceof boolean[]) {
            formatted = Arrays.toString((boolean[]) value);
        } else if (value instanceof short[]) {
            formatted = Arrays.toString((short[]) value);
        } else if (value instanceof long[]) {
            formatted = Arrays.toString((long[]) value);
        } else {
            formatted = formatBundleValueTail(value);
        }
        return formatted;
    }

    private static String formatBundleValueTail(Object value) {
        if (value instanceof float[]) {
            return Arrays.toString((float[]) value);
        }
        if (value instanceof double[]) {
            return Arrays.toString((double[]) value);
        }
        return formatBundleObjectValue(value);
    }

    private static String formatBundleObjectValue(Object value) {
        if (value instanceof String[]) {
            return Arrays.toString((String[]) value);
        }
        if (value instanceof CharSequence[]) {
            return Arrays.toString((CharSequence[]) value);
        }
        if (value instanceof Parcelable[]) {
            return Arrays.toString((Parcelable[]) value);
        }
        if (value instanceof Bundle) {
            return getBundleString((Bundle) value);
        }
        return String.valueOf(value);
    }

    private IntentUtils() {}
}
