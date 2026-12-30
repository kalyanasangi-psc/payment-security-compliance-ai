"""The practice website of `make local`: our own, with invented content, and weak on purpose.

It is the only address that security tests may reach (ADR-0022 amendment 1). Tests see it over HTTPS inside
Docker. On this machine it also has a page of its own, http://127.0.0.1:8093, where the file that proves
control is put and the weaknesses are repaired or brought back.
"""

from __future__ import annotations

import argparse
import html
import json
import re
import ssl
import sys
import tempfile
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlsplit

CHALLENGE = re.compile(r"/\.well-known/psc-challenge/[0-9a-f-]{36}")
PAGES = {
    "/": "<h1>Practice shop</h1><p>An invented shop.</p><a href='/products'>Products</a> "
    "<a href='/contact'>Contact</a>",
    "/products": "<h1>Products</h1><ul><li>Blue pen</li><li>Red pen</li></ul><a href='/'>Start</a>",
    "/contact": "<h1>Contact</h1><p>Nobody reads this.</p><a href='/away'>Partner</a>",
}
GOOD = {
    "Strict-Transport-Security": "max-age=31536000; includeSubDomains",
    "Content-Security-Policy": "default-src 'none'; form-action 'none'; base-uri 'none'; "
    "frame-ancestors 'none'",
    "X-Content-Type-Options": "nosniff",
    "Referrer-Policy": "no-referrer",
    "Permissions-Policy": "camera=(), microphone=(), geolocation=()",
    "Cross-Origin-Resource-Policy": "same-origin",
    "Cross-Origin-Opener-Policy": "same-origin",
    "Cross-Origin-Embedder-Policy": "require-corp",
    "Cache-Control": "no-store",
}


class State:
    repaired = False
    files: dict[str, str] = {}  # noqa: RUF012 - one website per program
    weak: ssl.SSLContext
    good: ssl.SSLContext


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    timeout = 20

    def version_string(self) -> str:
        return "practice" if State.repaired else "practice/1.4.2"

    def log_message(self, format: str, *args: object) -> None:  # noqa: A002
        """Nothing."""

    def answer(self, status: int, text: str, kind: str = "text/html; charset=utf-8", **more: str) -> None:
        content = text.encode()
        self.send_response(status)
        self.send_header("Content-Type", kind)
        self.send_header("Content-Length", str(len(content)))
        for name, value in more.items():
            self.send_header(name.replace("_", "-"), value)
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(content)

    def challenge(self, path: str) -> bool:
        if not CHALLENGE.fullmatch(path):
            return False
        found = State.files.get(path)
        self.answer(200 if found else 404, found or "", "text/plain")
        return True


class Shop(Handler):
    """What a test sees."""

    def do_GET(self) -> None:  # noqa: N802
        path = urlsplit(self.path).path
        if self.challenge(path):
            return
        if path == "/away":  # leads out of what may be tested
            return self.answer(302, "", Location="https://elsewhere.psc.test:8443/")
        page = PAGES.get(path)
        body = page or "<h1>Not found</h1>"
        text = f"<!doctype html><html lang='en'><title>Practice shop</title>{body}</html>"
        if State.repaired:
            more = {**GOOD, "Set-Cookie": "visit=1; Secure; HttpOnly; SameSite=Strict; Path=/"}
        else:
            more = {"Set-Cookie": "visit=1; Path=/"}
        self.answer(200 if page else 404, text, **more)

    do_HEAD = do_GET  # noqa: N815


class Control(Handler):
    """The page on this machine."""

    def do_GET(self) -> None:  # noqa: N802
        path = urlsplit(self.path).path
        if path == "/health":
            return self.answer(200, "{}", "application/json")
        if self.challenge(path):
            return
        if path != "/":
            return self.answer(404, "")
        now = "repaired" if State.repaired else "weak on purpose"
        files = "".join(f"<li>{html.escape(f)}</li>" for f in State.files) or "<li>none</li>"
        self.answer(
            200,
            f"""<!doctype html><html lang="en"><meta charset="utf-8"><title>Practice website</title>
<style>body{{font:16px system-ui;max-width:44rem;margin:2rem auto;padding:0 1rem}}
label{{display:block;margin:.8rem 0}}input{{width:100%;font:inherit;padding:.3rem}}
button{{font:inherit;padding:.4rem 1rem}}</style>
<h1>Practice website</h1><p>It is now <strong>{now}</strong>.</p>
<form method="post" action="/settings"><input type="hidden" name="repaired"
 value="{"no" if State.repaired else "yes"}"><button>{
                "Bring the weaknesses back" if State.repaired else "Repair it"
            }</button></form>
<h2>Prove control</h2><form method="post" action="/file">
<label>Address of the file <input name="address" required></label>
<label>Content <input name="content" required></label><button>Put the file here</button></form>
<h2>Files</h2><ul>{files}</ul></html>""",
        )

    def do_POST(self) -> None:  # noqa: N802
        origin = self.headers.get("Origin")
        if origin is not None and origin != f"http://{self.headers.get('Host')}":
            return self.answer(403, "")
        size = min(int(self.headers.get("Content-Length", "0")), 65536)
        form = parse_qs(self.rfile.read(size).decode("utf-8", "replace"))
        if self.path == "/settings":
            State.repaired = form.get("repaired") == ["yes"]
        elif self.path == "/file":
            path = urlsplit(form.get("address", [""])[0].strip()).path
            if not CHALLENGE.fullmatch(path) or len(State.files) >= 100:
                return self.answer(400, "This is not the address of such a file.", "text/plain")
            State.files[path] = form.get("content", [""])[0].strip()[:200]
        else:
            return self.answer(404, "")
        self.answer(303, "", Location="/")


class Server(ThreadingHTTPServer):
    daemon_threads = True

    def handle_error(self, request: object, client_address: object) -> None:
        """A test hangs up in the middle of a hello; that is no error."""


class SecureServer(Server):
    def finish_request(self, request: object, client_address: object) -> None:
        request.settimeout(20)  # type: ignore[attr-defined]
        context = State.good if State.repaired else State.weak
        with context.wrap_socket(request, server_side=True) as secured:  # type: ignore[arg-type]
            super().finish_request(secured, client_address)  # type: ignore[arg-type]


def contexts(certificate: str) -> None:
    with tempfile.NamedTemporaryFile("w", suffix=".pem", dir="/tmp") as file:  # noqa: S108
        file.write(certificate)
        file.flush()
        State.weak = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        State.weak.set_ciphers("ALL:@SECLEVEL=0")
        State.weak.minimum_version = ssl.TLSVersion.TLSv1
        State.weak.load_cert_chain(file.name)
        State.good = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        State.good.set_ciphers("ECDHE+AESGCM:ECDHE+CHACHA20")
        State.good.minimum_version = ssl.TLSVersion.TLSv1_2
        State.good.load_cert_chain(file.name)


def main() -> None:
    parser = argparse.ArgumentParser(description="The practice website of security tests.")
    parser.add_argument("--port", type=int, default=8443)
    parser.add_argument("--control-port", type=int, default=8080)
    args = parser.parse_args()
    # Certificate and key come in once and are kept in memory only.
    contexts(json.loads(sys.stdin.buffer.readline(65536))["certificate"])
    control = Server(("0.0.0.0", args.control_port), Control)  # noqa: S104 - published on 127.0.0.1 only
    threading.Thread(target=control.serve_forever, daemon=True).start()
    SecureServer(("0.0.0.0", args.port), Shop).serve_forever()  # noqa: S104 - in Docker's own network


if __name__ == "__main__":
    main()
