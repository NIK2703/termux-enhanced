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
        final int from = Math.max(start, 0);
        final int to = Math.min(limit, chars.length);
        if (from >= to) {
            return to;
        }

        final int base = codePointAt(chars, from, to);
        final int end = from + Character.charCount(base);

        if (EmojiWidthData.isRegionalIndicator(base)) {
            return regionalPairEnd(chars, end, to);
        }

        // A leading combining mark is its own (zero-width) cluster. It cannot
        // absorb a following base; that is the row's "missing base" case.
        if (WcWidth.width(base) <= 0) {
            return end;
        }

        return clusterTailEnd(chars, end, to);
    }

    private static int regionalPairEnd(char[] chars, int end, int limit) {
        if (end < limit) {
            final int next = codePointAt(chars, end, limit);
            if (EmojiWidthData.isRegionalIndicator(next)) {
                return end + Character.charCount(next);
            }
        }
        return end;
    }

    private static int clusterTailEnd(char[] chars, int end, int limit) {
        int index = end;
        while (index < limit) {
            final int codePoint = codePointAt(chars, index, limit);
            final int width = WcWidth.width(codePoint);

            if (codePoint == ZWJ) {
                final int afterJoiner = index + Character.charCount(codePoint);
                if (afterJoiner < limit) {
                    final int joined = codePointAt(chars, afterJoiner, limit);
                    if (isJoinTarget(joined)) {
                        // Consume the joiner and the joined base. The loop
                        // then keeps consuming modifiers, VS16 and further
                        // joiners that belong to the same cluster.
                        index = afterJoiner + Character.charCount(joined);
                        continue;
                    }
                }
                // A trailing/dangling joiner remains part of the previous
                // cluster, but it does not pull the next ordinary character in.
                return afterJoiner;
            }

            if (width > 0) {
                break;
            }
            index += Character.charCount(codePoint);
        }
        return index;
    }

    /**
     * End of a cluster (high 32 bits) and its display width (low 32 bits) in one scan.
     *
     * <p>Equivalent to calling {@link #clusterEnd} and then
     * {@link #clusterWidthAtEnd} with that end, without decoding the base code point and
     * probing its width twice or walking a complex sequence twice. Cluster boundaries come
     * from the same rules as {@link #clusterEnd}.</p>
     */
    public static long clusterEndAndWidth(char[] chars, int start, int limit) {
        final int from = Math.max(start, 0);
        final int to = Math.min(limit, chars.length);
        if (from >= to) {
            return ((long) to) << 32;
        }
        final char first = chars[from];
        final int base;
        final int baseEnd;
        final int baseWidth;
        if (first >= ' ' && first < 0x7f) {
            // Printable ASCII always has positive width, is never a regional indicator, and
            // terminates the cluster right after the base unless a non-ASCII code point follows.
            baseEnd = from + 1;
            if (baseEnd < to) {
                final char next = chars[baseEnd];
                if (next >= ' ' && next < 0x7f) {
                    return (((long) baseEnd) << 32) | 1L;
                }
            }
            base = first;
            baseWidth = 1;
        } else {
            base = codePointAt(chars, from, to);
            baseEnd = from + Character.charCount(base);
            baseWidth = WcWidth.width(base);
            if (EmojiWidthData.isRegionalIndicator(base)) {
                final int end = regionalPairEnd(chars, baseEnd, to);
                final int width = baseWidth <= 0 ? 0
                    : regionalWidth(chars, from, end, base, baseWidth);
                return (((long) end) << 32) | (width & 0xFFFFFFFFL);
            }
            if (baseWidth <= 0) {
                return ((long) baseEnd) << 32;
            }
            // A positive-width non-ASCII base followed by printable ASCII also ends the cluster
            // at the base, without decoding the next code point or probing its width table.
            if (baseEnd < to) {
                final char next = chars[baseEnd];
                if (next >= ' ' && next < 0x7f) {
                    return (((long) baseEnd) << 32) | (baseWidth & 0xFFFFFFFFL);
                }
            }
        }
        // Most clusters are a single code point followed by a positive-width cell. Only
        // read the base pictographic bit and evaluate the width rules once tail code points
        // are actually consumed; with an empty tail the result is exactly baseWidth.
        int index = baseEnd;
        int flags = 0;
        boolean baseFlagAdded = false;
        while (index < to) {
            final int codePoint = codePointAt(chars, index, to);
            if (codePoint == ZWJ) {
                if (!baseFlagAdded) {
                    flags |= isJoinTarget(base) ? FLAG_PICTOGRAPHIC : 0;
                    baseFlagAdded = true;
                }
                final int afterJoiner = index + Character.charCount(codePoint);
                flags |= FLAG_JOINER;
                if (afterJoiner < to) {
                    final int joined = codePointAt(chars, afterJoiner, to);
                    if (isJoinTarget(joined)) {
                        flags |= flagForClusterCodePoint(joined);
                        index = afterJoiner + Character.charCount(joined);
                        continue;
                    }
                }
                index = afterJoiner;
                break;
            }
            if (WcWidth.width(codePoint) > 0) {
                break;
            }
            if (!baseFlagAdded) {
                flags |= isJoinTarget(base) ? FLAG_PICTOGRAPHIC : 0;
                baseFlagAdded = true;
            }
            flags |= flagForClusterCodePoint(codePoint);
            index += Character.charCount(codePoint);
        }
        if (index == baseEnd) {
            return (((long) baseEnd) << 32) | (baseWidth & 0xFFFFFFFFL);
        }
        final int width = emojiClusterWidth(base, baseWidth, flags);
        return (((long) index) << 32) | (width & 0xFFFFFFFFL);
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
        final int from = Math.max(start, 0);
        final int to = Math.min(Math.max(end, from), chars.length);
        if (from >= to) {
            return 0;
        }

        final int base = codePointAt(chars, from, to);
        final int baseWidth = WcWidth.width(base);
        if (baseWidth <= 0) {
            return 0;
        }

        if (EmojiWidthData.isRegionalIndicator(base)) {
            return regionalWidth(chars, from, to, base, baseWidth);
        }

        final int flags = scanClusterFlags(chars, from, to, base);
        return emojiClusterWidth(base, baseWidth, flags);
    }

    private static int regionalWidth(char[] chars, int start, int end, int base, int baseWidth) {
        final int afterBase = start + Character.charCount(base);
        if (afterBase < end) {
            final int next = codePointAt(chars, afterBase, end);
            if (EmojiWidthData.isRegionalIndicator(next)) {
                return 2;
            }
        }
        return baseWidth;
    }

    private static final int FLAG_VS16 = 1;
    private static final int FLAG_VS15 = 1 << 1;
    private static final int FLAG_KEYCAP = 1 << 2;
    private static final int FLAG_MODIFIER = 1 << 3;
    private static final int FLAG_JOINER = 1 << 4;
    private static final int FLAG_PICTOGRAPHIC = 1 << 5;

    private static int scanClusterFlags(char[] chars, int start, int end, int base) {
        int flags = isJoinTarget(base) ? FLAG_PICTOGRAPHIC : 0;
        for (int index = start + Character.charCount(base); index < end; ) {
            final int codePoint = codePointAt(chars, index, end);
            flags |= flagForClusterCodePoint(codePoint);
            index += Character.charCount(codePoint);
        }
        return flags;
    }

    private static int flagForClusterCodePoint(int codePoint) {
        if (codePoint == VS16) {
            return FLAG_VS16;
        }
        if (codePoint == VS15) {
            return FLAG_VS15;
        }
        if (codePoint == KEYCAP) {
            return FLAG_KEYCAP;
        }
        if (EmojiWidthData.isEmojiModifier(codePoint)) {
            return FLAG_MODIFIER;
        }
        if (codePoint == ZWJ) {
            return FLAG_JOINER;
        }
        return isJoinTarget(codePoint) ? FLAG_PICTOGRAPHIC : 0;
    }

    private static int emojiClusterWidth(int base, int baseWidth, int flags) {
        if (isWideCluster(base, baseWidth, flags)) {
            return 2;
        }
        if (hasFlag(flags, FLAG_VS15) && EmojiWidthData.isEmojiVariationBase(base)) {
            // U+FE0E asks for text presentation. This matters for symbols
            // whose default is emoji presentation (⌚, ⏩, ⚡): without this
            // branch they keep their two-cell default and the renderer
            // stretches a one-cell text glyph across both cells.
            return 1;
        }
        return baseWidth;
    }

    private static boolean isWideCluster(int base, int baseWidth, int flags) {
        return isKeycapWide(base, flags)
            || isModifierWide(base, baseWidth, flags)
            || isVs16Wide(base, flags)
            || isJoinerWide(baseWidth, flags);
    }

    private static boolean isKeycapWide(int base, int flags) {
        // The keycap mark is what makes a digit/#/* a keycap. A bare VS16
        // after a digit is not enough.
        return hasFlag(flags, FLAG_KEYCAP) && EmojiWidthData.isKeycapBase(base);
    }

    private static boolean isModifierWide(int base, int baseWidth, int flags) {
        // ✌🏿 is text-default by code point, but with a skin tone it is
        // rendered as an emoji and must own both cells.
        return hasFlag(flags, FLAG_MODIFIER)
            && (EmojiWidthData.isEmojiModifierBase(base)
                || baseWidth == 2
                || hasFlag(flags, FLAG_PICTOGRAPHIC));
    }

    private static boolean isVs16Wide(int base, int flags) {
        // ❤️, ☀️, ☁️, 🏳️ and the other text-default symbols.
        return hasFlag(flags, FLAG_VS16)
            && (EmojiWidthData.isEmoji(base) || hasFlag(flags, FLAG_PICTOGRAPHIC));
    }

    private static boolean isJoinerWide(int baseWidth, int flags) {
        // Family, couple, profession and other ZWJ sequences.
        return hasFlag(flags, FLAG_JOINER)
            && (baseWidth == 2 || hasFlag(flags, FLAG_PICTOGRAPHIC));
    }

    /** Whether a scanned flag bit is set. Keeps bitwise tests out of boolean expressions. */
    private static boolean hasFlag(int flags, int flag) {
        return (flags & flag) != 0;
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
