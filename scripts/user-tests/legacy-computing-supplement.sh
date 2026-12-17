#!/usr/bin/env bash
#
# Visual check for the ported Symbols for Legacy Computing Supplement sprites
# (U+1CC00..U+1CEBF) in termux-enhanced. These are supplementary-plane code points drawn
# procedurally by the renderer following Ghostty symbols_for_legacy_computing_supplement.zig:
#   U+1CC1B..U+1CC1E  box-drawing half stubs
#   U+1CC21..U+1CC2F  separated block quadrants
#   U+1CC30..U+1CC3F  twelfth and quarter circle pieces
#   U+1CD00..U+1CDE5  octants
#   U+1CE00..U+1CE01  split white circles
#   U+1CE0B..U+1CE0C  half white ellipses
#   U+1CE16..U+1CE19  vertical box-drawing half stubs
#   U+1CE51..U+1CE8F  separated block sextants
#   U+1CE90..U+1CEAF  sixteenth and quarter-combo blocks
#
# The other code points in the block are not drawn by Ghostty and stay on the font.
#
# Usage:
#   ./scripts/user-tests/legacy-computing-supplement.sh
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

printf '%sSymbols for Legacy Computing Supplement sprites%s\n' "$BOLD" "$RESET"
printf '%sBlocks should touch cell edges; separated pieces should keep an even gap.%s\n' "$DIM" "$RESET"

printf '\n%sBox-drawing half stubs (U+1CC1B..U+1CC1E)%s\n' "$BOLD" "$RESET"
emit_range 0x1CC1B 0x1CC1E 4

printf '\n%sSeparated block quadrants (U+1CC21..U+1CC2F)%s\n' "$BOLD" "$RESET"
emit_range 0x1CC21 0x1CC2F 15

printf '\n%sTwelfth and quarter circle pieces (U+1CC30..U+1CC3F)%s\n' "$BOLD" "$RESET"
emit_range 0x1CC30 0x1CC3F 4

printf '\n%sOctants (U+1CD00..U+1CDE5)%s\n' "$BOLD" "$RESET"
emit_range 0x1CD00 0x1CDE5 16

printf '\n%sSplit white circles (U+1CE00..U+1CE01)%s\n' "$BOLD" "$RESET"
emit_range 0x1CE00 0x1CE01 2

printf '\n%sHalf white ellipses (U+1CE0B..U+1CE0C)%s\n' "$BOLD" "$RESET"
emit_range 0x1CE0B 0x1CE0C 2

printf '\n%sVertical box-drawing half stubs (U+1CE16..U+1CE19)%s\n' "$BOLD" "$RESET"
emit_range 0x1CE16 0x1CE19 4

printf '\n%sSeparated block sextants (U+1CE51..U+1CE8F)%s\n' "$BOLD" "$RESET"
emit_range 0x1CE51 0x1CE8F 16

printf '\n%sSixteenth and quarter-combo blocks (U+1CE90..U+1CEAF)%s\n' "$BOLD" "$RESET"
emit_range 0x1CE90 0x1CEAF 16
