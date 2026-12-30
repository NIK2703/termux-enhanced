package com.termux.shared.termux.extrakeys;

import android.content.ContentResolver;
import android.content.Context;
import android.content.DialogInterface;
import android.content.res.Resources;
import android.net.Uri;
import android.os.Build;
import android.view.ContextThemeWrapper;
import android.view.View;
import android.widget.ListAdapter;
import android.widget.ListView;

import androidx.appcompat.app.AlertDialog;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import com.termux.terminal.TerminalColors;
import com.termux.terminal.TextStyle;
import com.termux.shared.android.PackageUtils;
import com.termux.shared.file.FileUtils;
import com.termux.shared.logger.Logger;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.shared.R;
import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.termux.monet.MonetSchemeStore;
import com.termux.shared.termux.monet.SchemeVariant;
import com.termux.shared.termux.settings.preferences.TermuxAppSharedPreferences;
import com.termux.shared.termux.settings.properties.TermuxAppSharedProperties;
import com.termux.shared.termux.settings.properties.TermuxPropertyConstants;
import com.termux.shared.theme.NightMode;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Properties;

/**
 * Per-theme terminal color scheme selection.
 *
 * <p>The selected scheme is stored in the app {@link android.content.SharedPreferences}, not in
 * {@code ~/.termux/termux.properties}: that file is renamed away by the preferences migration, so
 * a selection kept there was lost on every restart.
 */
public final class ColorSchemeUtils {

    private static final String LOG_TAG = "ColorSchemeUtils";

    /** Key selecting the color scheme for the light app theme. */
    public static final String KEY_COLOR_SCHEME_LIGHT = TermuxPropertyConstants.KEY_COLOR_SCHEME_LIGHT;
    /** Key selecting the color scheme for the dark app theme. */
    public static final String KEY_COLOR_SCHEME_DARK = TermuxPropertyConstants.KEY_COLOR_SCHEME_DARK;

    /**
     * Prefix of the scheme names written by pre-Monet builds ({@code Material-You-Light} /
     * {@code Material-You-Dark}); they mean today's {@link #SCHEME_MONET}.
     */
    private static final String LEGACY_MATERIAL_YOU_PREFIX = "Material-You";

    /** Perceived-brightness threshold (0-255) above which a color is treated as "light". */
    public static final int LIGHTNESS_THRESHOLD = 130;

    private ColorSchemeUtils() {}

    /**
     * Cached handle on the app {@link android.content.SharedPreferences}.
     *
     * <p>Read on every tab switch (through {@code buildSchemeKey()}), so it is resolved once and
     * then reused: {@link TermuxAppSharedProperties#getPreferences()} is a plain field read, and
     * building a new instance would redo a package-context lookup plus the font-variable setup.
     */
    @Nullable
    private static volatile TermuxAppSharedPreferences sPreferences;

    /**
     * The app preferences, or {@code null} when they are not reachable yet (which must not happen
     * inside the app: {@code TermuxApplication} initializes them before any activity runs).
     *
     * @param context An optional context used as a fallback source; may be {@code null}.
     */
    @Nullable
    private static TermuxAppSharedPreferences preferences(@Nullable Context context) {
        TermuxAppSharedPreferences prefs = sPreferences;
        if (prefs != null) {
            return prefs;
        }

        prefs = TermuxAppSharedProperties.getPreferences();
        if (prefs == null && context != null) {
            prefs = TermuxAppSharedPreferences.build(context);
        }
        sPreferences = prefs;
        return prefs;
    }

    /**
     * Convert an integer percentage (0‑100) to an alpha byte (0‑255).
     * Uses {@link Math#round} so 5% → 13 (0x0D) and 12% → 31 (0x1F),
     * matching the historical hardcoded defaults exactly.
     */
    public static int percentToAlpha(int percent) {
        int a = Math.round(percent * 255.0f / 100.0f);
        if (a < 0) {
            return 0;
        }
        if (a > 255) {
            return 255;
        }
        return a;
    }

    /** @deprecated Use {@link #getButtonBackground(boolean, int)} to honour user transparency slider. */
    @Deprecated
    public static int getButtonBackground(boolean isLight) {
        return getButtonBackground(isLight, 5);
    }

    /**
     * Build a translucent button background colour.
     *
     * @param isLight       Whether the colour scheme is perceived as light.
     * @param alphaPercent  User-configured alpha percentage (0‑20).
     * @return An ARGB colour with the given alpha over dark (light scheme) or light (dark scheme) base.
     */
    public static int getButtonBackground(boolean isLight, int alphaPercent) {
        return composeTranslucentColor(alphaPercent, isLight);
    }

    /** @deprecated Use {@link #getButtonActiveBackground(boolean, int)} to honour user transparency slider. */
    @Deprecated
    public static int getButtonActiveBackground(boolean isLight) {
        return getButtonActiveBackground(isLight, 12);
    }

    /**
     * Build a translucent active/pressed button background colour.
     *
     * @param isLight       Whether the colour scheme is perceived as light.
     * @param alphaPercent  User-configured alpha percentage (10‑20).
     * @return An ARGB colour with the given alpha over dark (light scheme) or light (dark scheme) base.
     */
    public static int getButtonActiveBackground(boolean isLight, int alphaPercent) {
        return composeTranslucentColor(alphaPercent, isLight);
    }

    private static int composeTranslucentColor(int alphaPercent, boolean isLight) {
        int alpha = percentToAlpha(alphaPercent);
        int base = isLight ? 0x000000 : 0xFFFFFF;
        return (alpha << 24) | base;
    }

    /**
     * Whether {@code argb} is perceived as light — decides e.g. whether panel buttons need a dark
     * or light translucent background and whether the status bar needs dark or light icons.
     */
    public static boolean isColorLight(int argb) {
        return TerminalColors.getPerceivedBrightnessOfColor(argb) >= LIGHTNESS_THRESHOLD;
    }

    /** Format an RGB color as the {@code #rrggbb} value used by colors.properties files. */
    @NonNull
    public static String formatHexColor(int color) {
        return String.format(Locale.ROOT, "#%06x", color & 0xFFFFFF);
    }

