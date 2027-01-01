"""Pipeline stages: scan -> parse -> dlp (ADR-0010; LLD section 8.1; FR-ING-04/05/09).

Each stage is a function from a message to effects: object-store reads and writes, one Core
intake identity, and a message to the next stage. A message carries only the upload id and the
Core-generated quarantine key ``<tenant>/<upload>/<uuid>``; its upload segment must equal the
upload id. The tenant segment only names storage keys: Core re-derives the tenant from its own
upload row and refuses an evidence key outside ``<tenant>/<upload>/``.

Every stage retries transient failures (``retries`` times, exponential backoff), then reports
``failed``. Every terminal outcome (accepted, rejected, failed) deletes the quarantine and
intermediate objects, so a rejected original leaves no copy (FR-ING-09, locally).
"""

from __future__ import annotations

import hashlib
import logging
import re
import time
from collections import OrderedDict
from collections.abc import Callable, Iterator
from dataclasses import dataclass, field, replace
from datetime import UTC, datetime
from pathlib import Path
from typing import Any, BinaryIO, Literal, Protocol, cast
from uuid import UUID, uuid4

from psc_dlp import DlpResult, Ruleset, load, scan_seams, scan_structured, scan_text

from psc_evidence.pipeline import drafts, scans
from psc_evidence.pipeline import limits as codes
from psc_evidence.pipeline.clamav import ScanTooLargeError
from psc_evidence.pipeline.limits import SCAN_MAX_BYTES, ParserLimits
from psc_evidence.pipeline.local import validate_key
from psc_evidence.pipeline.ocr import OCR_TOOL, OcrConfig, Tesseract
from psc_evidence.pipeline.parser import (
    PARSER_TOOL,
    PARSER_TOOL_VERSION,
    PARSER_VERSION,
    ParseRejectedError,
    SandboxResult,
    dumps,
    envelope,
    kind_of,
    loads,
    run_sandboxed,
    sweep_workdirs,
    validate_document,
)
from psc_evidence.pipeline.ports import (
    SHA256,
    Cleaned,
    CoreIntake,
    DlpOutcome,
    IntakeRefusedError,
    IntakeResult,
    IntakeUnavailableError,
    InvalidKeyError,
    Message,
    ObjectExistsError,
    ObjectInfo,
    ObjectNotFoundError,
    ObjectStore,
    Parsed,
    ParseJob,
    ParserRunner,
    ParserTaskFailedError,
    ParserUnavailableError,
    ParseStoppedError,
    RejectionStage,
    Scanner,
    ScanResult,
    ScanVerdict,
    Stage,
    StageIntakes,
    StageQueue,
    Transformation,
    TransientError,
    Verdict,
    machine_code,
)

_LOG = logging.getLogger(__name__)
_FORWARDED_MEMORY = 100_000
_HASH_CHUNK = 1024 * 1024
TEXT_CHUNK_CHARS = 4_000_000  # below the DLP engine's 5,000,000-character unit limit
CLASSIFICATION = "restricted"
DLP_TOOL = "psc-dlp"
# Refusals after which Core will not take a "failed" report for this upload from this identity.
_NO_FAILED_REPORT = frozenset({"UNKNOWN_UPLOAD", "UPLOAD_TERMINAL", "PIPELINE_IDENTITY_NOT_PERMITTED"})
# Core refuses the worker itself, for example its revoked certificate. That says nothing of the upload.
_WORKER_REFUSED = frozenset(
    {"PIPELINE_UNAUTHENTICATED", "PIPELINE_FORBIDDEN", "PIPELINE_IDENTITY_NOT_PERMITTED"}
)
# Refusals after which the message is dropped and the upload is not failed: it has its outcome
# already, or the report contradicts what Core recorded (see _replayed).
_REPLAY = frozenset({"STAGE_ORDER", "UPLOAD_TERMINAL", "CONFLICTING_OUTCOME", "ALREADY_ACCEPTED"})
_SETTLED = frozenset({"UPLOAD_TERMINAL", "ALREADY_ACCEPTED"})
# Refusals that mean that a stage worked on other bytes than the one before it.
_MISMATCH = frozenset({"ORIGINAL_HASH_MISMATCH", "INPUT_HASH_MISMATCH"})
# The upload's stage in Core right after this stage's report.
_REPORTED = {Stage.SCAN: "scanned", Stage.PARSE: "parsed"}

Status = Literal["forwarded", "accepted", "rejected", "failed", "dropped"]


class DlpPort(Protocol):
    @property
    def ruleset_version(self) -> str: ...

    def scan_text(self, text: str) -> DlpResult: ...

    def scan_structured(self, value: object) -> DlpResult: ...

    def scan_seams(self, parts: list[str], separator: str = "\n") -> DlpResult: ...


class EngineDlp:
    """The 1.5a DLP engine with its packaged rule set."""

    def __init__(self, ruleset: Ruleset | None = None) -> None:
        self._ruleset = ruleset or load()

    @property
    def ruleset_version(self) -> str:
        return self._ruleset.version

    def scan_text(self, text: str) -> DlpResult:
        return scan_text(text, ruleset=self._ruleset)

    def scan_structured(self, value: object) -> DlpResult:
        return scan_structured(value, ruleset=self._ruleset)

    def scan_seams(self, parts: list[str], separator: str = "\n") -> DlpResult:
        return scan_seams(parts, separator=separator, ruleset=self._ruleset)


ParseFunction = Callable[[bytes, str, ParserLimits], SandboxResult]


