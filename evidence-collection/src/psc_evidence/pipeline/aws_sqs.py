"""SQS implementation of the stage queues (ADR-0010 amendments 8 and 11, LLD section 8.1).

* The scan queue carries S3's own events; only the object key is taken from them. An event names the
  uploader's IP address, so it is never logged or passed on.
* A message is deleted only after its stage has returned. If the stage raises, SQS delivers it again and
  after the third delivery moves it to the dead-letter queue.
* While a stage works, a timer keeps the message hidden from other workers.
"""

from __future__ import annotations

import json
import logging
import threading
import time
from collections.abc import Callable, Mapping
from dataclasses import dataclass
from typing import Any
from urllib.parse import unquote_plus
from uuid import UUID

from botocore.exceptions import ClientError

from psc_evidence.pipeline.aws_s3 import aws_client
from psc_evidence.pipeline.ports import (
    SHA256,
    InvalidKeyError,
    Message,
    QueueUnavailableError,
    Stage,
)
from psc_evidence.pipeline.stages import STAGES, Pipeline, StageOutcome, message_for, tenant_of

_LOG = logging.getLogger(__name__)
_WAIT_SECONDS = 20
_MAX_FIELD = 1024
PLATFORM = "platform"
_RETRY_SECONDS = 5.0
# Outcomes that point at the platform, whoever's upload it was.
_PLATFORM = frozenset(
    {"dependency_unavailable", "storage_unavailable", "scanner_unavailable", "queue_unavailable",
     "parser_unavailable", "intake_unavailable", "refused_dlp_ruleset_mismatch", "refused_invalid_request",
     "refused_invalid_input",
     "object_missing"}  # a repeat that finds nothing is "dropped", not "failed"
)  # fmt: skip
# These may be the platform's fault, or that of one file or tenant.
_UNCLEAR = frozenset(
    {
        "internal_error",
        "out_of_memory",
        "scan_error",
        "parser_task_failed",
        "tenant_key_missing",
        "refused_unknown_upload",
    }
)

# The wire names of each stage's message, all required (LLD section 8.1).
_FIELDS = {
    Stage.PARSE: ("uploadId", "quarantineKey", "sha256"),
    Stage.DLP: ("uploadId", "quarantineKey", "intermediateKey", "sha256", "intermediateSha256"),
}


@dataclass(frozen=True, slots=True)
class Lease:
    """How long a received message stays hidden, and until when that is extended."""

    seconds: int
    longest: int


# ``seconds`` as in infrastructure/modules/sqs. ``longest`` covers every try of a stage; SQS ends at 12 h.
LEASES = {Stage.SCAN: Lease(300, 3600), Stage.PARSE: Lease(900, 7200), Stage.DLP: Lease(300, 3600)}


class UnreadableMessageError(Exception):
    """The message is not what the queue carries. ``reason`` is a machine code."""

    def __init__(self, reason: str) -> None:
        super().__init__(reason)
        self.reason = reason


def timer_client(region: str, emulator: str | None = None) -> Any:
    """For keeping messages hidden: fails fast, so that there is time to try again."""
    return aws_client("sqs", region, attempts=1, timeout=5, emulator=emulator)


def sqs_client(region: str, emulator: str | None = None) -> Any:
    # A repeated send makes a duplicate, which every stage handles (amendment 9).
    return aws_client("sqs", region, attempts=3, emulator=emulator)


class SqsStageQueue:
    """``StageQueue`` for one stage's role. ``urls``: ``parse``, ``dlp`` and ``<stage>-dead``, as far as
    this role may send to them."""

    def __init__(self, client: Any, urls: Mapping[str, str]) -> None:
        self._client = client
        self._urls = dict(urls)

    def send(self, stage: Stage, message: Message) -> None:
        if stage is Stage.SCAN:
            raise ValueError("only S3 sends to the scan queue")
        body = {name: value for name, value in _wire(message).items() if name in _FIELDS[stage]}
        if None in body.values():
            raise ValueError("incomplete message")
        # The group is what SQS shares the queue out by; the tenant comes from the checked key.
        self._send(stage.value, body, MessageGroupId=tenant_of(message))

    def dead_letter(self, stage: Stage, message: Message, reason: str) -> None:
        body = {name: value for name, value in _wire(message).items() if value is not None}
        self._send(f"{stage.value}-dead", body | {"reason": reason})

    def dead_letter_unreadable(self, stage: Stage, reason: str) -> None:
        """Nothing of the message itself is kept: nobody knows what it holds."""
        self._send(f"{stage.value}-dead", {"reason": reason})

    def _send(self, name: str, body: Mapping[str, str | None], **options: str) -> None:
        text = json.dumps(body, separators=(",", ":"), sort_keys=True)
        url = self._urls[name]
        try:
            self._client.send_message(QueueUrl=url, MessageBody=text, **options)
        except Exception as e:  # noqa: BLE001 - botocore raises more than its own error classes
            _LOG.warning("sqs %s: send failed (%s)", name, _kind(e))
            raise QueueUnavailableError("sqs") from None


