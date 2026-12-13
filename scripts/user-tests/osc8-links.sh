#!/usr/bin/env bash
#
# Manual OSC 8 hyperlink exercise for termux-enhanced.
#
# This script only prints terminal output. It never opens a URL by itself.
# The user taps the underlined text in the Termux terminal. Live-screen links
# must show the "Open link?" dialog; links scrolled into the transcript must
# open directly. See docs/OSC8_USER_TESTING.md for the full test plan.
#
# Usage:
#   ./scripts/user-tests/osc8-links.sh            # pause after every case
#   ./scripts/user-tests/osc8-links.sh --auto     # print all cases without pausing
#   ./scripts/user-tests/osc8-links.sh --case 4   # run one numbered case
#
set -euo pipefail

PAUSE=1
ONLY_CASE=""

usage() {
    cat <<'EOF'
Usage: osc8-links.sh [--auto] [--case N]

  --auto      Print all cases without waiting for Enter.
  --case N    Run only case N (1-14).
  -h, --help  Show this help.

Before running, enable "Open URLs on tap" in Termux settings, otherwise
tapping a link will only show the soft keyboard.
EOF
}

while [ "$#" -gt 0 ]; do
    case "$1" in
        --auto)
            PAUSE=0
            ;;
        --case)
            if [ "$#" -lt 2 ]; then
                echo "--case needs a number" >&2
                exit 2
            fi
            ONLY_CASE="$2"
            shift
            ;;
        -h|--help)
            usage
            exit 0
            ;;
        *)
            echo "Unknown argument: $1" >&2
            usage >&2
            exit 2
            ;;
    esac
    shift
done

if [ ! -t 1 ]; then
    echo "Run this script inside an interactive Termux terminal." >&2
    exit 1
fi

# OSC 8 ; params ; URI ST text OSC 8 ; ; ST
link_st() {
    printf '\033]8;;%s\033\\%s\033]8;;\033\\' "$1" "$2"
}

# Number of terminal rows, with a conservative fallback for non-tput systems.
terminal_rows() {
    local rows=""
    if command -v tput >/dev/null 2>&1; then
        rows=$(tput lines 2>/dev/null || true)
    fi
    case "$rows" in
        ''|*[!0-9]*) rows=40 ;;
    esac
    printf '%s' "$rows"
}

# Same, but terminated with BEL. Both forms must be accepted.
link_bel() {
    printf '\033]8;;%s\a%s\033]8;;\a' "$1" "$2"
}

pause() {
    if [ "$PAUSE" -eq 1 ]; then
        printf '\n  Tap the underlined text, inspect the dialog, then press Enter... '
        IFS= read -r _ || exit 0
        printf '\n'
    else
        printf '\n'
    fi
}

case_enabled() {
    [ -z "$ONLY_CASE" ] || [ "$ONLY_CASE" = "$1" ]
}

header() {
    printf '\n\033[1m[%s/14] %s\033[0m\n' "$1" "$2"
}

note() {
    printf '  %s\n' "$1"
}

printf '\033[1mOSC 8 hyperlink manual test\033[0m\n'
printf 'Terminal: TERM=%s\n' "${TERM:-unknown}"
printf 'Columns: '
if command -v tput >/dev/null 2>&1; then
    tput cols 2>/dev/null || printf 'unknown'
else
    printf 'unknown'
fi
printf '\n'
printf 'If taps only show the keyboard, enable "Open URLs on tap" in\n'
printf 'Termux settings and start a new terminal session.\n'
printf 'Tap only the underlined LINK text. Reference target lines are marked\n'
printf '"do not tap this line" because the regex fallback could also open them.\n'

if case_enabled 1; then
    header 1 "Basic HTTPS, ST terminator"
    note "Reference target (do not tap this line): hxxps://example[.]com/osc8/basic"
    printf '  LINK: '
    link_st "https://example.com/osc8/basic" "basic https link"
    printf '\n'
    pause
fi

if case_enabled 2; then
    header 2 "Basic HTTPS, BEL terminator"
    note "Reference target (do not tap this line): hxxps://example[.]com/osc8/bel"
    printf '  LINK: '
    link_bel "https://example.com/osc8/bel" "BEL-terminated link"
    printf '\n'
    pause
fi

if case_enabled 3; then
    header 3 "Label with spaces and an encoded path"
    note "Reference target (do not tap this line): hxxps://example[.]com/a%20b/c?q=hello%20world&x=1#frag"
    printf '  LINK: '
    link_st "https://example.com/a%20b/c?q=hello%20world&x=1#frag" \
        "link with spaces and encoded path"
    printf '\n'
    pause
