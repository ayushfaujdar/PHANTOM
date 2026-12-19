#!/usr/bin/env python3
"""PHANTOM relay bridge (VM-side).

Listens on 127.0.0.1:18081 and forwards every request to the PHANTOM server
on the phone (http://100.100.100.100:8081) via the runtime HTTP egress proxy,
because this VM cannot reach the tailnet directly.

cloudflared uses this bridge as its origin, so a public Cloudflare Tunnel URL
reaches the phone without any inbound port on this VM.

Security notes:
- The egress proxy credential comes from the HTTPS_PROXY environment variable
  at runtime. It is never written to a file or a log.
- Logs carry method, path, status and duration only. No headers, no bodies,
  no tokens, no Authorization values.
- This bridge does not authenticate anything. Authentication is the phone's
  job (pairing sessions now, password + TOTP from v0.5.0).
"""

import base64
import http.client
import http.server
import os
import socket
import sys
import time
import urllib.parse

LISTEN_HOST = "127.0.0.1"
LISTEN_PORT = 18081
PHONE_ORIGIN = "http://100.100.100.100:8081"
# Per-socket-operation timeout (connect + each read). Media streams are long
# lived, so this must be generous; a stalled chunk still aborts eventually.
ORIGIN_TIMEOUT = 120

# Hop-by-hop headers that must never be forwarded either way.
HOP_BY_HOP = {
    "connection",
    "keep-alive",
    "proxy-authenticate",
    "proxy-authorization",
    "te",
    "trailer",
    "transfer-encoding",
    "upgrade",
}


def proxy_config():
    """Return (host, port, auth_header) for the runtime egress proxy."""
    raw = os.environ.get("HTTPS_PROXY") or os.environ.get("https_proxy") or ""
    if not raw:
        raise RuntimeError("HTTPS_PROXY is not set; cannot reach the tailnet")
    parsed = urllib.parse.urlparse(raw)
    # The runtime proxy for tailnet access lives on port 3130.
    host = parsed.hostname
    port = 3130
    auth = None
    if parsed.username and parsed.password:
        creds = f"{urllib.parse.unquote(parsed.username)}:{urllib.parse.unquote(parsed.password)}"
        auth = "Basic " + base64.b64encode(creds.encode()).decode()
    if not host:
        raise RuntimeError("Could not parse HTTPS_PROXY host")
    return host, port, auth


PROXY_HOST, PROXY_PORT, PROXY_AUTH = proxy_config()
ORIGIN = urllib.parse.urlparse(PHONE_ORIGIN)


class BridgeHandler(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    server_version = "PhantomBridge/1.0"

    # Silence the default stderr access log (it would print paths only, but
    # we log in our own format instead).
    def log_message(self, *args):
        pass

    def _handle(self):
        started = time.monotonic()
        status = 502
        try:
            # Absolute-form request line for the forward proxy.
            target = f"{PHONE_ORIGIN}{self.path}"
            headers = {}
            for key, value in self.headers.items():
                if key.lower() in HOP_BY_HOP:
                    continue
                headers[key] = value
            headers["Host"] = ORIGIN.netloc
            if PROXY_AUTH:
                headers["Proxy-Authorization"] = PROXY_AUTH

            body = None
            length = self.headers.get("Content-Length")
            if length is not None:
                n = int(length)
                body = self.rfile.read(n) if n > 0 else b""

            conn = http.client.HTTPConnection(
                PROXY_HOST, PROXY_PORT, timeout=ORIGIN_TIMEOUT
            )
            try:
                conn.request(self.command, target, body=body, headers=headers)
                resp = conn.getresponse()
                status = resp.status
                self.send_response(status)
                for key, value in resp.getheaders():
                    if key.lower() in HOP_BY_HOP:
                        continue
                    self.send_header(key, value)
                self.end_headers()
                # Stream the body in chunks; never buffer a whole file.
                while True:
                    chunk = resp.read(65536)
                    if not chunk:
                        break
                    self.wfile.write(chunk)
            finally:
                conn.close()
        except (OSError, http.client.HTTPException, ValueError) as exc:
            status = 502
            try:
                payload = b"Bad gateway: phone unreachable"
                self.send_response(502)
                self.send_header("Content-Type", "text/plain")
                self.send_header("Content-Length", str(len(payload)))
                self.end_headers()
                self.wfile.write(payload)
            except OSError:
                pass
            print(f"bridge error: {exc.__class__.__name__}", file=sys.stderr)
        finally:
            elapsed = time.monotonic() - started
            print(
                f"{self.command} {self.path} -> {status} in {elapsed:.1f}s",
                flush=True,
            )

    do_GET = _handle
    do_POST = _handle
    do_PUT = _handle
    do_DELETE = _handle
    do_HEAD = _handle
    do_OPTIONS = _handle
    do_PATCH = _handle


def main():
    server = http.server.ThreadingHTTPServer(
        (LISTEN_HOST, LISTEN_PORT), BridgeHandler
    )
    server.daemon_threads = True
    print(
        f"phantom bridge listening on {LISTEN_HOST}:{LISTEN_PORT} "
        f"-> {PHONE_ORIGIN} via {PROXY_HOST}:{PROXY_PORT}",
        flush=True,
    )
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
