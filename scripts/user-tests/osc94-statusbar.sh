#!/usr/bin/env bash
#
# Manual OSC 9;4 status-bar exercise for termux-enhanced.
#
# Focus: the progress band painted into the visible system status bar. The
# terminal's own top strip is covered by the general osc94-progress.sh script;
# here the status bar must take the whole width and the visible status-bar
# height, with no separate track and no extra overlay.
#
# Usage:
#   ./scripts/user-tests/osc94-statusbar.sh             # pause after every case
#   ./scripts/user-tests/osc94-statusbar.sh --auto      # print cases without pausing
#   ./scripts/user-tests/osc94-statusbar.sh --case 7    # one case
#   ./scripts/user-tests/osc94-statusbar.sh --hold      # cycle SET 10..90 for pager swipes
#   ./scripts/user-tests/osc94-statusbar.sh --peer      # second session for pager swipes
#
set -euo pipefail

PAUSE=1
ONLY_CASE=""
HOLD=0
PEER=0
TOTAL=13

usage() {
    cat <<'EOF'
Usage: osc94-statusbar.sh [--auto] [--case N] [--hold] [--peer]

  --auto      Do not wait for Enter between cases.
  --case N    Run only case N (1-13).
  --hold      Keep cycling SET 10..90 every 2 seconds. Use this in session A
              while swiping to session B (see --peer).
  --peer      Keep cycling SET/ERROR/PAUSE in a second session. Run this in
              session B, then swipe A <-> B and watch the status bar slide.
  -h, --help  Show this help.

Preconditions:
  - the system status bar is visible (not fullscreen);
  - the session window is not covered by the overview;
  - for --hold/--peer, two terminal sessions exist and can be swiped.

Expected:
  SET             foreground colour, averaged 50/50 with the terminal background
  ERROR           palette slot 1, averaged 50/50 with the terminal background
  PAUSE           palette slot 8, averaged 50/50 with the terminal background
  INDETERMINATE   static band from 15% to 85%
  NONE            no fill; the bar is exactly the terminal/window background

The status bar has no separate track: the unfilled part is the normal window
background, and the filled part keeps the same alpha.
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
        --peer)
            PEER=1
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

if [ "$HOLD" -eq 1 ] && [ "$PEER" -eq 1 ]; then
    echo "--hold and --peer are meant for different sessions; run one in each." >&2
    exit 2
fi

if [ ! -t 1 ]; then
    echo "Run this script inside an interactive Termux terminal." >&2
    exit 1
fi

progress() {
    printf '\033]9;4;%s;%s\033\\' "$1" "$2"
}

progress_no_value() {
    printf '\033]9;4;%s\033\\' "$1"
}

progress_none() {
    progress_no_value 0
}

cleanup() {
    progress_none
}

trap cleanup EXIT
trap 'printf "\nStopped.\n"; exit 130' INT TERM

pause() {
    if [ "$PAUSE" -eq 1 ]; then
        printf '\n  Inspect the status bar, then press Enter... '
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
    printf '\n\033[1m[%s/%s] %s\033[0m\n' "$1" "$TOTAL" "$2"
}

note() {
    printf '  %s\n' "$1"
}

hold_mode() {
    printf '\033[1mStatus-bar pager hold (session A)\033[0m\n'
    printf 'Cycling SET 10..90%% every 2 seconds.\n'
    printf 'In session B run:\n'
    printf '  %s --peer\n' "$0"
    printf 'Then swipe A <-> B. The status-bar fill must slide with the pages,\n'
    printf 'not jump only after the swipe. At rest it must match the visible session.\n'
    printf 'Press Ctrl-C to stop.\n'
    value=10
    while :; do
        progress 1 "$value"
        sleep 2
        value=$((value + 10))
        if [ "$value" -gt 90 ]; then
            value=10
        fi
    done
}

peer_mode() {
    printf '\033[1mStatus-bar pager peer (session B)\033[0m\n'
    printf 'Cycling SET 30, ERROR 60 and PAUSE 80 every 2 seconds.\n'
    printf 'Leave this running, switch to session A and run:\n'
    printf '  %s --hold\n' "$0"
    printf 'Then swipe A <-> B. The incoming page must keep its own colour and\n'
    printf 'progress while the band is moving; it must not borrow the active colour.\n'
    printf 'Press Ctrl-C to stop.\n'
    index=0
    while :; do
        case $((index % 3)) in
            0) progress 1 30 ;;
            1) progress 2 60 ;;
            2) progress 4 80 ;;
        esac
        index=$((index + 1))
        sleep 2
    done
}

