package com.termux.shared.termux.extrakeys;

import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.widget.ListView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;

import com.termux.shared.logger.Logger;
import com.termux.shared.termux.TermuxConstants;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Utilities for selecting a terminal font from the assets of the installed
 * <a href="https://github.com/termux/termux-styling">Termux:Style</a> plugin.
 * <p>
 * Fonts are stored as {@code .ttf} files under {@code assets/fonts/} in the styling APK.
 * The selected font is copied to {@code ~/.termux/font.ttf}, which the terminal loads
 * on the next styling reload. The sentinel {@link #FONT_DEFAULT} deletes the file, falling
 * back to {@link Typeface#MONOSPACE}.
 *
 * @see ColorSchemeUtils
 */
public final class FontUtils {

    private static final String LOG_TAG = "FontUtils";

    /** Termux:Style stores its fonts as {@code *.ttf} files under this asset folder. */
    private static final String STYLING_FONTS_ASSET_DIR = "fonts";

    /** App-cache folder holding decompressed copies of the Termux:Style fonts used for previews. */
    private static final String FONT_PREVIEW_CACHE_DIR = "font-previews";

    /** Sentinel value meaning "reset to the default terminal font (Monospace)". */
    public static final String FONT_DEFAULT = "Default";

    private FontUtils() {}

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
                if (f.endsWith(".ttf")) {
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
     * Turn a Termux:Style font asset file name into a human-readable label:
     * strip the extension, replace hyphens with spaces, and title-case words.
     */
    public static String fontDisplayName(String fileName) {
        if (FONT_DEFAULT.equals(fileName)) {
            return FONT_DEFAULT;
        }
        return ColorSchemeUtils.styleAssetDisplayName(fileName);
    }

    /**
     * Show the font picker dialog: lists the installed Termux:Style fonts (each drawn in itself,
     * {@link #FONT_DEFAULT} in {@link Typeface#MONOSPACE}), applies the selection to
     * {@code ~/.termux/font.ttf} and invokes {@code onApplied} for a live restyle.
     *
     * @param notInstalledMessage Message shown if Termux:Style is not installed.
     * @param onApplied Run after a font is applied; may be {@code null}.
     */
    public static void showFontDialog(Context context,
                                      CharSequence notInstalledMessage,
                                      Runnable onApplied) {
        final String[] fonts = listStylingFonts(context);
        final Context dialogContext = ColorSchemeUtils.createDialogContext(context);
        if (fonts == null) {
            ColorSchemeUtils.showNotInstalledDialog(dialogContext, notInstalledMessage);
            return;
        }

        // The framework's plain item rows cannot carry a per-row typeface, so the picker supplies
        // its own adapter; the rows it inflates are a single TextView each.
        final FontPreviewAdapter adapter = new FontPreviewAdapter(dialogContext, fonts);

        AlertDialog d = ColorSchemeUtils.showListDialog(dialogContext,
            dialogContext.getString(com.termux.shared.R.string.title_select_font),
            adapter, (dialog, which) -> {
                applyStylingFont(context, fonts[which]);
                if (onApplied != null) {
                    onApplied.run();
                }
                dialog.dismiss();
            });

        // Bounded like the color-scheme picker's: a long list would draw its last row past the
        // bottom edge, unreachable.
        final ListView list = d.getListView();
        if (list != null) {
            PickerDialogList.boundHeightToWindow(list);
        }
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

        if (!temp.renameTo(fontFile)) {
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
     * Copy the selected Termux:Style font to {@code ~/.termux/font.ttf} (or delete it for
     * {@link #FONT_DEFAULT} so the terminal falls back to {@link Typeface#MONOSPACE}).
     *
     * @param context  Any context (used to reach the styling package).
     * @param fileName The font asset file name to apply, or {@link #FONT_DEFAULT} to reset.
     * @return {@code true} if the font was successfully applied.
     */
    public static boolean applyStylingFont(Context context, String fileName) {
        File fontFile = TermuxConstants.TERMUX_FONT_FILE;

        if (FONT_DEFAULT.equals(fileName)) {
            if (fontFile.exists()) {
                fontFile.delete();
            }
            return true;
        }

        Context stylingContext = ColorSchemeUtils.getStylingContext(context);
        if (stylingContext == null) {
            return false;
        }

        // Ensure the ~/.termux directory exists.
        File fontDir = fontFile.getParentFile();
        if (fontDir != null && !fontDir.exists()) {
            fontDir.mkdirs();
        }

        try (InputStream in = stylingContext.getAssets()
                .open(STYLING_FONTS_ASSET_DIR + "/" + fileName);
             FileOutputStream out = new FileOutputStream(fontFile)) {
            ColorSchemeUtils.copyStream(in, out);
            return true;
        } catch (IOException e) {
            Logger.logError(LOG_TAG, "Failed to apply Termux:Style font \"" + fileName
                + "\": " + e.getMessage());
            return false;
        }
    }
}
