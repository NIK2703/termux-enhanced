#!/usr/bin/env bash
#
# Manual OSC 133 command-status exercise for termux-enhanced.
#
# Prints synthetic OSC 133 markers and waits between the start and end markers
# so the tab status dot can be observed in each state. It does not execute the
# commands it displays and does not modify the shell.
#
# Usage:
#   ./scripts/user-tests/osc133-command-status.sh
#
# Expected tab dot:
#   running  -> foreground-coloured dot
#   success  -> green dot
#   error    -> red dot
#   unknown  -> no dot (a shell without OSC 133 integration)
#
set -euo pipefail

if [ ! -t 1 ]; then
    echo "Run this script inside an interactive Termux terminal." >&2
    exit 1
fi

# OSC 133 markers terminated with ST (ESC \). Ghostty accepts BEL too.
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
    osc "D;$1${2:+;err=$2}"
}

wait_for_dot() {
    printf '  ... waiting 3 seconds; look at this session'"'"'s tab dot ...\n'
    sleep 3
}

pause() {
    printf '\n  Press Enter to continue... '
    IFS= read -r _ || exit 0
    printf '\n'
}

printf '\033[1mOSC 133 command-status manual test\033[0m\n'
printf 'The script prints fake prompts and command output. It never executes\n'
printf 'the commands shown. Leave the terminal visible while each case waits.\n'

printf '\n\033[1m[1/3] Successful command\033[0m\n'
prompt_start
printf 'demo$ '
input_start
printf 'echo hello\n'
output_start "echo%20hello"
printf 'hello\n'
printf '  Dot should be the running colour until the end marker.\n'
wait_for_dot
command_end 0
printf '  Dot should now be green. It stays until the next command.\n'
pause

printf '\n\033[1m[2/3] Failed command\033[0m\n'
prompt_start
printf 'demo$ '
input_start
printf 'false\n'
output_start "false"
printf 'simulated failure\n'
printf '  Dot should be the running colour until the end marker.\n'
wait_for_dot
command_end 7 "permission denied"
printf '  Dot should now be red. It stays until the next command.\n'
pause

printf '\n\033[1m[3/3] Cancelled command (new prompt without D)\033[0m\n'
prompt_start
printf 'demo$ '
input_start
printf 'sleep 30\n'
output_start "sleep%2030"
printf '  Dot should be the running colour until the fake prompt returns.\n'
wait_for_dot
# A new prompt without a D must clear RUNNING instead of leaving it spinning.
prompt_start
printf 'demo$ '
input_start
printf '  Dot should be gone (unknown/cancelled), not still running.\n'
pause

printf '\nOSC 133 command-status exercise finished. The real shell prompt returns\n'
printf 'when this script exits. A shell without OSC 133 integration never shows\n'
printf 'a dot; that is the honest unknown state.\n'
