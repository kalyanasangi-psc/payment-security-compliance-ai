"""Starts one isolated Fargate task per file and judges what it wrote (ADR-0010 amendment 12).

The task (:mod:`.parser_task`) has no role and no way to Core. It gets two links, valid for a few minutes:
one to read the upload, one to create one output object. It handles hostile files, so its word counts for
nothing: this module reads the object itself, checks its size, shape and parser version, and computes the
hash that Core and the DLP stage rely on. It does not interpret the document; the DLP stage validates it.

Two runs for one upload can pick the same output name. The link carries the run's id inside its signature
and S3 keeps it with the object, so a run never takes, or deletes, the output of another.
"""

from __future__ import annotations

import hashlib
import json
import logging
import re
import time
from collections.abc import Callable
from dataclasses import dataclass
from typing import Any, BinaryIO, Protocol
from uuid import uuid4

from botocore.exceptions import ClientError

from psc_evidence.pipeline import limits as codes
from psc_evidence.pipeline.aws_s3 import aws_client
from psc_evidence.pipeline.limits import PARSE_REASONS, SANDBOX_REASONS, ParserLimits
from psc_evidence.pipeline.parser import (
    ENVELOPE_END,
    ENVELOPE_START,
    PARSER_VERSION,
    ParseRejectedError,
    kind_of,
    loads,
)
from psc_evidence.pipeline.parser_task import EXIT_BAD_START, EXIT_NO_RESULT, JOB_VARIABLE
from psc_evidence.pipeline.ports import (
    ObjectNotFoundError,
    Parsed,
    ParseJob,
    ParserTaskFailedError,
    ParserUnavailableError,
    ParseStoppedError,
    StoreUnavailableError,
)

_LOG = logging.getLogger(__name__)
CONTAINER = "parser"  # its name in the task definition
LINK_SECONDS = 900
GRACE_SECONDS = 30  # after the links end, and with them the task
# A task older than this outlived its links, its own timer and the launcher that started it. Two clocks are
# compared, ours and ECS's; AWS accepts signed requests up to 5 minutes apart.
OLD_SECONDS = LINK_SECONDS + 420
LOOK_SECONDS = 60  # between two looks for old tasks
LONGEST_LOOK = 30  # seconds, checked between calls; the next look goes on from there
MISSING_SECONDS = 60  # a new task may be unknown to ECS for a moment
MAX_OVERRIDES = 8192  # ECS counts the JSON of everything a task is given
_FIRST_PAUSE, _LONGEST_PAUSE = 2.0, 10.0
_CHUNK = 1024 * 1024
_SMALL = 512  # a rejection is shorter
_READ_PAUSES = (5.0, 20.0)  # an output is worth more than a new task
_QUICK = 180  # seconds: a task that cannot work ends soon
_TENANTS = 3  # so many in a row whose tasks could not work: the platform's fault, not their files'
# Ends that say nothing about the file.
_PLATFORM_STOPS = frozenset(
    {"TaskFailedToStart", "SpotInterruption", "TerminationNotice", "InfrastructureHealth"}
)


def ecs_client(region: str, emulator: str | None = None) -> Any:
    # A repeated start has the same client token, so ECS starts one task only.
    return aws_client("ecs", region, attempts=3, timeout=20, emulator=emulator)


@dataclass(frozen=True, slots=True)
class ParserTasks:
    """Where the tasks run; from the ``parser`` module."""

    cluster: str
    task_definition: str  # with its revision, which fixes the image
    subnets: tuple[str, ...]
    security_group: str
    account_id: str


class QuarantineLinks(Protocol):
    def sign_read(self, key: str, seconds: int) -> str: ...


class OutputStore(Protocol):
    def is_free(self, key: str) -> bool: ...

    def sign_write(self, key: str, run: str, seconds: int) -> str: ...

    def open_run(self, key: str) -> tuple[BinaryIO, int, str | None]: ...

    def delete(self, key: str) -> None: ...


@dataclass(slots=True)
class _Task:
    arn: str
    ran: bool = False  # ECS says that its program started
    ended: bool = False
    stop_code: str = ""
    exit_code: int | None = None


