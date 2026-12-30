from __future__ import annotations

import socket
import threading
import time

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
