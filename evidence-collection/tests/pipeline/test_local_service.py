"""The evidence service of ``make local``: which forms it takes, and that a restart loses nothing."""

from __future__ import annotations

import http.client
import socket
import threading
import time
from collections.abc import Iterator
from dataclasses import replace
from pathlib import Path

import pytest
from conftest import Clamd, World, make_world

from psc_evidence.pipeline import local_service
from psc_evidence.pipeline.local_service import (
    HOST,
    PATH,
    SIGNATURE,
    DirectoryQueue,
    LocalService,
    RefusedError,
    signature,
)
from psc_evidence.pipeline.ports import Message, Stage
from psc_evidence.pipeline.stages import PipelineConfig

SECRET = bytes([0x0B]) * 32
ORIGIN = "http://localhost:5173"
BOUNDARY = "----WebKitFormBoundaryAbC123"
EXPECTED = "62410587cc6f1677bc8f06fb1fc1f1150a39fd715cf8a67c2f64b683fc4a4ada"
CSV = b"control,owner\r\nCHG-1,ops\r\n"


class NoScanner:
    def version(self) -> str:
        raise AssertionError("the scanner is not reached")

    scan = version


def make_service(tmp: Path, scanner: object) -> tuple[LocalService, World]:
    world = make_world(tmp, scanner, PipelineConfig(backoff_seconds=0.0, redelivers=True))
    queue = DirectoryQueue(tmp / "queue")
    world.pipeline.queue = queue
    received = tmp / "received"
    received.mkdir(exist_ok=True)
    service = LocalService(
        world.pipeline, queue, world.quarantine, world.intermediate, world.core, SECRET, received
    )
    return service, world


def signed(
    world: World, size: int = 100, seconds: int = 900, content_type: str = "text/csv"
) -> dict[str, str]:
    record = world.core.register(world.tenant, content_type, size)
    fields = {
        "key": record.object_key,
        "Content-Type": content_type,
        "x-psc-content-length-range": f"1,{size}",
        "x-psc-expires": str(int(time.time()) + seconds),
    }
    fields[SIGNATURE] = signature(SECRET, fields)
    return fields


def form(fields: dict[str, str], data: bytes = CSV) -> bytes:
    parts = [
        f'--{BOUNDARY}\r\nContent-Disposition: form-data; name="{name}"\r\n\r\n{value}\r\n'
        for name, value in fields.items()
    ]
    head = f'--{BOUNDARY}\r\nContent-Disposition: form-data; name="file"; filename="a.csv"\r\n'
    head += "Content-Type: text/csv\r\n\r\n"
    return "".join([*parts, head]).encode() + data + f"\r\n--{BOUNDARY}--\r\n".encode()


TYPE = f"multipart/form-data; boundary={BOUNDARY}"


def refused(service: LocalService, body: bytes, content_type: str = TYPE) -> str:
    with pytest.raises(RefusedError) as e:
        service.receive(content_type, body)
    assert service.quarantine.all_files() == []
    assert service.queue.waiting() == []
    return e.value.code


def test_the_signature_is_the_one_core_makes() -> None:
    # The same input as LocalUploadTargetTest; computed with: openssl dgst -sha256 -mac HMAC.
    fields = dict(zip(local_service.SIGNED, ["t/u/k", "text/csv", "1,2048", "1800000000"], strict=True))
    assert signature(SECRET, fields) == EXPECTED


def test_a_signed_form_is_stored_byte_for_byte_and_queued(tmp_path: Path) -> None:
    service, world = make_service(tmp_path, NoScanner())
    fields = signed(world)
    upload_id = service.receive(TYPE, form(fields))
    assert world.quarantine.get(fields["key"], 1000) == CSV
    assert world.quarantine.head(fields["key"]).content_type == "text/csv"
    assert service.queue.waiting() == [(Stage.SCAN, Message(upload_id, fields["key"]))]


@pytest.mark.parametrize("field", [*local_service.SIGNED, SIGNATURE])
def test_no_field_can_be_changed_left_out_or_added(tmp_path: Path, field: str) -> None:
    service, world = make_service(tmp_path, NoScanner())
    fields = signed(world)
    others = signed(world)
    changed = {
        "key": others["key"],
        "Content-Type": "application/pdf",
        "x-psc-content-length-range": "1,999999",
        "x-psc-expires": str(int(time.time()) + 999_999),
        SIGNATURE: others[SIGNATURE],
    }
    assert refused(service, form({**fields, field: changed[field]})) == "SignatureDoesNotMatch"
    assert refused(service, form({k: v for k, v in fields.items() if k != field})) == "AccessDenied"
    assert refused(service, form({**fields, "acl": "public-read"})) == "AccessDenied"


