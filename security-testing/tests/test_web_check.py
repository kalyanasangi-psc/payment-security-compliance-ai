from __future__ import annotations

import socket
import struct
import threading
import time
from collections.abc import Callable

import pytest
from conftest import HOST, Open, Practice

from psc_testing.inside import web_check


def run(practice: Practice, port: int, trusted: str | None = None) -> dict[str, object]:
    settings = {"gateway": ["127.0.0.1", port], "host": HOST, "port": practice.port}
    settings["trusted"] = practice.certificate if trusted is None else trusted
    return web_check.check(settings)


def rules(found: dict[str, object]) -> set[str]:
    findings = found["findings"]
    assert isinstance(findings, list)
    return {f["rule"] for f in findings}


def test_the_weak_website_has_its_weaknesses(practice: Practice, gateway: Open) -> None:
    started = time.monotonic()
    found = run(practice, gateway()[1])
    assert {
        "psc-tls-old-tls-10", "psc-tls-old-tls-11", "psc-header-hsts", "psc-header-csp", "psc-header-nosniff",
        "psc-header-framing", "psc-cookie-secure", "psc-cookie-httponly", "psc-cookie-samesite",
    } <= rules(found)  # fmt: skip
    assert "psc-certificate-not-trusted" in found["passed"]  # type: ignore[operator]
    assert found["notChecked"] == []
    assert "visit" not in str(found)  # no name and no value of a cookie
    assert time.monotonic() - started < 5


def test_the_repaired_website_has_none(practice: Practice, gateway: Open) -> None:
    practice.repair()
    found = run(practice, gateway()[1])
    assert found["findings"] == []
    assert len(found["passed"]) == 16  # type: ignore[arg-type]


def test_an_unknown_authority_is_a_finding(practice: Practice, gateway: Open) -> None:
    practice.repair()
    assert rules(run(practice, gateway()[1], trusted="")) == {"psc-certificate-not-trusted"}


def test_what_cannot_be_reached_is_never_passed(practice: Practice, gateway: Open) -> None:
    port = gateway(max_requests=1)[1]
    found = run(practice, port)
    assert found["passed"] == [] and found["findings"] == []
    assert len(found["notChecked"]) == 3  # type: ignore[arg-type]


def test_a_website_that_says_nothing_is_not_checked(gateway: Open, practice: Practice) -> None:
    silent = socket.create_server(("127.0.0.1", 0))
    threading.Thread(target=lambda: [silent.accept() for _ in range(9)], daemon=True).start()
    one, port = gateway()
    one.settings.address, one.settings.port = "127.0.0.1", silent.getsockname()[1]
    practice.port = silent.getsockname()[1]
    web_check.SECONDS, before = 0.3, web_check.SECONDS
    try:
        found = run(practice, port)
    finally:
        web_check.SECONDS = before
    assert found["passed"] == [] and found["findings"] == []


class Page(web_check.Site):
    """A site of which only the headers of the start page matter."""

    def __init__(self, *found: tuple[str, str]) -> None:
        super().__init__(("127.0.0.1", 1), HOST, 443)
        self.found = [(name.lower(), value) for name, value in found]

    def start_page(self) -> list[tuple[str, str]]:
        return self.found


def header_findings(*found: tuple[str, str]) -> set[str]:
    report = web_check.Report()
    web_check.headers(Page(*found), report)
    return {f["rule"] for f in report.findings}


CSP, XFO = "Content-Security-Policy", "X-Frame-Options"


