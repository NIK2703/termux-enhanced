#!/usr/bin/env bash
#
# Manual check for Ghostty VT state snapshot / restore in termux-enhanced.
#
# Snapshots are kept only in process memory and are never written to disk:
#   - leaving the app captures the live Ghostty VT state asynchronously
#     (2 s timeout, 16 MiB per session / 32 MiB total cap);
#   - a session recreated in the same process from the saved tab snapshot
#     restores the captured screen once its backend is ready;
#   - on a missing, malformed or timed-out snapshot the new session keeps a
#     clean terminal instead of failing.
#
# Usage:
#   ./scripts/user-tests/state-snapshot.sh
#
set -euo pipefail

if [ -t 1 ]; then
    BOLD=$'\e[1m'
    DIM=$'\e[2m'
    RESET=$'\e[0m'
else
    BOLD=""
    DIM=""
    RESET=""
fi

trap 'printf "\e[0m"' EXIT

section() {
    printf '\n%s%s%s\n' "$BOLD" "$1" "$RESET"
    printf '%s%s%s\n' "$DIM" "------------------------------------------------------------" "$RESET"
}

row() {
    printf '  %-29s %b%s\n' "$1" "$2" "$RESET"
}

printf '%sVT state snapshot / restore (in-memory only)%s\n' "$BOLD" "$RESET"

section "1. Rotation / activity recreation (live session)"
printf '  Run `top` or `vim` in this tab, then rotate the device (or change\n'
printf '  Display -> Theme while the terminal is open).\n'
row "same screen" '  top/vim stays painted with the same cursor and scroll position.'
row "no blank flash" '  no long black frame while the activity rebuilds.'
row "multi-tab" '  repeat with two tabs: both keep their own live contents.'

section "2. Background / foreground (asynchronous capture)"
printf '  Return to the shell, then press Home (or switch apps) and come back.\n'
row "no UI stall" '  backgrounding stays responsive; capture never blocks onStop.'
row "restored view" '  cursor, colors, scrollback and current screen are intact.'
row "no stale copy" '  output typed after returning appends normally.'

section "3. Process death (disk storage disabled)"
printf '  Enable Display -> Terminal -> Restore tabs on launch.\n'
printf '  Print a distinctive marker (e.g. `echo VT_SNAPSHOT_OLD_SCREEN`), then\n'
printf '  swipe the app from recents (or force-stop it) and launch it again.\n'
row "tabs/cwd restored" '  the saved tabs reopen in their working directories.'
row "screen is clean" '  the old marker is NOT restored; a fresh shell prompt appears.'
printf '  This proves VT snapshot bytes stay out of SharedPreferences/disk.\n'

section "4. Kitty images (optional)"
printf '  Run ./scripts/user-tests/kitty-images.sh and show an image, then rotate\n'
printf '  or background/foreground the app.\n'
row "image stays painted" '  image remains aligned to the cell grid after reattach.'
row "same-process restore" '  if the session is rebuilt in-process, the image returns from'
row "snapshot" '  the serialized VT state (payload limit applies).'

section "5. Failure fallback"
printf '  No manual corruption is needed: an oversized, malformed or timed-out\n'
printf '  snapshot is dropped by TerminalStateSnapshotStore and the restored tab\n'
printf '  simply shows a clean terminal. A session closed from the tab strip or\n'
printf '  overview drops its stored snapshot immediately.\n'

printf '\n%sDone.%s\n' "$DIM" "$RESET"
