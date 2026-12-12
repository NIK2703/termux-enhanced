#!/usr/bin/env bash
#
# Manual Ghostty scroll-routing exercise for termux-enhanced.
#
# The script does not synthesize touch events. It puts the terminal into the
# mode being tested (primary, alternate screen, mouse tracking, application
# cursor keys) and decodes what the app writes to the pty when the user
# scrolls. See docs/SCROLL_ROUTING_USER_TESTING.md.
#
# Usage:
#   ./scripts/user-tests/scroll-routing.sh            # all cases, with prompts
#   ./scripts/user-tests/scroll-routing.sh --auto     # headers only; gestures skipped
#   ./scripts/user-tests/scroll-routing.sh --case 3   # one numbered case
#
set -euo pipefail

PAUSE=1
ONLY_CASE=""
TOTAL_CASES=13

STTY_SAVED=""
CAPTURING=0
WHEEL_UP=0
WHEEL_DOWN=0
X10_UP=0
X10_DOWN=0
ARROW_UP=0
ARROW_DOWN=0
APP_ARROW_UP=0
APP_ARROW_DOWN=0
OTHER_EVENTS=0
LAST_EVENTS=()

usage() {
    cat <<'EOF'
Usage: scroll-routing.sh [--auto] [--case N]

  --auto      Print all case headers without waiting for scroll gestures.
  --case N    Run only case N (1-13).
  -h, --help  Show this help.

During capture cases the script reads the pty in non-canonical mode. Press q
to finish a capture early. Ctrl-C restores the tty and leaves alternate/mouse
modes.

Expected routes:
  primary, no mouse tracking     -> viewport, no pty bytes
  primary + mouse tracking       -> SGR/X10 wheel events
  alternate + mouse tracking     -> SGR/X10 wheel events
  alternate, no mouse tracking   -> arrow keys
  alternate + DECSET 1           -> application-cursor arrows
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

mouse_off() {
    printf '\033[?1000l\033[?1002l\033[?1003l\033[?1006l'
}

mouse_sgr() {
    mouse_off
    printf '\033[?1000h\033[?1006h'
}

mouse_x10() {
    mouse_off
    printf '\033[?1000h'
}

mouse_button() {
    mouse_off
    printf '\033[?1002h\033[?1006h'
}

mouse_any() {
    mouse_off
    printf '\033[?1003h\033[?1006h'
}

app_cursor_on() {
    printf '\033[?1h'
}

app_cursor_off() {
    printf '\033[?1l'
}

primary_clean() {
    mouse_off
    app_cursor_off
    printf '\033[?1049l\033[2J\033[H'
}

enter_alt() {
    printf '\033[?1049h\033[2J\033[H'
}

leave_alt() {
    printf '\033[?1049l'
}

cleanup() {
    if [ "$CAPTURING" -eq 1 ]; then
        stty "$STTY_SAVED" 2>/dev/null || true
        STTY_SAVED=""
        CAPTURING=0
    fi
    mouse_off
    printf '\033[?1l\033[?1049l\033[?25h\033[0m'
}
trap cleanup EXIT
trap 'exit 130' INT TERM

pause() {
    if [ "$PAUSE" -eq 1 ]; then
        printf '\n  %s Press Enter... ' "${1:-Inspect the screen, then}"
        IFS= read -r _ || exit 0
        printf '\n'
    else
        printf '\n'
    fi
}

auto_skip() {
    if [ "$PAUSE" -eq 0 ]; then
        note "Skipped in --auto: this case needs a real scroll gesture."
        printf '\n'
        return 0
    fi
    return 1
}

case_enabled() {
    [ -z "$ONLY_CASE" ] || [ "$ONLY_CASE" = "$1" ]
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

print_lines() {
    local count="${1:-120}" i
    for ((i = 1; i <= count; i++)); do
        printf '%03d  route-scroll sample line ........................................\n' "$i"
    done
}

reset_counts() {
    WHEEL_UP=0
    WHEEL_DOWN=0
    X10_UP=0
    X10_DOWN=0
    ARROW_UP=0
    ARROW_DOWN=0
    APP_ARROW_UP=0
    APP_ARROW_DOWN=0
    OTHER_EVENTS=0
    LAST_EVENTS=()
}

log_event() {
    LAST_EVENTS+=("$1")
    if [ "${#LAST_EVENTS[@]}" -gt 20 ]; then
        LAST_EVENTS=("${LAST_EVENTS[@]:1}")
    fi
}

start_capture() {
    STTY_SAVED=$(stty -g)
    stty -icanon -echo min 1 time 0
    CAPTURING=1
    reset_counts
}

stop_capture() {
    if [ "$CAPTURING" -eq 1 ]; then
        stty "$STTY_SAVED" 2>/dev/null || true
        STTY_SAVED=""
        CAPTURING=0
    fi
}

check_wheel() {
    if [ $((WHEEL_UP + WHEEL_DOWN)) -gt 0 ]; then
        pass "received SGR wheel events (up=$WHEEL_UP, down=$WHEEL_DOWN)."
    else
        fail "no SGR wheel events; route may be viewport/keys, or tracking was not active."
    fi
}

check_x10() {
    if [ $((X10_UP + X10_DOWN)) -gt 0 ]; then
        pass "received X10 wheel events (up=$X10_UP, down=$X10_DOWN)."
    else
        fail "no X10 wheel events; SGR format may still be active."
    fi
}

check_arrow() {
    if [ $((ARROW_UP + ARROW_DOWN)) -gt 0 ]; then
        pass "received normal arrow keys (up=$ARROW_UP, down=$ARROW_DOWN)."
    else
        fail "no normal arrow keys; mouse tracking may still be on."
    fi
}

check_app_arrow() {
    if [ $((APP_ARROW_UP + APP_ARROW_DOWN)) -gt 0 ]; then
        pass "received application-cursor arrows (up=$APP_ARROW_UP, down=$APP_ARROW_DOWN)."
    else
        fail "no application-cursor arrows; DECSET 1 may not have reached the worker."
    fi
}

check_no_bytes() {
    # Plain typed characters are not a routing verdict; only protocol events count.
    local total=$((WHEEL_UP + WHEEL_DOWN + X10_UP + X10_DOWN + ARROW_UP + ARROW_DOWN + APP_ARROW_UP + APP_ARROW_DOWN))
    if [ "$total" -eq 0 ]; then
        pass "viewport route wrote no mouse/arrow events to the pty."
    else
        fail "viewport route wrote $total mouse/arrow event(s); mouse/keys mode may be stuck."
    fi
}

report_wheel() {
    local direction="$1" button="$2" x="$3" y="$4"
    if [ "$direction" = "up" ]; then
        WHEEL_UP=$((WHEEL_UP + 1))
    else
        WHEEL_DOWN=$((WHEEL_DOWN + 1))
    fi
    log_event "SGR wheel $direction"
    printf '  MOUSE WHEEL %s  button=%s x=%s y=%s\n' "${direction^^}" "$button" "$x" "$y"
}

report_x10_wheel() {
    local direction="$1" button="$2" x="$3" y="$4"
    if [ "$direction" = "up" ]; then
        X10_UP=$((X10_UP + 1))
    else
        X10_DOWN=$((X10_DOWN + 1))
    fi
    log_event "X10 wheel $direction"
    printf '  X10 WHEEL %s  button=%s x=%s y=%s\n' "${direction^^}" "$button" "$x" "$y"
}

report_sequence() {
    local seq="$1"
    local body button rest x y final b code

    case "$seq" in
        $'\033[A')
            ARROW_UP=$((ARROW_UP + 1))
            log_event "arrow up"
            printf '  ARROW UP\n'
            ;;
        $'\033[B')
            ARROW_DOWN=$((ARROW_DOWN + 1))
            log_event "arrow down"
            printf '  ARROW DOWN\n'
            ;;
        $'\033OA')
            APP_ARROW_UP=$((APP_ARROW_UP + 1))
            log_event "app arrow up"
            printf '  APPLICATION ARROW UP\n'
            ;;
        $'\033OB')
            APP_ARROW_DOWN=$((APP_ARROW_DOWN + 1))
            log_event "app arrow down"
            printf '  APPLICATION ARROW DOWN\n'
            ;;
        $'\033[<'*[Mm])
            body="${seq#$'\033[<'}"
            final="${body: -1}"
            body="${body%?}"
            button="${body%%;*}"
            rest="${body#*;}"
            x="${rest%%;*}"
            y="${rest#*;}"
            if [ "$final" = "m" ]; then
                log_event "SGR release $button"
                printf '  MOUSE RELEASE button=%s x=%s y=%s\n' "$button" "$x" "$y"
            elif [ "$button" -ge 64 ] && [ "$button" -lt 128 ]; then
                case $((button & 3)) in
                    0) report_wheel up "$button" "$x" "$y" ;;
                    1) report_wheel down "$button" "$x" "$y" ;;
                    *)
                        OTHER_EVENTS=$((OTHER_EVENTS + 1))
                        log_event "SGR wheel-other $button"
                        printf '  MOUSE WHEEL-OTHER button=%s x=%s y=%s\n' "$button" "$x" "$y"
                        ;;
                esac
            else
                OTHER_EVENTS=$((OTHER_EVENTS + 1))
                log_event "SGR button $button"
                printf '  MOUSE BUTTON button=%s x=%s y=%s\n' "$button" "$x" "$y"
            fi
            ;;
        $'\033[M'???)
            b="${seq:3:1}"
            code=$(( $(LC_ALL=C printf '%d' "'$b") - 32 ))
            x=$(( $(LC_ALL=C printf '%d' "'${seq:4:1}") - 32 ))
            y=$(( $(LC_ALL=C printf '%d' "'${seq:5:1}") - 32 ))
            case "$code" in
                64) report_x10_wheel up "$code" "$x" "$y" ;;
                65) report_x10_wheel down "$code" "$x" "$y" ;;
                *)
                    OTHER_EVENTS=$((OTHER_EVENTS + 1))
                    log_event "X10 event $code"
                    printf '  X10 EVENT button=%s x=%s y=%s\n' "$code" "$x" "$y"
                    ;;
            esac
            ;;
        *)
            OTHER_EVENTS=$((OTHER_EVENTS + 1))
            log_event "other"
            printf '  OTHER SEQUENCE: %q\n' "$seq"
            ;;
    esac
}

