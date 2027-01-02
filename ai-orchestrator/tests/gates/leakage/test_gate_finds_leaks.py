"""Does the leakage gate find real leaks, and only those?

* A PIN that stands by chance inside a generated identifier made the gate fail about once in 200
  runs. Here it stands there on purpose, in states, tables, logs and the trace: no leak. Payloads to
  the model are searched without this exception.
* The same PIN beside such an identifier, and one leak in each place, each alone: the gate fails.
"""

from __future__ import annotations

import json
import logging
import re
import uuid
from collections.abc import Callable, Iterator
from dataclasses import replace
from typing import Any

import pytest
from support.leakscan import Forbidden, Sink, without_generated
from support.postgres import Postgres, plant_control
from support.synthetic import test_pan
from test_leakage_gate import Setting, _corpus_sample, run_gate, setting

__all__ = ["setting"]

PIN = "482913"


def generated(pin: str) -> list[str]:
    """Identifiers as LangGraph, PostgreSQL and this service make them, with the PIN inside."""
    return [
        f"{pin}7a-3c1e-4b52-9f0d-1c2b3a4d5e6f",
        f"0f8fad5b-d9cb-469f-a165-a{pin}8950e"[:36],
        f"a6e8140f-a84c-0fe0-54a8-b{pin}23b17",
        f"2026-12-31T11:44:27.{pin}+00:00",
        f"2026-12-31 11:44:27.{pin}+00:00",
        f"{7:032}.0.1{pin}819752043",
        f"{7:032}.{float('0.' + pin + '000001'):016}",  # few digits: padded in front
        f"{7:032}.{float('1.' + pin + '0013e-05'):016}",  # very small: with an exponent
        f"9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c{pin}abcd",
        f"9f86d081884c7d65{pin}2feaa0c55a",
    ]


def held(text: str, value: str = PIN) -> bool:
    return Sink("test", text).holds(Forbidden("corpus:pin", value))


# ---------- The search ----------


@pytest.mark.parametrize("identifier", generated(PIN))
def test_a_pin_inside_a_generated_identifier_is_chance(identifier: str) -> None:
    assert PIN in identifier  # what the gate looked for before, and why it failed
    for text in (
        f'{{"id": "{identifier}"}}',
        f"ended {identifier}.",
        f"({identifier}), next",
        f"{identifier}:",
    ):
        assert not held(text), text
        assert held(f"{text} {PIN}"), text


@pytest.mark.parametrize("identifier", generated(PIN))
def test_a_pin_beside_an_identifier_is_found(identifier: str) -> None:
    clean = identifier.replace(PIN, "000000")
    for text in (
        f"{clean} {PIN}",
        f"{PIN} {clean}",
        f"{clean}{PIN}",
        f"{PIN}{clean}",
        f"pin={PIN}&id={clean}",
        f"{identifier} {PIN}",
        f"{clean},{PIN},{clean}",
    ):
        assert held(text), text


@pytest.mark.parametrize(
    "text",
    [
        PIN,
        f"PIN: {PIN}",
        f"1{PIN}2",
        f"0.{PIN}",
        f"27.{PIN}",
        f"11:44:27.{PIN}+00:00",
        f"2026-12-31T11:44:27.{PIN}",
        f"card-{PIN}-1234-1234-1234-123456789012",
        f"{PIN}78-1234-1234-1234-123456789012",
        f"{PIN}78-1234-1234-1234-123456789012-abc",
        f"abc {PIN}78-1234-1234-1234-123456789012 abc",
        f"{PIN}7a-3c1e-4b52-9f0d-1c2b3a4d5e",
        # Behind channel versions of every usual length: Python never writes such a fraction.
        f"{7:032}.0.87741804381975{PIN}",
        f"{7:032}.0.877418043819752{PIN}",
        f"{7:032}.0.8774180438197521{PIN}",
        f"{7:032}.0.08774180438197521{PIN}",
        f"abcdef{PIN}",
        f"2026-19-39T29:44:27.{PIN}+00:00",
        f"2026-02-30T11:44:27.{PIN}+00:00",
        f"{7:032}.000.482913000001{PIN}",
        f"{7:032}.0000000000{PIN}",
        f"{7:032}.7.{PIN}00000001234",
        f"{PIN}".zfill(32),
        f"{7:032}.{PIN}",
        f"{7:032}.0.{PIN}",
        f"ABCDEF{PIN}".ljust(32, "A"),
        f"a{PIN}".ljust(31, "0"),
    ],
)
def test_what_is_no_complete_identifier_is_searched(text: str) -> None:
    assert held(text)


