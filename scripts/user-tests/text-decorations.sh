#!/usr/bin/env bash
#
# Visual check for SGR text decorations in termux-enhanced.
#
# Prints every underline style supported by Ghostty (SGR 4:0..5), plain
# underline (SGR 4), double underline (SGR 21), overline (SGR 53), combinations
# with colours and with blank cells. Compare each row with its label.
#
# Usage:
#   ./scripts/user-tests/text-decorations.sh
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
    printf '  %-16s %s%s\n' "$1" "$2" "$RESET"
}

printf '%sText decorations (SGR 4:x, 53/55)%s\n' "$BOLD" "$RESET"
printf '%sEach label should sit above the same style applied to the sample text.%s\n' "$DIM" "$RESET"

section "Underline styles"
row "single (4)"     $'\e[4mSphinx of black quartz, judge my vow 0123456789\e[0m'
row "double (4:2)"   $'\e[4:2mSphinx of black quartz, judge my vow 0123456789\e[0m'
row "curly (4:3)"    $'\e[4:3mSphinx of black quartz, judge my vow 0123456789\e[0m'
row "dotted (4:4)"   $'\e[4:4mSphinx of black quartz, judge my vow 0123456789\e[0m'
row "dashed (4:5)"   $'\e[4:5mSphinx of black quartz, judge my vow 0123456789\e[0m'
row "none (4:0)"     $'\e[4:0mplain text after resetting the underline style\e[0m'

section "Legacy and overline"
row "double (21)"    $'\e[21mdouble underline requested with legacy SGR 21\e[0m'
row "overline (53)"  $'\e[53moverline across the whole row 0123456789\e[0m'
row "overline off"   $'\e[53moverline on\e[55m then off\e[0m'

section "Combinations"
row "bold + curly"   $'\e[1;4:3mbold curly underline in a bright colour\e[0m'
row "italic + dashed" $'\e[3;4:5mitalic dashed underline in a muted colour\e[0m'
row "strike + overline" $'\e[9;53mstrikethrough and overline together\e[0m'
row "all three"      $'\e[4:2;9;53mdouble underline, strike and overline\e[0m'
row "dim + dotted"   $'\e[2;4:4mdim dotted underline uses the dimmed ink colour\e[0m'
row "256 colour"     $'\e[38;5;214;4:3mamber text with a curly underline\e[0m'
row "truecolor"      $'\e[38;2;120;200;255;4:2msky blue text with a double underline\e[0m'

section "Blank cells keep decorations"
row "spaces + curly" $'\e[4:3m          spaces under a curly underline          \e[0m'
row "spaces + overline" $'\e[53m          spaces under an overline          \e[0m'

section "Mixed row"
printf '  %s%s%s\n' "$DIM" \
    'normal | underlined | double | curly | dotted | dashed | overline' "$RESET"
printf '  normal | \e[4munderlined\e[0m | \e[4:2mdouble\e[0m | \e[4:3mcurly\e[0m | \e[4:4mdotted\e[0m | \e[4:5mdashed\e[0m | \e[53moverline\e[0m\n'

printf '\n%sDone.%s\n' "$DIM" "$RESET"