read_escape_sequence() {
    local seq=$'\033' ch i
    for ((i = 0; i < 24; i++)); do
        if ! IFS= read -rsn1 -t 0.05 ch; then
            break
        fi
        seq+="$ch"
        case "$seq" in
            $'\033[A'|$'\033[B'|$'\033[C'|$'\033[D'|$'\033OA'|$'\033OB'|$'\033OC'|$'\033OD')
                break
                ;;
            $'\033[<'*[Mm])
                break
                ;;
            $'\033[M'???)
                break
                ;;
        esac
    done
    report_sequence "$seq"
}

print_capture_summary() {
    local i first start
    printf '  Captured: SGR wheel %d/%d, X10 wheel %d/%d, arrows %d/%d, app arrows %d/%d, other %d.\n' \
        "$WHEEL_UP" "$WHEEL_DOWN" "$X10_UP" "$X10_DOWN" \
        "$ARROW_UP" "$ARROW_DOWN" "$APP_ARROW_UP" "$APP_ARROW_DOWN" "$OTHER_EVENTS"
    printf '  Last events:'
    if [ "${#LAST_EVENTS[@]}" -eq 0 ]; then
        printf ' (none)'
    else
        start=$((${#LAST_EVENTS[@]} - 10))
        [ "$start" -ge 0 ] || start=0
        for ((i = start; i < ${#LAST_EVENTS[@]}; i++)); do
            printf ' %s;' "${LAST_EVENTS[$i]}"
        done
    fi
    printf '\n'
}

capture_loop() {
    local seconds="${1:-25}"
    local deadline=$((SECONDS + seconds)) ch
    while [ "$SECONDS" -lt "$deadline" ]; do
        if ! IFS= read -rsn1 -t 0.25 ch; then
            continue
        fi
        case "$ch" in
            q|Q)
                break
                ;;
            $'\033')
                read_escape_sequence
                ;;
            $'\r'|$'\n')
                ;;
            *)
                OTHER_EVENTS=$((OTHER_EVENTS + 1))
                log_event "input $ch"
                printf '  INPUT: %q\n' "$ch"
                ;;
        esac
    done
    print_capture_summary
}

run_capture() {
    start_capture
    capture_loop "${1:-25}"
    stop_capture
}

printf '\033[1mGhostty scroll-routing manual test\033[0m\n'
printf 'Terminal: TERM=%s, COLUMNS=%s\n' "${TERM:-unknown}" "${COLUMNS:-unknown}"
printf 'The script sets alternate/mouse modes and decodes what the app sends to the pty.\n'
printf 'Do not use text selection during the test; press q to finish a capture.\n'

if case_enabled 1; then
    primary_clean
    header 1 "Primary screen: viewport route"
    if ! auto_skip; then
        note "Scroll up and down through the printed history."
        note "Expected: the history moves and no mouse/arrow bytes are written to the pty."
        print_lines 120
        pause "Scroll the history, then"
        printf '  Record whether the viewport moved: '
        IFS= read -r answer || answer=""
        case "$answer" in
            y|Y|yes|YES) pass "viewport moved under the primary-screen route." ;;
            *) note "No automatic verdict; record the observed result manually." ;;
        esac
    fi
