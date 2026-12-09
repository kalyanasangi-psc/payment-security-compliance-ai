"""Demo options (1.5c): sample listing and the real-Core mode's argument checks (no Docker)."""

from __future__ import annotations

import json
from pathlib import Path

import pytest

from psc_evidence.pipeline import demo


def test_samples_lists_names_types_and_sizes(capsys: pytest.CaptureFixture[str]) -> None:
    assert demo.main(["--samples"]) == 0
    listed = json.loads(capsys.readouterr().out)
    assert [s["sample"] for s in listed] == ["clean_csv", "pan_csv", "track_data", "eicar"]
    expected = {name: (len(data), content_type) for name, data, content_type in demo._samples()}
    for sample in listed:
        assert (sample["sizeBytes"], sample["contentType"]) == expected[sample["sample"]]


def test_real_core_mode_needs_every_certificate_and_https(tmp_path: Path) -> None:
    manifest = tmp_path / "manifest.json"
    manifest.write_text("[]", encoding="utf-8")
    with pytest.raises(SystemExit):
        demo._arguments(["--core-url", "https://localhost:8082", "--manifest", str(manifest)])
    full = ["--manifest", str(manifest), "--ca-file", str(tmp_path / "ca.pem")]
    for identity in demo.IDENTITIES:
        full += [f"--{identity}-cert", str(tmp_path / "c.pem"), f"--{identity}-key", str(tmp_path / "k.pem")]
    with pytest.raises(SystemExit):
        demo._arguments(["--core-url", "http://localhost:8082", *full])
    args = demo._arguments(["--core-url", "https://localhost:8082", *full])
    assert args.core_url == "https://localhost:8082"


def test_manifest_without_core_is_refused(tmp_path: Path) -> None:
    with pytest.raises(SystemExit):
        demo._arguments(["--manifest", str(tmp_path / "manifest.json")])
