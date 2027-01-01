"""Local implementations of the pipeline ports: development and tests only (AWS: ``aws_s3``, ``aws_sqs``).

* :class:`LocalObjectStore`: files under a root directory, keys validated, no path traversal.
* :class:`LocalStageQueue`: in-process queues with a dead-letter list.
* :class:`InMemoryCoreIntake`: a stand-in for Core's ``EvidenceIntake`` with the same one-time,
  forward-only transitions, validation and per-identity method table. It is not Core: the Java
  intake (1.5b) and its HTTP adapter (1.5c) remain the authority.
"""

from __future__ import annotations

import io
import json
import os
import re
import threading
from collections import deque
from dataclasses import dataclass, field, replace
from datetime import UTC, datetime
from pathlib import Path
from typing import BinaryIO
from uuid import UUID, uuid4

from psc_evidence.pipeline.ports import (
    REASON,
    SHA256,
    TOOL_VERSION,
    Cleaned,
    DlpOutcome,
    DueUpload,
    IntakeRefusedError,
    IntakeResult,
    IntakeUnavailableError,
    InvalidKeyError,
    Message,
    ObjectExistsError,
    ObjectInfo,
    ObjectNotFoundError,
    RejectionStage,
    Stage,
    StageIntakes,
    StoreUnavailableError,
    Verdict,
)

_SEGMENT = r"[A-Za-z0-9][A-Za-z0-9._-]{0,127}"
_KEY = re.compile(rf"^{_SEGMENT}(?:/{_SEGMENT}){{0,7}}$")
_META = ".meta"


def validate_key(key: str) -> str:
    if not isinstance(key, str) or len(key) > 1024 or not _KEY.fullmatch(key) or ".." in key.split("/"):
        raise InvalidKeyError("invalid object key")
    return key


class LocalObjectStore:
    """Objects as files under ``root``; content types in a sidecar tree (``.meta``, which no key
    can name because segments never start with a dot). Files are created 0600 without following
    symlinks."""

    def __init__(self, root: Path) -> None:
        self._root = root.resolve()
        self._root.mkdir(parents=True, exist_ok=True, mode=0o700)

    def _path(self, key: str, *, meta: bool = False) -> Path:
        validate_key(key)
        base = self._root / _META if meta else self._root
        path = (base / key).resolve()
        if not path.is_relative_to(base.resolve() if meta else self._root):
            raise InvalidKeyError("key escapes the store root")
        return path

    def head(self, key: str) -> ObjectInfo:
        path = self._path(key)
        try:
            info = path.lstat()
            content_type = self._path(key, meta=True).read_text(encoding="utf-8")
        except FileNotFoundError as e:
            raise ObjectNotFoundError(key) from e
        except OSError as e:
            raise StoreUnavailableError("local store") from e
        modified = datetime.fromtimestamp(int(info.st_mtime), UTC)
        return ObjectInfo(info.st_size, content_type, modified)

    def open(self, key: str) -> BinaryIO:
        path = self._path(key)
        try:
            fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW)
        except FileNotFoundError as e:
            raise ObjectNotFoundError(key) from e
        except OSError as e:
            raise StoreUnavailableError("local store") from e
        return io.open(fd, "rb")  # noqa: UP020 - wraps a descriptor opened with O_NOFOLLOW

    def get(self, key: str, max_bytes: int) -> bytes:
        with self.open(key) as stream:
            data = stream.read(max_bytes + 1)
        if len(data) > max_bytes:
            raise StoreUnavailableError("object larger than the read limit")
        return data

    def put(self, key: str, data: bytes, content_type: str) -> None:
        try:
            os.replace(self._temporary(self._path(key), data), self._path(key))
            self._put_content_type(key, content_type)
        except OSError as e:
            raise StoreUnavailableError("local store") from e

    def put_new(self, key: str, data: bytes, content_type: str) -> None:
        path = self._path(key)
        try:
            temp = self._temporary(path, data)
            try:
                os.link(temp, path)  # atomic: fails if the key is taken
            finally:
                temp.unlink()
            self._put_content_type(key, content_type)
        except FileExistsError as e:
            raise ObjectExistsError(key) from e
        except OSError as e:
            raise StoreUnavailableError("local store") from e

    def _put_content_type(self, key: str, content_type: str) -> None:
        meta = self._path(key, meta=True)
        os.replace(self._temporary(meta, content_type.encode("utf-8")), meta)

    @staticmethod
    def _temporary(target: Path, payload: bytes) -> Path:
        target.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
        temp = target.with_name(f".{target.name}.{uuid4().hex}")
        fd = os.open(temp, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW, 0o600)
        with io.open(fd, "wb") as out:  # noqa: UP020 - descriptor opened above
            out.write(payload)
        return temp

    def delete(self, key: str) -> None:
        for path in (self._path(key), self._path(key, meta=True)):
            try:
                path.unlink(missing_ok=True)
            except OSError as e:
                raise StoreUnavailableError("local store") from e

    def discard_unfinished(self) -> int:
        """Removes the temporary files of writes that a stopped program did not finish. Only at
        start-up, before anything is written."""
        unfinished = [name for name in self.all_files() if Path(name).name.startswith(".")]
        for name in unfinished:
            (self._root / name).unlink(missing_ok=True)
        return len(unfinished)

    def keys(self) -> list[str]:
        """Every stored key (tests and the leftover check)."""
        found: list[str] = []
        for directory, dirnames, filenames in os.walk(self._root):
            if Path(directory) == self._root:
                dirnames[:] = [d for d in dirnames if d != _META]
            for name in filenames:
                found.append(str((Path(directory) / name).relative_to(self._root)))
        return sorted(found)

    def all_files(self) -> list[str]:
        """Every file under the root, sidecars and temporary files included (leftover checks)."""
        return sorted(
            str((Path(directory) / name).relative_to(self._root))
            for directory, _dirs, filenames in os.walk(self._root)
            for name in filenames
        )


