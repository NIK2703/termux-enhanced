package com.termux.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Xml;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.installer.TermuxBootstrapState;
import com.termux.shared.errors.Error;
import com.termux.shared.file.FileUtils;
import com.termux.shared.logger.Logger;
import com.termux.shared.termux.TermuxConstants;

import org.xmlpull.v1.XmlPullParser;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

public final class TermuxSettingsBackupUtils {

    private static final String LOG_TAG = "TermuxSettingsBackupUtils";

    public static final String BACKUP_FORMAT_VERSION = "1";
    public static final Error CANCELLED_ERROR = new Error("__SETTINGS_CANCELLED__");

    public static final String DEFAULT_FILENAME_PREFIX = "termux-settings-backup-";

    public interface ResultListener {
        void onResult(Error error);
    }

    public interface ProgressCallback {
        void onProgress(String stage);
    }

    private static final String[] EXCLUDED_APP_KEYS = {
        "current_session",
        "last_notification_id",
        "app_shell_number_since_boot",
        "terminal_session_number_since_boot"
    };

    private static final String PREFERENCES_APP = "app";
    private static final String PREFERENCES_UI = "ui";
    private static final String PREFERENCES_BOOTSTRAP = "bootstrap";

    private TermuxSettingsBackupUtils() {}

    /** Backup all app settings to a ZIP OutputStream. */
    public static void exportSettings(Context context, OutputStream out,
                                      ResultListener listener,
                                      ProgressCallback progress,
                                      AtomicBoolean cancelled) {
        try (ZipOutputStream zos = new ZipOutputStream(new BufferedOutputStream(out))) {
            if (abortIfCancelled(listener, cancelled)) {
                return;
            }
            report(progress, "manifest");
            writeManifest(zos);

            if (abortIfCancelled(listener, cancelled)) {
                return;
            }
            report(progress, "preferences");
            writePrefsEntry(zos, PREFERENCES_APP, prefsForName(context, PREFERENCES_APP),
                EXCLUDED_APP_KEYS);
            writePrefsEntry(zos, PREFERENCES_UI, prefsForName(context, PREFERENCES_UI), null);
            writePrefsEntry(zos, PREFERENCES_BOOTSTRAP, prefsForName(context, PREFERENCES_BOOTSTRAP),
                null);

            if (abortIfCancelled(listener, cancelled)) {
                return;
            }
            report(progress, "config files");
            FileEntryIo.writeFileEntry(zos, "config/colors.properties", TermuxConstants.TERMUX_COLOR_PROPERTIES_FILE_PATH);
            FileEntryIo.writeFileEntry(zos, "config/colors.light.properties", TermuxConstants.TERMUX_COLOR_LIGHT_PROPERTIES_FILE_PATH);
            FileEntryIo.writeFileEntry(zos, "config/colors.dark.properties", TermuxConstants.TERMUX_COLOR_DARK_PROPERTIES_FILE_PATH);
            FileEntryIo.writeFileEntry(zos, "config/font.ttf", TermuxConstants.TERMUX_FONT_FILE_PATH);
            FileEntryIo.writeFileEntry(zos, "config/termux.float.properties", TermuxConstants.TERMUX_FLOAT_PROPERTIES_PRIMARY_FILE_PATH);

            if (abortIfCancelled(listener, cancelled)) {
                return;
            }
            report(progress, "bootstrap marker");
            FileEntryIo.writeFileEntry(zos, "marker/bootstrap_variant",
                TermuxConstants.TERMUX_CONFIG_PREFIX_DIR_PATH + "/bootstrap_variant");

            listener.onResult(null);
        } catch (Exception e) {
            Logger.logStackTraceWithMessage(LOG_TAG, "Settings export failed", e);
            listener.onResult(new Error(e.getMessage(), e));
        }
    }

