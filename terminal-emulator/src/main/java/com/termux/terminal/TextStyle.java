package com.termux.terminal;

/**
 * <p>
 * Encodes effects, foreground and background colors into a 64 bit long, which are stored for each cell in a terminal
 * row in {@link TerminalRow#mStyle}.
 * </p>
 * <p>
 * The bit layout is:
 * </p>
 * - 16 flags (bits 0-8 and 11-15 are cell effects; bits 9-10 mark truecolor fg/bg).
 * - 24 for foreground color (only 9 first bits if a color index).
 * - 24 for background color (only 9 first bits if a color index).
 */
public final class TextStyle {

    public final static int CHARACTER_ATTRIBUTE_BOLD = 1;
    public final static int CHARACTER_ATTRIBUTE_ITALIC = 1 << 1;
    public final static int CHARACTER_ATTRIBUTE_UNDERLINE = 1 << 2;
    public final static int CHARACTER_ATTRIBUTE_BLINK = 1 << 3;
    public final static int CHARACTER_ATTRIBUTE_INVERSE = 1 << 4;
    public final static int CHARACTER_ATTRIBUTE_INVISIBLE = 1 << 5;
    public final static int CHARACTER_ATTRIBUTE_STRIKETHROUGH = 1 << 6;
    /**
     * The selective erase control functions (DECSED and DECSEL) can only erase characters defined as erasable.
     * <p>
     * This bit is set if DECSCA (Select Character Protection Attribute) has been used to define the characters that
     * come after it as erasable from the screen.
     * </p>
     */
    public final static int CHARACTER_ATTRIBUTE_PROTECTED = 1 << 7;
    /** Dim colors. Also known as faint or half intensity. */
    public final static int CHARACTER_ATTRIBUTE_DIM = 1 << 8;
    /** If true (24-bit) color is used for the cell for foreground. */
    private final static int CHARACTER_ATTRIBUTE_TRUECOLOR_FOREGROUND = 1 << 9;
    /** If true (24-bit) color is used for the cell for background. */
    private final static int CHARACTER_ATTRIBUTE_TRUECOLOR_BACKGROUND= 1 << 10;
    /** Draw a line above the cell text (SGR 53). */
    public final static int CHARACTER_ATTRIBUTE_OVERLINE = 1 << 11;

    /**
     * Marks that the cell carries an explicit underline colour (SGR 58) in
     * {@link TerminalRow#mUnderlineColor}. The colour value itself does not fit in the 64-bit
     * style word, so it travels in the row's parallel colour array.
     */
    public final static int CHARACTER_ATTRIBUTE_UNDERLINE_COLOR = 1 << 15;

    /**
     * Underline style (SGR 4:x), stored in three bits above the legacy underline flag so a plain
     * {@link #CHARACTER_ATTRIBUTE_UNDERLINE} still means a single underline. Values mirror
     * Ghostty's {@code sgr.Attribute.Underline} enum.
     */
    public final static int UNDERLINE_STYLE_NONE = 0;
    public final static int UNDERLINE_STYLE_SINGLE = 1;
    public final static int UNDERLINE_STYLE_DOUBLE = 2;
    public final static int UNDERLINE_STYLE_CURLY = 3;
    public final static int UNDERLINE_STYLE_DOTTED = 4;
    public final static int UNDERLINE_STYLE_DASHED = 5;
    private final static int UNDERLINE_STYLE_SHIFT = 12;
    private final static int UNDERLINE_STYLE_MASK = 0b111 << UNDERLINE_STYLE_SHIFT;

    /** Effect bits that participate in {@link #encode}; bits 9-10 are managed from colors. */
    private final static int EFFECT_MASK = 0b1111100111111111;

    public final static int COLOR_INDEX_FOREGROUND = 256;
    public final static int COLOR_INDEX_BACKGROUND = 257;
    public final static int COLOR_INDEX_CURSOR = 258;

    /** The 256 standard color entries and the three special (foreground, background and cursor) ones. */
    public final static int NUM_INDEXED_COLORS = 259;

    /** Normal foreground and background colors and no effects. */
    final static long NORMAL = encode(COLOR_INDEX_FOREGROUND, COLOR_INDEX_BACKGROUND, 0);

    /**
     * True when the style carries any non-default colour or effect, mirroring Ghostty's
     * {@code cell.raw.hasStyling()}. Cursor colours resolved against {@code cell-foreground} /
     * {@code cell-background} use the cell style only when this is true; a plain cell keeps the
     * effective terminal defaults (plus its inverse flag, which is part of the effect already).
     */
    public static boolean hasStyling(long style) {
        return style != NORMAL;
    }

    static long encode(int foreColor, int backColor, int effect) {
        long result = effect & EFFECT_MASK;
        if ((TerminalConstants.TRUECOLOR_ALPHA_MASK & foreColor) == TerminalConstants.TRUECOLOR_ALPHA_MASK) {
            // 24-bit color.
            result |= CHARACTER_ATTRIBUTE_TRUECOLOR_FOREGROUND | ((foreColor & 0x00ffffffL) << 40L);
        } else {
            // Indexed color.
            result |= (foreColor & 0b111111111L) << 40;
        }
        if ((TerminalConstants.TRUECOLOR_ALPHA_MASK & backColor) == TerminalConstants.TRUECOLOR_ALPHA_MASK) {
            // 24-bit color.
            result |= CHARACTER_ATTRIBUTE_TRUECOLOR_BACKGROUND | ((backColor & 0x00ffffffL) << 16L);
        } else {
            // Indexed color.
            result |= (backColor & 0b111111111L) << 16L;
        }

        return result;
    }

    public static int decodeForeColor(long style) {
        if ((style & CHARACTER_ATTRIBUTE_TRUECOLOR_FOREGROUND) == 0) {
            return (int) ((style >>> 40) & 0b111111111L);
        } else {
            return TerminalConstants.TRUECOLOR_ALPHA_MASK | (int) ((style >>> 40) & 0x00ffffffL);
        }

    }

    public static int decodeBackColor(long style) {
        if ((style & CHARACTER_ATTRIBUTE_TRUECOLOR_BACKGROUND) == 0) {
            return (int) ((style >>> 16) & 0b111111111L);
        } else {
            return TerminalConstants.TRUECOLOR_ALPHA_MASK | (int) ((style >>> 16) & 0x00ffffffL);
        }
    }

    public static int decodeEffect(long style) {
        return (int) (style & 0xFFFFL);
    }

    /** Returns one of the {@code UNDERLINE_STYLE_*} values for the given effect bits. */
    public static int decodeUnderlineStyle(int effect) {
        if ((effect & CHARACTER_ATTRIBUTE_UNDERLINE) == 0) {
            return UNDERLINE_STYLE_NONE;
        }
        final int style = (effect & UNDERLINE_STYLE_MASK) >>> UNDERLINE_STYLE_SHIFT;
        return style == UNDERLINE_STYLE_NONE ? UNDERLINE_STYLE_SINGLE : style;
    }

    private TextStyle() {}
}
