#!/usr/bin/env bash
#
# Manual Kitty keyboard protocol exercise for termux-enhanced.
#
# Current implementation:
#   * the core default-pushes flags 3 (disambiguate + report_events) on the
#     primary screen at init;
#   * nativeGetKittyKeyboardFlags() reports primary OR alternate, so the Java
#     input path stays Kitty-enabled while either screen has flags;
#   * the default 3 only answer CSI ? u and keep the old KeyHandler path; full
#     Kitty encoding (press/repeat/release, alternate keys, all keys as escape
#     and associated text) starts after the program sends CSI > u, CSI < u or
#     CSI = u. That opt-in avoids turning Ctrl+C into CSI-u for a plain bash.
#
# The script queries CSI ? u, pushes/pops/sets flags, and asks the user to
# press Escape and a few ordinary keys so the encoded bytes can be checked.
# It must run inside the Termux app terminal: a local pty has no Ghostty worker
# and will not answer CSI ? u.
#
# Usage:
#   ./scripts/user-tests/kitty-escape.sh            # all cases, with key prompts
#   ./scripts/user-tests/kitty-escape.sh --auto     # query cases only, no key prompts
#   ./scripts/user-tests/kitty-escape.sh --case 3   # one numbered case
#
set -euo pipefail

PAUSE=1
ONLY_CASE=""
TOTAL_CASES=21
SAVED_STTY=""
PASS_COUNT=0
FAIL_COUNT=0
SKIP_COUNT=0
CLEARED=0
LOG_DIR="${TMPDIR:-${HOME:-/tmp}}"
LOG_FILE="$LOG_DIR/kitty-escape-$(date +%Y%m%d-%H%M%S).log"
if ! : > "$LOG_FILE" 2>/dev/null; then
    LOG_FILE=""
fi

usage() {
    cat <<'EOF'
Usage: kitty-escape.sh [--auto] [--case N]

  --auto      Run query-only checks; skip key presses and the manual resize.
  --case N    Run only case N (1-21).
  -h, --help  Show this help.

Current scope:
  Fresh primary screen answers CSI ? u with 3 (disambiguate + report_events).
  The default 3 keep the old KeyHandler path; full Kitty encoding starts after
  the program sends CSI > u, CSI < u or CSI = u. Case 15 sets all five flags
  and checks Ctrl+C and plain text. Cases 16-21 isolate flags 2, 4, 8 and 16,
  then check Enter/Tab/Backspace release suppression and report-all release.

Expected query replies:
  CSI ? u  ->  CSI ? <flags> u     (fresh primary: CSI ? 3 u)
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
# A previous interrupted run can leave the pty in raw mode; that makes every
# line overwrite the previous one. Start from a sane terminal.
stty sane 2>/dev/null || true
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
    log_line "[$1/$TOTAL_CASES] $2"
}

log_line() {
    if [ -n "$LOG_FILE" ]; then
        printf '%s\n' "$*" >> "$LOG_FILE"
    fi
}

note() {
    printf '  %s\n' "$1"
    log_line "  $1"
}

pass() {
    PASS_COUNT=$((PASS_COUNT + 1))
    printf '  PASS: %s\n' "$1"
    log_line "  PASS: $1"
}

fail() {
    FAIL_COUNT=$((FAIL_COUNT + 1))
    printf '  FAIL: %s\n' "$1"
    log_line "  FAIL: $1"
}

skip() {
    SKIP_COUNT=$((SKIP_COUNT + 1))
    printf '  SKIP: %s\n' "$1"
    log_line "  SKIP: $1"
}

restore_stty() {
    if [ -n "$SAVED_STTY" ]; then
        stty "$SAVED_STTY" 2>/dev/null || true
        SAVED_STTY=""
    fi
}

# Bring both screens to the state a fresh session has:
#   primary top = 3, alternate top = 0, primary active.
normalize_defaults() {
    printf '\033[?1049l'
    printf '\033[=0u\033[<999u\033[>3u'
    printf '\033[?1049h\033[=0u\033[<999u\033[?1049l'
    sleep 0.25
}

cleanup() {
    restore_stty
    stty sane 2>/dev/null || true
    normalize_defaults
    printf '\033[?25h\033[0m'
}
trap cleanup EXIT
trap 'exit 130' INT TERM

save_stty() {
    SAVED_STTY=$(stty -g)
}

