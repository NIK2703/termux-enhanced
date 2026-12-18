package com.termux.shared.termux.extrakeys;

import android.content.ContentResolver;
import android.content.Context;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Typeface;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.text.TextUtils;
import android.widget.ListView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.termux.shared.logger.Logger;
import com.termux.shared.termux.TermuxConstants;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Utilities for selecting a terminal font: fonts shipped by the installed
 * <a href="https://github.com/termux/termux-styling">Termux:Style</a> plugin as well as fonts
 * imported by the user from device storage.
 * <p>
 * Termux:Style fonts are stored as {@code .ttf} files under {@code assets/fonts/} in the plugin
 * APK. Imported fonts are copied into {@code ~/.termux/fonts/} and listed from there. The selected
 * font is copied to {@code ~/.termux/font.ttf}, which the terminal loads on the next styling
 * reload. The sentinel {@link #FONT_DEFAULT} deletes the file, falling back to
 * {@link Typeface#MONOSPACE}.
 *
 * @see ColorSchemeUtils
 */
public final class FontUtils {

    private static final String LOG_TAG = "FontUtils";

    /** Termux:Style stores its fonts as {@code *.ttf} files under this asset folder. */
    private static final String STYLING_FONTS_ASSET_DIR = "fonts";

    /** Folder under {@code ~/.termux} holding fonts imported from device storage. */
    private static final String IMPORTED_FONTS_DIR_NAME = "fonts";

    /** Prefix marking a font entry that refers to a file in {@link #IMPORTED_FONTS_DIR_NAME}. */
    private static final String IMPORTED_FONT_PREFIX = "imported:";

    /** App-cache folder holding decompressed copies of the Termux:Style fonts used for previews. */
    private static final String FONT_PREVIEW_CACHE_DIR = "font-previews";

    /** Sentinel value meaning "reset to the default terminal font (Monospace)". */
    public static final String FONT_DEFAULT = "Default";

    /** Result of {@link #deleteImportedFont(String)}: the file could not be removed. */
    public static final int DELETE_FONT_FAILED = 0;
    /** Result of {@link #deleteImportedFont(String)}: the file was removed. */
    public static final int DELETE_FONT_REMOVED = 1;
    /** Result of {@link #deleteImportedFont(String)}: the removed file was the applied font. */
    public static final int DELETE_FONT_REMOVED_ACTIVE = 2;

    /** Internal sentinel row that launches the system font file picker. */
    static final String FONT_ADD = "\u0000add_font";

    private static final int MAX_FONT_FILE_NAME_LENGTH = 120;

    private FontUtils() {}

    /** Directory holding imported fonts. */
    @NonNull
    private static File importedFontsDir() {
        return new File(TermuxConstants.TERMUX_DATA_HOME_DIR_PATH, IMPORTED_FONTS_DIR_NAME);
    }

    private static boolean isSupportedFontFileName(@NonNull String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.endsWith(".ttf") || lower.endsWith(".otf");
    }

    /**
     * List the font files shipped by the installed Termux:Style app, read directly from its
     * assets (no duplication, always current). The returned array is the asset file names (e.g.
     * {@code JetBrains-Mono.ttf}) sorted alphabetically, with {@link #FONT_DEFAULT} first.
     *
     * @return The font file names, or {@code null} if Termux:Style is not installed / has no assets.
     */
    public static String[] listStylingFonts(Context context) {
        Context stylingContext = ColorSchemeUtils.getStylingContext(context);
        if (stylingContext == null) {
            return null;
        }
        try {
            String[] files = stylingContext.getAssets().list(STYLING_FONTS_ASSET_DIR);
            if (files == null) {
                return null;
            }
            List<String> fonts = new ArrayList<>();
            for (String f : files) {
                if (isSupportedFontFileName(f)) {
                    fonts.add(f);
                }
            }
            if (fonts.isEmpty()) {
                return null;
            }
            Collections.sort(fonts, String.CASE_INSENSITIVE_ORDER);
            fonts.add(0, FONT_DEFAULT);
            return fonts.toArray(new String[0]);
        } catch (IOException e) {
            Logger.logError(LOG_TAG, "Failed to list Termux:Style font assets: " + e.getMessage());
            return null;
        }
    }

    /**
     * List every entry shown by the font picker: {@link #FONT_DEFAULT}, optionally the "Add font"
     * row, imported fonts, and Termux:Style fonts.
     */
    @NonNull
    private static String[] listFonts(Context context, boolean includeAddRow) {
        List<String> fonts = new ArrayList<>();
        fonts.add(FONT_DEFAULT);
        if (includeAddRow) {
            fonts.add(FONT_ADD);
        }

        List<String> imported = new ArrayList<>();
        File[] importedFiles = importedFontsDir().listFiles();
        if (importedFiles != null) {
            for (File file : importedFiles) {
                if (file.isFile() && file.length() > 0
                        && isSupportedFontFileName(file.getName())) {
                    imported.add(IMPORTED_FONT_PREFIX + file.getName());
                }
            }
        }
        Collections.sort(imported, String.CASE_INSENSITIVE_ORDER);
        fonts.addAll(imported);

        Context stylingContext = ColorSchemeUtils.getStylingContext(context);
        if (stylingContext != null) {
            try {
                String[] files = stylingContext.getAssets().list(STYLING_FONTS_ASSET_DIR);
                if (files != null) {
                    List<String> styling = new ArrayList<>();
                    for (String f : files) {
                        if (isSupportedFontFileName(f)) {
                            styling.add(f);
                        }
                    }
                    Collections.sort(styling, String.CASE_INSENSITIVE_ORDER);
                    fonts.addAll(styling);
                }
            } catch (IOException e) {
                Logger.logError(LOG_TAG, "Failed to list Termux:Style font assets: " + e.getMessage());
            }
        }

        return fonts.toArray(new String[0]);
    }

    /**
     * Turn a font entry into a human-readable label: strip any internal prefix and extension,
     * replace hyphens with spaces, and title-case words.
     */
    public static String fontDisplayName(String fileName) {
        return fontDisplayName(null, fileName);
    }

    /** Context-aware variant used for localized synthetic entries such as "Add font…". */
    public static String fontDisplayName(@Nullable Context context, String fileName) {
        if (FONT_DEFAULT.equals(fileName)) {
            return FONT_DEFAULT;
        }
        if (FONT_ADD.equals(fileName)) {
            return context != null
                ? context.getString(com.termux.shared.R.string.font_picker_add)
                : "Add font\u2026";
        }
        String name = fileName.startsWith(IMPORTED_FONT_PREFIX)
            ? fileName.substring(IMPORTED_FONT_PREFIX.length()) : fileName;
        return ColorSchemeUtils.styleAssetDisplayName(name);
    }

    /**
     * Show the font picker dialog: lists the default font, imported fonts (each drawn in itself)
     * and the installed Termux:Style fonts, applies the selection to {@code ~/.termux/font.ttf}
     * and invokes {@code onApplied} for a live restyle.
     *
     * @param notInstalledMessage Message shown when no font entries are available.
     * @param onApplied Run after a font is applied; may be {@code null}.
     */
    public static void showFontDialog(Context context,
                                      CharSequence notInstalledMessage,
                                      Runnable onApplied) {
        showFontDialog(context, notInstalledMessage, onApplied, null);
    }

    /**
     * Same as {@link #showFontDialog(Context, CharSequence, Runnable)}, with an optional
     * {@code onAddFont} callback that adds an "Add font…" row opening a file picker.
     */
    public static void showFontDialog(Context context,
                                      CharSequence notInstalledMessage,
                                      Runnable onApplied,
                                      @Nullable Runnable onAddFont) {
        final String[] fonts = listFonts(context, onAddFont != null);
        final Context dialogContext = ColorSchemeUtils.createDialogContext(context);
        if (fonts == null || fonts.length == 0) {
            ColorSchemeUtils.showNotInstalledDialog(dialogContext, notInstalledMessage);
            return;
        }

        // The framework's plain item rows cannot carry a per-row typeface, so the picker supplies
        // its own adapter.
        final FontPreviewAdapter adapter = new FontPreviewAdapter(dialogContext, fonts);

        AlertDialog d = ColorSchemeUtils.showListDialog(dialogContext,
            dialogContext.getString(com.termux.shared.R.string.title_select_font),
            adapter, (dialog, which) -> {
                final String selected = adapter.entryAt(which);
                if (FONT_ADD.equals(selected)) {
                    dialog.dismiss();
                    if (onAddFont != null) {
                        onAddFont.run();
                    }
                    return;
                }
                final boolean applied = applyStylingFont(context, selected);
                dialog.dismiss();
                if (applied && onApplied != null) {
                    onApplied.run();
                }
            });

        // Bounded like the color-scheme picker's: a long list would draw its last row past the
        // bottom edge, unreachable.
        final ListView list = d.getListView();
        if (list != null) {
            PickerDialogList.boundHeightToWindow(list);
            // Imported fonts are deleted from their own rows via a long-press confirmation, so
            // ordinary rows stay plain list items and remain selectable as a whole.
            list.setOnItemLongClickListener((parent, view, position, id) -> {
                if (position < 0 || position >= adapter.getCount()) {
                    return false;
                }
                final String entry = adapter.entryAt(position);
                if (!isImportedFontEntry(entry)) {
                    return false;
                }
                showDeleteImportedFontDialog(dialogContext, adapter, entry, onApplied);
                return true;
            });
        }
    }

    /** Confirm and delete an imported font chosen by long-pressing its picker row. */
    private static void showDeleteImportedFontDialog(@NonNull Context dialogContext,
                                                     @NonNull FontPreviewAdapter adapter,
                                                     @NonNull String entry,
                                                     @Nullable Runnable onApplied) {
        new MaterialAlertDialogBuilder(dialogContext)
            .setTitle(com.termux.shared.R.string.font_picker_delete_title)
            .setMessage(fontDisplayName(dialogContext, entry))
            .setPositiveButton(com.termux.shared.R.string.action_delete, (dialog, which) -> {
                final int result = deleteImportedFont(entry);
                if (result == DELETE_FONT_FAILED) {
                    return;
                }
                adapter.removeEntry(entry);
                if (result == DELETE_FONT_REMOVED_ACTIVE && onApplied != null) {
                    onApplied.run();
                }
            })
            .setNegativeButton(com.termux.shared.R.string.action_cancel, null)
            .show();
    }

    /**
     * Load any picker entry as a {@link Typeface}, so it can be previewed before it is applied.
     *
     * @param fontEntry An entry returned by the font picker list.
     * @return the typeface, or {@code null} when it cannot be parsed — the caller should then fall
     *         back to {@link Typeface#MONOSPACE}.
     */
    @Nullable
    public static Typeface loadFontTypeface(@Nullable Context context, @NonNull String fontEntry) {
        if (fontEntry.startsWith(IMPORTED_FONT_PREFIX)) {
            final File fontFile = importedFontFile(fontEntry);
            if (fontFile == null || !fontFile.isFile() || fontFile.length() == 0) {
                return null;
            }
            try {
                return Typeface.createFromFile(fontFile);
            } catch (Exception e) {
                Logger.logError(LOG_TAG, "Failed to load imported font \"" + fontEntry
                    + "\": " + e.getMessage());
                return null;
            } catch (OutOfMemoryError e) {
                Logger.logError(LOG_TAG, "Ran out of memory while loading an imported font preview");
                return null;
            }
        }
        return loadStylingTypeface(context, fontEntry);
    }

    /**
     * Load a Termux:Style font as a {@link Typeface}, so it can be previewed before it is applied.
     *
     * <p>The fonts are shipped compressed, and {@link Typeface#createFromAsset} answers that by
     * reading the whole asset into a direct {@link java.nio.ByteBuffer} that is as large as the
     * font and is charged to the app's heap. The bigger faces here are 6 MB, and a preview row
     * keeps its typeface alive, so loading a picker's worth of them that way exhausted the heap.
     * The asset is therefore decompressed once into the app cache and opened with
     * {@link Typeface#createFromFile}, which memory-maps the file instead of copying it into Java
     * memory. This also keeps previews out of the framework's process-wide cache of typefaces
     * loaded from assets, which would otherwise retain them after the dialog is closed.
     *
     * @param fileName The font asset file name, as returned by {@link #listStylingFonts}.
     * @return the typeface, or {@code null} when Termux:Style is missing or the file cannot be
     *         parsed — the caller should then fall back to {@link Typeface#MONOSPACE}.
     */
    @Nullable
    public static Typeface loadStylingTypeface(@Nullable Context context, @NonNull String fileName) {
        final Context stylingContext = ColorSchemeUtils.getStylingContext(context);
        if (stylingContext == null || context == null) {
            return null;
        }
        try {
            final File fontFile = cachedStylingFont(context, stylingContext, fileName);
            return fontFile != null ? Typeface.createFromFile(fontFile) : null;
        } catch (Exception e) {
            Logger.logError(LOG_TAG, "Failed to load Termux:Style font \"" + fileName + "\": " + e.getMessage());
            return null;
        } catch (OutOfMemoryError e) {
            // A preview is optional: a row that cannot afford its typeface is still selectable.
            // Logged without building a message, since the heap is already exhausted.
            Logger.logError(LOG_TAG, "Ran out of memory while loading a Termux:Style font preview");
            return null;
        }
    }

    /**
     * Import a font selected through the system document picker into {@code ~/.termux/fonts/}.
     *
     * <p>The stream is copied to a temporary file first and parsed with {@link Typeface} before
     * it is promoted to its final name, so a cancelled/failed read or a non-font file never shows
     * up in the picker or replaces an existing font.
     *
     * @return the imported font entry, or {@code null} if the font could not be imported.
     */
    @Nullable
    public static String importFont(@Nullable Context context, @Nullable Uri uri) {
        if (context == null || uri == null) {
            return null;
        }
        final String fileName = resolveImportedFileName(context, uri);
        if (fileName == null) {
            return null;
        }

        final File dir = importedFontsDir();
        if (!dir.isDirectory() && !dir.mkdirs()) {
            Logger.logError(LOG_TAG, "Failed to create the imported fonts directory \"" + dir + "\"");
            return null;
        }

        File temp = null;
        try {
            temp = File.createTempFile(".font-import-", ".tmp", dir);
            final ContentResolver resolver = context.getContentResolver();
            if (resolver == null) {
                return null;
            }
            try (InputStream in = resolver.openInputStream(uri)) {
                if (in == null) {
                    return null;
                }
                try (FileOutputStream out = new FileOutputStream(temp)) {
                    ColorSchemeUtils.copyStream(in, out);
                }
            }
            if (temp.length() == 0) {
                return null;
            }
            try {
                if (Typeface.createFromFile(temp) == null) {
                    Logger.logError(LOG_TAG, "Imported file is not a valid font: " + fileName);
                    return null;
                }
            } catch (Exception e) {
                Logger.logError(LOG_TAG, "Imported file is not a valid font \"" + fileName
                    + "\": " + e.getMessage());
                return null;
            } catch (OutOfMemoryError e) {
                Logger.logError(LOG_TAG, "Ran out of memory while validating an imported font");
                return null;
            }

            final File target = new File(dir, fileName);
            if (!replaceFile(temp, target)) {
                Logger.logError(LOG_TAG, "Failed to store the imported font \"" + target + "\"");
                return null;
            }
            temp = null;
            return IMPORTED_FONT_PREFIX + fileName;
        } catch (Exception e) {
            Logger.logError(LOG_TAG, "Failed to import font \"" + fileName + "\": " + e.getMessage());
            return null;
        } finally {
            if (temp != null) {
                temp.delete();
            }
        }
    }

    @Nullable
    private static String resolveImportedFileName(@NonNull Context context, @NonNull Uri uri) {
        String displayName = null;
        Cursor cursor = null;
        try {
            final ContentResolver resolver = context.getContentResolver();
            if (resolver != null) {
                cursor = resolver.query(uri, new String[]{OpenableColumns.DISPLAY_NAME},
                    null, null, null);
                if (cursor != null && cursor.moveToFirst()) {
                    int column = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                    if (column >= 0) {
                        displayName = cursor.getString(column);
                    }
                }
            }
        } catch (Exception e) {
            Logger.logError(LOG_TAG, "Failed to read the font display name: " + e.getMessage());
        } finally {
            if (cursor != null) {
                cursor.close();
            }
        }

        if (TextUtils.isEmpty(displayName)) {
            displayName = uri.getLastPathSegment();
        }
        if (TextUtils.isEmpty(displayName)) {
            displayName = "font.ttf";
        }

        int slash = Math.max(displayName.lastIndexOf('/'), displayName.lastIndexOf('\\'));
        if (slash >= 0) {
            displayName = displayName.substring(slash + 1);
        }
        displayName = displayName.trim();

        StringBuilder safe = new StringBuilder(displayName.length());
        for (int i = 0; i < displayName.length(); i++) {
            char c = displayName.charAt(i);
            if (c < 0x20 || c == '/' || c == '\\' || c == ':' || c == '"' || c == '*') {
                safe.append('_');
            } else {
                safe.append(c);
            }
        }
        String name = safe.toString();
        while (name.startsWith(".")) {
            name = name.substring(1);
        }
        if (name.isEmpty()) {
            name = "font.ttf";
        }
        if (!isSupportedFontFileName(name)) {
            name = name + ".ttf";
        }
        if (name.length() > MAX_FONT_FILE_NAME_LENGTH) {
            String lower = name.toLowerCase(Locale.ROOT);
            String extension = lower.endsWith(".otf") ? ".otf" : ".ttf";
            name = name.substring(0, MAX_FONT_FILE_NAME_LENGTH - extension.length()) + extension;
        }
        return name;
    }

    @Nullable
    private static File importedFontFile(@NonNull String entry) {
        if (!entry.startsWith(IMPORTED_FONT_PREFIX)) {
            return null;
        }
        String name = entry.substring(IMPORTED_FONT_PREFIX.length());
        if (name.isEmpty() || name.indexOf('/') >= 0 || name.indexOf('\\') >= 0) {
            return null;
        }
        return new File(importedFontsDir(), name);
    }

    static boolean isImportedFontEntry(@NonNull String entry) {
        return entry.startsWith(IMPORTED_FONT_PREFIX);
    }

    /**
     * Delete an imported font file. If it is the font currently applied to the terminal, the
     * applied {@code ~/.termux/font.ttf} copy is removed as well so the terminal falls back to
     * the default font at the next restyle.
     *
     * @return one of the {@code DELETE_FONT_*} constants.
     */
    public static int deleteImportedFont(@NonNull String entry) {
        final File file = importedFontFile(entry);
        if (file == null || !file.isFile()) {
            return DELETE_FONT_FAILED;
        }
        final File appliedFont = TermuxConstants.TERMUX_FONT_FILE;
        final boolean wasActive = sameFileContents(file, appliedFont);
        if (!file.delete()) {
            Logger.logError(LOG_TAG, "Failed to delete imported font \"" + entry + "\"");
            return DELETE_FONT_FAILED;
        }
        if (wasActive) {
            if (appliedFont.isFile()) {
                appliedFont.delete();
            }
            return DELETE_FONT_REMOVED_ACTIVE;
        }
        return DELETE_FONT_REMOVED;
    }

    /** Byte-for-byte comparison, used to tell whether an imported font is the applied one. */
    private static boolean sameFileContents(@NonNull File first, @NonNull File second) {
        if (!first.isFile() || !second.isFile() || first.length() != second.length()) {
            return false;
        }
        try (InputStream inA = new FileInputStream(first);
             InputStream inB = new FileInputStream(second)) {
            final byte[] bufferA = new byte[8192];
            final byte[] bufferB = new byte[8192];
            while (true) {
                final int readA = inA.read(bufferA);
                if (readA == -1) {
                    return inB.read() == -1;
                }
                int readBTotal = 0;
                while (readBTotal < readA) {
                    final int readB = inB.read(bufferB, readBTotal, readA - readBTotal);
                    if (readB == -1) {
                        return false;
                    }
                    readBTotal += readB;
                }
                for (int i = 0; i < readA; i++) {
                    if (bufferA[i] != bufferB[i]) {
                        return false;
                    }
                }
            }
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * Return a decompressed copy of a Termux:Style font, creating it once per installed styling
     * version.
     *
     * <p>The copy is written next to its destination and renamed, so a write interrupted by a
     * process kill can never leave a truncated file that a later run would map as a valid font.
     * The version in the path keeps previews of an updated plugin from being served from an old
     * copy, and stale version folders are removed when the first font of a new version is needed.
     */
    @Nullable
    private static File cachedStylingFont(@NonNull Context context, @NonNull Context stylingContext,
                                          @NonNull String fileName) {
        final File appCache = context.getCacheDir();
        if (appCache == null) {
            return null;
        }
        final File cacheRoot = new File(appCache, FONT_PREVIEW_CACHE_DIR);
        final File cacheDir = new File(cacheRoot, Long.toString(stylingVersion(stylingContext)));
        final File fontFile = new File(cacheDir, fileName);
        if (fontFile.isFile() && fontFile.length() > 0) {
            return fontFile;
        }

        if (!cacheDir.isDirectory()) {
            deleteStaleFontCaches(cacheRoot, cacheDir.getName());
            if (!cacheDir.mkdirs()) {
                Logger.logError(LOG_TAG, "Failed to create the font preview cache \"" + cacheDir + "\"");
                return null;
            }
        }

        final File temp = new File(cacheDir, fileName + ".tmp");
        try (InputStream in = stylingContext.getAssets()
                .open(STYLING_FONTS_ASSET_DIR + "/" + fileName);
             FileOutputStream out = new FileOutputStream(temp)) {
            ColorSchemeUtils.copyStream(in, out);
        } catch (IOException e) {
            temp.delete();
            Logger.logError(LOG_TAG, "Failed to cache Termux:Style font \"" + fileName
                + "\": " + e.getMessage());
            return null;
        }

        if (!replaceFile(temp, fontFile)) {
            temp.delete();
            Logger.logError(LOG_TAG, "Failed to store the cached font \"" + fontFile + "\"");
            return null;
        }
        return fontFile;
    }

    /** The installed Termux:Style version, or {@code 0} if it cannot be read. */
    private static long stylingVersion(@NonNull Context stylingContext) {
        try {
            return stylingContext.getPackageManager()
                .getPackageInfo(stylingContext.getPackageName(), 0).lastUpdateTime;
        } catch (PackageManager.NameNotFoundException e) {
            return 0L;
        }
    }

    /** Remove font preview caches of other styling versions, keeping {@code keepName}. */
    private static void deleteStaleFontCaches(@NonNull File cacheRoot, @NonNull String keepName) {
        final File[] versions = cacheRoot.listFiles();
        if (versions == null) {
            return;
        }
        for (File version : versions) {
            if (keepName.equals(version.getName())) {
                continue;
            }
            final File[] fonts = version.listFiles();
            if (fonts != null) {
                for (File font : fonts) {
                    font.delete();
                }
            }
            version.delete();
        }
    }

    /**
     * Copy the selected font (Termux:Style asset or imported file) to {@code ~/.termux/font.ttf}
     * (or delete it for {@link #FONT_DEFAULT} so the terminal falls back to
     * {@link Typeface#MONOSPACE}).
     *
     * @param context  Any context (used to reach the styling package).
     * @param fileName A picker entry, or {@link #FONT_DEFAULT} to reset.
     * @return {@code true} if the font was successfully applied.
     */
    public static boolean applyStylingFont(Context context, String fileName) {
        final File fontFile = TermuxConstants.TERMUX_FONT_FILE;

        if (FONT_DEFAULT.equals(fileName)) {
            if (fontFile.exists()) {
                fontFile.delete();
            }
            return !fontFile.exists();
        }

        final InputStream in;
        if (fileName.startsWith(IMPORTED_FONT_PREFIX)) {
            final File imported = importedFontFile(fileName);
            if (imported == null || !imported.isFile()) {
                return false;
            }
            try {
                in = new FileInputStream(imported);
            } catch (IOException e) {
                Logger.logError(LOG_TAG, "Failed to open imported font \"" + fileName
                    + "\": " + e.getMessage());
                return false;
            }
        } else {
            final Context stylingContext = ColorSchemeUtils.getStylingContext(context);
            if (stylingContext == null) {
                return false;
            }
            try {
                in = stylingContext.getAssets()
                    .open(STYLING_FONTS_ASSET_DIR + "/" + fileName);
            } catch (IOException e) {
                Logger.logError(LOG_TAG, "Failed to apply Termux:Style font \"" + fileName
                    + "\": " + e.getMessage());
                return false;
            }
        }

        try (InputStream stream = in) {
            return writeFontFile(stream, fontFile);
        } catch (IOException e) {
            Logger.logError(LOG_TAG, "Failed to apply font \"" + fileName + "\": " + e.getMessage());
            return false;
        }
    }

    /** Atomically replace the terminal's {@code font.ttf} with the given stream. */
    private static boolean writeFontFile(@NonNull InputStream in, @NonNull File fontFile) throws IOException {
        final File fontDir = fontFile.getParentFile();
        if (fontDir != null && !fontDir.isDirectory() && !fontDir.mkdirs()) {
            Logger.logError(LOG_TAG, "Failed to create the font directory \"" + fontDir + "\"");
            return false;
        }
        final File dir = fontDir != null ? fontDir : new File(".");
        File temp = null;
        try {
            temp = File.createTempFile(".font-apply-", ".tmp", dir);
            try (FileOutputStream out = new FileOutputStream(temp)) {
                ColorSchemeUtils.copyStream(in, out);
            }
            if (!replaceFile(temp, fontFile)) {
                Logger.logError(LOG_TAG, "Failed to store the terminal font \"" + fontFile + "\"");
                return false;
            }
            temp = null;
            return true;
        } finally {
            if (temp != null) {
                temp.delete();
            }
        }
    }

    private static boolean replaceFile(@NonNull File source, @NonNull File target) {
        if (source.renameTo(target)) {
            return true;
        }
        if (target.exists() && target.delete() && source.renameTo(target)) {
            return true;
        }
        return false;
    }
}