@pytest.mark.parametrize(
    ("found", "limited"),
    [
        ([(XFO, "DENY")], True),
        ([(XFO, "sameorigin")], True),
        ([(XFO, "SAMEORIGIN"), (XFO, "SAMEORIGIN")], True),
        ([(XFO, "SAMEORIGIN, SAMEORIGIN")], True),
        ([(XFO, "DENY"), (XFO, "SAMEORIGIN")], False),
        ([(XFO, "ALLOWALL")], False),
        ([(XFO, "ALLOW-FROM https://a.example.test")], False),
        ([(XFO, "")], False),
        ([], False),
        ([(CSP, "frame-ancestors 'none'")], True),
        ([(CSP, "frame-ancestors 'self' https://a.example.test")], True),
        ([(CSP, "frame-ancestors *")], False),
        ([(CSP, "frame-ancestors https:")], False),
        ([(CSP, "frame-ancestors https://*:*")], False),
        ([(CSP, "frame-ancestors *:443")], False),
        ([(CSP, "frame-ancestors *.example.test")], True),
        ([(CSP, "frame-ancestors *"), (XFO, "DENY")], False),  # browsers ignore the older header then
        ([(CSP, "frame-ancestors 'none'"), (CSP, "default-src 'self'")], True),
        ([(CSP, "default-src 'self'"), (CSP, "frame-ancestors 'none'")], True),
        ([(CSP, "default-src 'self'; report-uri /frame-ancestors")], False),
        ([(CSP, "frame-ancestors *; frame-ancestors 'none'")], False),  # the first one counts
    ],
)
def test_only_a_value_that_protects_counts_for_frames(found: list[tuple[str, str]], limited: bool) -> None:
    assert ("psc-header-framing" not in header_findings(*found)) == limited


@pytest.mark.parametrize(
    ("found", "limited"),
    [
        (["default-src 'self'"], True),
        (["script-src 'self' https://a.example.test"], True),
        (["default-src *; script-src 'self'"], True),
        (["script-src 'nonce-abc' 'unsafe-inline'"], True),
        (["script-src 'nonce-abc' 'strict-dynamic' https: 'unsafe-inline'"], True),
        (["script-src 'none'", "script-src *"], True),  # all policies apply
        (["script-src *", "script-src 'none'"], True),
        (["script-src *, default-src 'self'"], True),
        (["script-src *"], False),
        (["script-src 'self' https:"], False),
        (["script-src 'self' data:"], False),
        (["script-src http://*:*"], False),
        (["script-src 'self' 'unsafe-eval'", "script-src *"], True),
        (["script-src 'self' 'unsafe-inline'", "script-src * 'unsafe-inline'"], False),
        (["script-src 'self' 'nonce-' 'unsafe-inline'"], False),
        (["script-src 'self' 'sha256-' 'unsafe-inline'"], False),
        (["default-src 'self'; script-src-elem * 'unsafe-inline'"], False),
        (["default-src 'self'; script-src-attr 'unsafe-inline'"], False),
        (["script-src 'self'; script-src-elem 'nonce-abc'; script-src-attr 'none'"], True),
        (["default-src 'self' 'unsafe-inline'"], False),
        (["script-src 'self' 'unsafe-eval'"], False),
        (["img-src 'self'"], False),  # says nothing about scripts
        (["frame-ancestors 'none'"], False),
        ([""], False),
        ([], False),
    ],
)
def test_only_rules_that_limit_scripts_count(found: list[str], limited: bool) -> None:
    assert ("psc-header-csp" not in header_findings(*[(CSP, value) for value in found])) == limited


def test_browsers_follow_the_first_of_several_hsts_headers() -> None:
    long, short = (
        ("Strict-Transport-Security", "max-age=31536000"),
        ("Strict-Transport-Security", "max-age=0"),
    )
    assert "psc-header-hsts" not in header_findings(long, short)
    assert "psc-header-hsts" in header_findings(short, long)
    for broken in (
        "x-max-age=31536000",
        "max-age=31536000abc",
        "max-age=31536000; max-age=0",
        "max-age=31536000; includeSubDomains=false",
        "max-age=31536000; a b",
        'max-age="31536000',
    ):
        assert "psc-header-hsts" in header_findings(("Strict-Transport-Security", broken))
    assert "psc-header-hsts" not in header_findings(
        ("Strict-Transport-Security", 'max-age="31536000"; preload')
    )


@pytest.mark.parametrize(
    ("value", "good"),
    [
        ("no-referrer", True),
        ("unsafe-url", False),
        ("nonsense", False),
        ("no-referrer, strict-origin-when-cross-origin", True),
        ("no-referrer, unsafe-url", False),
        ("strict-origin, unknown-new-value", True),
    ],
)
def test_only_a_referrer_rule_that_protects_counts(value: str, good: bool) -> None:
    assert ("psc-header-referrer" not in header_findings(("Referrer-Policy", value))) == good


