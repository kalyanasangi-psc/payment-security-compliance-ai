"""Our own harmless check of a website: encryption, certificate, security headers and cookies.

It opens connections through the gateway of its job, says hello in several versions of TLS and asks for the
start page once. It tries nothing out and changes nothing. What it could not look at is "not checked",
never "passed".
"""

from __future__ import annotations

import json
import os
import re
import socket
import ssl
import struct
import sys
import time
from collections.abc import Callable
from datetime import UTC, datetime
from typing import Any

VERSION = "psc-web-check-1.1.0"
# Clearly shorter than the time after which the gateway hangs up, so that silence is never read as a refusal.
SECONDS = 5.0
REFUSED_WITHIN = 8.0
MAX_ANSWER = 1024 * 1024
_OLD = {0x0300: "SSL 3.0", 0x0301: "TLS 1.0", 0x0302: "TLS 1.1"}
_CURRENT = {0x0303: "TLS 1.2", 0x0304: "TLS 1.3"}
# Broken, or without forward secrecy: NULL, export, RC4, DES, 3DES, plain RSA key exchange.
_WEAK = [0x0001, 0x0002, 0x0004, 0x0005, 0x0009, 0x000A, 0x0015, 0x0016, 0x002F, 0x0035, 0x003C, 0x003D,
         0xC007, 0xC011, 0xC008, 0xC012]  # fmt: skip
_STRONG = [0xC02B, 0xC02F, 0xC02C, 0xC030, 0xCCA9, 0xCCA8]
_OLDER = [0xC009, 0xC013, 0xC00A, 0xC014, 0x002F, 0x0035]
_TLS13 = [0x1301, 0x1302, 0x1303]
# What a site says when it wants none of what was offered (RFC 8446, section 6): handshake failure, protocol
# version, insufficient security. Older ones close the connection properly instead: close notify.
_REFUSALS = {0, 40, 70, 71}
ONE_YEAR = 31_536_000


class NotCheckedError(Exception):
    pass


class Site:
    def __init__(self, gateway: tuple[str, int], host: str, port: int) -> None:
        self._gateway = gateway
        self.host = host
        self.port = port

    def connect(self) -> socket.socket:
        """Through the gateway, which lets nothing else pass."""
        try:
            out = socket.create_connection(self._gateway, timeout=SECONDS)
            out.sendall(f"CONNECT {self.host}:{self.port} HTTP/1.1\r\n\r\n".encode())
            head = b""
            while not head.endswith(b"\r\n\r\n") and len(head) < 4096:
                part = out.recv(1)
                if not part:
                    break
                head += part
        except OSError:
            raise NotCheckedError from None
        if not head.startswith(b"HTTP/1.1 200 "):
            out.close()
            raise NotCheckedError
        return out

    def answers(self, version: int, ciphers: list[int]) -> bool | None:
        """Whether the site goes on with exactly this version and one of these ciphers. None: it hung up
        without a word, which can be its way to refuse, or a connection that broke."""
        with self.connect() as out:
            began = time.monotonic()
            try:
                out.sendall(hello(self.host, version, ciphers))
                kind, body = _record(out)
            except (ConnectionError, EOFError):
                if time.monotonic() - began > REFUSED_WITHIN:
                    raise NotCheckedError from None
                return None
            except OSError:
                raise NotCheckedError from None
        if kind == 21 and len(body) == 2 and body[1] in _REFUSALS:
            return False  # it says no
        if kind != 22 or len(body) < 40 or body[0] != 2:
            return None
        chosen = _chosen(body)
        return chosen[0] == version and chosen[1] in ciphers

    def offers(self, version: int, ciphers: list[int], works: Callable[[], bool]) -> bool:
        """Like ``answers``, but sure. A site that hangs up has refused only if it does so twice and
        ``works`` right after: a connection that broke says nothing about the site."""
        found = self.answers(version, ciphers)
        if found is None:
            found = self.answers(version, ciphers)
            if found is None and works():
                return False
        if found is None:
            raise NotCheckedError
        return found

    def certificate(self, trusted: str) -> tuple[bytes, str | None]:
        """The certificate, and why it is not trusted for this name (None: it is)."""
        plain = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
        plain.check_hostname = False
        plain.verify_mode = ssl.CERT_NONE
        with self._wrapped(plain) as out:
            found = out.getpeercert(binary_form=True)
        if not found:
            raise NotCheckedError
        strict = ssl.create_default_context(cadata=trusted or None)
        try:
            with strict.wrap_socket(self.connect(), server_hostname=self.host):
                return found, None
        except ssl.SSLCertVerificationError as e:
            return found, e.verify_message
        except OSError:
            raise NotCheckedError from None

    def _wrapped(self, context: ssl.SSLContext) -> ssl.SSLSocket:
        try:
            return context.wrap_socket(self.connect(), server_hostname=self.host)
        except OSError:
            raise NotCheckedError from None

    def start_page(self) -> list[tuple[str, str]]:
        """The headers of the start page, whatever its status."""
        plain = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
        plain.check_hostname = False
        plain.verify_mode = ssl.CERT_NONE
        with self._wrapped(plain) as out:
            try:
                name = f"{self.host}:{self.port}"
                out.sendall(f"GET / HTTP/1.1\r\nHost: {name}\r\nConnection: close\r\n\r\n".encode())
                text = b""
                while b"\r\n\r\n" not in text and len(text) < MAX_ANSWER:
                    part = out.recv(16384)
                    if not part:
                        break
                    text += part
            except OSError:
                raise NotCheckedError from None
        head, end, _ = text.partition(b"\r\n\r\n")
        first, *lines = head.decode("latin-1").split("\r\n")
        if not end or not first.startswith("HTTP/1."):
            raise NotCheckedError
        pairs = (line.partition(":") for line in lines)
        return [(name.strip().lower(), value.strip()) for name, _, value in pairs]