@dataclass(frozen=True, slots=True)
class PipelineConfig:
    scan_max_bytes: int = SCAN_MAX_BYTES
    parser_limits: ParserLimits = field(default_factory=ParserLimits)
    retries: int = 3
    backoff_seconds: float = 0.5
    backoff_max_seconds: float = 8.0
    # Replaces the parser child's interpreter and module (tests only; see run_sandboxed).
    parser_command: tuple[str, ...] | None = None
    # Parent of the parser work directories (default: parser.default_work_root).
    work_root: Path | None = None
    # Parser work directories older than this are removed at
    # start-up; default twice the parser wall-clock limit.
    sweep_after_seconds: float | None = None
    # The pinned Tesseract for images the parser exports (OCR runs in this process, after the
    # parser child exits). No usable binary: documents that need OCR are ocr_unavailable.
    ocr: OcrConfig = field(default_factory=OcrConfig)
    # The queue delivers a message again if the stage raises (SQS). A stage that cannot reach Core then
    # keeps the upload for the next delivery instead of giving it up.
    redelivers: bool = False


@dataclass
class Pipeline:
    quarantine: ObjectStore
    intermediate: ObjectStore
    evidence: ObjectStore
    queue: StageQueue
    scanner: Scanner
    intakes: StageIntakes
    dlp: DlpPort = field(default_factory=EngineDlp)
    config: PipelineConfig = field(default_factory=PipelineConfig)
    sleep: Callable[[float], None] = time.sleep
    clock: Callable[[], datetime] = lambda: datetime.now(UTC).replace(microsecond=0)
    # None: a child process of this worker, for development and tests (_LocalParser).
    parser: ParserRunner | None = None
    # (stage, upload) pairs this worker has forwarded, oldest first (bounded). A fresh worker
    # (after a crash) starts empty, so a redelivered message is forwarded again.
    _forwarded: OrderedDict[tuple[Stage, UUID], None] = field(
        default_factory=OrderedDict, init=False, repr=False
    )
    _ocr: Tesseract | None = field(default=None, init=False, repr=False)

    def ocr_engine(self) -> Tesseract:
        if self._ocr is None:
            self._ocr = Tesseract(self.config.ocr)
        return self._ocr

    def already_forwarded(self, stage: Stage, upload_id: UUID) -> bool:
        return (stage, upload_id) in self._forwarded

    def mark_forwarded(self, stage: Stage, upload_id: UUID) -> None:
        self._forwarded[(stage, upload_id)] = None
        while len(self._forwarded) > _FORWARDED_MEMORY:
            self._forwarded.popitem(last=False)

    def parse_content(self, data: bytes, content_type: str) -> SandboxResult:
        return run_sandboxed(
            data,
            content_type,
            self.config.parser_limits,
            command=self.config.parser_command,
            work_root=self.config.work_root,
            ocr=self.ocr_engine(),
        )

    def startup(self, now: float | None = None) -> int:
        """Removes this worker's old parser work directories after a crash or kill; returns how many.
        Stored objects are left alone, because a queued message may still need them: the sweeper
        deletes them once the upload has its outcome (:mod:`psc_evidence.pipeline.sweep`)."""
        version = self.ocr_engine().version()  # checked once, at start-up
        if version is None:
            _LOG.warning("no usable Tesseract 5: uploads that need OCR will be rejected (ocr_unavailable)")
        else:
            _LOG.info("OCR: tesseract %s", version)
        older = self.config.sweep_after_seconds
        if older is None:
            older = 2 * self.config.parser_limits.wall_seconds
        return sweep_workdirs(self.config.work_root, older, now)


@dataclass(frozen=True, slots=True)
class StageOutcome:
    stage: Stage
    upload_id: UUID
    status: Status
    reason: str | None = None


@dataclass(frozen=True, slots=True)
class _Upload:
    upload_id: UUID
    tenant: str
    quarantine_key: str
    intermediate_key: str | None
    sha256: str | None
    intermediate_sha256: str | None

    @property
    def prefix(self) -> str:
        return f"{self.tenant}/{self.upload_id}/"

    def message(
        self,
        intermediate_key: str | None = None,
        sha256: str | None = None,
        intermediate_sha256: str | None = None,
    ) -> Message:
        return Message(
            self.upload_id,
            self.quarantine_key,
            intermediate_key or self.intermediate_key,
            sha256 or self.sha256,
            intermediate_sha256 or self.intermediate_sha256,
        )

    def require_scanned(self, sha256: str) -> None:
        """The bytes read now are the bytes the scanner saw (TOCTOU, review H1)."""
        if self.sha256 is None or sha256 != self.sha256:
            raise _FailedError(codes.OBJECT_CHANGED)


# Parser output has one of these names, so that the sweeper can delete it without listing the bucket
# (ADR-0010 amendment 10). One is taken per run that has not cleaned up after itself.
INTERMEDIATE_LEAVES = tuple(f"parsed-{n:02d}" for n in range(1, 17))


def _upload(message: Message) -> _Upload:
    """The message's upload, if its key is the Core shape ``<tenant uuid>/<upload id>/<leaf>``
    and any intermediate key lies under the same ``<tenant>/<upload>/`` prefix."""
    key = validate_key(message.quarantine_key)
    parts = key.split("/")
    if len(parts) != 3 or parts[1] != str(message.upload_id) or str(UUID(parts[0])) != parts[0]:
        raise InvalidKeyError("quarantine key does not match the upload")
    for digest in (message.sha256, message.intermediate_sha256):
        if digest is not None and not SHA256.match(digest):
            raise InvalidKeyError("invalid sha256 in message")
    upload = _Upload(
        message.upload_id,
        parts[0],
        key,
        message.intermediate_key,
        message.sha256,
        message.intermediate_sha256,
    )
    if message.intermediate_key is not None:
        leaf = validate_key(message.intermediate_key).removeprefix(upload.prefix)
        if leaf == message.intermediate_key or leaf not in INTERMEDIATE_LEAVES:
            raise InvalidKeyError("intermediate key does not match the upload")
    return upload


