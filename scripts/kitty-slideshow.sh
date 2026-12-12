#!/usr/bin/env bash
#
# Full-screen Kitty slideshow for termux-enhanced.
#
# Every slide is normalised with ffmpeg (orientation, size, RGB PNG), then
# streamed through the Kitty graphics protocol. The terminal scales the PNG
# into cells; the photo is fitted without stretching and the file name stays on
# the last row. A synchronized-output hold keeps the previous photo visible
# while the next one is uploaded.
#
# Usage:
#   ./scripts/kitty-slideshow.sh
#   ./scripts/kitty-slideshow.sh --once --interval 2
#   ./scripts/kitty-slideshow.sh --dir /storage/emulated/0/Pictures --shuffle
#
set -euo pipefail

DIR="${KITTY_SLIDESHOW_DIR:-/storage/emulated/0/DCIM/2026}"
INTERVAL=4
ONCE=0
SHUFFLE=0
MAX_PIXELS=960
CELL_ASPECT=2.0
ALT_SCREEN=1
CHUNK_SIZE=3072
TMP_DIR=""
STTY_SAVED=""
COLS=80
ROWS=24
WIDTH=0
HEIGHT=0

usage() {
    cat <<'EOF'
Show a slideshow of local images in the Termux terminal.

Options:
  --dir PATH          Image directory (default: /storage/emulated/0/DCIM/2026)
  --interval SECONDS  Delay between slides (default: 4)
  --once              Show every image once, then exit
  --shuffle           Randomise the order
  --max-pixels N      Longest side sent to the terminal (default: 960)
  --cell-aspect N     Terminal cell height / width (default: 2.0)
  --no-alt-screen     Draw on the current screen instead of the alternate screen
  -h, --help          Show this help

Stop with Ctrl-C. Images are removed from the terminal and the cursor is
restored on exit.
EOF
}

die() {
    printf 'kitty-slideshow: %s\n' "$*" >&2
    exit 1
}

need_value() {
    [ "$#" -ge 2 ] || die "$1 needs a value"
}

while [ "$#" -gt 0 ]; do
    case "$1" in
        --dir)
            need_value "$@"
            DIR="$2"
            shift
            ;;
        --interval)
            need_value "$@"
            INTERVAL="$2"
            shift
            ;;
        --max-pixels)
            need_value "$@"
            MAX_PIXELS="$2"
            shift
            ;;
        --cell-aspect)
            need_value "$@"
            CELL_ASPECT="$2"
            shift
            ;;
        --once)
            ONCE=1
            ;;
        --shuffle)
            SHUFFLE=1
            ;;
        --no-alt-screen)
            ALT_SCREEN=0
            ;;
        -h|--help)
            usage
            exit 0
            ;;
        --)
            shift
            break
            ;;
        -*)
            die "unknown option: $1"
            ;;
        *)
            DIR="$1"
            ;;
    esac
    shift
done

if [ "$#" -gt 0 ]; then
    [ "$#" -eq 1 ] || die "unexpected argument: $1"
    DIR="$1"
fi
[ -d "$DIR" ] || die "not a directory: $DIR (run termux-setup-storage if needed)"
[ -r "$DIR" ] || die "directory is not readable: $DIR"

case "$MAX_PIXELS" in
    ''|*[!0-9]*) die "--max-pixels must be a positive integer" ;;
esac
[ "$MAX_PIXELS" -ge 320 ] || die "--max-pixels must be at least 320"

awk -v v="$INTERVAL" 'BEGIN { exit !(v + 0 > 0) }' \
    || die "--interval must be greater than zero"
awk -v v="$CELL_ASPECT" 'BEGIN { exit !(v + 0 > 0) }' \
    || die "--cell-aspect must be greater than zero"

for tool in ffmpeg ffprobe base64 awk find sort; do
    command -v "$tool" >/dev/null 2>&1 || die "$tool is required"
done

if [ ! -t 0 ] || [ ! -t 1 ]; then
    die "run this inside an interactive Termux terminal"
fi

if [ -n "${TMPDIR:-}" ] && [ -d "$TMPDIR" ]; then
    tmp_base="$TMPDIR"
elif [ -d /data/data/com.termux/files/usr/tmp ]; then
    tmp_base=/data/data/com.termux/files/usr/tmp
