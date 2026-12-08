package com.termux.shared.termux.extrakeys;

import android.view.KeyEvent;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Supplier;

public class ExtraKeysConstants {

    /** Defines the repetitive keys that can be passed to {@link ExtraKeysView#setRepetitiveKeys(List)}. */
    public static List<String> primaryRepetitiveKeys = Arrays.asList(
        "UP", "DOWN", "LEFT", "RIGHT",
        "BKSP", "DEL",
        "PGUP", "PGDN");

    /** Defines the {@link KeyEvent} for common keys. */
    public static Map<String, Integer> primaryKeyCodesForStrings = createMap(() -> new HashMap<String, Integer>(), map -> {
        map.put("SPACE", KeyEvent.KEYCODE_SPACE);
        map.put("ESC", KeyEvent.KEYCODE_ESCAPE);
        map.put("TAB", KeyEvent.KEYCODE_TAB);
        map.put("HOME", KeyEvent.KEYCODE_MOVE_HOME);
        map.put("END", KeyEvent.KEYCODE_MOVE_END);
        map.put("PGUP", KeyEvent.KEYCODE_PAGE_UP);
        map.put("PGDN", KeyEvent.KEYCODE_PAGE_DOWN);
        map.put("INS", KeyEvent.KEYCODE_INSERT);
        map.put("DEL", KeyEvent.KEYCODE_FORWARD_DEL);
        map.put("BKSP", KeyEvent.KEYCODE_DEL);
        map.put("UP", KeyEvent.KEYCODE_DPAD_UP);
        map.put("LEFT", KeyEvent.KEYCODE_DPAD_LEFT);
        map.put("RIGHT", KeyEvent.KEYCODE_DPAD_RIGHT);
        map.put("DOWN", KeyEvent.KEYCODE_DPAD_DOWN);
        map.put("ENTER", KeyEvent.KEYCODE_ENTER);
        map.put("F1", KeyEvent.KEYCODE_F1);
        map.put("F2", KeyEvent.KEYCODE_F2);
        map.put("F3", KeyEvent.KEYCODE_F3);
        map.put("F4", KeyEvent.KEYCODE_F4);
        map.put("F5", KeyEvent.KEYCODE_F5);
        map.put("F6", KeyEvent.KEYCODE_F6);
        map.put("F7", KeyEvent.KEYCODE_F7);
        map.put("F8", KeyEvent.KEYCODE_F8);
        map.put("F9", KeyEvent.KEYCODE_F9);
        map.put("F10", KeyEvent.KEYCODE_F10);
        map.put("F11", KeyEvent.KEYCODE_F11);
        map.put("F12", KeyEvent.KEYCODE_F12);
    });

    /**
     * HashMap that implements Python dict.get(key, default) function.
     * Default java.util .get(key) is then the same as .get(key, null);
     */
    static class CleverMap<K,V> extends HashMap<K,V> {
        // C10: single lookup instead of containsKey() + get(); these maps never store null values,
        // so a null return unambiguously means "absent" and the default applies.
        V get(K key, V defaultValue) {
            V value = get(key);
            return value != null ? value : defaultValue;
        }
        CleverMap() {}
    }

    public static class ExtraKeyDisplayMap extends CleverMap<String, String> {
        public ExtraKeyDisplayMap() {}
    }

    private static <T> T createMap(Supplier<T> factory, Consumer<T> initializer) {
        T map = factory.get();
        initializer.accept(map);
        return map;
    }

    /*
     * Multiple maps are available to quickly change
     * the style of the keys.
     */

    public static class EXTRA_KEY_DISPLAY_MAPS {
        /**
         * Keys are displayed in a natural looking way, like "→" for "RIGHT"
         */
        public static final ExtraKeyDisplayMap CLASSIC_ARROWS_DISPLAY = createMap(() -> new ExtraKeyDisplayMap(), map -> {
            // classic arrow keys (for ◀ ▶ ▲ ▼ @see arrowVariationDisplay)
            map.put("LEFT", "←"); // U+2190 ← LEFTWARDS ARROW
            map.put("RIGHT", "→"); // U+2192 → RIGHTWARDS ARROW
            map.put("UP", "↑"); // U+2191 ↑ UPWARDS ARROW
            map.put("DOWN", "↓"); // U+2193 ↓ DOWNWARDS ARROW
        });

