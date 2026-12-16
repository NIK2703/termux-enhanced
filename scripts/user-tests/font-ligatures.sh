#!/usr/bin/env bash
#
# Visual check for programming-font ligatures in termux-enhanced.
#
# Prints the common ligature sequences of coding fonts (Fira Code, JetBrains
# Mono, Cascadia Code, Iosevka, ...) so their shaped glyphs can be compared
# against the literal characters. Requires ~/.termux/font.ttf to be one of
# those fonts (apply it from Terminal > Font or copy it manually).
#
# Usage:
#   ./scripts/user-tests/font-ligatures.sh
#
# Each row shows the source sequence on the left and, after the separator,
# the same sequence again inside a typical expression.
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
    printf '  %-4s  %s\n' "$1" "$2"
}

printf '%sFont ligatures%s\n' "$BOLD" "$RESET"
printf '%sIf the left and right columns look identical, the active font has no\n' "$DIM"
printf 'ligature for that pair (or the font is not a ligature-capable one).%s\n' "$RESET"

section "Arrows"
row "->"  "fn parse() -> Result<(), Error> {"
row "<-"  "value <- read_line()"
row "->>" "stream ->>> sink"
row "<<-" "<<- EOF"
row "<->" "a <-> b"
row "<-->" "width <--> height"
row "=>"  "match x => x + 1"
row "<="  "if (a <= b) { max = b }"
row ">="  "if (a >= b) { max = a }"
row "<=>" "cmp(a, b) <=> 0"
row "==>" "input ==> transform"
row "<==" "output <== transform"
row "|>"  "data |> map(f) |> filter(g)"
row "<|"  "f <| g <| x"
row "|=>" "case x |=> x"

section "Comparisons and equality"
row "="   "let x = 1"
row "=="  "if (a == b) return true"
row "===" "if (a === b) return true"
row "!="  "if (a != b) return true"
row "!==" "if (a !== b) return true"
row "=/=" "if (a =/= b) return true"
row "=~"  "if (line =~ /pattern/) { match() }"
row "!~"  "if (line !~ /pattern/) { skip() }"
row "~="  "approx =~ exact"
row "?="  "value ?= fallback"
row "?."  "user?.profile?.name"

section "Logic and bitwise"
row "&&"  "if (a && b && c) run()"
row "||"  "if (a || b || c) run()"
row "&&&" "a &&& b &&& c"
row "|||" "a ||| b ||| c"
row "~~"  "~~x"
row "~~>" "a ~~> b"
row "~>"  "source ~> sink"
row "<~"  "sink <~ source"

section "Math"
row "++"  "i++"
row "--"  "i--"
row "**"  "x ** 2"
row "***" "x *** y"
row "/*"  "/* block comment */"
row "*/"  "/* block comment */"
row "//"  "// line comment"
row "///" "/// doc comment"
row "<*"  "a <* b"
row "<*>" "f <*> g <*> x"
row "<$>" "show <$> value"
row "<$"  "$ <$ value"
row "$>"  "value $> render"

section "Brackets, dots and punctuation"
row ".."  "range(0..10)"
row "..." "range(0...10)"
row "...." "dots...."
row "::"  "std::vector<int>"
row ":::" "a ::: b"
row ";;"  "a ;; b"
row ";;;" "a ;;; b"
row "??"  "value ?? default"
row "???" "what ???"
row "!!"  "alert!!"
row "!!!" "alert!!!"
row "?!"  "surprise?!"
row "!?"  "surprise!?"
row "###" "### heading"
row "<!--" "<!-- html comment"
row "-->" "<!-- html comment -->"
row "</"  "</div>"
row "/>"  "<br />"
row "</>" "fragment </>"
row "__"  "dunder_name"
row "___" "separator ___"
row "|="  "flags |= MASK"
row "_|_" "bottom _|_"
row "<>"  "a <> b"
row "<->" "a <-> b"
row "\\\\" "path\\\\to\\\\file"

section "Mixed expressions"
printf '  %s\n' 'fn main() -> i32 {'
printf '  %s\n' '    let total: i32 = (1..=10).filter(|n| n % 2 == 0).sum();'
printf '  %s\n' '    if total >= 30 && total != 42 { println!("=> {}", total); }'
printf '  %s\n' '    total'
printf '  %s\n' '}'
printf '  %s\n' '// state |> update ==> render --> view'
printf '  %s\n' 'const pick = items?.find(x => x?.id === target?.id) ?? null;'
printf '  %s\n' 'if (a === b !== c) { result = a <=> b <|> c; }'

printf '\n%sTip:%s move the cursor onto a ligature: the run is split under the\n' "$DIM" "$RESET"
printf 'cursor, so the ligature should expand back into separate characters.\n'