    /**
     * Parse a {@code #rrggbb} (or {@code #rgb}) color value as used in colors.properties files.
     *
     * @return The opaque ARGB color, or {@code 0} if the value is not a valid hex color.
     */
    public static int parseHexColor(@Nullable String value) {
        if (value == null) {
            return 0;
        }
        String text = value.trim();
        if (text.startsWith("#")) {
            text = text.substring(1);
        }
        if (text.length() == 3) {
            final StringBuilder expanded = new StringBuilder(6);
            for (int i = 0; i < 3; i++) {
                final char c = text.charAt(i);
                if (!isHexDigit(c)) {
                    return 0;
                }
                expanded.append(c).append(c);
            }
            text = expanded.toString();
        }
        if (text.length() != 6) {
            return 0;
        }
        for (int i = 0; i < 6; i++) {
            if (!isHexDigit(text.charAt(i))) {
                return 0;
            }
        }
        try {
            return 0xFF000000 | Integer.parseInt(text, 16);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static boolean isHexDigit(char c) {
        return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
    }

    /**
     * @return Whether the currently applied terminal color scheme (the static
     *         {@link TerminalColors#COLOR_SCHEME}) is light, based on its background color.
     */
    public static boolean isTerminalSchemeLight() {
        int background = TerminalColors.COLOR_SCHEME.mDefaultColors[TextStyle.COLOR_INDEX_BACKGROUND];
        return isColorLight(background);
    }

    /**
     * @return The foreground color of the currently applied terminal color scheme, or a
     *         contrast color (black/white) derived from its background when no custom scheme is
     *         active (i.e. the built-in default was used).
     */
    public static int getSchemeForeground() {
        int foreground = TerminalColors.COLOR_SCHEME.mDefaultColors[TextStyle.COLOR_INDEX_FOREGROUND];
        // Guarantee readable panel/button/tab text against the scheme background: force black on a
        // light scheme and white on a dark scheme whenever the foreground would otherwise be
        // low-contrast. Symmetric guard (previously only white-on-light was handled), which fixes
        // black text on a dark background in night mode.
        boolean schemeLight = isTerminalSchemeLight();
        boolean foregroundLight = TerminalColors.getPerceivedBrightnessOfColor(foreground) >= LIGHTNESS_THRESHOLD;
        if (schemeLight && foregroundLight) {
            return 0xFF000000;
        }
        if (!schemeLight && !foregroundLight) {
            return 0xFFFFFFFF;
        }
        return foreground;
    }

    /**
     * Whether the given colors.properties actually defines real terminal color keys
     * (background / foreground / cursor / colorN). A file that contains only comments or
     * unrelated keys (e.g. the "Default" marker written by Termux:Style) is treated as
     * "no custom colors".
     */
    public static boolean hasRealColors(Properties props) {
        for (String key : props.stringPropertyNames()) {
            if ("foreground".equals(key) || "background".equals(key) || "cursor".equals(key)
                    || key.startsWith("color")) {
                return true;
            }
        }
        return false;
    }

    /**
     * Load and apply a user colors.properties to the static {@link TerminalColors#COLOR_SCHEME}.
     *
     * @param file The {@code ~/.termux/colors.properties} file.
     * @return {@code true} if a real (non-default) custom color scheme was applied,
     *         {@code false} if the file is absent or only a "Default" marker (in which case the
     *         caller should fall back to the theme-derived light/dark scheme).
     */
    public static boolean loadTerminalColorScheme(File file) {
        if (file == null || !file.isFile()) {
            return false;
        }
        final Properties props = new Properties();
        try (InputStream in = new FileInputStream(file)) {
            props.load(in);
        } catch (Exception e) {
            return false;
        }
        if (!hasRealColors(props)) {
            return false;
        }
        try {
            TerminalColors.COLOR_SCHEME.updateWith(props);
        } catch (RuntimeException e) {
            Logger.logError(LOG_TAG, "Failed to parse color scheme \"" + file + "\": " + e.getMessage());
            return false;
        }
        return true;
    }

    /**
     * Ensure the static {@link TerminalColors#COLOR_SCHEME} reflects the given night mode — see
     * {@link #applyColorSchemeForTheme(Context, boolean, Properties)} for the resolution chain.
     * The Monet step needs a {@code Context}, so with this overload it is always skipped.
     *
     * @param isNight     {@code true} for night (dark) mode.
     * @param lightScheme light-mode fallback colors; may be {@code null} (dark is used).
     * @return {@code true} if a custom per-theme color file was loaded, {@code false} if the
     * built-in default scheme was applied instead.
     */
    public static boolean ensureColorSchemeForTheme(boolean isNight, Properties lightScheme) {
        return ensureColorSchemeForTheme(null, isNight, lightScheme);
    }

    /**
     * Ensure the static {@link TerminalColors#COLOR_SCHEME} reflects the given night mode — see
     * {@link #applyColorSchemeForTheme(Context, boolean, Properties)} for the resolution chain.
     *
     * @param context     Used to read the system palette; may be {@code null}, in which case the
     *                    Monet step is skipped.
     * @param isNight     {@code true} for night (dark) mode.
     * @param lightScheme light-mode fallback colors; may be {@code null} (dark is used).
     * @return {@code true} if a custom or generated scheme was applied, {@code false} if the
     * built-in default scheme was applied instead.
     */
    public static boolean ensureColorSchemeForTheme(Context context, boolean isNight,
                                                    Properties lightScheme) {
        return applyColorSchemeForTheme(context, isNight, lightScheme);
    }

    /**
     * The one and only resolution chain for a theme's terminal colors. Every caller (the activity,
     * the session client, the extra-keys editor) must funnel through here so that "Default" and
     * "Monet" cannot disagree between surfaces.
     *
     * <p>Priority:
     * <ol>
     *   <li>the per-theme Termux:Style file ({@code colors.light/dark.properties}), if present;</li>
     *   <li>the generated Monet scheme — <b>only</b> when the theme actually selected one
     *       ({@code Monet} / {@code Monet-&lt;variant&gt;});</li>
     *   <li>the built-in scheme: {@code lightScheme} in light mode, the default dark scheme
     *       (black background) otherwise. This is the "Default" behaviour and is deliberately
     *       <b>not</b> Material-derived.</li>
     * </ol>
     *
     * @param context     Used to read the system palette; may be {@code null}, in which case the
     *                    Monet step is skipped (it needs a Context).
     * @param isNight     {@code true} for night (dark) mode.
     * @param lightScheme Light-mode fallback colors; may be {@code null} (dark mode).
     * @return {@code true} if a custom or generated scheme was applied,
     *         {@code false} if the built-in default scheme was applied instead.
     */
    public static boolean applyColorSchemeForTheme(Context context, boolean isNight,
                                                   Properties lightScheme) {
        File colorsFile = getColorSchemeFileForTheme(isNight);
        boolean customApplied = colorsFile != null && loadTerminalColorScheme(colorsFile);
        if (!customApplied) {
            // Returns false unless this theme selected Monet, so "Default" stays default.
            customApplied = applyMonetScheme(context, isNight);
        }
        if (!customApplied) {
            if (!isNight && lightScheme != null) {
                TerminalColors.COLOR_SCHEME.updateWith(lightScheme);
            } else {
                TerminalColors.COLOR_SCHEME.updateWith(new Properties());
            }
        }
        return customApplied;
    }

    /** Whether the wallpaper-derived scheme is the one selected for the given theme. */
    public static boolean isMonetSelected(boolean isNight) {
        return isMonetScheme(getSelectedSchemeName(isNight));
    }

    /**
     * Generate and apply the Monet scheme <b>selected for the given theme</b>.
     *
     * <p>Returns {@code false} immediately when the theme did not select Monet — this is
     * what keeps "Default" (and every Termux:Style scheme) on the built-in, non-Material scheme.
     *
     * @return {@code true} when the generated scheme was applied; {@code false} when the theme does
     *         not use Monet, or when the device cannot provide a palette (API &lt; 31 or a
     *         firmware without dynamic color), in which case the caller falls back to the built-in
     *         scheme.
     */
    public static boolean applyMonetScheme(Context context, boolean isNight) {
        if (!isMonetSelected(isNight)) {
            return false;
        }
        return applyMonetScheme(context, isNight,
                monetVariantOf(getSelectedSchemeName(isNight)));
    }

    /**
     * Generate and apply the Monet scheme for an explicit {@link SchemeVariant}.
     *
     * <p>Each variant is a separate entry in {@link MonetSchemeStore}, so picking
     * {@code Monet-content} really yields the <i>content</i> theme and
     * {@code Monet-expressive} the <i>expressive</i> one.
     *
     * @return {@code true} when the generated scheme was applied; {@code false} when the device
     *         cannot provide a palette (API &lt; 31 or a firmware without dynamic color), in which
     *         case the caller falls back to the built-in scheme.
     */
    public static boolean applyMonetScheme(Context context, boolean isNight,
                                                 @NonNull SchemeVariant variant) {
        if (context == null || !MonetSchemeStore.isSupported()) {
            return false;
        }
        Properties props = MonetSchemeStore.get(context, isNight, variant);
        if (props == null || props.isEmpty()) {
            return false;
        }
        try {
            TerminalColors.COLOR_SCHEME.updateWith(props);
            return true;
        } catch (Exception e) {
            Logger.logError(LOG_TAG, "Failed to apply the Monet scheme: " + e.getMessage());
            return false;
        }
    }

    /**
     * Cache identity of the Monet scheme currently selected for the given theme — {@code 0}
     * when the theme does not use Monet. Folded into {@code buildSchemeKey()}.
     */
    public static long monetToken(boolean isNight) {
        if (!isMonetSelected(isNight)) {
            return 0L;
        }
        return MonetSchemeStore.token(monetVariantOf(getSelectedSchemeName(isNight)));
    }

    /**
     * Build the Monet scheme of the given theme up front, so that
     * {@link #monetToken(boolean)} already reports a stable, non-zero value when
     * {@code buildSchemeKey()} reads it.
     *
     * <p>Why before the key is built: the token is {@code 0} until the variant exists in the
     * cache, so a key built before and after disagree — the caller then sees a "changed" key and
     * re-applies the scheme a second time for nothing. No-op when the theme did not select Monet
     * or the device does not support it.
     */
    public static void warmUpMonet(Context context, boolean isNight) {
        if (context == null || !isMonetSelected(isNight)) {
            return;
        }
        MonetSchemeStore.warmUp(context,
                monetVariantOf(getSelectedSchemeName(isNight)));
    }

    /**
     * Resolve the color-scheme file to use for the given UI night mode.
     * Per-theme files ({@code colors.light.properties} / {@code colors.dark.properties}) take
     * priority so a light/dark scheme can be assigned independently of the app theme.
     *
     * @return The per-theme file to load, or {@code null} if it does not exist (caller should use
     *         the theme-derived built-in light/dark scheme). The shared colors.properties is NOT
     *         used as a fallback: selection is per-theme, so choosing "Default" (which deletes the
     *         per-theme file) must reset to the built-in light/dark scheme, not to a stale shared file.
     */
    public static File getColorSchemeFileForTheme(boolean isNight) {
        File perTheme = isNight ? TermuxConstants.TERMUX_COLOR_DARK_PROPERTIES_FILE
                                : TermuxConstants.TERMUX_COLOR_LIGHT_PROPERTIES_FILE;
        return perTheme.isFile() ? perTheme : null;
    }

    /**
     * Sentinel display name (and Termux:Style asset marker) meaning "reset to the default terminal
     * scheme" — i.e. remove the per-theme colors file so the theme-derived built-in scheme is used.
     */
    public static final String SCHEME_DEFAULT = "Default";

    /** Internal sentinel row that opens the custom color-scheme editor. */
    static final String SCHEME_ADD = "\u0000add_color_scheme";

    /** Prefix marking a scheme entry stored in {@code ~/.termux/color-schemes/}. */
    public static final String CUSTOM_SCHEME_PREFIX = "custom:";

    /** UTF-8 header line storing the user-visible name of a custom scheme file. */
    private static final String CUSTOM_SCHEME_NAME_PREFIX = "# termux-color-scheme-name:";

    /** Default display name for newly created custom schemes. */
    private static final String DEFAULT_CUSTOM_SCHEME_NAME_PREFIX = "Custom ";

    /** Whether {@code schemeName} is an entry created in the custom color-scheme editor. */
    public static boolean isCustomScheme(@Nullable String schemeName) {
        return schemeName != null && schemeName.startsWith(CUSTOM_SCHEME_PREFIX);
    }

    /** Whether {@code schemeName} is the internal "Add color scheme" picker row. */
    static boolean isAddSchemeEntry(@Nullable String schemeName) {
        return SCHEME_ADD.equals(schemeName);
    }

    @NonNull
    private static List<String> listCustomSchemeEntries() {
        final List<String> entries = new ArrayList<>();
        final List<String> names = new ArrayList<>();
        for (File file : FileUtils.listFilesOrEmpty(TermuxConstants.TERMUX_COLOR_SCHEMES_DIR)) {
            if (file.isFile() && file.length() > 0 && file.getName().endsWith(".properties")) {
                names.add(file.getName());
            }
        }
        Collections.sort(names, String.CASE_INSENSITIVE_ORDER);
        for (String name : names) {
            entries.add(CUSTOM_SCHEME_PREFIX + name);
        }
        return entries;
    }

    @Nullable
    private static File existingCustomSchemeFile(@Nullable String entry) {
        final File file = customSchemeFile(entry);
        return file != null && file.isFile() ? file : null;
    }

    @Nullable
    static File customSchemeFile(@Nullable String entry) {
        if (!isCustomScheme(entry)) {
            return null;
        }
        final String name = entry.substring(CUSTOM_SCHEME_PREFIX.length());
        if (name.isEmpty() || !name.endsWith(".properties")
                || name.indexOf('/') >= 0 || name.indexOf('\\') >= 0) {
            return null;
        }
        return new File(TermuxConstants.TERMUX_COLOR_SCHEMES_DIR, name);
    }

    /**
     * Read the user-visible name stored at the top of a custom scheme file, or {@code null} when
     * the file has no name header (e.g. schemes created before the editor gained a name field).
     */
    @Nullable
    private static String readCustomSchemeName(@NonNull File file) {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                new FileInputStream(file), StandardCharsets.UTF_8))) {
            final String line = reader.readLine();
            if (line == null || !line.startsWith(CUSTOM_SCHEME_NAME_PREFIX)) {
                return null;
            }
            final String name = sanitizeSchemeName(
                line.substring(CUSTOM_SCHEME_NAME_PREFIX.length()));
            return name.isEmpty() ? null : name;
        } catch (IOException e) {
            Logger.logError(LOG_TAG, "Failed to read custom color scheme name \""
                + file + "\": " + e.getMessage());
            return null;
        }
    }

    /** The stored name of a custom scheme entry, or {@code null} if it has none. */
    @Nullable
    static String getCustomSchemeName(@Nullable String entry) {
        final File file = existingCustomSchemeFile(entry);
        if (file == null) {
            return null;
        }
        return readCustomSchemeName(file);
    }

    /**
     * The next default custom scheme name, e.g. {@code Custom 3} when the highest existing
     * {@code Custom #} entry is {@code Custom 2}. Existing schemes with other names are ignored.
     */
    @NonNull
    static String nextCustomSchemeName() {
        long highest = 0;
        for (String entry : listCustomSchemeEntries()) {
            final String name = schemeDisplayName(null, entry).trim();
            if (!name.regionMatches(true, 0, DEFAULT_CUSTOM_SCHEME_NAME_PREFIX, 0,
                    DEFAULT_CUSTOM_SCHEME_NAME_PREFIX.length())) {
                continue;
            }
            final String suffix =
                name.substring(DEFAULT_CUSTOM_SCHEME_NAME_PREFIX.length()).trim();
            if (suffix.isEmpty()) {
                continue;
            }
            boolean digits = true;
            for (int i = 0; i < suffix.length(); i++) {
                final char c = suffix.charAt(i);
                if (c < '0' || c > '9') {
                    digits = false;
                    break;
                }
            }
            if (!digits) {
                continue;
            }
            try {
                highest = Math.max(highest, Long.parseLong(suffix));
            } catch (NumberFormatException ignored) {
                // Ignore an absurdly large number and keep scanning the other entries.
            }
        }
        return DEFAULT_CUSTOM_SCHEME_NAME_PREFIX + (highest + 1);
    }

    /** Collapse line breaks and other control characters so a name fits on the header line. */
    @NonNull
    static String sanitizeSchemeName(@Nullable String name) {
        if (name == null) {
            return "";
        }
        final StringBuilder sb = new StringBuilder(name.length());
        for (int i = 0; i < name.length(); i++) {
            final char c = name.charAt(i);
            sb.append(Character.isISOControl(c) ? ' ' : c);
        }
        return sb.toString().trim();
    }

    /**
     * Sentinel value for {@code color-scheme-light} / {@code color-scheme-dark} selecting the
     * wallpaper-derived "Monet" scheme in the <b>system</b> flavour — the palette is read
     * straight from {@code android.R.color.system_*}, so the terminal matches the device theme.
     *
     * <p>Unlike the Termux:Style entries this is <b>not</b> an asset file name: the scheme is
     * generated at runtime and never touches {@code colors.light/dark.properties} (those remain
     * owned by Termux:Style, and writing a generated scheme there would break the "Default"
     * semantics).
     */
    public static final String SCHEME_MONET = "Monet";

    /**
     * Prefix for the per-variant Monet entries: {@code Monet-<variant>}, e.g.
     * {@code Monet-rainbow}. Each variant is a separate item in the scheme picker, so the
     * "type of color scheme" is chosen where the scheme itself is chosen.
     */
    public static final String MONET_PREFIX = SCHEME_MONET + "-";

    /** Human-readable label shared by every Monet entry. */
    public static final String MONET_DISPLAY_NAME = "Monet";

    /** Whether {@code schemeName} is any of the Monet entries (bare or {@code -variant}). */
    public static boolean isMonetScheme(String schemeName) {
        if (schemeName == null) {
            return false;
        }
        return SCHEME_MONET.equals(schemeName) || schemeName.startsWith(MONET_PREFIX);
    }

    /** Build the {@code color-scheme-*} value for a Monet variant. */
    @NonNull
    public static String monetSchemeName(@NonNull SchemeVariant variant) {
        return variant == SchemeVariant.SYSTEM
                ? SCHEME_MONET
                : MONET_PREFIX + variant.key;
    }

    /**
     * The variant a Monet entry stands for.
     *
     * <p>The mapping is <b>purely a function of the entry name</b> — never of
     * {@code monet-variant}. That is what keeps the picker honest: a bare {@code Monet}
     * is the <i>System</i> row and must stay System, and {@code Monet-rainbow} is the
     * <i>Rainbow</i> row. Resolving the bare name through the property made the first row silently
     * mutate into a copy of whatever variant was picked last (both its label and its colors).
     *
     * <p>Unknown variant names (hand-edited, or a newer build's value) degrade to
     * {@link SchemeVariant#DEFAULT} rather than throwing.
     */
    @NonNull
    public static SchemeVariant monetVariantOf(String schemeName) {
        if (schemeName == null) {
            return SchemeVariant.DEFAULT;
        }
        if (schemeName.startsWith(MONET_PREFIX)) {
            return SchemeVariant.parse(schemeName.substring(MONET_PREFIX.length()));
        }
        if (SCHEME_MONET.equals(schemeName)) {
            return SchemeVariant.SYSTEM;
        }
        return SchemeVariant.DEFAULT;
    }

    /**
     * Human-readable label for a Monet entry: {@code "Monet Rainbow"}.
     *
     * <p>The variant part reuses Termux:Style's own title-casing so all entries in the picker are
     * formatted the same way.
     */
    @NonNull
    public static String monetDisplayName(@NonNull SchemeVariant variant) {
        return MONET_DISPLAY_NAME + " " + titleCaseWords(variant.key.replace('-', ' '));
    }

    /** Termux:Style stores its color schemes as {@code *.properties} files under this asset folder. */
    private static final String STYLING_COLORS_ASSET_DIR = "colors";

    /**
     * List the color schemes available for selection: {@link #SCHEME_DEFAULT}, custom schemes
     * created in the editor, the generated Monet variants and the schemes shipped by the
     * installed Termux:Style app, read directly from its assets (no duplication, always current).
     * The returned array contains entry identifiers sorted by group, with {@link #SCHEME_DEFAULT}
     * first.
     *
     * @return The scheme entries, or {@code null} if no styling plugin is installed and there are
     *         no custom or Monet schemes.
     */
    public static String[] listStylingColorSchemes(Context context) {
        return listColorSchemes(context, false);
    }

    @Nullable
    private static String[] listColorSchemes(Context context, boolean includeAddRow) {
        final Context stylingContext = getStylingContext(context);
        final List<String> styling = new ArrayList<>();
        if (stylingContext != null) {
            try {
                final String[] files = stylingContext.getAssets().list(STYLING_COLORS_ASSET_DIR);
                if (files != null) {
                    for (String f : files) {
                        if (f.endsWith(".properties")) {
                            styling.add(f);
                        }
                    }
                }
            } catch (IOException e) {
                Logger.logError(LOG_TAG, "Failed to list Termux:Style color assets: " + e.getMessage());
            }
        }
        Collections.sort(styling, String.CASE_INSENSITIVE_ORDER);

        final List<String> custom = listCustomSchemeEntries();

        // Monet does NOT depend on Termux:Style — it is generated from the system palette,
        // so it is offered even when the plugin is missing (and it is the only entry then).
        // One entry per variant: choosing the variant IS choosing the scheme.
        final boolean monet = MonetSchemeStore.isSupported();
        if (styling.isEmpty() && custom.isEmpty() && !monet && !includeAddRow) {
            return null;
        }

        final List<String> schemes = new ArrayList<>();
        schemes.add(SCHEME_DEFAULT);
        if (includeAddRow) {
            schemes.add(SCHEME_ADD);
        }
        schemes.addAll(custom);
        if (monet) {
            for (SchemeVariant variant : SchemeVariant.values()) {
                schemes.add(monetSchemeName(variant));
            }
        }
        schemes.addAll(styling);
        return schemes.toArray(new String[0]);
    }

    /**
     * Show the color-scheme picker dialog (the single shared style-picker used from both Settings
     * and the terminal's long-press menu). Lists every scheme shipped by the installed Termux:Style
     * app, and on selection persists the choice for the given theme, writes the per-theme colors
     * file and invokes {@code onApplied} so the caller can trigger a live restyle.
     *
     * @param context   A UI context to show the dialog with.
     * @param isNight   Whether the selection targets the dark or light terminal scheme.
     * @param title     Dialog title.
     * @param notInstalledMessage Message shown if Termux:Style is not installed.
     * @param onApplied Run after a scheme is applied (e.g. to reload styling live); may be {@code null}.
     */
    public static void showColorSchemeDialog(Context context, boolean isNight, CharSequence title,
                                             CharSequence notInstalledMessage, Runnable onApplied) {
        final String[] initialSchemes = listColorSchemes(context, true);
        final Context dialogContext = createDialogContext(context);
        if (initialSchemes == null) {
            showNotInstalledDialog(dialogContext, notInstalledMessage);
            return;
        }

        final String[][] schemesRef = { initialSchemes };
        // Each row is painted in the colors of the scheme it stands for — background, label and the
        // 16-color swatch — so the list previews the schemes instead of merely naming them. This is
        // also why the framework's single-choice rows are replaced by a custom adapter: a
        // framework row cannot carry a per-row background.
        final ColorSchemePreviewAdapter[] adapterRef = {
            createPreviewAdapter(dialogContext, isNight, initialSchemes)
        };
        final Runnable[] refreshPicker = new Runnable[1];

        final DialogInterface.OnClickListener itemClickListener = (dialog, which) -> {
            final String selected = schemesRef[0][which];
            if (SCHEME_ADD.equals(selected)) {
                // Keep the picker open underneath the editor so closing the editor returns to it.
                ColorSchemeEditorDialog.show(context, isNight, onApplied,
                    () -> runIfNotNull(refreshPicker[0]));
                return;
            }
            adapterRef[0].setCheckedPosition(which);
            final boolean applied = applyStylingScheme(context, isNight, selected);
            if (applied) {
                persistSelection(isNight, selected);
                if (onApplied != null) {
                    onApplied.run();
                }
            }
            dialog.dismiss();
        };

        final AlertDialog d = showListDialog(dialogContext, title, adapterRef[0],
            itemClickListener);

        // The rows are opaque and painted with the scheme's own background, so the framework's
        // divider would draw a line in a color that belongs to no scheme across the preview strip.
        final ListView list = d.getListView();
        if (list != null) {
            list.setDivider(null);
            list.setDividerHeight(0);
            // Strip Material's list-item insets so each scheme's colored background runs edge to
            // edge of the dialog instead of leaving an unpainted strip to the right (and left) of
            // every row on first launch.
            list.setPadding(0, list.getPaddingTop(), 0, list.getPaddingBottom());
            // ...and the list must not be allowed to measure itself taller than the dialog, or its
            // last entry ends up drawn past the bottom edge with nothing left to scroll.
            PickerDialogList.boundHeightToWindow(list);
            // AlertController's setAdapter click wrapper dismisses the dialog after every item
            // click unless it is a single-choice list. Replace it with our own listener so
            // "Add color scheme" can open the editor while keeping the picker underneath.
            list.setOnItemClickListener((parent, view, position, id) ->
                itemClickListener.onClick(d, position));
            refreshPicker[0] = () -> {
                if (!d.isShowing()) {
                    return;
                }
                final String[] updatedSchemes = listColorSchemes(context, true);
                if (updatedSchemes == null) {
                    return;
                }
                schemesRef[0] = updatedSchemes;
                adapterRef[0] = createPreviewAdapter(dialogContext, isNight, updatedSchemes);
                final int firstVisible = list.getFirstVisiblePosition();
                final View firstChild = list.getChildAt(0);
                final int firstTop = firstChild != null ? firstChild.getTop() : 0;
                list.setAdapter(adapterRef[0]);
                list.setSelectionFromTop(firstVisible, firstTop);
            };
            // Long-press on a user-created scheme opens the same editor to change its colors or
            // delete it. Built-in / Monet / Termux:Style entries are read-only here.
            list.setOnItemLongClickListener((parent, view, position, id) -> {
                if (position < 0 || position >= schemesRef[0].length) {
                    return false;
                }
                final String selected = schemesRef[0][position];
                if (!isCustomScheme(selected)) {
                    return false;
                }
                // Keep the picker open underneath the editor so closing the editor returns to it.
                ColorSchemeEditorDialog.showForEdit(context, isNight, selected, onApplied,
                    refreshPicker[0]);
                return true;
            });
        }
    }

    @NonNull
    private static ColorSchemePreviewAdapter createPreviewAdapter(@NonNull Context dialogContext,
                                                                  boolean isNight,
                                                                  @NonNull String[] schemes) {
        // Pre-select whatever is currently stored for the theme, so the dialog opens on "Default"
        // (or the previously chosen Monet variant) rather than an arbitrary row.
        final String current = getSelectedSchemeName(isNight);
        int checkedItem = -1;
        for (int i = 0; i < schemes.length; i++) {
            if (schemes[i].equals(current)) {
                checkedItem = i;
                break;
            }
        }
        return new ColorSchemePreviewAdapter(dialogContext, isNight, schemes, checkedItem);
    }

    private static void runIfNotNull(@Nullable Runnable runnable) {
        if (runnable != null) {
            runnable.run();
        }
    }

    /**
     * Persist the selected scheme file name for the given theme into the app
     * {@link android.content.SharedPreferences}.
     *
     * <p>The scheme name alone is the source of truth: a Monet entry carries its variant
     * in the name ({@code Monet} = System, {@code Monet-rainbow} = Rainbow), so
     * {@code monet-variant} is deliberately NOT touched here. Writing it used to make the
     * bare {@code Monet} row resolve to the last picked variant, turning "System" into a
     * duplicate of it.
     */
    public static void persistSelection(boolean isNight, String schemeFile) {
        TermuxAppSharedPreferences prefs = preferences(null);
        if (prefs == null) {
            Logger.logError(LOG_TAG, "Failed to persist the color scheme: preferences are not available.");
            return;
        }
        prefs.setGenericString(isNight ? KEY_COLOR_SCHEME_DARK : KEY_COLOR_SCHEME_LIGHT, schemeFile);
    }

    /**
     * Turn a scheme entry into a human-readable label, matching Termux:Style's own display
     * formatting: strip the extension, replace '-' with spaces and title-case words.
     */
    public static String schemeDisplayName(String fileName) {
        return schemeDisplayName(null, fileName);
    }

    /** Context-aware variant used for localized synthetic entries such as "Add color scheme". */
    public static String schemeDisplayName(@Nullable Context context, String fileName) {
        if (SCHEME_DEFAULT.equals(fileName)) {
            return SCHEME_DEFAULT;
        }
        if (SCHEME_ADD.equals(fileName)) {
            return context != null
                ? context.getString(R.string.color_scheme_add)
                : "Add color scheme";
        }
        if (isMonetScheme(fileName)) {
            return monetDisplayName(monetVariantOf(fileName));
        }
        if (isCustomScheme(fileName)) {
            final String storedName = getCustomSchemeName(fileName);
            if (storedName != null) {
                return storedName;
            }
            return styleAssetDisplayName(fileName.substring(CUSTOM_SCHEME_PREFIX.length()));
        }
        return styleAssetDisplayName(fileName);
    }

    static String styleAssetDisplayName(String fileName) {
        String name = fileName.replace('-', ' ');
        int dot = name.lastIndexOf('.');
        if (dot != -1) {
            name = name.substring(0, dot);
        }
        return titleCaseWords(name);
    }

    /**
     * Termux:Style's display formatting: strip the extension, replace '-' with spaces and
     * title-case every word.
     */
    @NonNull
    private static String titleCaseWords(@NonNull String name) {
        StringBuilder sb = new StringBuilder(name.length());
        boolean lastWhitespace = true;
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (Character.isLetter(c)) {
                sb.append(lastWhitespace ? Character.toUpperCase(c) : c);
                lastWhitespace = false;
            } else {
                sb.append(c);
                lastWhitespace = Character.isWhitespace(c);
            }
        }
        return sb.toString();
    }

    /**
     * Apply a Termux:Style color scheme to the per-theme file ({@code colors.light/dark.properties}),
     * reading the scheme content straight from the Termux:Style assets.
     * - {@link #SCHEME_DEFAULT}: delete the per-theme file so the theme-derived built-in scheme is used.
     * - otherwise: copy the named asset's contents into the per-theme file.
     *
     * @return {@code true} if the per-theme file was updated.
     */
    public static boolean applyStylingScheme(Context context, boolean isNight, String fileName) {
        File perThemeFile = isNight ? TermuxConstants.TERMUX_COLOR_DARK_PROPERTIES_FILE
                                    : TermuxConstants.TERMUX_COLOR_LIGHT_PROPERTIES_FILE;

        if (SCHEME_DEFAULT.equals(fileName)) {
            if (perThemeFile.isFile()) {
                perThemeFile.delete();
            }
            return true;
        }

        if (isMonetScheme(fileName)) {
            // Generated at runtime from the system palette — nothing to copy. We only drop a stale
            // per-theme file so the generator, not a leftover Termux:Style scheme, owns the theme.
            if (perThemeFile.isFile()) {
                perThemeFile.delete();
            }
            MonetSchemeStore.invalidate();
            return true;
        }

        if (isCustomScheme(fileName)) {
            final File customFile = existingCustomSchemeFile(fileName);
            if (customFile == null) {
                return false;
            }
            return copySchemeToFile(() -> new FileInputStream(customFile), perThemeFile,
                "custom color scheme", fileName);
        }

        Context stylingContext = getStylingContext(context);
        if (stylingContext == null) {
            return false;
        }

        return copySchemeToFile(
            () -> stylingContext.getAssets().open(STYLING_COLORS_ASSET_DIR + "/" + fileName),
            perThemeFile, "Termux:Style scheme", fileName);
    }

    @FunctionalInterface
    private interface SchemeInputStreamOpener {
        InputStream open() throws IOException;
    }

    private static boolean copySchemeToFile(@NonNull SchemeInputStreamOpener opener,
                                            @NonNull File target, @NonNull String schemeKind,
                                            @NonNull String fileName) {
        try (InputStream in = opener.open();
             FileOutputStream out = new FileOutputStream(target)) {
            FileUtils.copyStream(in, out);
            return true;
        } catch (IOException e) {
            Logger.logError(LOG_TAG,
                "Failed to apply " + schemeKind + " \"" + fileName + "\": " + e.getMessage());
            return false;
        }
    }

    /**
     * Open a content URI for reading, returning null when there is no resolver or the provider
     * returned no stream. Callers own the returned stream and close it with try-with-resources.
     */
    @Nullable
    static InputStream openUriInputStream(@Nullable Context context, @Nullable Uri uri) throws IOException {
        if (context == null || uri == null) {
            return null;
        }
        final ContentResolver resolver = context.getContentResolver();
        return resolver == null ? null : resolver.openInputStream(uri);
    }

    static Context createDialogContext(Context context) {
        // On Android < 8 the values-night resources are not applied to the activity theme, so the
        // DayNight overlay below would always resolve its light variant even when the app is in
        // dark mode. Content inflated with that context (font/color-scheme rows, editor labels,
        // controls) would then get black text on the dark legacy dialog. Apply the same
        // app-selected light/dark legacy dialog theme that TermuxActivity puts on its theme.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            int legacyDialog = NightMode.getAppNightMode() == NightMode.TRUE
                ? R.style.BaseActivity_LegacyDialog_Dark
                : R.style.BaseActivity_LegacyDialog_Light;
            return new ContextThemeWrapper(context, legacyDialog);
        }
        return new ContextThemeWrapper(context, com.termux.shared.R.style.ThemeOverlay_BaseDialog_DayNight);
    }

    static void showNotInstalledDialog(Context dialogContext, CharSequence notInstalledMessage) {
        AlertDialog d = new MaterialAlertDialogBuilder(dialogContext)
            .setMessage(notInstalledMessage)
            .setPositiveButton(android.R.string.ok, null)
            .create();
        d.show();
    }

    static AlertDialog showListDialog(Context dialogContext, CharSequence title,
                                      ListAdapter adapter, DialogInterface.OnClickListener listener) {
        AlertDialog d = new MaterialAlertDialogBuilder(dialogContext)
            .setTitle(title)
            .setAdapter(adapter, listener)
            .create();
        d.show();
        return d;
    }

    /** Package context of the installed Termux:Style app, or {@code null} if not installed. */
    static Context getStylingContext(Context context) {
        if (context == null) {
            return null;
        }
        return PackageUtils.getContextForPackage(context, TermuxConstants.TERMUX_STYLING_PACKAGE_NAME);
    }

    /**
     * Save a new custom color scheme created in the editor under
     * {@code ~/.termux/color-schemes/custom-N.properties}.
     *
     * @param propertiesText the scheme's colors.properties representation.
     * @return The new picker entry, or {@code null} if the file could not be written.
     */
    @Nullable
    public static String saveNewCustomScheme(@NonNull String propertiesText) {
        return saveNewCustomScheme(null, propertiesText);
    }

    /**
     * Save a new custom color scheme with the given user-visible name. The name is stored as a
     * comment header, so the file stays a valid {@code colors.properties} file.
     *
     * @param schemeName the name shown in the scheme picker; may be {@code null}.
     * @param propertiesText the scheme's colors.properties representation.
     * @return The new picker entry, or {@code null} if the file could not be written.
     */
    @Nullable
    public static String saveNewCustomScheme(@Nullable String schemeName,
                                             @NonNull String propertiesText) {
        final File dir = TermuxConstants.TERMUX_COLOR_SCHEMES_DIR;
        if (!dir.isDirectory() && !dir.mkdirs()) {
            Logger.logError(LOG_TAG, "Failed to create the custom color schemes directory \"" + dir + "\"");
            return null;
        }
        int index = 1;
        File target;
        while ((target = new File(dir, "custom-" + index + ".properties")).exists()) {
            index++;
        }
        if (!writeCustomSchemeFile(target, schemeName, propertiesText)) {
            return null;
        }
        return CUSTOM_SCHEME_PREFIX + target.getName();
    }

    /** Overwrite an existing user-created scheme in place, keeping its picker entry and name. */
    public static boolean overwriteCustomScheme(@Nullable String entry,
                                                @NonNull String propertiesText) {
        final File target = existingCustomSchemeFile(entry);
        return target != null
            && writeCustomSchemeFile(target, readCustomSchemeName(target), propertiesText);
    }

    /** Overwrite an existing user-created scheme in place, updating its displayed name too. */
    public static boolean overwriteCustomScheme(@Nullable String entry,
                                                @Nullable String schemeName,
                                                @NonNull String propertiesText) {
        final File target = existingCustomSchemeFile(entry);
        if (target == null) {
            return false;
        }
        return writeCustomSchemeFile(target, schemeName, propertiesText);
    }

    /** Delete a user-created scheme file. */
    public static boolean deleteCustomScheme(@Nullable String entry) {
        final File target = existingCustomSchemeFile(entry);
        if (target == null || !target.delete()) {
            return false;
        }
        ColorSchemePreview.clearCache();
        return true;
    }

    private static boolean writeCustomSchemeFile(@NonNull File target,
                                                 @Nullable String schemeName,
                                                 @NonNull String propertiesText) {
        final File dir = target.getParentFile();
        if (dir == null || (!dir.isDirectory() && !dir.mkdirs())) {
            Logger.logError(LOG_TAG, "Failed to create the custom color schemes directory \""
                + dir + "\"");
            return false;
        }
        final String sanitizedName = sanitizeSchemeName(schemeName);
        final String fileText = sanitizedName.isEmpty() ? propertiesText
            : CUSTOM_SCHEME_NAME_PREFIX + ' ' + sanitizedName + '\n' + propertiesText;
        File temp = null;
        try {
            temp = FileUtils.createTempFileFromStream(dir, ".color-scheme-",
                new ByteArrayInputStream(fileText.getBytes(StandardCharsets.UTF_8)));
            if (!temp.renameTo(target)) {
                Logger.logError(LOG_TAG, "Failed to store the custom color scheme \"" + target + "\"");
                return false;
            }
            temp = null;
            ColorSchemePreview.clearCache();
            return true;
        } catch (IOException e) {
            Logger.logError(LOG_TAG, "Failed to save the custom color scheme: " + e.getMessage());
            return false;
        } finally {
            deleteTempFileQuietly(temp);
        }
    }

    static void deleteTempFileQuietly(@Nullable File temp) {
        if (temp != null) {
            temp.delete();
        }
    }

    /**
     * Read a Termux:Style color scheme's raw properties from the plugin's assets, or a custom
     * scheme's properties from {@code ~/.termux/color-schemes/}.
     *
     * <p>Shared by the apply path and the picker's preview, so the colors a scheme is previewed
     * with and the colors it is applied with can only ever come from the same bytes.
     *
     * @param fileName the entry returned by {@link #listStylingColorSchemes}.
     * @return The scheme's properties, or {@code null} when the scheme cannot be read.
     */
    @Nullable
    static Properties loadStylingSchemeProperties(@Nullable Context context, @NonNull String fileName) {
        if (isCustomScheme(fileName)) {
            final File customFile = existingCustomSchemeFile(fileName);
            if (customFile == null) {
                return null;
            }
            try (InputStream in = new FileInputStream(customFile)) {
                final Properties props = new Properties();
                props.load(in);
                return props;
            } catch (IOException | IllegalArgumentException e) {
                Logger.logError(LOG_TAG, "Failed to read custom color scheme \"" + fileName + "\": " + e.getMessage());
                return null;
            }
        }
        final Context stylingContext = getStylingContext(context);
        if (stylingContext == null) {
            return null;
        }
        try (InputStream in = stylingContext.getAssets().open(STYLING_COLORS_ASSET_DIR + "/" + fileName)) {
            final Properties props = new Properties();
            props.load(in);
            return props;
        } catch (IOException e) {
            Logger.logError(LOG_TAG, "Failed to read Termux:Style scheme \"" + fileName + "\": " + e.getMessage());
            return null;
        }
    }

    /**
     * The built-in light terminal color scheme: the colors the terminal paints in light mode when
     * the {@link #SCHEME_DEFAULT} entry is selected and no per-theme colors file exists.
     *
     * <p>Lives here rather than in the app because the picker — which lives in this module — has to
     * preview the "Default" row with the very colors the terminal will later use.
     *
     * @return The light scheme, or an empty {@link Properties} when {@code context} cannot resolve
     *         the resources (the built-in defaults then apply, as in night mode).
     */
    @NonNull
    public static Properties getBuiltinLightSchemeProperties(@Nullable Context context) {
        final Properties props = new Properties();
        if (context == null) {
            return props;
        }
        final Resources resources = context.getResources();
        if (resources == null) {
            return props;
        }

        final String[] keys = resources.getStringArray(com.termux.shared.R.array.light_terminal_color_scheme_keys);
        final String[] values = resources.getStringArray(com.termux.shared.R.array.light_terminal_color_scheme_values);
        final int length = Math.min(keys.length, values.length);
        for (int i = 0; i < length; i++) {
            props.setProperty(keys[i], values[i]);
        }
        // The cursor color is auto-picked from the background brightness by TerminalColorScheme.
        return props;
    }

    /**
     * Resolve the scheme asset file name currently selected for the given theme, stored in the app
     * {@link android.content.SharedPreferences} under {@code color-scheme-light} /
     * {@code color-scheme-dark}.
     *
     * @return The selected scheme file name, or {@link #SCHEME_DEFAULT} if none.
     */
    @NonNull
    public static String getSelectedSchemeName(@Nullable Context context, boolean isNight) {
        TermuxAppSharedPreferences prefs = preferences(context);
        if (prefs == null) {
            return SCHEME_DEFAULT;
        }

        String value = prefs.getStringByKey(isNight ? KEY_COLOR_SCHEME_DARK : KEY_COLOR_SCHEME_LIGHT);
        if (value == null) {
            return SCHEME_DEFAULT;
        }
        value = value.trim();
        if (value.isEmpty()) {
            return SCHEME_DEFAULT;
        }

        // Very old builds stored the wallpaper-derived scheme as "Material-You-Light" /
        // "Material-You-Dark"; that is today's Monet entry.
        if (value.startsWith(LEGACY_MATERIAL_YOU_PREFIX)) {
            return SCHEME_MONET;
        }

        return value;
    }

    /**
     * {@link #getSelectedSchemeName(Context, boolean)} using the cached preferences.
     *
     * @return The selected scheme file name, or {@link #SCHEME_DEFAULT} if none or if the
     *         preferences are not available yet.
     */
    @NonNull
    public static String getSelectedSchemeName(boolean isNight) {
        return getSelectedSchemeName(null, isNight);
    }

}
