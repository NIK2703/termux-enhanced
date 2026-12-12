#!/usr/bin/env bash
#
# Manual OSC 7 reported-cwd exercise for termux-enhanced.
#
# The app parses OSC 7 on the Ghostty worker and stores the reported path as
# the session's cwd. The user-visible check is a new tab: with
# "Open a new tab in the current session's directory" enabled, the new shell
# starts in the reported directory, not in the shell's /proc cwd.
#
# The script only emits OSC 7 sequences. It cannot create tabs or read the
# app's private cwd state, so every actionable case ends with a prompt: open a
# new tab, run pwd, compare, return here and answer y/n/s.
#
# See docs/OSC7_CWD_USER_TESTING.md.
#
# Usage:
#   ./scripts/user-tests/osc7-cwd.sh            # all cases, with verdict prompts
#   ./scripts/user-tests/osc7-cwd.sh --auto     # emit cases, no verdict prompts
#   ./scripts/user-tests/osc7-cwd.sh --case 5   # one numbered case
#   ./scripts/user-tests/osc7-cwd.sh --keep     # keep the created directories
#
set -euo pipefail

PAUSE=1
ONLY_CASE=""
KEEP=0
TOTAL_CASES=19
PASS_COUNT=0
FAIL_COUNT=0
SKIP_COUNT=0

usage() {
    cat <<'EOF'
Usage: osc7-cwd.sh [--auto] [--case N] [--keep]

  --auto      Emit every enabled case and skip the y/n verdict prompts.
  --case N    Run only case N (1-19).
  --keep      Keep the temporary test directories after the script exits.
  -h, --help  Show this help.

Enable Settings -> Termux -> Display -> Tabs ->
"Open a new tab in the current session's directory" before testing.

Expected path forms:
  file://host/path            parsed as /path
  kitty-shell-cwd://host/path parsed as /path
  /path                       accepted directly
  %XX                         percent-decoded as UTF-8

Paths containing NUL/other control characters or longer than 4096 bytes
are ignored.

Cases 9-11, 13 and 15-19 emit a valid sentinel first, then an invalid or
partial OSC 7. The new tab must still inherit the sentinel: rejected
reports are ignored.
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
        --keep)
            KEEP=1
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

if [ -n "${TMPDIR:-}" ]; then
    TMP_BASE="$TMPDIR"
elif [ -d /data/data/com.termux/files/usr/tmp ]; then
    TMP_BASE=/data/data/com.termux/files/usr/tmp
else
    TMP_BASE="${HOME:-/tmp}/.cache/termux-osc7-test"
fi
mkdir -p "$TMP_BASE"
ROOT="$(cd "$TMP_BASE" && pwd -P)/termux-osc7-test-$$"
mkdir -p "$ROOT"

LOG_DIR="$TMP_BASE"
LOG_FILE="$LOG_DIR/osc7-cwd-$(date +%Y%m%d-%H%M%S).log"
if ! : > "$LOG_FILE" 2>/dev/null; then
    LOG_FILE=""
fi

cleanup() {
    if [ "$KEEP" -eq 1 ]; then
        printf '\nTest directories kept in: %s\n' "$ROOT"
    else
        rm -rf "$ROOT"
    fi
}
trap cleanup EXIT
trap 'exit 130' INT TERM

make_dir() {
    mkdir -p "$ROOT/$1"
}

make_dir file-basic
make_dir kitty-scheme
make_dir bare-path
make_dir "with space"
make_dir "кириллица"
make_dir "raw space/кириллица"
make_dir first
make_dir second
make_dir sentinel
make_dir trailing
make_dir no-host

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

skip() {
    printf '  SKIP: %s\n' "$1"
}

log_line() {
    if [ -n "$LOG_FILE" ]; then
        printf '%s\n' "$*" >> "$LOG_FILE"
    fi
}

case_enabled() {
    [ -z "$ONLY_CASE" ] || [ "$ONLY_CASE" -eq "$1" ]
}

settle() {
    # Let the worker parse the escape sequence before the user opens a tab.
    sleep 0.5
}

osc7_st() {
    printf '\033]7;%s\033\\' "$1"
    settle
}

osc7_bel() {
    printf '\033]7;%s\a' "$1"
    settle
}

new_tab_check() {
    local id="$1" expected="$2"
    printf '  Open a NEW tab with the plain + button (not the directory picker).\n'
    printf '  In the new tab run:  pwd\n'
    printf '  Expected:  %s\n' "$expected"
    if [ "$PAUSE" -eq 0 ]; then
        note "Skipped verdict in --auto: compare the new tab manually."
        SKIP_COUNT=$((SKIP_COUNT + 1))
        log_line "case $id: SKIP (auto) expected=$expected"
        printf '\n'
        return
    fi
    printf '\n  Did the new tab start in the expected directory? [y]es/[n]o/[s]kip: '
    local answer
    IFS= read -r answer || exit 0
    case "$answer" in
        y|Y)
            PASS_COUNT=$((PASS_COUNT + 1))
            pass "case $id"
            log_line "case $id: PASS"
            ;;
        n|N)
            FAIL_COUNT=$((FAIL_COUNT + 1))
            fail "case $id"
            log_line "case $id: FAIL"
            ;;
        *)
            SKIP_COUNT=$((SKIP_COUNT + 1))
            skip "case $id"
            log_line "case $id: SKIP"
            ;;
    esac
    printf '\n'
}

