#!/usr/bin/env bash
#
# Visual check for the procedural Powerline separators in termux-enhanced.
#
# The geometric Powerline and Powerline Extra symbols (U+E0B0..U+E0BF and the
# U+E0D2/U+E0D4 dividers) are drawn by the renderer itself, following Ghostty
# font/sprite/draw/powerline.zig, instead of coming from the selected font.
#
# Usage:
#   ./scripts/user-tests/powerline.sh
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

section() {
    printf '\n%s%s%s\n' "$BOLD" "$1" "$RESET"
    printf '%s%s%s\n' "$DIM" "------------------------------------------------------------" "$RESET"
}

row() {
    printf '  %-12s %s%s\n' "$1" "$2" "$RESET"
}

printf '%sPowerline separators (U+E0B0..U+E0BF, U+E0D2/U+E0D4)%s\n' "$BOLD" "$RESET"
printf '%sEvery glyph should fill its cell without a seam or a missing box.%s\n' "$DIM" "$RESET"

section "Solid triangles and half blocks"
row "E0B0 / E0B2" $'\ue0b0\ue0b2 \ue0b0\ue0b2 \ue0b0\ue0b2'
row "E0B8 / E0BA" $'\ue0b8\ue0ba \ue0b8\ue0ba \ue0b8\ue0ba'
row "E0BC / E0BE" $'\ue0bc\ue0be \ue0bc\ue0be \ue0bc\ue0be'

section "Thin chevrons"
row "E0B1 / E0B3" $'\ue0b1\ue0b3 \ue0b1\ue0b3 \ue0b1\ue0b3'

section "Rounded corners"
row "E0B4 / E0B6" $'\ue0b4\ue0b6 \ue0b4\ue0b6 \ue0b4\ue0b6'
row "E0B5 / E0B7" $'\ue0b5\ue0b7 \ue0b5\ue0b7 \ue0b5\ue0b7'

section "Diagonals"
row "E0B9 / E0BF" $'\ue0b9\ue0bf \ue0b9\ue0bf \ue0b9\ue0bf'
row "E0BB / E0BD" $'\ue0bb\ue0bd \ue0bb\ue0bd \ue0bb\ue0bd'

section "Dividers"
row "E0D2 / E0D4" $'\ue0d2\ue0d4 \ue0d2\ue0d4 \ue0d2\ue0d4'

section "Sample prompt"
printf '  \e[44m ~/dev \e[0m\e[36m\ue0b0\e[0m'
printf '\e[46m\e[30m project \e[0m\e[36m\ue0b0\e[0m'
printf ' \e[32m\ue0b1\e[0m main \n'

section "Theme separator with a divider"
printf '  \e[41m one \e[0m\e[31m\ue0b0\e[0m'
printf '\e[41m two \e[0m\e[31m\ue0b0\e[0m'
printf '\e[45m\ue0d2\e[0m\e[41m three \e[0m\e[31m\ue0b0\e[0m\n'
