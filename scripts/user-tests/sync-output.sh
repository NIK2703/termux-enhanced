#!/usr/bin/env bash
#
# Manual synchronized-output (DECSET 2026) exercise for termux-enhanced.
#
# The script draws full-screen colour frames around ESC [ ? 2026 h/l and asks
# the user whether any intermediate frame became visible. It does not inspect
# the screen itself. See docs/SYNCHRONIZED_OUTPUT_USER_TESTING.md.
#
# Usage:
#   ./scripts/user-tests/sync-output.sh            # all cases, with questions
#   ./scripts/user-tests/sync-output.sh --auto     # same frames, no questions
#   ./scripts/user-tests/sync-output.sh --case 1   # one numbered case
#
set -euo pipefail

PAUSE=1
ONLY_CASE=""
TOTAL_CASES=15
QUERY_STTY=""
MODE_REPLY=""

usage() {
    cat <<'EOF'
Usage: sync-output.sh [--auto] [--case N]

  --auto      Run every visual scenario without waiting for an answer.
  --case N    Run only case N (1-15).
  -h, --help  Show this help.

The script sends DECSET/DECRST 2026, draws intermediate frames with sleeps,
and releases the hold on every exit path. Ctrl-C restores the terminal.
Case 11 needs a manual rotate/resize. Case 14 queries CSI ? 2026 $ p.
Case 15 checks the host safety timeout for a hold that is never released.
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

if [ ! -t 0 ] || [ ! -t 1 ]; then
    echo "Run this script inside an interactive Termux terminal." >&2
    exit 1
fi
if [ -n "$ONLY_CASE" ]; then
    case "$ONLY_CASE" in
        ''|*[!0-9]*)
            echo "--case needs a number from 1 to $TOTAL_CASES" >&2
            exit 2
            ;;
    esac
    if [ "$ONLY_CASE" -lt 1 ] || [ "$ONLY_CASE" -gt "$TOTAL_CASES" ]; then
        echo "--case needs a number from 1 to $TOTAL_CASES" >&2
        exit 2
    fi
fi

case_enabled() {
    [ -z "$ONLY_CASE" ] || [ "$ONLY_CASE" -eq "$1" ]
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

cleanup() {
    if [ -n "$QUERY_STTY" ]; then
        stty "$QUERY_STTY" 2>/dev/null || true
        QUERY_STTY=""
    fi
    # Never leave the session in a hold, alternate screen or hidden cursor.
    printf '\033[?2026l\033[?25h\033[?1049l\033[0m'
}
trap cleanup EXIT
trap 'exit 130' INT TERM

hold_on() {
    printf '\033[?2026h'
}

hold_off() {
    printf '\033[?2026l'
}

clear_screen() {
    printf '\033[H\033[2J'
}

enter_alt() {
    printf '\033[?1049h\033[H\033[2J'
}

leave_alt() {
    printf '\033[?1049l'
}

# A full-screen colour block makes any intermediate frame impossible to miss.
frame() {
    local color="$1" title="$2" detail="${3:-}"
    local cols lines i
    cols=$(tput cols 2>/dev/null || printf '80')
    lines=$(tput lines 2>/dev/null || printf '24')
    case "$cols" in ''|*[!0-9]*) cols=80 ;; esac
    case "$lines" in ''|*[!0-9]*) lines=24 ;; esac
    [ "$cols" -ge 20 ] || cols=80
    [ "$lines" -ge 5 ] || lines=24

    printf '\033[H\033[2J\033[48;5;%sm' "$color"
    for ((i = 0; i < lines; i++)); do
        printf '%*s\r\n' "$cols" ''
    done
    printf '\033[H\033[48;5;%sm\033[1;37m%-*s\033[0m\r\n' "$color" "$cols" " $title"
    if [ -n "$detail" ]; then
        printf '\033[48;5;%sm\033[37m%-*s\033[0m\r\n' "$color" "$cols" " $detail"
    fi
}

verdict() {
    local question="$1" answer=""
    printf '\n'
    if [ "$PAUSE" -eq 0 ]; then
        printf '  OBSERVE: %s\n' "$question"
        return
    fi
    printf '  %s [y/N] ' "$question"
    IFS= read -r answer || answer=""
    case "$answer" in
        y|Y|yes|YES) pass "observed behaviour matches the expectation." ;;
        *) fail "observed behaviour does not match; record the case in the report." ;;
    esac
}

