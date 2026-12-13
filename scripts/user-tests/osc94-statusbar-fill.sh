#!/usr/bin/env bash
#
# Smooth OSC 9;4 status-bar fill in a chosen state colour.
#
# This is the same 0..100% fill as osc94-progress.sh --fill, but for the
# status-bar states that have their own palette colour:
#
#   set    foreground colour
#   error  palette slot 1 (dim red)
#   pause  palette slot 8 (neutral grey)
#
# The fill is sent with an explicit percentage, so the bar keeps the same
# geometry as SET and only the colour changes. In the status bar the colour is
# additionally averaged 50/50 with the terminal background.
#
# Usage:
#   ./scripts/user-tests/osc94-statusbar-fill.sh error
#   ./scripts/user-tests/osc94-statusbar-fill.sh pause
#   ./scripts/user-tests/osc94-statusbar-fill.sh set
#   ./scripts/user-tests/osc94-statusbar-fill.sh error --duration 5
#   ./scripts/user-tests/osc94-statusbar-fill.sh pause --clear
#
set -euo pipefail

STATE=""
DURATION=15
CLEAR=0

usage() {
    cat <<'EOF'
Usage: osc94-statusbar-fill.sh <set|error|pause> [options]

  set      Fill with the palette foreground colour.
  error    Fill with palette slot 1 (dim red).
  pause    Fill with palette slot 8 (neutral grey).

Options:
  --duration N   Fill over N seconds (default: 15).
  --clear        Send NONE after reaching 100% instead of leaving the bar filled.
  -h, --help     Show this help.

The script sends OSC 9;4 with an explicit 0..100 value. The status bar must be
visible; in fullscreen the same fill appears in the thin strip at the top of
the terminal. The status-bar colour is averaged 50/50 with the terminal
background; the fullscreen strip uses the pure palette colour.
EOF
}

while [ "$#" -gt 0 ]; do
    case "$1" in
        set|foreground)
            STATE=set
            ;;
        error)
            STATE=error
            ;;
        pause)
            STATE=pause
            ;;
        --duration)
            if [ "$#" -lt 2 ]; then
                echo "--duration needs a number of seconds" >&2
                exit 2
            fi
            DURATION="$2"
            shift
            ;;
        --clear)
            CLEAR=1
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

if [ -z "$STATE" ]; then
    echo "Choose a state: set, error or pause." >&2
    usage >&2
    exit 2
fi

if ! [[ "$DURATION" =~ ^[0-9]+$ ]] || [ "$DURATION" -le 0 ]; then
    echo "--duration must be a positive integer" >&2
    exit 2
fi

if [ ! -t 1 ]; then
    echo "Run this script inside an interactive Termux terminal." >&2
    exit 1
fi

case "$STATE" in
    set)
        CODE=1
        LABEL="SET (foreground)"
        ;;
    error)
        CODE=2
        LABEL="ERROR (palette slot 1, dim red)"
        ;;
    pause)
        CODE=4
        LABEL="PAUSE (palette slot 8, neutral grey)"
        ;;
esac

progress() {
    printf '\033]9;4;%s;%s\033\\' "$1" "$2"
}

progress_none() {
    printf '\033]9;4;0\033\\'
}

cleanup() {
    progress_none
}

# Do not clear on a normal exit: the point of the script is to leave the fill
# at 100% for inspection. Ctrl-C clears it.
trap 'cleanup; printf "\nStopped.\n"; exit 130' INT TERM

progress_none
sleep 0.2
printf '\033[1mOSC 9;4 status-bar fill: %s\033[0m\n' "$LABEL"
printf 'Filling 0..100%% over %d s...\n' "$DURATION"

if [ -n "${EPOCHREALTIME:-}" ]; then
    # Same wall-clock approach as osc94-progress.sh --fill: slow process spawns
    # must not stretch the run, and no date/awk subprocess is needed per frame.
    start=$((10#${EPOCHREALTIME//[.,]/}))
    last=-1
    while :; do
        now=$((10#${EPOCHREALTIME//[.,]/}))
        elapsed=$((now - start))
        pct=$((elapsed * 100 / (DURATION * 1000000)))
        [ "$pct" -gt 100 ] && pct=100
        if [ "$pct" -ne "$last" ]; then
            progress "$CODE" "$pct"
            last=$pct
        fi
        [ "$pct" -ge 100 ] && break
        sleep 0.05
    done
else
    # Fallback for a bash without EPOCHREALTIME: 300 steps of 50 ms.
    for i in $(seq 0 299); do
        progress "$CODE" "$((i * 100 / 299))"
        sleep 0.05
    done
fi

progress "$CODE" 100
printf 'Done. The %s fill is at 100%%.\n' "$LABEL"
if [ "$CLEAR" -eq 1 ]; then
    progress_none
    printf 'Progress cleared.\n'
else
    printf 'The app clears it after its 15 s timeout.\n'
fi