fi

if case_enabled 2; then
    if [ "$PAUSE" -eq 0 ]; then
        header 2 "Primary screen + SGR mouse tracking"
        note "Skipped in --auto: this case needs a real scroll gesture."
    else
        primary_clean
        header 2 "Primary screen + SGR mouse tracking"
        mouse_sgr
        note "Scroll or use the wheel. Expected: SGR wheel events; history stays put."
        sleep 0.4
        printf '  Scroll now; press q to finish... '
        run_capture 25
        mouse_off
        check_wheel
    fi
fi

if case_enabled 3; then
    if [ "$PAUSE" -eq 0 ]; then
        header 3 "Alternate screen + SGR mouse tracking"
        note "Skipped in --auto: this case needs a real scroll gesture."
    else
        primary_clean
        enter_alt
        header 3 "Alternate screen + SGR mouse tracking"
        mouse_sgr
        note "Scroll or use the wheel. Expected: SGR wheel events, not arrows."
        sleep 0.4
        printf '  Scroll now; press q to finish... '
        run_capture 25
        mouse_off
        leave_alt
        check_wheel
    fi
fi

if case_enabled 4; then
    if [ "$PAUSE" -eq 0 ]; then
        header 4 "Alternate screen: arrow-key route"
        note "Skipped in --auto: this case needs a real scroll gesture."
    else
        primary_clean
        enter_alt
        header 4 "Alternate screen: arrow-key route"
        mouse_off
        app_cursor_off
        note "Scroll. Expected: ESC [ A / ESC [ B; no wheel events."
        sleep 0.4
        printf '  Scroll now; press q to finish... '
        run_capture 25
        leave_alt
        check_arrow
    fi
