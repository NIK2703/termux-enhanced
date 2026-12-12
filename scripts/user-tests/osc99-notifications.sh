#!/usr/bin/env bash
#
# Manual OSC 99 desktop notification exercise for termux-enhanced.
#
# This script only prints OSC 99 sequences. The user watches Android
# notifications, taps cards, uses the Reply action, and switches the app to
# the background where a case asks for it. See docs/OSC99_USER_TESTING.md.
#
# Usage:
#   ./scripts/user-tests/osc99-notifications.sh            # pause after every case
#   ./scripts/user-tests/osc99-notifications.sh --auto     # non-interactive cases only
#   ./scripts/user-tests/osc99-notifications.sh --case 9   # one numbered case
#   ./scripts/user-tests/osc99-notifications.sh --hold     # one card updated until Ctrl-C
#
set -euo pipefail

PAUSE=1
ONLY_CASE=""
HOLD=0
TOTAL_CASES=19
STTY_SAVED=""
CAPTURED=""

usage() {
    cat <<'EOF'
Usage: osc99-notifications.sh [--auto] [--case N] [--hold]

  --auto      Do not wait for Enter between cases. Cases that need a tap,
              inline reply or a backgrounded app are skipped.
  --case N    Run only case N (1-19).
  --hold      Keep one OSC 99 card alive and update its body every 3 seconds.
              Use this while switching sessions or backgrounding Termux.
  -h, --help  Show this help.

The notification channel is "Termux OSC 99". On Android 8+ its importance
decides sound; the per-notification s=silent request cannot override it.

Interactive cases:
   9  tap a card with a=report; the script checks the exact OSC 99 reply
  10  tap two cards without a=report; the script checks that no reply arrives
  14  background Termux; occasion-gated cards are sent after 6 seconds
  18  use the notification Reply action; the script reads the text from the pty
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
        --hold)
            HOLD=1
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

if [ -n "$ONLY_CASE" ]; then
    case "$ONLY_CASE" in
        *[!0-9]*)
            echo "--case must be a number from 1 to $TOTAL_CASES" >&2
            exit 2
            ;;
    esac
    if [ "$ONLY_CASE" -lt 1 ] || [ "$ONLY_CASE" -gt "$TOTAL_CASES" ]; then
        echo "--case must be from 1 to $TOTAL_CASES" >&2
        exit 2
    fi
fi

if [ ! -t 0 ] || [ ! -t 1 ]; then
    echo "Run this script inside an interactive Termux terminal." >&2
    exit 1
fi

if ! command -v base64 >/dev/null 2>&1; then
    echo "base64 is required to encode OSC 99 values." >&2
    exit 1
fi

if ! command -v od >/dev/null 2>&1; then
    echo "od is required to show report bytes." >&2
    exit 1
fi

b64() {
    printf '%s' "$1" | base64 | tr -d '\r\n'
}

osc99() {
    printf '\033]99;%s\033\\' "$1"
}

osc99_bel() {
    printf '\033]99;%s\a' "$1"
}

# The protocol's one-liner has empty metadata and a body payload.
osc99_body() {
    osc99 ";$1"
}

osc99_body_bel() {
    osc99_bel ";$1"
}

hex() {
    printf '%s' "$1" | od -An -tx1 | tr -d ' \n'
}

restore_terminal() {
    if [ -n "$STTY_SAVED" ]; then
        stty "$STTY_SAVED" 2>/dev/null || true
        STTY_SAVED=""
    fi
}

cleanup() {
    restore_terminal
}
trap cleanup EXIT
trap 'printf "\nInterrupted.\n"; exit 130' INT TERM

# Read bytes written by the app into the pty (a query reply or report) while
# putting the terminal in non-canonical mode. The report has no newline, so
# canonical `read` would never return it.
capture_osc() {
    local timeout="$1"
    local deadline ch

    CAPTURED=""
    STTY_SAVED=$(stty -g)
    stty -icanon -echo min 1 time 0

    deadline=$((SECONDS + timeout))
    while [ "$SECONDS" -lt "$deadline" ]; do
        if IFS= read -r -n 1 -t 0.2 ch; then
            CAPTURED+="$ch"
            if [ "${#CAPTURED}" -ge 2 ] && [ "${CAPTURED: -2}" = $'\033\\' ]; then
                break
            fi
            if [ "${#CAPTURED}" -ge 1 ] && [ "${CAPTURED: -1}" = $'\a' ]; then
                break
            fi
        fi
    done

    restore_terminal
}

