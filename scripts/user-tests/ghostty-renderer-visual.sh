#!/usr/bin/env bash
#
# Visual protocol for the Ghostty -> Canvas renderer (S2/S4 parity checks).
#
# Prints the character classes required by docs/GHOSTTY_NATIVE_ANDROID_PLAN.md
# §3.3.4/§3.3.5 so the Canvas baseline and the native scene can be compared on
# the same terminal, font set and layout. See docs/GHOSTTY_PROGRESS.md for the
# checklist that accompanies this script.
#
# Usage:
#   ./scripts/user-tests/ghostty-renderer-visual.sh
#   ./scripts/user-tests/ghostty-renderer-visual.sh --auto   # no pause
#
set -euo pipefail

PAUSE=1
if [ "${1:-}" = "--auto" ]; then
    PAUSE=0
fi

if [ -t 1 ]; then
    BOLD=$'\e[1m'
    DIM=$'\e[2m'
    RESET=$'\e[0m'
else
    BOLD=""
    DIM=""
    RESET=""
fi

wait_key() {
    if [ "$PAUSE" -eq 1 ] && [ -t 0 ]; then
        printf '\n%s[Enter: next section]%s' "$DIM" "$RESET"
        read -r _
    fi
}

section() {
    printf '\n%s%s%s\n' "$BOLD" "$1" "$RESET"
    printf '%s%s%s\n' "$DIM" "------------------------------------------------------------" "$RESET"
}

printf '%sGhostty -> Canvas visual protocol%s\n' "$BOLD" "$RESET"
printf '%sCompare every section between the Canvas baseline and the native\n' "$DIM"
printf 'renderer at the same text size, font set and grid mode.%s\n' "$RESET"

section "1. ASCII, styles and decorations"
printf 'ABCDEFGHIJKLMNOPQRSTUVWXYZ\n'
printf 'abcdefghijklmnopqrstuvwxyz\n'
printf '0123456789 !"#$%%&'"'"'()*+,-./:;<=>?@[\\]^_`{|}~\n'
printf '%sBold%s %sItalic%s %sUnderline%s %sStrike%s %sReverse%s\n' \
    "$BOLD" "$RESET" \
    $'\e[3m' "$RESET" \
    $'\e[4m' "$RESET" \
    $'\e[9m' "$RESET" \
    $'\e[7m' "$RESET"
printf 'Box: ┌──────┬──────┐  ╭──────╮  ▁▂▃▄▅▆▇█\n'
printf '     │      │      │  ╰──────╯  ⣿⣶⣤⣀ ⠁⠃⠇⠏⠟⠿\n'
printf '     └──────┴──────┘\n'
wait_key

section "2. Cyrillic and Latin diacritics"
printf 'АБВГДЕЁЖЗИЙКЛМНОПРСТУФХЦЧШЩЪЫЬЭЮЯ\n'
printf 'абвгдеёжзийклмнопрстуфхцчшщъыьэюя\n'
printf 'ЂђЈјЉљЊњЋћЏџ ЀѐЍѝ\n'
printf 'ŁłŃńŚśŹźŻż ČčŠšŽž ĄąĘę\n'
wait_key

section "3. CJK and fullwidth punctuation"
printf '日本語のテキスト ひらがな カタカナ\n'
printf '中文测试 漢字 한국어 테스트\n'
printf '全角：，。！？「」『』（）【】\n'
printf 'Mixed ASCII + 日本語 + 한국어 + 123\n'
wait_key

section "4. Emoji: color, ZWJ and modifiers"
printf '😀 😃 😄 😁 😆 😅 😂 🙂 🙃 😉 😊 😍 🥳 🤖 👨‍👩‍👧‍👦\n'
printf '👍 👍🏽 👍🏿 👩‍💻 🧑‍🚀 🏳️‍🌈 ❤️ 🔥 ✅ ❌ ⭐\n'
printf '🇺🇸 🇯🇵 🇷🇺 🇩🇪 (flags are two regional indicators)\n'
wait_key

section "5. Nerd Font glyphs (need a Nerd-capable user font)"
printf '\uf000 \uf001 \uf002 \uf003 \uf004 \uf005 \uf006 \uf007\n'
printf '\uf013 \uf015 \uf017 \uf019 \uf01b \uf01d \uf01e \uf021\n'
printf '\ue0b0 \ue0b1 \ue0b2 \ue0b3 \ue0b4 \ue0b5 \ue0b6 \ue0b7\n'
printf '\ue0a0 \ue0a1 \ue0a2 \ue0a3 \ue0b8 \ue0b9 \ue0ba \ue0bb\n'
printf '%sWithout a Nerd-capable font these should be uniform missing\n' "$DIM"
printf 'glyphs, never clipped or overlapping.%s\n' "$RESET"
wait_key

section "6. Missing glyphs and control-width cases"
printf 'Unassigned: \u0378 \u0379 \u2fe0 \u10fffd\n'
printf 'Private use: \ue123 \uf8ff \U000f1234\n'
printf 'Combining: e\u0301 a\u0308 n\u0303 o\u0302 u\u0308\n'
printf 'Zero width: A\u200bB A\u200cC A\u200dD A\ufe0eE\n'
printf '%sMissing glyphs must stay one cell wide and not corrupt\n' "$DIM"
printf 'neighbouring cells.%s\n' "$RESET"
wait_key

section "7. Shaping: Arabic, Devanagari, ligatures"
printf 'Arabic: مرحبا بالعالم  لا إله إلا الله\n'
printf 'Devanagari: नमस्ते दुनिया हिन्दी\n'
printf 'Ligatures: -> <- => <= == != === !== |> <| www\n'
printf 'Cyrillic bold/italic: %sПривет%s %sмир%s\n' "$BOLD" "$RESET" $'\e[3m' "$RESET"
wait_key

section "8. Stretched grid and fractional pitch"
printf 'Column ruler (every 10th cell marked):\n'
printf '0123456789012345678901234567890123456789012345678901234567890123456789\n'
printf '|.........|.........|.........|.........|.........|.........|.........\n'
printf 'M%sM%sM%sM%sM%sM%sM%sM%sM%sM%sM%sM%sM%sM%sM%sM%sM%sM%sM%sM\n' \
    "" "" "" "" "" "" "" "" "" "" "" "" "" "" "" "" "" "" "" ""
printf '%sSet a fractional fontWidth (for example 9.6 px) and/or the stretched\n' "$DIM"
printf 'grid mode: column pitch and baseline must stay steady on resize and\n'
printf 'font-size change; glyphs keep their natural width.%s\n' "$RESET"

printf '\n%sProtocol complete.%s\n' "$BOLD" "$RESET"