def transient_keys(upload_id: UUID, quarantine_key: str) -> tuple[str, list[str]]:
    """The upload's original and every key its parser output can have; :class:`InvalidKeyError` (or
    ValueError) if the key is not this upload's."""
    u = _upload(Message(upload_id, quarantine_key))
    return u.quarantine_key, [u.prefix + leaf for leaf in INTERMEDIATE_LEAVES]


def message_for(quarantine_key: str) -> Message:
    """The scan message for an object in the quarantine bucket; :class:`InvalidKeyError` or ValueError
    if the key does not have Core's shape."""
    parts = validate_key(quarantine_key).split("/")
    if len(parts) != 3:
        raise InvalidKeyError("quarantine key does not name an upload")
    message = Message(UUID(parts[1]), quarantine_key)
    _upload(message)
    return message


def tenant_of(message: Message) -> str:
    """The tenant in the message's checked key; raises like :func:`message_for`."""
    return _upload(message).tenant


class KeepMessageError(Exception):
    """Core knows nothing of the failure, and nothing was deleted: the message must stay queued."""


# ---------- Stage entry points ----------


def submit(p: Pipeline, upload_id: UUID, quarantine_key: str) -> None:
    """The quarantine object exists (on AWS S3 sends the event itself): start the scan stage."""
    p.queue.send(Stage.SCAN, Message(upload_id, quarantine_key))


def scan(p: Pipeline, message: Message) -> StageOutcome:
    return _run(p, Stage.SCAN, message, p.intakes.scanner, _scan_body)


def parse(p: Pipeline, message: Message) -> StageOutcome:
    return _run(p, Stage.PARSE, message, p.intakes.parser, _parse_body)


def dlp(p: Pipeline, message: Message) -> StageOutcome:
    if message.intermediate_key is None:  # malformed: never fail an upload on its account
        p.queue.dead_letter(Stage.DLP, message, "invalid_message")
        return StageOutcome(Stage.DLP, message.upload_id, "dropped", "invalid_message")
    return _run(p, Stage.DLP, message, p.intakes.dlp, _dlp_body)


STAGES: dict[Stage, Callable[[Pipeline, Message], StageOutcome]] = {
    Stage.SCAN: scan,
    Stage.PARSE: parse,
    Stage.DLP: dlp,
}


class ReceivingQueue(StageQueue, Protocol):
    def receive(self, stage: Stage) -> Message | None: ...


def run_until_idle(p: Pipeline, max_messages: int = 100_000) -> list[StageOutcome]:
    """Drains the local queues in stage order (the local runner; for SQS see ``aws_sqs.Consumer``)."""
    queue = cast(ReceivingQueue, p.queue)
    outcomes: list[StageOutcome] = []
    while len(outcomes) < max_messages:
        for stage in Stage:
            message = queue.receive(stage)
            if message is not None:
                outcomes.append(STAGES[stage](p, message))
                break
        else:
            return outcomes
    raise RuntimeError("message budget exhausted")


# ---------- Stage bodies ----------


class _HashingReader:
    """Hashes exactly the bytes handed to the scanner (one pass: no second read to swap)."""

    def __init__(self, stream: BinaryIO) -> None:
        self._stream = stream
        self._digest = hashlib.sha256()
        self.size = 0

    def read(self, size: int = -1, /) -> bytes:
        chunk = self._stream.read(size)
        self._digest.update(chunk)
        self.size += len(chunk)
        return chunk

    def drain(self, cap: int) -> int:
        """Reads (and hashes) the rest, stopping once ``size`` passes ``cap``; returns how many
        bytes were left unread by the scanner."""
        left = 0
        while self.size <= cap and (chunk := self.read(_HASH_CHUNK)):
            left += len(chunk)
        return left

    def hexdigest(self) -> str:
        return self._digest.hexdigest()


def _scan_reason(result: ScanResult) -> str:
    if result.verdict is ScanVerdict.INFECTED:
        detail = result.detail or ""
        if detail.startswith("Heuristics.Limits.Exceeded"):
            return codes.SCAN_LIMIT_EXCEEDED
        if detail.startswith("Heuristics.Encrypted"):
            return codes.ENCRYPTED_CONTENT
        if detail.startswith("Heuristics."):
            return codes.SCAN_HEURISTIC
        return codes.MALWARE_DETECTED
    return codes.SCAN_ERROR


