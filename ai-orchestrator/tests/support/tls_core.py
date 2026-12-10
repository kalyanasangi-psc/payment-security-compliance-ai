"""The fake Core behind a real TLS 1.3 listener with client certificates (stdlib http.server)."""

from __future__ import annotations

import ssl
import threading
from collections.abc import Iterator
from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

from cryptography import x509

from psc_ai_orchestrator.core.transport import TransportError

from .fake_core import FakeCore, Peer
from .pki import Issued, TestCa


@contextmanager
def tls_core(core: FakeCore, ca: TestCa, directory: Path) -> Iterator[tuple[int, list[dict[str, str]]]]:
    server_cert, server_key = ca.server().write(directory, "core-server")
    ca_file = ca.write(directory, "core-ca")
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.minimum_version = ssl.TLSVersion.TLSv1_3
    context.verify_mode = ssl.CERT_REQUIRED
    context.load_cert_chain(str(server_cert), str(server_key))
    context.load_verify_locations(str(ca_file))
    seen: list[dict[str, str]] = []

    class Handler(BaseHTTPRequestHandler):
        def log_message(self, format: str, *args: object) -> None:  # noqa: A002
            return

        def do_POST(self) -> None:  # noqa: N802
            der = self.connection.getpeercert(binary_form=True)  # type: ignore[attr-defined]
            cert = x509.load_der_x509_certificate(der)
            headers = {k: v for k, v in self.headers.items()}
            seen.append({**headers, "tls": self.connection.version() or ""})  # type: ignore[attr-defined]
            length = int(self.headers.get("Content-Length", "0"))
            body = self.rfile.read(length)
            try:
                answer = core.handle(self.path, headers, body, Peer(der, cert.subject.rfc4514_string(), True))
            except TransportError:
                self.close_connection = True
                return
            self.send_response(answer.status)
            self.send_header("Content-Type", answer.content_type)
            self.send_header("Content-Length", str(len(answer.body)))
            self.end_headers()
            self.wfile.write(answer.body)

    server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    server.socket = context.wrap_socket(server.socket, server_side=True)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    try:
        yield int(server.server_address[1]), seen
    finally:
        server.shutdown()
        server.server_close()


def write_identity(identity: Issued, directory: Path, name: str) -> tuple[Path, Path]:
    return identity.write(directory, name)
