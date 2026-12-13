#!/usr/bin/env bash
#
# Manual OSC 9;4 status-bar colour exercise for termux-enhanced.
#
# Focus: the two palette-driven states, ERROR (slot 1) and PAUSE (slot 8), in
# the system status bar. The fill is mixed 50/50 with the terminal background,
# so it must stay muted while still following the live palette. This script
# overrides the two palette slots with OSC 4 to prove that the status bar is
# not using hardcoded colours, then optionally restores the theme with OSC 104.
#
# Usage:
#   ./scripts/user-tests/osc94-statusbar-colors.sh
#   ./scripts/user-tests/osc94-statusbar-colors.sh --auto
#   ./scripts/user-tests/osc94-statusbar-colors.sh --case 4
#   ./scripts/user-tests/osc94-statusbar-colors.sh --hold
#
set -euo pipefail

PAUSE=1
ONLY_CASE=""
HOLD=0
OSC4=1
RESTORE=1
PALETTE_DIRTY=0
TOTAL=7

usage() {
    cat <<'EOF'
Usage: osc94-statusbar-colors.sh [--auto] [--case N] [--hold] [--no-osc4] [--no-restore]

  --auto        Do not wait for Enter between cases.
  --case N      Run only case N (1-7).
  --hold        Cycle SET 50 -> ERROR 60 -> PAUSE 80 every 2 seconds.
  --no-osc4     Do not send OSC 4 overrides; only check the current theme.
  --no-restore  Leave palette slots 1 and 8 overridden on exit. Close the
                session or run the printed reset command to restore the theme.
  -h, --help    Show this help.

Preconditions:
  - the system status bar is visible (not fullscreen);
  - the terminal background is not the same colour as the test fill; otherwise
    a 50/50 mix is intentionally hard to see;
  - run in a disposable session if you do not want OSC 104 to reset slots 1/8
    to the active theme. OSC 104 does not restore an earlier OSC 4 override.

Expected:
  SET       foreground, averaged 50/50 with the terminal background
  ERROR     slot 1, averaged 50/50 with the terminal background
  PAUSE     slot 8, averaged 50/50 with the terminal background
  Fullscreen terminal strip: pure palette colour, not averaged

The status bar has no separate track: the unfilled part is the normal window
background and the fill keeps the same alpha.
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
        --no-osc4)
            OSC4=0
            ;;
        --no-restore)
            RESTORE=0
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

progress_none() {
    progress_no_value 0
}

set_palette_slot() {
    printf '\033]4;%s;%s\033\\' "$1" "$2"
}

reset_progress_palette() {
    # Reset just the two slots used by OSC 9;4 error and pause.
    printf '\033]104;1;8\033\\'
}

cleanup() {
    progress_none
    if [ "$OSC4" -eq 1 ] && [ "$RESTORE" -eq 1 ] && [ "$PALETTE_DIRTY" -eq 1 ]; then
        reset_progress_palette
    fi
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
    printf '\033[1mOSC 9;4 status-bar colour cycle\033[0m\n'
    printf 'Cycling SET 50 -> ERROR 60 -> PAUSE 80 every 2 seconds.\n'
    printf 'Compare the three fills in the status bar. All three must be muted by\n'
    printf 'the 50/50 background mix, while ERROR and PAUSE keep their own hue.\n'
    printf 'Press Ctrl-C to stop.\n'
    while :; do
        progress 1 50
        sleep 2
        progress 2 60
        sleep 2
        progress 4 80
        sleep 2
    done
}

if [ "$HOLD" -eq 1 ]; then
    hold_mode
    exit 0
fi

printf '\033[1mOSC 9;4 status-bar colour test\033[0m\n'
printf 'Terminal: TERM=%s\n' "${TERM:-unknown}"
printf 'Status-bar fills are averaged 50/50 with the terminal background.\n'
if [ "$OSC4" -eq 1 ] && [ "$RESTORE" -eq 1 ]; then
    printf 'Palette slots 1 and 8 will be restored with OSC 104 if they were overridden.\n'
elif [ "$OSC4" -eq 1 ]; then
    printf 'OSC 4 overrides are enabled and will not be restored automatically on exit.\n'