def _scan_body(p: Pipeline, u: _Upload, intake: CoreIntake, cleanup: _Cleanup) -> StageOutcome:
    info = p.quarantine.head(u.quarantine_key)
    version = p.scanner.version()
    reason: str | None = None
    cap = p.config.scan_max_bytes
    if info.size > cap:
        # Over the pipeline's capacity: refused without reading (or hashing) the object. This is a
        # processing limit, not a content verdict, so it is reported as failed(too_large).
        raise _FailedError(codes.TOO_LARGE)
    with p.quarantine.open(u.quarantine_key) as stream:
        reader = _HashingReader(stream)
        try:
            result = p.scanner.scan(reader, cap)
        except ScanTooLargeError:
            raise _FailedError(codes.TOO_LARGE) from None  # the object grew past the cap
        if result.verdict is not ScanVerdict.CLEAN:
            reason = _scan_reason(result)
            _LOG.warning("upload %s rejected at scan: %s (%s)", u.upload_id, reason, result.detail)
        if reader.drain(cap) and reason is None:
            reason = codes.SCAN_ERROR  # "clean" without having seen every byte is not clean
        if reader.size > cap:
            raise _FailedError(codes.TOO_LARGE)
    sha256, size = reader.hexdigest(), reader.size
    # A repeated message with the same bytes is a no-op in Core, however far the upload is. Other
    # bytes than the first time are refused and dead-lettered.
    intake.received(u.upload_id, sha256, size)
    if reason is not None:
        intake.scanned(u.upload_id, version, Verdict.REJECTED, reason)
        _delete_upload_objects(p, Stage.SCAN, u)
        return StageOutcome(Stage.SCAN, u.upload_id, "rejected", reason)
    scanned = cleanup.report(lambda: intake.scanned(u.upload_id, version, Verdict.CLEAN, None))
    if scanned.stage == "rejected":
        # Clean, but Core knows these bytes as a draft of the platform; or a repeated message for an
        # upload that was rejected later on. Either way no copy stays.
        _delete_upload_objects(p, Stage.SCAN, u)
        if scanned.changed:
            return StageOutcome(Stage.SCAN, u.upload_id, "rejected", codes.IS_A_DRAFT)
        return StageOutcome(Stage.SCAN, u.upload_id, "dropped", "duplicate")
    return _forward(p, Stage.SCAN, Stage.PARSE, u, scanned, u.message(sha256=sha256), cleanup)


def _forward(
    p: Pipeline,
    stage: Stage,
    target: Stage,
    u: _Upload,
    result: IntakeResult,
    message: Message,
    cleanup: _Cleanup,
    discard: Callable[[], None] | None = None,
) -> StageOutcome:
    """Sends the next stage's message once Core holds this stage's report.

    * A retry after this point resends only the message (``cleanup.retry_with``): the intake call
      is not repeated and nothing handed to the next stage is deleted before the send succeeded.
    * If Core already had this report and the upload is further on, the message is a duplicate and
      is dropped quietly. If the upload is still at this stage's result, it is forwarded unless
      this worker already did so: a worker may have died between the intake call and the send, and
      the upload must progress. A duplicate sent on that way ends quietly at the next stage.
    """
    further_on = result.stage != _REPORTED[stage]
    if further_on or (not result.changed and p.already_forwarded(stage, u.upload_id)):
        if discard is not None:
            best_effort(discard)
        return StageOutcome(stage, u.upload_id, "dropped", "duplicate")

    def send() -> StageOutcome:
        p.queue.send(target, message)
        p.mark_forwarded(stage, u.upload_id)
        return StageOutcome(stage, u.upload_id, "forwarded")

    cleanup.undo.clear()  # the next stage's input now belongs to the upload, not this attempt
    if discard is not None:
        cleanup.on_terminal(discard)
    cleanup.retry_with = send
    cleanup.handover = result.changed
    cleanup.unsent = message
    return send()


def _parse_body(p: Pipeline, u: _Upload, intake: CoreIntake, cleanup: _Cleanup) -> StageOutcome:
    info = p.quarantine.head(u.quarantine_key)
    sha256 = u.sha256
    if sha256 is None:
        raise _FailedError(codes.OBJECT_CHANGED)
    refused = _refused_unread(info, p.config.parser_limits)
    if refused is not None:
        u.require_scanned(_digest(p.quarantine, u.quarantine_key)[0])
        result = Parsed(reason=refused)
    else:
        names = tuple(u.prefix + leaf for leaf in INTERMEDIATE_LEAVES)
        try:
            result = (p.parser or _LocalParser(p)).parse(
                ParseJob(u.quarantine_key, info.content_type, sha256, names)
            )
        except ParseStoppedError as e:
            raise _FailedError(e.reason) from None
    intermediate_key, intermediate_sha256 = result.key, result.sha256

    # A retry from here on repeats only the report: parsing again would cost another task.
    def reject(reason: str) -> StageOutcome:
        intake.rejected(u.upload_id, RejectionStage.PARSE, reason, sha256)
        _delete_upload_objects(p, Stage.PARSE, u)
        return StageOutcome(Stage.PARSE, u.upload_id, "rejected", reason)

    def deliver() -> StageOutcome:
        parsed = cleanup.report(
            lambda: intake.parsed(u.upload_id, PARSER_VERSION, intermediate_sha256, sha256)
        )
        return _forward(
            p,
            Stage.PARSE,
            Stage.DLP,
            u,
            parsed,
            u.message(intermediate_key, intermediate_sha256=intermediate_sha256),
            cleanup,
            discard=lambda: p.intermediate.delete(intermediate_key),
        )

    if result.reason is not None:
        reason = result.reason
        cleanup.retry_with = lambda: reject(reason)
    else:
        cleanup.on_error(lambda: p.intermediate.delete(intermediate_key))
        cleanup.retry_with = deliver
    return cleanup.retry_with()


def _refused_unread(info: ObjectInfo, limits: ParserLimits) -> str | None:
    if info.size > limits.max_input_bytes:
        return codes.TOO_LARGE
    try:
        kind_of(info.content_type)
    except ParseRejectedError as e:
        return e.reason
    return None