    /** Restore all app settings from a ZIP InputStream.
     *  Supports multiple formats: strict (preferences/*, config/*, marker/*, manifest.properties)
     *  and fallback basename-based (SharedPreferences XML, config files by name from any path). */
    public static void importSettings(Context context, InputStream in,
                                      ResultListener listener,
                                      ProgressCallback progress,
                                      AtomicBoolean cancelled) {
        ImportStats stats = new ImportStats();
        try (ZipInputStream zis = new ZipInputStream(new BufferedInputStream(in))) {
            ZipEntry entry;

            while ((entry = zis.getNextEntry()) != null) {
                if (isCancelled(cancelled)) {
                    listener.onResult(CANCELLED_ERROR);
                    return;
                }
                String rawName = entry.getName();
                report(progress, rawName);

                if (!entry.isDirectory()) {
                    processEntry(context, zis, rawName, stats);
                }
                zis.closeEntry();
            }

            finishImport(listener, stats);
        } catch (Exception e) {
            Logger.logStackTraceWithMessage(LOG_TAG, "Settings import failed", e);
            listener.onResult(new Error(e.getMessage(), e));
        }
    }

    private static void processEntry(Context context, ZipInputStream zis, String rawName,
                                     ImportStats stats) throws IOException {
        String normalizedName = normalizeZipEntryName(rawName);
        if (normalizedName == null || normalizedName.isEmpty()) {
            Logger.logWarn(LOG_TAG, "Skipping unsafe or empty ZIP entry: \"" + rawName + "\"");
            return;
        }
        if (!matchStrictEntry(context, zis, normalizedName, rawName, stats)) {
            matchFallbackEntry(context, zis, normalizedName, stats);
        }
    }

    /** Strict matching for the current export format. */
    private static boolean matchStrictEntry(Context context, ZipInputStream zis,
                                            String normalizedName, String rawName,
                                            ImportStats stats) throws IOException {
        boolean matched;
        if ("manifest.properties".equals(normalizedName)) {
            matched = handleManifestEntry(zis);
            if (matched) {
                stats.manifestCount++;
            }
        } else if (normalizedName.startsWith("preferences/")) {
            matched = handleStrictPrefsEntry(context, normalizedName, rawName, zis);
            if (matched) {
                stats.preferenceEntries++;
            }
        } else if (normalizedName.startsWith("config/")) {
            matched = handleStrictConfigEntry(normalizedName, rawName, zis);
            if (matched) {
                stats.configEntries++;
            }
        } else if (normalizedName.startsWith("marker/")) {
            matched = handleStrictMarkerEntry(context, normalizedName, rawName, zis);
            if (matched) {
                stats.markerEntries++;
            }
        } else {
            matched = false;
        }
        return matched;
    }

    /** Fallback matching is basename-based and works with any directory structure. */
    private static void matchFallbackEntry(Context context, ZipInputStream zis,
                                           String normalizedName, ImportStats stats)
            throws IOException {
        String basename = getBasename(normalizedName);
        if (handleFallbackManifest(zis, basename, stats)
                || handleFallbackConfig(zis, basename, stats)
                || handleFallbackMarker(context, zis, basename, stats)
                || handleFallbackPrefs(context, zis, basename, stats)) {
            return;
        }
        stats.addUnrecognized(normalizedName);
    }

    private static boolean handleFallbackManifest(ZipInputStream zis, @NonNull String basename,
                                                  ImportStats stats) throws IOException {
        if (!"manifest.properties".equals(basename)) {
            return false;
        }
        if (!handleManifestEntry(zis)) {
            return false;
        }
        stats.manifestCount++;
        return true;
    }

    private static boolean handleFallbackConfig(ZipInputStream zis, @NonNull String basename,
                                                ImportStats stats) throws IOException {
        if (!isConfigBasename(basename)) {
            return false;
        }
        if (!handleConfigBasenameEntry(basename, zis)) {
            return false;
        }
        stats.configEntries++;
        return true;
    }

