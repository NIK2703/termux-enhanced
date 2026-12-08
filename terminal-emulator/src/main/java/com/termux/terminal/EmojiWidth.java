package com.termux.terminal;

/**
 * Terminal cell width of emoji grapheme clusters.
 *
 * <p>The generated {@link EmojiWidthData} answers the per-code-point questions:
 * what width does this code point have, is it an emoji, is it a modifier base,
 * and which sequence roles can it play? A terminal also has to answer the
 * grapheme question:
 * {@code 0 + U+20E3}, {@code RI + RI}, {@code heart + VS16} and a whole ZWJ
 * family must occupy one two-cell slot, while a bare text-presentation symbol
 * still occupies one cell.</p>
 *
 * <p>This class deliberately does not implement the full UAX #29 grapheme
 * segmentation algorithm. It handles the sequences that a terminal has to
 * measure: variation selectors, skin-tone modifiers, keycaps, regional
 * indicator pairs, emoji tag sequences, combining marks and ZWJ chains. Those
 * are the sequences that otherwise turn into several cells or into a broken
 * half-glyph in a fixed cell grid.</p>
 */
public final class EmojiWidth {

    private static final int ZWJ = 0x200D;
    private static final int VS15 = 0xFE0E;
    private static final int VS16 = 0xFE0F;
    private static final int KEYCAP = 0x20E3;
    private static final int TAG_FIRST = 0xE0020;
    private static final int TAG_LAST = 0xE007F;

    private EmojiWidth() {}

    /**
     * End index (exclusive) of the cluster that starts at {@code start}.
     *
     * <p>{@code limit} is normally {@code TerminalRow.getSpaceUsed()} for a
     * row, or {@code chars.length} for a caller with a complete string. A
     * cluster is never empty, so callers can always make progress.</p>
     */
    public static int clusterEnd(char[] chars, int start, int limit) {
        if (start < 0) {
            start = 0;
        }
        if (limit > chars.length) {
            limit = chars.length;
        }
        if (start >= limit) {
            return limit;
        }

        final int base = codePointAt(chars, start, limit);
        int end = start + Character.charCount(base);

        if (EmojiWidthData.isRegionalIndicator(base)) {
            if (end < limit) {
                final int next = codePointAt(chars, end, limit);
                if (EmojiWidthData.isRegionalIndicator(next)) {
                    return end + Character.charCount(next);
                }
            }
            return end;
        }

        // A leading combining mark is its own (zero-width) cluster. It cannot
        // absorb a following base; that is the row's "missing base" case.
        if (WcWidth.width(base) <= 0) {
            return end;
        }

        while (end < limit) {
            final int codePoint = codePointAt(chars, end, limit);
            final int width = WcWidth.width(codePoint);

            if (codePoint == ZWJ) {
                final int afterJoiner = end + Character.charCount(codePoint);
                if (afterJoiner < limit) {
                    final int joined = codePointAt(chars, afterJoiner, limit);
                    if (isJoinTarget(joined)) {
                        // Consume the joiner and the joined base. The loop
                        // then keeps consuming modifiers, VS16 and further
                        // joiners that belong to the same cluster.
                        end = afterJoiner + Character.charCount(joined);
                        continue;
                    }
                }
                // A trailing/dangling joiner remains part of the previous
                // cluster, but it does not pull the next ordinary character in.
                return afterJoiner;
            }

            if (width <= 0) {
                end += Character.charCount(codePoint);
                continue;
            }
            break;
        }
        return end;
    }

    /**
     * Width of the complete cluster starting at {@code start}: 0, 1 or 2.
     */
    public static int clusterWidth(char[] chars, int start, int limit) {
        if (start < 0 || start >= limit || start >= chars.length) {
            return 0;
        }
        return clusterWidthAtEnd(chars, start, clusterEnd(chars, start, limit));
    }

