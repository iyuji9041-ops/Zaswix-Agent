#!/usr/bin/env python3
"""Minimal loopback HTTP bridge wrapping the official Antigravity CLI (`agy`).

Uses only Python 3 stdlib (zero pip packages). Binds strictly to 127.0.0.1.
Never exposes arbitrary shell execution; only invokes `agy` with fixed flags.
"""
import json
import os
import re
import shutil
import subprocess
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

HOST = "127.0.0.1"
PORT = int(os.environ.get("AGY_HUB_PORT", "1235"))
CONV_ID_RE = re.compile(r"^[0-9a-fA-F-]{8,64}$")
MODEL_RE = re.compile(r"^[A-Za-z0-9._:/-]{1,80}$")

_procs_lock = threading.Lock()
_active_procs = {}
_auth_cache = {"at": 0.0, "ok": None, "msg": ""}


def find_agy():
    home = os.path.expanduser("~")
    for candidate in (
        os.path.join(home, ".local", "bin", "agy"),
        os.path.join(home, ".gemini", "bin", "agy"),
        shutil.which("agy") or "",
    ):
        if candidate and os.path.isfile(candidate) and os.access(candidate, os.X_OK):
            return candidate
    return None


def check_auth(force=False):
    now = time.time()
    if not force and _auth_cache["ok"] is not None and (now - _auth_cache["at"]) < 60:
        return _auth_cache["ok"], _auth_cache["msg"]
    agy = find_agy()
    if not agy:
        return False, "agy CLI is not installed."
    try:
        res = subprocess.run(
            [agy, "usage"],
            stdin=subprocess.DEVNULL,
            capture_output=True,
            text=True,
            timeout=15,
        )
        out = (res.stdout + "\n" + res.stderr).lower()
        if res.returncode == 0:
            ok, msg = True, "Signed in with Google"
        elif any(k in out for k in ("sign in", "login", "not authenticated", "unauthenticated", "no credentials")):
            ok, msg = False, "Not signed in. Tap Sign in with Google."
        else:
            ok, msg = False, (res.stderr or res.stdout).strip()[:200] or "Auth check failed."
    except Exception as e:
        ok, msg = False, str(e)[:200]
    _auth_cache["at"] = now
    _auth_cache["ok"] = ok
    _auth_cache["msg"] = msg
    return ok, msg


def set_auth_cached(ok, msg=""):
    _auth_cache["at"] = time.time()
    _auth_cache["ok"] = ok
    _auth_cache["msg"] = msg


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):
        return  # keep logs quiet and never print request payloads

    def _send_json(self, code, obj):
        body = json.dumps(obj).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def _read_json(self):
        length = int(self.headers.get("Content-Length", "0") or "0")
        if length <= 0 or length > 2 * 1024 * 1024:
            return {}
        raw = self.rfile.read(length)
        return json.loads(raw.decode("utf-8"))

    def do_GET(self):
        if self.path == "/health":
            self._send_json(200, {"ok": True, "engine": "agy-bridge", "agyFound": find_agy() is not None})
            return
        if self.path == "/auth/status":
            ok, msg = check_auth(force=False)
            self._send_json(200, {"hasValidAuth": ok, "uiMessage": msg})
            return
        self._send_json(404, {"error": "not_found"})

    def do_POST(self):
        if self.path == "/auth/logout":
            agy = find_agy()
            if not agy:
                self._send_json(503, {"error": "agy_missing"})
                return
            try:
                subprocess.run([agy, "logout"], stdin=subprocess.DEVNULL, capture_output=True, text=True, timeout=20)
                set_auth_cached(False, "Signed out.")
                self._send_json(200, {"ok": True})
            except Exception as e:
                self._send_json(500, {"error": str(e)[:200]})
            return

        if self.path == "/cancel":
            try:
                data = self._read_json()
                req_id = str(data.get("requestId", "")).strip()
            except Exception:
                req_id = ""
            killed = False
            with _procs_lock:
                proc = _active_procs.pop(req_id, None) if req_id else None
                if proc is not None:
                    try:
                        proc.terminate()
                        killed = True
                    except Exception:
                        pass
            self._send_json(200, {"cancelled": killed})
            return

        if self.path == "/chat":
            self._handle_chat()
            return

        self._send_json(404, {"error": "not_found"})

    def _handle_chat(self):
        agy = find_agy()
        if not agy:
            self._send_json(503, {"event": "error", "error": "agy CLI is not installed."})
            return
        try:
            data = self._read_json()
        except Exception:
            self._send_json(400, {"event": "error", "error": "invalid json"})
            return

        prompt = str(data.get("prompt", "")).strip()
        if not prompt:
            self._send_json(400, {"event": "error", "error": "empty prompt"})
            return

        conv_id = str(data.get("conversationId", "")).strip()
        model = str(data.get("model", "")).strip()
        req_id = str(data.get("requestId", "")).strip() or str(time.time_ns())

        cmd = [agy, "-p", prompt, "--output-format", "stream-json", "--mode", "auto"]
        if conv_id and CONV_ID_RE.match(conv_id):
            cmd.extend(["--conversation", conv_id])
        if model and model.lower() != "auto" and MODEL_RE.match(model):
            cmd.extend(["--model", model])

        self.send_response(200)
        self.send_header("Content-Type", "application/x-ndjson; charset=utf-8")
        self.send_header("Connection", "close")
        self.end_headers()

        proc = None
        stderr_lines = []
        try:
            proc = subprocess.Popen(
                cmd,
                stdin=subprocess.DEVNULL,
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                text=True,
                bufsize=1,
            )
            with _procs_lock:
                _active_procs[req_id] = proc

            def drain_stderr():
                try:
                    for ln in proc.stderr:
                        if len(stderr_lines) < 20:
                            stderr_lines.append(ln.strip())
                except Exception:
                    pass

            err_thread = threading.Thread(target=drain_stderr, daemon=True)
            err_thread.start()

            saw_result = False
            for raw in proc.stdout:
                line = raw.strip()
                if not line.startswith("{"):
                    continue
                if '"event":"result"' in line or '"event": "result"' in line:
                    saw_result = True
                    if '"status":"SUCCESS"' in line or '"status": "SUCCESS"' in line:
                        set_auth_cached(True, "Signed in with Google")
                self.wfile.write((line + "\n").encode("utf-8"))
                self.wfile.flush()

            rc = proc.wait(timeout=15)
            err_thread.join(timeout=2)
            if not saw_result and rc != 0:
                err_msg = " ".join(stderr_lines)[-300:] or f"agy exited with code {rc}"
                err_event = json.dumps({"event": "error", "error": err_msg}) + "\n"
                self.wfile.write(err_event.encode("utf-8"))
                self.wfile.flush()
        except (BrokenPipeError, ConnectionResetError):
            if proc is not None:
                try:
                    proc.terminate()
                except Exception:
                    pass
        except Exception as e:
            try:
                err_event = json.dumps({"event": "error", "error": str(e)[:250]}) + "\n"
                self.wfile.write(err_event.encode("utf-8"))
                self.wfile.flush()
            except Exception:
                pass
        finally:
            with _procs_lock:
                _active_procs.pop(req_id, None)


def main():
    server = ThreadingHTTPServer((HOST, PORT), Handler)
    server.serve_forever()


if __name__ == "__main__":
    main()
