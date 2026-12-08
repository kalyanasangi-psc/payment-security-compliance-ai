"""ClamAV clamd client over TCP (INSTREAM), fail closed (ADR-0010 stage 2).

ClamAV runs unmodified in its own container and is only spoken to over the clamd socket protocol;
it is never linked or bundled (licence exception, ci-cd/licence-exceptions.json). clamd runs with
the pinned ``evidence-collection/clamav/clamd.conf``: exceeded limits and encrypted content are
reported as ``Heuristics.*`` FOUND, never passed. Only ``stream: OK`` is clean. ``FOUND`` is
infected; a clamd ``ERROR`` (size limit, parse failure) or any unrecognised reply is an error
verdict, which the scan stage treats as a rejection. A transport failure raises
:class:`ScannerUnavailableError` (retried, then the upload fails).
"""

from __future__ import annotations

import re
import socket
import struct

from psc_evidence.pipeline.ports import Readable, ScannerUnavailableError, ScanResult, ScanVerdict

_CHUNK = 64 * 1024
_MAX_REPLY = 4096
_VERSION = re.compile(r"^ClamAV ([0-9][0-9A-Za-z.\-]{0,31})(?:/([0-9]{1,12}))?(?:/.*)?$")
_FOUND = re.compile(r"^stream: (.{1,256}) FOUND$")


class ScanTooLargeError(Exception):
    """The stream is larger than the configured cap; never streamed further."""


class ClamdScanner:
    """clamd at ``host:port``. Each call opens one connection with connect and read timeouts."""

    def __init__(
        self, host: str, port: int, *, connect_timeout: float = 5.0, read_timeout: float = 120.0
    ) -> None:
        self._address = (host, port)
        self._connect_timeout = connect_timeout
        self._read_timeout = read_timeout

    def ping(self) -> bool:
        try:
            return self._command(b"zPING\0") == "PONG"
        except ScannerUnavailableError:
            return False

    def version(self) -> str:
        """``clamav-<engine>+db.<signature version>`` (Core's tool-version pattern)."""
        reply = self._command(b"zVERSION\0")
        match = _VERSION.match(reply)
        if match is None:
            raise ScannerUnavailableError("unrecognised clamd version reply")
        engine, database = match.groups()
        return f"clamav-{engine}+db.{database}" if database else f"clamav-{engine}"

    def scan(self, stream: Readable, max_bytes: int) -> ScanResult:
        """Streams ``stream`` to clamd. Raises :class:`ScanTooLargeError` past ``max_bytes``."""
        sock = self._connect()
        try:
            sent = 0
            try:
                sock.sendall(b"zINSTREAM\0")
                while chunk := stream.read(_CHUNK):
                    sent += len(chunk)
                    if sent > max_bytes:
                        raise ScanTooLargeError
                    sock.sendall(struct.pack(">I", len(chunk)) + chunk)
                sock.sendall(struct.pack(">I", 0))
            except OSError:
                # clamd may stop reading and reply with an error (its own size limit).
                reply = self._reply(sock, tolerate_errors=True)
                if reply:
                    return _parse(reply)
                raise ScannerUnavailableError("clamd connection lost while streaming") from None
            return _parse(self._reply(sock))
        finally:
            sock.close()

    # ---------- Transport ----------

    def _connect(self) -> socket.socket:
        try:
            sock = socket.create_connection(self._address, timeout=self._connect_timeout)
        except OSError as e:
            raise ScannerUnavailableError("clamd unreachable") from e
        sock.settimeout(self._read_timeout)
        return sock

    def _command(self, command: bytes) -> str:
        sock = self._connect()
        try:
            try:
                sock.sendall(command)
            except OSError as e:
                raise ScannerUnavailableError("clamd command failed") from e
            return self._reply(sock)
        finally:
            sock.close()

    @staticmethod
    def _reply(sock: socket.socket, *, tolerate_errors: bool = False) -> str:
        """The reply up to its NUL terminator (bounded)."""
        data = b""
        try:
            while b"\0" not in data and len(data) <= _MAX_REPLY:
                chunk = sock.recv(_MAX_REPLY)
                if not chunk:
                    break
                data += chunk
        except OSError as e:
            if tolerate_errors:
                return data.split(b"\0", 1)[0].decode("utf-8", "replace").strip()
            raise ScannerUnavailableError("clamd reply failed") from e
        if b"\0" not in data:
            if tolerate_errors:
                return data.decode("utf-8", "replace").strip()
            raise ScannerUnavailableError("clamd reply incomplete")
        return data.split(b"\0", 1)[0].decode("utf-8", "replace").strip()


def _parse(reply: str) -> ScanResult:
    if reply == "stream: OK":
        return ScanResult(ScanVerdict.CLEAN)
    found = _FOUND.match(reply)
    if found is not None:
        return ScanResult(ScanVerdict.INFECTED, found.group(1))
    # "... ERROR" and anything unexpected: never clean.
    return ScanResult(ScanVerdict.ERROR, reply[:256])
