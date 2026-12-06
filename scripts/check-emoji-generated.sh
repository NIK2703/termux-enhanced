#!/usr/bin/env bash
#
# Fail when EmojiWidthData.java no longer matches the Unicode inputs and generator.
# The generator compares in memory, so no temporary Java file is written.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
exec python3 "$ROOT/scripts/generate_emoji_widths.py" --check
