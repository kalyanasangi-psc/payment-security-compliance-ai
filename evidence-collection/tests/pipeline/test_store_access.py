"""Each stage works with only the object actions that infrastructure/policies/s3/manifest.json gives
its role (ADR-0010), so code and policy cannot drift apart unnoticed. Not modelled: key rights,
endpoint conditions and the encryption context. s3_policy_lint.py ties the policies to the manifest."""

from __future__ import annotations

import dataclasses
import json
from pathlib import Path
from typing import BinaryIO

import pytest
from aws_emulator import Aws
from conftest import World
from malicious_corpus import eicar, substituted_intermediate
from parser_tasks import launcher, make_ecs

from psc_evidence.pipeline.aws_s3 import S3ObjectStore
from psc_evidence.pipeline.local import LocalObjectStore
from psc_evidence.pipeline.ports import Message, ObjectInfo, Stage, StoreUnavailableError
from psc_evidence.pipeline.stages import STAGES, Pipeline, dlp, submit
from psc_evidence.pipeline.sweep import sweep

_MANIFEST = Path(__file__).parents[3] / "infrastructure" / "policies" / "s3" / "manifest.json"
_ROLES = {Stage.SCAN: "psc-scanner", Stage.PARSE: "psc-parser-launcher", Stage.DLP: "psc-dlp-stage"}


class PolicyStore:
    """A store that refuses, and records, what the bucket policy refuses the role."""

    def __init__(
        self, inner: LocalObjectStore | S3ObjectStore, bucket: str, role: str, refused: list[str]
    ) -> None:
        spec = next(b for b in json.loads(_MANIFEST.read_text())["buckets"] if b["name"] == bucket)
        self._actions = {
            a for g in spec["grants"] if g["principal"].endswith(f":role/{role}") for a in g["actions"]
        }
        self._inner, self._name, self._refused = inner, f"{role} {bucket}", refused

    def _need(self, action: str) -> None:
        if action not in self._actions:
            self._refused.append(f"{self._name} {action}")
            raise PermissionError(action)

    def head(self, key: str) -> ObjectInfo:
        self._need("s3:GetObject")
        return self._inner.head(key)

    def open(self, key: str) -> BinaryIO:
        self._need("s3:GetObject")
        return self._inner.open(key)

    def get(self, key: str, max_bytes: int) -> bytes:
        self._need("s3:GetObject")
        return self._inner.get(key, max_bytes)

    def put(self, key: str, data: bytes, content_type: str) -> None:
        self._need("s3:PutObject")
        # The policies refuse a write to an existing key; the S3 store does so itself.
        if isinstance(self._inner, LocalObjectStore) and key in self._inner.keys():
            self._refused.append(f"{self._name} overwrite")
            raise PermissionError("overwrite")
        self._inner.put(key, data, content_type)

    def put_new(self, key: str, data: bytes, content_type: str) -> None:
        self._need("s3:PutObject")
        self._inner.put_new(key, data, content_type)

    # A link gives its user the signer's own right, so the signer must hold it.

    def is_free(self, key: str) -> bool:
        self._need("s3:GetObject")
        return self._s3().is_free(key)

    def open_run(self, key: str) -> tuple[BinaryIO, int, str | None]:
        self._need("s3:GetObject")
        return self._s3().open_run(key)

    def sign_read(self, key: str, seconds: int) -> str:
        self._need("s3:GetObject")
        return self._s3().sign_read(key, seconds)

    def sign_write(self, key: str, run: str, seconds: int) -> str:
        self._need("s3:PutObject")
        return self._s3().sign_write(key, run, seconds)

    def _s3(self) -> S3ObjectStore:
        assert isinstance(self._inner, S3ObjectStore)
        return self._inner

    def delete(self, key: str) -> None:
        self._need("s3:DeleteObject")
        self._inner.delete(key)


def _as_role(world: World, stage: Stage, refused: list[str]) -> Pipeline:
    role = _ROLES[stage]
    return dataclasses.replace(
        world.pipeline,
        **{name: PolicyStore(store, name, role, refused) for name, store in world.stores()},  # type: ignore[arg-type]
    )


