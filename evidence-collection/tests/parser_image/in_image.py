"""What only the finished parser image can show. Run by run.py, not by the normal suite."""

from __future__ import annotations

import importlib
import os
import ssl
import subprocess  # noqa: S404 - starts the program itself
import time
from pathlib import Path

import pytest
from malicious_corpus import Item, corpus

from psc_evidence.pipeline import limits as codes
from psc_evidence.pipeline import parser_task
from psc_evidence.pipeline.limits import ParserLimits
from psc_evidence.pipeline.ocr import OcrConfig, Tesseract
from psc_evidence.pipeline.parser import run_sandboxed

ITEMS = [
    i
    for i in corpus()
    if (i.stage == "parse" or i.status == "accepted") and not i.swap_after_scan and not i.sparse_size
]


def _start(**environment: str) -> subprocess.CompletedProcess[str]:
    return subprocess.run(  # noqa: S603 - fixed argv
        ["/usr/bin/python", "-I", "-m", "psc_evidence.pipeline.parser_task"],
        env={"PATH": "/usr/bin", "TMPDIR": "/work"} | environment,
        capture_output=True,
        text=True,
        timeout=60,
        check=False,
    )


@pytest.mark.parametrize("item", ITEMS, ids=lambda i: i.name)
def test_the_malicious_corpus(item: Item) -> None:
    """Gate #28's parser items: the same verdict as outside the image."""
    result = run_sandboxed(
        item.build(),
        item.content_type,
        item.limits or ParserLimits(),
        command=item.parser_command,
        ocr=Tesseract(item.ocr or OcrConfig()),
    )
    assert result.reason == (None if item.status == "accepted" else item.reason)


def test_the_corpus_is_complete() -> None:
    assert len(ITEMS) > 50


def test_the_task_runs_as_the_reviewed_one() -> None:
    assert (os.getuid(), os.getgid(), os.getgroups()) == (10001, 10001, [10001])
    status = dict(line.split(":\t", 1) for line in Path("/proc/self/status").read_text().splitlines())
    assert {status[name] for name in ("CapInh", "CapPrm", "CapEff", "CapBnd", "CapAmb")} == {"0" * 16}
    for folder in ("/", "/usr/bin", "/etc", "/usr/lib/python3.14/site-packages"):
        with pytest.raises(OSError, match="Read-only|Permission"):
            Path(folder, "new").write_text("")


def test_there_is_no_tool_for_an_intruder() -> None:
    assert {p.name for p in Path("/usr/bin").iterdir()} == {"python", "python3", "python3.14", "tesseract"}
    for name in ("sh", "ash", "busybox", "apk", "wget", "curl", "pip"):
        assert not [f for d in ("/bin", "/sbin", "/usr/bin", "/usr/sbin") if (f := Path(d, name)).exists()]
    for module in (
        "pip",
        "ensurepip",
        "botocore",
        "psc_dlp",
        "_interpreters",
        "psc_evidence.pipeline.aws_parser",
    ):
        with pytest.raises(ImportError):
            importlib.import_module(module)


def test_certificates_are_there() -> None:
    """Without them every download would fail; the program would call that the platform's fault."""
    names = str(ssl.create_default_context().get_ca_certs())
    assert "Amazon Root CA 1" in names and "Starfield Services Root Certificate Authority - G2" in names


def test_a_wrong_start_is_the_platforms_fault() -> None:
    done = _start()
    assert (done.returncode, done.stderr) == (
        parser_task.EXIT_BAD_START,
        "parser task: cannot start: PSC_AWS_REGION\n",
    )


@pytest.mark.parametrize("name", [b"x", b"x%d"], ids=["equal", "different"])
def test_attribute_declarations_are_not_read(name: bytes) -> None:
    """CVE-2026-137992 (expat up to 2.11.0, no fix at the time) is about attribute declarations. They need
    a DOCTYPE, and there our parser stops. This is no proof against the weakness itself: the child's
    limits are the second line."""
    declarations = b"".join(
        b"<!ATTLIST a " + (name % n if b"%" in name else name) + b" CDATA #IMPLIED>" for n in range(400_000)
    )
    begun = time.monotonic()
    result = run_sandboxed(b"<!DOCTYPE a [" + declarations + b"]><a/>", "application/xml", ParserLimits())
    assert result.reason == codes.XML_DOCTYPE and time.monotonic() - begun < 10