    private static boolean handleFallbackMarker(Context context, ZipInputStream zis,
                                                @NonNull String basename, ImportStats stats)
            throws IOException {
        if (!"bootstrap_variant".equals(basename)) {
            return false;
        }
        if (!handleMarkerBasenameEntry(context, zis)) {
            return false;
        }
        stats.markerEntries++;
        return true;
    }

    private static boolean handleFallbackPrefs(Context context, ZipInputStream zis,
                                               @NonNull String basename, ImportStats stats)
            throws IOException {
        if (!basename.endsWith(".xml")) {
            return false;
        }
        if (!tryImportSharedPreferencesXml(context, basename, zis)) {
            return false;
        }
        stats.preferenceEntries++;
        return true;
    }

    private static void finishImport(ResultListener listener, ImportStats stats) {
        if (stats.manifestCount == 0) {
            Logger.logWarn(LOG_TAG, "Backup file is missing manifest.properties; proceeding without format check");
        }

        if (stats.hasNoRecognizableData()) {
            listener.onResult(new Error(stats.buildNoDataMessage()));
            return;
        }

        Logger.logInfo(LOG_TAG, "Settings restore complete: "
            + stats.preferenceEntries + " preference files, "
            + stats.configEntries + " config files, "
            + stats.markerEntries + " markers"
            + (stats.unrecognizedEntries > 0
                ? ", " + stats.unrecognizedEntries + " unrecognized entries" : ""));
        listener.onResult(null);
    }

    private static final class ImportStats {
        int manifestCount;
        int preferenceEntries;
        int configEntries;
        int markerEntries;
        int unrecognizedEntries;
        final List<String> sampleUnrecognized = new ArrayList<>(5);

        private ImportStats() {
        }

        boolean hasNoRecognizableData() {
            return preferenceEntries == 0 && configEntries == 0 && markerEntries == 0;
        }

        void addUnrecognized(@NonNull String rawName) {
            unrecognizedEntries++;
            if (sampleUnrecognized.size() < 5) {
                sampleUnrecognized.add(rawName);
            }
        }

        @NonNull
        String buildNoDataMessage() {
            StringBuilder msg = new StringBuilder(
                "Backup file contained no recognizable Termux settings data"
                    + " (unrecognized entries: " + unrecognizedEntries + ")");
            if (!sampleUnrecognized.isEmpty()) {
                msg.append(". Sample entries: ");
                appendSampleEntries(msg);
            }
            return msg.toString();
        }

        private void appendSampleEntries(@NonNull StringBuilder msg) {
            for (int i = 0; i < sampleUnrecognized.size(); i++) {
                if (i > 0) {
                    msg.append(", ");
                }
                msg.append('"').append(sampleUnrecognized.get(i)).append('"');
            }
        }
    }

    // ------------------------------------------------------------------
    // Per-entry handlers (strict format)
    // ------------------------------------------------------------------

    private static boolean handleManifestEntry(ZipInputStream zis) throws IOException {
        Properties manifest = new Properties();
        manifest.load(zis);
        String version = manifest.getProperty("format.version");
        if (!BACKUP_FORMAT_VERSION.equals(version)) {
            Logger.logWarn(LOG_TAG, "Backup format version mismatch: expected "
                + BACKUP_FORMAT_VERSION + ", got " + version + " — proceeding anyway");
        }
        return true;
    }

    private static boolean handleStrictPrefsEntry(Context context, String normalizedName, String rawName, ZipInputStream zis) throws IOException {
        String basename = normalizedName.substring("preferences/".length());
        if (basename.isEmpty()) {
            Logger.logWarn(LOG_TAG, "Skipping empty preferences entry: \"" + rawName + "\"");
            return false;
        }
        String prefName = basename.endsWith(".properties")
            ? basename.substring(0, basename.length() - ".properties".length())
            : basename;
        SharedPreferences prefs = prefsForName(context, prefName);
        if (prefs == null) {
            Logger.logWarn(LOG_TAG, "No SharedPreferences mapping for entry: \"" + rawName + "\"");
            return false;
        }
        readPrefsEntry(prefs, zis);
        return true;
    }