# Consume bytes that were already queued before a query or key capture.
drain_input() {
    local _
    while IFS= read -rsn1 -t 0.02 _; do :; done || true
}

# Send CSI ? u and parse the CSI ? <flags> u reply. Prints the decimal flags,
# or nothing when the reply did not arrive.
query_flags() {
    local reply="" ch deadline
    save_stty
    stty raw -echo
    drain_input
    # Write to /dev/tty, not stdout: query_flags runs inside command
    # substitution, so stdout is a pipe and the terminal would never see it.
    printf '\033[?u' >/dev/tty
    deadline=$((SECONDS + 1))
    while [ "$SECONDS" -lt "$deadline" ]; do
        if IFS= read -rsn1 -t 0.1 ch; then
            reply+="$ch"
            case "$reply" in
                *u) break ;;
            esac
        fi
    done
    restore_stty
    if [[ "$reply" =~ ^$'\033'\[\?([0-9]+)u$ ]]; then
        printf '%s' "${BASH_REMATCH[1]}"
    fi
}

check_flags() {
    local label="$1" expected="$2" actual
    actual=$(query_flags)
    if [ "$actual" = "$expected" ]; then
        pass "$label: flags=$actual"
    else
        fail "$label: expected flags=$expected, got ${actual:-<no reply>}"
    fi
}

# Read one key press and print its bytes as lowercase hex. Uses a short
# inter-byte timeout so a lone Escape returns immediately instead of waiting
# for the full prompt timeout.
capture_key() {
    local prompt="$1" first="" ch hex="" reply=""
    save_stty
    stty raw -echo
    drain_input
    # The result (hex) is captured via command substitution, so prompts must
    # go directly to the terminal. Raw mode is already active, so a key pressed
    # right after the prompt cannot be line-buffered.
    printf '\a%s' "$prompt" >/dev/tty
    if IFS= read -rsn1 -t 20 first; then
        hex=$(printf '%02x' "'$first")
        reply="$first"
        while IFS= read -rsn1 -t 0.15 ch; do
            hex+=$(printf '%02x' "'$ch")
            reply+="$ch"
            # Stop at the first complete key sequence. With report_events the
            # release arrives right after the press; keeping it out of the
            # comparison makes the expected hex independent of typing speed.
            case "$reply" in
                $'\033['*u|$'\033['*'~'|$'\033['*[A-Za-z]) break ;;
            esac
        done
    fi
    restore_stty
    printf '\n' >/dev/tty
    printf '%s' "$hex"
}

check_key() {
    local label="$1" expected="$2" actual
    if [ "$PAUSE" -eq 0 ]; then
        skip "$label (key press needs an interactive run)"
        return
    fi
    note "$label: waiting up to 20s for the key..."
    actual=$(capture_key "  $label: press the key now... ")
    if [ "$actual" = "$expected" ]; then
        pass "$label: $actual"
    else
        fail "$label: expected $expected, got ${actual:-<no key captured within 20s>}"
    fi
}

# Read the complete key interaction, including press, repeat and release.
# A fixed window is used because the release arrives after the press on a
# separate input event; the existing capture_key stops at the first sequence.
capture_events() {
    local prompt="$1" window="${2:-2}" first="" ch hex="" deadline
    save_stty
    stty raw -echo
    drain_input
    printf '\a%s' "$prompt" >/dev/tty
    if IFS= read -rsn1 -t 20 first; then
        hex=$(printf '%02x' "'$first")
        deadline=$((SECONDS + window))
        while [ "$SECONDS" -lt "$deadline" ]; do
            if IFS= read -rsn1 -t 0.1 ch; then
                hex+=$(printf '%02x' "'$ch")
            fi
        done
    fi
    restore_stty
    printf '\n' >/dev/tty
    printf '%s' "$hex"
}

check_events() {
    local label="$1" expected="$2" window="${3:-2}" actual
    if [ "$PAUSE" -eq 0 ]; then
        skip "$label (key press needs an interactive run)"
        return
    fi
    note "$label: press and release quickly when prompted..."
    actual=$(capture_events "  $label: press and release now... " "$window")
    if [ "$actual" = "$expected" ]; then
        pass "$label: $actual"
    else
        fail "$label: expected $expected, got ${actual:-<no key captured within 20s>}"
    fi
}

kitty_push() {
    printf '\033[>%su' "$1"
    sleep 0.25
}

