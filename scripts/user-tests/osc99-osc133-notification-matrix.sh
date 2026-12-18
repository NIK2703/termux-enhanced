#!/usr/bin/env bash
#
# Manual notification matrix for termux-enhanced.
#
# Exercises the title/body presence combinations for OSC 99 notifications and
# the command-line/status combinations for OSC 133 command-completion
# notifications. It only prints escape sequences; notifications must be checked
# visually in the Android notification shade.
#
# OSC 133 notifications are suppressed while the finishing session is the one
# on screen. Before the OSC 133 cases the script waits 6 seconds so you can
# switch to another terminal session or send Termux to the background. The
# notifications appear for the session running this script; return to it when
# asked to press Enter.
#
# Usage:
#   ./scripts/user-tests/osc99-osc133-notification-matrix.sh
#   ./scripts/user-tests/osc99-osc133-notification-matrix.sh --auto
#   ./scripts/user-tests/osc99-osc133-notification-matrix.sh --case 5
#
# Expected matrix:
#   OSC 99,  title + body        -> one card: title heading, body content
#   OSC 99,  title only          -> heading = session title, content = the title text
#   OSC 99,  body only           -> heading = session title, content = the body text
#   OSC 99,  neither             -> no new card at all
#   OSC 133, cmdline, success    -> title = command, body = localised Success
#   OSC 133, no cmdline, success -> title = session title, body = Success
#   OSC 133, cmdline, error      -> title = command, body = localised Error
#   OSC 133, no cmdline, error   -> title = session title, body = Error
#   OSC 133, cancelled           -> no notification at all
#   OSC 133, blank cmdline       -> title = session title, body = Success
#   OSC 133, multiline cmdline   -> title is the command on one line, body = Success
#   OSC 133, exit 0 + err text   -> title = command, body = localised Error
#   OSC 133, D without C         -> no notification at all
#   OSC 133, C then C            -> only the second command notifies
#   OSC 133, session on screen   -> no notification at all
#
# OSC 133 always adds a localised Success/Error body; the protocol has no
# body-less completion notification. Its combinations are therefore cmdline
# present/absent crossed with the success/error body, plus the cancelled case
# where no notification must be shown. The extra cases cover title fallback
# for a blank command line, newline sanitisation, err text with exit 0,
# missing-start/missing-end markers, and suppression while on screen.
#
# Case 15 is interactive: it asks you to return to this session before it
# sends the completion, and is skipped under --auto.
#
set -euo pipefail

PAUSE=1
ONLY_CASE=""
TOTAL_CASES=15
OSC133_SWITCH_WAIT_SECONDS=6
OSC133_BETWEEN_CASES_SECONDS=2