pause() {
    if [ "$PAUSE" -eq 1 ]; then
        printf '\n  Inspect the notification shade, then press Enter... '
        IFS= read -r _ || exit 0
        printf '\n'
    else
        printf '\n'
    fi
}

case_enabled() {
    [ -z "$ONLY_CASE" ] || [ "$ONLY_CASE" = "$1" ]
}

require_interaction() {
    if [ "$PAUSE" -eq 0 ]; then
        note "Skipped in --auto: this case needs a user tap, reply or backgrounded app."
        return 1
    fi
    return 0
}

header() {
    printf '\n\033[1m[%s/%s] %s\033[0m\n' "$1" "$TOTAL_CASES" "$2"
}

note() {
    printf '  %s\n' "$1"
}

pass() {
    printf '  PASS: %s\n' "$1"
}

fail() {
    printf '  FAIL: %s\n' "$1"
}

if [ "$HOLD" -eq 1 ]; then
    trap 'printf "\nStopped.\n"; exit 0' INT TERM
    printf '\033[1mHolding one OSC 99 card\033[0m\n'
    printf 'The same i= is reused, so Android updates one card instead of adding new ones.\n'
    printf 'Switch sessions or background Termux now. Press Ctrl-C to stop.\n'
    n=0
    while :; do
        n=$((n + 1))
        osc99 "i=osc99-hold:p=title:d=0;OSC 99 hold"
        osc99 "i=osc99-hold:p=body:d=1;Update $n at $(date +%H:%M:%S)"
        sleep 3
    done
fi

printf '\033[1mOSC 99 desktop notification manual test\033[0m\n'
printf 'Terminal: TERM=%s\n' "${TERM:-unknown}"
printf 'Channel: Termux OSC 99. Settings -> Termux -> Advanced -> Sound & notifications.\n'
printf 'Keep deduplication off and prefix filters empty for this run.\n'
printf 'Notifications stay in the shade; clear old test cards when the list gets noisy.\n'

if case_enabled 1; then
    header 1 "Body-only one-liner (defaults i=0, p=body, d=1)"
    note "Wire form: OSC 99 ;; text. No metadata, no explicit id, no d key."
    note "Expected: one card whose title is the text. The body should not be printed twice."
    note "If the same line appears as title and again as body, record a layout defect."
    osc99_body "One-line OSC 99 notification"
    pause
fi

if case_enabled 2; then
    header 2 "Title and body with explicit i"
    note "Expected: title 'Deploy finished', body '3 files changed', one card."
    osc99 "i=both:p=title:d=0;Deploy finished"
    osc99 "i=both:p=body:d=1;3 files changed"
    pause
fi

if case_enabled 3; then
    header 3 "Title only"
    note "Expected: one title line, no empty or duplicated body line."
    osc99 "i=title-only:p=title;Build ready"
    pause
fi

if case_enabled 4; then
    header 4 "Chunked title and body"
    note "Expected: one card, title 'Chunked title', body 'First half of the body.'"
    note "No intermediate title-only or body-only card should appear."
    osc99 "i=chunked:p=title:d=0;Chunked "
    osc99 "i=chunked:p=title:d=0;title"
    osc99 "i=chunked:p=body:d=0;First half of "
    osc99 "i=chunked:p=body:d=1;the body."
    pause
fi

if case_enabled 5; then
    header 5 "BEL-terminated notification"
    note "Expected: the same card as a normal ST-terminated body-only notification."
    osc99_body_bel "BEL-terminated notification"
    pause
fi

if case_enabled 6; then
    header 6 "One OSC 99 sequence split across PTY reads"
    note "Expected: one card with body 'Split across PTY reads'; no lost prefix or suffix."
    printf '\033]9'
    sleep 0.15
    printf '9;i=split:p=bo'
    sleep 0.15
    printf 'dy;Split across PTY reads\033\\'
    pause
fi

