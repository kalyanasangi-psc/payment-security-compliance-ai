"""The calls to Core, over TLS with a certificate of this service only (INTERNAL_PIPELINE_CONTRACT)."""

from __future__ import annotations

import http.client
import json
import re
import secrets
import ssl
from collections.abc import Mapping
from pathlib import Path
from typing import Any
from uuid import UUID

_MAX_ANSWER = 256 * 1024
_CODE = re.compile(r"[A-Z][A-Z0-9_]{0,63}")


class UnavailableError(Exception):
    """Core cannot be reached or says that it should be asked again."""


class RefusedError(Exception):
    """Core refuses this call; asking again gives the same answer."""

    def __init__(self, code: str) -> None:
        super().__init__(code)
        self.code = code


def client_context(tls: Path) -> ssl.SSLContext:
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    context.minimum_version = ssl.TLSVersion.TLSv1_2
    context.load_verify_locations(cafile=str(tls / "ca.pem"))
    context.load_cert_chain(certfile=str(tls / "tester.pem"), keyfile=str(tls / "tester.key"))
    return context


class Core:
    def __init__(self, host: str, port: int, context: ssl.SSLContext) -> None:
        if context.verify_mode is not ssl.CERT_REQUIRED or not context.check_hostname:
            raise ValueError("Core's certificate has to be checked")
        self._host = host
        self._port = port
        self._context = context

    def claim(self) -> tuple[UUID, UUID, str] | None:
        answer = self._send("claim", {})
        if answer.get("jobId") is None:
            return None
        try:
            job, lease, signed = UUID(answer["jobId"]), UUID(answer["lease"]), answer["job"]
        except (KeyError, ValueError, TypeError, AttributeError):
            raise UnavailableError from None
        if not isinstance(signed, str):
            raise UnavailableError
        return job, lease, signed

    def withdrawn(self) -> str:
        found = self._send("withdrawn", {}, seconds=5.0).get("list")
        if not isinstance(found, str):
            raise UnavailableError
        return found

    def alive(self, job: UUID, lease: UUID) -> bool:
        """Whether the job may go on."""
        return self._send(f"{job}/alive", {"lease": str(lease)}, seconds=5.0).get("ended") is False

    def result(self, job: UUID, lease: UUID, body: Mapping[str, Any]) -> Mapping[str, str]:
        """The form that the file is to be sent with."""
        fields = self._send(f"{job}/result", {**body, "lease": str(lease)}).get("fields")
        if not isinstance(fields, dict) or not all(isinstance(v, str) for v in fields.values()):
            raise UnavailableError
        return fields

    def failed(self, job: UUID, lease: UUID, reason: str) -> None:
        self._send(f"{job}/failed", {"lease": str(lease), "reason": reason})

    def _send(self, path: str, body: Mapping[str, Any], seconds: float = 30.0) -> dict[str, Any]:
        connection = http.client.HTTPSConnection(
            self._host, self._port, context=self._context, timeout=seconds
        )
        try:
            headers = {"Content-Type": "application/json", "Accept": "application/json"}
            connection.request("POST", f"/internal/test-jobs/{path}", json.dumps(body).encode(), headers)
            response = connection.getresponse()
            data, status = response.read(_MAX_ANSWER + 1), response.status
        except (OSError, http.client.HTTPException):
            raise UnavailableError from None
        finally:
            connection.close()
        try:
            answer = json.loads(data) if len(data) <= _MAX_ANSWER else None
        except (ValueError, RecursionError):
            answer = None
        if status == 200 and isinstance(answer, dict):
            return answer
        code = answer.get("code") if isinstance(answer, dict) else None
        again = status in (408, 425, 429) or status >= 500 or status < 400 or code == "CONCURRENT_UPDATE"
        if again or not isinstance(code, str) or not _CODE.fullmatch(code):
            raise UnavailableError
        raise RefusedError(code)


def upload(port: int, fields: Mapping[str, str], content: bytes) -> bool:
    """Posts a file to the receiver on this machine, where every upload goes."""
    boundary = secrets.token_hex(16)
    body = bytearray()
    for name, value in fields.items():
        if re.search(r'[\r\n"]', name) or re.search(r"[\r\n]", value):
            raise ValueError("form field")
        body += f'--{boundary}\r\nContent-Disposition: form-data; name="{name}"\r\n\r\n{value}\r\n'.encode()
    body += f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="file"\r\n'.encode()
    body += b"Content-Type: application/json\r\n\r\n" + content + f"\r\n--{boundary}--\r\n".encode()
    connection = http.client.HTTPConnection("127.0.0.1", port, timeout=30)
    try:
        kind = f"multipart/form-data; boundary={boundary}"
        connection.request("POST", "/local-upload", bytes(body), {"Content-Type": kind})
        return connection.getresponse().status in (204, 409)  # 409: it arrived before
    except (OSError, http.client.HTTPException):
        return False
    finally:
        connection.close()