def _wire(m: Message) -> dict[str, str | None]:
    return {
        "uploadId": str(m.upload_id),
        "quarantineKey": m.quarantine_key,
        "intermediateKey": m.intermediate_key,
        "sha256": m.sha256,
        "intermediateSha256": m.intermediate_sha256,
    }


# ---------- Reading ----------


def read_message(stage: Stage, body: str, quarantine_bucket: str) -> list[Message]:
    """The uploads a message is about; none for S3's test event. :class:`UnreadableMessageError`."""
    try:
        value = json.loads(body, object_pairs_hook=_unique)
    except (ValueError, RecursionError):
        raise UnreadableMessageError("invalid_json") from None
    if not isinstance(value, dict):
        raise UnreadableMessageError("invalid_message")
    return _s3_event(value, quarantine_bucket) if stage is Stage.SCAN else [_stage_message(stage, value)]


def _unique(pairs: list[tuple[str, Any]]) -> dict[str, Any]:
    if len({name for name, _ in pairs}) != len(pairs):
        raise ValueError("duplicate names")
    return dict(pairs)


def _s3_event(event: dict[str, Any], bucket: str) -> list[Message]:
    if event.get("Event") == "s3:TestEvent" and "Records" not in event:
        return []
    records = event.get("Records")
    if not isinstance(records, list) or not records:
        raise UnreadableMessageError("invalid_event")
    messages = []
    for record in records:
        try:
            name, source = record["eventName"], record["eventSource"]
            found, key = record["s3"]["bucket"]["name"], record["s3"]["object"]["key"]
        except (KeyError, TypeError):
            raise UnreadableMessageError("invalid_event") from None
        if source != "aws:s3" or not str(name).startswith("ObjectCreated:") or not isinstance(key, str):
            raise UnreadableMessageError("invalid_event")
        if found != bucket:
            raise UnreadableMessageError("foreign_bucket")
        try:
            messages.append(message_for(unquote_plus(key, errors="strict")))
        except (InvalidKeyError, ValueError):
            raise UnreadableMessageError("invalid_key") from None
    return messages


def _stage_message(stage: Stage, value: dict[str, Any]) -> Message:
    if set(value) != set(_FIELDS[stage]) or not all(
        isinstance(v, str) and len(v) <= _MAX_FIELD for v in value.values()
    ):
        raise UnreadableMessageError("invalid_message")
    for name in ("sha256", "intermediateSha256"):
        if name in value and not SHA256.match(value[name]):
            raise UnreadableMessageError("invalid_message")
    try:
        message = Message(
            UUID(value["uploadId"]),
            value["quarantineKey"],
            value.get("intermediateKey"),
            value["sha256"],
            value.get("intermediateSha256"),
        )
        tenant_of(message)  # the keys belong to the upload
    except (InvalidKeyError, ValueError):
        raise UnreadableMessageError("invalid_message") from None
    return message


# ---------- Working ----------