if [ "$HOLD" -eq 1 ]; then
    hold_mode
    exit 0
fi

if [ "$PEER" -eq 1 ]; then
    peer_mode
    exit 0
fi

printf '\033[1mOSC 9;4 status-bar manual test\033[0m\n'
printf 'Terminal: TERM=%s\n' "${TERM:-unknown}"
printf 'The fill must occupy the visible status-bar height, not a thin strip.\n'
printf 'Starting from a clean state...\n'
progress_none
sleep 0.2
printf '\n'

if case_enabled 1; then
    header 1 "Clean state (NONE)"
    note "No fill. The status bar is exactly the normal terminal/window background."
    note "There must be no leftover red, grey or foreground-coloured band."
    pause
fi

if case_enabled 2; then
    header 2 "SET 0%"
    note "The whole visible status bar is the normal background; no fill is drawn."
    note "This must not leave a separate track or a slightly different shade."
    progress 1 0
    pause
fi

if case_enabled 3; then
    header 3 "SET 25%"
    note "Fill starts at the left edge and covers about one quarter of the width."
    progress 1 25
    pause
fi

if case_enabled 4; then
    header 4 "SET 50%"
    note "Fill covers about half the width and the full visible status-bar height."
    progress 1 50
    pause
fi

if case_enabled 5; then
    header 5 "SET 75%"
    note "Fill covers about three quarters of the width."
    progress 1 75
    pause
fi

if case_enabled 6; then
    header 6 "SET 100%"
    note "Fill covers the entire width and height of the visible status bar."
    progress 1 100
    pause
fi

if case_enabled 7; then
    header 7 "ERROR 40%"
    note "Dim red from palette slot 1, averaged 50/50 with the terminal background."
    note "Expected: a muted red, not the concentrated error colour from the terminal strip."
    progress 2 40
    pause
fi

if case_enabled 8; then
    header 8 "PAUSE 40%"
    note "Neutral grey from palette slot 8, averaged 50/50 with the terminal background."
    note "Expected: a muted grey, clearly different from SET and ERROR."
    progress 4 40
    pause
fi

if case_enabled 9; then
    header 9 "INDETERMINATE"
    note "A static band between roughly 15% and 85% of the status-bar width."
    note "Animation is not implemented yet; only presence, width and height are checked."
    progress_no_value 3
    pause
fi

if case_enabled 10; then
    header 10 "NONE clears the fill"
    note "First show 50%, then clear it."
    progress 1 50
    pause
    progress_none
    note "Expected: the fill disappears immediately and the base background remains."
    pause
    progress 0 0
    note "State 0 with value 0 must also keep the fill hidden."
    pause
fi

if case_enabled 11; then
    header 11 "Automatic timeout"
    note "Expected: the fill disappears after about 15 seconds without updates."
    progress 1 50
    for remaining in $(seq 16 -1 1); do
        printf '\r  waiting %2d s ' "$remaining"
        sleep 1
    done
    printf '\n'
    note "The status bar should be back to the plain background."
    note "If the fill is still visible, record a FAIL."
    pause
    progress_none
fi

if case_enabled 12; then
    header 12 "Fullscreen handoff"
    note "Show 50%, then toggle fullscreen."
    progress 1 50
    note "While fullscreen, the status bar is gone and the thin strip at the top of"
    note "TerminalView must take over. That strip uses the pure colour, not the"
    note "50/50 status-bar average."
    pause
    note "Exit fullscreen. The fill must return to the status bar at full height,"
    note "with the averaged colour and no leftover terminal strip."
    pause
    progress_none
fi

if case_enabled 13; then
    header 13 "Rotation / resize"
    note "Show 50%, then rotate the device or resize the window."
    progress 1 50
    note "The fill must span the new status-bar width and full visible height;"
    note "there must be no stripe, offset or uncovered part of the bar."
    pause
    progress_none
fi

printf '\nDone. Record status-bar results in docs/OSC94_PROGRESS_USER_TESTING.md.\n'
