#!/usr/bin/env bash
#
# Visual check for the procedural branch drawing characters in termux-enhanced.
#
# U+F5D0..U+F60D (the Kitty/nerd-font git graph set) are drawn by the renderer
# itself, following Ghostty font/sprite/draw/branch.zig, instead of coming from
# the selected font. Lines should join the box-drawing glyphs and branch nodes
# should sit exactly on the line intersections.
#
# Usage:
#   ./scripts/user-tests/branch-drawing.sh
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
    printf '  %-14s %s%s\n' "$1" "$2" "$RESET"
}

# Print U+F5D0..U+F60D as four rows of sixteen, matching Ghostty's reference.
print_all() {
    local cp esc ch i=0
    for ((cp = 0xF5D0; cp <= 0xF60D; cp++)); do
        printf -v esc '\\U%08x' "$cp"
        printf -v ch '%b' "$esc"
        printf '%s' "$ch"
        i=$((i + 1))
        if ((i % 16 == 0)); then
            printf '\n'
        else
            printf ' '
        fi
    done
}

printf '%sBranch drawing characters (U+F5D0..U+F60D)%s\n' "$BOLD" "$RESET"
printf '%sEvery line and node should be crisp, aligned, and free of a fallback box.%s\n' "$DIM" "$RESET"

section "Full set"
print_all

section "Lines, fading lines and arcs (F5D0..F5D9)"
row "lines" $'\uf5d0 \uf5d1 \uf5d0 \uf5d1 \uf5d0 \uf5d1'
row "fading" $'\uf5d2 \uf5d3 \uf5d4 \uf5d5 \uf5d2 \uf5d3'
row "arcs" $'\uf5d6\uf5d1 \uf5d7\uf5d1 \uf5d8 \uf5d9 \uf5d8\uf5d1 \uf5d9\uf5d1'

section "Line and arc combinations (F5DA..F5ED)"
row "vertical" $'\uf5da \uf5db \uf5dc \uf5dd \uf5de \uf5df'
row "horizontal" $'\uf5e0\uf5d0 \uf5e1\uf5d0 \uf5e2\uf5d0 \uf5e3\uf5d0 \uf5e4\uf5d0 \uf5e5\uf5d0'
row "branches" $'\uf5e6 \uf5e7 \uf5e8\uf5d0 \uf5e9\uf5d0 \uf5ea \uf5eb'
row "crossing" $'\uf5ec\uf5d0 \uf5ed\uf5d0 \uf5e6 \uf5e7'

section "Nodes (F5EE..F60D)"
row "center" $'\uf5ee \uf5ef'
row "single" $'\uf5f0\uf5d0 \uf5f1\uf5d0 \uf5f2\uf5d0 \uf5f3\uf5d0 \uf5f4\uf5d0 \uf5f5\uf5d0'
row "vertical" $'\uf5d1\uf5f6 \uf5d1\uf5f7 \uf5d1\uf5f8 \uf5d1\uf5f9 \uf5d1\uf5fa \uf5d1\uf5fb'
row "corners" $'\uf5fc \uf5fd \uf5fe \uf5ff \uf600 \uf601 \uf602 \uf603'
row "t-junction" $'\uf604 \uf605 \uf606 \uf607 \uf608 \uf609 \uf60a \uf60b'
row "full" $'\uf60c \uf60d'

section "Sample git graph"
printf '  \e[36m\uf5d1\e[0m \e[32m\uf5fa\e[0m \e[36m\uf5d1\e[0m  main\n'
printf '  \e[36m\uf5d1\e[0m \e[36m\uf5d1\e[0m \e[32m\uf5db\uf5d0\uf5d0\uf5f1\e[0m feature\n'
printf '  \e[32m\uf5d8\uf5d0\uf5d0\uf5f0\e[0m \e[36m\uf5d1\e[0m\n'
printf '  \e[36m\uf5d1\e[0m \e[36m\uf5d1\e[0m\n'
printf '  \e[36m\uf5d9\uf5d0\uf5d0\uf5fa\e[0m\n'