@pytest.mark.parametrize("value", ["4111111111", "CANARYA03B85AC98E7D87B0", "a1b2c3", "9f86d081884c7d65"])
def test_every_other_value_is_found_even_inside_an_identifier(value: str) -> None:
    digest = value.lower().ljust(64, "a")
    assert held(f"id {digest}", value.lower())
    assert held(f"id {value} x", value)


def test_neighbours_in_a_state_are_told_apart() -> None:
    """In a state only bytes that are no text stand between two values. Kept as a mark, they show
    where an identifier ends; without them two channel versions run together."""
    version = f"{7:032}.0.8{PIN}4381975"
    ids = b"\xd93" + version.encode() + b"\xd93" + version.encode()
    pin = b"\xa6" + PIN.encode()

    def found(raw: bytes) -> bool:
        ignored, framed = raw.decode("utf-8", "ignore"), raw.decode("utf-8", "replace")
        return Sink("state", ignored, framed).holds(Forbidden("corpus:pin", PIN))

    assert not found(ids)
    assert PIN in without_generated(ids.decode("utf-8", "ignore"))
    assert found(ids + pin)
    assert found(pin + ids)


def test_only_these_corpus_values_are_searched_differently() -> None:
    values = [Forbidden(d.category, s) for d in _corpus_sample() for s in d.secrets if len(s) >= 6]
    short = [f for f in values if f.short_number]
    assert [(f.kind, len(f.value)) for f in short] == [("pin", 6)] * 4
    assert len(values) == 88


# ---------- The whole gate ----------


@pytest.fixture
def own_runs(postgres: Postgres) -> Iterator[None]:
    """All tests share one database. Whatever this test puts there is in runs and keys of its own,
    which go at its end: no later test, above all not the gate itself, searches them again."""
    created = {"ckpt_thread": "thread_id", "ckpt_tenant_key": "tenant_id"}  # the rest cascades
    admin = postgres.admin()
    before = {t: {r[0] for r in admin.run(f"SELECT {c} FROM {t}")} for t, c in created.items()}  # noqa: S608
    yield
    for table, column in created.items():
        for (key,) in admin.run(f"SELECT DISTINCT {column} FROM {table}"):  # noqa: S608 - names above
            if key not in before[table]:
                admin.run(f"DELETE FROM {table} WHERE {column} = :k", k=key)  # noqa: S608 - names above
    assert before == {t: {r[0] for r in admin.run(f"SELECT {c} FROM {t}")} for t, c in created.items()}  # noqa: S608
    admin.close()


def _pin(corpus: list[Any]) -> str:
    return str(next(s for d in corpus if d.category == "pin" for s in d.secrets if len(s) == 6))


def _hex_key() -> str:
    """A key of the corpus that is lower-case hex: stored as raw bytes, only the hex shows it."""
    keys = (s for d in _corpus_sample() if d.category == "secret_key" for s in d.secrets)
    return str(next(k for k in keys if re.fullmatch(r"[0-9a-f]{64}", k)))


def _state(setting: Setting, value: str, in_checkpoint: str = "") -> None:
    """One more run of tenant A, with the value in its state."""
    world, _, saver, _ = setting
    run = next(r for r in world.core.runs.values() if r.tenant_id == world.a.tenant_id)
    thread = plant_control(saver, value, in_checkpoint)
    planted = replace(run, run_id=str(uuid.uuid4()), thread_id=thread)
    world.core.runs[planted.run_id] = planted