class _LocalParser:
    """Parses in a child process of this worker. On AWS every file has its own isolated task instead
    (:mod:`psc_evidence.pipeline.aws_parser`)."""

    def __init__(self, p: Pipeline) -> None:
        self._p = p

    def parse(self, job: ParseJob) -> Parsed:
        p = self._p
        data = p.quarantine.get(job.quarantine_key, p.config.parser_limits.max_input_bytes)
        if hashlib.sha256(data).hexdigest() != job.sha256:
            raise ParseStoppedError(codes.OBJECT_CHANGED)
        result = p.parse_content(data, job.content_type)
        if result.output is None:
            return Parsed(reason=result.reason or codes.PARSE_OUTPUT_INVALID)
        output = envelope(result.output, result.ocr_version)
        # Under the first free name, so a repeated parse message never overwrites another run's object.
        # A write that reported an error may have succeeded; its name then stays taken until the sweep.
        # Residual: ADR-0010 amendment 10 (a repeated delete).
        for key in job.output_keys:
            try:
                p.intermediate.put_new(key, output, "application/json")
            except ObjectExistsError:
                continue
            return Parsed(key, hashlib.sha256(output).hexdigest())
        raise ParseStoppedError(codes.OUTPUT_NAMES_TAKEN)


@dataclass
class _DlpVerdict:
    reason: str | None = None
    document: dict[str, Any] | None = None
    categories: set[str] = field(default_factory=set)
    redactions: int = 0


def _dlp_body(p: Pipeline, u: _Upload, intake: CoreIntake, cleanup: _Cleanup) -> StageOutcome:
    if u.intermediate_key is None:
        raise _FailedError(codes.DLP_INPUT_INVALID)
    info = p.intermediate.head(u.intermediate_key)
    raw = p.intermediate.get(u.intermediate_key, p.config.parser_limits.output_cap + 4096)
    # Bind the DLP input to the parser's output: hash what was read, not what the message says.
    # Core checks the same hash against the parser's report (inputSha256, INPUT_HASH_MISMATCH).
    input_sha256 = hashlib.sha256(raw).hexdigest()
    if u.intermediate_sha256 is None or input_sha256 != u.intermediate_sha256:
        raise _FailedError(codes.OBJECT_CHANGED)
    parsed_at = info.modified or p.clock()
    try:
        envelope = loads(raw)
        if not isinstance(envelope, dict) or set(envelope) - {"ocr"} != {"document", "parserVersion"}:
            raise TypeError("envelope")
        ocr_version = _ocr_version(envelope.get("ocr"))
        document = validate_document(envelope["document"], p.config.parser_limits.max_units)
    except (ValueError, KeyError, TypeError, RecursionError):
        raise _FailedError(codes.DLP_INPUT_INVALID) from None
    # The scanner's hash, checked by the parse stage against the bytes it parsed. This stage has no
    # access to the original (ADR-0010 amendment 6); Core compares the hash with the one it
    # recorded on receipt (ORIGINAL_HASH_MISMATCH), so a forged message is refused there.
    original_sha256 = u.sha256
    if original_sha256 is None:
        raise _FailedError(codes.OBJECT_CHANGED)
    verdict = _apply_dlp(p.dlp, document)
    if verdict.reason == codes.DLP_OUT_OF_MEMORY:
        raise MemoryError  # not a verdict on the content
    if verdict.reason is None and verdict.document is not None and drafts.is_labelled(document):
        # Here every text is there, also what OCR read, for uploaded and for collected files.
        verdict = _DlpVerdict(reason=codes.IS_A_DRAFT)
    if verdict.reason is not None or verdict.document is None:
        reason = verdict.reason or codes.DLP_INPUT_INVALID
        intake.rejected(u.upload_id, RejectionStage.DLP, reason, original_sha256)
        _delete_upload_objects(p, Stage.DLP, u)
        return StageOutcome(Stage.DLP, u.upload_id, "rejected", reason)

    cleaned_bytes = _canonical(verdict.document)
    redacted = verdict.redactions > 0
    transformations = [Transformation("parse", PARSER_TOOL, PARSER_TOOL_VERSION, parsed_at)]
    if ocr_version is not None:
        transformations.append(Transformation("ocr", OCR_TOOL, ocr_version, parsed_at))
    scan_reports = tuple(scans.reports(verdict.document))
    if scan_reports:  # only the findings were kept
        transformations.append(Transformation("normalize", PARSER_TOOL, PARSER_TOOL_VERSION, parsed_at))
    if redacted:
        transformations.append(Transformation("redact", DLP_TOOL, p.dlp.ruleset_version, p.clock()))
    report = Cleaned(
        object_key="",  # set once the object is stored
        integrity_sha256=hashlib.sha256(cleaned_bytes).hexdigest(),
        classification=CLASSIFICATION,
        dlp_outcome=DlpOutcome.REDACTED if redacted else DlpOutcome.CLEAN,
        ruleset_version=p.dlp.ruleset_version,
        redaction_count=verdict.redactions,
        categories=tuple(sorted(verdict.categories)),
        transformations=tuple(transformations),
        original_sha256=original_sha256,
        input_sha256=input_sha256,
        scan_reports=scan_reports,
    )
    stored: Cleaned | None = None
    unanswered = False

    def store() -> Cleaned:
        # A new key per attempt: the bucket refuses a second write to a key, and a write that
        # reported an error may still have succeeded. Core knows none of these keys yet.
        key = f"{u.prefix}{uuid4()}"
        try:
            p.evidence.put(key, cleaned_bytes, "application/json")
        except Exception:
            _drop_evidence(p, u, key)
            raise
        cleanup.evidence_key = key
        return replace(report, object_key=key)

    def deliver() -> StageOutcome:
        nonlocal stored, unanswered
        if stored is None:
            stored = store()
        # From here a retry repeats this very report, so one that reached Core before its answer
        # was lost is replayed as a no-op.
        key = stored.object_key
        try:
            intake.accepted(u.upload_id, stored)
        except IntakeUnavailableError:
            unanswered = True
            raise
        except IntakeRefusedError as e:
            # Not recorded: remove our copy. After an unanswered attempt Core may have recorded it
            # all the same; then only UPLOAD_TERMINAL (rejected or failed) and ALREADY_ACCEPTED (the
            # same content under another key) prove otherwise.
            if not unanswered or e.code in _SETTLED:
                cleanup.evidence_key = None
                stored, unanswered = None, False  # a retry must not report the deleted object
                _drop_evidence(p, u, key)
            elif e.code in _REPLAY:
                # Not passed to _fail, which would report the undecided object.
                _undecided_evidence(p, u, key)
            raise
        cleanup.evidence_key = None
        _delete_upload_objects(p, Stage.DLP, u)
        return StageOutcome(Stage.DLP, u.upload_id, "accepted")

    cleanup.retry_with = deliver
    return deliver()


