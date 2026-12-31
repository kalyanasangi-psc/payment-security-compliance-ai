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
# Broken, without forward secrecy or without proof of who answers: NULL, export, RC4, DES, 3DES, plain RSA and
# static Diffie-Hellman key exchange, anonymous. The registry's numbers of these for TLS 1.2, without PSK,
# KRB5 and national ones.
_WEAK = [
    *range(0x0001, 0x001C),
    *range(0x002F, 0x0032), *range(0x0034, 0x0038), *range(0x003A, 0x0040),
    *range(0x0041, 0x0044), 0x0046, *range(0x0068, 0x006A), 0x006C, 0x006D,
    *range(0x0084, 0x0087), 0x0089, *range(0x0096, 0x0099), 0x009B, 0x009C, 0x009D, 0x00A0, 0x00A1,
    *range(0x00A4, 0x00A8), 0x00BA, 0x00C0,
    *range(0xC001, 0xC009), *range(0xC00B, 0xC013), *range(0xC015, 0xC01A),
    0xC025, 0xC026, 0xC029, 0xC02A, 0xC02D, 0xC02E, 0xC031, 0xC032, 0xC09C, 0xC09D, 0xC0A0, 0xC0A1,
    # Camellia with SHA-256 or GCM
    0x00BB, 0x00BC, 0x00BF, 0x00C1, 0x00C2, 0x00C5, 0xC074, 0xC075, 0xC078, 0xC079, 0xC07A, 0xC07B, 0xC07E,
    0xC07F, *range(0xC082, 0xC086), 0xC088, 0xC089, 0xC08C, 0xC08D,
]  # fmt: skip
_STRONG = [0xC02B, 0xC02F, 0xC02C, 0xC030, 0xCCA9, 0xCCA8]
_OLDER = [0xC009, 0xC013, 0xC00A, 0xC014, 0x0032, 0x0033, 0x0038, 0x0039, 0x0045, 0x0088, 0x009A]
_TLS13 = [0x1301, 0x1302, 0x1303]
# What a site says when it wants none of what was offered (RFC 8446, section 6): handshake failure, protocol
# version, insufficient security. Older ones close the connection properly instead: close notify.
_REFUSALS = {0, 40, 70, 71}
ONE_YEAR = 31_536_000
# The end of the headers of an answer that is not an interim one (1xx).
_FINAL = re.compile(rb"(?:\A|\r\n\r\n)HTTP/1\.\d (?!1).*?\r\n\r\n", re.DOTALL)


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
        without a word, which can be its way to refuse, or a connection that broke. Any other answer, such as
        an internal error, says nothing about the version: not checked."""
        with self.connect() as out:
            try:
                out.sendall(hello(self.host, version, ciphers))
            except OSError:  # it never got the question
                raise NotCheckedError from None
            began = time.monotonic()
            try:
                silent = not out.recv(1, socket.MSG_PEEK)
            except ConnectionError:
                silent = True
            except OSError:
                raise NotCheckedError from None
            if silent:
                if time.monotonic() - began > REFUSED_WITHIN:
                    raise NotCheckedError from None
                return None
            try:
                kind, body = _message(out)
            except (OSError, EOFError):  # broken off in the middle of an answer
                raise NotCheckedError from None
        if kind == 21 and len(body) == 2 and body[1] in _REFUSALS:
            return False  # it says no
        if kind != 22 or body[:1] != b"\x02":
            raise NotCheckedError
        chosen, cipher = _chosen(body)
        if chosen > version or cipher not in ciphers:  # not what was offered
            raise NotCheckedError
        return chosen == version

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
                while not _FINAL.search(text) and len(text) < MAX_ANSWER:
                    part = out.recv(16384)
                    if not part:
                        break
                    text += part
            except OSError:
                raise NotCheckedError from None
        head, end, rest = text.partition(b"\r\n\r\n")
        while re.match(rb"HTTP/1\.1 1\d\d\b", head):  # an interim answer, such as Early Hints
            head, end, rest = rest.partition(b"\r\n\r\n")
        first, *lines = head.decode("latin-1").split("\r\n")
        if not end or not first.startswith("HTTP/1."):
            raise NotCheckedError
        pairs = (line.partition(":") for line in lines)
        return [(name.strip().lower(), value.strip()) for name, _, value in pairs]


def hello(host: str, version: int, ciphers: list[int]) -> bytes:
    """A ClientHello that offers one version only."""
    name = host.encode("ascii")
    extensions = _extension(0, struct.pack("!HBH", len(name) + 3, 0, len(name)) + name)
    extensions += _extension(10, struct.pack("!5H", 8, 0x001D, 0x0017, 0x0018, 0x0019))
    extensions += _extension(11, b"\x01\x00")
    if version >= 0x0303:
        # The last five are old, among them SHA-1 and DSA: a site that knows only those must be found, too.
        good = [0x0403, 0x0804, 0x0401, 0x0503, 0x0805, 0x0501, 0x0806, 0x0601]
        good += [0x0807, 0x0808, 0x0809, 0x080A, 0x080B]  # Ed25519, Ed448, RSA-PSS keys
        schemes = struct.pack("!18H", *good, 0x0603, 0x0201, 0x0203, 0x0202, 0x0402)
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


def _message(source: socket.socket) -> tuple[int, bytes]:
    """A record; of a handshake exactly its first message, which may be spread over several records."""
    kind, body = _record(source)
    for _ in range(64):
        if kind != 22:
            return kind, body
        ends = 4 + int.from_bytes(body[1:4], "big")
        if len(body) >= 4 and len(body) >= ends:
            return kind, body[:ends]
        more, part = _record(source)
        if more != 22:
            break
        body += part
    raise NotCheckedError


def _exactly(source: socket.socket, count: int) -> bytes:
    found = b""
    while len(found) < count:
        part = source.recv(count - len(found))
        if not part:
            raise EOFError
        found += part
    return found


def _chosen(body: bytes) -> tuple[int, int]:
    """Version and cipher of a ServerHello. Every part must fit, or nobody knows what was said."""
    rest = body[4:]

    def take(count: int) -> bytes:
        nonlocal rest
        if len(rest) < count:
            raise NotCheckedError
        part, rest = rest[:count], rest[count:]
        return part

    def number(size: int) -> int:
        return int.from_bytes(take(size), "big")

    version = number(2)
    take(32)
    take(number(1))
    cipher = number(2)
    take(1)
    if rest:  # old versions may have no extensions at all
        if number(2) != len(rest):
            raise NotCheckedError
        while rest:
            kind = number(2)
            value = take(number(2))
            if kind == 43:
                version = int.from_bytes(value, "big")
    if version not in (0x0300, *_OLD, *_CURRENT):
        raise NotCheckedError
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
    def tried(name: str, probe: Callable[[], bool | None]) -> bool | None:
        """What is found counts at once: a later question without an answer takes nothing of it back."""
        try:
            return probe()
        except NotCheckedError:
            missing.append(name)
            return None

    missing: list[str] = []

    current: dict[int, bool | None] = {}
    for version in _CURRENT:
        try:
            current[version] = site.answers(version, _TLS13 if version == 0x0304 else _STRONG)
        except NotCheckedError:
            current[version] = None
    # Something must work, or a silent end says nothing about what is refused.
    working = next((version for version in _CURRENT if current[version]), None)
    if working is None:
        raise NotCheckedError

    def works() -> bool:
        return site.answers(working, _TLS13 if working == 0x0304 else _STRONG) is True

    for version, name in _OLD.items():
        found = tried(name, lambda version=version: site.offers(version, _OLDER + _WEAK, works))  # type: ignore[misc]
        if found is not None:
            rule = "psc-tls-old-" + name.lower().replace(" ", "-").replace(".", "")
            report.say(not found, rule, "high", f"The outdated {name} is accepted")
    weak = tried("weak ciphers", lambda: site.offers(0x0303, _WEAK, works))
    if weak is not None:
        report.say(not weak, "psc-tls-weak-cipher", "medium", "TLS 1.2 accepts a weak cipher")
    newest = current[0x0304]
    if newest is None:
        newest = tried("TLS 1.3", lambda: site.offers(0x0304, _TLS13, works))
    if newest is not None:
        report.say(newest, "psc-tls-13-missing", "low", "TLS 1.3 is not offered")
    if len(missing) == len(_OLD) + 2:
        raise NotCheckedError  # not one answer: the whole point is missing
    report.not_checked += missing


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


# One script by its nonce or its hash. An empty one, left by a template, counts for no browser.
_NAMED = re.compile(r"'(?:nonce|sha256|sha384|sha512)-[a-z0-9+/_-]+={0,2}'")
# A source that names nearly everybody: a scheme alone, or a wildcard for every host (of one ending). Endings
# of two parts, such as *.co.uk, are not known here.
_ANYBODY = re.compile(
    r"[a-z][a-z0-9+.-]*:|(?:[a-z][a-z0-9+.-]*://)?\*(?:\.[a-z0-9-]+)?(?::(?:\*|\d+))?(?:/.*)?"
)


def _anybody(sources: list[str]) -> bool:
    return any(_ANYBODY.fullmatch(source) for source in sources)


def _limits_scripts(policies: list[dict[str, list[str]]]) -> bool:
    """Whether no way for foreign scripts is left. Browsers apply all policies: one that
    closes a way is enough for it."""

    def closed(kind: str, closes: Callable[[list[str]], bool]) -> bool:
        """``kind``: a script element or an attribute such as onclick; each may have a rule of its own."""
        rules = (policy.get(kind, policy.get("script-src", policy.get("default-src"))) for policy in policies)
        return any(sources is not None and closes(sources) for sources in rules)

    def inline(sources: list[str]) -> bool:
        # With a nonce or a hash browsers ignore 'unsafe-inline'; it is then there for older browsers.
        return "'unsafe-inline'" not in sources or _names_scripts(sources)

    def addresses(sources: list[str]) -> bool:
        # The same with 'strict-dynamic' and the addresses.
        return not _anybody(sources) or (_names_scripts(sources) and "'strict-dynamic'" in sources)

    return (
        closed("script-src-elem", inline)
        and closed("script-src-elem", addresses)
        and closed("script-src-attr", inline)
        and closed("script-src", lambda sources: "'unsafe-eval'" not in sources)
    )


def _names_scripts(sources: list[str]) -> bool:
    return any(_NAMED.fullmatch(source) for source in sources)


def _limits_frames(policies: list[dict[str, list[str]]], options: list[str]) -> bool:
    ancestors = [p["frame-ancestors"] for p in policies if "frame-ancestors" in p]
    if ancestors:  # browsers then ignore X-Frame-Options
        return any(not _anybody(sources) for sources in ancestors)
    found = set(_items(options))
    # Several different values, or one browsers do not know (ALLOWALL, ALLOW-FROM), protect nothing.
    return found in ({"deny"}, {"sameorigin"})


_TELLING = ("server", "x-powered-by", "x-aspnet-version", "x-aspnetmvc-version")

# Whether other websites learn no more than the name of this one. Browsers follow the last value they know.
_REFERRER = {
    "no-referrer": True, "same-origin": True, "origin": True, "strict-origin": True,
    "origin-when-cross-origin": True, "strict-origin-when-cross-origin": True,
    "no-referrer-when-downgrade": False, "unsafe-url": False,
}  # fmt: skip


_DIRECTIVE = re.compile(r"""\s*([!#$%&'*+.^_`|~0-9a-z-]+)\s*(?:=\s*([!#$%&'*+.^_`|~0-9a-z-]+|"[^"]*")\s*)?""")


def _lasting(value: str) -> int:
    """The seconds of an HSTS header; 0 if browsers ignore it as not valid (RFC 6797, 6.1)."""
    directives: dict[str, str | None] = {}
    for part in value.lower().split(";"):
        if not part.strip():
            continue
        found = _DIRECTIVE.fullmatch(part)
        if not found or found[1] in directives:
            return 0
        directives[found[1]] = found[2]
    lasting = (directives.get("max-age") or "").strip('"')
    if directives.get("includesubdomains") is not None or not re.fullmatch(r"[0-9]{1,12}", lasting):
        return 0
    return int(lasting)


def headers(site: Site, report: Report) -> None:
    found = site.start_page()
    values: dict[str, list[str]] = {}
    for name, value in found:
        if name != "set-cookie":
            values.setdefault(name, []).append(value)
    # Browsers follow the first of several HSTS headers only (RFC 6797, section 8.1).
    lasting = _lasting(values.get("strict-transport-security", [""])[0])
    policies = _policies(values.get("content-security-policy", []))
    report.say(
        lasting >= ONE_YEAR // 2,
        "psc-header-hsts",
        "medium",
        "Strict-Transport-Security is missing or lasts less than half a year",
    )
    report.say(
        _limits_scripts(policies),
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
        [_REFERRER[v] for v in _items(values.get("referrer-policy", [])) if v in _REFERRER][-1:] == [True],
        "psc-header-referrer",
        "low",
        "Referrer-Policy is missing or passes on whole addresses",
    )
    report.say(
        not re.search(r"\d", " ".join(v for name in _TELLING for v in values.get(name, []))),
        "psc-header-version",
        "info",
        "The server tells its version",
    )
    # Never the name or the value of a cookie: either can be a secret.
    flags = [
        {
            name.strip(): given.strip()
            for name, _, given in (p.partition("=") for p in v.lower().split(";")[1:])
        }
        for n, v in found
        if n == "set-cookie"
    ]
    if not flags:
        return  # no cookie, no statement: not passed, and nothing is missing either
    good = all(given.get("samesite") in ("lax", "strict") for given in flags)
    report.say(good, "psc-cookie-samesite", "low", "A cookie also goes along with calls from other websites")
    for flag, severity in (("secure", "medium"), ("httponly", "medium")):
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
