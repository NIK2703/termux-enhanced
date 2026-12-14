#!/usr/bin/env bash
#
# Manual OSC 133 scrollbar-marks exercise for termux-enhanced.
#
# The script emits many synthetic prompt starts (OSC 133;A) and enough output
# between them to push nearly all of those prompt rows into scrollback. History
# prompts are painted in the upper track band; prompts still in the live screen
# are painted in the lower band, which is thumb-height tall.
#
# It only prints text. It does not execute the commands it displays and it does
# not modify the shell.
#
# Usage:
#   ./scripts/user-tests/osc133-scrollbar-marks.sh
#   ./scripts/user-tests/osc133-scrollbar-marks.sh --marks 120 --lines 14
#
# --marks is capped below 4096 because PromptMarksSnapshot.MAX_ROWS is 4096.
#
set -euo pipefail

MARKS=80
LINES=12

usage() {
    cat <<'EOF'
Usage: osc133-scrollbar-marks.sh [--marks N] [--lines N]

  --marks N   Number of synthetic prompts to emit (1-4095, default 80).
  --lines N   Output rows between prompts (1-500, default 12).
  -h, --help  Show this help.

Each prompt becomes one tick on the scrollbar. History prompts use the upper
track band; prompts in the live screen use the lower thumb-height band. The
run ends with a normal shell prompt, so the newest marks are visible in that
lower band.
EOF
}

while [ "$#" -gt 0 ]; do
    case "$1" in
        --marks)
            if [ "$#" -lt 2 ]; then
                echo "--marks needs a number" >&2
                exit 2
            fi
            MARKS="$2"
            shift
            ;;
        --lines)
            if [ "$#" -lt 2 ]; then
                echo "--lines needs a number" >&2
                exit 2
            fi
            LINES="$2"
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

case "$MARKS" in
    ''|*[!0-9]*)
        echo "--marks must be a number from 1 to 4095" >&2
        exit 2
        ;;
esac
case "$LINES" in
    ''|*[!0-9]*)
        echo "--lines must be a number from 1 to 500" >&2
        exit 2
        ;;
esac
if [ "$MARKS" -lt 1 ] || [ "$MARKS" -gt 4095 ]; then
    echo "--marks must be a number from 1 to 4095" >&2
    exit 2
fi
if [ "$LINES" -lt 1 ] || [ "$LINES" -gt 500 ]; then
    echo "--lines must be a number from 1 to 500" >&2
    exit 2
fi

# OSC 133 markers. ST (ESC \) is what fish and most shell integrations use.
osc() {
    printf '\033]133;%s\033\\' "$1"
}

prompt_start() {
    osc "A;click_events=1"
}

input_start() {
    osc "B"
}

output_start() {
    osc "C;cmdline_url=$1"
}

command_end() {
    osc "D;$1"
}

printf '\033[1mOSC 133 scrollbar-mark exercise\033[0m\n'
printf 'Emitting %s prompts with %s output lines each.\n' "$MARKS" "$LINES"
printf 'Scrollback is filled on purpose; history prompts paint in the upper\n'
printf 'track band and live-screen prompts paint in the lower band.\n\n'

for ((i = 1; i <= MARKS; i++)); do
    prompt_start
    printf 'demo %03d$ ' "$i"
    input_start
    printf 'run synthetic-command-%03d\n' "$i"
    output_start "run%20synthetic-command-$i"
    for ((j = 1; j <= LINES; j++)); do
        printf 'mark %03d  output %02d/%02d  scrollbar filler row\n' "$i" "$j" "$LINES"
    done
    command_end 0
done

# Leave a final prompt in the live screen so its lower-band mark is visible.
prompt_start
printf 'demo$ '
input_start
printf '# %d synthetic prompts emitted. Check the scrollbar track.\n' "$MARKS"