# Read one DECRQM report. The response arrives on the pty as
# ESC [ ? 2026 ; 1|2 $ y. A local pty without the native bridge has no answer;
# that is an expected diagnostic result outside the app.
query_mode() {
    local saved deadline ch
    saved=$(stty -g)
    QUERY_STTY="$saved"
    stty -icanon -echo min 1 time 0
    MODE_REPLY=""
    printf '\033[?2026$p'
    deadline=$((SECONDS + 1))
    while [ "$SECONDS" -lt "$deadline" ]; do
        if IFS= read -rsn1 -t 0.1 ch; then
            MODE_REPLY+="$ch"
            case "$MODE_REPLY" in
                *'$y') break ;;
            esac
        fi
    done
    stty "$saved" 2>/dev/null || true
    QUERY_STTY=""
}

printf '\033[?25l'
clear_screen
printf '\033[1mSynchronized output (DECSET 2026) manual test\033[0m\n'
printf 'Watch for intermediate frames. The script releases the hold on exit.\n'
printf 'Final frames are drawn inside the hold; a hold longer than 1 s is released by the watchdog.\n'
sleep 1

if case_enabled 1; then
    clear_screen
    header 1 "Simple hold: BEFORE -> intermediates -> FINAL"
    note "The screen must stay on BEFORE HOLD until release, then show FINAL."
    note "FINAL is drawn inside the hold, before DECRST 2026, as real programs do."
    note "If you see INTERMEDIATE 1/2, the hold is not bridged to the renderer."
    frame 196 "BEFORE HOLD" "This frame should remain visible during the hold."
    sleep 0.8
    hold_on
    frame 46 "INTERMEDIATE 1" "This must not become visible."
    sleep 0.3
    frame 21 "INTERMEDIATE 2" "This must not become visible either."
    sleep 0.3
    frame 226 "FINAL" "Drawn while held; appears at release."
    sleep 0.1
    hold_off
    sleep 0.9
    verdict "Did BEFORE HOLD stay until release, then FINAL, with no INTERMEDIATE 1/2?"
fi

if case_enabled 2; then
    clear_screen
    header 2 "Final frame drawn while held"
    note "BASELINE is visible; FINAL FRAME is drawn inside the hold."
    frame 196 "BASELINE" "The final frame must not be lost."
    sleep 0.8
    hold_on
    frame 46 "FINAL FRAME" "This should appear only after the hold ends."
    sleep 0.8
    hold_off
    sleep 0.9
    verdict "Did BASELINE remain until FINAL FRAME appeared after the release?"
fi

if case_enabled 3; then
    clear_screen
    header 3 "Repeated h during an active hold"
    note "A second h must not nest the hold; it refreshes the 1 s watchdog."
    note "FINAL C is drawn inside the hold, so one l shows it at release."
    frame 196 "BEFORE" "One release should end the hold."
    sleep 0.6
    hold_on
    frame 46 "INTERMEDIATE A" "Must stay hidden."
    sleep 0.3
    hold_on
    frame 21 "INTERMEDIATE B" "The second h must not add a nested hold."
    sleep 0.3
    frame 226 "FINAL C" "Drawn while held; appears at release."
    sleep 0.1
    hold_off
    sleep 0.9
    verdict "Did only BEFORE and then FINAL C appear, with no nested hold or timeout?"
fi

if case_enabled 4; then
    clear_screen
    header 4 "Stray l without a hold"
    note "A reset with no active hold must be ignored."
    printf '\033[?2026l'
    frame 196 "FRAME A" "Normal output."
    sleep 0.6
    frame 21 "FRAME B" "Normal output too."
    sleep 0.6
    hold_on
    frame 46 "HIDDEN C" "Must stay hidden."
    sleep 0.4
    frame 226 "FINAL D" "Drawn while held; appears at release."
    sleep 0.1
    hold_off
    sleep 0.9
    verdict "Did A and B update normally, then HIDDEN C stay hidden and FINAL D appear at release?"
fi

if case_enabled 5; then
    clear_screen
    header 5 "Double l"
    note "The first l releases; B is drawn inside and appears at release."
    note "The second l is stray and must be ignored."
    hold_on
    frame 46 "INTERMEDIATE A" "Must stay hidden."
    sleep 0.4
    frame 21 "FRAME B" "Drawn while held; appears at first release."
    sleep 0.1
    hold_off
    sleep 0.6
    hold_off
    frame 226 "FRAME C" "Second release must not disturb the screen."
    sleep 0.9
    verdict "Did B appear at the first release and C after the stray second l, with no stuck hold?"