    private static boolean handleStrictConfigEntry(String normalizedName, String rawName, ZipInputStream zis) throws IOException {
        String fileName = normalizedName.substring("config/".length());
        if (fileName.isEmpty()) {
            Logger.logWarn(LOG_TAG, "Skipping empty config entry: \"" + rawName + "\"");
            return false;
        }
        return writeConfigEntry(fileName, rawName, zis);
    }

    /** Read a single-line bootstrap_variant marker and write it; null empty message means success. */
    private static boolean writeVariantFromEntry(Context context, ZipInputStream zis, String emptyMessage) throws IOException {
        String variant = readLine(zis);
        if (variant == null || variant.isEmpty()) {
            Logger.logWarn(LOG_TAG, emptyMessage);
            return false;
        }
        TermuxBootstrapState.writeVariantMarker(context, variant);
        TermuxBootstrapState.setInstalledVariant(context, variant);
        return true;
    }

    private static boolean handleStrictMarkerEntry(Context context, String normalizedName, String rawName, ZipInputStream zis) throws IOException {
        String fileName = normalizedName.substring("marker/".length());
        if (!"bootstrap_variant".equals(fileName)) {
            Logger.logWarn(LOG_TAG, "Unrecognized marker entry: \"" + rawName + "\"");
            return false;
        }
        return writeVariantFromEntry(context, zis, "Empty bootstrap_variant marker in backup");
    }

    // ------------------------------------------------------------------
    // Fallback helpers
    // ------------------------------------------------------------------

    private static String getBasename(String path) {
        int idx = path.lastIndexOf('/');
        return idx >= 0 ? path.substring(idx + 1) : path;
    }

    private static boolean isConfigBasename(String basename) {
        return "colors.properties".equals(basename)
            || "colors.light.properties".equals(basename)
            || "colors.dark.properties".equals(basename)
            || "font.ttf".equals(basename)
            || "termux.float.properties".equals(basename);
    }

    private static boolean handleConfigBasenameEntry(String basename, ZipInputStream zis) throws IOException {
        return writeConfigEntry(basename, null, zis);
    }

    private static boolean writeConfigEntry(String fileName, @Nullable String rawName,
                                            ZipInputStream zis) throws IOException {
        String destPath = configDestPath(fileName);
        if (destPath == null) {
            if (rawName != null) {
                Logger.logWarn(LOG_TAG, "Rejected config file entry: \"" + rawName + "\"");
            }
            return false;
        }
        FileEntryIo.writeFileFromStream(destPath, zis);
        return true;
    }

    private static boolean handleMarkerBasenameEntry(Context context, ZipInputStream zis) throws IOException {
        return writeVariantFromEntry(context, zis, "Empty bootstrap_variant marker in backup (fallback)");
    }

    /**
     * Try to parse a ZIP entry as an Android SharedPreferences XML file and import it.
     * Supports the standard Android format: {@code <map>} root with typed tags
     * ({@code <string>}, {@code <int>}, {@code <boolean>}, {@code <float>},
     * {@code <long>}, {@code <set>}).
     * @return true if the entry was successfully parsed and imported
     */
    private static boolean tryImportSharedPreferencesXml(Context context, String basename, ZipInputStream zis) {
        final String prefName = stripXmlExtension(basename);
        SharedPreferences prefs = prefsForName(context, prefName);
        if (prefs == null) {
            prefs = context.getSharedPreferences(prefName, Context.MODE_PRIVATE);
        }

        byte[] data;
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            FileUtils.copyStream(zis, baos);
            data = baos.toByteArray();
        } catch (IOException e) {
            Logger.logWarn(LOG_TAG, "Failed to read XML entry \"" + basename + "\": " + e.getMessage());
            return false;
        }

