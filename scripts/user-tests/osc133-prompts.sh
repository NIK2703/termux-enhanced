#!/usr/bin/env bash
#
# Manual OSC 133 semantic-prompt exercise for termux-enhanced.
#
# This script only prints terminal output. It does not execute the commands it
# displays and it does not modify the shell. Run it in an interactive Termux
# session and inspect the terminal window while the script waits.
#
# The script emits prompt/input/output/end markers itself, so it can exercise
# prompt navigation and semantic selection even when the login shell has no
# OSC 133 integration. Prompt click and IME resize are most useful with a real
# shell prompt; the readline case below is an approximation that uses Bash's
# own line editor.
#
# Usage:
#   ./scripts/user-tests/osc133-prompts.sh            # pause after every case
#   ./scripts/user-tests/osc133-prompts.sh --auto     # print all cases without pausing
#   ./scripts/user-tests/osc133-prompts.sh --case 4   # run one numbered case
#
set -euo pipefail

PAUSE=1
ONLY_CASE=""

usage() {
    cat <<'EOF'
Usage: osc133-prompts.sh [--auto] [--case N]

  --auto      Do not wait for Enter; skip interactive prompt-click/IME steps.
  --case N    Run only case N (1-6).
  -h, --help  Show this help.

Configure "Previous prompt" and "Next prompt" shortcuts in Termux settings
before running case 4.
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

if [ ! -t 1 ]; then
    echo "Run this script inside an interactive Termux terminal." >&2
    exit 1
fi

if [ -n "$ONLY_CASE" ]; then
    case "$ONLY_CASE" in
        1|2|3|4|5|6) ;;
        *)
            echo "--case must be a number from 1 to 6" >&2
            exit 2
            ;;
    esac
fi

case_enabled() {
    [ -z "$ONLY_CASE" ] || [ "$ONLY_CASE" = "$1" ]
}

header() {
    printf '\n\033[1m[%s/6] %s\033[0m\n' "$1" "$2"
}

note() {
    printf '  %s\n' "$1"
}

# OSC 133 markers. ST is ESC \ ; Ghostty accepts BEL too, but ST is what most
# shell integrations use for multi-line prompt metadata.
osc() {
    printf '\033]133;%s\033\\' "$1"
}

prompt_start() {
    osc "A;cl=line"
}

input_start() {
    osc "B"
}

output_start() {
    osc "C;cmdline_url=$1"
}

command_end() {
    # OSC 133;D takes the numeric exit code as its first option. It is not
    # written as exit_code=N; Ghostty parses the first field as the number.
    osc "D;$1${2:+;err=$2}"
}

pause() {
    if [ "$PAUSE" -eq 1 ]; then
        printf '\n  Press Enter to continue... '
        IFS= read -r _ || exit 0
        printf '\n'
    else
        printf '\n'
    fi
}

printf '\033[1mOSC 133 semantic prompt manual test\033[0m\n'
printf 'The script prints fake prompts and command output. It never executes\n'
printf 'the commands shown. Use a disposable session if your shell also emits\n'
printf 'OSC 133 markers.\n'

if case_enabled 1; then
    header 1 "Successful command and semantic output"
    note "After this case, long-press the output 'hello' below the fake"
    note "prompt and use 'Select output' from the selection menu."
    note "Use 'Select line' on the command line and on the output; each"
    note "selection must stay on its own line instead of the whole block."
    prompt_start
    printf 'demo$ '
    input_start
    printf 'echo hello\n'
    output_start "echo%20hello"
    printf 'hello\n'
    command_end 0
    pause
fi

if case_enabled 2; then
    header 2 "Failed command with exit code and error"
    note "This emits exit code 7 and an error option. There is no UI for the"
    note "metadata yet; it is exposed to TerminalSessionClient consumers."
    prompt_start
    printf 'demo$ '
    input_start
    printf 'false\n'
    output_start "false"
    printf 'simulated failure\n'
    command_end 7 "permission denied"
    pause
fi

if case_enabled 3; then
    header 3 "Multi-line output for semantic selection"
    note "Long-press any output row and choose 'Select output'."
    note "The selection should cover all five output rows, not the prompt."
    note "Choose 'Select line' on one output row and check that only that"
    note "row is selected, not the other four rows."
    prompt_start
    printf 'demo$ '
    input_start
    printf 'seq 1 5\n'
    output_start "seq%201%205"
    printf '1\n2\n3\n4\n5\n'
    command_end 0
    pause
fi

if case_enabled 4; then
    header 4 "Previous/next prompt navigation"
    note "The filler creates scrollback. Use the configured previous-prompt"
    note "and next-prompt shortcuts to move between the commands below."
    for i in $(seq 1 80); do
        printf 'filler row %02d\n' "$i"
    done
    for i in 1 2 3 4; do
        prompt_start
        printf 'demo$ '
        input_start
        printf 'echo command-%s\n' "$i"
        output_start "echo%20command-$i"
        printf 'output-%s\n' "$i"
        command_end 0
    done
    note "Scroll to the bottom, then use previous prompt repeatedly."
    note "Use next prompt to return toward the live prompt."
    note "With text selected, navigation must keep the same selected text;"
    note "the handles may move off-screen, but must not jump to other rows."
    pause
fi

if case_enabled 5; then
    header 5 "Prompt click with Bash readline"
    note "Type a word, then tap at a different column on the same input line."
    note "The cursor should move there (cl=line sends left/right arrows)."
    note "Repeat with a URL-like word after disabling 'Open links on tap':"
    note "the tap must still move the prompt cursor."
    note "Hide the keyboard and tap a different column: the tap must show"
    note "the IME and still move the cursor, not lose the click to resize."
    note "Press Enter when done; the script will echo the edited line."
    if [ "$PAUSE" -eq 1 ]; then
        prompt_start
        printf 'demo$ '
        input_start
        if IFS= read -e -r -p '' answer; then
            :
        else
            answer=""
        fi
        printf '\n'
        output_start "readline%20demo"
        printf 'accepted: %s\n' "$answer"
        command_end 0
    else
        printf '  [auto] interactive readline step skipped\n'
    fi
    pause
fi

if case_enabled 6; then
    header 6 "Prompt survives IME resize"
    note "Show the soft keyboard, then hide it. The fake prompt below must"
    note "stay visible and the terminal must not clear the prompt row."
    if [ "$PAUSE" -eq 1 ]; then
        prompt_start
        printf 'demo$ '
        input_start
        printf 'show and hide the keyboard, then press Enter here...'
        IFS= read -r _ || exit 0
        printf '\n'
        command_end 0
    else
        printf '  [auto] prompt click/IME interactive step skipped\n'
    fi
    pause
fi

printf '\nOSC 133 exercise finished. The real shell prompt returns when this\n'
printf 'script exits. Remove temporary prompt shortcuts or test bindings after\n'
printf 'the manual run.\n'
