"""The only way out of a test (ADR-0012 amendment 1): a proxy that knows one address.

A test's container is alone in a network with this program. It takes ``CONNECT`` for exactly the host and
port of the signed job, and always connects to the address it was started with: no name is looked up here.
Everything else is refused and counted.

* ``http``: the encryption ends here, so that every request is seen. Only ``GET`` and ``HEAD`` for the host
  pass; that keeps a tool harmless whatever it tries.
* ``tunnel``: for checks of the encryption itself. Every connection counts as a request, small and short.

Speed, number and time of the requests are limited here, not by the tool. What was counted is the last line
this program writes. Requests without a whole answer are counted apart: then the test saw only a part.

It works only as long as the testing service keeps writing to it. If that falls silent, because it was
killed or cannot stop this container, the way out closes by itself.
"""

from __future__ import annotations

import http.client
import json
import os
import signal
import socket
import ssl
import sys
import tempfile
import threading
import time
from collections.abc import Callable
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any, BinaryIO

PORT = 3128
MAX_HEAD = 32 * 1024
MAX_ANSWER = 5 * 1024 * 1024
TUNNEL_UP = 64 * 1024
TUNNEL_DOWN = 1024 * 1024
TUNNEL_SECONDS = 15.0
SECONDS = 20.0
SILENCE = 10.0
METHODS = ("GET", "HEAD")
_HOP = {"connection", "keep-alive", "proxy-authenticate", "proxy-authorization", "proxy-connection", "te",
        "trailer", "transfer-encoding", "upgrade", "content-length"}  # fmt: skip


@dataclass
class Settings:
    mode: str
    host: str
    port: int
    address: str
    per_second: int
    concurrent: int
    max_requests: int
    max_seconds: int
    certificate: str = ""  # certificate and key of this one job, for ``http``


@dataclass
class Counts:
    requests: int = 0
    refused: int = 0
    failed: int = 0
    limit_reached: bool = False
    lock: threading.Lock = field(default_factory=threading.Lock)


class RefusedError(Exception):
    pass