def test_the_signature_ends_and_limits_the_size(tmp_path: Path) -> None:
    service, world = make_service(tmp_path, NoScanner())
    assert refused(service, form(signed(world, seconds=-1))) == "AccessDenied"
    assert refused(service, form(signed(world, size=len(CSV) - 1))) == "EntityTooLarge"
    assert refused(service, form(signed(world), b"")) == "EntityTooSmall"
    # Even with a good signature only a key of Core's shape is a name to store under.
    fields = signed(world) | {"key": "../../outside"}
    fields[SIGNATURE] = signature(SECRET, fields)
    assert refused(service, form(fields)) == "AccessDenied"


def test_a_form_is_good_for_one_file(tmp_path: Path, clamd: Clamd) -> None:
    service, world = make_service(tmp_path, clamd.scanner)
    fields = signed(world)
    service.receive(TYPE, form(fields))
    for _ in range(2):  # while it is being checked, and after the original was deleted
        with pytest.raises(RefusedError) as e:
            service.receive(TYPE, form(fields, b"other"))
        assert e.value.code == "AlreadyUploaded"
        while service.queue.waiting():
            assert service.work()
    assert world.quarantine.all_files() == []
    assert [u.stage for u in world.core.uploads.values()] == ["accepted"]
    assert world.queue.dead_letters == []


@pytest.mark.parametrize(
    "damage",
    [
        lambda b: b[:-10],
        lambda b: b.replace(b'name="key"', b"nothing"),
        lambda b: b.replace(b'name="x-psc-expires"', b'name="key"'),
        lambda b: b + b"more",
        lambda b: b"x" + b,
        lambda b: b"",
        lambda b: b.replace(b'name="file"', b'name="other"'),
    ],
)
def test_a_broken_form_is_refused(tmp_path: Path, damage: object) -> None:
    service, world = make_service(tmp_path, NoScanner())
    assert refused(service, damage(form(signed(world)))) == "MalformedPOSTRequest"  # type: ignore[operator]
    assert refused(service, form(signed(world)), "text/plain") == "MalformedPOSTRequest"


@pytest.mark.parametrize("stage", list(Stage))
def test_a_restart_in_any_stage_continues(tmp_path: Path, clamd: Clamd, stage: Stage) -> None:
    service, world = make_service(tmp_path, clamd.scanner)
    fields = signed(world)
    upload_id = service.receive(TYPE, form(fields))
    while service.queue.waiting()[0][0] is not stage:
        service.work()
    # Killed after the stage ran and before its message was removed: it runs again.
    done = service.queue.done
    service.queue.done = lambda *_: (_ for _ in ()).throw(KeyboardInterrupt)  # type: ignore[method-assign]
    with pytest.raises(KeyboardInterrupt):
        service.work()
    service.queue.done = done  # type: ignore[method-assign]

    again, fresh = make_service(tmp_path, clamd.scanner)
    fresh.core = world.core
    again.pipeline.intakes = world.core.stage_intakes()
    again.resume()
    while again.queue.waiting():
        assert again.work()
    assert world.core.uploads[upload_id].stage == "accepted"
    assert len(fresh.evidence.keys()) == 1
    assert fresh.quarantine.all_files() == []
    assert fresh.intermediate.all_files() == []


def test_a_start_removes_what_a_stopped_run_left_half_done(tmp_path: Path) -> None:
    service, world = make_service(tmp_path, NoScanner())
    work = tmp_path / "work"
    service.pipeline.config = replace(service.pipeline.config, work_root=work)
    (work / "psc-parse-1").mkdir(parents=True)
    (work / "psc-parse-1" / "out.json").write_text("not cleaned")
    fields = signed(world)
    service.receive(TYPE, form(fields))
    kept = world.quarantine.all_files()
    for store in (world.quarantine, world.intermediate, world.evidence):
        store._temporary(store._path(fields["key"]), b"half")  # noqa: SLF001 - as killed in between
    service.clean_start()
    assert not work.exists()
    assert world.quarantine.all_files() == kept
    assert world.intermediate.all_files() == world.evidence.all_files() == []


