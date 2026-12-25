"""Runs one stage of the evidence pipeline, or the sweeper, on AWS (ADR-0010 amendments 11 and 12).

``python -I -m psc_evidence.pipeline.worker --stage scan|parse|dlp`` works until it is stopped (SIGTERM);
``--sweep`` makes one bounded run. Each runs under its own AWS role and its own client certificate for
Core, and only its own settings are read. A missing or malformed setting stops the start.

The parse stage parses nothing here: it starts an isolated task for every file (:mod:`.aws_parser`).
"""

from __future__ import annotations

import argparse
import logging
import os
import re
import resource
import signal
import sys
import threading
from collections.abc import Callable, Mapping
from pathlib import Path
from typing import Any, cast
from urllib.parse import urlsplit

from botocore.exceptions import BotoCoreError

from psc_evidence.pipeline.aws_parser import FargateParser, ParserTasks, ecs_client
from psc_evidence.pipeline.aws_s3 import S3ObjectStore, TenantKeyFile, s3_client
from psc_evidence.pipeline.aws_sqs import PLATFORM, Consumer, SqsStageQueue, sqs_client, timer_client
from psc_evidence.pipeline.clamav import ClamdScanner
from psc_evidence.pipeline.intake_client import HttpsCoreCleanups, HttpsCoreIntake, client_context
from psc_evidence.pipeline.ports import QueueUnavailableError, Stage, StageIntakes
from psc_evidence.pipeline.stages import Pipeline, PipelineConfig
from psc_evidence.pipeline.sweep import sweep

_LOG = logging.getLogger(__name__)
PAUSE_SECONDS = 5.0
LONGEST_PAUSE = 300.0
LONGEST_UNCLEAR_PAUSE = 60.0
_CELL = r"(psc-cell-[1-9][0-9]{0,2}-(?:dev|staging|prod))"
_HOST = re.compile(r"[A-Za-z0-9]([A-Za-z0-9.-]{0,251}[A-Za-z0-9])?")
_LOOPBACK = frozenset({"127.0.0.1", "localhost", "::1"})


class SettingsError(ValueError):
    """Names the setting, never its value."""


class Settings:
    """Reads and checks settings from the environment, only those that are asked for."""

    def __init__(self, env: Mapping[str, str], emulator: str | None = None) -> None:
        self._env = env
        self.emulator = emulator
        self._cell: str | None = None
        if emulator is not None:
            url = urlsplit(emulator)
            if url.scheme != "http" or url.hostname not in _LOOPBACK:
                raise SettingsError("--emulator must be an http address of this machine")
        self.region = self._match("PSC_AWS_REGION", r"[a-z]{2}(-[a-z]+)+-[0-9]")
        self.account_id = self._match("PSC_AWS_ACCOUNT_ID", r"[0-9]{12}")

    def _match(self, name: str, pattern: str) -> str:
        value = self._env.get(name, "")
        if not re.fullmatch(pattern, value):
            raise SettingsError(f"{name} is missing or malformed")
        return value

    def bucket(self, kind: str) -> str:
        """Named as in infrastructure/modules/s3-evidence, so that two buckets cannot be mixed up."""
        name = f"PSC_{kind.upper()}_BUCKET"
        return self._ours(name, rf"{_CELL}-{kind}-{re.escape(self.region)}-[a-z0-9]+")

    def queue(self, queue: str) -> str:
        """The URL of this account and region's queue, which must be the one the setting names."""
        name = f"PSC_QUEUE_URL_{queue.upper().replace('-', '_')}"
        base = self.emulator or f"https://sqs.{self.region}.amazonaws.com"
        return self._ours(name, rf"{re.escape(base)}/{self.account_id}/{_CELL}-ingest-{re.escape(queue)}")

    def parser_tasks(self) -> ParserTasks:
        ecs = rf"arn:aws:ecs:{re.escape(self.region)}:{self.account_id}"
        subnet = r"subnet-(?:[0-9a-f]{8}|[0-9a-f]{17})"
        subnets = self._match("PSC_PARSER_SUBNETS", rf"{subnet}(?:,{subnet}){{0,15}}").split(",")
        if len(set(subnets)) != len(subnets):
            raise SettingsError("PSC_PARSER_SUBNETS names a subnet twice")
        return ParserTasks(
            cluster=self._ours("PSC_PARSER_CLUSTER", rf"{ecs}:cluster/{_CELL}-parser"),
            # With the revision: a new one is used only after this worker was told so.
            task_definition=self._ours(
                "PSC_PARSER_TASK_DEFINITION", rf"{ecs}:task-definition/{_CELL}-parser:[1-9][0-9]{{0,8}}"
            ),
            subnets=tuple(subnets),
            security_group=self._match("PSC_PARSER_SECURITY_GROUP", r"sg-(?:[0-9a-f]{8}|[0-9a-f]{17})"),
            account_id=self.account_id,
        )

    def _ours(self, name: str, pattern: str) -> str:
        """All buckets and queues must belong to one cell and environment."""
        value = self._match(name, pattern)
        found = re.fullmatch(pattern, value)
        cell = found.group(1) if found else ""
        if self._cell not in (None, cell):
            raise SettingsError(f"{name} belongs to another cell or environment")
        self._cell = cell
        return value

    def file(self, name: str) -> Path:
        path = Path(self._env.get(name) or "/nonexistent")
        if not path.is_absolute() or not path.is_file():
            raise SettingsError(f"{name} is not an existing file")
        return path

    def address(self, prefix: str) -> tuple[str, int]:
        host = self._env.get(f"{prefix}_HOST", "")
        if not _HOST.fullmatch(host):
            raise SettingsError(f"{prefix}_HOST is missing or malformed")
        port = int(self._match(f"{prefix}_PORT", r"[1-9][0-9]{0,4}"))
        if port > 65535:
            raise SettingsError(f"{prefix}_PORT is malformed")
        return host, port

    def core(self) -> tuple[str, int, Any]:
        host, port = self.address("PSC_CORE")
        files = [self.file(f"PSC_CORE_{n}_FILE") for n in ("CA", "CERT", "KEY")]
        return host, port, client_context(*files)


