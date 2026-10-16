"""Loopback-only endpoint for MuMu via adb reverse or its 10.0.2.2 alias."""

import json
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer


class Handler(BaseHTTPRequestHandler):
    def do_GET(self):
        if self.path != "/probe":
            self.send_error(404)
            return
        payload = json.dumps(
            {"source": "hook-fixture", "message": "你好 Vector"},
            ensure_ascii=False,
        ).encode("utf-8")
        self.send_response(200)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)


if __name__ == "__main__":
    print("Listening on http://127.0.0.1:8099/probe", flush=True)
    ThreadingHTTPServer(("127.0.0.1", 8099), Handler).serve_forever()
