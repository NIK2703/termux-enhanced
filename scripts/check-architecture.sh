#!/usr/bin/env bash
#
# Static architecture guards. This is a review aid, not a test suite.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

status=0
tmpdir="$(mktemp -d)"
trap 'rm -rf "$tmpdir"' EXIT

fail() {
    printf 'architecture: %s\n' "$*" >&2
    status=1
}

# 1. Pure math/policy classes must not import Android types unless explicitly allowlisted.
# OverviewRectMath is the RectF adapter for the two pure rect helpers; keep it allowlisted
# until the adapter moves to a view-layer package.
allow_android="app/src/main/java/com/termux/app/terminal/overview/OverviewRectMath.java"
while IFS= read -r -d '' file; do
    if grep -q '^import android\.' "$file"; then
        if [[ "$file" != "$allow_android" ]]; then
            fail "$file imports Android types"
            grep -n '^import android\.' "$file" >&2 || true
        fi
    fi
done < <(find app terminal-view terminal-emulator -type f \
        \( -name '*Math.java' -o -name '*Policy.java' \) -print0)

# 2. Lower modules must never import upward. The allowed direction is app -> view ->
# emulator/shared; terminal-view and emulator may use com.termux.view only inside themselves.
check_forbidden_imports() {
    local module="$1"
    shift
    local prefix
    for prefix in "$@"; do
        local matches
        matches=$(grep -RIn "^import ${prefix}\\." "$module/src/main/java" 2>/dev/null || true)
        if [ -n "$matches" ]; then
            fail "$module imports forbidden $prefix.*"
            printf '%s\n' "$matches" >&2
        fi
    done
}
check_forbidden_imports terminal-emulator \
    com.termux.app com.termux.view com.termux.shared
check_forbidden_imports terminal-view \
    com.termux.app com.termux.shared
check_forbidden_imports termux-shared \
    com.termux.app

# 2b. Overview and tabs may only communicate through shared contracts.
overview_to_tabs=$(grep -RIn '^import com\.termux\.app\.terminal\.tabs\.' \
    app/src/main/java/com/termux/app/terminal/overview 2>/dev/null || true)
tabs_to_overview=$(grep -RIn '^import com\.termux\.app\.terminal\.overview\.' \
    app/src/main/java/com/termux/app/terminal/tabs 2>/dev/null || true)
if [ -n "$overview_to_tabs" ]; then
    fail "overview imports tabs directly"
    printf '%s\n' "$overview_to_tabs" >&2
fi
if [ -n "$tabs_to_overview" ]; then
    fail "tabs imports overview directly"
    printf '%s\n' "$tabs_to_overview" >&2
fi

# 3. Screen orientation preference values must match the XML array order.
java_values="$tmpdir/screen_orientation_java"
xml_values="$tmpdir/screen_orientation_xml"
sed -n '/public static final class ScreenOrientation {/,/private ScreenOrientation()/p' \
    app/src/main/java/com/termux/app/TermuxAppConstants.java \
    | sed -n 's/.*public static final String [A-Z_]* = "\([^"]*\)";/\1/p' > "$java_values"
awk '
    /<string-array name="screen_orientation_values">/ { in_array = 1; next }
    /<\/string-array>/ { if (in_array) exit }
    in_array {
        line = $0
        sub(/.*<item>/, "", line)
        sub(/<\/item>.*/, "", line)
        print line
    }
' app/src/main/res/values/arrays.xml > "$xml_values"

if ! diff -u "$xml_values" "$java_values" > "$tmpdir/orientation.diff"; then
    fail "ScreenOrientation constants differ from res/values/arrays.xml"
    cat "$tmpdir/orientation.diff" >&2
fi

# 4. Controller budgets and dependency-inversion metrics.
# The tabs budget is 2500 because the controller now owns the appearance, reconciler, swipe,
# transition and palette helpers that used to be separate one-owner top-level classes.
tabs_controller="app/src/main/java/com/termux/app/terminal/tabs/TermuxSessionTabsController.java"
overview_controller="app/src/main/java/com/termux/app/terminal/overview/SessionOverviewController.java"
tabs_lines=$(wc -l < "$tabs_controller" | tr -d ' ')
tabs_public=$(grep -cE '^    public [A-Za-z<].*\(' "$tabs_controller" || true)
overview_lines=$(wc -l < "$overview_controller" | tr -d ' ')
overview_public=$(grep -cE '^    public [A-Za-z<].*\(' "$overview_controller" || true)
overview_activity_refs=$(grep -c 'mActivity\.' "$overview_controller" || true)
overview_activity_find_views=$(grep -c 'mActivity\.findViewById' "$overview_controller" || true)