class _NotOurs:
    """Stands for what this stage has no right to use. Touching it is a programming error."""

    def __init__(self, what: str) -> None:
        self._what = what

    def __getattr__(self, name: str) -> Any:
        raise PermissionError(f"this stage has no access to {self._what}")


def stage_consumer(settings: Settings, stage: Stage) -> tuple[Consumer, Callable[[], bool]]:
    """The stage's consumer, and whether what it depends on is ready."""
    region, emulator = settings.region, settings.emulator
    s3, sqs, timer = s3_client(region, emulator), sqs_client(region, emulator), timer_client(region, emulator)

    def store(kind: str, keys: TenantKeyFile | None = None) -> S3ObjectStore:
        return S3ObjectStore(s3, settings.bucket(kind), settings.account_id, keys)

    intake = HttpsCoreIntake(*settings.core())
    others = cast(Any, _NotOurs("another stage's identity"))
    evidence: Any = _NotOurs("the evidence bucket")
    intermediate: Any = _NotOurs("the intermediate bucket")
    scanner: Any = _NotOurs("the scanner")
    parser: Any = _NotOurs("the parser")
    if stage is Stage.SCAN:
        scanner = ClamdScanner(*settings.address("PSC_CLAMD"))
        check = scanner.ping
        intakes = StageIntakes(intake, others, others)
        targets = ["parse", "scan-dead"]
    elif stage is Stage.DLP:
        keys = TenantKeyFile(settings.file("PSC_TENANT_KEYS_FILE"), settings.region, settings.account_id)
        intermediate, evidence = store("intermediate"), store("evidence", keys)
        check = keys.usable
        intakes = StageIntakes(others, others, intake)
        targets = ["dlp-dead"]
    else:
        intermediate = store("intermediate")
        fargate = FargateParser(
            ecs_client(region, emulator), settings.parser_tasks(), store("quarantine"), intermediate
        )
        parser = fargate

        def parser_ready() -> bool:
            fargate.stop_old_tasks()
            return True

        check = parser_ready
        intakes = StageIntakes(others, intake, others)
        targets = ["dlp", "parse-dead"]
    queue = SqsStageQueue(sqs, {name: settings.queue(name) for name in targets})
    config = PipelineConfig(redelivers=True)
    pipeline = Pipeline(
        store("quarantine"), intermediate, evidence, queue, scanner, intakes, config=config, parser=parser
    )
    url = settings.queue(stage.value)
    consumer = Consumer(sqs, timer, pipeline, queue, stage, url, settings.bucket("quarantine"))

    def ready() -> bool:
        usable = check()  # first: old parser tasks are stopped even while the certificate is unusable
        try:
            intake.use(settings.core()[2])  # certificates are short-lived: take renewed ones
        except (ValueError, OSError) as e:
            _LOG.error("ALERT certificate files unusable (%s)", type(e).__name__)
            return False
        return usable and intake.accepts_us()

    return consumer, ready


