#!/usr/bin/env python3
#
# Generate terminal display widths for every Unicode code point from GLib's
# unichar predicates, using VTE's compact table layout.
#
# Ported from VTE's src/unicode-width-generate.py:
#   https://gitlab.gnome.org/GNOME/vte/-/blob/master/src/unicode-width-generate.py
#
# Copyright © 2023 Egmont Koblinger
# Port for termux-enhanced: 2026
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
# The original script emits a C header for VTE. This port keeps the same GLib
# predicates and the same maj/min table compression, but writes a Java class for
# termux-enhanced. The generated table stores GLib's four width values:
#   0 = zero width, 1 = narrow, 2 = wide, 3 = East Asian ambiguous.
# The terminal chooses the width of ambiguous characters at lookup time
# (Termux uses 1, matching VTE's default utf8_ambiguous_width).
#
# Emoji-specific overrides live in scripts/generate_emoji_widths.py and
# EmojiWidthData.java. WcWidth.java asks the emoji table first and then this
# general table, so skin-tone modifiers and other emoji components keep their
# zero width while Indic spacing marks follow GLib/VTE.

import argparse
import ctypes
import ctypes.util
import pathlib
import sys


ROOT = pathlib.Path(__file__).resolve().parent.parent
DEFAULT_OUTPUT = (
    ROOT
    / "terminal-emulator"
    / "src"
    / "main"
    / "java"
    / "com"
    / "termux"
    / "terminal"
    / "UnicodeWidthData.java"
)

CODE_POINT_LIMIT = 0x110000
MAJ_TABLE_SIZE = 17 * 256
MIN_TABLE_SIZE = 64
MIN_TABLE_LIMIT = 252
# Keep each generated Java method well below the 64 KiB JVM method limit.
ARRAY_CHUNK_BYTES = 1024
VALUES_PER_LINE = 16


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
        """VTE's per-code-point width rule, including ambiguous width 3."""
        if 0xD800 <= code_point <= 0xDFFF:
            # chr() does not work on surrogates; VTE assigns them width 1.
            return 1
        if self.lib.g_unichar_iszerowidth(code_point):
            return 0
        if self.lib.g_unichar_iswide(code_point):
            return 2
        if self.lib.g_unichar_iswide_cjk(code_point):
            return 3
        return 1


def build_tables(glib):
    """Build VTE's major/minor width tables.

    Returns ``(maj_table, min_table)``:
      * ``maj_table[maj]`` is ``(True, min_index)`` when the 256-code-point
        block needs a minor table, or ``(False, width)`` when every code point
        in the block has the same width.
      * ``min_table[index]`` is ``(maj_blocks, widths)`` where widths has 256
        entries, four packed into each byte at lookup time.
    """
    maj_table = []
    min_table = []
    for maj in range(MAJ_TABLE_SIZE):
        widths = []
        base = 256 * maj
        for minor in range(256):
            widths.append(glib.width(base + minor))

        if all(width == widths[0] for width in widths):
            maj_table.append((False, widths[0]))
            continue

        for index, (blocks, existing) in enumerate(min_table):
            if existing == widths:
                maj_table.append((True, index))
                blocks.append(maj)
                break
        else:
            maj_table.append((True, len(min_table)))
            min_table.append(([maj], widths))

    if len(min_table) > MIN_TABLE_LIMIT:
        raise SystemExit(
            f"min_table has {len(min_table)} rows; VTE's format allows at most "
            f"{MIN_TABLE_LIMIT}"
        )
    return maj_table, min_table


def to_signed_byte(value):
    return value if value < 128 else value - 256


def emit_byte_array(lines, method_name, values):
    """Emit one private static byte[] method with a chunk of table data."""
    lines.append(f"    private static byte[] {method_name}() {{")
    lines.append("        return new byte[] {")
    for start in range(0, len(values), VALUES_PER_LINE):
        chunk = values[start:start + VALUES_PER_LINE]
        rendered = ", ".join(str(to_signed_byte(value)) for value in chunk)
        lines.append(f"            {rendered},")
    lines.append("        };")
    lines.append("    }")
    lines.append("")


