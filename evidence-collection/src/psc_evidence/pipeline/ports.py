"""Ports of the evidence pipeline (ADR-0010; increment 1.5c-1).

Local implementations live in :mod:`psc_evidence.pipeline.local`, those for AWS in ``aws_s3``,
``aws_sqs`` and ``aws_parser`` (one isolated task per file). Nothing here carries a tenant: the tenant is
derived from the Core-generated quarantine key, and Core re-derives it from its own record.
"""

from __future__ import annotations

import re
from collections.abc import Sequence
from dataclasses import dataclass, field
from datetime import datetime
from enum import StrEnum
from typing import Any, BinaryIO, Protocol
from uuid import UUID

# Machine reason codes, as Core validates them (IntakeSteps.REASON).
REASON = re.compile(r"^[a-z][a-z0-9_]{0,63}$")
SHA256 = re.compile(r"^[a-f0-9]{64}\Z")  # not $, which allows a line break after it
TOOL_VERSION = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._+:-]{0,63}$")


class TransientError(Exception):
    """A dependency is unavailable; the stage may be retried. ``reason`` is a machine code."""

    reason = "dependency_unavailable"


class StoreUnavailableError(TransientError):
    reason = "storage_unavailable"


class ScannerUnavailableError(TransientError):
    reason = "scanner_unavailable"


class IntakeUnavailableError(TransientError):
    reason = "intake_unavailable"


class QueueUnavailableError(TransientError):
    reason = "queue_unavailable"


class ParserUnavailableError(TransientError):
    """No parser task could run. Nothing is known about the file."""

    reason = "parser_unavailable"


class ParserTaskFailedError(TransientError):
    """A parser task ended without a usable result: the file's fault, or the platform's."""

    reason = "parser_task_failed"


class ParseStoppedError(Exception):
    """Parsing cannot go on and trying again will not help. ``reason`` is a machine code."""

    def __init__(self, reason: str) -> None:
        super().__init__(reason)
        self.reason = reason


class ObjectNotFoundError(Exception):
    """The object does not exist (terminal for the stage)."""


class ObjectExistsError(Exception):
    """A create-only write found an object under that key; nothing was written."""


class InvalidKeyError(ValueError):
    """An object key outside the allowed shape (path traversal, absolute, too long...)."""


class IntakeRefusedError(Exception):
    """Core refused the call (a stable code such as ``STAGE_ORDER``); never retried."""

    def __init__(self, code: str) -> None:
        super().__init__(code)
        self.code = code


# ---------- Object storage ----------


@dataclass(frozen=True, slots=True)
class ObjectInfo:
    size: int
    content_type: str
    modified: datetime | None = None  # last write (S3 LastModified; file mtime locally)


class ObjectStore(Protocol):
    """Get, put and delete by key. Keys are ``segment(/segment)*``; segments never start with '.'."""

    def head(self, key: str) -> ObjectInfo: ...

    def open(self, key: str) -> BinaryIO: ...

    def get(self, key: str, max_bytes: int) -> bytes: ...

    def put(self, key: str, data: bytes, content_type: str) -> None:
        """For a key nobody uses yet; S3 refuses to replace an object."""
        ...

    def put_new(self, key: str, data: bytes, content_type: str) -> None:
        """Create-only (S3: ``If-None-Match: *``): :class:`ObjectExistsError` if the key is taken."""
        ...

    def delete(self, key: str) -> None: ...


# ---------- Queues ----------


class Stage(StrEnum):
    SCAN = "scan"
    PARSE = "parse"
    DLP = "dlp"


@dataclass(frozen=True, slots=True)
class Message:
    """A stage message: the upload id, object keys and the SHA-256 of the bytes the scanner saw;
    never a tenant. The scan stage sets ``sha256`` (one pass: hashed while streamed to clamd);
    the parse stage refuses an object whose bytes no longer match it (``object_changed``), and the
    DLP stage, which never reads the original, passes it on for Core to compare. The
    intermediate key is set by the parse stage for the DLP stage."""

    upload_id: UUID
    quarantine_key: str
    intermediate_key: str | None = None
    sha256: str | None = None
    # SHA-256 of the intermediate object the parse stage wrote (and reported to Core).
    intermediate_sha256: str | None = None


class StageQueue(Protocol):
    """What a stage may do. Receiving is the runner's job: ``run_until_idle`` or ``aws_sqs.Consumer``."""

    def send(self, stage: Stage, message: Message) -> None: ...

    def dead_letter(self, stage: Stage, message: Message, reason: str) -> None: ...


# ---------- Malware scanner ----------


class ScanVerdict(StrEnum):
    CLEAN = "clean"
    INFECTED = "infected"
    ERROR = "error"


@dataclass(frozen=True, slots=True)
class ScanResult:
    verdict: ScanVerdict
    # Signature name for INFECTED, scanner error text for ERROR; never sent to Core.
    detail: str | None = None


class Readable(Protocol):
    def read(self, size: int = -1, /) -> bytes: ...


class Scanner(Protocol):
    def version(self) -> str: ...

    def scan(self, stream: Readable, max_bytes: int) -> ScanResult: ...


# ---------- Parser ----------


@dataclass(frozen=True, slots=True)
class ParseJob:
    quarantine_key: str
    content_type: str
    sha256: str  # of the bytes the scanner saw; other bytes are not parsed
    output_keys: tuple[str, ...]  # the names the output may have, in the order to try


