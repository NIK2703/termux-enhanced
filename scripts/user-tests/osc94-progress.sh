#!/usr/bin/env bash
#
# Manual OSC 9;4 progress exercise for termux-enhanced.
#
# Prints progress sequences only. The user watches the thin strip at the top
# of the terminal and, for the overview cases, the strip at the bottom of the
# session card. See docs/OSC94_PROGRESS_USER_TESTING.md.
#
# For status-bar-specific geometry/pager checks see osc94-statusbar.sh.
# For ERROR/PAUSE palette and averaging checks see osc94-statusbar-colors.sh.
#
# Usage:
#   ./scripts/user-tests/osc94-progress.sh             # pause after every case
#   ./scripts/user-tests/osc94-progress.sh --auto      # print all cases without pausing
#   ./scripts/user-tests/osc94-progress.sh --case 6    # one case
#   ./scripts/user-tests/osc94-progress.sh --hold      # keep cycling progress for overview/multi-session tests
#
set -euo pipefail

PAUSE=1
ONLY_CASE=""
HOLD=0
FILL=0

usage() {
    cat <<'EOF'
Usage: osc94-progress.sh [--auto] [--case N] [--hold] [--fill]

  --auto      Do not wait for Enter between cases.
  --case N    Run only case N (1-14).
  --hold      Keep cycling 10..90% every 2 seconds until Ctrl-C. Use this
              while switching tabs or opening the session overview.
  --fill      Blind test: fill 0..100% smoothly for 15 seconds, no pauses.
              Leaves the strip at 100% for inspection; the app then clears it
              after its 15 s progress timeout.
  -h, --help  Show this help.

Expected visuals:
  SET 0%          muted track, no fill
  SET 1..99%      filled portion from the left
  SET 100%        full-width fill
  ERROR           red fill
  PAUSE           grey fill
  INDETERMINATE   static band between 15% and 85% (not animated yet)
  NONE            strip disappears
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
        --fill)
            FILL=1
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

progress() {
    printf '\033]9;4;%s;%s\033\\' "$1" "$2"
}

progress_no_value() {
    printf '\033]9;4;%s\033\\' "$1"
}

progress_bel() {
    printf '\033]9;4;%s;%s\a' "$1" "$2"
}

progress_none() {
    progress_no_value 0
}

