#!/usr/bin/env python3
"""Fail on large copy-paste blocks in Java production sources.

This is a small CPD-style checker that needs no network or external plugin. It
normalises comments and whitespace, hashes fixed-size windows of code lines,
and reports windows that occur in two different files (or far apart in one
file). Tests and generated/build output are ignored.

Usage:
    python3 scripts/check_duplication.py [--min-lines N] [--max-findings N]
"""

from __future__ import annotations

import argparse
import hashlib
import os
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
SOURCE_ROOTS = [
    ROOT / "app/src/main/java",
    ROOT / "terminal-view/src/main/java",
    ROOT / "terminal-emulator/src/main/java",
    ROOT / "termux-shared/src/main/java",
]
EXCLUDED_DIRS = {"build", "generated", ".gradle", ".cxx"}
EXCLUDED_FILES = {"EmojiWidthData.java", "UnicodeWidthData.java"}
DEFAULT_MIN_LINES = 40
DEFAULT_MAX_FINDINGS = 20


def is_java_source(path: Path) -> bool:
    if path.suffix != ".java" or path.name in EXCLUDED_FILES:
        return False
    return not any(part in EXCLUDED_DIRS for part in path.parts)


def iter_sources():
    for root in SOURCE_ROOTS:
        if not root.exists():
            continue
        for path in sorted(root.rglob("*.java")):
            if is_java_source(path):
                yield path


def strip_comments(lines: list[str]) -> list[str]:
    """Remove // and /* */ comments while preserving string literals."""
    result: list[str] = []
    in_block = False
    for raw in lines:
        out: list[str] = []
        i = 0
        in_string = False
        in_char = False
        escaped = False
        while i < len(raw):
            ch = raw[i]
            nxt = raw[i + 1] if i + 1 < len(raw) else ""
            if in_block:
                if ch == "*" and nxt == "/":
                    in_block = False
                    i += 2
                else:
                    i += 1
                continue
            if in_string:
                out.append(ch)
                if escaped:
                    escaped = False
                elif ch == "\\":
                    escaped = True
                elif ch == '"':
                    in_string = False
                i += 1
                continue
            if in_char:
                out.append(ch)
                if escaped:
                    escaped = False
                elif ch == "\\":
                    escaped = True
                elif ch == "'":
                    in_char = False
                i += 1
                continue
            if ch == "/" and nxt == "/":
                break
            if ch == "/" and nxt == "*":
                in_block = True
                i += 2
                continue
            if ch == '"':
                in_string = True
            elif ch == "'":
                in_char = True
            out.append(ch)
            i += 1
        result.append("".join(out))
    return result


def normalise(path: Path) -> list[tuple[int, str]]:
    """Return (original_line_number, normalised_code_line) pairs."""
    original = path.read_text(encoding="utf-8", errors="replace").splitlines()
    cleaned = strip_comments(original)
    normalised: list[tuple[int, str]] = []
    for number, line in enumerate(cleaned, start=1):
        compact = " ".join(line.split())
        if not compact:
            continue
        if compact.startswith("package ") or compact.startswith("import "):
            continue
        # Braces alone carry no meaning for copy-paste detection.
        if compact in {"{", "}", "};", "},", "});"}:
            continue
        normalised.append((number, compact))
    return normalised


def find_duplicates(min_lines: int, max_findings: int):
    windows: dict[str, list[tuple[Path, int, int]]] = {}
    for path in iter_sources():
        lines = normalise(path)
        if len(lines) < min_lines:
            continue
        for start in range(0, len(lines) - min_lines + 1):
            block = "\n".join(line for _, line in lines[start:start + min_lines])
            digest = hashlib.sha1(block.encode("utf-8")).hexdigest()
            windows.setdefault(digest, []).append(
                (path, lines[start][0], lines[start + min_lines - 1][0])
            )

    findings = []
    covered: dict[Path, list[tuple[int, int]]] = {}

    def overlaps_reported(path: Path, start: int, end: int) -> bool:
        return any(
            start <= reported_end and end >= reported_start
            for reported_start, reported_end in covered.get(path, [])
        )

    for occurrences in sorted(windows.values(), key=lambda item: item[0][0]):
        if len(occurrences) < 2:
            continue
        distinct = []
        for occurrence in occurrences:
            path, start, end = occurrence
            if overlaps_reported(path, start, end):
                continue
            if any(
                other[0] == path and abs(other[1] - start) < min_lines
                for other in distinct
            ):
                continue
            distinct.append(occurrence)
        if len(distinct) < 2:
            continue
        # Ignore a block that repeats only inside one file unless the copies are
        # far enough apart to be separate methods/classes.
        if len({item[0] for item in distinct}) == 1:
            if abs(distinct[1][1] - distinct[0][1]) < 2 * min_lines:
                continue
        findings.append(distinct)
        for path, start, end in distinct:
            covered.setdefault(path, []).append((start, end))
        if len(findings) >= max_findings:
            break
    return findings


def relative(path: Path) -> str:
    return os.path.relpath(path, ROOT)


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--min-lines", type=int, default=DEFAULT_MIN_LINES)
    parser.add_argument("--max-findings", type=int, default=DEFAULT_MAX_FINDINGS)
    args = parser.parse_args()

    findings = find_duplicates(args.min_lines, args.max_findings)
    if not findings:
        print(f"duplication: ok (no blocks of {args.min_lines}+ code lines)")
        return 0

    print(
        f"duplication: {len(findings)} copy-paste block(s) "
        f"of at least {args.min_lines} code lines"
    )
    for group in findings:
        print("  " + " == ".join(
            f"{relative(path)}:{start}-{end}" for path, start, end in group
        ))
    return 1


if __name__ == "__main__":
    sys.exit(main())