@pytest.mark.parametrize("fails", ["type", "receipt", "queue"])
def test_after_a_disk_error_the_same_form_can_be_sent_again(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, fails: str
) -> None:
    service, world = make_service(tmp_path, NoScanner())
    body = form(signed(world))

    def full(*_: object, **__: object) -> None:
        raise OSError(28, "No space left on device")

    with monkeypatch.context() as m:
        if fails == "type":
            m.setattr(world.quarantine, "_put_content_type", full)
        elif fails == "receipt":
            m.setattr(Path, "touch", full)
        else:
            m.setattr(service.queue, "send", full)
        assert refused(service, body) == "ServiceUnavailable"
    service.receive(TYPE, body)
    assert len(service.queue.waiting()) == 1


def test_a_file_without_its_type_can_be_sent_again(tmp_path: Path) -> None:
    service, world = make_service(tmp_path, NoScanner())
    fields = signed(world)
    upload_id = service.receive(TYPE, form(fields))
    service.queue.done(Stage.SCAN, Message(upload_id, fields["key"]))
    service.received.joinpath(str(upload_id)).unlink()
    world.quarantine._path(fields["key"], meta=True).unlink()  # noqa: SLF001 - as killed in between
    assert service.resume() == 0
    assert service.receive(TYPE, form(fields)) == upload_id


def test_a_file_stored_but_never_queued_is_started(tmp_path: Path) -> None:
    service, world = make_service(tmp_path, NoScanner())
    fields = signed(world)
    upload_id = service.receive(TYPE, form(fields))
    assert service.resume() == 0
    service.queue.done(Stage.SCAN, Message(upload_id, fields["key"]))
    receipt = service.received / str(upload_id)
    receipt.unlink()
    assert service.resume() == 1
    assert receipt.exists()
    assert service.queue.waiting() == [(Stage.SCAN, Message(upload_id, fields["key"]))]


def test_a_message_waits_while_core_is_away(tmp_path: Path, clamd: Clamd) -> None:
    service, world = make_service(tmp_path, clamd.scanner)
    upload_id = service.receive(TYPE, form(signed(world)))
    world.core.unavailable_calls = 1000
    assert not service.work()
    world.core.unavailable_calls = 0
    while service.queue.waiting():
        assert service.work()
    assert world.core.uploads[upload_id].stage == "accepted"


# ---------- Over HTTP ----------


@pytest.fixture
def port(tmp_path: Path) -> Iterator[tuple[int, World]]:
    service, world = make_service(tmp_path, NoScanner())
    receiver = local_service.server(service, 0, ORIGIN)
    assert receiver.server_address[0] == "127.0.0.1"
    threading.Thread(target=receiver.serve_forever, daemon=True).start()
    yield receiver.server_address[1], world
    receiver.shutdown()
    receiver.server_close()


def post(port: int, body: bytes, path: str = PATH, **headers: str) -> tuple[int, bytes]:
    connection = http.client.HTTPConnection(HOST, port, timeout=10)
    connection.request("POST", path, body, {"Content-Type": TYPE, **headers})
    response = connection.getresponse()
    return response.status, response.read()


def test_over_http(port: tuple[int, World]) -> None:
    number, world = port
    body = form(signed(world))
    assert post(number, body, Origin="https://elsewhere.example.test") == (403, b"AccessDenied")
    assert post(number, body, path="/other") == (404, b"NotFound")
    assert post(number, b"", **{"Content-Length": "999999999999"}) == (400, b"EntityTooLarge")
    assert world.quarantine.all_files() == []
    assert post(number, body, Origin=ORIGIN) == (204, b"")
    assert post(number, body, Origin=ORIGIN) == (409, b"AlreadyUploaded")


def test_a_slow_sender_does_not_hold_up_the_others(tmp_path: Path) -> None:
    service, world = make_service(tmp_path, NoScanner())
    receiver = local_service.server(service, 0, ORIGIN, body_seconds=1.0, busy_seconds=0.2)
    threading.Thread(target=receiver.serve_forever, daemon=True).start()
    number = receiver.server_address[1]
    try:
        with socket.create_connection((HOST, number), timeout=10) as slow:
            slow.sendall(f"POST {PATH} HTTP/1.1\r\nHost: x\r\nContent-Length: 1000\r\n\r\n".encode())
            time.sleep(0.3)
            body = form(signed(world))
            assert post(number, body) == (503, b"SlowDown")
            answer = b""
            started = time.monotonic()
            while not answer and time.monotonic() - started < 5:
                slow.settimeout(0.2)
                try:
                    slow.sendall(b"x")  # keeps sending, so no single read ever times out
                    answer = slow.recv(100)
                except TimeoutError:
                    continue
            assert b" 408 " in answer
        assert post(number, body) == (204, b"")
    finally:
        receiver.shutdown()
        receiver.server_close()