pause() {
    if [ "$PAUSE" -eq 1 ]; then
        printf '\n  Inspect the terminal strip, then press Enter... '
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

if [ "$FILL" -eq 1 ]; then
    # Blind, self-running check: fill 0..100% over exactly 15 seconds and leave
    # the strip at 100% so the final state can be inspected. The percentage is
    # derived from the wall clock (EPOCHREALTIME), not from a fixed number of
    # sleeps, so slow process spawns do not stretch the run.
    duration=15
    trap 'progress_none; printf "\nStopped.\n"; exit 0' INT TERM
    progress_none
    printf 'Filling 0..100%% over %d s...\n' "$duration"

    if [ -n "${EPOCHREALTIME:-}" ]; then
        # EPOCHREALTIME is "seconds.microseconds". Strip the decimal separator
        # and stay in integer microseconds; no date/awk subprocess per update.
        start=$((10#${EPOCHREALTIME//[.,]/}))
        last=-1
        while :; do
            now=$((10#${EPOCHREALTIME//[.,]/}))
            elapsed=$((now - start))
            pct=$((elapsed * 100 / (duration * 1000000)))
            [ "$pct" -gt 100 ] && pct=100
            if [ "$pct" -ne "$last" ]; then
                progress 1 "$pct"
                last=$pct
            fi
            [ "$pct" -ge 100 ] && break
            sleep 0.05
        done
    else
        # Fallback for a bash without EPOCHREALTIME: 300 steps of 50 ms.
        for i in $(seq 0 299); do
            progress 1 "$((i * 100 / 299))"
            sleep 0.05
        done
    fi

    progress 1 100
    printf 'Done. The strip is left at 100%%; the app clears it after its 15 s timeout.\n'
    exit 0
fi

if [ "$HOLD" -eq 1 ]; then
    trap 'progress_none; printf "\nStopped.\n"; exit 0' INT TERM
    printf '\033[1mCycling OSC 9;4 progress\033[0m\n'
    printf 'Switch tabs or open the overview now. Press Ctrl-C to stop.\n'
    value=10
    while :; do
        progress 1 "$value"
        sleep 2
        value=$((value + 10))
        if [ "$value" -gt 90 ]; then
            value=10
        fi
    done
fi

printf '\033[1mOSC 9;4 progress manual test\033[0m\n'
printf 'Terminal: TERM=%s\n' "${TERM:-unknown}"
printf 'The strip is at the top edge of the terminal view.\n'
printf 'Starting from a clean state...\n'
progress_none
sleep 0.2
printf '\n'

if case_enabled 1; then
    header 1 "SET 0% - track only"
    note "Expected: muted track across the top, no filled portion."
    progress 1 0
    pause
fi

if case_enabled 2; then
    header 2 "SET 25%"
    note "Expected: filled from the left to about one quarter."
    progress 1 25
    pause
fi

if case_enabled 3; then
    header 3 "SET 50%"
    note "Expected: filled from the left to about one half."
    progress 1 50
    pause
fi

if case_enabled 4; then
    header 4 "SET 75%"
    note "Expected: filled from the left to about three quarters."
    progress 1 75
    pause
fi

if case_enabled 5; then
    header 5 "SET 100%"
    note "Expected: the whole width is filled."
    progress 1 100
    pause
fi

if case_enabled 6; then
    header 6 "ERROR 40%"
    note "Expected: red fill, not the scheme foreground colour."
    progress 2 40
    pause
fi

if case_enabled 7; then
    header 7 "PAUSE 40%"
    note "Expected: grey fill."
    progress 4 40
    pause
fi

if case_enabled 8; then
    header 8 "INDETERMINATE"
    note "Expected: a static band between roughly 15% and 85%."
    note "Animation is not implemented yet; only presence and width are checked."
    progress_no_value 3
    pause
fi

if case_enabled 9; then
    header 9 "NONE clears the strip"
    note "First show 50%, then clear it."
    progress 1 50
    pause
    progress_none
    note "Expected: the strip disappears immediately."
    pause
    progress 0 0
    note "State 0 with value 0 must also keep the strip hidden."
    pause
fi

if case_enabled 10; then
    header 10 "BEL-terminated SET 50%"
    note "Expected: the same 50% strip as case 3."
    progress_bel 1 50
    pause
    progress_none
fi

if case_enabled 11; then
    header 11 "Progress survives ordinary output"
    note "Expected: the strip stays visible while the shell prints more lines."
    progress 1 30
    for i in $(seq 1 5); do
        printf '  ordinary output line %s\n' "$i"
    done
    pause
    progress_none
fi

if case_enabled 12; then
    header 12 "Rapid updates"
    note "Expected: no freeze, no visible tearing, final state is clean."
    for value in $(seq 0 5 100); do
        progress 1 "$value"
        sleep 0.03
    done
    progress_none
    pause
fi

if case_enabled 13; then
    header 13 "Automatic timeout"
    note "Expected: 50% disappears after about 15 seconds without updates."
    progress 1 50
    for remaining in $(seq 17 -1 1); do
        printf '\r  waiting %2d s ' "$remaining"
        sleep 1
    done
    printf '\n'
    note "The strip should be gone now. If it is still visible, record a FAIL."
    pause
    progress_none
fi

if case_enabled 14; then
    header 14 "Out-of-range and malformed values"
    note "Expected: no crash; values are clamped or treated as indeterminate."
    note "Subcase 14a: SET 101"
    progress 1 101
    pause
    note "Subcase 14b: SET -1"
    progress 1 -1
    pause
    note "Subcase 14c: non-numeric value"
    printf '\033]9;4;1;abc\033\\'
    pause
    note "Subcase 14d: SET with no value"
    printf '\033]9;4;1\033\\'
    pause
    progress_none
    note "Expected: the strip is cleared."
    pause
fi

printf '\nDone. Record results in docs/OSC94_PROGRESS_USER_TESTING.md.\n'
