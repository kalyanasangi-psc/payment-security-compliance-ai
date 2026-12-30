from __future__ import annotations

import os
import socket
import ssl
import time
from typing import Any

from conftest import HOST, Open, Practice

from psc_testing.inside import gateway as program


def ask(port: int, text: str) -> bytes:
    with socket.create_connection(("127.0.0.1", port), timeout=5) as s:
        s.sendall(text.encode())
        return s.recv(4096)


def inner(port: int, target: int) -> ssl.SSLSocket:
    s = socket.create_connection(("127.0.0.1", port), timeout=5)
    s.sendall(f"CONNECT {HOST}:{target} HTTP/1.1\r\n\r\n".encode())
    assert b" 200 " in s.recv(200)
    tls = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    tls.check_hostname = False
    tls.verify_mode = ssl.CERT_NONE
    return tls.wrap_socket(s, server_hostname=HOST)


def request(port: int, target: int, first: str, *headers: str) -> bytes:
    with inner(port, target) as s:
        s.sendall("\r\n".join([first, *headers, "", ""]).encode())
        found = b""
        while part := s.recv(65536):
            found += part
            if found.endswith(b"</html>") or b"Content-Length: 0" in found:
                break
        return found


def test_only_the_address_of_the_job_is_open(practice: Practice, gateway: Open) -> None:
    one, port = gateway()
    for wanted in (
        f"CONNECT elsewhere.psc.test:{practice.port} HTTP/1.1",
        f"CONNECT 127.0.0.1:{practice.port} HTTP/1.1",
        f"CONNECT {HOST}:22 HTTP/1.1",
        f"CONNECT {HOST}:{practice.port} HTTP/1.0",
        f"GET http://{HOST}/ HTTP/1.1",
        "GET / HTTP/1.1",
    ):
        assert b" 403 " in ask(port, wanted + "\r\n\r\n"), wanted
    assert one.counts.refused == 6
    assert one.counts.requests == 0


def test_requests_pass_one_by_one(practice: Practice, gateway: Open) -> None:
    one, port = gateway("http")
    host = f"Host: {HOST}:{practice.port}"
    found = request(port, practice.port, "GET /products HTTP/1.1", host)
    assert b"HTTP/1.1 200" in found and b"Blue pen" in found
    # A redirect is shown to the tool; the place it leads to is another host and stays closed.
    assert b" 302 " in request(port, practice.port, "GET /away HTTP/1.1", host)
    assert one.counts.requests == 2 and one.counts.refused == 0


def test_nothing_that_changes_something_passes(practice: Practice, gateway: Open) -> None:
    one, port = gateway("http")
    host = f"Host: {HOST}:{practice.port}"
    refused = [
        ("POST / HTTP/1.1", host, "Content-Length: 1"),
        ("PUT / HTTP/1.1", host),
        ("DELETE / HTTP/1.1", host),
        ("GET / HTTP/1.1", host, "Content-Length: 5"),
        ("GET / HTTP/1.1", host, "Transfer-Encoding: chunked"),
        ("GET / HTTP/1.1", "Host: elsewhere.psc.test"),
        ("GET / HTTP/1.1", host, host),
        ("GET https://elsewhere.psc.test/ HTTP/1.1", host),
    ]
    for first, *headers in refused:
        assert b" 403 " in request(port, practice.port, first, *headers), first
    assert one.counts.refused == len(refused) and one.counts.requests == 0


def test_the_number_of_requests_is_limited(practice: Practice, gateway: Open) -> None:
    one, port = gateway("http", max_requests=2)
    host = f"Host: {HOST}:{practice.port}"
    answers = [request(port, practice.port, "GET / HTTP/1.1", host)[:12] for _ in range(4)]
    assert answers == [b"HTTP/1.1 200"] * 2 + [b"HTTP/1.1 403"] * 2
    assert one.counts.requests == 2 and one.counts.limit_reached


def test_the_speed_is_limited(practice: Practice, gateway: Open) -> None:
    _, port = gateway("http", per_second=5)
    host = f"Host: {HOST}:{practice.port}"
    started = time.monotonic()
    for _ in range(5):
        request(port, practice.port, "GET / HTTP/1.1", host)
    assert time.monotonic() - started >= 0.8


def test_the_time_is_limited(practice: Practice, gateway: Open) -> None:
    one, port = gateway("http", max_seconds=1)
    time.sleep(1.1)
    host = f"Host: {HOST}:{practice.port}"
    assert b" 403 " in request(port, practice.port, "GET / HTTP/1.1", host)
    assert one.counts.limit_reached


def test_an_answer_that_did_not_come_whole_is_counted(
    practice: Practice,
    gateway: Open,
    monkeypatch: Any,  # noqa: ANN401
) -> None:
    host = f"Host: {HOST}:{practice.port}"
    one, port = gateway("http")
    monkeypatch.setattr(program, "MAX_ANSWER", 10)
    assert request(port, practice.port, "GET / HTTP/1.1", host) == b""
    assert one.counts.failed == 1
    one.settings.address = "::1"  # nobody is there
    assert request(port, practice.port, "GET / HTTP/1.1", host) == b""
    assert one.counts.failed == 2 and one.counts.refused == 0


def test_silence_ends_the_way_out() -> None:
    read, write = os.pipe()
    ended: list[float] = []
    with os.fdopen(read, "rb") as source, os.fdopen(write, "wb", buffering=0) as service:
        for _ in range(3):
            service.write(b"\n")
        began = time.monotonic()
        program.watch(source, 1.0, lambda: ended.append(time.monotonic()))
    assert 0.9 < ended[0] - began < 3