@pytest.mark.parametrize(
    ("data", "content_type", "last"),
    [
        (b"a,b\n1,2\n", "text/csv", "accepted"),
        (eicar(), "text/plain", "rejected"),  # at scan
        (b'{"a": ', "application/json", "rejected"),  # at parse
        (b"note\nPIN: 4821\n", "text/plain", "rejected"),  # at DLP
    ],
    ids=["accepted", "scan", "parse", "dlp"],
)
def test_stages_need_no_more_than_the_bucket_policies(
    world: World, data: bytes, content_type: str, last: str
) -> None:
    refused: list[str] = []
    upload_id, key = world.upload(data, content_type)
    submit(world.pipeline, upload_id, key)
    statuses = []
    for stage in Stage:
        message = world.queue.receive(stage)
        if message is not None:
            statuses.append(STAGES[stage](_as_role(world, stage, refused), message).status)
    assert refused == []
    assert statuses[-1] == last
    assert world.quarantine.keys() == [] and world.intermediate.keys() == []


def test_the_s3_stores_need_no_more_either(world: World, aws: Aws) -> None:
    aws.add_tenant(world.tenant)
    stores = {name: aws.store(name) for name in aws.buckets}
    refused: list[str] = []
    record = world.core.register(world.tenant, "text/csv", 8)
    aws.upload(record.object_key, b"a,b\n1,2\n", "text/csv")
    submit(world.pipeline, record.upload_id, record.object_key)
    for stage in Stage:
        message = world.queue.receive(stage)
        assert message is not None
        held = {n: PolicyStore(s, n, _ROLES[stage], refused) for n, s in stores.items()}
        outcome = STAGES[stage](dataclasses.replace(world.pipeline, **held), message)  # type: ignore[arg-type]
    assert outcome.status == "accepted" and refused == []
    assert [len(aws.keys(name)) for name in ("quarantine", "intermediate", "evidence")] == [0, 0, 1]


@pytest.mark.parametrize("data", [b"a,b\n1,2\n", b'"', b"a"], ids=["parsed", "rejected", "changed"])
def test_the_launcher_needs_no_more_either(world: World, aws: Aws, tmp_path: Path, data: bytes) -> None:
    refused: list[str] = []
    role = _ROLES[Stage.PARSE]
    held = {n: PolicyStore(aws.store(n), n, role, refused) for n in aws.buckets}
    record = world.core.register(world.tenant, "text/csv", len(data))
    aws.upload(record.object_key, data, "text/csv")
    submit(world.pipeline, record.upload_id, record.object_key)
    scanner = {n: PolicyStore(aws.store(n), n, _ROLES[Stage.SCAN], refused) for n in aws.buckets}
    message = world.queue.receive(Stage.SCAN)
    assert message is not None
    STAGES[Stage.SCAN](dataclasses.replace(world.pipeline, **scanner), message)  # type: ignore[arg-type]
    if data == b"a":
        aws.upload(record.object_key, b"b", "text/csv")
    message = world.queue.receive(Stage.PARSE)
    assert message is not None
    ecs, tasks = make_ecs(aws, tmp_path / "tasks" / "work")
    parser = launcher(ecs, tasks, held["quarantine"], held["intermediate"])
    try:
        outcome = STAGES[Stage.PARSE](dataclasses.replace(world.pipeline, parser=parser, **held), message)  # type: ignore[arg-type]
    finally:
        ecs.end()
    expected = {b'"': ("rejected", "malformed_csv"), b"a": ("failed", "object_changed")}
    assert (outcome.status, outcome.reason) == expected.get(data, ("forwarded", None)) and refused == []


def test_only_the_launcher_touches_parser_output_before_dlp(world: World) -> None:
    refused: list[str] = []
    scanner = _as_role(world, Stage.SCAN, refused).intermediate
    for use in (
        lambda: scanner.put_new("a/b", b"x", "t/t"),
        lambda: scanner.head("a/b"),
        lambda: scanner.delete("a/b"),
    ):
        with pytest.raises(PermissionError):
            use()
    with pytest.raises(PermissionError):
        _as_role(world, Stage.PARSE, refused).evidence.put("a/b", b"x", "t/t")