_OCR_VERSION = re.compile(r"^5\.\d{1,3}\.\d{1,3}$")


def _ocr_version(value: object) -> str | None:
    """The Tesseract version from the envelope's optional ``ocr`` member; ValueError if bad."""
    if value is None:
        return None
    if not isinstance(value, dict) or set(value) != {"tool", "version"} or value["tool"] != OCR_TOOL:
        raise ValueError("ocr")
    version = value["version"]
    if not isinstance(version, str) or not _OCR_VERSION.match(version):
        raise ValueError("ocr version")
    return version


def _apply_dlp(engine: DlpPort, document: dict[str, Any]) -> _DlpVerdict:
    """Each unit on its own (text in line-aligned chunks), then the seams: where chunks of one
    unit meet (contiguous text) and where text units meet (pages, annotations, OCR units, read
    with a "\n" between them), so a value split across them is redacted on each side (1.5d)."""
    verdict = _DlpVerdict()
    units: list[dict[str, Any]] = []
    for unit in document["units"]:
        name = unit["name"]
        if name:
            result = engine.scan_text(name)
            if not _absorb(verdict, result):
                return verdict
            name = str(result.content)
        content: object
        if unit["format"] == "text":
            parts: list[str] = []
            try:
                chunks = list(_chunks(unit["content"]))
            except _LineTooLongError:
                return _DlpVerdict(reason=codes.DLP_LINE_TOO_LONG)
            for chunk in chunks:
                result = engine.scan_text(chunk)
                if not _absorb(verdict, result):
                    return verdict
                parts.append(str(result.content))
            if len(parts) > 1:
                # The chunk cut: the last SEAM_CHARS characters of one chunk read with the first of
                # the next (an overlap); values already inside one chunk are not counted twice.
                result = engine.scan_seams(parts, "")
                if not _absorb(verdict, result):
                    return verdict
                parts = [str(part) for part in _seam_content(result, parts)]
            content = "".join(parts)
        else:
            result = engine.scan_structured(unit["content"])
            if not _absorb(verdict, result):
                return verdict
            content = result.content
        units.append({"name": name, "format": unit["format"], "content": content})
    for order in _seam_orders(document["units"]):
        texts = [str(units[i]["content"]) for i in order]
        result = engine.scan_seams(texts)
        if not _absorb(verdict, result):
            return verdict
        for i, text in zip(order, _seam_content(result, texts), strict=True):
            units[i]["content"] = text
    verdict.document = {"format": document["format"], "units": units}
    return verdict


def _seam_content(result: DlpResult, parts: list[str]) -> list[str]:
    content = result.content
    if result.outcome == "clean":
        return parts
    if not isinstance(content, tuple) or len(content) != len(parts):
        raise TypeError("seam result")
    return [str(part) for part in content]


# A page body unit: "page-N" (text layer) or "ocr:page-N" / "ocr:page-N#k" (a scanned page),
# optionally inside a container ("bundle.zip/report.pdf/page-3").
_PAGE_BODY = re.compile(
    r"^(?:ocr:)?(?P<prefix>(?:[^\n]{0,4096}/)?)page-(?P<page>[0-9]{1,9})(?:#(?P<image>[0-9]{1,9}))?$"
)


def _seam_orders(units: list[dict[str, Any]]) -> list[list[int]]:
    """The orders in which text units meet: document order (pages, annotations, other units,
    then OCR units, as the parser lists them) and, when it differs, page order (each page's text
    layer or scanned images, page after page), so page N and page N+1 always meet."""
    text = [i for i, unit in enumerate(units) if unit["format"] == "text"]
    orders = [text] if len(text) > 1 else []
    keyed: list[tuple[str, int, int, int, int]] = []
    for i in text:
        match = _PAGE_BODY.match(units[i]["name"])
        if match is not None:
            ocr = int(units[i]["name"].startswith("ocr:"))
            image = int(match["image"] or 0)
            keyed.append((match["prefix"], int(match["page"]), ocr, image, i))
    pages = [key[-1] for key in sorted(keyed)]
    pairs = {(a, b) for a, b in zip(text, text[1:], strict=False)}
    if len(pages) > 1 and any((a, b) not in pairs for a, b in zip(pages, pages[1:], strict=False)):
        orders.append(pages)
    return orders


def _absorb(verdict: _DlpVerdict, result: DlpResult) -> bool:
    if result.outcome == "rejected":
        verdict.reason = machine_code(result.reason or "rejected", "dlp_")
        return False
    if result.outcome == "redacted":
        verdict.redactions += len(result.findings)
        verdict.categories.update(result.categories)
    return True


