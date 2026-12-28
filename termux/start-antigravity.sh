#!/data/data/com.termux/files/usr/bin/bash
# Starts the official Antigravity CLI (agy) in loopback hub mode inside Termux.
# Idempotent: exits 0 immediately when localhost:1235 already answers.
set -u

PORT="${AGY_HUB_PORT:-1235}"
DATA_DIR="${AGY_DATA_DIR:-antigravity-cli}"
LOG_DIR="$HOME/.jarvis"
LOG_FILE="$LOG_DIR/antigravity.log"
PID_FILE="$LOG_DIR/antigravity.pid"

mkdir -p "$LOG_DIR"
chmod 700 "$LOG_DIR" 2>/dev/null || true

# Already running?
if command -v curl >/dev/null 2>&1; then
  code="$(curl -s -o /dev/null -w '%{http_code}' --max-time 1 "http://127.0.0.1:${PORT}/" 2>/dev/null || true)"
  if [ "$code" != "" ] && [ "$code" != "000" ]; then
    exit 0
  fi
fi

# Locate agy binary.
AGY_BIN=""
for candidate in "$HOME/.local/bin/agy" "$HOME/.gemini/bin/agy" "$(command -v agy 2>/dev/null || true)"; do
  if [ -n "$candidate" ] && [ -x "$candidate" ]; then
    AGY_BIN="$candidate"
    break
  fi
done

if [ -z "$AGY_BIN" ]; then
  echo "agy is not installed. Run install-antigravity.sh first." >&2
  exit 127
fi

# Keep log and session files private to Termux user.
umask 077
: > "$LOG_FILE"
chmod 600 "$LOG_FILE" 2>/dev/null || true

nohup "$AGY_BIN" --hub --hub-port="$PORT" --app_data_dir="$DATA_DIR" >>"$LOG_FILE" 2>&1 < /dev/null &
echo "$!" > "$PID_FILE"
chmod 600 "$PID_FILE" 2>/dev/null || true
exit 0