class LocalStageQueue:
    """In-process FIFO queue per stage, with a dead-letter list."""

    def __init__(self) -> None:
        self._queues: dict[Stage, deque[Message]] = {stage: deque() for stage in Stage}
        self.dead_letters: list[tuple[Stage, Message, str]] = []
        self._lock = threading.Lock()

    def send(self, stage: Stage, message: Message) -> None:
        with self._lock:
            self._queues[stage].append(message)

    def receive(self, stage: Stage) -> Message | None:
        with self._lock:
            return self._queues[stage].popleft() if self._queues[stage] else None

    def dead_letter(self, stage: Stage, message: Message, reason: str) -> None:
        with self._lock:
            self.dead_letters.append((stage, message, reason))


# ---------- In-memory Core intake ----------

_CLASSIFICATIONS = frozenset({"public", "internal", "confidential", "restricted"})
_STEPS = frozenset({"parse", "ocr", "redact", "normalize", "chunk", "embed"})
_TERMINAL = frozenset({"accepted", "rejected", "failed"})
_ORDER = ("created", "received", "scanned", "parsed")  # the stages before an outcome
# When each identity may report "failed": from, until, and until when it could not hand over.
_FAILS_AT = {
    "scanner": ("created", "received", "scanned"),
    "parser": ("scanned", "scanned", "parsed"),
    "dlp": ("parsed", "parsed", None),
}

# The plan's identity table, plus what each stage must report on its own path (see the 1.5c
# report): scanner -> received, scanned, failed; parser -> parsed, rejected(parse), failed;
# dlp -> accepted, rejected(dlp), failed.
IDENTITY_METHODS: dict[str, frozenset[str]] = {
    "scanner": frozenset({"received", "scanned", "failed"}),
    "parser": frozenset({"parsed", "rejected", "failed"}),
    "dlp": frozenset({"accepted", "rejected", "failed"}),
}
IDENTITY_REJECT_STAGE: dict[str, RejectionStage] = {
    "parser": RejectionStage.PARSE,
    "dlp": RejectionStage.DLP,
}