usage() {
    cat <<'EOF'
Usage: osc99-osc133-notification-matrix.sh [--auto] [--case N]

  --auto      Do not wait for Enter between cases. OSC 133 cases 5-14 still
              wait 6 seconds so the app can be put in the background; case 15
              is skipped because it needs this session on screen.
  --case N    Run only case N (1-15).
  -h, --help  Show this help.

Cases:
  1  OSC 99: title + body
  2  OSC 99: title only
  3  OSC 99: body only
  4  OSC 99: neither (must show nothing)
  5  OSC 133: command line title + success body
  6  OSC 133: no command line + success body (title falls back to session title)
  7  OSC 133: command line title + error body
  8  OSC 133: no command line + error body (title falls back to session title)
  9  OSC 133: cancelled command (must show nothing)
  10 OSC 133: whitespace-only command line + success body (session title fallback)
  11 OSC 133: multiline command line + success body (CR/LF replaced by spaces)
  12 OSC 133: exit code 0 with err text (error body despite exit 0)
  13 OSC 133: D without C (must show nothing)
  14 OSC 133: second C without D (only the second command notifies)
  15 OSC 133: finishing while this session is on screen (must show nothing;
              interactive, skipped under --auto)

For cases 5-14, switch to another session or background Termux during the
6-second wait. The notification is suppressed only while the finishing
session itself is on screen; case 15 checks that directly by returning here.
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

# OSC 99: ESC ] 99 ; metadata ; payload ST
osc99() {
    printf '\033]99;%s\033\\' "$1"
}

# OSC 133: ESC ] 133 ; action ST
osc133() {
    printf '\033]133;%s\033\\' "$1"
}

header() {
    printf '\n\033[1m[%s/%s] %s\033[0m\n' "$1" "$TOTAL_CASES" "$2"
}

note() {
    printf '  %s\n' "$1"
}

pause() {
    if [ "$PAUSE" -eq 1 ]; then
        printf '\n  Check the notification shade, then press Enter... '
        IFS= read -r _ || exit 0
        printf '\n'
    else
        printf '\n'
    fi
}

case_enabled() {
    [ -z "$ONLY_CASE" ] || [ "$ONLY_CASE" = "$1" ]
}

osc133_gap() {
    sleep "$OSC133_BETWEEN_CASES_SECONDS"
}

printf '\033[1mOSC 99 / OSC 133 notification matrix\033[0m\n'
printf 'Channel: Termux OSC 99 (shared with OSC 133 command notifications).\n'
printf 'Clear old test cards and turn deduplication off for this run.\n'
printf 'Prefix filters must not match these sample titles.\n'

# --- OSC 99: title/body presence combinations --------------------------------

if case_enabled 1; then
    header 1 "OSC 99: title + body"
    note "Expected: one card or toast: heading 'OSC 99 matrix title', content 'OSC 99 matrix body'."
    osc99 "i=matrix-osc99-both:o=always:p=title:d=0;OSC 99 matrix title"
    osc99 "i=matrix-osc99-both:o=always:p=body;OSC 99 matrix body"
    pause
fi

if case_enabled 2; then
    header 2 "OSC 99: title only"
    note "Expected: heading = session title, content 'OSC 99 title only', no empty second line."
    osc99 "i=matrix-osc99-title:o=always:p=title;OSC 99 title only"
    pause
fi

if case_enabled 3; then
    header 3 "OSC 99: body only"
    note "Expected: heading = session title, content 'OSC 99 body only'."
    note "The text must not be duplicated as both heading and content."
    osc99 "i=matrix-osc99-body:o=always:p=body;OSC 99 body only"
    pause
fi

if case_enabled 4; then
    header 4 "OSC 99: neither title nor body"
    note "Expected: no new card appears; the app stays responsive."
    osc99 "i=matrix-osc99-empty:o=always:p=title;"
    osc99 "i=matrix-osc99-empty:o=always:p=body;"
    pause
fi

# --- OSC 133: command-line/status combinations -------------------------------

osc133_selected=0
osc133_background_selected=0
for candidate in 5 6 7 8 9 10 11 12 13 14 15; do
    if case_enabled "$candidate"; then
        osc133_selected=1
        if [ "$candidate" -le 14 ]; then
            osc133_background_selected=1
        fi
    fi
done

if [ "$osc133_selected" -eq 1 ]; then
    printf '\n\033[1mOSC 133 command-completion notifications\033[0m\n'
    if [ "$osc133_background_selected" -eq 1 ]; then
        printf '  OSC 133 notifications are suppressed while the finishing session is on screen.\n'
        printf '  Switch to another session or send Termux to the background now.\n'
        printf '  Sending in %s seconds...\n' "$OSC133_SWITCH_WAIT_SECONDS"
        sleep "$OSC133_SWITCH_WAIT_SECONDS"
    fi

    if case_enabled 5; then
        header 5 "OSC 133: command line title + success body"
        note "Expected: title 'echo OSC133-5', body localised Success ('Выполнено' in Russian)."
        osc133 "A;cl=line"
        osc133 "B"
        osc133 "C;cmdline_url=echo%20OSC133-5"
        printf '  [5] simulated successful command with cmdline\n'
        osc133 "D;0"
        osc133_gap
    fi

    if case_enabled 6; then
        header 6 "OSC 133: no command line + success body"
        note "Expected: title is the session title (cmdline fallback), body localised Success."
        osc133 "A;cl=line"
        osc133 "B"
        osc133 "C"
        printf '  [6] simulated successful command without cmdline\n'
        osc133 "D;0"
        osc133_gap
    fi

    if case_enabled 7; then
        header 7 "OSC 133: command line title + error body"
        note "Expected: title 'false OSC133-7', body localised Error ('Ошибка' in Russian)."
        osc133 "A;cl=line"
        osc133 "B"
        osc133 "C;cmdline_url=false%20OSC133-7"
        printf '  [7] simulated failed command with cmdline\n'
        osc133 "D;1"
        osc133_gap
    fi

    if case_enabled 8; then
        header 8 "OSC 133: no command line + error body"
        note "Expected: title is the session title (cmdline fallback), body localised Error."
        osc133 "A;cl=line"
        osc133 "B"
        osc133 "C"
        printf '  [8] simulated failed command without cmdline\n'
        osc133 "D;1"
        osc133_gap
    fi

    if case_enabled 9; then
        header 9 "OSC 133: cancelled command"
        note "Expected: no notification; a new prompt cancels the command without D."
        osc133 "A;cl=line"
        osc133 "B"
        osc133 "C;cmdline_url=sleep%2030"
        printf '  [9] simulated cancelled command (new prompt, no D)\n'
        osc133 "A;cl=line"
        osc133_gap
    fi

    if case_enabled 10; then
        header 10 "OSC 133: whitespace-only command line + success body"
        note "Expected: title is the session title (blank cmdline falls back), body localised Success."
        osc133 "A;cl=line"
        osc133 "B"
        osc133 "C;cmdline_url=%20%20%20"
        printf '  [10] simulated successful command with whitespace-only cmdline\n'
        osc133 "D;0"
        osc133_gap
    fi

    if case_enabled 11; then
        header 11 "OSC 133: multiline command line + success body"
        note "Expected: title = printf 'one two three' (CR and LF each become one space)."
        note "The title must stay on one line; body localised Success."
        osc133 "A;cl=line"
        osc133 "B"
        osc133 "C;cmdline_url=printf%20'one%0Dtwo%0Athree'"
        printf '  [11] simulated successful command with CR/LF in cmdline\n'
        osc133 "D;0"
        osc133_gap
    fi

    if case_enabled 12; then
        header 12 "OSC 133: exit code 0 with err text"
        note "Expected: title 'true OSC133-12', body localised Error ('Ошибка' in Russian)."
        note "Non-empty err= must classify as an error even with exit code 0."
        osc133 "A;cl=line"
        osc133 "B"
        osc133 "C;cmdline_url=true%20OSC133-12"
        printf '  [12] simulated exit 0 with non-empty err text\n'
        osc133 "D;0;err=permission denied"
        osc133_gap
    fi

    if case_enabled 13; then
        header 13 "OSC 133: D without C"
        note "Expected: no notification; a completion without a matching start is cancelled."
        osc133 "A;cl=line"
        osc133 "B"
        printf '  [13] simulated D for a command that never sent C\n'
        osc133 "D;0"
        osc133_gap
    fi

    if case_enabled 14; then
        header 14 "OSC 133: second C without D"
        note "Expected: only one card, title 'echo OSC133-14', body localised Success."
        note "The first command is cancelled without a notification when the second C arrives."
        osc133 "A;cl=line"
        osc133 "B"
        osc133 "C;cmdline_url=sleep%2030"
        printf '  [14] first command interrupted by a second C\n'
        osc133 "C;cmdline_url=echo%20OSC133-14"
        osc133 "D;0"
        osc133_gap
    fi

    if case_enabled 15; then
        header 15 "OSC 133: finishing while this session is on screen"
        if [ "$PAUSE" -eq 1 ]; then
            note "Expected: no notification; this session must be the one on screen."
            printf '  Switch back to this session, keep it visible, then press Enter... '
            IFS= read -r _ || exit 0
            printf '\n'
            osc133 "A;cl=line"
            osc133 "B"
            osc133 "C;cmdline_url=echo%20OSC133-15"
            printf '  [15] simulated successful command while this session is visible\n'
            osc133 "D;0"
        else
            printf '  [15] skipped: --auto cannot guarantee this session is on screen\n'
        fi
    fi

    if [ "$PAUSE" -eq 1 ]; then
        printf '\n  Return to this session, check the OSC 133 notifications, then press Enter... '
        IFS= read -r _ || exit 0
        printf '\n'
    fi
fi

printf '\nNotification matrix finished.\n'