else
    tmp_base="${HOME:-/tmp}/.cache"
fi
mkdir -p "$tmp_base"
TMP_DIR=$(mktemp -d "$tmp_base/termux-kitty-slideshow.XXXXXX")

cleanup() {
    local status=$?
    trap - EXIT INT TERM
    # Release a synchronized-output hold first, otherwise delete/leave would be
    # invisible until the host safety timeout.
    printf '\033[?2026l' || true
    printf '\033_Ga=d,d=A,q=2\033\\\033[0m\033[?25h' || true
    if [ "$ALT_SCREEN" -eq 1 ]; then
        printf '\033[?1049l' || true
    fi
    if [ -n "$STTY_SAVED" ]; then
        stty "$STTY_SAVED" 2>/dev/null || true
    fi
    if [ -n "$TMP_DIR" ] && [ -d "$TMP_DIR" ]; then
        rm -rf "$TMP_DIR"
    fi
    exit "$status"
}
trap cleanup EXIT
trap 'exit 130' INT TERM

# Do not let typed keys echo over the photo while the slideshow is running.
# Ctrl-C still works; the original settings are restored on every exit path.
if [ -t 0 ]; then
    STTY_SAVED=$(stty -g 2>/dev/null || true)
    if [ -n "$STTY_SAVED" ]; then
        stty -echo 2>/dev/null || true
    fi
fi

read_term_size() {
    local size
    COLS=$(tput cols 2>/dev/null || true)
    ROWS=$(tput lines 2>/dev/null || true)
    if [[ ! "${COLS:-}" =~ ^[1-9][0-9]*$ || ! "${ROWS:-}" =~ ^[1-9][0-9]*$ ]]; then
        size=$(stty size 2>/dev/null || true)
        if [[ "$size" =~ ^([0-9]+)[[:space:]]+([0-9]+)$ ]]; then
            ROWS="${BASH_REMATCH[1]}"
            COLS="${BASH_REMATCH[2]}"
        fi
    fi
    [[ "${COLS:-}" =~ ^[1-9][0-9]*$ && "${ROWS:-}" =~ ^[1-9][0-9]*$ ]] \
        || die "cannot read the terminal size"
}

# Keep the control data in the first chunk and the base64 payload in chunks
# that stay within the 4096-byte APC limit.
#
# Do not slice a multi-megabyte bash string here: `${data:offset:chunk}` is
# quadratic and made a 1280px slide take tens of seconds on a phone. base64
# wraps the payload, awk adds the APC framing, and the terminal gets a stream.
send_image_file() {
    local control="$1" file="$2" chunk="${3:-$CHUNK_SIZE}"
    LC_ALL=C base64 -w "$chunk" "$file" | LC_ALL=C awk -v control="$control" '
        function emit(part, more, first) {
            if (first) {
                printf "\033_G%s,m=%d;%s\033\\", control, more, part
            } else {
                printf "\033_Gm=%d;%s\033\\", more, part
            }
        }
        NR == 1 {
            prev = $0
            first = 1
            next
        }
        {
            emit(prev, 1, first)
            first = 0
            prev = $0
        }
        END {
            if (NR > 0) emit(prev, 0, first)
        }
    '
}

convert_image() {
    local src="$1" dst="$2"
    ffmpeg -hide_banner -loglevel error -nostdin -y -i "$src" \
        -vf "scale='min($MAX_PIXELS,iw)':'min($MAX_PIXELS,ih)':force_original_aspect_ratio=decrease" \
        -frames:v 1 -an -sn -dn -pix_fmt rgb24 -c:v png "$dst"
}

read_image_size() {
    local file="$1" dims
    dims=$(ffprobe -v error -select_streams v:0 \
        -show_entries stream=width,height -of csv=p=0:s=x "$file") || return 1
    [[ "$dims" =~ ^([0-9]+)x([0-9]+)$ ]] || return 1
    WIDTH="${BASH_REMATCH[1]}"
    HEIGHT="${BASH_REMATCH[2]}"
    [ "$WIDTH" -gt 0 ] && [ "$HEIGHT" -gt 0 ]
}

