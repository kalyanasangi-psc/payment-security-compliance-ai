"""The launcher with the finished parser image: a container for every file, against the S3 emulator.

Runs in the CI job ``parser-image`` only, which sets ``PSC_PARSER_IMAGE``. It needs Linux, where a
container can use the network of the machine."""

from __future__ import annotations

import ast
import os
import sys
from collections.abc import Iterator
from pathlib import Path

import pytest
from aws_emulator import Aws
from parser_tasks import Ecs
from synthetic_docs import pan_png, text_pdf
from test_aws_parser import CSV, Setup, make_ecs

from psc_evidence.pipeline import limits as codes

IMAGE = os.environ.get("PSC_PARSER_IMAGE")
SERVICE = Path(__file__).resolve().parents[2]
needs_image = pytest.mark.skipif(
    not IMAGE or sys.platform != "linux", reason="needs the parser image, on Linux"
)


@pytest.fixture
def setup(aws: Aws, tmp_path: Path) -> Iterator[Setup]:
    ecs, tasks = make_ecs(aws, tmp_path / "work")
    ecs.image = IMAGE
    yield Setup(ecs, tasks)
    ecs.end()


def _said(ecs: Ecs) -> str:
    return ecs.output()


@needs_image
@pytest.mark.parametrize(
    ("data", "content_type", "found"),
    [
        (CSV, "text/csv", b'"csv"'),
        (text_pdf(), "application/pdf", b'"units"'),
        (pan_png(), "image/png", b'"tesseract"'),
    ],
    ids=["csv", "pdf", "ocr"],
)
def test_a_file_through_the_image(setup: Setup, data: bytes, content_type: str, found: bytes) -> None:
    parsed = setup.parse(setup.job(data, content_type))
    assert parsed.reason is None and parsed.key is not None, _said(setup.ecs)
    assert found in setup.ecs.aws.store("intermediate").get(parsed.key, 100_000)
    assert _said(setup.ecs) == ""


@needs_image
def test_a_refused_file_through_the_image(setup: Setup) -> None:
    parsed = setup.parse(setup.job(b'{"a": ', "application/json"))
    assert parsed.reason == codes.MALFORMED_JSON, _said(setup.ecs)


def test_the_image_gets_exactly_the_modules_that_the_program_imports() -> None:
    """parser-image/modules.txt, computed from the imports, also those inside functions."""
    source = SERVICE / "src/psc_evidence"
    found, waiting = {"__init__.py", "pipeline/__init__.py"}, ["pipeline/parser_task.py"]
    while waiting:
        name = waiting.pop()
        if name in found:
            continue
        found.add(name)
        for node in ast.walk(ast.parse((source / name).read_text())):
            modules: list[str] = []
            if isinstance(node, ast.ImportFrom) and node.module:
                assert node.level == 0, name
                modules = [node.module, *(f"{node.module}.{alias.name}" for alias in node.names)]
            elif isinstance(node, ast.Import):
                modules = [alias.name for alias in node.names]
            for module in modules:
                file = module.removeprefix("psc_evidence.").replace(".", "/") + ".py"
                if module.startswith("psc_evidence.") and (source / file).is_file():
                    waiting.append(file)
    assert (SERVICE / "parser-image/modules.txt").read_text().split() == sorted(found)