fi

if case_enabled 5; then
    if [ "$PAUSE" -eq 0 ]; then
        header 5 "Alternate + DECSET 1: application-cursor arrows"
        note "Skipped in --auto: this case needs a real scroll gesture."
    else
        primary_clean
        enter_alt
        header 5 "Alternate + DECSET 1: application-cursor arrows"
        mouse_off
        app_cursor_on
        note "Scroll. Expected: ESC O A / ESC O B; no wheel events."
        sleep 0.4
        printf '  Scroll now; press q to finish... '
        run_capture 25
        app_cursor_off
        leave_alt
        check_app_arrow
    fi
fi

if case_enabled 6; then
    if [ "$PAUSE" -eq 0 ]; then
        header 6 "Primary + X10 mouse format"
        note "Skipped in --auto: this case needs a real scroll gesture."
    else
        primary_clean
        header 6 "Primary + X10 mouse format"
        mouse_x10
        note "Scroll. Expected: ESC [ M plus three bytes, not SGR."
        sleep 0.4
        printf '  Scroll now; press q to finish... '
        run_capture 25
        mouse_off
        check_x10
    fi
fi

if case_enabled 7; then
    if [ "$PAUSE" -eq 0 ]; then
        header 7 "Mouse tracking variants 1002 / 1003"
        note "Skipped in --auto: this case needs a real scroll gesture."
    else
        primary_clean
        header 7 "Mouse tracking variants 1002 / 1003"
        note "First: DECSET 1002 (button-event tracking)."
        mouse_button
        sleep 0.4
        printf '  Scroll now; press q to finish... '
        run_capture 20
        mouse_off
        check_wheel
        note "Second: DECSET 1003 (any-event tracking)."
        mouse_any
        sleep 0.4
        printf '  Scroll now; press q to finish... '
        run_capture 20
        mouse_off
        check_wheel
    fi
