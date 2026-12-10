"""Transport to Core's tool listener: HTTPS with mutual TLS 1.3 (ADR-0018 amendment 1).

The client certificate (subject ``ai-orchestrator``, issued by the internal CA) is the AI service's
identity; OBO tokens are bound to it (``cnf.x5t#S256``). The server is verified against the internal
CA only, with host name checking. Requests always carry ``Content-Length`` (Core answers 411 to
chunked bodies) and responses are read up to a cap.
"""

from __future__ import annotations

import base64
import hashlib
import http.client
import ssl
from collections.abc import Mapping
from dataclasses import dataclass
from pathlib import Path
from typing import Protocol

from cryptography import x509
from cryptography.hazmat.primitives.serialization import Encoding

MAX_RESPONSE = 64 * 1024 + 4096  # Core caps a result at 64 KB; headroom for the problem shape


@dataclass(frozen=True, slots=True)
class RawResponse:
    status: int
    content_type: str
    body: bytes


class TransportError(Exception):
    """Connection, TLS or timeout failure, or an oversized answer (never contains a body)."""


class Transport(Protocol):
    def post(self, path: str, headers: Mapping[str, str], body: bytes) -> RawResponse: ...


def client_context(ca_file: Path, cert_file: Path, key_file: Path) -> ssl.SSLContext:
    """TLS 1.3 client context: server verified against ``ca_file`` only; our certificate set."""
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    context.minimum_version = ssl.TLSVersion.TLSv1_3
    context.verify_mode = ssl.CERT_REQUIRED
    context.check_hostname = True
    context.load_verify_locations(cafile=str(ca_file))
    context.load_cert_chain(certfile=str(cert_file), keyfile=str(key_file))
    return context


def thumbprint(cert_file: Path) -> str:
    """RFC 8705 ``x5t#S256`` of the first certificate in ``cert_file`` (PEM)."""
    cert = x509.load_pem_x509_certificate(cert_file.read_bytes())
    digest = hashlib.sha256(cert.public_bytes(Encoding.DER)).digest()
    return base64.urlsafe_b64encode(digest).rstrip(b"=").decode("ascii")


class HttpsTransport:
    """One connection per call (calls are sequential per run; Core's listener is local to the VPC)."""

    def __init__(self, host: str, port: int, context: ssl.SSLContext, *, timeout: float = 15.0) -> None:
        if context.verify_mode is not ssl.CERT_REQUIRED or not context.check_hostname:
            raise ValueError("the Core tool client requires server verification")
        if context.minimum_version is not ssl.TLSVersion.TLSv1_3:
            raise ValueError("the Core tool client requires TLS 1.3")
        self._host = host
        self._port = port
        self._context = context
        self._timeout = timeout

    def post(self, path: str, headers: Mapping[str, str], body: bytes) -> RawResponse:
        connection = http.client.HTTPSConnection(
            self._host, self._port, context=self._context, timeout=self._timeout
        )
        try:
            connection.request("POST", path, body=body, headers=dict(headers))
            response = connection.getresponse()
            data = response.read(MAX_RESPONSE + 1)
            status = response.status
            content_type = response.getheader("Content-Type", "") or ""
        except (OSError, http.client.HTTPException) as e:  # includes ssl.SSLError and timeouts
            raise TransportError(f"core unreachable ({type(e).__name__})") from None
        finally:
            connection.close()
        if len(data) > MAX_RESPONSE:
            raise TransportError("core response too large")
        return RawResponse(status, content_type, data)

    def __repr__(self) -> str:
        return f"HttpsTransport({self._host}:{self._port})"