@pytest.mark.parametrize(
    ("end", "good"),
    [("SameSite=Lax", True), ("samesite=strict", True), ("SameSite=None", False), ("SameSite=x", False)],
)
def test_same_site_needs_a_value_that_protects(end: str, good: bool) -> None:
    found = header_findings(("Set-Cookie", f"a=b; Secure; HttpOnly; {end}"))
    assert ("psc-cookie-samesite" not in found) == good


def test_a_later_question_without_an_answer_takes_no_finding_back() -> None:
    class Partly:
        def answers(self, version: int, ciphers: list[int]) -> bool:
            return True

        def offers(self, version: int, ciphers: list[int], works: Callable[[], bool]) -> bool:
            if version == 0x0301:
                return True
            raise web_check.NotCheckedError

    report = web_check.Report()
    web_check.encryption(Partly(), report)  # type: ignore[arg-type]
    assert [f["rule"] for f in report.findings] == ["psc-tls-old-tls-10"]
    assert report.passed == ["psc-tls-13-missing"]
    assert report.not_checked == [*(n for n in web_check._OLD.values() if n != "TLS 1.0"), "weak ciphers"]


def server_hello(version: int, cipher: int, size: int = 65535) -> bytes:
    """As a site sends it, in records of this size."""
    body = version.to_bytes(2, "big") + bytes(32) + b"\x20" + bytes(32) + cipher.to_bytes(2, "big") + b"\x00"
    message = b"\x02" + len(body).to_bytes(3, "big") + body
    parts = [message[i : i + size] for i in range(0, len(message), size)]
    return b"".join(b"\x16\x03\x01" + len(p).to_bytes(2, "big") + p for p in parts)


@pytest.mark.parametrize("size", [65535, 64, 3])
def test_an_answer_in_pieces_is_read_as_a_whole(gateway: Open, practice: Practice, size: int) -> None:
    assert answer_to(gateway, server_hello(0x0301, 0xC013, size)) is True
    assert answer_to(gateway, server_hello(0x0300, 0xC013, size)) is False


def test_a_question_that_was_not_delivered_is_no_refusal(monkeypatch: pytest.MonkeyPatch) -> None:
    ours, theirs = socket.socketpair()
    ours.shutdown(socket.SHUT_WR)
    monkeypatch.setattr(web_check.Site, "connect", lambda _: ours)
    with theirs, pytest.raises(web_check.NotCheckedError):
        web_check.Site(("127.0.0.1", 1), HOST, 443).answers(0x0301, web_check._OLDER)


def test_an_answer_cut_off_by_a_reset_is_no_refusal(gateway: Open, practice: Practice) -> None:
    with pytest.raises(web_check.NotCheckedError):
        answer_to(gateway, server_hello(0x0301, 0xC013)[:20], reset=True)


def test_an_answer_nobody_can_read_is_no_refusal(gateway: Open, practice: Practice) -> None:
    whole = server_hello(0x0301, 0xC013)
    unfinished = server_hello(0x0301, 0xC013, 64)[:69]
    # Too short by its own words, although the next message follows; and extensions longer than the rest.
    borrowed = whole[:8] + b"\x24" + whole[9:]
    size = len(whole) - 9 + 2
    beyond = b"\x16\x03\x01" + (size + 4).to_bytes(2, "big") + b"\x02" + size.to_bytes(3, "big")
    beyond += whole[9:] + b"\x00\x09"
    for sent in (
        server_hello(0x0301, 0x1301),
        server_hello(0x9999, 0xC013),
        server_hello(0x0300, 0x1301),
        server_hello(0x0303, 0xC013),  # newer than what was offered
        unfinished,
        borrowed,
        beyond,
    ):
        with pytest.raises(web_check.NotCheckedError):
            answer_to(gateway, sent)


def test_without_a_cookie_nothing_is_said_about_cookies() -> None:
    report = web_check.Report()
    web_check.headers(Page(("X-Powered-By", "Shop/2.1")), report)
    assert not [p for p in report.passed if "cookie" in p]
    assert report.not_checked == []  # it would block the result of every site without cookies
    assert "psc-header-version" in {f["rule"] for f in report.findings}


def test_the_answer_after_an_interim_one_counts() -> None:
    interim = b"HTTP/1.1 103 Early Hints\r\nLink: </a>\r\n\r\n"
    assert not web_check._FINAL.search(interim)
    assert not web_check._FINAL.search(interim + b"HTTP/1.1 200 OK\r\nA: b\r\n")
    assert web_check._FINAL.search(interim + b"HTTP/1.1 200 OK\r\nA: b\r\n\r\n")
    assert web_check._FINAL.search(b"HTTP/1.0 404 Not Found\r\nA: b\r\n\r\n")