if case_enabled 7; then
    header 7 "Base64 UTF-8 title and body"
    note "Expected: title 'Привет 🚀', body has two lines and Cyrillic, no mojibake."
    note "e=1 applies to the payload only; metadata is never base64 in this field."
    title_b64=$(b64 "Привет 🚀")
    body_b64=$(b64 $'line one\nline two — кириллица')
    osc99 "i=base64:e=1:p=title:d=0;$title_b64"
    osc99 "i=base64:e=1:p=body:d=1;$body_b64"
    pause
fi

if case_enabled 8; then
    header 8 "Support query p=?"
    note "No tap is needed. The app should answer the query in the pty."
    note "Expected reply: OSC 99 ; i=query-1 : p=? ; p=title,body;a=focus,report"
    note "                 :o=focused,unfocused,invisible,always:s=system,silent ST"
    osc99 "i=query-1:p=?;"
    capture_osc 3
    expected=$(printf '\033]99;i=query-1:p=?;p=title,body;a=focus,report:o=focused,unfocused,invisible,always:s=system,silent\033\\')
    if [ "$CAPTURED" = "$expected" ]; then
        pass "support reply matches exactly."
    else
        fail "support reply differs."
        printf '  expected hex: %s\n' "$(hex "$expected")"
        printf '  received hex: %s\n' "$(hex "$CAPTURED")"
    fi
    printf '\n'
fi

if case_enabled 9; then
    header 9 "Full metadata and activation report"
    if require_interaction; then
        note "Fields: i=report-1, o=always, s=silent, a=report,focus."
        note "Tap the card in the shade now. Do not press Enter while the script waits."
        note "Expected: the card disappears and the pty receives OSC 99 ; i=report-1 ; ST."
        osc99 "i=report-1:o=always:s=$(b64 silent):a=report,focus:p=body;Tap this card; the script reads the report"
        capture_osc 20
        expected=$(printf '\033]99;i=report-1;\033\\')
        if [ "$CAPTURED" = "$expected" ]; then
            pass "activation report matches exactly."
        else
            fail "activation report missing or different."
            printf '  expected hex: %s\n' "$(hex "$expected")"
            printf '  received hex: %s\n' "$(hex "$CAPTURED")"
        fi
        note "On Android 8+ the s=silent value is parsed, but the Termux OSC 99 channel decides sound."
        printf '\n'
    fi
fi

if case_enabled 10; then
    header 10 "No report without a=report, including a=-report"
    if require_interaction; then
        note "Tap both cards now. The script waits 8 seconds for any bytes."
        note "Expected: both cards disappear and no OSC 99 report is written."
        osc99 "i=no-report:p=body;Tap this card; no report (key absent)"
        osc99 "i=no-report-neg:a=-report:p=body;Tap this card; no report (a=-report)"
        capture_osc 8
        printf '  Did you tap both cards? [y/N] '
        answer=""
        IFS= read -r answer || true
        case "$answer" in
            y|Y)
                if [ -z "$CAPTURED" ]; then
                    pass "neither card sent a report."
                else
                    fail "unexpected bytes arrived without a=report."
                    printf '  received hex: %s\n' "$(hex "$CAPTURED")"
                fi
                ;;
            *)
                note "Not counted: both taps were not confirmed."
                ;;
        esac
        printf '\n'
    fi
fi

if case_enabled 11; then
    header 11 "The same i= updates one card"
    note "Expected: one card. Version 1 is replaced by Version 2 + its body; no second card."
    osc99 "i=update:p=title;Version 1"
    sleep 0.6
    osc99 "i=update:p=title:d=0;Version 2"
    osc99 "i=update:p=body:d=1;Second version replaces the first"
    pause
fi

if case_enabled 12; then
    header 12 "Eight live cards per session"
    note "Expected: the 8 newest cards, Limit card 2 through Limit card 9."
    note "Limit card 1 should be withdrawn when the ninth card arrives."
    for n in {1..9}; do
        osc99 "i=limit-$n:p=body;Limit card $n"
        sleep 0.3
    done
    pause
fi