def hello(host: str, version: int, ciphers: list[int]) -> bytes:
    """A ClientHello that offers one version only."""
    name = host.encode("ascii")
    extensions = _extension(0, struct.pack("!HBH", len(name) + 3, 0, len(name)) + name)
    extensions += _extension(10, struct.pack("!HHH", 4, 0x001D, 0x0017))
    extensions += _extension(11, b"\x01\x00")
    if version >= 0x0303:
        schemes = struct.pack("!8H", 0x0403, 0x0804, 0x0401, 0x0503, 0x0805, 0x0501, 0x0806, 0x0601)
        extensions += _extension(13, struct.pack("!H", len(schemes)) + schemes)
    if version == 0x0304:
        extensions += _extension(43, b"\x02\x03\x04")
        # Any 32 bytes are a point of X25519; the handshake is never finished.
        extensions += _extension(51, struct.pack("!HHH", 36, 0x001D, 32) + os.urandom(32))
    legacy = min(version, 0x0303)
    body = struct.pack("!H", legacy) + os.urandom(32) + b"\x00"
    body += struct.pack("!H", 2 * len(ciphers)) + b"".join(struct.pack("!H", c) for c in ciphers)
    body += b"\x01\x00"
    if version > 0x0300:
        body += struct.pack("!H", len(extensions)) + extensions
    message = b"\x01" + len(body).to_bytes(3, "big") + body
    return struct.pack("!BHH", 22, min(legacy, 0x0301), len(message)) + message


def _extension(number: int, content: bytes) -> bytes:
    return struct.pack("!HH", number, len(content)) + content


def _record(source: socket.socket) -> tuple[int, bytes]:
    kind, _, length = struct.unpack("!BHH", _exactly(source, 5))
    return kind, _exactly(source, min(length, 16640))


def _exactly(source: socket.socket, count: int) -> bytes:
    found = b""
    while len(found) < count:
        part = source.recv(count - len(found))
        if not part:
            raise EOFError
        found += part
    return found