        public static final ExtraKeyDisplayMap WELL_KNOWN_CHARACTERS_DISPLAY = createMap(() -> new ExtraKeyDisplayMap(), map -> {
            // well known characters // https://en.wikipedia.org/wiki/{Enter_key, Tab_key, Delete_key}
            map.put("ENTER", "↲"); // U+21B2 ↲ DOWNWARDS ARROW WITH TIP LEFTWARDS
            map.put("TAB", "↹"); // U+21B9 ↹ LEFTWARDS ARROW TO BAR OVER RIGHTWARDS ARROW TO BAR
            map.put("BKSP", "⌫"); // U+232B ⌫ ERASE TO THE LEFT sometimes seen and easy to understand
            map.put("DEL", "⌦"); // U+2326 ⌦ ERASE TO THE RIGHT not well known but easy to understand
            map.put("DRAWER", "☰"); // U+2630 ☰ TRIGRAM FOR HEAVEN not well known but easy to understand
            map.put("KEYBOARD", "⌨"); // U+2328 ⌨ KEYBOARD not well known but easy to understand
            map.put("PASTE", "⎘"); // U+2398
            map.put("SEND_INPUT", "➤"); // U+27A4 BLACK RIGHTWARDS ARROWHEAD, send without Enter
            map.put("TOGGLE_INPUT_PANEL", "✎"); // U+270E LOWER RIGHT PENCIL, the text input panel
            map.put("SCROLL", "⇳"); // U+21F3
            // Autofill labels speak the panel's own language: every other action key here is a
            // single symbol from the ISO 9995 / Unicode keyboard set (↲ ↹ ⌫ ⌦ ☰ ⌨ ⎘ ⇳ ⎈ ⎇ ⎋). A
            // plain "@" or "***" instead reads as a character key, which these buttons are not —
            // pressing one summons the autofill popup, it does not type anything. Both labels are
            // therefore one codepoint each, which also keeps them on the base-font-size path in
            // ExtraKeysView (isSingleChar); a multi-character label takes the shrink/ellipsize
            // path and caps out at ~3-4 narrow characters.
            //
            // The obvious glyphs, U+1F464 👤 and U+1F511 🔑, are emoji-only: present in
            // NotoColorEmoji.ttf and in NO text font on the device (verified against the system
            // fonts' cmap tables), and U+FE0E (VS15) cannot rescue them because no text
            // presentation exists. So:
            //
            //   U+26BF ⚿ SQUARED KEY — the only monochrome key glyph on the device, covered by
            //            NotoSansSymbols-Regular-Subsetted.ttf and absent from NotoColorEmoji, so
            //            it cannot regress into colour.
            //   U+263A ☺ WHITE SMILING FACE + U+FE0E (VS15) — unfilled counterpart of U+263B ☻,
            //            standing in for "who you are" because no user/person silhouette exists
            //            in any text font.
            //
            // Why the variation selector is not optional. Font fallback on Android 13 walks
            // /system/etc/fonts.xml IN ORDER and takes the first family that covers the codepoint;
            // that file lists the emoji families BEFORE the second symbols subset:
            //     NotoSansSymbols-Regular-Subsetted.ttf    (before emoji)
            //     NotoColorEmoji.ttf                       (emoji)
            //     NotoSansSymbols-Regular-Subsetted2.ttf   (AFTER emoji)
            // U+263A is covered only by the second subset plus NotoColorEmoji, so without a
            // selector it resolves to the emoji font and paints a YELLOW smiley (confirmed on
            // device). U+FE0E routes it back to the symbols subset. U+263B ☻ needs no selector
            // because it lives in the FIRST subset, ahead of the emoji families. If a future ROM
            // stops honouring VS15, drop the selector and go back to filled U+263B ☻.
            map.put("AUTOFILL_USERNAME", "☺\uFE0E"); // U+263A ☺ + U+FE0E, unfilled, forced text
            map.put("AUTOFILL_PASSWORD", "⚿"); // U+26BF ⚿ SQUARED KEY
        });

        public static final ExtraKeyDisplayMap LESS_KNOWN_CHARACTERS_DISPLAY = createMap(() -> new ExtraKeyDisplayMap(), map -> {
            // https://en.wikipedia.org/wiki/{Home_key, End_key, Page_Up_and_Page_Down_keys}
            // home key can mean "goto the beginning of line" or "goto first page" depending on context, hence the diagonal
            map.put("HOME", "⇱"); // from IEC 9995 // U+21F1 ⇱ NORTH WEST ARROW TO CORNER
            map.put("END", "⇲"); // from IEC 9995 // ⇲ // U+21F2 ⇲ SOUTH EAST ARROW TO CORNER
            map.put("PGUP", "⇑"); // no ISO character exists, U+21D1 ⇑ UPWARDS DOUBLE ARROW will do the trick
            map.put("PGDN", "⇓"); // no ISO character exists, U+21D3 ⇓ DOWNWARDS DOUBLE ARROW will do the trick
        });