def _dlp_message(world: World, refused: list[str]) -> Message:
    upload_id, key = world.upload(b"a,b\n1,2\n", "text/csv")
    submit(world.pipeline, upload_id, key)
    for stage in (Stage.SCAN, Stage.PARSE):
        message = world.queue.receive(stage)
        assert message is not None
        STAGES[stage](_as_role(world, stage, refused), message)
    message = world.queue.receive(Stage.DLP)
    assert message is not None and message.intermediate_key is not None
    return message


def test_failure_paths_need_no_more_either(world: World) -> None:
    refused: list[str] = []
    # Core refuses the acceptance: the written evidence is removed again.
    message = _dlp_message(world, refused)
    forged = dataclasses.replace(message, sha256="0" * 64)
    assert dlp(_as_role(world, Stage.DLP, refused), forged).reason == "refused_original_hash_mismatch"
    # The parser's output was replaced.
    message = _dlp_message(world, refused)
    world.intermediate.put(message.intermediate_key or "", substituted_intermediate(), "application/json")
    assert dlp(_as_role(world, Stage.DLP, refused), message).reason == "object_changed"
    assert refused == [] and world.leftovers() == []


def test_a_repeated_report_does_not_write_the_evidence_again(world: World) -> None:
    refused: list[str] = []
    message = _dlp_message(world, refused)
    world.core.unavailable_calls = 1  # Core cannot be reached for the first "accepted"
    assert dlp(_as_role(world, Stage.DLP, refused), message).status == "accepted"
    assert refused == [] and len(world.evidence.keys()) == 1


def test_an_evidence_write_that_worked_but_reported_an_error(
    world: World, monkeypatch: pytest.MonkeyPatch
) -> None:
    refused: list[str] = []
    message = _dlp_message(world, refused)
    put, keys = world.evidence.put, []

    def uncertain(key: str, data: bytes, content_type: str) -> None:
        put(key, data, content_type)
        keys.append(key)
        if len(keys) == 1:
            raise StoreUnavailableError("answer lost")

    monkeypatch.setattr(world.evidence, "put", uncertain)
    assert dlp(_as_role(world, Stage.DLP, refused), message).status == "accepted"
    assert refused == [] and len(set(keys)) == 2
    assert world.evidence.keys() == [keys[1]]  # the uncertain object is gone


def test_a_repeated_parse_report_needs_no_more_either(world: World) -> None:
    refused: list[str] = []
    upload_id, key = world.upload(b"a,b\n1,2\n", "text/csv")
    submit(world.pipeline, upload_id, key)
    for stage in Stage:
        message = world.queue.receive(stage)
        assert message is not None
        if stage is Stage.PARSE:
            world.core.unavailable_calls = 1  # Core cannot be reached for the first "parsed"
        outcome = STAGES[stage](_as_role(world, stage, refused), message)
    assert outcome.status == "accepted" and refused == []
    assert world.intermediate.keys() == [] and world.quarantine.keys() == []


def test_the_sweeper_needs_only_to_delete(world: World) -> None:
    refused: list[str] = []
    message = _dlp_message(world, refused)
    world.core.hours = 13
    assert world.core.expire() == [message.upload_id]
    stores = dict(world.stores())
    result = sweep(
        PolicyStore(stores["quarantine"], "quarantine", "psc-sweeper", refused),
        PolicyStore(stores["intermediate"], "intermediate", "psc-sweeper", refused),
        world.core,
    )
    assert (result.cleaned, result.failed, refused) == (1, 0, [])
    assert world.leftovers() == []
    evidence = PolicyStore(stores["evidence"], "evidence", "psc-sweeper", refused)
    with pytest.raises(PermissionError):
        evidence.delete("any")


def test_the_policy_store_refuses_what_the_policy_refuses(world: World) -> None:
    refused: list[str] = []
    _, key = world.upload(b"a", "text/plain")
    with pytest.raises(PermissionError):
        _as_role(world, Stage.DLP, refused).quarantine.get(key, 10)
    assert refused == ["psc-dlp-stage quarantine s3:GetObject"]