def _chosen(body: bytes) -> tuple[int, int]:
    """Version and cipher of a ServerHello."""
    try:
        version = int.from_bytes(body[4:6], "big")
        at = 38 + 1 + body[38]
        cipher = int.from_bytes(body[at : at + 2], "big")
        at += 3
        ends = at + 2 + int.from_bytes(body[at : at + 2], "big")
        at += 2
        while at + 4 <= min(ends, len(body)):
            number, length = struct.unpack("!HH", body[at : at + 4])
            if number == 43 and length == 2:
                version = int.from_bytes(body[at + 4 : at + 6], "big")
            at += 4 + length
    except (IndexError, struct.error):
        return 0, 0
    return version, cipher


def expires(certificate: bytes) -> datetime:
    """The end of a certificate's validity: the second time in its ``Validity``."""
    times = re.findall(rb"\x17\x0d(\d{12})Z|\x18\x0f(\d{14})Z", certificate)
    if len(times) < 2:
        raise NotCheckedError
    short, long = times[1]
    text = long.decode() if long else ("20" if short[:2] < b"50" else "19") + short.decode()
    return datetime.strptime(text, "%Y%m%d%H%M%S").replace(tzinfo=UTC)


class Report:
    def __init__(self) -> None:
        self.passed: list[str] = []
        self.findings: list[dict[str, str]] = []
        self.not_checked: list[str] = []

    def say(self, good: bool, rule: str, severity: str, title: str) -> None:
        if good:
            self.passed.append(rule)
        else:
            self.findings.append({"rule": rule, "severity": severity, "title": title, "place": "/"})


def encryption(site: Site, report: Report) -> None:
    current = {}
    for version, name in _CURRENT.items():
        current[name] = site.answers(version, _TLS13 if version == 0x0304 else _STRONG)
    # Something must work, or a silent end says nothing about what is refused.
    working = next((version for version, name in _CURRENT.items() if current[name]), None)
    if working is None:
        raise NotCheckedError

    def works() -> bool:
        return site.answers(working, _TLS13 if working == 0x0304 else _STRONG) is True

    accepted = {name: site.offers(version, _OLDER + _WEAK, works) for version, name in _OLD.items()}
    weak = site.offers(0x0303, _WEAK, works)
    newest = current["TLS 1.3"]
    if newest is None:
        newest = site.offers(0x0304, _TLS13, works)
    for name, found in accepted.items():
        rule = "psc-tls-old-" + name.lower().replace(" ", "-").replace(".", "")
        report.say(not found, rule, "high", f"The outdated {name} is accepted")
    report.say(not weak, "psc-tls-weak-cipher", "medium", "TLS 1.2 accepts a weak cipher")
    report.say(newest, "psc-tls-13-missing", "low", "TLS 1.3 is not offered")


def certificate(site: Site, report: Report, trusted: str) -> None:
    found, problem = site.certificate(trusted)
    days = (expires(found) - datetime.now(UTC)).days
    report.say(problem is None, "psc-certificate-not-trusted", "high", "The certificate is not trusted")
    report.say(days >= 14, "psc-certificate-expiry", "medium", "The certificate ends within 14 days")


def _items(values: list[str]) -> list[str]:
    """The parts of a header that may be a list or be sent several times, in small letters."""
    return [part.strip().lower() for value in values for part in value.split(",")]


def _policies(values: list[str]) -> list[dict[str, list[str]]]:
    """Every policy with its directives. All of them apply; a directive counts the first time only."""
    policies = []
    for text in _items(values):
        policy: dict[str, list[str]] = {}
        for directive in text.split(";"):
            words = directive.split()
            if words:
                policy.setdefault(words[0], words[1:])
        policies.append(policy)
    return policies


# Sources that let in scripts, or pages with a frame, of nearly everybody.
_ANYBODY = {"*", "http:", "https:", "data:", "blob:", "http://*", "https://*", "*:*"}


