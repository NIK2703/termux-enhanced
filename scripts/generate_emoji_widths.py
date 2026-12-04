#!/usr/bin/env python3
#
# Generate terminal cell widths for every Unicode emoji code point.
#
# This is an adaptation of VTE's src/unicode-width-generate.py:
#   https://gitlab.gnome.org/GNOME/vte/-/blob/master/src/unicode-width-generate.py
#
# Copyright © 2023 Egmont Koblinger
# Adaptation for termux-enhanced: 2026
#
# This library is free software: you can redistribute it and/or modify it under
# the terms of the GNU Lesser General Public License as published by the Free
# Software Foundation, either version 3 of the License, or (at your option) any
# later version.
#
# This library is distributed in the hope that it will be useful, but WITHOUT
# ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS
# FOR A PARTICULAR PURPOSE.  See the GNU Lesser General Public License for more
# details.
#
# You should have received a copy of the GNU Lesser General Public License
# along with this library.  If not, see <https://www.gnu.org/licenses/>.
#
# The original VTE script emits a compact C table for GLib's unichar widths.
# This version keeps the same GLib width rules, but:
#
#   * reads Unicode's emoji-data.txt to enumerate every emoji code point,
#   * reads emoji-variation-sequences.txt so VS15 (text presentation) can
#     override the default emoji width of a variation base,
#   * keeps every emoji code point in the generated table (not only ranges
#     that differ from the general wcwidth tables),
#   * writes a Java table for Termux's terminal-emulator module,
#   * gives emoji modifiers and other zero-advance emoji components width 0.
#
# The last rule is deliberate. GLib reports U+1F3FB..U+1F3FF (skin-tone
# modifiers) as wide, but a terminal must attach them to the preceding base:
# "👍🏽" is two cells, not four. emoji-data.txt also marks VS16, the keycap
# combining mark, ZWJ and emoji tag characters as Emoji_Component; they are
# zero-advance in a terminal as well.
#
# The generated table contains code-point widths only. Emoji sequences such as
# keycaps, flags and ZWJ families get their two-cell width from
# EmojiWidth.java, which uses the Emoji_Presentation, Emoji_Modifier_Base and
# Extended_Pictographic properties generated here.

import argparse
import ctypes
import ctypes.util
import pathlib
import re
import sys


ROOT = pathlib.Path(__file__).resolve().parent.parent
DEFAULT_DATA = ROOT / "scripts" / "data" / "emoji-data.txt"
DEFAULT_OUTPUT = (
    ROOT
    / "terminal-emulator"
    / "src"
    / "main"
    / "java"
    / "com"
    / "termux"
    / "terminal"
    / "EmojiWidthData.java"
)
DEFAULT_VARIATION = ROOT / "scripts" / "data" / "emoji-variation-sequences.txt"

# Code points that are emoji components but must never advance the cursor.
ZERO_WIDTH_COMPONENTS = {
    0x200D,  # ZERO WIDTH JOINER
    0xFE0E,  # VARIATION SELECTOR-15 (text presentation)
    0xFE0F,  # VARIATION SELECTOR-16 (emoji presentation)
    0x20E3,  # COMBINING ENCLOSING KEYCAP
}
ZERO_WIDTH_COMPONENT_RANGES = [
    (0xE0020, 0xE007F),  # emoji tag characters
]


