#!/data/data/com.termux/files/usr/bin/bash
# One-time setup for using Antigravity (agy) as Jarvis's brain inside Termux.
# Installs agy if missing, enables allow-external-apps, copies start-antigravity.sh, and starts the hub.
set -u

SRC="$(cd "$(dirname "$0")" && pwd)"
DEST="$HOME/.jarvis"
STAMP="$(date +%Y%m%d-%H%M%S)"

backup() { [ -e "$1" ] && cp -p "$1" "$1.bak-$STAMP" && echo "  backed up $1"; }

mkdir -p "$DEST" "$HOME/.termux"
chmod 700 "$DEST" 2>/dev/null || true

echo "1. Checking Antigravity CLI (agy)"
AGY_BIN=""
for candidate in "$HOME/.local/bin/agy" "$HOME/.gemini/bin/agy" "$(command -v agy 2>/dev/null || true)"; do
  if [ -n "$candidate" ] && [ -x "$candidate" ]; then
    AGY_BIN="$candidate"
    break
  fi
done

if [ -n "$AGY_BIN" ]; then
  echo "  already installed at $AGY_BIN"
else
  if ! command -v curl >/dev/null 2>&1; then
    echo "  curl is missing; installing via pkg..."
    pkg install -y curl || exit 1
  fi
  echo "  installing official agy CLI..."
  curl -fsSL https://antigravity.google/cli/install.sh | bash || exit 1
fi

echo "2. Copying start-antigravity.sh -> $DEST"
if [ -f "$SRC/start-antigravity.sh" ]; then
  backup "$DEST/start-antigravity.sh"
  cp "$SRC/start-antigravity.sh" "$DEST/start-antigravity.sh"
  chmod 700 "$DEST/start-antigravity.sh"
else
  echo "  warning: $SRC/start-antigravity.sh not found next to installer" >&2
fi

echo "3. Enabling Termux allow-external-apps"
PROPS="$HOME/.termux/termux.properties"
if [ -f "$PROPS" ] && grep -Eq '^[[:space:]]*allow-external-apps[[:space:]]*=[[:space:]]*true' "$PROPS"; then
  echo "  already enabled"
else
  backup "$PROPS"
  if [ -f "$PROPS" ] && grep -Eq '^[[:space:]]*#?[[:space:]]*allow-external-apps' "$PROPS"; then
    sed -i -E 's/^[[:space:]]*#?[[:space:]]*allow-external-apps.*/allow-external-apps = true/' "$PROPS"
  else
    printf '\nallow-external-apps = true\n' >> "$PROPS"
  fi
  command -v termux-reload-settings >/dev/null 2>&1 && termux-reload-settings
  echo "  enabled"
fi

if [ -x "$DEST/start-antigravity.sh" ]; then
  echo "4. Starting agy hub on 127.0.0.1:1235"
  bash "$DEST/start-antigravity.sh"
fi

echo "Done! Return to Jarvis and tap 'Sign in with Google'."
