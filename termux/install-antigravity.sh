#!/data/data/com.termux/files/usr/bin/bash
# One-time setup for using Antigravity (agy) as Jarvis's brain inside Termux.
# Installs curl, python3, and agy if missing, enables allow-external-apps, copies bridge scripts, and starts agy-bridge.
set -u

SRC="$(cd "$(dirname "$0")" && pwd)"
DEST="$HOME/.jarvis"
STAMP="$(date +%Y%m%d-%H%M%S)"

backup() { [ -e "$1" ] && cp -p "$1" "$1.bak-$STAMP" && echo "  backed up $1"; }

mkdir -p "$DEST" "$HOME/.termux"
chmod 700 "$DEST" 2>/dev/null || true

echo "1. Checking curl and python3"
for pkg in curl python; do
  if ! command -v "${pkg/python/python3}" >/dev/null 2>&1; then
    pkg install -y "$pkg" || exit 1
  fi
done

echo "2. Checking Antigravity CLI (agy)"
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
  echo "  installing official agy CLI..."
  curl -fsSL https://antigravity.google/cli/install.sh | bash || exit 1
fi

echo "3. Copying bridge scripts -> $DEST"
for f in agy-bridge.py start-antigravity.sh; do
  if [ -f "$SRC/$f" ]; then
    backup "$DEST/$f"
    cp "$SRC/$f" "$DEST/$f"
    chmod 700 "$DEST/$f"
  else
    echo "  warning: $SRC/$f not found next to installer" >&2
  fi
done

echo "4. Enabling Termux allow-external-apps"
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
  echo "5. Starting agy-bridge on 127.0.0.1:1235"
  bash "$DEST/start-antigravity.sh"
fi

echo "Done! Return to Jarvis and tap 'Sign in with Google' (if not already signed in)."