class GLib:
    """Minimal ctypes binding for the three GLib width predicates VTE uses."""

    def __init__(self):
        names = [
            ctypes.util.find_library("glib-2.0"),
            "libglib-2.0.so.0",
            "libglib-2.0.so",
        ]
        last_error = None
        self.lib = None
        for name in names:
            if not name:
                continue
            try:
                lib = ctypes.CDLL(name)
                lib.g_unichar_iszerowidth.argtypes = [ctypes.c_uint32]
                lib.g_unichar_iszerowidth.restype = ctypes.c_int
                lib.g_unichar_iswide.argtypes = [ctypes.c_uint32]
                lib.g_unichar_iswide.restype = ctypes.c_int
                lib.g_unichar_iswide_cjk.argtypes = [ctypes.c_uint32]
                lib.g_unichar_iswide_cjk.restype = ctypes.c_int
                self.lib = lib
                break
            except OSError as error:
                last_error = error

        if self.lib is None:
            raise SystemExit(
                "Could not load GLib. Install the GLib runtime/development package "
                "or pass a usable library through LD_LIBRARY_PATH.\n"
                f"Last error: {last_error}"
            )

        self.version = "{}.{}.{}".format(
            ctypes.c_uint.in_dll(self.lib, "glib_major_version").value,
            ctypes.c_uint.in_dll(self.lib, "glib_minor_version").value,
            ctypes.c_uint.in_dll(self.lib, "glib_micro_version").value,
        )

    def width(self, code_point):
        """VTE's width rule, including GLib's ambiguous-width value 3."""
        if 0xD800 <= code_point <= 0xDFFF:
            return 1
        if self.lib.g_unichar_iszerowidth(code_point):
            return 0
        if self.lib.g_unichar_iswide(code_point):
            return 2
        if self.lib.g_unichar_iswide_cjk(code_point):
            return 3
        return 1


def parse_emoji_data(path):
    """Return {property: [(first, last), ...]} from Unicode's emoji-data.txt."""
    properties = {}
    line_re = re.compile(r"^([0-9A-Fa-f]{4,6})(?:\.\.([0-9A-Fa-f]{4,6}))?\s*;\s*(\S+)")
    with open(path, "r", encoding="utf-8") as stream:
        for raw_line in stream:
            line = raw_line.split("#", 1)[0].strip()
            if not line:
                continue
            match = line_re.match(line)
            if not match:
                continue
            first = int(match.group(1), 16)
            last = int(match.group(2) or match.group(1), 16)
            name = match.group(3)
            properties.setdefault(name, []).append((first, last))
    return properties


def parse_variation_bases(path):
    """Return code points that have an official text/emoji variation sequence."""
    bases = set()
    line_re = re.compile(r"^([0-9A-Fa-f]{4,6})\s+FE0[EF]\s*;")
    with open(path, "r", encoding="utf-8") as stream:
        for raw_line in stream:
            line = raw_line.split("#", 1)[0].strip()
            if not line:
                continue
            match = line_re.match(line)
            if match:
                bases.add(int(match.group(1), 16))
    return bases


def in_ranges(ranges, code_point):
    for first, last in ranges:
        if code_point < first:
            return False
        if code_point <= last:
            return True
    return False


def merge_ranges(code_points):
    """Merge sorted code points into inclusive [first, last] ranges."""
    ranges = []
    for code_point in sorted(code_points):
        if ranges and code_point == ranges[-1][1] + 1:
            ranges[-1] = (ranges[-1][0], code_point)
        else:
            ranges.append((code_point, code_point))
    return ranges


def merge_width_ranges(widths):
    """Merge sorted {code_point: width} into [first, last, width] ranges."""
    ranges = []
    for code_point in sorted(widths):
        width = widths[code_point]
        if ranges and ranges[-1][2] == width and code_point == ranges[-1][1] + 1:
            ranges[-1] = (ranges[-1][0], code_point, width)
        else:
            ranges.append((code_point, code_point, width))
    return ranges


def java_ranges_2d(name, ranges):
    lines = [f"    private static final int[][] {name} = {{"]
    for first, last in ranges:
        lines.append(f"        {{0x{first:04x}, 0x{last:04x}}},")
    lines.append("    };")
    return "\n".join(lines)


def java_width_ranges(name, ranges):
    lines = [f"    private static final int[][] {name} = {{"]
    for first, last, width in ranges:
        lines.append(f"        {{0x{first:04x}, 0x{last:04x}, {width}}},")
    lines.append("    };")
    return "\n".join(lines)


