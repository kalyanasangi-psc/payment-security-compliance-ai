"""Read-only requests to an address somebody else chose, which must not lead anywhere else.

One client per connection, and the only way a collector reaches the network (ADR-0023 amendment 2):

* HTTPS only, and only the host and port of the connection. No redirect is followed and no proxy of the
  environment is used.
* The name is looked up once. If any of its addresses is forbidden, nothing is sent; otherwise that
  address is used for every request, so that a name cannot change where it leads in between.
* ``GET`` only. Number, size and time of all requests of a client are limited.
* A practice server on this machine is the one exception: its exact address is given at the start of the
  program, which :mod:`psc_evidence.collectors.service` allows only for development.
"""

from __future__ import annotations

import contextlib
import http.client
import ipaddress
import json
import re
import socket
import ssl
import threading
import time
from collections.abc import Callable, Mapping
from dataclasses import dataclass, field
from importlib.resources import files
from typing import Any
from urllib.parse import quote, urlencode, urlsplit

MAX_REQUESTS = 200
MAX_ANSWER = 5 * 1024 * 1024
MAX_TOTAL = 20 * 1024 * 1024
CONNECT_SECONDS = 10.0
REQUEST_SECONDS = 30.0
TOTAL_SECONDS = 180.0  # less than a job is held for
USER_AGENT = "psc-collector"
_HOST = re.compile(r"[A-Za-z0-9](?:[A-Za-z0-9.-]{0,251}[A-Za-z0-9])?\.?|\[[0-9A-Fa-f:.]{2,45}\]")

Address = ipaddress.IPv4Address | ipaddress.IPv6Address
Resolver = Callable[[str, int], list[str]]


def _networks() -> tuple[ipaddress.IPv4Network | ipaddress.IPv6Network, ...]:
    text = files("psc_evidence.net").joinpath("forbidden_addresses.json").read_text(encoding="utf-8")
    return tuple(ipaddress.ip_network(n) for n in json.loads(text)["networks"])


FORBIDDEN = _networks()
_GIVEN_OUT = ipaddress.ip_network("2000::/3")  # the only IPv6 addresses in public use


class SourceError(Exception):
    """The job cannot go on. ``reason`` is one that Core knows; it holds nothing the source sent."""

    def __init__(self, reason: str) -> None:
        super().__init__(reason)
        self.reason = reason


@dataclass(frozen=True)
class Answer:
    status: int
    headers: Mapping[str, str]  # lower-case names
    body: bytes = field(repr=False)

    def json(self) -> Any:
        try:
            return json.loads(self.body)
        except (ValueError, RecursionError):
            raise SourceError("unexpected_answer") from None


def forbidden(address: Address) -> bool:
    """On the list, or not a public address at all: a gap in the list must not open anything."""
    if any(address.version == n.version and address in n for n in FORBIDDEN):
        return True
    if address.version == 6 and address not in _GIVEN_OUT:
        return True
    return not address.is_global or address.is_multicast


def look_up(host: str, port: int) -> list[str]:
    found = socket.getaddrinfo(host, port, type=socket.SOCK_STREAM)
    return list(dict.fromkeys(str(entry[4][0]) for entry in found))