class Gateway:
    def __init__(self, settings: Settings) -> None:
        self.settings = settings
        self.counts = Counts()
        self._ends = time.monotonic() + settings.max_seconds
        self._next = 0.0
        self._slots = threading.BoundedSemaphore(settings.concurrent)
        self._connections = threading.BoundedSemaphore(64)
        self._tls: ssl.SSLContext | None = None
        if settings.mode == "http":
            self._tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
            with tempfile.NamedTemporaryFile("w", suffix=".pem", dir="/tmp") as file:  # noqa: S108
                file.write(settings.certificate)
                file.flush()
                self._tls.load_cert_chain(file.name)

    def refuse(self) -> None:
        with self.counts.lock:
            self.counts.refused += 1

    def fail(self) -> None:
        with self.counts.lock:
            self.counts.failed += 1

    def _admit(self) -> None:
        """Waits for this request's turn, or refuses it when the job's limit is reached."""
        with self.counts.lock:
            now = time.monotonic()
            if self.counts.requests >= self.settings.max_requests or now >= self._ends:
                self.counts.limit_reached = True
                raise RefusedError
            self.counts.requests += 1
            turn = max(now, self._next)
            self._next = turn + 1.0 / self.settings.per_second
        time.sleep(max(0.0, turn - now))

    def _out(self) -> socket.socket:
        try:
            return socket.create_connection((self.settings.address, self.settings.port), timeout=SECONDS)
        except OSError:
            self.fail()
            raise

    def serve(self, client: socket.socket) -> None:
        with client:
            client.settimeout(SECONDS)
            try:
                first, _ = _head(client)
                method, _, rest = first.partition(" ")
                wanted = f"{self.settings.host}:{self.settings.port}"
                if method != "CONNECT" or rest != f"{wanted} HTTP/1.1":
                    raise RefusedError
                if self._tls is None:
                    self._tunnel(client)
                else:
                    client.sendall(b"HTTP/1.1 200 Connection established\r\n\r\n")
                    with self._tls.wrap_socket(client, server_side=True) as inner:
                        while self._pass_on(inner):
                            pass
            except RefusedError:
                self.refuse()
                _quietly(client, b"HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
            except (OSError, ValueError, http.client.HTTPException):
                return

    def _tunnel(self, client: socket.socket) -> None:
        self._admit()
        with self._slots, self._out() as target:
            client.sendall(b"HTTP/1.1 200 Connection established\r\n\r\n")
            ends = time.monotonic() + TUNNEL_SECONDS

            def upwards() -> None:
                _copy(client, target, TUNNEL_UP, ends)
                _close(target)  # the tool hung up: nobody waits for an answer any more

            up = threading.Thread(target=upwards, daemon=True)
            up.start()
            _copy(target, client, TUNNEL_DOWN, ends)
            for side in (client, target):
                _close(side)
            up.join()

    def _pass_on(self, client: ssl.SSLSocket) -> bool:
        """One request and its answer; False when the connection is over."""
        try:
            first, headers = _head(client)
        except RefusedError:
            return False  # the other side closed it
        method, _, rest = first.partition(" ")
        path, _, version = rest.rpartition(" ")
        hosts = [v for n, v in headers if n.lower() == "host"]
        wanted = f"{self.settings.host}:{self.settings.port}"
        body = any(n.lower() in ("content-length", "transfer-encoding") and v != "0" for n, v in headers)
        allowed = (
            method in METHODS
            and path.startswith("/")
            and version == "HTTP/1.1"
            and hosts == [wanted]
            and not body
        )
        try:
            if not allowed:
                raise RefusedError
            self._admit()
        except RefusedError:
            self.refuse()
            _quietly(client, b"HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
            return False
        with self._slots:
            out = self._out()
            try:
                status, reason, answer_headers, content = self._ask(out, method, path, headers)
            except (OSError, ValueError, http.client.HTTPException):
                self.fail()
                raise
        head = f"HTTP/1.1 {status} {reason}\r\n"
        head += "".join(f"{n}: {v}\r\n" for n, v in answer_headers if n.lower() not in _HOP)
        client.sendall(head.encode("latin-1", "replace") + f"Content-Length: {len(content)}\r\n\r\n".encode())
        if method != "HEAD":
            client.sendall(content)
        return True

    def _ask(
        self, plain: socket.socket, method: str, path: str, headers: list[tuple[str, str]]
    ) -> tuple[int, str, list[tuple[str, str]], bytes]:
        # What the target's certificate is worth is a question of the other check, not of this way out.
        tls = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
        tls.check_hostname = False
        tls.verify_mode = ssl.CERT_NONE
        with plain, tls.wrap_socket(plain, server_hostname=self.settings.host) as out:
            connection = http.client.HTTPConnection(self.settings.host, self.settings.port)
            connection.sock = out
            connection.putrequest(method, path, skip_host=True, skip_accept_encoding=True)
            for name, value in headers:
                if name.lower() not in _HOP and name.lower() != "accept-encoding":
                    connection.putheader(name, value)
            connection.putheader("Connection", "close")
            connection.endheaders()
            answer = connection.getresponse()
            content = answer.read(MAX_ANSWER + 1)
            if len(content) > MAX_ANSWER:
                raise ValueError("too large")
            return answer.status, answer.reason, answer.getheaders(), content

    def accept(self, listener: socket.socket) -> None:
        while True:
            client, _ = listener.accept()
            if not self._connections.acquire(blocking=False):
                self.refuse()
                client.close()
                continue
            threading.Thread(target=self._one, args=(client,), daemon=True).start()

    def _one(self, client: socket.socket) -> None:
        try:
            self.serve(client)
        finally:
            self._connections.release()


def _head(source: socket.socket) -> tuple[str, list[tuple[str, str]]]:
    """The first line and the headers, read byte by byte so that nothing that follows is lost."""
    text = bytearray()
    while not text.endswith(b"\r\n\r\n"):
        part = source.recv(1)
        if not part or len(text) >= MAX_HEAD:
            raise RefusedError
        text += part
    first, *lines = text[:-4].decode("latin-1").split("\r\n")
    headers = []
    for line in lines:
        name, colon, value = line.partition(":")
        if not colon or not name or name != name.strip() or any(ord(c) < 32 for c in value.strip()):
            raise RefusedError
        headers.append((name, value.strip()))
    if any(ord(c) < 32 for c in first):
        raise RefusedError
    return first, headers


def _copy(source: socket.socket, sink: socket.socket, limit: int, ends: float) -> None:
    try:
        while limit > 0 and (left := ends - time.monotonic()) > 0:
            source.settimeout(left)
            part = source.recv(min(16384, limit))
            if not part:
                return
            limit -= len(part)
            sink.sendall(part)
    except OSError:
        return


def _close(side: socket.socket) -> None:
    try:
        side.shutdown(socket.SHUT_RDWR)
    except OSError:
        return


def _quietly(client: socket.socket, answer: bytes) -> None:
    try:
        client.sendall(answer)
    except OSError:
        return


def read_settings(source: BinaryIO) -> Settings:
    raw: dict[str, Any] = json.loads(source.readline(65536))
    settings = Settings(**raw)
    numbers = (
        settings.port,
        settings.per_second,
        settings.concurrent,
        settings.max_requests,
        settings.max_seconds,
    )
    if settings.mode not in ("http", "tunnel") or not all(isinstance(n, int) and n > 0 for n in numbers):
        raise ValueError("settings")
    return settings


def watch(source: BinaryIO, silence: float, end: Callable[[], object]) -> None:
    """Calls ``end`` when nothing was written for so long. The end of the input is silence too."""
    heard = [time.monotonic()]

    def listen() -> None:
        while source.readline(1024):
            heard[0] = time.monotonic()

    threading.Thread(target=listen, daemon=True).start()
    while time.monotonic() - heard[0] < silence:
        time.sleep(0.5)
    end()


def main() -> None:
    gateway = Gateway(read_settings(sys.stdin.buffer))

    def end(*_: object) -> None:
        # Not through the lock: the signal may have interrupted its holder.
        c = gateway.counts
        counted = {"requests": c.requests, "refused": c.refused, "failed": c.failed}
        line = json.dumps({**counted, "limitReached": c.limit_reached})
        Path("/dev/stdout").write_text(line + "\n", encoding="ascii")
        raise SystemExit(0)

    signal.signal(signal.SIGTERM, end)
    with socket.create_server(("0.0.0.0", PORT), backlog=64) as listener:  # noqa: S104 - its own network only
        # Ends the whole program, whatever its threads are doing.
        alone = threading.Thread(target=watch, args=(sys.stdin.buffer, SILENCE, lambda: os._exit(3)))
        alone.daemon = True
        alone.start()
        print("ready", flush=True)
        gateway.accept(listener)


if __name__ == "__main__":
    main()