fi

if case_enabled 8; then
    if [ "$PAUSE" -eq 0 ]; then
        header 8 "Fling in alternate + mouse routing"
        note "Skipped in --auto: this case needs a real scroll gesture."
    else
        primary_clean
        enter_alt
        header 8 "Fling in alternate + mouse routing"
        mouse_sgr
        note "Flick quickly, then release. Expected: a burst of wheel events, no viewport jump."
        sleep 0.4
        printf '  Fling now; press q after the burst... '
        run_capture 25
        mouse_off
        leave_alt
        if [ $((WHEEL_UP + WHEEL_DOWN)) -gt 1 ]; then
            pass "fling produced $((WHEEL_UP + WHEEL_DOWN)) wheel events."
        else
            note "Fewer than two wheel events; record whether the fling was absorbed by a boundary."
        fi
    fi
fi

if case_enabled 9; then
    primary_clean
    header 9 "Fling in the primary transcript"
    if ! auto_skip; then
        note "Flick quickly, then release. Expected: smooth momentum in the history."
        note "No mouse/arrow bytes should be written; the viewport owns the fling."
        print_lines 150
        pause "Fling the history, then"
        note "Record whether momentum and the final position were correct."
    fi
fi

if case_enabled 10; then
    if [ "$PAUSE" -eq 0 ]; then
        header 10 "Rapid reversal and per-request queue"
        note "Skipped in --auto: this case needs a real scroll gesture."
    else
        primary_clean
        header 10 "Rapid reversal and per-request queue"
        mouse_sgr
        note "Quickly scroll up, down, up. Expected: events match the gesture order."
        note "No stuck offset, no double scroll, and the last event follows the last swipe."
        sleep 0.4
        printf '  Reverse direction now; press q to finish... '
        run_capture 25
        mouse_off
        check_wheel
        note "Read the Last events line above to verify up/down ordering."
    fi
fi

if case_enabled 11; then
    primary_clean
    header 11 "Output while scrolled up"
    if ! auto_skip; then
        note "Scroll up while background output is still arriving."
        note "Expected: the viewport keeps the same logical rows and does not jump to the bottom."
        print_lines 120
        (
            i=0
            while [ "$i" -lt 80 ]; do
                i=$((i + 1))
                printf 'live-output %03d while scrolled\n' "$i"
                sleep 0.05
            done
        ) &
        writer=$!
        pause "Scroll up and watch the background output, then"
        wait "$writer" 2>/dev/null || true
        note "Record whether the viewport stayed on the same history rows."
    fi
fi

if case_enabled 12; then
    primary_clean
    header 12 "Resize and font change while scrolled"
    if ! auto_skip; then
        note "Scroll up, then rotate the device, change font size or resize split-screen."
        note "Expected: the position is clamped, content is not lost and the app does not crash."
        print_lines 120
        pause "Scroll, rotate/resize, then"
        note "Record the resulting top row and whether scrolling still works."
    fi
fi

if case_enabled 13; then
    if [ "$PAUSE" -eq 0 ]; then
        header 13 "Mode switch back to primary"
        note "Skipped in --auto: this case needs a real scroll gesture."
    else
        primary_clean
        enter_alt
        header 13 "Mode switch: alternate + mouse, then primary"
        mouse_sgr
        note "First scroll in alternate + mouse. Expected: wheel events."
        sleep 0.4
        printf '  Scroll now; press q to finish... '
        run_capture 15
        mouse_off
        leave_alt
        check_wheel
        primary_clean
        note "Now on primary without mouse tracking. Scroll the printed history."
        note "Expected: no pty bytes and a moving viewport."
        print_lines 120
        printf '  Scroll now; press q to finish... '
        run_capture 8
        check_no_bytes
    fi
fi

printf '\n\033[1mScroll-routing test finished.\033[0m\n'
printf 'If mouse tracking or alternate screen looks stuck, run: reset\n'