def build_java(glib, maj_table, min_table):
    maj_values = []
    for needs_min, value in maj_table:
        if needs_min:
            maj_values.append(value)
        else:
            maj_values.append(252 + value)

    min_values = []
    for _, widths in min_table:
        for index in range(0, len(widths), 4):
            min_values.append(
                (widths[index] << 6)
                | (widths[index + 1] << 4)
                | (widths[index + 2] << 2)
                | widths[index + 3]
            )

    lines = [
        "// Generated by scripts/generate_unicode_widths.py; do not edit.",
        "//",
        "// Ported from VTE src/unicode-width-generate.py (LGPL-3.0-or-later).",
        f"// Width predicates: GLib {glib.version}.",
        "package com.termux.terminal;",
        "",
        "/**",
        " * Terminal display widths for every Unicode code point.",
        " *",
        " * <p>This is VTE's compact width table: 0 for zero width, 1 for narrow,",
        " * 2 for wide and 3 for East Asian ambiguous. {@link #width(int)} resolves",
        " * ambiguous code points with Termux's default width of 1; callers that",
        " * need VTE's configurable choice use {@link #width(int, int)}.</p>",
        " *",
        " * <p>Emoji code points with special terminal behaviour are handled first",
        " * by {@link EmojiWidthData}; this table covers every other code point,",
        " * including Devanagari and Bengali spacing marks.</p>",
        " */",
        "public final class UnicodeWidthData {",
        "",
        "    private static final int MAX_CODE_POINT = 0x10FFFF;",
        "    private static final int ASCII_LIMIT = 0x80;",
        "    private static final int MIN_TABLE_OFFSET = 252;",
        "    private static final int MIN_TABLE_ENTRIES = 64;",
        "",
    ]

    maj_methods = []
    for index, start in enumerate(range(0, len(maj_values), ARRAY_CHUNK_BYTES)):
        method_name = f"majTable{index}"
        maj_methods.append(method_name)
        emit_byte_array(lines, method_name, maj_values[start:start + ARRAY_CHUNK_BYTES])

    min_methods = []
    for index, start in enumerate(range(0, len(min_values), ARRAY_CHUNK_BYTES)):
        method_name = f"minTable{index}"
        min_methods.append(method_name)
        emit_byte_array(lines, method_name, min_values[start:start + ARRAY_CHUNK_BYTES])

    lines.extend([
        "    private static final byte[] MAJ_TABLE = concat(",
        "        " + ", ".join(f"{name}()" for name in maj_methods) + ");",
        "",
        "    private static final byte[] MIN_TABLE = concat(",
        "        " + ", ".join(f"{name}()" for name in min_methods) + ");",
        "",
        "    private UnicodeWidthData() {}",
        "",
        "    /** Width of a code point, matching VTE with ambiguous width 1. */",
        "    public static int width(int codePoint) {",
        "        return width(codePoint, 1);",
        "    }",
        "",
        "    /**",
        "     * Width of a code point: 0, 1 or 2. {@code ambiguousWidth} is VTE's",
        "     * {@code utf8_ambiguous_width} setting, used by code points that",
        "     * GLib reports as East Asian ambiguous (3).",
        "     */",
        "    public static int width(int codePoint, int ambiguousWidth) {",
        "        if (codePoint < 0 || codePoint > MAX_CODE_POINT) {",
        "            return 1;",
        "        }",
        "        if (codePoint < ASCII_LIMIT) {",
        "            return 1;",
        "        }",
        "        int value = MAJ_TABLE[codePoint >>> 8] & 0xFF;",
        "        if (value >= MIN_TABLE_OFFSET) {",
        "            value -= MIN_TABLE_OFFSET;",
        "        } else {",
        "            final int offset = value * MIN_TABLE_ENTRIES",
        "                + ((codePoint & 0xFF) >>> 2);",
        "            final int packed = MIN_TABLE[offset] & 0xFF;",
        "            final int shift = 6 - ((codePoint & 3) * 2);",
        "            value = (packed >>> shift) & 3;",
        "        }",
        "        return value == 3 ? ambiguousWidth : value;",
        "    }",
        "",
        "    private static byte[] concat(byte[]... chunks) {",
        "        int total = 0;",
        "        for (byte[] chunk : chunks) {",
        "            total += chunk.length;",
        "        }",
        "        final byte[] result = new byte[total];",
        "        int offset = 0;",
        "        for (byte[] chunk : chunks) {",
        "            System.arraycopy(chunk, 0, result, offset, chunk.length);",
        "            offset += chunk.length;",
        "        }",
        "        return result;",
        "    }",
        "}",
        "",
    ])
    return "\n".join(lines), maj_values, min_values


def main():
    parser = argparse.ArgumentParser(description=__doc__)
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
    maj_table, min_table = build_tables(glib)
    java, maj_values, min_values = build_java(glib, maj_table, min_table)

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

    print(
        f"unicode code points: {CODE_POINT_LIMIT} "
        f"(major entries: {len(maj_values)}, minor tables: {len(min_table)}, "
        f"minor bytes: {len(min_values)})"
    )
    print(f"output: {args.output}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
