"""The HTTP_CALL target: answers POST /charges/<key> with {"id": "ch-<key>"} and counts calls per key and per
Idempotency-Key. GET /stats returns the counters (the driver reads them after the run)."""
import base64
import zlib
import json
import threading
from collections import Counter
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

calls = Counter()
keys = Counter()
lock = threading.Lock()


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def _send(self, code, body):
        data = json.dumps(body).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def do_POST(self):
        length = int(self.headers.get("Content-Length") or 0)
        self.rfile.read(length)
        key = self.path.rsplit("/", 1)[-1]
        if self.path.startswith("/orders/"):
            # the on-behalf-of call: keep the claims of the bearer token it carried (not verified here; the
            # reconciler checks issuer and audience)
            auth = self.headers.get("Authorization", "")
            claims = {}
            if auth.startswith("Bearer ") and auth.count(".") == 2:
                part = auth[7:].split(".")[1]
                claims = json.loads(base64.urlsafe_b64decode(part + "=" * (-len(part) % 4)))
            with lock:
                obo[key] = {k: claims.get(k) for k in ("iss", "aud", "sub", "preferred_username", "azp", "act", "exp")}
            self._send(200 if claims else 401, {"id": f"ord-{key}"})
            return
        with lock:
            calls[key] += 1
            keys[self.headers.get("Idempotency-Key", "")] += 1
            per_charge.setdefault(key, set()).add(self.headers.get("Idempotency-Key", ""))
            first = calls[key] == 1
        if first and zlib.crc32(key.encode()) % 3 == 0:
            # a third of the charges fail once, so every run retries HTTP calls (with the same idempotency key)
            self._send(503, {"error": "try again"})
            return
        self._send(200, {"id": f"ch-{key}"})

    def do_GET(self):
        with lock:
            self._send(200, {"calls": dict(calls), "idempotencyKeys": len(keys),
                             "keysPerCharge": {k: sorted(v) for k, v in per_charge.items()},
                             "obo": dict(obo)})


per_charge = {}
obo = {}
ThreadingHTTPServer(("0.0.0.0", 8099), Handler).serve_forever()
