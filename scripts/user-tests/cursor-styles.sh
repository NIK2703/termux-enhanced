#!/usr/bin/env bash
#
# Visual check for the Ghostty-style cursor sprite geometry in termux-enhanced.
#
# Exercises DECSCUSR steady underline (4), bar (6), block (2) and the unfocused
# hollow block cursor. The bar is centred on the cell's left edge, the underline
# uses the same position as SGR 4 underlines, and losing window focus should turn
# the cursor into a hollow outline without inverting the text.
#
# Usage:
#   ./scripts/user-tests/cursor-styles.sh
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

# Restore the terminal cursor style on exit.
trap 'printf "\e[0 q"' EXIT

section() {
    printf '\n%s%s%s\n' "$BOLD" "$1" "$RESET"
    printf '%s%s%s\n' "$DIM" "------------------------------------------------------------" "$RESET"
}

printf '%sCursor sprite geometry (DECSCUSR)%s\n' "$BOLD" "$RESET"
printf '%sSteady styles: 2=block 4=underline 6=bar; 0 restores default.%s\n' \
    "$DIM" "$RESET"

section "Bar cursor (CSI 6 q)"
printf '\e[6 q'
printf '  |bar sits centred on the left cell edge, full cell height|\n'
printf '  %s-- the bar between two cells should straddle their boundary --%s\n' \
    "$DIM" "$RESET"
printf '  AAAAAAAAAAAAAAAAAAAA\n'
printf '  %sMove the cursor along the line; it should stay one thin vertical bar.%s\n' \
    "$DIM" "$RESET"

section "Underline cursor (CSI 4 q)"
printf '\e[4 q'
printf '  %sShould sit at the same height as the SGR 4 underline below.%s\n' \
    "$DIM" "$RESET"
printf '  \e[4munderlined text\e[0m  plain text\n'
printf '  %sUnderline on blank cells keeps the same row.%s\n' "$DIM" "$RESET"
printf '  \e[4m                   \e[0m\n'

section "Block cursor (CSI 2 q)"
printf '\e[2 q'
printf '  %sBlock fills the cell and inverts the glyph under it.%s\n' "$DIM" "$RESET"
printf '  ABCDEFGHIJ\n'

section "Unfocused hollow cursor"
printf '  %sSwitch focus away from the terminal window (focus another app).%s\n' \
    "$DIM" "$RESET"
printf '  %sThe block cursor becomes a hollow outline; the glyph stays readable.%s\n' \
    "$DIM" "$RESET"
printf '  %sFocus returns: the cursor goes back to the requested style.%s\n' \
    "$DIM" "$RESET"
printf '  short answer: yes\n'

printf '\n\e[0 q'
printf '%sDone. Cursor restored to the default style.%s\n' "$DIM" "$RESET"