if case_enabled 13; then
    header 13 "Occasions while the app is focused"
    note "Expected: 'SHOW while focused' appears; 'SHOULD NOT appear while focused' does not."
    osc99 "i=occ-focused:o=focused:p=body;SHOW while focused"
    sleep 0.5
    osc99 "i=occ-unfocused:o=unfocused:p=body;SHOULD NOT appear while focused"
    pause
fi

if case_enabled 14; then
    header 14 "Occasions while the app is backgrounded"
    if require_interaction; then
        note "The script sends after 6 seconds. Press Home now and keep Termux in the background."
        note "Expected: one 'SHOW while backgrounded' card from o=unfocused and one from"
        note "o=invisible. No 'SHOULD NOT appear while backgrounded' card from o=focused."
        note "Stay away for about 11 seconds, then return to Termux and press Enter."
        sleep 6
        osc99 "i=occ-bg-unfocused:o=unfocused:p=body;SHOW while backgrounded: unfocused"
        sleep 2
        osc99 "i=occ-bg-invisible:o=invisible:p=body;SHOW while backgrounded: invisible"
        sleep 2
        osc99 "i=occ-bg-focused:o=focused:p=body;SHOULD NOT appear while backgrounded"
        pause
    fi
fi

if case_enabled 15; then
    header 15 "Unknown occasion, unknown key and unknown sound"
    note "Expected: the card appears because an unrecognised occasion falls back to always."
    note "Unknown metadata x is ignored; unknown sound is not silent."
    osc99 "i=unknown:o=bogus:x=y:s=$(b64 banana):p=body;Unknown occasion falls back to always"
    pause
fi

if case_enabled 16; then
    header 16 "Long body, emoji, RTL and literal markup"
    note "Expected: one card. Expand it; the body wraps or scrolls without a crash."
    note "<b> and &amp; must be shown literally, not interpreted as markup."
    long_body="Начало <b>not markup</b> &amp; 🚀 مرحبا. "
    long_body+=$(head -c 2800 /dev/zero | tr '\0' 'A')
    long_body+=" Конец."
    title_b64=$(b64 "Длинное уведомление 🚀")
    body_b64=$(b64 "$long_body")
    osc99 "i=long:e=1:p=title:d=0;$title_b64"
    osc99 "i=long:e=1:p=body:d=1;$body_b64"
    pause
fi

if case_enabled 17; then
    header 17 "Per-notification size cap"
    note "Expected: no card for i=oversize. A notification above 16384 characters is dropped whole."
    note "Existing cards must stay; the terminal must stay responsive."
    oversize=$(head -c 17000 /dev/zero | tr '\0' 'B')
    osc99 "i=oversize:p=body;$oversize"
    pause
fi

if case_enabled 18; then
    header 18 "Inline reply"
    if require_interaction; then
        note "Requires Settings -> Termux -> Advanced -> Sound & notifications"
        note "-> Reply from notification. The default is off."
        note "Tap Reply, type exactly notify-reply-ok, then send."
        note "Expected: the script prints the line and the card disappears."
        osc99 "i=inline-reply:p=title:d=0;Inline reply"
        osc99 "i=inline-reply:p=body:d=1;Tap Reply, type notify-reply-ok, then send."
        printf '  Waiting up to 60 seconds for the replied line... '
        line=""
        if IFS= read -r -t 60 line; then
            printf '\n'
            if [ "$line" = "notify-reply-ok" ]; then
                pass "inline reply text arrived."
            else
                fail "inline reply text differs."
                printf '  received: %q\n' "$line"
            fi
        else
            printf '\n'
            fail "no inline reply arrived before the timeout."
            note "Check the Reply action, the setting, and that this is the target session."
        fi
        note "The receiver writes the text followed by Enter and cancels the card."
        printf '\n'
    fi
fi

if case_enabled 19; then
    header 19 "Empty notification and unknown payload types"
    note "Expected: no new card with an empty body, a p=icon payload or a p=buttons payload."
    note "Existing cards stay; the protocol says to ignore these notifications."
    osc99 "i=empty:p=body;   "
    osc99 "i=unknown-payload:p=icon;SHOULD NOT APPEAR"
    osc99 "i=unknown-payload-2:p=buttons;SHOULD NOT APPEAR"
    pause
fi

printf '\nTest run finished. Clear the OSC 99 test cards from the notification shade.\n'