def _limits_scripts(policy: dict[str, list[str]]) -> bool:
    sources = policy.get("script-src", policy.get("default-src"))
    if sources is None or "'unsafe-eval'" in sources:
        return False
    # With a nonce or a hash browsers ignore 'unsafe-inline', and with 'strict-dynamic' the addresses as well:
    # both are then there for older browsers.
    named = any(s.startswith(("'nonce-", "'sha256-", "'sha384-", "'sha512-")) for s in sources)
    if _ANYBODY & set(sources) and not (named and "'strict-dynamic'" in sources):
        return False
    return "'unsafe-inline'" not in sources or named


def _limits_frames(policies: list[dict[str, list[str]]], options: list[str]) -> bool:
    ancestors = [p["frame-ancestors"] for p in policies if "frame-ancestors" in p]
    if ancestors:  # browsers then ignore X-Frame-Options
        return any(not _ANYBODY & set(sources) for sources in ancestors)
    found = set(_items(options))
    # Several different values, or one browsers do not know (ALLOWALL, ALLOW-FROM), protect nothing.
    return found in ({"deny"}, {"sameorigin"})


def headers(site: Site, report: Report) -> None:
    found = site.start_page()
    values: dict[str, list[str]] = {}
    for name, value in found:
        if name != "set-cookie":
            values.setdefault(name, []).append(value)
    # Browsers follow the first of several HSTS headers only (RFC 6797, section 8.1).
    lasting = re.search(
        r"(?:^|;)\s*max-age\s*=\s*\"?(\d{1,12})",
        values.get("strict-transport-security", [""])[0],
        re.IGNORECASE,
    )
    policies = _policies(values.get("content-security-policy", []))
    report.say(
        lasting is not None and int(lasting[1]) >= ONE_YEAR // 2,
        "psc-header-hsts",
        "medium",
        "Strict-Transport-Security is missing or lasts less than half a year",
    )
    report.say(
        any(_limits_scripts(policy) for policy in policies),
        "psc-header-csp",
        "medium",
        "Content-Security-Policy is missing or allows inline scripts or scripts from anywhere",
    )
    report.say(
        _items(values.get("x-content-type-options", []))[:1] == ["nosniff"],
        "psc-header-nosniff",
        "low",
        "X-Content-Type-Options is missing",
    )
    report.say(
        _limits_frames(policies, values.get("x-frame-options", [])),
        "psc-header-framing",
        "medium",
        "Other websites may show this one in a frame",
    )
    report.say(
        any(_items(values.get("referrer-policy", []))),
        "psc-header-referrer",
        "low",
        "Referrer-Policy is missing",
    )
    report.say(
        not re.search(r"\d", " ".join(values.get("server", []))),
        "psc-header-version",
        "info",
        "The server tells its version",
    )
    # Never the name or the value of a cookie: either can be a secret.
    flags = [
        {p.strip().partition("=")[0].lower() for p in v.split(";")[1:]} for n, v in found if n == "set-cookie"
    ]
    for flag, severity in (("secure", "medium"), ("httponly", "medium"), ("samesite", "low")):
        good = all(flag in given for given in flags)
        report.say(good, f"psc-cookie-{flag}", severity, f"A cookie is set without the flag {flag}")


def check(settings: dict[str, Any]) -> dict[str, Any]:
    site = Site(tuple(settings["gateway"]), settings["host"], settings["port"])
    report = Report()
    parts: tuple[tuple[str, Callable[[], None]], ...] = (
        ("encryption", lambda: encryption(site, report)),
        ("certificate", lambda: certificate(site, report, settings.get("trusted", ""))),
        ("headers and cookies of the start page", lambda: headers(site, report)),
    )
    for name, part in parts:
        try:
            part()
        except (NotCheckedError, ValueError):
            report.not_checked.append(name)
    return {
        "version": VERSION,
        "passed": report.passed,
        "findings": report.findings,
        "notChecked": report.not_checked,
    }


def main() -> None:
    settings = json.loads(sys.stdin.buffer.readline(65536))
    print(json.dumps(check(settings)), flush=True)


if __name__ == "__main__":
    main()