kitty_pop() {
    if [ "$#" -gt 0 ]; then
        printf '\033[<%su' "$1"
    else
        printf '\033[<u'
    fi
    sleep 0.25
}

kitty_set() {
    printf '\033[=%su' "$1"
    sleep 0.25
}

enter_alternate() {
    printf '\033[?1049h\033[H\033[2J'
    sleep 0.3
}

leave_alternate() {
    printf '\033[?1049l'
    sleep 0.3
}

printf '\033[?25l'
clear_screen() {
    # Clear once at startup only. Repeating 2J between cases makes the whole
    # report flash by and leaves only the final line visible.
    [ "$CLEARED" -eq 0 ] || return 0
    printf '\033[H\033[2J'
    CLEARED=1
}
clear_screen
# Ensure we query the primary screen. Do not reset flags before case 1: the
# point of case 1 is to observe the app's actual default-enhanced state.
printf '\033[?1049l'
printf '\033[?1l'
sleep 0.2
if [ "$PAUSE" -eq 0 ]; then
    MODE_LABEL="--auto (query only; key cases/resize are SKIPPED)"
else
    MODE_LABEL="interactive (waits for key presses)"
fi
printf '\033[1mKitty keyboard: default flags and Escape disambiguation\033[0m\n'
printf 'Mode: %s\n' "$MODE_LABEL"
printf 'Fresh primary expects flags=3; input uses primary OR alternate.\n'
printf 'Full encoding runs after opt-in; cases 15-21 cover flags 2/4/8/16 and release.\n'
if [ -n "$LOG_FILE" ]; then
    printf 'Results log: %s\n' "$LOG_FILE"
fi
log_line "Kitty Escape test $(date '+%Y-%m-%d %H:%M:%S') mode=$MODE_LABEL case=${ONLY_CASE:-all}"
sleep 0.8

if [ -n "$ONLY_CASE" ] && [ "$ONLY_CASE" -ne 1 ]; then
    normalize_defaults
fi

if case_enabled 1; then
    clear_screen
    header 1 "Current primary flags (fresh app expects 3)"
    note "This case runs before normalization and reports the live state."
    note "0 can mean a restored snapshot or a previous old-script cleanup; re-run after this run sets 3."
    check_flags "primary default" 3
    normalize_defaults
fi

if case_enabled 2; then
    clear_screen
    header 2 "Escape at default flags 3"
    note "Flag 1 is already set; Escape must be ESC[27u without a push."
    check_flags "normalized primary" 3
    check_key "Escape at default 3" "1b5b323775"
fi

if case_enabled 3; then
    clear_screen
    header 3 "Push flag 1 on top of default 3, then pop"
    kitty_push 1
    check_flags "after push 1" 1
    check_key "Escape with top 1" "1b5b323775"
    kitty_pop
    check_flags "after pop" 3
    check_key "Escape after pop" "1b5b323775"
fi

if case_enabled 4; then
    clear_screen
    header 4 "Modified Escape at flag 1"
    note "Use the extra-key Ctrl/Alt/Shift modifiers plus Esc, or a hardware keyboard."
    kitty_push 1
    check_flags "before modifiers" 1
    check_key "Ctrl+Escape (expect ESC[27;5u)" "1b5b32373b3575"
    check_key "Alt+Escape (expect ESC[27;3u)" "1b5b32373b3375"
    check_key "Shift+Escape (expect ESC[27;2u)" "1b5b32373b3275"
    check_key "Ctrl+Alt+Escape (expect ESC[27;7u)" "1b5b32373b3775"
    kitty_pop
fi

if case_enabled 5; then
    clear_screen
    header 5 "Disable flag 1 with CSI = 0 u"
    note "The alternate screen is 0, so clearing primary makes the Java OR 0."
    kitty_set 0
    check_flags "after set 0" 0
    check_key "Escape while disabled" "1b"
    kitty_set 3
    check_flags "restored 3" 3
    check_key "Escape restored" "1b5b323775"
fi

if case_enabled 6; then
    clear_screen
    header 6 "Stack push and pop with 0/1"
    note "Start at 0, push 1, push 0: the top is 0, then 1, then 0."
    kitty_set 0
    kitty_push 1
    kitty_push 0
    check_flags "after push 1, push 0" 0
    check_key "Escape at top 0" "1b"
    kitty_pop
    check_flags "after first pop" 1
    check_key "Escape at top 1" "1b5b323775"
    kitty_pop
    check_flags "after second pop" 0
    check_key "Escape at bottom 0" "1b"
    kitty_set 3