if case_enabled 1; then
    header 1 "No OSC 7: /proc fallback"
    note "This case emits nothing. Run it first in a fresh tab, before any other OSC 7 case."
    note "Start from a non-default directory so the result is meaningful: cd \$TMPDIR, then run the script by absolute path."
    BASELINE="$(cd "$PWD" && pwd -P)"
    note "Shell cwd (canonical): $BASELINE"
    new_tab_check 1 "$BASELINE"
fi

if case_enabled 2; then
    header 2 "file:// URL with a host"
    osc7_st "file://localhost$ROOT/file-basic"
    new_tab_check 2 "$ROOT/file-basic"
fi

if case_enabled 3; then
    header 3 "kitty-shell-cwd:// URL, BEL terminator"
    osc7_bel "kitty-shell-cwd://localhost$ROOT/kitty-scheme"
    new_tab_check 3 "$ROOT/kitty-scheme"
fi

if case_enabled 4; then
    header 4 "Bare absolute path"
    osc7_st "$ROOT/bare-path"
    new_tab_check 4 "$ROOT/bare-path"
fi

if case_enabled 5; then
    header 5 "Percent-encoded space"
    osc7_st "file://localhost$ROOT/with%20space"
    new_tab_check 5 "$ROOT/with space"
fi

if case_enabled 6; then
    header 6 "Percent-encoded UTF-8 (Cyrillic)"
    osc7_st "file://localhost$ROOT/%D0%BA%D0%B8%D1%80%D0%B8%D0%BB%D0%BB%D0%B8%D1%86%D0%B0"
    new_tab_check 6 "$ROOT/кириллица"
fi

if case_enabled 7; then
    header 7 "Raw space and Cyrillic (no percent escapes)"
    osc7_st "file://localhost$ROOT/raw space/кириллица"
    new_tab_check 7 "$ROOT/raw space/кириллица"
fi

if case_enabled 8; then
    header 8 "Last valid report wins"
    osc7_st "file://localhost$ROOT/first"
    osc7_st "file://localhost$ROOT/second"
    new_tab_check 8 "$ROOT/second"
fi

if case_enabled 9; then
    header 9 "Unsupported scheme is ignored"
    osc7_st "file://localhost$ROOT/sentinel"
    osc7_st "https://localhost$ROOT/ignored"
    new_tab_check 9 "$ROOT/sentinel"
fi

if case_enabled 10; then
    header 10 "Malformed percent escape is ignored"
    osc7_st "file://localhost$ROOT/sentinel"
    osc7_st "file://localhost$ROOT/bad%ZZ"
    new_tab_check 10 "$ROOT/sentinel"
fi

if case_enabled 11; then
    header 11 "URL without a path is ignored"
    osc7_st "file://localhost$ROOT/sentinel"
    osc7_st "file://"
    new_tab_check 11 "$ROOT/sentinel"
fi

if case_enabled 12; then
    header 12 "Trailing slash"
    osc7_st "file://localhost$ROOT/trailing/"
    new_tab_check 12 "$ROOT/trailing"
fi

if case_enabled 13; then
    header 13 "Empty URL is ignored"
    osc7_st "file://localhost$ROOT/sentinel"
    osc7_st ""
    new_tab_check 13 "$ROOT/sentinel"
fi

if case_enabled 14; then
    header 14 "file:// with an empty host"
    osc7_st "file://$ROOT/no-host"
    new_tab_check 14 "$ROOT/no-host"
fi

LONG_NAME="$(printf '%*s' 4100 '')"
LONG_NAME="${LONG_NAME// /a}"

if case_enabled 15; then
    header 15 "Percent-encoded NUL is ignored"
    osc7_st "file://localhost$ROOT/sentinel"
    osc7_st "file://localhost$ROOT/bad%00tail"
    new_tab_check 15 "$ROOT/sentinel"
fi

if case_enabled 16; then
    header 16 "Percent-encoded newline is ignored"
    osc7_st "file://localhost$ROOT/sentinel"
    osc7_st "file://localhost$ROOT/bad%0Atail"
    new_tab_check 16 "$ROOT/sentinel"
fi

if case_enabled 17; then
    header 17 "URL path longer than 4096 bytes is ignored"
    osc7_st "file://localhost$ROOT/sentinel"
    osc7_st "file://localhost$ROOT/$LONG_NAME"
    new_tab_check 17 "$ROOT/sentinel"
fi

if case_enabled 18; then
    header 18 "Bare path with a raw C1 control is ignored"
    osc7_st "$ROOT/sentinel"
    # U+009D as valid UTF-8 (C2 9D). The terminal strips raw C0 controls from
    # OSC payloads, so use a C1 control to reach ReportedCwd's validation.
    osc7_st "$ROOT/bad"$'\302\235'"tail"
    new_tab_check 18 "$ROOT/sentinel"
fi

if case_enabled 19; then
    header 19 "Bare path longer than 4096 bytes is ignored"
    osc7_st "$ROOT/sentinel"
    osc7_st "/$LONG_NAME"
    new_tab_check 19 "$ROOT/sentinel"
fi

printf '\n\033[1mOSC 7 cwd test finished.\033[0m\n'
printf '  PASS: %s  FAIL: %s  SKIP: %s\n' "$PASS_COUNT" "$FAIL_COUNT" "$SKIP_COUNT"
printf '  Setting checked: Display -> Tabs -> Open a new tab in the current session directory.\n'
printf '  If every new tab opened the default home directory, the setting is OFF.\n'
if [ -n "$LOG_FILE" ]; then
    printf '  Log: %s\n' "$LOG_FILE"
fi
if [ "$KEEP" -eq 1 ]; then
    printf '  Test directories: %s\n' "$ROOT"
fi