class _LineTooLongError(Exception):
    pass


def _chunks(text: str, size: int = TEXT_CHUNK_CHARS) -> Iterator[str]:
    """``text`` in line-aligned pieces of at most ``size`` characters (no value is cut)."""
    position = 0
    while len(text) - position > size:
        cut = text.rfind("\n", position, position + size)
        if cut < 0:
            raise _LineTooLongError
        yield text[position : cut + 1]
        position = cut + 1
    if position < len(text) or not text:
        yield text[position:]


# ---------- Retries, failures and cleanup ----------


class _FailedError(Exception):
    """A processing failure that retrying will not fix."""

    def __init__(self, reason: str) -> None:
        super().__init__(reason)
        self.reason = reason


@dataclass
class _Cleanup:
    undo: list[Callable[[], None]] = field(default_factory=list)
    evidence_key: str | None = None  # an evidence object Core may or may not have recorded
    retry_with: Callable[[], StageOutcome] | None = None
    # Objects to delete only on a terminal failure (e.g. an intermediate handed to the next stage
    # whose message could never be sent).
    terminal: list[Callable[[], None]] = field(default_factory=list)
    # Set once Core holds this stage's report and only the next stage's message is left to send:
    # whether this run's own report changed Core. If not, another run may have sent the message.
    handover: bool | None = None
    unsent: Message | None = None  # that message
    unanswered: bool = False  # Core may hold this run's report although no answer came

    def on_error(self, action: Callable[[], None]) -> None:
        self.undo.append(action)

    def on_terminal(self, action: Callable[[], None]) -> None:
        self.terminal.append(action)

    def report(self, call: Callable[[], IntakeResult]) -> IntakeResult:
        try:
            return call()
        except IntakeUnavailableError:
            self.unanswered = True
            raise

    def run(self) -> None:
        for action in reversed(self.undo):
            best_effort(action)
        self.undo.clear()


Body = Callable[[Pipeline, _Upload, CoreIntake, _Cleanup], StageOutcome]
# A hostile file can make each of its tasks last until its links end, and the worker waits for it.
PARSER_TASK_TRIES = 2


def _run(p: Pipeline, stage: Stage, message: Message, intake: CoreIntake, body: Body) -> StageOutcome:
    try:
        u = _upload(message)
    except (InvalidKeyError, ValueError):
        p.queue.dead_letter(stage, message, "invalid_message")
        return StageOutcome(stage, message.upload_id, "dropped", "invalid_message")
    cleanup = _Cleanup()
    last = codes.INTERNAL_ERROR
    failed_tasks = 0
    for attempt in range(p.config.retries + 1):
        try:
            if cleanup.retry_with is not None:
                return cleanup.retry_with()
            return body(p, u, intake, cleanup)
        except TransientError as e:
            last = e.reason
            failed_tasks += isinstance(e, ParserTaskFailedError)
            final = attempt == p.config.retries or failed_tasks == PARSER_TASK_TRIES
            if final or cleanup.retry_with is None:
                cleanup.run()  # else the next try still needs what this one stored
            if final:
                if isinstance(e, ParserUnavailableError) and p.config.redelivers:
                    raise KeepMessageError(last) from None  # says nothing of the file
                break
            p.sleep(min(p.config.backoff_seconds * 2**attempt, p.config.backoff_max_seconds))
        except IntakeRefusedError as e:
            cleanup.run()
            reason = machine_code(e.code, "refused_")
            if e.code in _REPLAY:
                return _replayed(p, stage, u, reason, settled=e.code in _SETTLED)
            return _fail(p, stage, u, intake, reason, cleanup, refused=e.code)
        except ObjectNotFoundError:
            cleanup.run()
            return _fail(p, stage, u, intake, codes.OBJECT_MISSING, cleanup, by_chance=True)
        except _FailedError as e:
            cleanup.run()
            return _fail(p, stage, u, intake, e.reason, cleanup)
        except MemoryError:
            last = codes.OUT_OF_MEMORY
            break  # reported below: until this block ends, the error holds the document in memory
        except Exception as e:  # noqa: BLE001 - fail closed; never log content
            cleanup.run()
            _LOG.error("stage %s: upload %s failed (%s)", stage.value, u.upload_id, type(e).__name__)
            return _fail(p, stage, u, intake, codes.INTERNAL_ERROR, cleanup)
    if last == codes.OUT_OF_MEMORY:
        cleanup.retry_with = None
        cleanup.run()
        _LOG.error("ALERT stage %s: upload %s needs more memory than there is", stage.value, u.upload_id)
    return _fail(p, stage, u, intake, last, cleanup, by_chance=True)