@dataclass(frozen=True, slots=True)
class Parsed:
    """The stored output and its hash, or the reason why the file is rejected."""

    key: str = ""
    sha256: str = ""
    reason: str | None = None


class ParserRunner(Protocol):
    def parse(self, job: ParseJob) -> Parsed:
        """Parses the upload and stores the output under a free name. Raises :class:`TransientError` or
        :class:`ParseStoppedError`; then no output of this run is left that it knows of."""
        ...


# ---------- Core intake (mirrors com.psc.core.evidence.EvidenceIntake) ----------


class Verdict(StrEnum):
    CLEAN = "clean"
    REJECTED = "rejected"


class RejectionStage(StrEnum):
    SCAN = "scan"
    PARSE = "parse"
    DLP = "dlp"


class DlpOutcome(StrEnum):
    CLEAN = "clean"
    REDACTED = "redacted"


@dataclass(frozen=True, slots=True)
class Transformation:
    step: str
    tool: str
    version: str
    at: datetime


@dataclass(frozen=True, slots=True)
class Cleaned:
    object_key: str
    integrity_sha256: str
    classification: str
    dlp_outcome: DlpOutcome
    ruleset_version: str
    redaction_count: int
    categories: tuple[str, ...] = ()
    transformations: tuple[Transformation, ...] = field(default=())
    # SHA-256 of the original as scanned (wire: originalSha256); Core compares it with the hash
    # recorded on receipt (ORIGINAL_HASH_MISMATCH).
    original_sha256: str | None = None
    # SHA-256 of the intermediate bytes the DLP stage read (wire: inputSha256); Core compares it
    # with the intermediateSha256 reported by parsed (INPUT_HASH_MISMATCH).
    input_sha256: str | None = None
    # Findings of scanner reports in the file, read from the cleaned document (scans.reports).
    scan_reports: tuple[dict[str, Any], ...] = ()


@dataclass(frozen=True, slots=True)
class IntakeResult:
    stage: str
    changed: bool
    evidence_id: UUID | None = None


class CoreIntake(Protocol):
    """Core's pipeline intake, as one stage identity sees it. Raises :class:`IntakeRefusedError`
    for a refusal and :class:`IntakeUnavailableError` when Core cannot be reached."""

    def received(self, upload_id: UUID, sha256: str, size_bytes: int) -> IntakeResult: ...

    def scanned(
        self, upload_id: UUID, scanner_version: str, verdict: Verdict, reason: str | None
    ) -> IntakeResult: ...

    def parsed(
        self, upload_id: UUID, parser_version: str, intermediate_sha256: str, original_sha256: str
    ) -> IntakeResult: ...

    def accepted(self, upload_id: UUID, cleaned: Cleaned) -> IntakeResult: ...

    def rejected(
        self, upload_id: UUID, stage: RejectionStage, reason: str, original_sha256: str | None
    ) -> IntakeResult: ...

    def failed(self, upload_id: UUID, reason: str, *, handover: bool = False) -> IntakeResult:
        """``handover``: this stage has reported its result but could not send the next message."""
        ...


@dataclass(frozen=True, slots=True)
class StageIntakes:
    """One intake client per stage identity (mTLS client certificate per stage)."""

    scanner: CoreIntake
    parser: CoreIntake
    dlp: CoreIntake


# ---------- The sweeper's view of Core (ADR-0010 amendment 10) ----------


@dataclass(frozen=True, slots=True)
class DueUpload:
    """A finished upload whose original and parser output are due for deletion."""

    upload_id: UUID
    object_key: str


class CoreCleanups(Protocol):
    """Raises like :class:`CoreIntake`."""

    def due(self, limit: int) -> list[DueUpload]: ...

    def cleaned(self, upload_id: UUID) -> bool:
        """Everything is deleted; False if Core already knew."""
        ...


def machine_code(text: str, prefix: str = "") -> str:
    """``text`` as a reason code (``[a-z][a-z0-9_]{0,63}``); never empty."""
    slug = re.sub(r"[^a-z0-9]+", "_", text.lower()).strip("_")
    code = f"{prefix}{slug}"[:64].rstrip("_") or "unspecified"
    if not code[0].isalpha():
        code = ("r" + code)[:64]
    return code


__all__: Sequence[str] = (
    "REASON",
    "SHA256",
    "TOOL_VERSION",
    "Cleaned",
    "CoreCleanups",
    "CoreIntake",
    "DlpOutcome",
    "DueUpload",
    "IntakeRefusedError",
    "IntakeResult",
    "IntakeUnavailableError",
    "InvalidKeyError",
    "Message",
    "ObjectExistsError",
    "ObjectInfo",
    "ObjectNotFoundError",
    "ObjectStore",
    "ParseJob",
    "ParseStoppedError",
    "Parsed",
    "ParserRunner",
    "ParserTaskFailedError",
    "ParserUnavailableError",
    "QueueUnavailableError",
    "Readable",
    "RejectionStage",
    "ScanResult",
    "ScanVerdict",
    "Scanner",
    "ScannerUnavailableError",
    "Stage",
    "StageIntakes",
    "StageQueue",
    "StoreUnavailableError",
    "Transformation",
    "TransientError",
    "Verdict",
    "machine_code",
)