# Return "columns rows" that fit the image without stretching. Terminal cells
# are usually twice as tall as they are wide; --cell-aspect changes that.
fit_cells() {
    awk -v w="$WIDTH" -v h="$HEIGHT" -v cols="$COLS" -v rows="$ROWS" \
        -v a="$CELL_ASPECT" '
        BEGIN {
            maxr = rows - 1
            if (maxr < 1) maxr = 1
            ratio = w / h
            r = cols / (ratio * a)
            if (r > maxr) {
                r = maxr
                c = maxr * ratio * a
            } else {
                c = cols
            }
            if (c > cols) c = cols
            if (c < 1) c = 1
            if (r < 1) r = 1
            printf "%d %d\n", int(c + 0.5), int(r + 0.5)
        }'
}

show_slide() {
    local file="$1" index="$2" total="$3"
    local png="$TMP_DIR/slide-$index.png"
    local c r left top title name text_cols

    if ! convert_image "$file" "$png"; then
        printf '\033_Ga=d,d=A,q=2\033\\\033[2J\033[H\033[1;1HCannot decode: %s\n' \
            "${file##*/}"
        return 1
    fi
    if ! read_image_size "$png"; then
        rm -f "$png"
        printf '\033_Ga=d,d=A,q=2\033\\\033[2J\033[H\033[1;1HCannot read size: %s\n' \
            "${file##*/}"
        return 1
    fi

    read_term_size
    read -r c r < <(fit_cells)
    if [ "$ROWS" -ge 3 ]; then
        top=$(( (ROWS - 1 - r) / 2 + 1 ))
    else
        top=1
    fi
    left=$(( (COLS - c) / 2 + 1 ))

    name="${file##*/}"
    name="${name//$'\n'/ }"
    name="${name//$'\r'/ }"
    name="${name//$'\t'/ }"
    title="$index/$total  $name"
    text_cols="$COLS"
    [ "$text_cols" -ge 1 ] || text_cols=1
    if [ "${#title}" -ge "$text_cols" ]; then
        title="${title:0:$((text_cols - 1))}"
    fi

    if [ ! -s "$png" ]; then
        printf '\033_Ga=d,d=A,q=2\033\\\033[2J\033[H\033[1;1HEmpty image: %s\n' \
            "${file##*/}"
        return 1
    fi

    # Hold the previous frame until the new image has been fully parsed. The
    # 3 MB upload no longer leaves the screen blank while it is in flight, and
    # the title is already on screen if a slow host releases the hold early.
    printf '\033[?2026h'
    printf '\033_Ga=d,d=A,q=2\033\\\033[2J\033[H'
    if [ "$ROWS" -ge 2 ]; then
        printf '\033[%s;1H\033[2K\033[7m%s\033[0m' "$ROWS" "$title"
    fi
    printf '\033[%s;%sH' "$top" "$left"
    if ! send_image_file "a=T,f=100,i=1,C=1,z=-1,q=2,c=$c,r=$r" "$png"; then
        printf '\033[?2026l'
        rm -f "$png"
        return 1
    fi
    printf '\033[?2026l'
    rm -f "$png"
}

mapfile -d '' -t files < <(
    find "$DIR" -maxdepth 1 -type f \
        \( -iname '*.jpg' -o -iname '*.jpeg' -o -iname '*.png' \
           -o -iname '*.webp' -o -iname '*.bmp' -o -iname '*.gif' \) \
        -print0 | sort -z
)

[ "${#files[@]}" -gt 0 ] || die "no images found in $DIR"

if [ "$SHUFFLE" -eq 1 ]; then
    command -v shuf >/dev/null 2>&1 || die "shuf is required for --shuffle"
    mapfile -d '' -t files < <(printf '%s\0' "${files[@]}" | shuf -z)
fi

if [ "$ALT_SCREEN" -eq 1 ]; then
    printf '\033[?1049h'
fi
printf '\033[?25l\033[0m'

total="${#files[@]}"
last=$((total - 1))
while :; do
    for i in "${!files[@]}"; do
        show_slide "${files[$i]}" "$((i + 1))" "$total" || true
        if [ "$ONCE" -eq 1 ] && [ "$i" -eq "$last" ]; then
            break
        fi
        sleep "$INTERVAL"
    done
    [ "$ONCE" -eq 1 ] && break
done