def build_java(data_path, variation_path, glib):
    properties = parse_emoji_data(data_path)
    variation_bases = parse_variation_bases(variation_path)

    emoji = properties.get("Emoji", [])
    emoji_presentation = properties.get("Emoji_Presentation", [])
    emoji_modifier = properties.get("Emoji_Modifier", [])
    emoji_modifier_base = properties.get("Emoji_Modifier_Base", [])
    emoji_component = properties.get("Emoji_Component", [])
    extended_pictographic = properties.get("Extended_Pictographic", [])

    # All code points that Unicode describes as emoji or as an emoji component.
    all_emoji = set()
    for ranges in (emoji, emoji_component):
        for first, last in ranges:
            all_emoji.update(range(first, last + 1))

    widths = {}
    for code_point in all_emoji:
        if in_ranges(emoji_modifier, code_point):
            width = 0
        elif code_point in ZERO_WIDTH_COMPONENTS or any(
            first <= code_point <= last for first, last in ZERO_WIDTH_COMPONENT_RANGES
        ):
            width = 0
        elif 0x1F1E6 <= code_point <= 0x1F1FF:
            # emoji-data.txt marks regional indicators as Emoji_Presentation,
            # but a terminal pairs them into flags: one indicator is one cell,
            # and the pair is the two-cell sequence.  Treating each indicator
            # as wide would make a single indicator claim two cells.
            width = 1
        elif in_ranges(emoji_presentation, code_point):
            # GLib 2.78 knows most of these as wide, but emoji-data.txt is the
            # authority for the emoji presentation property and covers newer
            # Unicode versions than an old GLib may expose.
            width = 2
        else:
            width = glib.width(code_point)
            if width == 3:
                # Termux uses the default ambiguous width. VTE exposes this as
                # utf8_ambiguous_width=1; keep the same terminal default.
                width = 1
        widths[code_point] = width

    width_ranges = merge_width_ranges(widths)
    emoji_ranges = merge_ranges(
        code_point
        for first, last in emoji
        for code_point in range(first, last + 1)
    )
    component_ranges = merge_ranges(
        code_point
        for first, last in emoji_component
        for code_point in range(first, last + 1)
    )

    lines = [
        "// Generated by scripts/generate_emoji_widths.py; do not edit.",
        "//",
        "// Adapted from VTE src/unicode-width-generate.py (LGPL-3.0-or-later).",
        "// Emoji properties: Unicode emoji-data.txt (Unicode 15.1).",
        f"// Width predicates: GLib {glib.version}.",
        "package com.termux.terminal;",
        "",
        "/**",
        " * Concrete terminal display widths for every Unicode emoji code point.",
        " *",
        " * <p>{@link #width(int)} returns 0, 1 or 2 for code points that Unicode",
        " * classifies as emoji or emoji components, and -1 for everything else.",
        " * Skin-tone modifiers and the zero-advance emoji components deliberately",
        " * return 0: a terminal attaches them to the preceding base character.</p>",
        " *",
        " * <p>This table is per code point. Sequences get their width from",
        " * {@link EmojiWidth}; this class supplies the Unicode properties that",
        " * sequence logic needs.</p>",
        " */",
        "public final class EmojiWidthData {",
        "",
        java_width_ranges("WIDTH_RANGES", width_ranges),
        "",
        java_ranges_2d("EMOJI_RANGES", emoji_ranges),
        "",
        java_ranges_2d("EMOJI_MODIFIER_RANGES", merge_ranges(
            code_point
            for first, last in emoji_modifier
            for code_point in range(first, last + 1)
        )),
        "",
        java_ranges_2d("EMOJI_MODIFIER_BASE_RANGES", merge_ranges(
            code_point
            for first, last in emoji_modifier_base
            for code_point in range(first, last + 1)
        )),
        "",
        java_ranges_2d("EMOJI_COMPONENT_RANGES", component_ranges),
        "",
        java_ranges_2d("EXTENDED_PICTOGRAPHIC_RANGES", merge_ranges(
            code_point
            for first, last in extended_pictographic
            for code_point in range(first, last + 1)
        )),
        "",
        java_ranges_2d("EMOJI_VARIATION_BASE_RANGES", merge_ranges(variation_bases)),
        "",
        "    private EmojiWidthData() {}",
        "",
        "    private static boolean inTable(int[][] table, int codePoint) {",
        "        int low = 0;",
        "        int high = table.length - 1;",
        "        while (low <= high) {",
        "            int middle = (low + high) >>> 1;",
        "            int[] range = table[middle];",
        "            if (codePoint < range[0]) {",
        "                high = middle - 1;",
        "            } else if (codePoint > range[1]) {",
        "                low = middle + 1;",
        "            } else {",
        "                return true;",
        "            }",
        "        }",
        "        return false;",
        "    }",
        "",
        "    /**",
        "     * Terminal display width of an emoji code point, or -1 if the code point",
        "     * is not part of Unicode's emoji data.",
        "     */",
        "    public static int width(int codePoint) {",
        "        int low = 0;",
        "        int high = WIDTH_RANGES.length - 1;",
        "        while (low <= high) {",
        "            int middle = (low + high) >>> 1;",
        "            int[] range = WIDTH_RANGES[middle];",
        "            if (codePoint < range[0]) {",
        "                high = middle - 1;",
        "            } else if (codePoint > range[1]) {",
        "                low = middle + 1;",
        "            } else {",
        "                return range[2];",
        "            }",
        "        }",
        "        return -1;",
        "    }",
        "",
        "    /** True for every code point with the Unicode Emoji property. */",
        "    public static boolean isEmoji(int codePoint) {",
        "        return inTable(EMOJI_RANGES, codePoint);",
        "    }",
        "",
        "    /** True for code points with official text and emoji variation sequences. */",
        "    public static boolean isEmojiVariationBase(int codePoint) {",
        "        return inTable(EMOJI_VARIATION_BASE_RANGES, codePoint);",
        "    }",
        "",
        "    /** True for U+1F3FB..U+1F3FF, the skin-tone modifiers. */",
        "    public static boolean isEmojiModifier(int codePoint) {",
        "        return inTable(EMOJI_MODIFIER_RANGES, codePoint);",
        "    }",
        "",
        "    /** True for bases that accept a skin-tone modifier. */",
        "    public static boolean isEmojiModifierBase(int codePoint) {",
        "        return inTable(EMOJI_MODIFIER_BASE_RANGES, codePoint);",
        "    }",
        "",
        "    /** True for emoji components, including VS16, ZWJ and keycap. */",
        "    public static boolean isEmojiComponent(int codePoint) {",
        "        return inTable(EMOJI_COMPONENT_RANGES, codePoint);",
        "    }",
        "",
        "    /** True for Extended_Pictographic code points. */",
        "    public static boolean isExtendedPictographic(int codePoint) {",
        "        return inTable(EXTENDED_PICTOGRAPHIC_RANGES, codePoint);",
        "    }",
        "",
        "    /** True for the regional-indicator letters used by flag sequences. */",
        "    public static boolean isRegionalIndicator(int codePoint) {",
        "        return codePoint >= 0x1F1E6 && codePoint <= 0x1F1FF;",
        "    }",
        "",
        "    /** True for the base characters of keycap sequences. */",
        "    public static boolean isKeycapBase(int codePoint) {",
        "        return (codePoint >= '0' && codePoint <= '9')",
        "            || codePoint == '#' || codePoint == '*';",
        "    }",
        "}",
        "",
    ]
    return "\n".join(lines), widths


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--data",
        type=pathlib.Path,
        default=DEFAULT_DATA,
        help="path to Unicode emoji-data.txt",
    )
    parser.add_argument(
        "--variation",
        type=pathlib.Path,
        default=DEFAULT_VARIATION,
        help="path to Unicode emoji-variation-sequences.txt",
    )
    parser.add_argument(
        "--output",
        type=pathlib.Path,
        default=DEFAULT_OUTPUT,
        help="path to the generated Java source",
    )
    parser.add_argument(
        "--check",
        action="store_true",
        help="fail if the output file differs instead of writing it",
    )
    args = parser.parse_args()

    glib = GLib()
    java, widths = build_java(args.data, args.variation, glib)

    if args.check:
        try:
            current = args.output.read_text(encoding="utf-8")
        except FileNotFoundError:
            current = None
        if current != java:
            print(f"{args.output} is out of date; run {sys.argv[0]}", file=sys.stderr)
            return 1
    else:
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(java, encoding="utf-8")

    zero = sum(1 for width in widths.values() if width == 0)
    one = sum(1 for width in widths.values() if width == 1)
    two = sum(1 for width in widths.values() if width == 2)
    print(
        f"emoji code points: {len(widths)} "
        f"(width 0: {zero}, width 1: {one}, width 2: {two})"
    )
    print(f"output: {args.output}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