        try (ByteArrayInputStream bais = new ByteArrayInputStream(data)) {
            XmlPullParser parser = Xml.newPullParser();
            parser.setInput(bais, "UTF-8");

            int eventType = parser.getEventType();
            while (eventType != XmlPullParser.START_TAG && eventType != XmlPullParser.END_DOCUMENT) {
                eventType = parser.next();
            }
            if (eventType == XmlPullParser.END_DOCUMENT) {
                Logger.logWarn(LOG_TAG, "Empty XML file: \"" + basename + "\"");
                return false;
            }
            if (!"map".equals(parser.getName())) {
                Logger.logWarn(LOG_TAG, "XML \"" + basename + "\" root is <" + parser.getName() + ">, not <map>");
                return false;
            }

            SharedPreferences.Editor editor = prefs.edit();
            parseXmlMap(parser, editor);
            editor.commit();
            return true;
        } catch (Exception e) {
            Logger.logWarn(LOG_TAG, "Failed to parse SharedPreferences XML \"" + basename + "\": " + e.getMessage());
            return false;
        }
    }

    private static String stripXmlExtension(String basename) {
        return basename.endsWith(".xml")
            ? basename.substring(0, basename.length() - ".xml".length())
            : basename;
    }

    private static void parseXmlMap(XmlPullParser parser, SharedPreferences.Editor editor) throws Exception {
        int depth = 1;
        while (depth > 0) {
            int eventType = parser.next();
            if (eventType == XmlPullParser.START_TAG) {
                applyStartTag(parser, editor);
            } else if (eventType == XmlPullParser.END_TAG && "map".equals(parser.getName())) {
                depth--;
            }
        }
    }

    private static void applyStartTag(XmlPullParser parser, SharedPreferences.Editor editor)
            throws Exception {
        String tag = parser.getName();
        String key = parser.getAttributeValue(null, "name");
        if (key == null) {
            return;
        }
        switch (tag) {
            case "string":
                editor.putString(key, parser.nextText());
                break;
            case "int":
                editor.putInt(key, Integer.parseInt(parser.getAttributeValue(null, "value")));
                break;
            case "boolean":
                editor.putBoolean(key, Boolean.parseBoolean(parser.getAttributeValue(null, "value")));
                break;
            case "long":
                editor.putLong(key, Long.parseLong(parser.getAttributeValue(null, "value")));
                break;
            case "float":
                editor.putFloat(key, Float.parseFloat(parser.getAttributeValue(null, "value")));
                break;
            case "set":
                editor.putStringSet(key, readStringSet(parser));
                break;
            default:
                break;
        }
    }

    private static Set<String> readStringSet(XmlPullParser parser) throws Exception {
        Set<String> set = new LinkedHashSet<>();
        int setDepth = 1;
        while (setDepth > 0) {
            int se = parser.next();
            if (se == XmlPullParser.START_TAG && "string".equals(parser.getName())) {
                set.add(parser.nextText());
            } else if (se == XmlPullParser.END_TAG && "set".equals(parser.getName())) {
                setDepth--;
            }
        }
        return set;
    }

    // ------------------------------------------------------------------
    // Internal helpers
    // ------------------------------------------------------------------

    private static void writeManifest(ZipOutputStream zos) throws IOException {
        zos.putNextEntry(new ZipEntry("manifest.properties"));
        try {
            Properties p = new Properties();
            p.setProperty("format.version", BACKUP_FORMAT_VERSION);
            p.store(zos, null);
        } finally {
            zos.closeEntry();
        }
    }

    private static void writePrefsEntry(ZipOutputStream zos, String name,
                                        SharedPreferences prefs, String[] excludeKeys) throws IOException {
        String entryName = "preferences/" + name + ".properties";
        zos.putNextEntry(new ZipEntry(entryName));
        try {
            Properties props = new Properties();
            Map<String, ?> all = prefs.getAll();
            for (Map.Entry<String, ?> e : all.entrySet()) {
                String key = e.getKey();
                if (excludeKeys != null && contains(excludeKeys, key)) {
                    continue;
                }
                Object val = e.getValue();
                if (val == null) {
                    continue;
                }
                String suffix = typeSuffix(val);
                props.setProperty(key + ":" + suffix, valueToString(val));
            }
            props.store(zos, null);
        } finally {
            zos.closeEntry();
        }
    }

    private static void readPrefsEntry(SharedPreferences prefs, InputStream in) throws IOException {
        Properties props = new Properties();
        props.load(in);
        SharedPreferences.Editor editor = prefs.edit();
        for (String fullKey : props.stringPropertyNames()) {
            int colonIdx = fullKey.lastIndexOf(':');
            if (colonIdx < 0) {
                continue;
            }
            String key = fullKey.substring(0, colonIdx);
            String type = fullKey.substring(colonIdx + 1);
            String value = props.getProperty(fullKey);
            putTypedValue(editor, key, type, value);
        }
        editor.commit();
    }

    private static Set<String> parseStringSet(String value) {
        Set<String> set = new LinkedHashSet<>();
        StringBuilder buf = new StringBuilder();
        boolean escaped = false;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (escaped) {
                buf.append(c);
                escaped = false;
            } else if (c == '\\') {
                escaped = true;
            } else if (c == ',') {
                set.add(buf.toString());
                buf.setLength(0);
            } else {
                buf.append(c);
            }
        }
        set.add(buf.toString());
        return set;
    }

    @SuppressWarnings("unchecked")
    private static void putTypedValue(SharedPreferences.Editor editor, String key, String type, String value) {
        try {
            switch (type) {
                case "bool":
                    editor.putBoolean(key, Boolean.parseBoolean(value));
                    break;
                case "int":
                    editor.putInt(key, Integer.parseInt(value));
                    break;
                case "long":
                    editor.putLong(key, Long.parseLong(value));
                    break;
                case "float":
                    editor.putFloat(key, Float.parseFloat(value));
                    break;
                case "string":
                    editor.putString(key, value);
                    break;
                case "stringset":
                    editor.putStringSet(key, parseStringSet(value));
                    break;
                default: break;
            }
        } catch (Exception ex) {
            Logger.logError(LOG_TAG, "Failed to restore key '" + key + "' (type=" + type + "): " + ex.getMessage());
        }
    }

    private static String typeSuffix(Object val) {
        final String suffix;
        if (val instanceof Boolean) {
            suffix = "bool";
        } else if (val instanceof Integer) {
            suffix = "int";
        } else if (val instanceof Long) {
            suffix = "long";
        } else if (val instanceof Float) {
            suffix = "float";
        } else if (val instanceof String) {
            suffix = "string";
        } else if (val instanceof Set) {
            suffix = "stringset";
        } else {
            suffix = "string";
        }
        return suffix;
    }

    @SuppressWarnings("unchecked")
    private static String valueToString(Object val) {
        if (val instanceof Set) {
            Set<String> set = (Set<String>) val;
            StringBuilder sb = new StringBuilder();
            for (String s : set) {
                if (sb.length() > 0) {
                    sb.append(',');
                }
                sb.append(s.replace("\\", "\\\\").replace(",", "\\,"));
            }
            return sb.toString();
        }
        return String.valueOf(val);
    }

    /**
     * Normalize a ZIP entry name by removing leading {@code ./} and {@code /} prefixes,
     * collapsing duplicate slashes and {@code /./} segments, and rejecting path traversal.
     * @return the normalized name, or {@code null} if the name is unsafe.
     */
    private static String normalizeZipEntryName(String name) {
        if (name == null) {
            return null;
        }
        name = stripLeadingZipSeparators(name.replace('\\', '/'));
        if (isUnsafeZipEntryName(name)) {
            return null;
        }
        return joinZipParts(name.split("/"));
    }

    @NonNull
    private static String stripLeadingZipSeparators(@NonNull String name) {
        while (name.startsWith("/")) {
            name = name.substring(1);
        }
        while (name.startsWith("./")) {
            name = name.substring(2);
        }
        return name;
    }

    @Nullable
    private static String joinZipParts(@NonNull String[] parts) {
        StringBuilder sb = new StringBuilder();
        for (String part : parts) {
            if (part.isEmpty() || ".".equals(part)) {
                continue;
            }
            if ("..".equals(part)) {
                return null;
            }
            if (sb.length() > 0) {
                sb.append('/');
            }
            sb.append(part);
        }
        return sb.toString();
    }

    private static boolean isUnsafeZipEntryName(String name) {
        return "..".equals(name) || name.startsWith("../")
            || name.contains("/../") || name.endsWith("/..");
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) != -1 && b != '\n') {
            if (b != '\r') {
                baos.write(b);
            }
        }
        String s = baos.toString("UTF-8").trim();
        return s.isEmpty() ? null : s;
    }

    private static SharedPreferences prefsForName(Context context, String name) {
        switch (name) {
            case PREFERENCES_APP:
                return context.getSharedPreferences(
                    TermuxConstants.TERMUX_DEFAULT_PREFERENCES_FILE_BASENAME_WITHOUT_EXTENSION, Context.MODE_PRIVATE);
            case PREFERENCES_UI:
                return context.getSharedPreferences(TermuxAppConstants.Preferences.FILE_NAME, Context.MODE_PRIVATE);
            case PREFERENCES_BOOTSTRAP:
                return context.getSharedPreferences("termux_bootstrap_state", Context.MODE_PRIVATE);
            default:
                return null;
        }
    }

    private static String configDestPath(String fileName) {
        switch (fileName) {
            case "colors.properties":
                return TermuxConstants.TERMUX_COLOR_PROPERTIES_FILE_PATH;
            case "colors.light.properties":
                return TermuxConstants.TERMUX_COLOR_LIGHT_PROPERTIES_FILE_PATH;
            case "colors.dark.properties":
                return TermuxConstants.TERMUX_COLOR_DARK_PROPERTIES_FILE_PATH;
            case "font.ttf":
                return TermuxConstants.TERMUX_FONT_FILE_PATH;
            case "termux.float.properties":
                return TermuxConstants.TERMUX_FLOAT_PROPERTIES_PRIMARY_FILE_PATH;
            default:
                return null;
        }
    }

    private static boolean abortIfCancelled(ResultListener listener, AtomicBoolean cancelled) {
        if (!isCancelled(cancelled)) {
            return false;
        }
        listener.onResult(CANCELLED_ERROR);
        return true;
    }

    private static boolean isCancelled(AtomicBoolean cancelled) {
        return cancelled != null && cancelled.get();
    }

    private static void report(ProgressCallback cb, String stage) {
        if (cb != null) {
            cb.onProgress(stage);
        }
    }

    private static boolean contains(String[] arr, String key) {
        for (String s : arr) {
            if (s.equals(key)) {
            return true;
        }
        }
        return false;
    }

    /** Copies files into ZIP entries and ZIP entries back to files. */
    private static final class FileEntryIo {

        private FileEntryIo() {}

        static void writeFileEntry(ZipOutputStream zos, String entryName, String filePath)
                throws IOException {
            File f = new File(filePath);
            if (!f.isFile()) {
                return;
            }
            zos.putNextEntry(new ZipEntry(entryName));
            try (FileInputStream fis = new FileInputStream(f)) {
                FileUtils.copyStream(fis, zos);
            } finally {
                zos.closeEntry();
            }
        }

        static void writeFileFromStream(String destPath, InputStream in) throws IOException {
            File f = new File(destPath);
            File parent = f.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
                throw new IOException("Failed to create directory: " + parent);
            }
            try (FileOutputStream fos = new FileOutputStream(f)) {
                FileUtils.copyStream(in, fos);
            }
        }
    }

}