fi

if case_enabled 4; then
    header 4 "Cyrillic label and Unicode path"
    note "Reference target (do not tap this line): hxxps://example[.]com/кириллица"
    printf '  LINK: '
    link_st "https://example.com/кириллица" \
        "ссылка с кириллицей и пробелами"
    printf '\n'
    pause
fi

if case_enabled 5; then
    header 5 "Wide characters and emoji"
    note "Reference target (do not tap this line): hxxps://example[.]com/wide"
    printf '  LINK: '
    link_st "https://example.com/wide" "🚀 wide 終 emoji link"
    printf '\n'
    note "Tap both halves of the wide characters and the emoji."
    pause
fi

if case_enabled 6; then
    header 6 "Link text wrapped over several rows"
    note "Reference target (do not tap this line): hxxps://example[.]com/wrapped"
    printf '  LINK: '
    link_st "https://example.com/wrapped" \
        "this deliberately long label wraps across more than one terminal row and every visual row must belong to the same link"
    printf '\n'
    note "Tap the first, middle and last visual row of the link."
    pause
fi

if case_enabled 7; then
    header 7 "Two adjacent links on one line"
    note "Expected targets: hxxps://example[.]com/first and hxxps://example[.]com/second"
    printf '  LINKS: '
    link_st "https://example.com/first" "first link"
    printf ' | '
    link_st "https://example.com/second" "second link"
    printf '\n'
    note "Each target must be reported separately."
    pause
fi

if case_enabled 8; then
    header 8 "Closed link must not bleed"
    note "Expected: only 'closed link' opens hxxps://example[.]com/closed"
    printf '  LINK: '
    link_st "https://example.com/closed" "closed link"
    printf ' plain text after the close sequence must not be a link\n'
    note "Tap the plain text: no Open link dialog should appear."
    pause
fi

if case_enabled 9; then
    header 9 "Plain URL fallback (not OSC 8)"
    note "Expected: the old regex path still opens https://example.com/regex-fallback"
    printf '  PLAIN: https://example.com/regex-fallback\n'
    note "This is a regression check for the pre-OSC-8 URL detection."
    pause
fi

if case_enabled 10; then
    header 10 "mailto scheme"
    note "Reference target (do not tap this line): mailto:test@example[.]com"
    printf '  LINK: '
    link_st "mailto:test@example.com" "mailto link"
    printf '\n'
    pause
fi

if case_enabled 11; then
    header 11 "Unsafe file scheme"
    note "Expected: the 'Open link?' dialog appears. Pressing Open shows"
    note "'This link type is not allowed'; no file handler is started."
    printf '  LINK: '
    link_st "file:///etc/passwd" "file scheme link"
    printf '\n'
    pause
fi

if case_enabled 12; then
    header 12 "Unsafe javascript scheme"
    note "Expected: the 'Open link?' dialog appears. Pressing Open shows"
    note "'This link type is not allowed'; no script or browser is started."
    printf '  LINK: '
    link_st "javascript:alert(1)" "javascript scheme link"
    printf '\n'
    pause
fi

if case_enabled 13; then
    header 13 "Link in scrollback"
    note "Reference target (do not tap this line): hxxps://example[.]com/scrollback"
    printf '  LINK AT TOP: '
    link_st "https://example.com/scrollback" "scrollback link"
    printf '\n'
    # Enough filler to push the link above the top row on any terminal height.
    filler_rows=$(( $(terminal_rows) + 20 ))
    for i in $(seq 1 "$filler_rows"); do
        printf '  filler line %02d - scroll up to the first line\n' "$i"
    done
    note "Scroll up until the link is visible, tap it, then return to the bottom."
    note "The link is in scrollback, so it must open without the dialog."
    pause
fi

if case_enabled 14; then
    header 14 "Fling alignment"
    note "Reference target (do not tap this line): hxxps://example[.]com/fling"
    printf '  LINK AT TOP: '
    link_st "https://example.com/fling" "fling alignment link"
    printf '\n'
    # Two screens of filler keep the link in scrollback while leaving room to fling.
    filler_rows=$(( $(terminal_rows) * 2 ))
    for i in $(seq 1 "$filler_rows"); do
        printf '  fling filler %02d\n' "$i"
    done
    note "Fling upward and tap the link while it is visible."
    note "The underline and the tap target must move together."
    pause
fi

printf '\nDone. Record results in the table from docs/OSC8_USER_TESTING.md.\n'