else
    printf 'OSC 4 overrides are disabled; the current theme is used.\n'
fi
printf 'Starting from a clean state...\n'
progress_none
sleep 0.2
printf '\n'

if case_enabled 1; then
    header 1 "SET 50% - foreground baseline"
    note "The fill uses the palette foreground, averaged with the terminal background."
    note "It must be visible but not a saturated block of pure foreground colour."
    progress 1 50
    pause
fi

if case_enabled 2; then
    header 2 "ERROR 50% - palette slot 1"
    note "The fill uses palette slot 1 (dim red), averaged with the terminal background."
    note "Expected: a muted red, distinct from SET and PAUSE."
    progress 2 50
    pause
fi

if case_enabled 3; then
    header 3 "PAUSE 50% - palette slot 8"
    note "The fill uses palette slot 8 (neutral grey), averaged with the terminal background."
    note "Expected: a muted grey, distinct from SET and ERROR."
    progress 4 50
    pause
fi

if case_enabled 4; then
    header 4 "ERROR with slot 1 overridden to magenta"
    if [ "$OSC4" -eq 1 ]; then
        note "Sending OSC 4;1;#FF00FF, then ERROR 50%."
        PALETTE_DIRTY=1
        set_palette_slot 1 '#ff00ff'
        sleep 0.3
        progress 2 50
        note "Expected: muted magenta/purple fill, not the theme's dim red."
        note "This proves ERROR follows the live palette before the 50/50 mix."
        pause
    else
        note "Skipped because --no-osc4 was given."
        pause
    fi
fi

if case_enabled 5; then
    header 5 "PAUSE with slot 8 overridden to cyan"
    if [ "$OSC4" -eq 1 ]; then
        note "Sending OSC 4;8;#00FFFF, then PAUSE 50%."
        PALETTE_DIRTY=1
        set_palette_slot 8 '#00ffff'
        sleep 0.3
        progress 4 50
        note "Expected: muted cyan/teal fill, not the theme's neutral grey."
        note "This proves PAUSE follows the live palette before the 50/50 mix."
        pause
    else
        note "Skipped because --no-osc4 was given."
        pause
    fi
fi

if case_enabled 6; then
    header 6 "Restore palette and recheck ERROR/PAUSE"
    if [ "$OSC4" -eq 1 ] && [ "$RESTORE" -eq 1 ]; then
        if [ "$PALETTE_DIRTY" -eq 1 ]; then
            note "Sending OSC 104;1;8 to restore both slots to the active theme."
            reset_progress_palette
            PALETTE_DIRTY=0
            sleep 0.3
        else
            note "No OSC 4 overrides were applied; the theme colours are already active."
        fi
        note "ERROR must be back to the theme's muted dim red."
        progress 2 50
        pause
        note "PAUSE must be back to the theme's muted neutral grey."
        progress 4 50
        pause
    elif [ "$OSC4" -eq 1 ]; then
        note "Skipped reset because --no-restore was given."
        note "Slots 1 and 8 may still be magenta/cyan until the session is closed or you run:"
        note "  printf '\\033]104;1;8\\033\\\\'"
        pause
    else
        note "OSC 4 overrides were disabled; ERROR and PAUSE use the current theme."
        progress 2 50
        pause
        progress 4 50
        pause
    fi
fi

if case_enabled 7; then
    header 7 "Status bar vs fullscreen terminal strip"
    note "Show ERROR 50% in the status bar, then toggle fullscreen."
    note "Status bar: muted dim red because of the 50/50 background mix."
    progress 2 50
    pause
    note "In fullscreen the status bar is gone. The TerminalView strip must use the"
    note "pure palette colour, concentrated rather than averaged."
    pause
    note "Exit fullscreen. The averaged fill must return to the status bar."
    pause
    progress_none
fi

printf '\nDone. Record colour results in docs/OSC94_PROGRESS_USER_TESTING.md.\n'
if [ "$OSC4" -eq 1 ] && [ "$RESTORE" -eq 0 ] && [ "$PALETTE_DIRTY" -eq 1 ]; then
    printf 'Note: palette slots 1 and 8 are still overridden. Close this session or run:\n'
    printf '%s\n' "  printf '\033]104;1;8\033\\\\'"
fi