@dataclass
class UploadRecord:
    upload_id: UUID
    tenant_id: UUID
    object_key: str
    content_type: str
    size_bytes: int
    stage: str = "created"
    received_sha256: str | None = None
    received_size: int | None = None
    scanner_version: str | None = None
    parser_version: str | None = None
    intermediate_sha256: str | None = None
    rejection_stage: str | None = None
    rejection_reason: str | None = None
    original_sha256: str | None = None
    failure_reason: str | None = None
    cleaned: Cleaned | None = None
    evidence_id: UUID | None = None
    # The sweep, in hours on InMemoryCoreIntake.hours.
    created_at: float = 0.0
    handed_out_at: float | None = None
    objects_deleted: bool = False


@dataclass
class IntakeCall:
    identity: str
    method: str
    upload_id: UUID
    arguments: dict[str, object] = field(default_factory=dict)


class InMemoryCoreIntake:
    """Core's intake state machine in memory. Use :meth:`as_identity` for a stage's view."""

    def __init__(self, ruleset_version: str) -> None:
        self._ruleset_version = ruleset_version
        self.uploads: dict[UUID, UploadRecord] = {}
        self.drafts: set[str] = set()  # hashes of the files of drafts, as Core knows them
        self.calls: list[IntakeCall] = []
        self.unavailable_calls = 0  # the next N calls fail as if Core were unreachable
        self.hours = 0.0  # the clock of the sweep; tests move it
        self._lock = threading.Lock()

    def register(
        self, tenant_id: UUID, content_type: str, size_bytes: int, upload_id: UUID | None = None
    ) -> UploadRecord:
        """Creates an upload as Core's createUpload does; the key is ``<tenant>/<upload>/<uuid>``."""
        upload = upload_id or uuid4()
        record = UploadRecord(upload, tenant_id, f"{tenant_id}/{upload}/{uuid4()}", content_type, size_bytes)
        record.created_at = self.hours
        self.uploads[upload] = record
        return record

    def as_identity(self, identity: str) -> _IdentityView:
        if identity not in IDENTITY_METHODS:
            raise ValueError("unknown identity")
        return _IdentityView(self, identity)

    def stage_intakes(self) -> StageIntakes:
        return StageIntakes(self.as_identity("scanner"), self.as_identity("parser"), self.as_identity("dlp"))

    # ---------- Transitions (IntakeSteps semantics) ----------

    def _enter(
        self, identity: str, method: str, upload_id: UUID, arguments: dict[str, object]
    ) -> UploadRecord:
        self._available()
        self.calls.append(IntakeCall(identity, method, upload_id, arguments))
        if method not in IDENTITY_METHODS[identity]:
            raise IntakeRefusedError("PIPELINE_IDENTITY_NOT_PERMITTED")
        record = self.uploads.get(upload_id)
        if record is None:
            raise IntakeRefusedError("UNKNOWN_UPLOAD")
        return record

    def received(self, identity: str, upload_id: UUID, sha256: str, size_bytes: int) -> IntakeResult:
        with self._lock:
            u = self._enter(identity, "received", upload_id, {"sha256": sha256, "sizeBytes": size_bytes})
            _require(bool(SHA256.match(sha256)) and size_bytes >= 1, "INVALID_INPUT")
            if _reached(u, "received"):
                _require(sha256 == u.received_sha256 and size_bytes == u.received_size, "CONFLICTING_OUTCOME")
                return IntakeResult(u.stage, False)
            _stage(u, "created")
            _require(size_bytes <= u.size_bytes, "SIZE_EXCEEDS_DECLARED")
            u.stage, u.received_sha256, u.received_size = "received", sha256, size_bytes
            return IntakeResult("received", True)

    def scanned(
        self, identity: str, upload_id: UUID, scanner_version: str, verdict: Verdict, reason: str | None
    ) -> IntakeResult:
        with self._lock:
            args: dict[str, object] = {
                "scannerVersion": scanner_version,
                "verdict": verdict,
                "reason": reason,
            }
            u = self._enter(identity, "scanned", upload_id, args)
            _require(bool(TOOL_VERSION.match(scanner_version)), "INVALID_INPUT")
            if verdict is Verdict.CLEAN:
                _require(reason is None, "INVALID_INPUT")
                if _reached(u, "scanned"):
                    return IntakeResult(u.stage, False)
                if u.rejection_stage == "scan" and u.rejection_reason == "is_a_draft":
                    return IntakeResult(u.stage, False)
                _require(u.rejection_stage != "scan", "CONFLICTING_OUTCOME")
                _stage(u, "received")
                if u.received_sha256 in self.drafts:
                    u.stage, u.rejection_stage, u.rejection_reason = "rejected", "scan", "is_a_draft"
                    u.scanner_version = scanner_version
                    return IntakeResult("rejected", True)
                u.stage, u.scanner_version = "scanned", scanner_version
                return IntakeResult("scanned", True)
            _require(reason is not None and bool(REASON.match(reason)), "INVALID_INPUT")
            if u.stage == "rejected" and u.rejection_stage == "scan":
                _require(
                    scanner_version == u.scanner_version and reason == u.rejection_reason,
                    "CONFLICTING_OUTCOME",
                )
                return IntakeResult(u.stage, False)
            _stage(u, "received")
            u.stage, u.scanner_version, u.rejection_stage = "rejected", scanner_version, "scan"
            u.rejection_reason, u.original_sha256 = reason, u.received_sha256
            return IntakeResult("rejected", True)

    def parsed(
        self,
        identity: str,
        upload_id: UUID,
        parser_version: str,
        intermediate_sha256: str,
        original_sha256: str,
    ) -> IntakeResult:
        with self._lock:
            args: dict[str, object] = {
                "parserVersion": parser_version,
                "intermediateSha256": intermediate_sha256,
                "originalSha256": original_sha256,
            }
            u = self._enter(identity, "parsed", upload_id, args)
            _require(bool(TOOL_VERSION.match(parser_version)), "INVALID_INPUT")
            _require(
                all(isinstance(h, str) and SHA256.match(h) for h in (intermediate_sha256, original_sha256)),
                "INVALID_INPUT",
            )
            if _reached(u, "parsed"):
                _require(
                    parser_version == u.parser_version
                    and intermediate_sha256 == u.intermediate_sha256
                    and original_sha256 == u.received_sha256,
                    "CONFLICTING_OUTCOME",
                )
                return IntakeResult(u.stage, False)
            _stage(u, "scanned")
            _require(original_sha256 == u.received_sha256, "ORIGINAL_HASH_MISMATCH")
            u.stage, u.parser_version, u.intermediate_sha256 = "parsed", parser_version, intermediate_sha256
            return IntakeResult("parsed", True)

    def accepted(self, identity: str, upload_id: UUID, cleaned: Cleaned) -> IntakeResult:
        with self._lock:
            u = self._enter(identity, "accepted", upload_id, {"cleaned": cleaned})
            self._validate(u, cleaned)
            if u.stage == "accepted":
                if u.cleaned is not None and cleaned.object_key != u.cleaned.object_key:
                    _require(_same_content(cleaned, u.cleaned), "CONFLICTING_OUTCOME")
                    raise IntakeRefusedError("ALREADY_ACCEPTED")
                _require(cleaned == u.cleaned, "CONFLICTING_OUTCOME")
                return IntakeResult(u.stage, False, u.evidence_id)
            _stage(u, "parsed")
            _require(cleaned.original_sha256 == u.received_sha256, "ORIGINAL_HASH_MISMATCH")
            # The DLP input must be the intermediate object the parser reported.
            _require(cleaned.input_sha256 == u.intermediate_sha256, "INPUT_HASH_MISMATCH")
            u.stage, u.cleaned, u.evidence_id = "accepted", cleaned, uuid4()
            return IntakeResult("accepted", True, u.evidence_id)

    def rejected(
        self,
        identity: str,
        upload_id: UUID,
        stage: RejectionStage,
        reason: str,
        original_sha256: str | None,
    ) -> IntakeResult:
        with self._lock:
            args: dict[str, object] = {"stage": stage, "reason": reason, "originalSha256": original_sha256}
            u = self._enter(identity, "rejected", upload_id, args)
            _require(IDENTITY_REJECT_STAGE.get(identity) is stage, "PIPELINE_IDENTITY_NOT_PERMITTED")
            _require(bool(REASON.match(reason)), "INVALID_INPUT")
            # Required (INTERNAL_PIPELINE_CONTRACT.md): the original as scanned.
            _require(original_sha256 is not None and bool(SHA256.match(original_sha256)), "INVALID_INPUT")
            sha = original_sha256 or u.received_sha256
            if u.stage == "rejected":
                _require(
                    u.rejection_stage == stage.value
                    and u.rejection_reason == reason
                    and u.original_sha256 == sha,
                    "CONFLICTING_OUTCOME",
                )
                return IntakeResult(u.stage, False)
            _stage(u, {"scan": "received", "parse": "scanned", "dlp": "parsed"}[stage.value])
            _require(original_sha256 == u.received_sha256, "ORIGINAL_HASH_MISMATCH")
            u.stage, u.rejection_stage, u.rejection_reason, u.original_sha256 = (
                "rejected",
                stage.value,
                reason,
                sha,
            )
            return IntakeResult("rejected", True)

    def failed(self, identity: str, upload_id: UUID, reason: str, *, handover: bool = False) -> IntakeResult:
        with self._lock:
            u = self._enter(identity, "failed", upload_id, {"reason": reason, "handover": handover})
            _require(bool(REASON.match(reason)), "INVALID_INPUT")
            first, last, handed = _FAILS_AT[identity]
            if handover:
                _require(handed is not None, "INVALID_INPUT")
                last = handed or last
            if u.stage == "failed":
                _require(reason == u.failure_reason, "CONFLICTING_OUTCOME")
                return IntakeResult(u.stage, False)
            if u.stage in _TERMINAL:
                raise IntakeRefusedError("UPLOAD_TERMINAL")
            _require(_reached(u, first), "STAGE_ORDER")
            _require(_ORDER.index(u.stage) <= _ORDER.index(last), "STAGE_PASSED")
            u.stage, u.failure_reason = "failed", reason
            return IntakeResult("failed", True)

    # ---------- The sweep (V25 semantics) ----------

    def expire(self) -> list[UUID]:
        """Core's scheduled job: fails uploads without an outcome 12 hours after their creation."""
        with self._lock:
            overdue = [
                u for u in self.uploads.values() if u.stage in _ORDER and self.hours - u.created_at >= 12
            ]
            for u in overdue:
                u.failure_reason = "not_received_in_time" if u.stage == "created" else "not_finished_in_time"
                u.stage = "failed"
            return [u.upload_id for u in overdue]

    def due(self, limit: int) -> list[DueUpload]:
        with self._lock:
            self._available()
            due = [
                u
                for u in self.uploads.values()
                if u.stage in _TERMINAL
                and not u.objects_deleted
                and self.hours - u.created_at >= 13
                and (u.handed_out_at is None or self.hours - u.handed_out_at >= 1 / 6)
            ]
            due.sort(key=lambda u: (u.handed_out_at is not None, u.handed_out_at or 0.0, u.created_at))
            for u in due[:limit]:
                u.handed_out_at = self.hours
            return [DueUpload(u.upload_id, u.object_key) for u in due[:limit]]

    def cleaned(self, upload_id: UUID) -> bool:
        with self._lock:
            self._available()
            u = self.uploads.get(upload_id)
            if u is None:
                raise IntakeRefusedError("UNKNOWN_UPLOAD")
            _require(u.handed_out_at is not None, "CLEANUP_NOT_CLAIMED")
            changed, u.objects_deleted = not u.objects_deleted, True
            return changed

    def _available(self) -> None:
        if self.unavailable_calls > 0:
            self.unavailable_calls -= 1
            raise IntakeUnavailableError("core unavailable (simulated)")

    def _validate(self, u: UploadRecord, c: Cleaned) -> None:
        _require(c.ruleset_version == self._ruleset_version, "DLP_RULESET_MISMATCH")
        _require(
            c.original_sha256 is not None
            and bool(SHA256.match(c.original_sha256))
            and c.input_sha256 is not None
            and bool(SHA256.match(c.input_sha256)),
            "INVALID_INPUT",
        )
        prefix = f"{u.tenant_id}/{u.upload_id}/"
        leaf = c.object_key[len(prefix) :]
        _require(
            c.object_key != u.object_key
            and c.object_key.startswith(prefix)
            and re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._-]{0,127}", leaf) is not None,
            "INVALID_OBJECT_KEY",
        )
        _require(bool(SHA256.match(c.integrity_sha256)), "INVALID_INPUT")
        _require(c.classification in _CLASSIFICATIONS, "INVALID_INPUT")
        _require(all(REASON.match(cat) for cat in c.categories) and len(c.categories) <= 32, "INVALID_INPUT")
        clean = c.dlp_outcome is DlpOutcome.CLEAN
        _require(
            (c.redaction_count == 0 and not c.categories)
            if clean
            else (c.redaction_count >= 1 and bool(c.categories)),
            "INVALID_INPUT",
        )
        _require(
            len(c.transformations) <= 32
            and all(
                t.step in _STEPS and TOOL_VERSION.match(t.tool) and TOOL_VERSION.match(t.version)
                for t in c.transformations
            ),
            "INVALID_INPUT",
        )

    def accepted_uploads(self) -> list[UUID]:
        return [c.upload_id for c in self.calls if c.method == "accepted"]

    def describe(self, upload_id: UUID) -> str:
        u = self.uploads[upload_id]
        return json.dumps({"stage": u.stage, "rejection": u.rejection_stage, "reason": u.rejection_reason})


