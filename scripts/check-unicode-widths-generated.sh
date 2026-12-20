#!/usr/bin/env bash
#
# Fail when UnicodeWidthData.java no longer matches VTE's GLib width table.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
exec python3 "$ROOT/scripts/generate_unicode_widths.py" --check