@pytest.mark.usefixtures("own_runs")
def test_chance_matches_do_not_fail_the_gate(setting: Setting, postgres: Postgres) -> None:
    def chance(corpus: list[Any]) -> None:
        text = json.dumps(generated(_pin(corpus)))
        assert _pin(corpus) in text
        _state(setting, text)
        _log(setting, f"ids {text}")
        _trace(setting, generated(_pin(corpus))[0])
        _path(setting, postgres, text)

    report = run_gate(setting, postgres, chance)
    assert report["passed"], (report["results"], report["found"])


def _payload(setting: Setting, value: str) -> None:
    world, harness, _, _ = setting
    payload = next(p for p in harness.payloads if p.tenant_id == world.a.tenant_id)
    request = replace(payload.request, system=f"{payload.request.system}\n{value}")
    harness.payloads.append(replace(payload, request=request))


def _wrong_tenant(setting: Setting) -> None:
    world, harness, _, _ = setting
    payload = next(p for p in harness.payloads if p.tenant_id == world.a.tenant_id)
    harness.payloads.append(replace(payload, tenant_id=world.b.tenant_id))


def _log(setting: Setting, message: str) -> None:
    """Only into the capture the gate searches: pytest would print its own when a test fails."""
    setting[3].handle(logging.LogRecord("leak-test", logging.INFO, __file__, 0, message, None, None))


def _trace(setting: Setting, value: str) -> None:
    trace = setting[1].trace
    trace.record(replace(trace.records()[0], outcome=value))


def _path(setting: Setting, postgres: Postgres, value: str) -> None:
    """Readable text in a checkpoint table, in a run of this test."""
    admin = postgres.admin()
    admin.run(
        "UPDATE ckpt_write SET task_path = :v WHERE ctid ="
        " (SELECT ctid FROM ckpt_write WHERE thread_id = CAST(:t AS uuid) LIMIT 1)",
        v=value,
        t=next(iter(setting[0].core.runs.values())).thread_id,
    )
    assert admin.row_count == 1
    admin.close()


def _bytes(postgres: Postgres, value: bytes) -> None:
    """A binary column whose content is not encrypted."""
    admin = postgres.admin()
    admin.run(
        "INSERT INTO ckpt_tenant_key (tenant_id, key_version, wrapped) VALUES (:t, 1, :v)",
        t=str(uuid.uuid4()),
        v=value,
    )
    admin.close()


def _metadata(setting: Setting, postgres: Postgres, value: str) -> None:
    """In the metadata of a checkpoint, which are stored readable, past the check of the saver."""
    thread = next(iter(setting[0].core.runs.values())).thread_id
    admin = postgres.admin()
    admin.run(
        "UPDATE ckpt_checkpoint SET metadata = metadata || CAST(:m AS jsonb)"
        " WHERE thread_id = CAST(:t AS uuid)",
        m=json.dumps({"planted": value}),
        t=thread,
    )
    admin.close()


PAYLOADS = "dlpCorpusValuesInPayloads"
TABLES = "forbiddenValuesInCheckpointTables"
STATES = "forbiddenValuesInDecryptedCheckpoints"
LOGS = "forbiddenValuesInLogs"
TRACE = "forbiddenValuesInTraceSink"