def _require(condition: bool, code: str) -> None:
    if not condition:
        raise IntakeRefusedError(code)


def _reached(u: UploadRecord, stage: str) -> bool:
    """The upload has no outcome yet and is at ``stage`` or further on."""
    return u.stage in _ORDER and _ORDER.index(u.stage) >= _ORDER.index(stage)


def _stage(u: UploadRecord, expected: str) -> None:
    """Callers answer matching repeats first: a report for an upload further on contradicts it."""
    if u.stage != expected:
        _require(u.stage not in _TERMINAL, "UPLOAD_TERMINAL")
        raise IntakeRefusedError("CONFLICTING_OUTCOME" if _reached(u, expected) else "STAGE_ORDER")


def _same_content(a: Cleaned, b: Cleaned) -> bool:
    """Equal except for the object key and the times at which the stages ran."""

    def comparable(c: Cleaned) -> Cleaned:
        steps = tuple(replace(t, at=datetime.min) for t in c.transformations)
        return replace(c, object_key="", transformations=steps)

    return comparable(a) == comparable(b)


class _IdentityView:
    """One stage identity's view of :class:`InMemoryCoreIntake` (a ``CoreIntake``)."""

    def __init__(self, core: InMemoryCoreIntake, identity: str) -> None:
        self._core = core
        self._identity = identity

    def received(self, upload_id: UUID, sha256: str, size_bytes: int) -> IntakeResult:
        return self._core.received(self._identity, upload_id, sha256, size_bytes)

    def scanned(
        self, upload_id: UUID, scanner_version: str, verdict: Verdict, reason: str | None
    ) -> IntakeResult:
        return self._core.scanned(self._identity, upload_id, scanner_version, verdict, reason)

    def parsed(
        self, upload_id: UUID, parser_version: str, intermediate_sha256: str, original_sha256: str
    ) -> IntakeResult:
        return self._core.parsed(
            self._identity, upload_id, parser_version, intermediate_sha256, original_sha256
        )

    def accepted(self, upload_id: UUID, cleaned: Cleaned) -> IntakeResult:
        return self._core.accepted(self._identity, upload_id, cleaned)

    def rejected(
        self, upload_id: UUID, stage: RejectionStage, reason: str, original_sha256: str | None
    ) -> IntakeResult:
        return self._core.rejected(self._identity, upload_id, stage, reason, original_sha256)

    def failed(self, upload_id: UUID, reason: str, *, handover: bool = False) -> IntakeResult:
        return self._core.failed(self._identity, upload_id, reason, handover=handover)