fi

if case_enabled 7; then
    clear_screen
    header 7 "Set flags 1, 0, and 3"
    kitty_set 1
    check_flags "after set 1" 1
    check_key "Escape at 1" "1b5b323775"
    kitty_set 0
    check_flags "after set 0" 0
    check_key "Escape at 0" "1b"
    kitty_set 3
    check_flags "after set 3" 3
    check_key "Escape at 3" "1b5b323775"
fi

if case_enabled 8; then
    clear_screen
    header 8 "Other keys are unchanged by flag 1"
    kitty_set 1
    check_flags "before ordinary keys" 1
    check_key "Enter" "0d"
    check_key "Arrow Up" "1b5b41"
    check_key "Backspace" "7f"
    check_key "letter a" "61"
    kitty_set 3
fi

if case_enabled 9; then
    clear_screen
    header 9 "Native per-screen query vs Java OR of primary+alternate"
    normalize_defaults
    note "Primary=3, alternate=0. Entering alternate must query 0."
    enter_alternate
    check_flags "alternate native flags" 0
    note "Java input flags are OR(primary=3, alternate=0)=3; Esc stays Kitty."
    check_key "Esc in alt, native 0, OR 3" "1b5b323775"
    kitty_push 1
    check_flags "alternate top 1" 1
    check_key "Esc in alt top 1" "1b5b323775"
    kitty_set 0
    leave_alternate
    check_flags "primary after alternate" 3
    check_key "Esc primary after alternate" "1b5b323775"
    note "Clear both screens; only then the Java OR becomes 0."
    kitty_set 0
    enter_alternate
    kitty_set 0
    leave_alternate
    check_flags "primary after clearing both" 0
    check_key "Esc with both 0" "1b"
    normalize_defaults
fi

if case_enabled 10; then
    clear_screen
    header 10 "Alternate-only flag 1 (primary 0)"
    normalize_defaults
    kitty_set 0
    enter_alternate
    kitty_set 1
    check_flags "alternate top 1" 1
    check_key "Esc alternate-only" "1b5b323775"
    kitty_set 0
    leave_alternate
    check_flags "primary 0" 0
    check_key "Esc primary 0" "1b"
    normalize_defaults
fi

if case_enabled 11; then
    clear_screen
    header 11 "Full reset loses the default flags"
    note "ESC c clears the screen; earlier results are saved in the log and reprinted at the end."
    note "The app pushes 3 at init, but ESC c resets to 0 and does not re-push."
    normalize_defaults
    check_flags "before reset" 3
    printf '\033c'
    sleep 0.3
    check_flags "after ESC c" 0
    check_key "Escape after reset" "1b"
    normalize_defaults
fi

if case_enabled 12; then
    clear_screen
    header 12 "Default flags survive resize"
    normalize_defaults
    check_flags "before resize" 3
    if [ "$PAUSE" -eq 0 ]; then
        skip "resize check needs an interactive run"
    else
        note "Rotate the device or resize now; waiting 8 seconds..."
        sleep 8
        check_flags "after resize" 3
        check_key "Escape after resize" "1b5b323775"
    fi
fi

if case_enabled 13; then
    clear_screen
    header 13 "Malformed and out-of-range flags"
    normalize_defaults
    check_flags "before invalid push" 3
    printf '\033[>999u'
    sleep 0.3
    check_flags "after invalid push 999" 3
    printf '\033[=32u'
    sleep 0.3
    check_flags "after invalid set 32" 3
    check_key "Escape after invalid input" "1b5b323775"
fi

if case_enabled 14; then
    clear_screen
    header 14 "Final default state"
    normalize_defaults
    check_flags "final primary" 3
    check_key "final Escape" "1b5b323775"
    note "Cleanup restores primary=3, alternate=0, cursor visible."
fi

if case_enabled 15; then
    clear_screen
    header 15 "Full Kitty protocol: all flags 31"
    note "This is the explicit opt-in path; Ctrl+C becomes a Kitty key, not 0x03."
    kitty_set 31
    check_flags "after set 31" 31
    check_key "Ctrl+C with all flags (expect ESC[99;5u)" "1b5b39393b3575"
    check_key "plain a with all flags (expect ESC[97;;97u)" "1b5b39373b3b393775"
    note "Release events are also active: Ctrl+C release is ESC[99;5:3u."
    note "The script checks only the press sequence so the result is not timing dependent."
    kitty_set 3
    check_flags "restored 3" 3
