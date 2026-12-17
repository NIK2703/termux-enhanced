#!/usr/bin/env bash
#
# Manual Kitty graphics/images exercise for termux-enhanced.
#
# The script only writes Kitty graphics (APC G) sequences to the terminal.
# The user watches the image layer in the terminal and, for the cases marked
# as interactive, scrolls, rotates the device, changes the font size or opens
# the session overview. See docs/KITTY_IMAGES_USER_TESTING.md.
#
# Usage:
#   ./scripts/user-tests/kitty-images.sh            # pause after every case
#   ./scripts/user-tests/kitty-images.sh --auto     # emit non-interactive cases
#   ./scripts/user-tests/kitty-images.sh --case 12  # one numbered case
#   ./scripts/user-tests/kitty-images.sh --hold     # keep one image updated
#
set -euo pipefail

PAUSE=1
ONLY_CASE=""
HOLD=0
TOTAL_CASES=28
STTY_SAVED=""
CAPTURED=""
TEMP_FILE=""

# 32x32 RGBA PNG: red/green/blue/yellow quadrants with a white cross and a
# black border. The orientation is obvious after rotation or scaling.
PNG_CHECK_B64='iVBORw0KGgoAAAANSUhEUgAAACAAAAAgCAYAAABzenr0AAAAQklEQVR42u3SMQoAIAwEwf3/pyNYSFqDcBZ7YfspAlDhqJrWxuQECBAgQICAfwChCTiABy+wv+A2AQIECBAgoAFyLQfHegUjXHyDAAAAAElFTkSuQmCC'
# 32x32 RGBA PNG with transparent border and a translucent green ring.
PNG_ALPHA_B64='iVBORw0KGgoAAAANSUhEUgAAACAAAAAgCAYAAABzenr0AAAAfklEQVR42u2X0QkAIAgFHbH9aZdaoMJnmo9Q6Lc7hUxFKtAY0o4nDRwmgoJdRW7hVxKHC0eTvjp+EiBYLWKFa8EqEVTACt9KvMreVgVnOFaFgOyxKgTB9VUogRJgE3j/DNMbEUUrTv+MKL7j9IGEYiSjGEopxnKKxYRmNfs1JiLVNeVq5d8SAAAAAElFTkSuQmCC'
# 64x16: red left, green right, blue bottom stripe.
PNG_WIDE_B64='iVBORw0KGgoAAAANSUhEUgAAAEAAAAAQCAYAAACm53kpAAAAM0lEQVR42u3QAQkAAAwCQfuX3mI42CEfwMsk0+zAAAAAAAAAAAAAAAB4CVD+fyAAAF4DLBOQ+GprnMCCAAAAAElFTkSuQmCC'
# 16x64: red top, green bottom, blue right stripe.
PNG_TALL_B64='iVBORw0KGgoAAAANSUhEUgAAABAAAABACAYAAAATffeWAAAAMklEQVR42u3MoQ0AAAwCQfZfmg5QVdtcyBvEpUkvrQsAAAAAAMA7ID0OAAAAAADAd2AAXvH4ajIPctUAAAAASUVORK5CYII='
# 4x4 raw RGB: four quadrants, three bytes per pixel.
RGB4_B64='/wAA/wAAAP8AAP8A/wAA/wAAAP8AAP8AAAD/AAD/////////AAD/AAD/////////'
# 4x4 raw RGBA: opaque red left half, fully transparent green right half.
RGBA4_B64='/wAA//8AAP8A/wAAAP8AAP8AAP//AAD/AP8AAAD/AAD/AAD//wAA/wD/AAAA/wAA/wAA//8AAP8A/wAAAP8AAA=='
# 4x4 raw RGBA animation frames: opaque red and opaque green.
ANIM_RED_B64='/wAA//8AAP//AAD//wAA//8AAP//AAD//wAA//8AAP//AAD//wAA//8AAP//AAD//wAA//8AAP//AAD//wAA/w=='
ANIM_GREEN_B64='AP8A/wD/AP8A/wD/AP8A/wD/AP8A/wD/AP8A/wD/AP8A/wD/AP8A/wD/AP8A/wD/AP8A/wD/AP8A/wD/AP8A/w=='