fi

if case_enabled 6; then
    clear_screen
    header 6 "Back-to-back holds"
    note "BETWEEN is the final frame of the first hold and must be visible between holds."
    note "FINAL2 is the final frame of the second hold."
    frame 196 "START" "First baseline."
    sleep 0.6
    hold_on
    frame 46 "HOLD1" "Must stay hidden."
    sleep 0.3
    frame 21 "BETWEEN" "Drawn while held; visible after the first release."
    sleep 0.1
    hold_off
    sleep 0.6
    hold_on
    frame 201 "HOLD2" "Must stay hidden."
    sleep 0.3
    frame 226 "FINAL2" "Drawn while held; visible after the second release."
    sleep 0.1
    hold_off
    sleep 0.9
    verdict "Did BETWEEN appear after the first release, then FINAL2 after the second, with HOLD1/HOLD2 hidden?"
fi

if case_enabled 7; then
    clear_screen
    header 7 "Fast full-frame redraw loop"
    note "Twelve frames are drawn under one hold; only BEFORE and FINAL should show."
    frame 196 "BEFORE" "No intermediate fast frame should appear."
    sleep 0.6
    hold_on
    for i in {1..12}; do
        case $((i % 5)) in
            0) color=46 ;;
            1) color=21 ;;
            2) color=201 ;;
            3) color=226 ;;
            *) color=196 ;;
        esac
        frame "$color" "FAST $i" "Must stay hidden."
        sleep 0.05
    done
    frame 226 "FINAL" "Drawn while held; appears at release."
    sleep 0.1
    hold_off
    sleep 0.9
    verdict "Were all FAST frames hidden, leaving BEFORE and then FINAL at release?"
fi

if case_enabled 8; then
    clear_screen
    header 8 "Progress-style full redraws"
    note "A progress UI changes the whole screen; only 0% and 100% should show."
    note "The whole hold is under 1 s, so the safety watchdog must not release it."
    note "100% is drawn inside the hold, before DECRST 2026."
    frame 196 "PROGRESS 0%" "Baseline before the hold."
    sleep 0.6
    hold_on
    for p in 10 25 50 75 90; do
        frame 21 "PROGRESS ${p}%" "Must stay hidden."
        sleep 0.12
    done
    frame 46 "PROGRESS 100%" "Drawn while held; appears at release."
    sleep 0.1
    hold_off
    sleep 0.9
    verdict "Did the screen stay at 0% until release, then show 100% with no intermediate percentages?"
fi

if case_enabled 9; then
    clear_screen
    enter_alt
    header 9 "Hold in the alternate screen"
    note "The same BEFORE -> hidden -> FINAL sequence must work in alternate screen."
    frame 196 "ALT BEFORE" "Alternate baseline."
    sleep 0.6
    hold_on
    frame 46 "ALT INTERMEDIATE" "Must stay hidden."
    sleep 0.4
    frame 226 "ALT FINAL" "Drawn while held; appears at release."
    sleep 0.1
    hold_off
    sleep 0.9
    verdict "In alternate screen, did ALT BEFORE stay until ALT FINAL appeared at release?"
    leave_alt
    clear_screen
fi

if case_enabled 10; then
    clear_screen
    header 10 "Switch to alternate screen during a hold"
    note "The hold captures PRIMARY BEFORE; the alternate frame is built while hidden."
    note "At release the current screen is alternate, so ALT FINAL appears; ALT RELEASE follows as normal output."
    frame 196 "PRIMARY BEFORE" "Must remain until the release."
    sleep 0.6
    hold_on
    frame 46 "ALT PARTIAL" "Must stay hidden."
    sleep 0.3
    enter_alt
    frame 21 "ALT FINAL" "Drawn while held; appears at release."
    sleep 0.3
    hold_off
    sleep 0.6
    frame 226 "ALT RELEASE" "Normal output after the hold."
    sleep 0.9
    verdict "Did PRIMARY BEFORE stay until release, then ALT FINAL appear without ALT PARTIAL? ALT RELEASE follows normally."
    leave_alt
    clear_screen
fi