    /**
     * Width of the cluster in the already-known range {@code [start, end)}: 0, 1 or 2.
     *
     * <p>Use this when the caller already has the result of
     * {@link #clusterEnd(char[], int, int)}. It is the same measurement as
     * {@link #clusterWidth(char[], int, int)}, without scanning the cluster twice.</p>
     */
    public static int clusterWidthAtEnd(char[] chars, int start, int end) {
        if (start < 0 || start >= end || start >= chars.length) {
            return 0;
        }
        if (end > chars.length) {
            end = chars.length;
        }
        if (start >= end) {
            return 0;
        }

        final int base = codePointAt(chars, start, end);
        final int baseWidth = WcWidth.width(base);
        if (baseWidth <= 0) {
            return 0;
        }

        if (EmojiWidthData.isRegionalIndicator(base)) {
            final int afterBase = start + Character.charCount(base);
            if (afterBase < end) {
                final int next = codePointAt(chars, afterBase, end);
                if (EmojiWidthData.isRegionalIndicator(next)) {
                    return 2;
                }
            }
            return baseWidth;
        }

        boolean hasVs16 = false;
        boolean hasVs15 = false;
        boolean hasKeycap = false;
        boolean hasModifier = false;
        boolean hasJoiner = false;
        boolean hasPictographic = EmojiWidthData.isExtendedPictographic(base)
            || EmojiWidthData.isEmoji(base);

        for (int index = start + Character.charCount(base); index < end; ) {
            final int codePoint = codePointAt(chars, index, end);
            if (codePoint == VS16) {
                hasVs16 = true;
            } else if (codePoint == VS15) {
                hasVs15 = true;
            } else if (codePoint == KEYCAP) {
                hasKeycap = true;
            } else if (EmojiWidthData.isEmojiModifier(codePoint)) {
                hasModifier = true;
            } else if (codePoint == ZWJ) {
                hasJoiner = true;
            } else if (EmojiWidthData.isExtendedPictographic(codePoint)
                    || EmojiWidthData.isEmoji(codePoint)) {
                hasPictographic = true;
            }
            index += Character.charCount(codePoint);
        }

        if (EmojiWidthData.isKeycapBase(base) && hasKeycap) {
            // The keycap mark is what makes a digit/#/* a keycap. A bare VS16
            // after a digit is not enough.
            return 2;
        }
        if (hasModifier
                && (EmojiWidthData.isEmojiModifierBase(base)
                    || baseWidth == 2
                    || hasPictographic)) {
            // ✌🏿 is text-default by code point, but with a skin tone it is
            // rendered as an emoji and must own both cells.
            return 2;
        }
        if (hasVs16 && (EmojiWidthData.isEmoji(base) || hasPictographic)) {
            // ❤️, ☀️, ☁️, 🏳️ and the other text-default symbols.
            return 2;
        }
        if (hasVs15 && EmojiWidthData.isEmojiVariationBase(base)) {
            // U+FE0E asks for text presentation. This matters for symbols
            // whose default is emoji presentation (⌚, ⏩, ⚡): without this
            // branch they keep their two-cell default and the renderer
            // stretches a one-cell text glyph across both cells.
            return 1;
        }
        if (hasJoiner && (baseWidth == 2 || hasPictographic)) {
            // Family, couple, profession and other ZWJ sequences.
            return 2;
        }
        return baseWidth;
    }

    /** Whether a code point can follow ZWJ inside an emoji cluster. */
    static boolean isJoinTarget(int codePoint) {
        return EmojiWidthData.isExtendedPictographic(codePoint)
            || EmojiWidthData.isEmoji(codePoint);
    }

    private static int codePointAt(char[] chars, int index, int limit) {
        final char first = chars[index];
        if (Character.isHighSurrogate(first)
                && index + 1 < limit
                && Character.isLowSurrogate(chars[index + 1])) {
            return Character.toCodePoint(first, chars[index + 1]);
        }
        return first;
    }
}