class Consumer:
    """Receives one message at a time for one stage and works on it."""

    def __init__(
        self,
        client: Any,
        timer: Any,
        pipeline: Pipeline,
        queue: SqsStageQueue,
        stage: Stage,
        url: str,
        quarantine_bucket: str,
        lease: Lease | None = None,
        wait_seconds: int = _WAIT_SECONDS,
    ) -> None:
        self._client = client
        self._timer = timer
        self._pipeline = pipeline
        self._queue = queue
        self._stage = stage
        self._url = url
        self._bucket = quarantine_bucket
        self._lease = lease or LEASES[stage]
        self._wait = wait_seconds
        # Whether the last message failed for a reason that is probably not its own: PLATFORM, or the
        # tenant if it may be the file's fault after all. See worker.run_stage.
        self.trouble: str | None = None
        self.outcomes: Callable[[StageOutcome], None] = lambda _outcome: None

    def poll(self) -> bool:
        """Works on the next message, if one comes; False if there was none.
        :class:`QueueUnavailableError` if the queue cannot be read."""
        try:
            answer = self._client.receive_message(
                QueueUrl=self._url,
                MaxNumberOfMessages=1,
                VisibilityTimeout=self._lease.seconds,
                WaitTimeSeconds=self._wait,
            )
        except Exception as e:  # noqa: BLE001 - as above
            _LOG.warning("sqs %s: receive failed (%s)", self._stage.value, _kind(e))
            raise QueueUnavailableError("sqs") from None
        for received in answer.get("Messages", []):
            self._work(received["Body"], received["ReceiptHandle"])
            return True
        return False

    def _note(self, message: Message, reason: str | None) -> None:
        if reason in _PLATFORM:
            self.trouble = PLATFORM
        elif reason in _UNCLEAR and self.trouble is None:
            self.trouble = tenant_of(message)

    def _work(self, body: str, receipt: str) -> None:
        stage = self._stage
        self.trouble = None
        try:
            with _Hidden(self._timer, self._url, receipt, self._lease, stage):
                try:
                    messages = read_message(stage, body, self._bucket)
                except UnreadableMessageError as e:
                    self._queue.dead_letter_unreadable(stage, e.reason)
                    _LOG.error("ALERT stage %s: unreadable message: %s", stage.value, e.reason)
                    messages = []
                for message in messages:
                    outcome = STAGES[stage](self._pipeline, message)
                    if outcome.status in ("failed", "rejected"):
                        self._note(message, outcome.reason)
                    self.outcomes(outcome)
        except Exception as e:  # noqa: BLE001 - whatever it was, the message stays; never log content
            _LOG.error("stage %s: message kept for another delivery (%s)", stage.value, type(e).__name__)
            self.trouble = PLATFORM
            return
        try:
            self._client.delete_message(QueueUrl=self._url, ReceiptHandle=receipt)
        except Exception as e:  # noqa: BLE001 - it comes again, and a repeat changes nothing (amendment 9)
            _LOG.warning("sqs %s: delete failed (%s)", stage.value, _kind(e))


class _Hidden:
    """Keeps a received message hidden from other workers while its stage runs."""

    def __init__(self, client: Any, url: str, receipt: str, lease: Lease, stage: Stage) -> None:
        self._client, self._url, self._receipt = client, url, receipt
        self._lease, self._stage = lease, stage
        self._done = threading.Event()
        self._thread = threading.Thread(target=self._extend, name="sqs-lease", daemon=True)

    def __enter__(self) -> None:
        self._thread.start()

    def __exit__(self, *_: object) -> None:
        self._done.set()
        self._thread.join()

    def _extend(self) -> None:
        now = time.monotonic()
        end, expires = now + self._lease.longest, now + self._lease.seconds
        pause, lost = self._lease.seconds / 3, False
        while not self._done.wait(pause):
            asked = time.monotonic()
            if asked >= end:
                _LOG.error("ALERT stage %s: a message takes too long; it is released", self._stage.value)
                return
            try:
                self._client.change_message_visibility(
                    QueueUrl=self._url, ReceiptHandle=self._receipt, VisibilityTimeout=self._lease.seconds
                )
                expires, pause, lost = asked + self._lease.seconds, self._lease.seconds / 3, False
            except Exception as e:  # noqa: BLE001 - this thread must not end while the stage runs
                pause = min(_RETRY_SECONDS, self._lease.seconds / 10)
                _LOG.warning("sqs %s: could not keep a message hidden (%s)", self._stage.value, _kind(e))
                if not lost and time.monotonic() >= expires:
                    lost = True
                    _LOG.error("ALERT stage %s: another worker may have this message", self._stage.value)


def _kind(e: Exception) -> str:
    if isinstance(e, ClientError):
        return str(e.response.get("ResponseMetadata", {}).get("HTTPStatusCode", "?"))
    return type(e).__name__
