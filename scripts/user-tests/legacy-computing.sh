#!/usr/bin/env bash
#
# Visual check for the ported Symbols for Legacy Computing sprites (U+1FB00..U+1FBFF)
# in termux-enhanced. These are supplementary-plane code points drawn procedurally by
# the renderer following Ghostty symbols_for_legacy_computing.zig:
#   U+1FB00..U+1FB3B  block sextants
#   U+1FB3C..U+1FB67  smooth mosaics
#   U+1FB68..U+1FB6F  triangular quarter blocks (and their inverses)
#   U+1FB70..U+1FB7B  vertical and horizontal one-eighth blocks
#   U+1FB7C..U+1FB97  subdivided blocks, shades and checkerboards
#   U+1FB98..U+1FB9F  diagonal fills and edge/corner triangles
#   U+1FBA0..U+1FBAF  corner diagonals and heavy/light cross
#   U+1FBBD..U+1FBBF  inverted diagonal shapes
#   U+1FBCE..U+1FBEF  left blocks, cell diagonals and quarter circles
#
# Usage:
#   ./scripts/user-tests/legacy-computing.sh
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

emit_range() {
    local cp esc ch i=0 per_row=$3
    for ((cp = $1; cp <= $2; cp++)); do
        printf -v esc '\\U%08x' "$cp"
        printf -v ch '%b' "$esc"
        printf '%s' "$ch"
        i=$((i + 1))
        if ((i % per_row == 0)); then
            printf '\n'
        else
            printf ' '
        fi
    done
    if ((i % per_row != 0)); then
        printf '\n'
    fi
}

printf '%sSymbols for Legacy Computing sprites%s\n' "$BOLD" "$RESET"
printf '%sSextants should fill exact thirds/halves; blocks should touch cell edges.%s\n' "$DIM" "$RESET"

printf '\n%sBlock sextants (U+1FB00..U+1FB3B)%s\n' "$BOLD" "$RESET"
emit_range 0x1FB00 0x1FB3B 16

printf '\n%sSmooth mosaics (U+1FB3C..U+1FB67)%s\n' "$BOLD" "$RESET"
emit_range 0x1FB3C 0x1FB67 16

printf '\n%sTriangular quarter blocks (U+1FB68..U+1FB6F)%s\n' "$BOLD" "$RESET"
emit_range 0x1FB68 0x1FB6F 8
printf '%sInverted 68..6B, filled 6C..6F%s\n' "$DIM" "$RESET"

printf '\n%sVertical one-eighth blocks (U+1FB70..U+1FB75)%s\n' "$BOLD" "$RESET"
emit_range 0x1FB70 0x1FB75 6

printf '\n%sHorizontal one-eighth blocks (U+1FB76..U+1FB7B)%s\n' "$BOLD" "$RESET"
emit_range 0x1FB76 0x1FB7B 6

printf '\n%sSubdivided blocks and checkerboards (U+1FB7C..U+1FB97)%s\n' "$BOLD" "$RESET"
emit_range 0x1FB7C 0x1FB97 16

printf '\n%sDiagonal fills and triangles (U+1FB98..U+1FB9F)%s\n' "$BOLD" "$RESET"
emit_range 0x1FB98 0x1FB9F 8

printf '\n%sCorner diagonals and cross (U+1FBA0..U+1FBAF)%s\n' "$BOLD" "$RESET"
emit_range 0x1FBA0 0x1FBAF 16

printf '\n%sInverted diagonal shapes (U+1FBBD..U+1FBBF)%s\n' "$BOLD" "$RESET"
emit_range 0x1FBBD 0x1FBBF 3

printf '\n%sLeft blocks and cell diagonals (U+1FBCE..U+1FBDF)%s\n' "$BOLD" "$RESET"
emit_range 0x1FBCE 0x1FBCF 2
emit_range 0x1FBD0 0x1FBDF 16

printf '\n%sQuarter circles and small blocks (U+1FBE0..U+1FBEF)%s\n' "$BOLD" "$RESET"
emit_range 0x1FBE0 0x1FBEF 16

printf '\n%sSextant mosaic%s\n' "$BOLD" "$RESET"
emit_range 0x1FB0C 0x1FB17 12
emit_range 0x1FB1C 0x1FB27 12