def _fail(
    p: Pipeline,
    stage: Stage,
    u: _Upload,
    intake: CoreIntake,
    reason: str,
    cleanup: _Cleanup,
    refused: str | None = None,
    *,
    by_chance: bool = False,
) -> StageOutcome:
    """Terminal failure: report ``failed`` (bounded retries), delete the upload's objects. If the
    upload has moved on or has its outcome, this was a repeated message, and nothing failed. That
    is quiet only if the failure says nothing about the content (``by_chance``: something was down,
    or the object is gone already) or Core refused and audited the report itself (``refused``) for
    another reason than a hash that does not match.
    Anything else, such as a changed file, contradicts the first run and alerts an operator.
    :class:`KeepMessageError` if Core cannot be told, or refuses this worker, and the queue delivers again."""
    quiet = by_chance or (refused is not None and refused not in _MISMATCH)
    if cleanup.handover is False:
        # Another run may have sent the next message, so the upload may be fine: an operator decides.
        return _replayed(p, stage, u, reason, settled=False, message=cleanup.unsent)
    reported = False
    answer: str | None = None
    if refused not in _NO_FAILED_REPORT:
        for attempt in range(p.config.retries + 1):
            try:
                intake.failed(u.upload_id, reason, handover=cleanup.handover is True)
                reported = True
                break
            except IntakeUnavailableError:
                if attempt < p.config.retries:
                    p.sleep(min(p.config.backoff_seconds * 2**attempt, p.config.backoff_max_seconds))
            except IntakeRefusedError as e:
                answer = e.code
                break
    untold = answer is None and not reported and refused not in _NO_FAILED_REPORT
    if p.config.redelivers and (untold or answer in _WORKER_REFUSED or refused in _WORKER_REFUSED):
        if cleanup.evidence_key is not None:
            _undecided_evidence(p, u, cleanup.evidence_key)
        raise KeepMessageError(reason)
    if answer == "STAGE_ORDER" and cleanup.evidence_key is not None:
        _drop_evidence(p, u, cleanup.evidence_key)  # certainly not recorded
    # Passed after an unanswered report: probably by this very run, and then nobody has sent the
    # next message.
    if answer == "STAGE_ORDER" or (answer == "STAGE_PASSED" and (cleanup.unanswered or not quiet)):
        return _replayed(p, stage, u, reason, settled=False)
    if answer == "STAGE_PASSED":
        # The upload's objects belong to the stage that has it now.
        _LOG.info("stage %s: upload %s repeat dropped: %s", stage.value, u.upload_id, reason)
        return StageOutcome(stage, u.upload_id, "dropped", "duplicate")
    # Core answers "failed" with CONFLICTING_OUTCOME only for an upload that failed for another reason.
    if answer in ("UPLOAD_TERMINAL", "CONFLICTING_OUTCOME") and cleanup.evidence_key is None:
        for action in cleanup.terminal:
            best_effort(action)
        if not quiet:
            _delete_upload_objects(p, stage, u)
            return _replayed(p, stage, u, reason, settled=False)
        return _replayed(p, stage, u, machine_code(answer, "refused_"), settled=True)
    if cleanup.evidence_key is not None:
        if reported:
            _drop_evidence(p, u, cleanup.evidence_key)
        else:
            # Core may have recorded the evidence before the response was lost: keep the object
            # and leave the decision to an operator.
            _undecided_evidence(p, u, cleanup.evidence_key)
    if not reported:
        p.queue.dead_letter(stage, u.message(), reason)
    for action in cleanup.terminal:
        best_effort(action)
    _delete_upload_objects(p, stage, u)
    _LOG.warning("stage %s: upload %s failed: %s", stage.value, u.upload_id, reason)
    return StageOutcome(stage, u.upload_id, "failed", reason)


def _drop_evidence(p: Pipeline, u: _Upload, key: str) -> None:
    """Deletes an evidence object that Core has not recorded."""
    if not best_effort(lambda: p.evidence.delete(key)):
        # First the log: if the queue is down as well, nothing else would name the object.
        _LOG.error("ALERT upload %s: unrecorded evidence object %s remains", u.upload_id, key)
        p.queue.dead_letter(Stage.DLP, u.message(), "cleanup_failed")


def _undecided_evidence(p: Pipeline, u: _Upload, key: str) -> None:
    _LOG.error("ALERT upload %s: Core may or may not have recorded %s", u.upload_id, key)
    p.queue.dead_letter(Stage.DLP, u.message(), "accepted_ambiguous")


def _replayed(
    p: Pipeline,
    stage: Stage,
    u: _Upload,
    reason: str,
    *,
    settled: bool,
    message: Message | None = None,
) -> StageOutcome:
    """The message is dropped without failing the upload. If the upload is settled (it has its
    outcome), quietly, and no quarantine copy stays. Anything else is not assumed to be a harmless
    repeat, because Core answers those as no-ops: it is dead-lettered and alerted for an operator
    (review M1), and nothing is cleaned up from here."""
    if settled:
        _delete_upload_objects(p, stage, u)
        _LOG.info("stage %s: upload %s message dropped: %s", stage.value, u.upload_id, reason)
    else:
        p.queue.dead_letter(stage, message or u.message(), reason)
        _LOG.error("ALERT stage %s: upload %s needs an operator: %s", stage.value, u.upload_id, reason)
    return StageOutcome(stage, u.upload_id, "dropped", reason)


def _delete_upload_objects(p: Pipeline, stage: Stage, u: _Upload) -> None:
    """Terminal outcome: no quarantine or intermediate copy remains."""
    ok = best_effort(lambda: p.quarantine.delete(u.quarantine_key))
    if u.intermediate_key is not None:
        key = u.intermediate_key
        ok = best_effort(lambda: p.intermediate.delete(key)) and ok
    if not ok:
        p.queue.dead_letter(stage, u.message(), "cleanup_failed")


def best_effort(action: Callable[[], None], attempts: int = 3) -> bool:
    for _ in range(attempts):
        try:
            action()
            return True
        except (TransientError, OSError):
            continue
    return False


# ---------- Helpers ----------


def _digest(store: ObjectStore, key: str) -> tuple[str, int]:
    digest = hashlib.sha256()
    size = 0
    with store.open(key) as stream:
        while chunk := stream.read(_HASH_CHUNK):
            digest.update(chunk)
            size += len(chunk)
    return digest.hexdigest(), size


def _canonical(value: object) -> bytes:
    return dumps(value)