def test_the_weak_ciphers_are_all_weak() -> None:
    assert {0x00BF, 0xC07A, 0x009C, 0x009D, 0x0035, 0x0041, 0x0018} <= set(web_check._WEAK)
    assert not set(web_check._WEAK) & {*web_check._STRONG, *web_check._OLDER, *web_check._TLS13}
    assert not set(web_check._WEAK) & {0x009E, 0x009F, 0x0067, 0x006B, 0x0033, 0x0039}


class Answers(web_check.Site):
    """A site that answers each hello from a list, then always with the last entry of the list."""

    def __init__(self, answer: Callable[[int, list[int], int], bool | None]) -> None:
        super().__init__(("127.0.0.1", 1), HOST, 443)
        self.answer, self.asked = answer, dict[tuple[int, int], int]()

    def answers(self, version: int, ciphers: list[int]) -> bool | None:
        key = (version, ciphers[0])
        self.asked[key] = self.asked.get(key, 0) + 1
        return self.answer(version, ciphers, self.asked[key])


def test_a_connection_that_breaks_once_is_asked_again() -> None:
    # TLS 1.0 is accepted, but the first connection breaks: it must not count as refused.
    report = web_check.Report()
    site = Answers(lambda version, _, time: None if version == 0x0301 and time == 1 else True)
    web_check.encryption(site, report)
    assert "psc-tls-old-tls-10" in {f["rule"] for f in report.findings}


def test_a_site_that_hangs_up_on_old_versions_only_has_refused_them() -> None:
    report = web_check.Report()
    site = Answers(lambda version, ciphers, _: version >= 0x0303 and ciphers != web_check._WEAK or None)
    web_check.encryption(site, report)
    assert report.findings == [] and len(report.passed) == 5


def test_a_connection_that_stays_broken_says_nothing() -> None:
    # The first two questions are answered; then the line is dead.
    asked = 0

    def answer(version: int, ciphers: list[int], time: int) -> bool | None:
        nonlocal asked
        asked += 1
        return True if asked <= 2 else None

    report = web_check.Report()
    web_check.encryption(Answers(answer), report)
    # Only what was answered while it lived: TLS 1.3 works. Nothing counts as refused.
    assert report.passed == ["psc-tls-13-missing"] and report.findings == []
    assert report.not_checked == [*web_check._OLD.values(), "weak ciphers"]


@pytest.mark.parametrize(
    ("sent", "expected"),
    [
        (b"\x15\x03\x01\x00\x02\x02\x46", False),  # protocol version: a clear no
        (b"", None),
    ],
)
def test_what_a_site_sends_back(
    gateway: Open, practice: Practice, sent: bytes, expected: bool | None
) -> None:
    assert answer_to(gateway, sent) is expected


@pytest.mark.parametrize(
    "sent",
    [
        b"\x15\x03\x01\x00\x02\x02\x50",
        b"HTTP/1.1 400 Bad Request\r\n\r\n",
        b"\x16\x03\x01",
        b"\x16\x03\x01\x00\x01\x0e",
    ],
)
def test_an_error_of_the_site_is_no_refusal(gateway: Open, practice: Practice, sent: bytes) -> None:
    with pytest.raises(web_check.NotCheckedError):
        answer_to(gateway, sent)


def answer_to(gateway: Open, sent: bytes, reset: bool = False) -> bool | None:
    server = socket.create_server(("127.0.0.1", 0))

    def once() -> None:
        with server.accept()[0] as peer:
            peer.recv(4096)
            peer.sendall(sent)
            if reset:
                time.sleep(0.2)
                peer.setsockopt(socket.SOL_SOCKET, socket.SO_LINGER, struct.pack("ii", 1, 0))

    threading.Thread(target=once, daemon=True).start()
    one, port = gateway()
    one.settings.address, one.settings.port = "127.0.0.1", server.getsockname()[1]
    site = web_check.Site(("127.0.0.1", port), HOST, server.getsockname()[1])
    with server:
        return site.answers(0x0301, web_check._OLDER)