if [ "$tabs_lines" -gt 2500 ]; then
    fail "$tabs_controller is $tabs_lines lines (budget 2500)"
fi
if [ "$tabs_public" -gt 15 ]; then
    fail "$tabs_controller has $tabs_public public methods (budget 15)"
fi
if [ "$overview_activity_refs" -ne 0 ]; then
    fail "$overview_controller still uses mActivity. ($overview_activity_refs references)"
fi
if [ "$overview_activity_find_views" -ne 0 ]; then
    fail "$overview_controller still calls mActivity.findViewById ($overview_activity_find_views references)"
fi

printf 'TermuxSessionTabsController: %s lines, %s public methods\n' \
    "$tabs_lines" "$tabs_public"
printf 'SessionOverviewController: %s lines, %s public methods\n' \
    "$overview_lines" "$overview_public"
printf 'SessionOverviewController: mActivity.=%s, mActivity.findViewById=%s\n' \
    "$overview_activity_refs" "$overview_activity_find_views"

# 5. List flat package classes as a migration metric.
flat_classes=$(find app/src/main/java/com/termux/app/terminal -maxdepth 1 -type f \
    -name '*.java' -printf '%f\n' | sort)
flat_count=$(printf '%s' "$flat_classes" | grep -c . || true)
printf 'app/terminal flat classes: %s\n' "$flat_count"
if [[ "${1:-}" == "--list-flat" ]]; then
    printf '%s\n' "$flat_classes"
fi

# 6. Terminal display passes stay behind the shared renderer. The app may request a preview or
# transition frame, but it must not grow a second text/image renderer of its own.
legacy_image_pass=$(grep -RIn 'drawTerminalImages\|hasNegativeZImages' \
    app/src/main/java terminal-view/src/main/java 2>/dev/null || true)
if [ -n "$legacy_image_pass" ]; then
    fail "legacy live image pass is back"
    printf '%s\n' "$legacy_image_pass" >&2
fi
app_renderers=$(grep -RInE 'new (TerminalRenderer|KittyImageLayer)([^A-Za-z0-9_]|$)' \
    app/src/main/java 2>/dev/null || true)
if [ -n "$app_renderers" ]; then
    fail "app layer instantiates a terminal renderer instead of TerminalPreviewRenderer"
    printf '%s\n' "$app_renderers" >&2
fi

# 7. P8: the legacy snapshot/delta renderer and feature flag must stay removed.
legacy_renderer_sources=$(find app/src/main terminal-view/src/main terminal-emulator/src/main \
    -type f \( -name 'TerminalRenderer.java' -o -name 'ScreenSnapshot.java' \
    -o -name 'FrameDelta.java' -o -name 'RenderFrameCache.java' \
    -o -name 'NativeSnapshotBuffer.java' -o -name 'FramePublicationGate.java' \
    -o -name 'TerminalRenderSnapshot.java' -o -name 'TerminalRenderSource.java' \
    -o -name 'TerminalRow.java' -o -name 'KittyImageLayer.java' \
    -o -name 'TerminalImageCache.java' -o -name 'KittyImageDecoder.java' \) -print)
if [ -n "$legacy_renderer_sources" ]; then
    fail "legacy snapshot/delta renderer files are back"
    printf '%s\n' "$legacy_renderer_sources" >&2
fi
legacy_flag=$(grep -RIn 'termuxNativeRenderer\|-Dnative-renderer' \
    terminal-emulator/build.gradle terminal-emulator/src/main/zig/build.zig \
    ../ghostty-termux/build.zig 2>/dev/null || true)
if [ -n "$legacy_flag" ]; then
    fail "P8 feature flag is back"
    printf '%s\n' "$legacy_flag" >&2
fi
legacy_fill=$(grep -RIn 'nativeFillSnapshot\|fillSnapshotCurrentViewport\|buildAndPublishSnapshot' \
    terminal-emulator/src/main 2>/dev/null || true)
if [ -n "$legacy_fill" ]; then
    fail "legacy snapshot fill is back"
    printf '%s\n' "$legacy_fill" >&2
fi

if [ "$status" -ne 0 ]; then
    exit 1
fi
printf 'architecture checks: ok\n'