def run_stage(consumer: Consumer, ready: Callable[[], bool], stop: threading.Event) -> None:
    """Until ``stop`` is set. The message at hand is finished first, so a pod needs a long grace period.

    A stage gives up on an upload after a few tries. So that an outage does not use up the whole queue,
    no message is taken while a dependency is away, and the pauses grow while messages keep failing."""
    strikes: list[str] = []
    while not stop.is_set():
        if not ready():
            _LOG.error("ALERT a dependency is not ready; no messages are taken")
            stop.wait(PAUSE_SECONDS)
            continue
        try:
            worked = consumer.poll()
        except QueueUnavailableError:
            stop.wait(PAUSE_SECONDS)
            continue
        if not worked:
            continue
        if consumer.trouble is None:
            strikes.clear()
            continue
        strikes = [*strikes, consumer.trouble][-10:]
        if len(strikes) == 3:
            _LOG.error("ALERT three messages in a row failed; slowing down")
        if PLATFORM in strikes:
            pause = min(PAUSE_SECONDS * 2 ** (len(strikes) - 1), LONGEST_PAUSE)
        else:  # the more tenants, the likelier the platform; one tenant's files hardly hold up the others
            pause = min(PAUSE_SECONDS * 2 ** (len(set(strikes)) - 1), LONGEST_UNCLEAR_PAUSE)
        stop.wait(pause)


def run_sweep(settings: Settings) -> int:
    client = s3_client(settings.region, settings.emulator)
    quarantine, intermediate = (
        S3ObjectStore(client, settings.bucket(kind), settings.account_id)
        for kind in ("quarantine", "intermediate")
    )
    result = sweep(quarantine, intermediate, HttpsCoreCleanups(*settings.core()))
    return 0 if result.failed == 0 else 1


def limit_memory(limit_file: Path = Path("/sys/fs/cgroup/memory.max")) -> None:
    """The DLP stage is the first to decode a parser's output, which a hostile parser may have made to
    fill the memory. A limit below the pod's turns that into a failure of this one upload."""
    try:
        allowed = int(limit_file.read_text())
    except (OSError, ValueError):  # "max" is no limit
        raise SettingsError("the memory limit of the container is missing") from None
    most = allowed // 10 * 9
    resource.setrlimit(resource.RLIMIT_AS, (most, most))


class _TypesOnly(logging.Formatter):
    """Names an exception's type. Its text may hold ARNs or parts of a request."""

    def formatException(self, ei: Any) -> str:  # noqa: N802 - logging API
        return f"({ei[0].__name__})" if ei and ei[0] else ""

    def formatStack(self, stack_info: str) -> str:  # noqa: N802 - logging API
        return ""


def _log_safely() -> None:
    handler = logging.StreamHandler()
    handler.setFormatter(_TypesOnly("%(asctime)s %(levelname)s %(name)s %(message)s"))
    logging.basicConfig(level=logging.INFO, handlers=[handler], force=True)
    for name in ("botocore", "urllib3"):  # they log requests, and errors with their text
        logging.getLogger(name).setLevel(logging.CRITICAL)
    sys.excepthook = lambda kind, *_: _LOG.critical("ALERT worker ended: %s", kind.__name__)
    threading.excepthook = lambda a: _LOG.critical("ALERT thread ended: %s", a.exc_type.__name__)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(prog="psc-evidence-worker")
    task = parser.add_mutually_exclusive_group(required=True)
    task.add_argument("--stage", choices=[stage.value for stage in Stage])
    task.add_argument("--sweep", action="store_true")
    parser.add_argument("--emulator", help="tests only: an AWS emulator on this machine")
    args = parser.parse_args(argv)
    _log_safely()
    try:
        settings = Settings(os.environ, args.emulator)
        if args.sweep:
            return run_sweep(settings)
        if Stage(args.stage) is Stage.DLP and args.emulator is None:
            limit_memory()
        consumer, ready = stage_consumer(settings, Stage(args.stage))
    except (ValueError, OSError, BotoCoreError) as e:  # ssl.SSLError is an OSError
        text = str(e) if isinstance(e, SettingsError) else type(e).__name__
        print(f"cannot start: {text}", file=sys.stderr)
        return 2
    stop = threading.Event()
    for number in (signal.SIGTERM, signal.SIGINT):
        signal.signal(number, lambda *_: stop.set())
    run_stage(consumer, ready, stop)
    return 0


if __name__ == "__main__":
    sys.exit(main())
