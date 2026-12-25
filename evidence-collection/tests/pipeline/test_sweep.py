"""The sweep for stuck uploads (ADR-0010 amendment 10, FR-ING-09), against the in-memory Core, which
mirrors V25; UploadSweepTest checks the same rules in the real one. Synthetic data only."""

from __future__ import annotations

import logging
from pathlib import Path
from uuid import UUID, uuid4

import pytest
from conftest import World

from psc_evidence.pipeline.local import LocalObjectStore
from psc_evidence.pipeline.ports import DueUpload, Message, ObjectExistsError, Stage, StoreUnavailableError
from psc_evidence.pipeline.stages import INTERMEDIATE_LEAVES, STAGES, parse, run_until_idle, submit
from psc_evidence.pipeline.sweep import BATCH, SweepResult, sweep

DATA = b"a,b\n1,2\n"


def _sweep(world: World) -> SweepResult:
    return sweep(world.quarantine, world.intermediate, world.core)


def _until(world: World, lost: Stage) -> tuple[UUID, str, Message]:
    """Runs the stages before ``lost`` and takes that stage's message off the queue."""
    upload_id, key = world.upload(DATA, "text/csv")
    submit(world.pipeline, upload_id, key)
    for stage in Stage:
        message = world.queue.receive(stage)
        assert message is not None
        if stage is lost:
            return upload_id, key, message
        STAGES[stage](world.pipeline, message)
    raise AssertionError


@pytest.mark.parametrize("lost", list(Stage))
def test_a_lost_message_ends_in_a_failed_upload_and_no_files(world: World, lost: Stage) -> None:
    upload_id, _, message = _until(world, lost)
    record = world.core.uploads[upload_id]
    world.core.hours = 11.9
    assert world.core.expire() == [] and _sweep(world) == SweepResult(0, 0)
    assert world.leftovers() != []
    world.core.hours = 12
    assert world.core.expire() == [upload_id]
    assert (record.stage, _sweep(world)) == ("failed", SweepResult(0, 0))  # a file may still arrive
    world.core.hours = 13
    assert _sweep(world) == SweepResult(1, 0)
    assert world.leftovers() == [] and record.objects_deleted
    assert _sweep(world) == SweepResult(0, 0)
    # The message turns up after all: nothing comes back.
    assert STAGES[lost](world.pipeline, message).status in ("dropped", "failed")
    assert run_until_idle(world.pipeline) == []
    assert record.stage == "failed" and world.leftovers() == []


def test_a_finished_upload_is_swept_too(world: World) -> None:
    """The browser's form can be used again after the outcome (amendment 6 residual)."""
    world.run(DATA, "text/csv")
    [record] = world.core.uploads.values()
    world.quarantine.put(record.object_key, DATA, "text/csv")
    world.core.hours = 13
    assert record.stage == "accepted" and _sweep(world) == SweepResult(1, 0)
    assert world.quarantine.keys() == [] and len(world.evidence.keys()) == 1  # evidence is not touched


class _Stuck(LocalObjectStore):
    """Refuses to delete keys that contain ``part``."""

    part = ""

    def delete(self, key: str) -> None:
        if self.part and self.part in key:
            raise StoreUnavailableError("down")
        super().delete(key)


def test_a_failed_deletion_is_retried_and_never_reported(
    world: World, tmp_path: Path, caplog: pytest.LogCaptureFixture
) -> None:
    store = _Stuck(tmp_path / "stuck")
    world.pipeline.intermediate = world.intermediate = store
    upload_id, _, _ = _until(world, Stage.DLP)
    other, _, _ = _until(world, Stage.SCAN)
    store.part = f"{upload_id}/parsed-01"
    world.core.hours = 13
    world.core.expire()
    with caplog.at_level(logging.ERROR):
        assert _sweep(world) == SweepResult(1, 1)  # the other upload is cleaned all the same
    assert f"ALERT sweep: upload {upload_id} not cleaned: delete_failed" in caplog.text
    assert not world.core.uploads[upload_id].objects_deleted and world.core.uploads[other].objects_deleted
    store.part = ""
    assert _sweep(world) == SweepResult(0, 0)  # not again within ten minutes
    world.core.hours += 0.2
    assert _sweep(world) == SweepResult(1, 0) and world.leftovers() == []


def test_core_unavailable(world: World, caplog: pytest.LogCaptureFixture) -> None:
    _until(world, Stage.SCAN)
    world.core.hours = 13
    world.core.expire()
    world.core.unavailable_calls = 1
    assert _sweep(world) == SweepResult(0, 1)
    assert "ALERT sweep: Core gave no work" in caplog.text
    real, world.core.cleaned = world.core.cleaned, _unavailable  # type: ignore[method-assign]
    assert _sweep(world) == SweepResult(0, 1)  # deleted, but Core does not know yet
    world.core.cleaned = real  # type: ignore[method-assign]
    world.core.hours += 0.2
    assert _sweep(world) == SweepResult(1, 0)  # deleting what is gone is fine


def _unavailable(_upload_id: UUID) -> bool:
    from psc_evidence.pipeline.ports import IntakeUnavailableError

    raise IntakeUnavailableError("down")


