#!/usr/bin/env python3
"""deskvolumed: HTTP control of the Linux desktop's default audio sink.

Backend for the "desk" target of the wrist-volume system (Home Assistant calls it
over 127.0.0.1; HA runs with host networking). Does what the i3 volume keys do
(pulsemixer on the default sink), via pactl. Stdlib only.

  GET  /volume            -> {"level": 0-100, "volume": 0.0-1.0, "muted": bool, "sink": name}
  POST /volume {"level":N} -> set the default sink (clamped 0-100), unmute, same JSON
  POST /mute {"muted":B}   -> mute / unmute, same JSON

Bearer token: first line of the file given by --token-file.
"""
import argparse, hmac, json, re, subprocess
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

SINK = "@DEFAULT_SINK@"


def pactl(*args):
    return subprocess.run(["pactl", *args], capture_output=True, text=True, timeout=5, check=True).stdout


def read():
    vol = pactl("get-sink-volume", SINK)
    pcts = [int(p) for p in re.findall(r"(\d+)%", vol)]
    muted = pactl("get-sink-mute", SINK).strip().endswith("yes")
    lvl = pcts[0] if pcts else 0
    return {"level": lvl, "volume": lvl / 100, "muted": muted, "sink": pactl("get-default-sink").strip()}


def set_level(n):
    n = max(0, min(100, int(round(n))))
    pactl("set-sink-volume", SINK, f"{n}%")
    pactl("set-sink-mute", SINK, "0")


def set_mute(m):
    pactl("set-sink-mute", SINK, "1" if m else "0")


def make_handler(token):
    class H(BaseHTTPRequestHandler):
        def _send(self, code, obj):
            body = json.dumps(obj).encode()
            self.send_response(code)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def _auth(self):
            got = self.headers.get("Authorization", "")
            if not hmac.compare_digest(got.encode(), f"Bearer {token}".encode()):
                self._send(401, {"error": "unauthorized"})
                return False
            return True

        def _body(self):
            n = int(self.headers.get("Content-Length") or 0)
            return json.loads(self.rfile.read(n) or b"{}")

        def do_GET(self):
            if not self._auth():
                return
            if self.path != "/volume":
                return self._send(404, {"error": "not found"})
            try:
                self._send(200, read())
            except Exception as e:
                self._send(500, {"error": str(e)})

        def do_POST(self):
            if not self._auth():
                return
            try:
                b = self._body()
                if self.path == "/volume":
                    set_level(float(b["level"]))
                elif self.path == "/mute":
                    set_mute(bool(b["muted"]))
                else:
                    return self._send(404, {"error": "not found"})
                self._send(200, read())
            except (KeyError, ValueError, TypeError) as e:
                self._send(400, {"error": f"bad request: {e}"})
            except Exception as e:
                self._send(500, {"error": str(e)})

        def log_message(self, *a):
            pass

    return H


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("--host", default="127.0.0.1")
    ap.add_argument("--port", type=int, default=8412)
    ap.add_argument("--token-file", required=True)
    a = ap.parse_args()
    tok = open(a.token_file).readline().strip()
    ThreadingHTTPServer((a.host, a.port), make_handler(tok)).serve_forever()