# Kitty placeholder cells for a 4x2 virtual placement, image id 1.
# The image id is encoded in the foreground colour; each cell carries a row
# and column diacritic. These are the exact pairs used by the Ghostty tests.
PLACEHOLDER_ROW0=$'\U0010EEEE\U00000305\U00000305\U0010EEEE\U00000305\U0000030D\U0010EEEE\U00000305\U0000030E\U0010EEEE\U00000305\U00000310'
PLACEHOLDER_ROW1=$'\U0010EEEE\U0000030D\U00000305\U0010EEEE\U0000030D\U0000030D\U0010EEEE\U0000030D\U0000030E\U0010EEEE\U0000030D\U00000310'

usage() {
    cat <<'EOF'
Usage: kitty-images.sh [--auto] [--case N] [--hold]

  --auto      Do not wait for Enter between cases. Cases that need scrolling,
              rotation, font changes or an explicit alt-screen check are
              skipped.
  --case N    Run only case N (1-28).
  --hold      Keep one image on screen and swap it every 2 seconds. Use this
              while switching tabs, opening the overview or changing the font.
              Press Ctrl-C to stop.
  -h, --help  Show this help.

The script sends q=2 on normal graphics commands so the terminal does not
write OK responses back into the pty. Case 20 sends a support query and
reads the response with stty -icanon -echo.

Interactive cases:
  16  scroll the image into scrollback and back
  17  rotate the device, change font size or split-screen resize
  18  switch between the primary and alternate screens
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

if [ ! -t 0 ] || [ ! -t 1 ]; then
    echo "Run this script inside an interactive Termux terminal." >&2
    exit 1
fi
if ! command -v base64 >/dev/null 2>&1; then
    echo "base64 is required to encode Kitty image payloads." >&2
    exit 1
fi
if ! command -v od >/dev/null 2>&1; then
    echo "od is required to print captured query responses." >&2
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

if [ -n "${TMPDIR:-}" ]; then
    TMP_BASE="$TMPDIR"
elif [ -d /data/data/com.termux/files/usr/tmp ]; then
    TMP_BASE=/data/data/com.termux/files/usr/tmp
else
    TMP_BASE="${HOME:-/tmp}/.cache/termux-kitty-test"
fi
if ! mkdir -p "$TMP_BASE" 2>/dev/null; then
    TMP_BASE="${HOME:-/tmp}/.cache/termux-kitty-test"
    mkdir -p "$TMP_BASE"
fi
# Keep scripts out of the way but never collide with another run.
TMP_DIR="$TMP_BASE/termux-kitty-test-$$"
mkdir -p "$TMP_DIR"

cleanup() {
    if [ -n "$STTY_SAVED" ]; then
        stty "$STTY_SAVED" 2>/dev/null || true
        STTY_SAVED=""
    fi
    # Leave the alternate screen and remove the test images. This is safe
    # when the terminal is already on the primary screen.
    printf '\033[?1049l\033_Ga=d,d=A,q=2\033\\\033[0m'
    rm -f "$TEMP_FILE"
    rm -rf "$TMP_DIR"
}
trap cleanup EXIT
trap 'exit 130' INT TERM

kitty() {
    printf '\033_G%s\033\\' "$1"
}

kitty_payload() {
    printf '\033_G%s;%s\033\\' "$1" "$2"
}

b64file() {
    base64 < "$1" | tr -d '\r\n'
}

write_png() {
    local name="$1" data="$2"
    printf '%s' "$data" | base64 -d > "$TMP_DIR/$name"
}

reset_scene() {
    kitty 'a=d,d=A,q=2'
    printf '\033[2J\033[H'
}

goto() {
    printf '\033[%s;%sH' "$1" "$2"
}

pass() {
    printf '  PASS: %s\n' "$1"
}

fail() {
    printf '  FAIL: %s\n' "$1"
}

hex() {
    printf '%s' "$1" | od -An -tx1 | tr -d '\n'
}

pause() {
    if [ "$PAUSE" -eq 1 ]; then
        printf '\n  Inspect the image layer, then press Enter... '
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

interactive_only() {
    if [ "$PAUSE" -eq 0 ]; then
        note "Skipped in --auto: this case needs a user action."
        printf '\n'
        return 1
    fi
    return 0
}

# Send base64 data in chunks. The first chunk carries all metadata; the
# final chunk has m=0. Chunk sizes stay on a 4-character boundary so every
# chunk is a complete base64 group.
send_chunked() {
    local control="$1" data="$2" chunk="${3:-64}"
    local total="${#data}" offset=0 part more
    local first=1
    while [ "$offset" -lt "$total" ]; do
        part="${data:$offset:$chunk}"
        more=0
        if [ $((offset + ${#part})) -lt "$total" ]; then
            more=1
        fi
        if [ "$first" -eq 1 ]; then
            kitty_payload "$control,m=$more" "$part"
            first=0
        else
            kitty_payload "m=$more" "$part"
        fi
        offset=$((offset + ${#part}))
    done
}

# Read one APC response. Used only by the query case.
capture_kitty() {
    local seconds="$1" i=0 ch
    CAPTURED=""
    STTY_SAVED=$(stty -g)
    stty -icanon -echo min 1 time 0
    while [ "$i" -lt $((seconds * 5)) ]; do
        if IFS= read -r -n 1 -t 0.2 ch; then
            CAPTURED+="$ch"
            if [ "${#CAPTURED}" -ge 2 ] && [ "${CAPTURED: -2}" = $'\033\\' ]; then
                break
            fi
        fi
        i=$((i + 1))
    done
    stty "$STTY_SAVED"
    STTY_SAVED=""
}

# Build the four test PNG files once. Most cases reuse them; file and temp
# file cases copy their own path.
write_png check.png "$PNG_CHECK_B64"
write_png alpha.png "$PNG_ALPHA_B64"
write_png wide.png "$PNG_WIDE_B64"
write_png tall.png "$PNG_TALL_B64"

if [ "$HOLD" -eq 1 ]; then
    trap 'printf "\nStopped.\n"; exit 0' INT TERM
    reset_scene
    kitty_payload 'a=t,f=100,i=9700,q=2' "$PNG_CHECK_B64"
    kitty_payload 'a=t,f=100,i=9701,q=2' "$PNG_ALPHA_B64"
    printf '\033[1mHolding one Kitty image\033[0m\n'
    printf 'Switch tabs, open the overview, rotate the device or change the font size.\n'
    printf 'The image should stay attached and return after redraw. Press Ctrl-C to stop.\n'
    n=0
    while :; do
        n=$((n + 1))
        kitty 'a=d,d=a,q=2'
        printf '\033[2J\033[H'
        goto 3 1
        if [ $((n % 2)) -eq 0 ]; then
            kitty 'a=p,i=9700,p=1,C=1,c=8,r=4,q=2'
            label='check'
        else
            kitty 'a=p,i=9701,p=1,C=1,c=8,r=4,q=2'
            label='alpha'
        fi
        goto 12 1
        printf 'Hold frame %s (%s), image id 9700/9701. Ctrl-C to stop.\n' "$n" "$label"
        sleep 2
    done
fi

printf '\033[1mKitty images manual test\033[0m\n'
printf 'Terminal: TERM=%s\n' "${TERM:-unknown}"
printf 'The test uses direct data, PNG, file and temporary-file transmission.\n'
printf 'Images are sent with q=2, so no OK replies should appear in the shell.\n'

if case_enabled 1; then
    reset_scene
    header 1 "PNG at cursor with a=T and default cursor movement"
    note "Expected: red/green/blue/yellow quadrants, white cross, black border."
    note "The image starts at the cursor and AFTER-MARKER is below it (C=0 moved the cursor)."
    printf 'BEFORE-IMAGE\n'
    goto 3 1
    kitty_payload 'a=T,f=100,i=9101,q=2' "$PNG_CHECK_B64"
    printf 'AFTER-MARKER\n'
    pause
fi

if case_enabled 2; then
    reset_scene
    header 2 "Transmit only, then place with C=1"
    note "Expected: a=t alone shows no image. a=p then places it at the cursor."
    note "C=1 keeps the cursor at the image origin; the text is drawn over the image (z=-1)."
    goto 3 1
    kitty_payload 'a=t,f=100,i=9102,q=2' "$PNG_CHECK_B64"
    printf 'TRANSMIT-ONLY: no image should be visible yet.\n'
    goto 6 1
    kitty 'a=p,i=9102,p=1,C=1,z=-1,c=8,r=4,q=2'
    printf 'TEXT-OVER-IMAGE\n'
    pause
fi

if case_enabled 3; then
    reset_scene
    header 3 "Cursor movement: C=0 moves after, C=1 stays"
    note "First image: the marker is below it. Second image: the marker is at its top-left."
    note "The second placement uses z=-1 so its text is not hidden by the image."
    goto 3 1
    kitty_payload 'a=T,f=100,i=9103,c=4,r=2,q=2' "$PNG_CHECK_B64"
    printf 'CURSOR-AFTER-C0\n'
    goto 10 1
    kitty_payload 'a=T,f=100,i=9104,C=1,c=4,r=2,z=-1,q=2' "$PNG_CHECK_B64"
    printf 'CURSOR-STAYS-WITH-C1\n'
    pause
fi

if case_enabled 4; then
    reset_scene
    header 4 "Chunked PNG transmission (m=1 ... m=0)"
    note "Expected: the same check image as case 1, assembled from several APC chunks."
    note "No chunk may be decoded on its own or leave a half-image on screen."
    goto 3 1
    send_chunked 'a=T,f=100,i=9105,q=2' "$PNG_CHECK_B64" 48
    printf 'CHUNKED-IMAGE-ABOVE\n'
    pause
fi

if case_enabled 5; then
    reset_scene
    header 5 "PNG file transmission (t=f)"
    note "Expected: the check image. The source file must remain after loading."
    file="$TMP_DIR/kitty-file.png"
    cp "$TMP_DIR/check.png" "$file"
    goto 3 1
    kitty_payload "a=T,t=f,f=100,i=9106,q=2" "$(b64file "$file")"
    printf 'FILE-IMAGE-ABOVE\n'
    if [ -f "$file" ]; then
        pass "source file still exists after t=f."
    else
        fail "t=f removed the source file."
    fi
    pause
fi

if case_enabled 6; then
    reset_scene
    header 6 "Temporary-file transmission (t=t)"
    note "Expected: the check image. The terminal must delete the temporary file after reading it."
    note "The file name contains tty-graphics-protocol and lives in TMPDIR."
    file="$TMP_BASE/tty-graphics-protocol-$$.png"
    TEMP_FILE="$file"
    cp "$TMP_DIR/check.png" "$file"
    goto 3 1
    kitty_payload "a=T,t=t,f=100,i=9107,q=2" "$(b64file "$file")"
    printf 'TEMP-FILE-IMAGE-ABOVE\n'
    sleep 0.5
    if [ -e "$file" ]; then
        if [ -n "${TERMUX_VERSION:-}" ] || [ "${PREFIX:-}" = "/data/data/com.termux/files/usr" ]; then
            fail "temporary file still exists; inspect the path and TMPDIR."
        else
            note "Not running inside Termux; temporary-file deletion cannot be checked here."
        fi
    else
        pass "temporary file was deleted after loading."
    fi
    pause
fi

if case_enabled 7; then
    reset_scene
    header 7 "Raw RGB data (f=24)"
    note "Expected: four quadrants stretched to 8x8 cells: red, green, blue, white."
    goto 3 1
    kitty_payload 'a=T,f=24,s=4,v=4,i=9108,c=8,r=8,q=2' "$RGB4_B64"
    printf 'RGB-IMAGE-ABOVE\n'
    pause
fi

if case_enabled 8; then
    reset_scene
    header 8 "Raw RGBA data and alpha (f=32)"
    note "Expected: the left half is opaque red; the right half is transparent."
    note "ALPHA-BEHIND is printed under the image. The left half hides it, the right half shows it."
    goto 3 1
    printf 'ALPHA-BEHIND\n'
    goto 3 1
    kitty_payload 'a=T,f=32,s=4,v=4,i=9109,c=8,r=4,C=1,z=1,q=2' "$RGBA4_B64"
    pause
fi

if case_enabled 9; then
    reset_scene
    header 9 "Explicit cell size c= and r= (stretching)"
    note "First image: exactly 8 columns by 4 rows, so the square is stretched."
    note "Second image: 4 columns, rows derived from the image aspect ratio."
    goto 3 1
    kitty_payload 'a=T,f=100,i=9110,c=8,r=4,q=2' "$PNG_CHECK_B64"
    printf 'EXPLICIT-8x4-ABOVE\n'
    goto 10 1
    kitty_payload 'a=T,f=100,i=9111,c=4,q=2' "$PNG_CHECK_B64"
    printf 'COLUMNS-ONLY-ABOVE\n'
    pause
fi

if case_enabled 10; then
    reset_scene
    header 10 "Native pixel size, cell snapping and edge clipping"
    note "Wide 64x16 and tall 16x64 images are placed without c= or r=."
    note "The Canvas path snaps the destination to whole cells; inspect whether the result looks stretched."
    note "The third image is placed at the right edge with c=8,r=4. It must be clipped, not wrap."
    goto 3 1
    kitty_payload 'a=T,f=100,i=9112,q=2' "$PNG_WIDE_B64"
    printf 'WIDE-NATIVE-ABOVE\n'
    goto 10 1
    kitty_payload 'a=T,f=100,i=9113,q=2' "$PNG_TALL_B64"
    printf 'TALL-NATIVE-ABOVE\n'
    cols="${COLUMNS:-$(tput cols 2>/dev/null || echo 80)}"
    [ "$cols" -gt 10 ] || cols=80
    goto 16 $((cols - 3))
    kitty_payload 'a=T,f=100,i=9114,c=8,r=4,q=2' "$PNG_CHECK_B64"
    printf 'RIGHT-EDGE\n'
    pause
fi

if case_enabled 11; then
    reset_scene
    header 11 "Source rectangle crop (x/y/w/h)"
    note "Expected: a 16x16 crop from the middle of the check image, enlarged to 8x8 cells."
    note "You should see the white cross and the inner corners of the four quadrants."
    goto 3 1
    kitty_payload 'a=T,f=100,i=9115,x=8,y=8,w=16,h=16,c=8,r=8,q=2' "$PNG_CHECK_B64"
    printf 'CROPPED-IMAGE-ABOVE\n'
    pause
fi

if case_enabled 12; then
    reset_scene
    header 12 "Z-order: under text and over text"
    note "UNDER-TEXT is drawn above a z=-1 image. OVER-TEXT is covered by a z=1 image."
    goto 3 1
    printf 'UNDER-TEXT\n'
    goto 3 1
    kitty_payload 'a=T,f=100,i=9116,c=10,r=2,C=1,z=-1,q=2' "$PNG_CHECK_B64"
    goto 6 1
    printf 'OVER-TEXT\n'
    goto 6 1
    kitty_payload 'a=T,f=100,i=9117,c=10,r=2,C=1,z=1,q=2' "$PNG_CHECK_B64"
    pause
fi

if case_enabled 13; then
    reset_scene
    header 13 "Overlapping images with different z-index values"
    note "The high-z image is placed first, then a lower-z image covers the same cells."
    note "Reference order is layer, then z: the high-z image must stay on top."
    note "If the later, lower-z image wins, the Canvas path is using snapshot order instead of z."
    goto 3 1
    kitty_payload 'a=T,f=100,i=9118,c=10,r=4,C=1,z=2,q=2' "$PNG_CHECK_B64"
    printf 'HIGH-Z (check)\n'
    goto 3 1
    kitty_payload 'a=T,f=100,i=9119,c=10,r=4,C=1,z=1,q=2' "$PNG_ALPHA_B64"
    printf 'LOW-Z (alpha, should be underneath)\n'
    pause
fi

if case_enabled 14; then
    reset_scene
    header 14 "Deleting placements and images"
    note "Step 1: one image with two placements. Step 2: delete placement p=1 only."
    note "Step 3: delete all placements of image 9118. Step 4: delete a different image."
    note "Expected: each step removes only the named target; the terminal stays responsive."
    kitty_payload 'a=t,f=100,i=9118,q=2' "$PNG_CHECK_B64"
    goto 3 1
    kitty 'a=p,i=9118,p=1,C=1,c=6,r=3,q=2'
    goto 3 20
    kitty 'a=p,i=9118,p=2,C=1,c=6,r=3,q=2'
    goto 9 1
    kitty_payload 'a=T,f=100,i=9119,c=6,r=3,q=2' "$PNG_ALPHA_B64"
    printf 'TWO-PLACEMENTS-AND-ALPHA\n'
    pause
    kitty 'a=d,d=i,i=9118,p=1,q=2'
    printf 'DELETED-PLACEMENT-P1\n'
    pause
    kitty 'a=d,d=i,i=9118,q=2'
    printf 'DELETED-IMAGE-9118-ALL-PLACEMENTS\n'
    pause
    kitty 'a=d,d=I,i=9119,q=2'
    printf 'DELETED-IMAGE-9119\n'
    pause
fi

if case_enabled 15; then
    reset_scene
    header 15 "Replacing an image with the same image id"
    note "The exact same image id is transmitted again with different pixels."
    note "Expected: the old check image disappears and the alpha image replaces it."
    note "No stale bitmap from the image cache may remain."
    goto 3 1
    kitty_payload 'a=T,f=100,i=9120,c=8,r=4,C=1,q=2' "$PNG_CHECK_B64"
    printf 'VERSION 1: CHECK\n'
    pause
    goto 3 1
    kitty_payload 'a=T,f=100,i=9120,c=8,r=4,C=1,q=2' "$PNG_ALPHA_B64"
    printf 'VERSION 2: ALPHA\n'
    pause
fi

if case_enabled 16; then
    reset_scene
    header 16 "Image in scrollback"
    if interactive_only; then
        note "An image is attached to the marker line, then 60 lines are printed."
        note "Scroll up until the image is visible, then scroll back down."
        note "Expected: the image stays attached to its line and returns without disappearing."
        goto 3 1
        kitty_payload 'a=T,f=100,i=9121,c=6,r=3,C=1,z=-1,q=2' "$PNG_CHECK_B64"
        printf 'IMAGE-ANCHOR-LINE\n'
        for n in $(seq 1 60); do
            printf 'scroll line %02d\n' "$n"
        done
        pause
    fi
fi

if case_enabled 17; then
    reset_scene
    header 17 "Resize, rotation and font change"
    if interactive_only; then
        note "The image is placed with explicit c=8,r=4 and a second one without c/r."
        note "Rotate the device, change the font size or use split-screen now."
        note "Expected: both images stay anchored, are not duplicated and do not crash."
        goto 3 1
        kitty_payload 'a=T,f=100,i=9122,c=8,r=4,C=1,q=2' "$PNG_CHECK_B64"
        goto 3 12
        kitty_payload 'a=T,f=100,i=9123,C=1,q=2' "$PNG_WIDE_B64"
        printf 'RESIZE: rotate, change font size, then press Enter.\n'
        pause
    fi
fi

if case_enabled 18; then
    reset_scene
    header 18 "Primary and alternate screens are isolated"
    if interactive_only; then
        note "A primary-screen image is placed first. Then the script enters the alt screen."
        note "Expected: the primary image is hidden, an alpha image is shown in alt."
        note "Returning to primary must restore the first image. Re-entering alt restores the second."
        goto 3 1
        kitty_payload 'a=T,f=100,i=9124,c=8,r=4,C=1,q=2' "$PNG_CHECK_B64"
        printf 'PRIMARY-IMAGE\n'
        pause
        printf '\033[?1049h\033[2J\033[H'
        goto 3 1
        kitty_payload 'a=T,f=100,i=9125,c=8,r=4,C=1,q=2' "$PNG_ALPHA_B64"
        printf 'ALT-SCREEN-IMAGE\n'
        pause
        printf '\033[?1049l'
        printf '\nBack on the primary screen: the check image must still be there.\n'
        pause
        printf '\033[?1049h'
        printf '\nBack on the alternate screen: the alpha image must still be there.\n'
        pause
        printf '\033[?1049l'
    fi
fi

if case_enabled 19; then
    reset_scene
    header 19 "Unicode placeholder virtual placement (U=1)"
    note "Expected: a 4x2 grid of placeholder cells is covered by the check image."
    note "The image id is carried by the foreground colour 1 and by the diacritics."
    note "The image is fitted into the 4x2 grid with its aspect ratio preserved."
    kitty_payload 'a=t,f=100,i=1,q=2' "$PNG_CHECK_B64"
    goto 3 1
    printf '\033[38;5;1m%s\033[39m\n' "$PLACEHOLDER_ROW0"
    printf '\033[38;5;1m%s\033[39m\n' "$PLACEHOLDER_ROW1"
    kitty 'a=p,i=1,U=1,c=4,r=2,q=2'
    pause
fi

if case_enabled 20; then
    reset_scene
    header 20 "Support query (a=q) and exact response"
    note "The query validates a 1x1 RGB image without storing or displaying it."
    note "Expected response: ESC _ G i=9300 ; OK ESC \\ (the APC reply is captured, not shown as an image)."
    kitty_payload 'a=q,f=24,s=1,v=1,i=9300' 'AAAA'
    capture_kitty 3
    expected=$(printf '\033_Gi=9300;OK\033\\')
    if [ "$CAPTURED" = "$expected" ]; then
        pass "query reply matches exactly."
    else
        fail "query reply is missing or different."
        printf '  expected hex: %s\n' "$(hex "$expected")"
        printf '  received hex: %s\n' "$(hex "$CAPTURED")"
        note "If this is not the app terminal, no reply is expected."
    fi
    printf '\n'
fi

if case_enabled 21; then
    reset_scene
    header 21 "Malformed data and limits"
    note "A valid check image is placed first, then several broken commands are sent."
    note "Expected: the valid image stays, no new image appears, no crash, shell still responds."
    goto 3 1
    kitty_payload 'a=T,f=100,i=9300,c=8,r=4,C=1,q=2' "$PNG_CHECK_B64"
    kitty_payload 'a=T,f=100,i=9301,q=2' 'not-base64!!'
    kitty_payload 'a=T,f=100,i=9302,q=2' 'AAAA'
    kitty_payload 'a=T,f=24,s=4,v=4,i=9303,q=2' 'AAAA'
    kitty_payload 'a=T,f=24,s=0,v=0,i=9304,q=2' 'AAAA'
    kitty 'a=z,i=9305,q=2'
    kitty_payload 'a=T,f=24,s=20000,v=20000,i=9306,q=2' 'AAAA'
    kitty 'a=T,i=9307,q=2'
    printf 'MALFORMED-INPUT-SURVIVED\n'
    pause
fi

if case_enabled 22; then
    reset_scene
    header 22 "Animated frames (a=f, a=a)"
    note "The root red RGBA frame is transmitted, then a green frame is added with a 500 ms gap."
    note "Expected: after the animation starts, the 8x4 placement alternates red and green."
    note "Switch to the overview and back: frames must keep updating without leftover timers."
    printf 'ANIMATION-MARKER\n'
    goto 3 1
    kitty_payload 'a=t,f=32,s=4,v=4,i=9200,q=2' "$ANIM_RED_B64"
    kitty_payload 'a=f,f=32,s=4,v=4,i=9200,r=2,z=500,q=2' "$ANIM_GREEN_B64"
    kitty 'a=a,i=9200,r=1,z=500,q=2'
    kitty 'a=a,i=9200,s=3,v=1,q=2'
    kitty 'a=p,i=9200,p=1,c=8,r=4,C=1,q=2'
    pause
fi

if case_enabled 23; then
    reset_scene
    header 23 "below_background layer (z = minInt32)"
    note "A coloured cell band is painted on row 3, then an 8x4 image is placed over rows 3-6."
    note "Expected: explicit cell backgrounds cover the image on row 3; rows 4-6 show it,"
    note "and TEXT-STAYS-ON-TOP drawn on row 5 remains readable above the image."
    goto 3 1
    printf '\033[48;5;24mBACKGROUND-BAND-23\033[0m'
    goto 3 1
    kitty_payload 'a=T,f=100,i=9203,c=8,r=4,C=1,z=-2147483648,q=2' "$PNG_CHECK_B64"
    goto 5 1
    printf 'TEXT-STAYS-ON-TOP'
    pause
fi

if case_enabled 24; then
    reset_scene
    header 24 "Pixel offsets X/Y"
    note "Two copies of the check image: one without offsets, one shifted by X=6,Y=6 pixels."
    note "Expected: the second image starts half a cell right and down from the first grid point."
    printf 'OFFSET-ORIGIN\n'
    goto 3 1
    kitty_payload 'a=T,f=100,i=9204,c=8,r=4,C=1,q=2' "$PNG_CHECK_B64"
    goto 20 1
    kitty_payload 'a=T,f=100,i=9205,c=8,r=4,C=1,X=6,Y=6,q=2' "$PNG_CHECK_B64"
    pause
fi

if case_enabled 25; then
    reset_scene
    header 25 "More than 4096 placements"
    if [ "$PAUSE" -eq 0 ]; then
        note "Skipped in --auto: this case is heavy on purpose."
        printf '\n'
    else
        note "One 1x1 PNG is transmitted, then 4200 placements are created in the same cell."
        note "Expected: the terminal stays responsive, the image stays visible, no white flash or freeze."
        note "This checks that snapshot v2 no longer drops placements after the old 4096 limit."
        printf 'MANY-PLACEMENTS\n'
        goto 3 1
        kitty_payload 'a=T,f=100,i=9206,c=1,r=1,C=1,z=1,q=2' "$PNG_CHECK_B64"
        n=0
        while [ "$n" -lt 4200 ]; do
            kitty "a=p,i=9206,p=1,c=1,r=1,C=1,z=$((n % 16)),q=2"
            n=$((n + 1))
        done
        printf 'PLACEMENTS-DONE\n'
        pause
    fi
fi

if case_enabled 26; then
    reset_scene
    header 26 "Image deletion invalidates decoded cache; scrollback id stays hot"
    note "Step 1: check image id 9226 is placed and decoded."
    note "Step 2: image data and placements for id 9226 are deleted with d=I."
    note "Step 3: the same id 9226 is reused with the alpha image."
    note "Expected: the old check bitmap never flashes; only the alpha ring appears."
    note "Step 4: the alpha image scrolls into scrollback; scrolling up must show it without a blank frame."
    goto 3 1
    kitty_payload 'a=T,f=100,i=9226,c=8,r=4,C=1,q=2' "$PNG_CHECK_B64"
    printf 'CACHE-WARM-CHECK-9226\n'
    pause
    kitty 'a=d,d=I,i=9226,q=2'
    printf 'DELETED-IMAGE-9226\n'
    pause
    goto 3 1
    kitty_payload 'a=T,f=100,i=9226,c=8,r=4,C=1,q=2' "$PNG_ALPHA_B64"
    printf 'REUSED-9226-ALPHA\n'
    pause
    for n in $(seq 1 60); do
        printf 'scrollback line %02d for image 9226\n' "$n"
    done
    note "Scroll up until the alpha ring is visible, then scroll back down."
    note "Expected: the image is attached to its line and returns from cache without flicker."
    pause
fi

if case_enabled 27; then
    reset_scene
    header 27 "Relative placements (P/Q/H/V)"
    note "Parent check image id 9227 is placed at p=10 (8x4 cells, z=1)."
    note "Child alpha image id 9228 is relative: P=9227,Q=10,H=4,V=1 (4x2, z=2)."
    note "Expected: the alpha ring sits inside the check image, four cells right and one row down."
    note "The cursor does not move when the relative placement is displayed."
    goto 3 1
    kitty_payload 'a=T,f=100,i=9227,p=10,c=8,r=4,C=1,z=1,q=2' "$PNG_CHECK_B64"
    kitty_payload 'a=t,f=100,i=9228,q=2' "$PNG_ALPHA_B64"
    kitty 'a=p,i=9228,p=20,c=4,r=2,C=1,P=9227,Q=10,H=4,V=1,z=2,q=2'
    goto 8 1
    printf 'RELATIVE-PLACEMENTS\n'
    pause
    for n in $(seq 1 60); do
        printf 'relative scroll line %02d\n' "$n"
    done
    note "Scroll up: check and alpha must move together into scrollback and stay aligned."
    note "Then scroll back down and press Enter; the parent placement will be deleted."
    pause
    kitty 'a=d,d=p,i=9227,p=10,q=2'
    note "Expected: deleting the parent placement also removes the relative alpha child."
    note "Scroll up if needed: neither image may remain attached to the old line."
    pause
fi

if case_enabled 28; then
    reset_scene
    header 28 "Animation frame composition (a=c) and client-driven frames"
    note "Root frame 1 is the check PNG at id 9229 (8x4 cells)."
    note "Frame 2 is the alpha PNG added with a=f,c=1,X=1,z=500; playback stays stopped."
    goto 3 1
    kitty_payload 'a=T,f=100,i=9229,c=8,r=4,C=1,z=1,q=2' "$PNG_CHECK_B64"
    kitty_payload 'a=f,f=100,i=9229,c=1,X=1,z=500,q=2' "$PNG_ALPHA_B64"
    goto 8 1
    printf 'ANIMATION-COMPOSE-9229\n'
    note "Expected: still frame 1, the check image."
    pause
    kitty 'a=a,i=9229,c=2,q=2'
    note "a=a,c=2 selects the client-driven frame 2."
    note "Expected: only the alpha ring remains (transparent background)."
    pause
    kitty 'a=c,i=9229,r=1,c=2,w=16,h=16,x=0,y=0,X=0,Y=0,C=1,q=2'
    note "a=c copies frame 1's 16x16 top-left quadrant over frame 2's top-left with C=1."
    note "Expected: frame 2 keeps its alpha ring but gains the opaque check quadrant in the top-left;"
    note "the displayed image updates without a stale bitmap or blank frame."
    pause
    kitty 'a=a,i=9229,c=1,q=2'
    note "Back to frame 1: the check image must be unchanged; only frame 2 was composed."
    pause
fi

printf '\nTest run finished. The cleanup sequence removes the test images.\n'
