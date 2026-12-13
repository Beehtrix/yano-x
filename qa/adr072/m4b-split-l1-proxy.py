"""Soak-only L1 source: transaction history (txs/...) from DevKit's store, everything else from the node's API.

usage: python3 -I m4b-split-l1-proxy.py <port> <node /api/v1/ base> <store /api/v1/ base>
"""
import sys
import urllib.error
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

PORT, NODE, STORE = int(sys.argv[1]), sys.argv[2].rstrip("/") + "/", sys.argv[3].rstrip("/") + "/"
PREFIX = "/api/v1/"


class Handler(BaseHTTPRequestHandler):
    def _forward(self):
        path = self.path[len(PREFIX):] if self.path.startswith(PREFIX) else self.path.lstrip("/")
        upstream = STORE if path.startswith("txs/") else NODE
        length = int(self.headers.get("Content-Length") or 0)
        body = self.rfile.read(length) if length else None
        request = urllib.request.Request(upstream + path, data=body, method=self.command)
        for header in ("Content-Type", "Accept"):
            if self.headers.get(header):
                request.add_header(header, self.headers[header])
        try:
            with urllib.request.urlopen(request, timeout=60) as response:
                status, data, ctype = response.status, response.read(), response.headers.get("Content-Type")
        except urllib.error.HTTPError as error:
            status, data, ctype = error.code, error.read(), error.headers.get("Content-Type")
        except Exception as error:  # noqa: BLE001
            status, data, ctype = 502, ('{"status_code":502,"error":"%s"}' % type(error).__name__).encode(), None
        self.send_response(status)
        self.send_header("Content-Type", ctype or "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    do_GET = do_POST = _forward

    def log_message(self, *args):
        pass


ThreadingHTTPServer(("127.0.0.1", PORT), Handler).serve_forever()
