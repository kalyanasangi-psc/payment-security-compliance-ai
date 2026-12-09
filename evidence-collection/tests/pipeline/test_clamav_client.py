"""clamd client: protocol and fail-closed handling (real clamd plus scripted fake servers)."""

from __future__ import annotations

import io
import socket
import threading
from collections.abc import Iterator

import pytest
from conftest import Clamd
from malicious_corpus import eicar, zip_of

from psc_evidence.pipeline.clamav import ClamdScanner, ScanTooLargeError
from psc_evidence.pipeline.ports import ScannerUnavailableError, ScanVerdict


def test_real_clamd_clean_and_infected(clamd: Clamd) -> None:
    scanner = clamd.scanner
    assert scanner.scan(io.BytesIO(b"plain evidence text\n"), 1 << 20).verdict is ScanVerdict.CLEAN
    infected = scanner.scan(io.BytesIO(eicar()), 1 << 20)
    assert infected.verdict is ScanVerdict.INFECTED and infected.detail
    nested = zip_of([("inner.zip", zip_of([("readme.txt", eicar())]))])
    assert scanner.scan(io.BytesIO(nested), 1 << 20).verdict is ScanVerdict.INFECTED
    assert scanner.version().startswith("clamav-1.")


def test_size_cap_stops_streaming(clamd: Clamd) -> None:
    with pytest.raises(ScanTooLargeError):
        clamd.scanner.scan(io.BytesIO(b"a" * 200_000), 100_000)


def _fake_server(reply: bytes | None) -> Iterator[int]:
    server = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    server.bind(("127.0.0.1", 0))
    server.listen(4)
    port = int(server.getsockname()[1])

    def serve() -> None:
        while True:
            try:
                conn, _ = server.accept()
            except OSError:
                return
            with conn:
                conn.settimeout(2)
                try:
                    conn.recv(1 << 20)
                except OSError:
                    pass
                if reply is not None:
                    conn.sendall(reply)

    threading.Thread(target=serve, daemon=True).start()
    try:
        yield port
    finally:
        server.close()


@pytest.mark.parametrize(
    ("reply", "verdict"),
    [
        (b"stream: OK\0", ScanVerdict.CLEAN),
        (b"stream: Synthetic.Test FOUND\0", ScanVerdict.INFECTED),
        (b"INSTREAM size limit exceeded. ERROR\0", ScanVerdict.ERROR),
        (b"stream: OK FOUND maybe\0", ScanVerdict.ERROR),
        (b"garbage\0", ScanVerdict.ERROR),
        (b"stream: ok\0", ScanVerdict.ERROR),
    ],
)
def test_replies_fail_closed(reply: bytes, verdict: ScanVerdict) -> None:
    for port in _fake_server(reply):
        result = ClamdScanner("127.0.0.1", port, read_timeout=2).scan(io.BytesIO(b"x"), 100)
        assert result.verdict is verdict


def test_silent_server_is_unavailable() -> None:
    for port in _fake_server(None):
        with pytest.raises(ScannerUnavailableError):
            ClamdScanner("127.0.0.1", port, read_timeout=1).scan(io.BytesIO(b"x"), 100)


def test_refused_connection_is_unavailable() -> None:
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        port = int(s.getsockname()[1])
    with pytest.raises(ScannerUnavailableError):
        ClamdScanner("127.0.0.1", port, connect_timeout=1).version()