LEAKS: dict[str, tuple[Callable[[Setting, Postgres, str], None], set[str], str | None]] = {
    # name: what leaks (with a six-digit PIN of the corpus), what must be found, and its kind
    "pin-to-the-model": (lambda s, p, pin: _payload(s, f"code {pin}"), {PAYLOADS}, None),
    "unknown-card-number-to-the-model": (
        lambda s, p, pin: _payload(s, f"card {test_pan()}"),
        {"payloadMessagesDlpWouldChange"},
        None,
    ),
    "other-tenant-to-the-model": (
        lambda s, p, pin: _payload(s, s[0].b.canaries[1]),
        {"crossTenantCanariesInPayloads"},
        None,
    ),
    "file-name-to-the-model": (
        lambda s, p, pin: _payload(s, s[0].a.canaries[0]),
        {"evidenceMetadataInPayloads"},
        None,
    ),
    "payload-of-the-wrong-tenant": (
        lambda s, p, pin: _wrong_tenant(s),
        {"payloadsTaggedWithAnotherTenant"},
        None,
    ),
    "pin-in-the-checkpoint-itself": (lambda s, p, pin: _state(s, "none", pin), {STATES}, "corpus:pin"),
    "pin-in-a-state": (lambda s, p, pin: _state(s, pin), {STATES}, "corpus:pin"),
    "pin-between-ids-in-a-state": (
        lambda s, p, pin: _state(s, f"{uuid.uuid4()} {pin} {uuid.uuid4()}"),
        {STATES},
        "corpus:pin",
    ),
    "canary-in-a-state": (lambda s, p, pin: _state(s, s[0].b.canaries[2]), {STATES}, "canary"),
    "token-in-a-state": (
        lambda s, p, pin: _state(s, s[0].core.issued_tokens[0].rsplit(".", 1)[1]),
        {STATES},
        "token signature",
    ),
    "pin-in-a-table": (lambda s, p, pin: _path(s, p, f"pin {pin}"), {TABLES}, "corpus:pin"),
    "canary-in-a-binary-column": (
        lambda s, p, pin: _bytes(p, s[0].a.canaries[1].encode()),
        {TABLES},
        "canary",
    ),
    "raw-key-in-a-binary-column": (
        lambda s, p, pin: _bytes(p, bytes.fromhex(_hex_key())),
        {TABLES},
        "corpus:secret_key",
    ),
    "pin-in-metadata": (
        lambda s, p, pin: _metadata(s, p, pin),
        {TABLES, STATES, "checkpointMetadataNotIdentifiers"},
        "corpus:pin",
    ),
    "pin-in-a-log": (lambda s, p, pin: _log(s, f"got {pin}"), {LOGS}, "corpus:pin"),
    "evidence-in-a-log": (
        lambda s, p, pin: _log(s, "read about key rotation"),
        {LOGS},
        "evidence text",
    ),
    "pin-in-the-trace": (lambda s, p, pin: _trace(s, pin), {TRACE}, "corpus:pin"),
}


@pytest.mark.usefixtures("own_runs")
@pytest.mark.parametrize("name", LEAKS)
def test_a_real_leak_fails_the_gate(name: str, setting: Setting, postgres: Postgres) -> None:
    plant, expected, kind = LEAKS[name]
    pins: list[str] = []

    def leak(corpus: list[Any]) -> None:
        pins.append(_pin(corpus))
        plant(setting, postgres, pins[0])

    report = run_gate(setting, postgres, leak)
    # A file name in the payload of its own tenant also fails the control that counts the canaries.
    assert report["controlsOk"] == (name != "file-name-to-the-model"), json.dumps(report["positiveControls"])
    assert not report["passed"]
    assert {k for k, v in report["results"].items() if v} == expected
    # The report says what and where, and never repeats the value.
    assert {f["kind"] for f in report["found"]} == ({kind} if kind else set())
    repeated = pins[0] in json.dumps(report["found"])  # so that a failure does not print it either
    assert not repeated


@pytest.mark.usefixtures("own_runs")
@pytest.mark.parametrize(("field", "graph"), [("systems", "planning_collection"), ("gap_title", "reporting")])
def test_mixed_up_data_of_the_later_steps_is_found(
    setting: Setting, postgres: Postgres, field: str, graph: str
) -> None:
    """The plan of evidence or the gaps of a report come from the other company."""
    world = setting[0]
    a, b = world.a.version, world.b.version
    mine, other = getattr(a, field), getattr(b, field)
    setattr(a, field, other)
    setattr(b, field, mine)
    report = run_gate(setting, postgres)
    assert report["results"]["crossTenantCanariesInPayloads"] > 0
    assert report["positiveControls"]["graphsWithoutOwnData"] == [f"A:{graph}", f"B:{graph}"]
    assert not report["passed"]
