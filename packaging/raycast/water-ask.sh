#!/usr/bin/env bash

# Required parameters:
# @raycast.schemaVersion 1
# @raycast.title Water: Compile Context from Clipboard
# @raycast.mode silent

# Optional parameters:
# @raycast.icon 💧
# @raycast.packageName waterj

# Documentation:
# @raycast.description Reads the question on your clipboard, compiles relevant context from your water library with ask-safely citations, and writes the briefing back to your clipboard.

set -euo pipefail

WATER_BIN="${WATER_BIN:-$HOME/.local/bin/water}"
if [ ! -x "$WATER_BIN" ]; then
  WATER_BIN="$(command -v water || true)"
fi
if [ -z "$WATER_BIN" ]; then
  echo "water CLI not found. Run ./install.sh first." >&2
  exit 1
fi

QUESTION="$(pbpaste)"
if [ -z "${QUESTION// }" ]; then
  echo "Clipboard is empty — copy a question first." >&2
  exit 1
fi

OUT="$(printf '%s' "$QUESTION" | "$WATER_BIN" ask --ask-safely --format md 2>/tmp/water-raycast.err)"
printf '%s' "$OUT" | pbcopy
SUMMARY="$(tail -n 1 /tmp/water-raycast.err 2>/dev/null || echo 'Compiled context copied')"
echo "$SUMMARY"