        public static final ExtraKeyDisplayMap NOT_KNOWN_ISO_CHARACTERS = createMap(() -> new ExtraKeyDisplayMap(), map -> {
            // Control chars that are more clear as text // https://en.wikipedia.org/wiki/{Function_key, Alt_key, Control_key, Esc_key}
            map.put(KeyCombination.CTRL, "⎈"); // ISO character "U+2388 ⎈ HELM SYMBOL" is unknown to people and never printed on computers, however "U+25C7 ◇ WHITE DIAMOND" is a nice presentation, and "^" for terminal app and mac is often used
            map.put(KeyCombination.ALT, "⎇"); // ISO character "U+2387 ⎇ ALTERNATIVE KEY SYMBOL'" is unknown to people and only printed as the Option key "⌥" on Mac computer
            map.put("ESC", "⎋"); // ISO character "U+238B ⎋ BROKEN CIRCLE WITH NORTHWEST ARROW" is unknown to people and not often printed on computers
        });

        public static final ExtraKeyDisplayMap NICER_LOOKING_DISPLAY = createMap(() -> new ExtraKeyDisplayMap(), map -> {
            // nicer looking for most cases
            map.put("-", "―"); // U+2015 ― HORIZONTAL BAR
        });

        /**
         * Full Iso
         */
        public static final ExtraKeyDisplayMap FULL_ISO_CHAR_DISPLAY = createMap(() -> new ExtraKeyDisplayMap(), map -> {
            map.putAll(CLASSIC_ARROWS_DISPLAY);
            map.putAll(WELL_KNOWN_CHARACTERS_DISPLAY);
            map.putAll(LESS_KNOWN_CHARACTERS_DISPLAY);
            map.putAll(NICER_LOOKING_DISPLAY);
            map.putAll(NOT_KNOWN_ISO_CHARACTERS);
        });

        /**
         * Only arrows
         */
        public static final ExtraKeyDisplayMap ARROWS_ONLY_CHAR_DISPLAY = createMap(() -> new ExtraKeyDisplayMap(), map -> {
            map.putAll(CLASSIC_ARROWS_DISPLAY);
            map.putAll(NICER_LOOKING_DISPLAY);
        });

        /**
         * Classic symbols and less known symbols
         */
        public static final ExtraKeyDisplayMap LOTS_OF_ARROWS_CHAR_DISPLAY = createMap(() -> new ExtraKeyDisplayMap(), map -> {
            map.putAll(CLASSIC_ARROWS_DISPLAY);
            map.putAll(WELL_KNOWN_CHARACTERS_DISPLAY);
            map.putAll(LESS_KNOWN_CHARACTERS_DISPLAY);
            map.putAll(NICER_LOOKING_DISPLAY);
        });

        /**
         * Some classic symbols everybody knows
         */
        public static final ExtraKeyDisplayMap DEFAULT_CHAR_DISPLAY = createMap(() -> new ExtraKeyDisplayMap(), map -> {
            map.putAll(CLASSIC_ARROWS_DISPLAY);
            map.putAll(WELL_KNOWN_CHARACTERS_DISPLAY);
            map.putAll(NICER_LOOKING_DISPLAY);
            // all other characters are displayed as themselves
        });

        public EXTRA_KEY_DISPLAY_MAPS() {}
    }

    /**
     * Aliases for the keys
     */
    public static final ExtraKeyDisplayMap CONTROL_CHARS_ALIASES = createMap(() -> new ExtraKeyDisplayMap(), map -> {
        map.put("ESCAPE", "ESC");
        map.put("CONTROL", "CTRL");
        map.put("SHFT", "SHIFT");
        map.put("RETURN", "ENTER"); // Technically different keys, but most applications won't see the difference
        map.put("FUNCTION", "FN");
        // no alias for ALT

        // Directions are sometimes written as first and last letter for brevety
        map.put("LT", "LEFT");
        map.put("RT", "RIGHT");
        map.put("DN", "DOWN");

        map.put("PAGEUP", "PGUP");
        map.put("PAGE_UP", "PGUP");
        map.put("PAGE UP", "PGUP");
        map.put("PAGE-UP", "PGUP");

        // no alias for HOME
        // no alias for END

        map.put("PAGEDOWN", "PGDN");
        map.put("PAGE_DOWN", "PGDN");
        map.put("PAGE-DOWN", "PGDN");

        map.put("DELETE", "DEL");
        map.put("BACKSPACE", "BKSP");

        // easier for writing in termux.properties
        map.put("BACKSLASH", "\\");
        map.put("QUOTE", "\"");
        map.put("APOSTROPHE", "'");
    });

    private ExtraKeysConstants() {}
}
