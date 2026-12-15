#!/usr/bin/env bash
#
# Manual OSC 7501 program status exercise for termux-enhanced.
#
# This script only prints OSC 7501 reports. The user watches the overview
# card, the per-session agent sheet and the leading status indicator in the
# session tab. See docs/OSC7501_USER_TESTING.md.
#
# Usage:
#   ./scripts/user-tests/osc7501-status.sh            # pause after every case
#   ./scripts/user-tests/osc7501-status.sh --auto     # print all cases without pausing
#   ./scripts/user-tests/osc7501-status.sh --case 10  # run one numbered case
#   ./scripts/user-tests/osc7501-status.sh --hold     # keep one working record alive
#
set -euo pipefail

PAUSE=1
ONLY_CASE=""
HOLD=0
TOTAL_CASES=16

usage() {
    cat <<'EOF'
Usage: osc7501-status.sh [--auto] [--case N] [--hold]

  --auto      Do not wait for Enter between cases.
  --case N    Run only case N (1-16).
  --hold      Keep one working root record alive and cycle its progress.
              Use this while switching sessions or inspecting the overview.
              Press Ctrl-C to stop.
  -h, --help  Show this help.

Expected visuals:
  working      card line and working spinner in the session tab
  blocked      error-coloured line/row and a red ring in the session tab
  error        error-coloured line/row and a red dot in the session tab
  done         secondary-coloured sheet row and a green tab dot until seen
  idle         dimmed card line and a neutral tab dot
  clear        card line and tab indicator disappear (or OSC 133 returns)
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

if [ "$HOLD" -eq 0 ] && [ -n "$ONLY_CASE" ]; then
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

if [ ! -t 1 ]; then
    echo "Run this script inside an interactive Termux terminal." >&2
    exit 1
fi

if ! command -v base64 >/dev/null 2>&1; then
    echo "base64 is required to encode OSC 7501 title/msg values." >&2
    exit 1
fi

b64() {
    printf '%s' "$1" | base64 | tr -d '\r\n'
}

osc7501() {
    printf '\033]7501;%s\033\\' "$1"
}

osc7501_bel() {
    printf '\033]7501;%s\a' "$1"
}

# report STATE key=value...
report() {
    local state="$1"
    shift
    local body="state=${state}"
    local pair
    for pair in "$@"; do
        body="${body}:${pair}"
    done
    osc7501 "$body"
}

clear_all() {
    osc7501 "state=clear"
    sleep 0.15
}

clear_id() {
    report clear "id=$1"
    sleep 0.15
}

settle() {
    sleep 0.15
}

pause() {
    settle
    if [ "$PAUSE" -eq 1 ]; then
        printf '\n  Inspect the UI, then press Enter... '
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
    printf '\n\033[1m[%s/%s] %s\033[0m\n' "$1" "$TOTAL_CASES" "$2"
}

note() {
    printf '  %s\n' "$1"
}

cleanup() {
    osc7501 "state=clear" || true
}
trap cleanup EXIT

if [ "$HOLD" -eq 1 ]; then
    trap 'printf "\nStopped.\n"; exit 0' INT TERM
    clear_all
    printf '\033[1mHolding one working OSC 7501 record\033[0m\n'
    printf 'Switch sessions or inspect the overview, tab indicator and sheet now.\n'
    printf 'Press Ctrl-C to stop.\n'
    value=10
    while :; do
        report working \
            "app=demo" \
            "progress=$value" \
            "title=$(b64 'Agent hold')" \
            "msg=$(b64 'This session keeps a working tab indicator')"
        sleep 2
        value=$((value + 10))
        if [ "$value" -gt 90 ]; then
            value=10
        fi
    done
fi

printf '\033[1mOSC 7501 program status manual test\033[0m\n'
printf 'Terminal: TERM=%s\n' "${TERM:-unknown}"
printf 'Records are per-session. Use a second session for grouping tests.\n'
printf 'Starting from a clean state...\n'
clear_all

if case_enabled 1; then
    header 1 "Root working record with progress"
    note "Expected card line: Build workspace · Compiling 18 of 32 crates 42% · Working"
    note "Expected tab indicator: working spinner."
    note "The per-session sheet shows the same title, message, 42% and Working."
    report working \
        "app=cargo" \
        "progress=42" \
        "title=$(b64 'Build workspace')" \
        "msg=$(b64 'Compiling 18 of 32 crates')"
    pause
fi

if case_enabled 2; then
    clear_all
    header 2 "Working record with app only"
    note "Expected card line: python · Working"
    note "Expected sheet row: headline python, no supporting line, no progress bar."
    note "Expected tab indicator: working spinner."
    report working "app=python"
    pause
fi

if case_enabled 3; then
    clear_all
    header 3 "Blocked for permission, with progress"
    note "Expected card line ends with 60% · Needs approval in the error colour."
    note "Expected tab indicator: red ring (blocked)."
    note "Expected sheet row: red status, 60% progress."
    report blocked \
        "kind=permission" \
        "app=terraform" \
        "progress=60" \
        "title=$(b64 'Plan')" \
        "msg=$(b64 'Apply 3 to add, 1 to change, 0 to destroy?')"
    pause
fi

if case_enabled 4; then
    clear_all
    header 4 "Blocked for an answer, no progress"
    note "Expected card line: Confirm · Continue with the current plan? · Needs an answer"
    note "Expected sheet row: no progress bar; state label Needs an answer."
    note "Expected tab indicator: red ring (blocked)."
    report blocked \
        "kind=question" \
        "app=claude-code" \
        "title=$(b64 'Confirm')" \
        "msg=$(b64 'Continue with the current plan?')"
    pause
fi

if case_enabled 5; then
    clear_all
    header 5 "Blocked for authentication"
    note "Expected card line ends with Needs sign-in."
    note "Expected tab indicator: red ring (blocked)."
    report blocked \
        "kind=auth" \
        "app=gh" \
        "title=$(b64 'Sign in')" \
        "msg=$(b64 'Run gh auth login to continue')"
    pause
fi

if case_enabled 6; then
    clear_all
    header 6 "Blocked with an unknown kind"
    note "Expected card line ends with Needs you, not Needs approval."
    note "Unknown kinds are treated as absent; the report itself is still valid."
    note "Expected tab indicator: red ring (blocked)."
    report blocked \
        "kind=approval" \
        "app=deployer" \
        "title=$(b64 'Waiting')" \
        "msg=$(b64 'A kind from a newer revision')"
    pause
fi

if case_enabled 7; then
    clear_all
    header 7 "Done and seen-through lifecycle"
    note "Step 1: an inactive tab shows a green Done dot."
    note "Open the overview, tap the card status line, then close the sheet."
    note "Expected: after the per-session sheet opens, the tab Done dot clears."
    report done \
        "app=git" \
        "title=$(b64 'Commit created')" \
        "msg=$(b64 '3 files changed')"
    pause

    note "Step 2: the script sends the same Done record again."
    note "Expected: the green tab dot returns, because this is a newer update."
    report done \
        "app=git" \
        "title=$(b64 'Commit created')" \
        "msg=$(b64 '3 files changed')"
    pause

    note "Step 3: open the per-session sheet again."
    note "Expected: the dot clears for this session only."
    pause
fi

if case_enabled 8; then
    clear_all
    header 8 "Failed record"
    note "Expected card line ends with Failed in the error colour."
    note "Expected tab indicator: red filled dot (error)."
    note "Expected sheet row: red status; state label Failed."
    report error \
        "app=cargo" \
        "title=$(b64 'Build failed')" \
        "msg=$(b64 'error[E0308]: mismatched types')"
    pause
fi

if case_enabled 9; then
    clear_all
    header 9 "Idle record"
    note "Expected card line: Ready · Idle, dimmed."
    note "Expected tab indicator: neutral idle dot."
    report idle \
        "app=shell" \
        "title=$(b64 'Ready')" \
        "msg=$(b64 'Waiting for the next command')"
    pause
fi

if case_enabled 10; then
    clear_all
    header 10 "Record tree and urgency order"
    note "Expected card line stays on the root: Release · Pipeline running · Working."
    note "Expected tab indicator: red ring from the blocked Deploy record."
    note "Expected sheet order: Deploy first (blocked), then Build, then Release."
    note "Under Build: Tests (blocked) before Unit tests (unseen done) and Compile."
    note "US East inherits Deploy's app; root and Build are siblings, not parent/child."
    report working \
        "app=ci" \
        "title=$(b64 'Release')" \
        "msg=$(b64 'Pipeline running')"
    report working \
        "id=build" \
        "app=ci" \
        "title=$(b64 'Build')" \
        "msg=$(b64 'Compiling workspace')"
    report working \
        "id=build/compile" \
        "title=$(b64 'Compile')" \
        "msg=$(b64 'rustc main.rs')"
    report blocked \
        "id=build/test" \
        "kind=question" \
        "title=$(b64 'Tests')" \
        "msg=$(b64 'Approve the test run?')"
    report done \
        "id=build/test/unit" \
        "title=$(b64 'Unit tests')" \
        "msg=$(b64 '142 passed')"
    report blocked \
        "id=deploy" \
        "kind=permission" \
        "app=deployer" \
        "progress=25" \
        "title=$(b64 'Deploy')" \
        "msg=$(b64 'Waiting for approval')"
    report working \
        "id=deploy/us-east" \
        "progress=80" \
        "title=$(b64 'US East')" \
        "msg=$(b64 'Uploading artifacts')"
    report idle \
        "id=deploy/eu-west" \
        "title=$(b64 'EU West')" \
        "msg=$(b64 'Not started')"
    pause
fi

if case_enabled 11; then
    clear_all
    header 11 "Child record without a root record"
    note "Expected: the overview card has no text line, because only the root is shown."
    note "Expected: the tab indicator is a red ring (blocked)."
    note "Current edge: the per-session sheet has no card tap target in this case."
    report blocked \
        "id=build" \
        "kind=permission" \
        "app=ci" \
        "title=$(b64 'Approve build')" \
        "msg=$(b64 'No root record was sent')"
    pause
fi

if case_enabled 12; then
    clear_all
    header 12 "A report replaces the whole record"
    note "Before: Uploading · Sending chunks 70% · Working; tab spinner."
    report working \
        "app=uploader" \
        "progress=70" \
        "title=$(b64 'Uploading')" \
        "msg=$(b64 'Sending chunks')"
    pause

    note "After: uploader · Done."
    note "Expected: Uploading, Sending chunks and 70% are all gone; tab shows a green Done dot."
    report done "app=uploader"
    pause
fi

if case_enabled 13; then
    clear_all
    header 13 "Clear one subtree, then everything"
    note "Before: card Pipeline · Idle; tab indicator is a red ring because Tests is blocked."
    note "The sheet has Pipeline, Build (Compile, Tests), and Deploy."
    report idle \
        "app=demo" \
        "title=$(b64 'Pipeline')"
    report working \
        "id=build" \
        "title=$(b64 'Build')"
    report done \
        "id=build/compile" \
        "title=$(b64 'Compile')"
    report blocked \
        "id=build/test" \
        "kind=permission" \
        "title=$(b64 'Tests')"
    report idle \
        "id=deploy" \
        "title=$(b64 'Deploy')"
    pause

    note "Now state=clear:id=build removes Build, Compile and Tests."
    note "Expected: Pipeline and Deploy remain; the tab indicator turns into an idle dot."
    clear_id build
    pause

    note "Now state=clear removes every record."
    note "Expected: the card status line and the tab indicator disappear."
    clear_all
    pause
fi

if case_enabled 14; then
    clear_all
    header 14 "Long text, Unicode and bidi controls"
    long_title=$(printf '%*s' 180 '' | tr ' ' 'T')
    long_msg=$(printf '%*s' 300 '' | tr ' ' 'M')
    note "Expected: card line is bounded to 96 code points and ellipsized."
    note "Expected: each sheet line is one ellipsized line; the card does not grow."
    note "Expected tab indicator: working spinner."
    report working \
        "app=demo" \
        "progress=50" \
        "title=$(b64 "$long_title")" \
        "msg=$(b64 "$long_msg")"
    pause

    bidi_override=$(printf '\342\200\256')
    bidi_isolate=$(printf '\342\201\246')
    bidi_pdi=$(printf '\342\201\251')
    note "Expected: safe txt.exe · left right · Working."
    note "The bidi override and isolate must be removed, with no reversed text."
    report working \
        "app=demo" \
        "title=$(b64 "safe ${bidi_override}txt.exe")" \
        "msg=$(b64 "left ${bidi_isolate}right${bidi_pdi}")"
    pause
fi

if case_enabled 15; then
    clear_all
    header 15 "Malformed reports are discarded as a whole"
    note "Baseline: Keep me · Invalid reports must not replace this record · Needs approval."
    note "Expected tab indicator: red ring (blocked)."
    report blocked \
        "kind=permission" \
        "app=demo" \
        "title=$(b64 'Keep me')" \
        "msg=$(b64 'Invalid reports must not replace this record')"
    pause

    note "Sending a missing state, unknown state, bad id, long key, bad base64,"
    note "a control character and an over-long title. The UI must not change."
    osc7501 "app=demo"
    osc7501 "state=bogus:app=demo"
    osc7501 "state=working:id=bad//id"
    osc7501 "state=working:this_key_is_far_too_long=value"
    osc7501 "state=working:title=a"
    osc7501 "state=working:title=$(b64 $'line\nbreak')"
    too_long_title=$(printf '%*s' 200 '' | tr ' ' 'X')
    osc7501 "state=working:title=$(b64 "$too_long_title")"
    note "Expected: the baseline record is unchanged. Warnings may appear only in logs."
    pause

    note "Optional BEL check: the next valid Working report must use the BEL terminator."
    osc7501_bel "state=working:app=demo:title=$(b64 'BEL report')"
    printf '\n'
    note "Expected: BEL report · Working and a tab spinner, same as an ST-terminated report."
    pause
fi

if case_enabled 16; then
    clear_all
    header 16 "Fresh prompt drops transient records"
    note "Before: root working; tab indicator is a red ring for the blocked child."
    note "The sheet has five records: working, done, error, blocked and idle."
    report working \
        "app=demo" \
        "title=$(b64 'Root working')" \
        "msg=$(b64 'Dropped by a fresh prompt')"
    report done \
        "id=task/done" \
        "app=demo" \
        "title=$(b64 'Completed task')" \
        "msg=$(b64 'Survives a fresh prompt')"
    report error \
        "id=task/error" \
        "app=demo" \
        "title=$(b64 'Failed task')" \
        "msg=$(b64 'Survives a fresh prompt')"
    report blocked \
        "id=task/blocked" \
        "kind=permission" \
        "app=demo" \
        "title=$(b64 'Blocked task')" \
        "msg=$(b64 'Dropped by a fresh prompt')"
    report idle \
        "id=task/idle" \
        "app=demo" \
        "title=$(b64 'Idle task')" \
        "msg=$(b64 'Survives a fresh prompt')"
    pause

    note "Sending OSC 133;A to simulate a fresh shell prompt."
    printf '\033]133;A\033\\'
    printf '\n'
    sleep 0.3
    note "After: working and blocked records are gone; done, error and idle remain."
    note "The card line is gone because there is no root record."
    note "The tab indicator turns into a red dot for the error record."
    note "The per-session sheet should list Completed, Failed and Idle task."
    pause
fi

clear_all
printf '\nDone. Record results in docs/OSC7501_USER_TESTING.md.\n'
