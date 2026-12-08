package com.termux.app.fragments.settings.termux;

import android.content.Context;

import com.termux.app.terminal.ui.TermuxColorSchemeManager;
import com.termux.shared.termux.extrakeys.ColorSchemeUtils;
import com.termux.shared.termux.settings.preferences.TermuxAppSharedPreferences;
import com.termux.shared.theme.ThemeUtils;

import java.util.Properties;

/**
 * Color palette used by the extra-keys editor preview.
 *
 * <p>The palette is derived from the active terminal color scheme and is cached by the fragment
 * for its lifetime: it depends only on preferences and night mode, both of which recreate the
 * fragment. Keeping the derivation here lets the editor fragment own only the preview view.</p>
 */
final class ExtraKeysPreviewColors {

    /** Edge indicator color for the editor and runtime indicators. */
    final int edgeGray;
    /** Panel background behind the buttons. */
    final int schemeBg;
    final int buttonText;
    final int buttonBg;
    final int buttonActiveBg;

    private ExtraKeysPreviewColors(int edgeGray, int schemeBg, int buttonText, int buttonBg,
                                   int buttonActiveBg) {
        this.edgeGray = edgeGray;
        this.schemeBg = schemeBg;
        this.buttonText = buttonText;
        this.buttonBg = buttonBg;
        this.buttonActiveBg = buttonActiveBg;
    }

    /**
     * Resolves the palette for the current theme and preferences.
     *
     * @param context Activity context used for theme and color-scheme lookups.
     * @param prefs   Preferences the color scheme is derived from.
     */
    static ExtraKeysPreviewColors resolve(Context context, TermuxAppSharedPreferences prefs) {
        final boolean isNight = ThemeUtils.isNightModeEnabled(context);
        // The light scheme's values live in termux-shared, next to the picker that previews
        // them; see ColorSchemeUtils.getBuiltinLightSchemeProperties.
        final Properties lightScheme = isNight ? null
                : ColorSchemeUtils.getBuiltinLightSchemeProperties(context);
        ColorSchemeUtils.ensureColorSchemeForTheme(context, isNight, lightScheme);

        final TermuxColorSchemeManager cm = TermuxColorSchemeManager.shared();
        cm.recompute(prefs);
        final int edgeGray = cm.isSchemeLight() ? 0xFF555555 : 0xFFAAAAAA;
        final int schemeBg = cm.getSchemeBackground();
        final int buttonText = cm.getButtonText();
        final int buttonBg = TermuxColorSchemeManager.compositeColors(schemeBg, cm.getButtonBg());
        final int buttonActiveBg =
            TermuxColorSchemeManager.compositeColors(schemeBg, cm.getButtonActiveBg());
        return new ExtraKeysPreviewColors(edgeGray, schemeBg, buttonText, buttonBg,
            buttonActiveBg);
    }
}
