#!/data/data/com.termux/files/usr/bin/bash
# Starts the loopback agy-bridge.py server on 127.0.0.1:1235.
# Idempotent: exits 0 when agy-bridge already responds on /health.
set -u

PORT="${AGY_HUB_PORT:-1235}"
JARVIS_DIR="$HOME/.jarvis"
BRIDGE="$JARVIS_DIR/agy-bridge.py"
LOG_FILE="$JARVIS_DIR/antigravity.log"
PID_FILE="$JARVIS_DIR/antigravity.pid"

mkdir -p "$JARVIS_DIR"
chmod 700 "$JARVIS_DIR" 2>/dev/null || true

# Already running agy-bridge?
if command -v curl >/dev/null 2>&1; then
  body="$(curl -s --max-time 1 "http://127.0.0.1:${PORT}/health" 2>/dev/null || true)"
  case "$body" in
    *'"agy-bridge"'*) exit 0 ;;
  esac
fi

if ! command -v python3 >/dev/null 2>&1; then
  echo "python3 is missing. Run install-antigravity.sh first." >&2
  exit 127
fi

if [ ! -f "$BRIDGE" ]; then
  echo "agy-bridge.py is missing at $BRIDGE." >&2
  exit 127
fi

# Stop any legacy `agy --hub` still holding the port.
pkill -f "agy --hub" 2>/dev/null || true
pkill -f "agy-bridge.py" 2>/dev/null || true
sleep 1

umask 077
: > "$LOG_FILE"
chmod 600 "$LOG_FILE" 2>/dev/null || true

AGY_HUB_PORT="$PORT" nohup python3 "$BRIDGE" >>"$LOG_FILE" 2>&1 < /dev/null &
echo "$!" > "$PID_FILE"
chmod 600 "$PID_FILE" 2>/dev/null || true
exit 0