if case_enabled 11; then
    if [ "$PAUSE" -eq 0 ]; then
        header 11 "Resize/font change during a hold"
        note "Skipped in --auto: this case needs a manual rotate or resize."
    else
        clear_screen
        header 11 "Resize/font change during a hold"
        note "Within the next 8 seconds, rotate the device or change the font/split-screen."
        note "Resize ends the hold by design, so RESIZE PARTIAL may appear immediately and stay visible."
        note "That is expected; AFTER RESIZE must still replace it and the screen must stay usable."
        note "If you do NOT resize, the 1 s watchdog releases the hold; do not count that as a resize pass."
        frame 196 "BEFORE RESIZE" "Rotate or resize while this is held."
        sleep 1
        hold_on
        frame 46 "RESIZE PARTIAL" "Visible after resize ends the hold; expected."
        sleep 8
        hold_off
        frame 226 "AFTER RESIZE" "Visible after the resize/release."
        sleep 0.9
        verdict "Did your actual resize end the hold (not the watchdog), show RESIZE PARTIAL, and then AFTER RESIZE?"
    fi
fi

if case_enabled 12; then
    clear_screen
    header 12 "Full reset during a hold"
    note "ESC c must end the hold and reset the terminal."
    frame 196 "BEFORE RESET" "Reset should make the next text visible."
    sleep 0.6
    hold_on
    frame 46 "HIDDEN BEFORE RESET" "Must not survive the reset."
    sleep 0.6
    printf '\033c'
    sleep 0.2
    printf '\033[?25l\033[2J\033[H'
    printf '\033[1;32mRESET RECOVERY\033[0m\n'
    printf 'The terminal is usable again.\n'
    sleep 0.9
    hold_off
    verdict "Did ESC c end the hold and show RESET RECOVERY?"
fi

if case_enabled 13; then
    clear_screen
    header 13 "Save and restore 2026 mode"
    note "?2026s saves false; h starts a hold; ?2026r restores false and releases."
    note "AFTER RESTORE is drawn inside the hold, so it appears at the restore."
    frame 196 "BEFORE SAVE" "Restore should behave like a reset."
    sleep 0.6
    printf '\033[?2026s'
    hold_on
    frame 46 "HIDDEN DURING HOLD" "Must stay hidden."
    sleep 0.3
    frame 226 "AFTER RESTORE" "Drawn while held; appears at restore."
    sleep 0.1
    printf '\033[?2026r'
    sleep 0.9
    verdict "Did HIDDEN DURING HOLD stay hidden until AFTER RESTORE appeared at the restore?"
fi

if case_enabled 14; then
    clear_screen
    header 14 "DECRQM 2026 state query"
    note "Expected replies: reset -> ?2026;2\$y, held -> ?2026;1\$y."
    note "This checks native mode state; local pty without the app has no reply."

    query_mode
    printf '  reset reply: %q\n' "$MODE_REPLY"
    case "$MODE_REPLY" in
        *'2026;2$y'*) pass "reset mode reported as 2." ;;
        *) fail "no reset report (expected ?2026;2\$y)." ;;
    esac

    hold_on
    query_mode
    printf '  held reply: %q\n' "$MODE_REPLY"
    case "$MODE_REPLY" in
        *'2026;1$y'*) pass "held mode reported as 1." ;;
        *) fail "no held report (expected ?2026;1\$y)." ;;
    esac

    hold_off
    query_mode
    printf '  released reply: %q\n' "$MODE_REPLY"
    case "$MODE_REPLY" in
        *'2026;2$y'*) pass "released mode reported as 2." ;;
        *) fail "no released report (expected ?2026;2\$y)." ;;
    esac
fi

if case_enabled 15; then
    clear_screen
    header 15 "Safety timeout without DECRST 2026"
    note "Send h, draw AFTER TIMEOUT inside the hold, then never send l."
    note "The host must release the hold after ~1 s (Ghostty sync_reset_ms) and show AFTER TIMEOUT."
    frame 196 "BEFORE TIMEOUT" "Visible before the hold."
    sleep 0.6
    hold_on
    frame 46 "AFTER TIMEOUT" "Drawn while held; only the watchdog may reveal this."
    sleep 1.4
    query_mode
    printf '  reply after timeout: %q\n' "$MODE_REPLY"
    case "$MODE_REPLY" in
        *'2026;2$y'*) pass "mode is reset after the timeout." ;;
        *) fail "no reset report after the timeout (expected ?2026;2\$y)." ;;
    esac
    verdict "Did the screen switch to AFTER TIMEOUT by itself within about 1 s, without sending l?"
fi

printf '\n\033[1mSynchronized-output test finished.\033[0m\n'
printf 'The script releases DECSET 2026 and leaves alternate screen on exit.\n'