fi

if case_enabled 16; then
    clear_screen
    header 16 "Flag 2 (report event types) without flag 1"
    note "Ctrl+C is already a CSI-u key; flag 2 adds the release event type."
    note "Release C first while Ctrl stays held, so the release keeps modifier 5."
    kitty_set 2
    check_flags "after set 2" 2
    check_events "Ctrl+C press+release at flags 2" \
        "1b5b39393b35751b5b39393b353a3375" 2
    kitty_set 3
fi

if case_enabled 17; then
    clear_screen
    header 17 "Flag 4 (report alternate keys) with flag 1"
    note "Use the English (US) layout; expected codes 97/65 are Latin a/A."
    note "Shift+a keeps the unshifted key 97 and reports the shifted 65."
    kitty_set 5
    check_flags "after set 5" 5
    check_events "Shift+a at flags 1+4 (expect ESC[97:65;2u)" \
        "1b5b39373a36353b3275" 1
    kitty_set 3
fi

if case_enabled 18; then
    clear_screen
    header 18 "Flag 8 (all keys as escape) with flag 1"
    note "Enter and plain a switch from 0d/61 to CSI-u."
    kitty_set 9
    check_flags "after set 9" 9
    check_events "Enter at flags 1+8 (expect ESC[13u)" "1b5b313375" 1
    check_events "plain a at flags 1+8 (expect ESC[97u)" "1b5b393775" 1
    kitty_set 3
fi

if case_enabled 19; then
    clear_screen
    header 19 "Flag 16 (associated text) with flags 1+8"
    note "Use the English (US) layout; expected codes 97/65 are Latin a/A."
    note "The text field is appended after the key and modifiers."
    kitty_set 25
    check_flags "after set 25" 25
    check_events "plain a at flags 1+8+16 (expect ESC[97;;97u)" \
        "1b5b39373b3b393775" 1
    check_events "Shift+a at flags 1+8+16 (expect ESC[97;2;65u)" \
        "1b5b39373b323b363575" 1
    kitty_set 3
fi

if case_enabled 20; then
    clear_screen
    header 20 "Enter/Tab/Backspace releases without report-all"
    note "Flags 3 report events, but Enter, Tab and Backspace releases stay suppressed."
    kitty_set 3
    check_flags "before suppressed releases" 3
    check_events "Enter press+release at flags 3 (expect 0d only)" "0d" 1
    check_events "Tab press+release at flags 3 (expect 09 only)" "09" 1
    check_events "Backspace press+release at flags 3 (expect 7f only)" "7f" 1
fi

if case_enabled 21; then
    clear_screen
    header 21 "Enter/Tab/Backspace releases with report-all"
    note "Flags 11 add report-all, so the release event is encoded, not suppressed."
    kitty_set 11
    check_flags "after set 11" 11
    check_events "Enter press+release at flags 1+2+8" \
        "1b5b3133751b5b31333b313a3375" 2
    check_events "Tab press+release at flags 1+2+8" \
        "1b5b39751b5b393b313a3375" 2
    check_events "Backspace press+release at flags 1+2+8" \
        "1b5b313237751b5b3132373b313a3375" 2
    kitty_set 3
    check_flags "restored 3" 3
fi

# Do not clear here: the per-case output above must stay in scrollback.
printf '\n\033[1mKitty Escape test finished.\033[0m\n'
printf 'Mode: %s\n' "$MODE_LABEL"
printf 'PASS=%d FAIL=%d SKIP=%d\n' "$PASS_COUNT" "$FAIL_COUNT" "$SKIP_COUNT"
if [ -n "$LOG_FILE" ]; then
    printf 'Results log: %s\n' "$LOG_FILE"
    if [ "$FAIL_COUNT" -gt 0 ]; then
        printf '\nFAIL lines:\n'
        grep -F 'FAIL:' "$LOG_FILE" || true
    fi
    printf '\nRead the full log from a clean prompt with:\n'
    printf '  cat %q\n' "$LOG_FILE"
else
    printf 'Results log: not writable; copy the screen above.\n'
fi
printf '\nRecord the case numbers and actual hex/query replies in docs/KITTY_ESCAPE_USER_TESTING.md.\n'