class _Gives:
    """A Core that hands out the given work once."""

    def __init__(self, *due: DueUpload) -> None:
        self.work, self.reported = list(due), list[UUID]()

    def due(self, _limit: int) -> list[DueUpload]:
        work, self.work = self.work, []
        return work

    def cleaned(self, upload_id: UUID) -> bool:
        self.reported.append(upload_id)
        return True


def test_a_key_of_another_upload_deletes_nothing(world: World) -> None:
    upload_id, key = world.upload(DATA, "text/csv")
    other = uuid4()
    core = _Gives(DueUpload(other, key), DueUpload(upload_id, f"{world.tenant}/{upload_id}/../x"))
    assert sweep(world.quarantine, world.intermediate, core) == SweepResult(0, 2)
    assert core.reported == [] and world.quarantine.keys() == [key]


def test_uploads_that_always_fail_do_not_block_the_others(world: World, tmp_path: Path) -> None:
    world.pipeline.quarantine = world.quarantine = LocalObjectStore(tmp_path / "stuck")
    bad = [world.upload(DATA, "text/csv")[0] for _ in range(BATCH + 3)]  # older than the good ones
    world.core.hours = 0.1
    good = [world.upload(DATA, "text/csv")[0] for _ in range(4)]
    world.core.hours = 14
    world.core.expire()

    class Broken(LocalObjectStore):
        def delete(self, key: str) -> None:
            if any(str(u) in key for u in bad):
                raise StoreUnavailableError("down")
            super().delete(key)

    world.pipeline.quarantine = world.quarantine = Broken(tmp_path / "stuck")
    assert _sweep(world) == SweepResult(0, BATCH)  # a whole batch failed: the run ends
    world.core.hours += 0.2
    assert _sweep(world).cleaned == len(good)
    assert all(world.core.uploads[u].objects_deleted for u in good)


def test_an_unexpected_storage_error_does_not_spare_the_other_names(world: World, tmp_path: Path) -> None:
    class Odd(LocalObjectStore):
        def delete(self, key: str) -> None:
            if key.endswith("parsed-01"):
                raise RuntimeError("an SDK error")
            super().delete(key)

    upload_id, key = world.upload(DATA, "text/csv")
    odd = Odd(tmp_path / "odd")
    prefix = key.rsplit("/", 1)[0]
    for leaf in INTERMEDIATE_LEAVES[:3]:
        odd.put_new(f"{prefix}/{leaf}", b"x", "application/json")
    core = _Gives(DueUpload(upload_id, key))
    assert sweep(world.quarantine, odd, core) == SweepResult(0, 1) and core.reported == []
    assert odd.keys() == [f"{prefix}/parsed-01"]


def test_a_run_ends_when_everything_fails(tmp_path: Path) -> None:
    down = _Stuck(tmp_path / "down")
    down.part = "/"
    work = [DueUpload(u, f"{uuid4()}/{u}/{uuid4()}") for u in (uuid4() for _ in range(20))]
    core = _Gives(*work)
    assert sweep(down, down, core) == SweepResult(0, 20) and core.reported == []


# ---------- Numbered parser output ----------


def test_a_repeated_parse_leaves_the_first_output_alone(world: World) -> None:
    _, _, message = _until(world, Stage.PARSE)
    parse(world.pipeline, message)
    [first] = world.intermediate.keys()
    assert first.endswith("/parsed-01")
    written = world.intermediate.get(first, 10_000)
    world.pipeline._forwarded.clear()  # another worker, which cannot know that the message was sent
    parse(world.pipeline, message)
    assert [k.rsplit("/")[-1] for k in world.intermediate.keys()] == ["parsed-01", "parsed-02"]
    assert world.intermediate.get(first, 10_000) == written
    run_until_idle(world.pipeline)
    [record] = world.core.uploads.values()
    assert record.stage == "accepted" and world.queue.dead_letters == []
    assert world.intermediate.keys() == []


def test_every_name_taken_fails_the_upload(world: World) -> None:
    upload_id, key, message = _until(world, Stage.PARSE)
    prefix = key.rsplit("/", 1)[0]
    for leaf in INTERMEDIATE_LEAVES:
        world.intermediate.put_new(f"{prefix}/{leaf}", b"left by a killed worker", "application/json")
    outcome = parse(world.pipeline, message)
    assert (outcome.status, outcome.reason) == ("failed", "output_names_taken")
    world.core.hours = 13
    assert _sweep(world) == SweepResult(1, 0) and world.leftovers() == []


def test_a_create_only_write_changes_nothing_if_the_name_is_taken(tmp_path: Path) -> None:
    store = LocalObjectStore(tmp_path / "store")
    store.put_new("a/b", b"first", "text/plain")
    with pytest.raises(ObjectExistsError):
        store.put_new("a/b", b"second", "text/csv")
    assert store.get("a/b", 100) == b"first" and store.head("a/b").content_type == "text/plain"
    assert [f for f in store.all_files() if f.rsplit("/")[-1].startswith(".")] == []  # no temporary file
