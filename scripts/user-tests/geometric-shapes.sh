#!/usr/bin/env bash
#
# Visual check for the procedural geometric-shape sprites in termux-enhanced.
#
# U+25E2..U+25E5 (filled corner triangles) and U+25F8..U+25FA, U+25FF
# (outline corner triangles) are drawn by the renderer instead of coming
# from the selected font, following Ghostty geometric_shapes.zig.
#
# Usage:
#   ./scripts/user-tests/geometric-shapes.sh
#
set -euo pipefail

if [ -t 1 ]; then
    BOLD=$'\e[1m'
    DIM=$'\e[2m'
    RESET=$'\e[0m'
else
    BOLD=""
    DIM=""
    RESET=""
fi

printf '%sProcedural geometric-shape sprites%s\n' "$BOLD" "$RESET"
printf '%sTriangles should touch cell edges without gaps or seams.%s\n' "$DIM" "$RESET"

printf '\n%sFilled corner triangles (U+25E2..U+25E5)%s\n' "$BOLD" "$RESET"
printf '  %s\n' $'\u25e2 \u25e3 \u25e4 \u25e5'
printf '  %s\n' $'\u25e2\u25e2 \u25e3\u25e3 \u25e4\u25e4 \u25e5\u25e5'

printf '\n%sOutline corner triangles (U+25F8..U+25FA, U+25FF)%s\n' "$BOLD" "$RESET"
printf '  %s\n' $'\u25f8 \u25f9 \u25fa \u25ff'
printf '  %s\n' $'\u25f8\u25f8 \u25f9\u25f9 \u25fa\u25fa \u25ff\u25ff'

printf '\n%sSquare mosaic%s\n' "$BOLD" "$RESET"
printf '  %s\n' $'\u25e4 \u25f8 \u25ff \u25e5'
printf '  %s\n' $'\u25f8\u25f9 \u25fa\u25ff'
printf '  %s\n' $'\u25e3 \u25fa \u25ff \u25e2'
