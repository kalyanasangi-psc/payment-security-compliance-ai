"""Requests to an address somebody else chose: they lead to that address or nowhere."""

from __future__ import annotations

import ipaddress
import socket
import ssl
import subprocess
import threading
import time
from collections.abc import Callable, Iterator
from pathlib import Path

import pytest

from psc_evidence.net import client as net
from psc_evidence.net.client import SafeClient, SourceError, forbidden

PUBLIC = "93.184.215.14"


def refused(base: str, found: list[str] | None = None) -> str:
    def resolver(host: str, port: int) -> list[str]:
        return found if found is not None else net.look_up(host, port)

    with pytest.raises(SourceError) as e:
        SafeClient(base, "Bearer x", resolver=resolver).get(["a"])
    return e.value.reason


@pytest.mark.parametrize("network", [str(n) for n in net.FORBIDDEN])
def test_every_network_of_the_list_is_refused(network: str) -> None:
    n = ipaddress.ip_network(network)
    for address in {n[0], n[-1], n[n.num_addresses // 2]}:
        assert forbidden(address)
        assert refused("https://customer.example", [str(address)]) == "address_forbidden"


@pytest.mark.parametrize(
    "address",
    [
        "169.254.169.254", "169.254.170.2", "::ffff:127.0.0.1", "::ffff:8.8.8.8", "::127.0.0.1",
        "64:ff9b::a9fe:a9fe", "2002:7f00:1::", "2001:0:4136:e378::", "fd00:ec2::254", "fe80::1%lo0",
        "4000::1",
    ],
)  # fmt: skip
def test_known_ways_around_are_refused(address: str) -> None:
    assert refused("https://customer.example", [address]) == "address_forbidden"


@pytest.mark.parametrize("address", [PUBLIC, "8.8.8.8", "2606:2800:21f:cb07:6820:80da:af6b:8b2c"])
def test_public_addresses_are_allowed(address: str) -> None:
    assert not forbidden(ipaddress.ip_address(address))


@pytest.mark.parametrize(
    "host",
    ["127.0.0.1", "2130706433", "0x7f000001", "0177.0.0.1", "127.1", "localhost", "[::1]",
     "[::ffff:127.0.0.1]", "0", "010.0.0.1"],
)  # fmt: skip
def test_every_spelling_of_this_machine_is_refused(host: str) -> None:
    assert refused(f"https://{host}:8443") in ("address_forbidden", "source_unavailable")


@pytest.mark.parametrize("host", ["127.0.0.1", "2130706433", "0x7f000001", "127.1", "localhost"])
def test_the_spellings_do_lead_here(host: str) -> None:
    """So that the test before proves the check, not a name that is unknown."""
    assert any(forbidden(ipaddress.ip_address(a)) for a in net.look_up(host, 443))


@pytest.mark.parametrize(
    "base",
    [
        "http://customer.example", "ftp://customer.example", "https://user:pw@customer.example",
        "https://customer.example?x=1", "https://customer.example#x", "https://", "https://a b",
        "https://customer.example:99999", "http://127.0.0.1:8091", "file:///etc/passwd",
    ],
)  # fmt: skip
def test_other_addresses_are_refused_before_a_look_up(base: str) -> None:
    def never(host: str, port: int) -> list[str]:
        raise AssertionError("looked up")

    with pytest.raises(SourceError) as e:
        SafeClient(base, "Bearer x", resolver=never).get(["a"])
    assert e.value.reason == "address_forbidden"


def test_one_forbidden_address_among_several_refuses_all() -> None:
    assert refused("https://customer.example", [PUBLIC, "10.0.0.1"]) == "address_forbidden"
    assert refused("https://customer.example", []) == "source_unavailable"


# ---------- With a server ----------


class Tls:
    def __init__(self, folder: Path, name: str) -> None:
        key, cert = folder / "key.pem", folder / "cert.pem"
        subprocess.run(  # noqa: S603
            ["openssl", "req", "-x509", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:P-256", "-nodes",  # noqa: S607
             "-keyout", str(key), "-out", str(cert), "-days", "2", "-subj", f"/CN={name}",
             "-addext", f"subjectAltName=DNS:{name}"],
            check=True, capture_output=True,
        )  # fmt: skip
        self.server = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        self.server.load_cert_chain(cert, key)
        self.client = ssl.create_default_context(cafile=str(cert))


Serve = Callable[[Callable[[socket.socket], None]], int]


@pytest.fixture(scope="module")
def tls(tmp_path_factory: pytest.TempPathFactory) -> Tls:
    return Tls(tmp_path_factory.mktemp("tls"), "customer.example")


@pytest.fixture
def serve(tls: Tls) -> Iterator[Serve]:
    listeners: list[socket.socket] = []

    def start(answer: Callable[[socket.socket], None]) -> int:
        listener = socket.create_server(("127.0.0.1", 0))
        listeners.append(listener)

        def loop() -> None:
            while True:
                try:
                    raw, _ = listener.accept()
                except OSError:
                    return
                try:
                    with tls.server.wrap_socket(raw, server_side=True) as peer:
                        peer.recv(65536)
                        answer(peer)
                except OSError:
                    pass

        threading.Thread(target=loop, daemon=True).start()
        return listener.getsockname()[1]

    yield start
    for listener in listeners:
        listener.close()


def reach(
    monkeypatch: pytest.MonkeyPatch, tls: Tls, port: int, host: str = "customer.example", **options: float
) -> tuple[SafeClient, list[str]]:
    """A client whose name leads to the test server, which the list would otherwise forbid."""
    looked_up: list[str] = []

    def resolver(name: str, _: int) -> list[str]:
        looked_up.append(name)
        return ["127.0.0.1"] if len(looked_up) == 1 else ["10.0.0.1"]

    monkeypatch.setattr(net, "forbidden", lambda a: str(a) != "127.0.0.1")
    return (
        SafeClient(f"https://{host}:{port}", "Bearer x", resolver=resolver, tls=tls.client, **options),
        looked_up,
    )


def ok(body: bytes) -> Callable[[socket.socket], None]:
    return lambda s: s.sendall(b"HTTP/1.1 200 OK\r\nContent-Length: %d\r\n\r\n" % len(body) + body)


def test_the_name_is_looked_up_once(monkeypatch: pytest.MonkeyPatch, tls: Tls, serve: Serve) -> None:
    client, looked_up = reach(monkeypatch, tls, serve(ok(b"[1]")))
    assert client.get(["a"]).json() == [1]
    assert client.get(["b"]).json() == [1]  # a second look-up would lead to 10.0.0.1
    assert looked_up == ["customer.example"]


def test_the_certificate_must_be_for_the_name(
    monkeypatch: pytest.MonkeyPatch, tls: Tls, serve: Serve
) -> None:
    client, _ = reach(monkeypatch, tls, serve(ok(b"[]")), host="other.example")
    with pytest.raises(SourceError, match="source_unavailable"):
        client.get(["a"])


@pytest.mark.parametrize("status", [301, 302, 303, 307, 308])
def test_no_redirect_is_followed(
    monkeypatch: pytest.MonkeyPatch, tls: Tls, serve: Serve, status: int
) -> None:
    head = f"HTTP/1.1 {status} X\r\nLocation: http://169.254.169.254/\r\nContent-Length: 0\r\n\r\n"
    client, looked_up = reach(monkeypatch, tls, serve(lambda s: s.sendall(head.encode())))
    with pytest.raises(SourceError, match="address_forbidden"):
        client.get(["a"])
    assert looked_up == ["customer.example"]


def test_an_endless_answer_is_cut(monkeypatch: pytest.MonkeyPatch, tls: Tls, serve: Serve) -> None:
    monkeypatch.setattr(net, "MAX_ANSWER", 100_000)

    def endless(s: socket.socket) -> None:
        s.sendall(b"HTTP/1.1 200 OK\r\n\r\n")
        while True:
            s.sendall(b"x" * 65536)

    client, _ = reach(monkeypatch, tls, serve(endless))
    with pytest.raises(SourceError, match="too_large"):
        client.get(["a"])


@pytest.mark.parametrize("start", [b"HTTP/1.1 200 OK\r\n", b"HTTP/1.1 200 OK\r\n\r\n"])
def test_a_slow_answer_is_cut(monkeypatch: pytest.MonkeyPatch, tls: Tls, serve: Serve, start: bytes) -> None:
    def slow(s: socket.socket) -> None:
        s.sendall(start)
        while True:
            s.sendall(b"a")
            time.sleep(0.05)

    client, _ = reach(monkeypatch, tls, serve(slow), total_seconds=0.6)
    began = time.monotonic()
    with pytest.raises(SourceError, match="source_unavailable"):
        client.get(["a"])
    assert time.monotonic() - began < 3
    with pytest.raises(SourceError, match="source_unavailable"):
        client.get(["a"])  # the time is for all requests together


@pytest.mark.parametrize(
    "answer",
    [
        b"HTTP/1.1 200 OK\r\nContent-Length: 100\r\n\r\n[1]",
        b"HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n3\r\n[1]\r\n",
        b"nonsense",
    ],
)
def test_half_an_answer_is_none(
    monkeypatch: pytest.MonkeyPatch, tls: Tls, serve: Serve, answer: bytes
) -> None:
    client, _ = reach(monkeypatch, tls, serve(lambda s: s.sendall(answer)))
    with pytest.raises(SourceError, match="source_unavailable"):
        client.get(["a"])


def test_deeply_nested_and_packed_answers(monkeypatch: pytest.MonkeyPatch, tls: Tls, serve: Serve) -> None:
    client, _ = reach(monkeypatch, tls, serve(ok(b"[" * 200_000)))
    with pytest.raises(SourceError, match="unexpected_answer"):
        client.get(["a"]).json()
    packed = b"HTTP/1.1 200 OK\r\nContent-Encoding: gzip\r\nContent-Length: 1\r\n\r\nx"
    client, _ = reach(monkeypatch, tls, serve(lambda s: s.sendall(packed)))
    with pytest.raises(SourceError, match="unexpected_answer"):
        client.get(["a"])


def test_the_number_of_requests_is_limited(monkeypatch: pytest.MonkeyPatch, tls: Tls, serve: Serve) -> None:
    monkeypatch.setattr(net, "MAX_REQUESTS", 2)
    client, _ = reach(monkeypatch, tls, serve(ok(b"[]")))
    client.get(["a"])
    client.get(["a"])
    with pytest.raises(SourceError, match="too_large"):
        client.get(["a"])


def test_a_part_of_the_path_stays_one(monkeypatch: pytest.MonkeyPatch, tls: Tls, serve: Serve) -> None:
    client, _ = reach(monkeypatch, tls, serve(ok(b"[]")))
    for bad in ("..", ".", ""):
        with pytest.raises(SourceError, match="not_found"):
            client.get(["repos", bad])
    seen: list[str] = []
    monkeypatch.setattr(
        client, "_request", lambda a, target, s: seen.append(target) or net.Answer(200, {}, b"[]")
    )
    client.get(["a/../b?c#d\r\n"], {"q": "1&x=2"})
    assert seen == ["/a%2F..%2Fb%3Fc%23d%0D%0A?q=1%26x%3D2"]