class SafeClient:
    """``GET`` requests below one base address, with one credential."""

    def __init__(
        self,
        base_url: str,
        authorization: str,
        *,
        practice: frozenset[str] = frozenset(),
        headers: Mapping[str, str] | None = None,
        resolver: Resolver = look_up,
        tls: ssl.SSLContext | None = None,
        total_seconds: float = TOTAL_SECONDS,
    ) -> None:
        self._practice = base_url in practice
        parts = urlsplit(base_url)
        try:
            port = parts.port
        except ValueError:
            raise SourceError("address_forbidden") from None
        host = parts.hostname or ""
        if not self._practice:
            shown = f"[{host}]" if ":" in host else host
            if (
                parts.scheme != "https"
                or parts.username is not None
                or parts.password is not None
                or parts.query
                or parts.fragment
                or not _HOST.fullmatch(shown)
            ):
                raise SourceError("address_forbidden")
        self._host = host
        self._port = port or 443
        self._path = parts.path.rstrip("/")
        self._headers = {
            "Accept": "application/json",
            "Accept-Encoding": "identity",
            "User-Agent": USER_AGENT,
            **(headers or {}),
            "Host": (f"[{host}]" if ":" in host else host) + (f":{port}" if port else ""),
            "Authorization": authorization,
        }
        self._resolver = resolver
        self._tls = tls or ssl.create_default_context()
        self._address: str | None = None
        self._ends = time.monotonic() + total_seconds
        self._requests = 0
        self._bytes = 0

    def _connect_to(self) -> str:
        if self._address is None:
            if self._practice:
                self._address = self._host
                return self._address
            try:
                found = self._resolver(self._host, self._port)
                addresses = [ipaddress.ip_address(a.partition("%")[0]) for a in found]
            except (OSError, UnicodeError):
                raise SourceError("source_unavailable") from None
            except ValueError:
                raise SourceError("address_forbidden") from None
            if not addresses:
                raise SourceError("source_unavailable")
            if any(forbidden(a) for a in addresses):
                raise SourceError("address_forbidden")
            self._address = str(addresses[0])
        return self._address

    def get(self, segments: list[str], query: Mapping[str, str] | None = None) -> Answer:
        """The answer whatever its status, except for a redirect. Each segment is one part of the path."""
        if any(s in ("", ".", "..") for s in segments):
            raise SourceError("not_found")
        target = self._path + "".join("/" + quote(s, safe="") for s in segments)
        if query:
            target += "?" + urlencode(query)
        seconds = min(REQUEST_SECONDS, self._ends - time.monotonic())
        if self._requests >= MAX_REQUESTS or self._bytes >= MAX_TOTAL:
            raise SourceError("too_large")
        if seconds <= 0:
            raise SourceError("source_unavailable")
        self._requests += 1
        try:
            answer = self._request(self._connect_to(), target, seconds)
        except (OSError, http.client.HTTPException, ValueError):
            raise SourceError("source_unavailable") from None  # the text of these may quote the request
        self._bytes += len(answer.body)
        if 300 <= answer.status < 400:
            raise SourceError("address_forbidden")
        return answer

    def _request(self, address: str, target: str, seconds: float) -> Answer:
        end = time.monotonic() + seconds
        raw = socket.create_connection((address, self._port), timeout=min(CONNECT_SECONDS, seconds))
        connection = http.client.HTTPConnection(self._host, self._port)

        def cut() -> None:
            """However slowly the other side answers, also within the headers."""
            with contextlib.suppress(OSError):
                raw.shutdown(socket.SHUT_RDWR)

        # The plain socket below TLS stays the same one, so cutting it ends both.
        timer = threading.Timer(max(end - time.monotonic(), 0.0), cut)
        timer.daemon = True
        timer.start()
        stream: socket.socket = raw
        try:
            if not self._practice:
                duplicate = raw.dup()
                stream = self._tls.wrap_socket(duplicate, server_hostname=self._host)
            connection.sock = stream
            connection.request("GET", target, headers=self._headers)
            response = connection.getresponse()
            if response.getheader("Content-Encoding", "identity") != "identity":
                raise SourceError("unexpected_answer")
            body = bytearray()
            while part := response.read1(65536):
                body += part
                if len(body) > MAX_ANSWER:
                    raise SourceError("too_large")
            if time.monotonic() >= end:  # cut short; what arrived may look complete
                raise SourceError("source_unavailable")
            if response.length:
                raise SourceError("source_unavailable")
            headers = {name.lower(): value for name, value in response.getheaders()}
            return Answer(response.status, headers, bytes(body))
        finally:
            timer.cancel()
            connection.close()
            stream.close()
            raw.close()
