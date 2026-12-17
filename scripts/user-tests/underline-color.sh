#!/usr/bin/env bash
#
# Visual check for SGR 58/59 underline colours in termux-enhanced.
#
# Prints explicit underline colours (256-colour and truecolor), the SGR 59
# reset, fallback to the foreground colour, and every underline style with a
# coloured line. Compare each row with its label.
#
# Usage:
#   ./scripts/user-tests/underline-color.sh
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
    printf '  %-18s %s%s\n' "$1" "$2" "$RESET"
}

printf '%sUnderline colours (SGR 58/59)%s\n' "$BOLD" "$RESET"
printf '%sSGR 58 colours only the underline; text keeps its own colour.%s\n' "$DIM" "$RESET"

section "Explicit colours"
row "256 red"        $'\e[4;58;5;196mred underline under plain text 0123456789\e[0m'
row "256 green"      $'\e[4;58;5;46mgreen underline under plain text 0123456789\e[0m'
row "256 blue"       $'\e[4;58;5;21mblue underline, default foreground text\e[0m'
row "truecolor"      $'\e[4;58;2;255;107;107msalmon underline under plain text\e[0m'
row "truecolor blue" $'\e[1;4;58;2;80;160;255mbold text with a sky-blue underline\e[0m'
row "colon form"     $'\e[4;58:2::255:107:107mcolon-separated truecolor underline\e[0m'

section "SGR 59 reset"
row "reset"          $'\e[4;58;5;196mred underline\e[59m then foreground-coloured underline\e[0m'
row "style + reset"  $'\e[4:3;58;5;46mcurly green\e[59m then curly foreground\e[0m'

section "Underline styles with colour"
row "single"         $'\e[4;58;5;196msingle underline in red\e[0m'
row "double"         $'\e[4:2;58;2;255;215;0mdouble underline in gold\e[0m'
row "curly"          $'\e[4:3;58;2;80;250;123mcurly underline in green\e[0m'
row "dotted"         $'\e[4:4;58;2;189;147;249mdotted underline in violet\e[0m'
row "dashed"         $'\e[4:5;58;2;255;107;107mdashed underline in salmon\e[0m'

section "Interaction with other attributes"
row "dim"            $'\e[2;4;58;2;255;107;107mdimmed text and dimmed salmon underline\e[0m'
row "bold + palette" $'\e[1;4;58;5;1mbold text brightens, palette-1 underline does not\e[0m'
row "inverse"        $'\e[7;4;58;2;80;250;123minverse video; underline stays green\e[0m'
row "bg + fg + ul"   $'\e[48;5;236;38;5;255;4;58;5;214mwhite on dark grey, amber underline\e[0m'
row "strike + overline" $'\e[9;53;58;5;196mcoloured underline only; strike/overline keep fg\e[0m'
row "spaces"         $'\e[4;58;5;196m          coloured underline under blank cells          \e[0m'
row "no underline"   $'\e[58;5;196mSGR 58 without SGR 4 draws no underline\e[0m'

section "Mixed row"
printf '  %s%s%s\n' "$DIM" \
    'normal | red | green curly | gold double | reset' "$RESET"
printf '  normal | \e[4;58;5;196mred\e[0m | \e[4:3;58;2;80;250;123mgreen curly\e[0m | \e[4:2;58;2;255;215;0mgold double\e[0m | \e[4;58;5;196mred\e[59mfg\e[0m\n'

printf '\n%sDone.%s\n' "$DIM" "$RESET"