class FargateParser:
    """``ParserRunner`` for AWS."""

    def __init__(
        self,
        client: Any,
        tasks: ParserTasks,
        quarantine: QuarantineLinks,
        intermediate: OutputStore,
        limits: ParserLimits | None = None,
        sleep: Callable[[float], None] = time.sleep,
        clock: Callable[[], float] = time.time,
        link_seconds: int = LINK_SECONDS,
    ) -> None:
        self._client = client
        self._tasks = tasks
        self._quarantine = quarantine
        self._intermediate = intermediate
        self._max_output = (limits or ParserLimits()).output_cap + 4096
        self._sleep = sleep
        self._clock = clock
        self._link_seconds = link_seconds
        self._could_not_work: set[str] = set()  # tenants
        self._looked = float("-inf")
        self._next_page: dict[str, str] = {}
        self._failed_looks = 0

    def parse(self, job: ParseJob) -> Parsed:
        try:
            kind_of(job.content_type)
        except ParseRejectedError as e:  # the uploader chose this text: it does not go into the task
            return Parsed(reason=e.reason)
        key = next((name for name in job.output_keys if self._intermediate.is_free(name)), None)
        if key is None:
            raise ParseStoppedError(codes.OUTPUT_NAMES_TAKEN)
        run = uuid4().hex
        until = int(self._clock()) + self._link_seconds
        given = {
            "contentType": job.content_type.strip().lower(),
            "owner": self._tasks.account_id,
            "read": self._quarantine.sign_read(job.quarantine_key, self._link_seconds),
            "run": run,
            "sha256": job.sha256,
            "until": until,
            "write": self._intermediate.sign_write(key, run, self._link_seconds),
        }
        begun = self._clock()
        task = self._start(run, json.dumps(given, separators=(",", ":")))
        try:
            self._wait(task, until)
        finally:
            if not task.ended:
                self._stop(task)
        if task.exit_code == EXIT_BAD_START:
            _LOG.error("ALERT parser: a task refused its settings")
        try:
            parsed = self._result(key, run, task)
        except ParserTaskFailedError:
            self._suspect_the_platform(job.quarantine_key.split("/")[0], task, self._clock() - begun)
            raise
        self._could_not_work.clear()
        return parsed

    def _suspect_the_platform(self, tenant: str, task: _Task, seconds: float) -> None:
        """Exit codes for wrong settings or no way to S3 are only a hint, because a hostile task can end
        with them too. Several tenants in a row are the platform, and then no upload may fail for it."""
        if task.exit_code not in (EXIT_BAD_START, EXIT_NO_RESULT) or seconds > _QUICK:
            self._could_not_work.clear()
            return
        self._could_not_work.add(tenant)
        if len(self._could_not_work) >= _TENANTS:
            _LOG.error("ALERT parser: the tasks of several tenants could not work")
            raise ParserUnavailableError("tasks cannot work") from None

    # ---------- The task ----------

    def _start(self, run: str, given: str) -> _Task:
        overrides = {
            "containerOverrides": [
                {"name": CONTAINER, "environment": [{"name": JOB_VARIABLE, "value": given}]}
            ]
        }
        if len(json.dumps(overrides)) > MAX_OVERRIDES:
            _LOG.error("ALERT parser: the links are too long for a task")
            raise ParserUnavailableError("job too long")
        try:
            answer = self._client.run_task(
                cluster=self._tasks.cluster,
                taskDefinition=self._tasks.task_definition,
                launchType="FARGATE",
                platformVersion="1.4.0",
                count=1,
                clientToken=run,
                startedBy=run,
                propagateTags="TASK_DEFINITION",
                enableExecuteCommand=False,
                networkConfiguration={
                    "awsvpcConfiguration": {
                        "subnets": list(self._tasks.subnets),
                        "securityGroups": [self._tasks.security_group],
                        "assignPublicIp": "DISABLED",
                    }
                },
                overrides=overrides,
            )
        except Exception as e:  # noqa: BLE001 - botocore raises more than its own error classes
            _LOG.warning("parser: no task started (%s)", _kind(e))
            answered = e.response.get("ResponseMetadata", {}) if isinstance(e, ClientError) else {}
            if answered.get("HTTPStatusCode", 500) >= 500:
                self._stop_unseen(run)
            raise ParserUnavailableError("ecs") from None
        if not answer.get("tasks"):
            reasons = {_plain(f.get("reason")) for f in answer.get("failures", [])}
            _LOG.warning("parser: no task started (%s)", ", ".join(sorted(reasons)))
            raise ParserUnavailableError("ecs")
        return _Task(str(answer["tasks"][0]["taskArn"]))

    def _stop_unseen(self, run: str) -> None:
        """No answer to the start: a task may run all the same."""
        try:
            found = self._client.list_tasks(cluster=self._tasks.cluster, startedBy=run).get("taskArns", [])
        except Exception as e:  # noqa: BLE001 - it ends itself with its links
            _LOG.warning("parser: a task may run unseen (%s)", _kind(e))
            return
        for arn in found:
            self._stop(_Task(arn))

    def _wait(self, task: _Task, until: int) -> None:
        """Until the task has ended or its links have."""
        begun, pause = self._clock(), _FIRST_PAUSE
        while self._clock() < until + GRACE_SECONDS:
            self._sleep(pause)
            pause = min(pause * 1.25, _LONGEST_PAUSE)
            self.stop_old_tasks()
            try:
                answer = self._client.describe_tasks(cluster=self._tasks.cluster, tasks=[task.arn])
            except Exception as e:  # noqa: BLE001 - the task goes on; ask again
                _LOG.warning("parser: a task's state is unknown (%s)", _kind(e))
                continue
            if not answer.get("tasks"):
                if self._clock() - begun > MISSING_SECONDS:
                    _LOG.warning("parser: ECS does not know a task it started")
                    return
                continue
            seen = answer["tasks"][0]
            container: dict[str, Any] = next(
                (c for c in seen.get("containers", []) if c.get("name") == CONTAINER), {}
            )
            code = container.get("exitCode")
            task.exit_code = code if isinstance(code, int) else None
            task.ran = task.ran or "startedAt" in seen or task.exit_code is not None
            # The container's end is enough: taking the task down lasts longer.
            if "STOPPED" in (seen.get("lastStatus"), container.get("lastStatus")):
                task.ended = True
                task.stop_code = str(seen.get("stopCode", ""))
                _LOG.info(
                    "parser: task ended (%s, exit code %s)",
                    _plain(task.stop_code) if task.stop_code else "container stopped",
                    _plain(code),
                )
                return
        _LOG.warning("parser: a task did not end in time")

    def _stop(self, task: _Task) -> None:
        try:
            self._client.stop_task(cluster=self._tasks.cluster, task=task.arn, reason="given up")
        except Exception as e:  # noqa: BLE001 - it ends itself with its links
            _LOG.warning("parser: a task could not be stopped (%s)", _kind(e))

    def stop_old_tasks(self) -> None:
        """ECS has no time limit, and a launcher that died stops nothing. So every launcher looks at all
        tasks of the cluster, about once a minute while it works. A failure is no reason to stop working."""
        now = self._clock()
        if now - self._looked < LOOK_SECONDS:
            return
        self._looked = now
        cluster = self._tasks.cluster
        try:
            while self._clock() - now < LONGEST_LOOK:
                page = self._client.list_tasks(cluster=cluster, desiredStatus="RUNNING", **self._next_page)
                arns = page.get("taskArns", [])  # at most 100, as many as describe_tasks takes
                seen = self._client.describe_tasks(cluster=cluster, tasks=arns)["tasks"] if arns else []
                self._failed_looks = 0
                # Set before the tasks are stopped, so that one that cannot be does not hold up the others.
                self._next_page = {"nextToken": page["nextToken"]} if page.get("nextToken") else {}
                for task in seen:
                    if "createdAt" in task and now - task["createdAt"].timestamp() > OLD_SECONDS:
                        _LOG.error("ALERT parser: an old task was still running")
                        self._stop(_Task(str(task["taskArn"])))
                        if self._clock() - now >= LONGEST_LOOK:
                            return  # the rest of this page has its turn after the other pages
                if not self._next_page:
                    return
        except Exception as e:  # noqa: BLE001 - botocore raises more than its own error classes
            self._next_page = {}
            self._failed_looks += 1
            _LOG.warning("parser: old tasks were not looked for (%s)", _kind(e))
            if self._failed_looks % 10 == 0:
                _LOG.error("ALERT parser: old tasks cannot be looked for")

    # ---------- What it wrote ----------

    def _result(self, key: str, run: str, task: _Task) -> Parsed:
        """Reads the output again if the storage fails: the task's work is done."""
        for pause in _READ_PAUSES:
            try:
                return self._read(key, run, task)
            except StoreUnavailableError:
                self._sleep(pause)
        return self._read(key, run, task)

    def _read(self, key: str, run: str, task: _Task) -> Parsed:
        try:
            stream, size, writer = self._intermediate.open_run(key)
        except ObjectNotFoundError:
            # A container that could not start (no image) has ended before the task has a stop code.
            if task.stop_code in _PLATFORM_STOPS or not task.ran:
                raise ParserUnavailableError("the task did not run") from None
            raise ParserTaskFailedError("no output") from None
        with stream:
            if writer != run:
                # Another run was faster. Its object is not touched; the next try takes the next name.
                raise ParserTaskFailedError("name taken")
            try:
                parsed = self._judge(key, stream, size)
            except ParserTaskFailedError:
                self._discard(key)
                raise
        if parsed.reason is not None:
            self._discard(key)
        if parsed.reason == codes.OBJECT_CHANGED:
            raise ParseStoppedError(codes.OBJECT_CHANGED)
        return parsed

    def _judge(self, key: str, stream: BinaryIO, size: int) -> Parsed:
        if size > self._max_output:
            return self._unusable("too large")
        if size <= _SMALL:
            data = stream.read(_SMALL + 1)
            reason = _rejection(data)
            if reason is not None:
                return Parsed(reason=reason)
            return self._document(key, data, data, hashlib.sha256(data))
        digest = hashlib.sha256()
        first = tail = b""
        while chunk := stream.read(_CHUNK):
            digest.update(chunk)
            first = first or chunk[: len(ENVELOPE_START)]
            tail = (tail + chunk)[-len(ENVELOPE_END) :]
        return self._document(key, first, tail, digest)

    def _document(self, key: str, first: bytes, tail: bytes, digest: Any) -> Parsed:
        """Only the frame is checked. It also shows a task of another version, for which this worker
        must not vouch."""
        if not first.startswith(ENVELOPE_START) or not tail.endswith(ENVELOPE_END):
            return self._unusable("not an output of this parser version")
        return Parsed(key, digest.hexdigest())

    @staticmethod
    def _unusable(why: str) -> Parsed:
        _LOG.error("ALERT parser: a task's output is unusable: %s", why)
        raise ParserTaskFailedError(why)

    def _discard(self, key: str) -> None:
        try:
            self._intermediate.delete(key)
        except StoreUnavailableError:
            _LOG.warning("parser: an output object is left for the sweep")


def _rejection(data: bytes) -> str | None:
    """The reason, if ``data`` is a rejection by this parser version for a known reason."""
    try:
        value = loads(data)
    except (ValueError, RecursionError):
        return None
    if not isinstance(value, dict) or set(value) != {"parserVersion", "rejected"}:
        return None
    reason = value["rejected"]
    known = PARSE_REASONS | SANDBOX_REASONS | {codes.OBJECT_CHANGED}
    if value["parserVersion"] != PARSER_VERSION or not isinstance(reason, str) or reason not in known:
        return None
    return reason


def _plain(value: object) -> str:
    """ECS's own words in a log line, without anything that could quote the request."""
    text = str(value)
    return text if re.fullmatch(r"[A-Za-z0-9:._ -]{1,64}", text) else "unknown"


def _kind(e: Exception) -> str:
    if isinstance(e, ClientError):
        return _plain(e.response.get("Error", {}).get("Code"))
    return type(e).__name__
