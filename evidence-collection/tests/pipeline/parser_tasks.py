"""ECS for the launcher's tests: moto checks and records the calls, and every started task runs
``parser_task.py`` as a process of its own, with exactly the environment that ECS would pass and no
credentials. ``Ecs.program`` replaces the task program by a hostile or broken one."""

from __future__ import annotations

import json
import os
import subprocess  # noqa: S404 - stands for a task
import sys
import time
from collections.abc import Callable
from dataclasses import dataclass, field
from datetime import UTC, datetime
from pathlib import Path
from typing import Any

from aws_emulator import ACCOUNT, REGION, Aws

from psc_evidence.pipeline.aws_parser import FargateParser, ParserTasks, ecs_client
from psc_evidence.pipeline.aws_s3 import aws_client
from psc_evidence.pipeline.limits import ParserLimits
from psc_evidence.pipeline.ocr import OcrConfig

_PARSER = """
import dataclasses, functools, json, sys
from psc_evidence.pipeline import parser_task as t
from psc_evidence.pipeline.aws_s3 import aws_client
from psc_evidence.pipeline.limits import ParserLimits
from psc_evidence.pipeline.ocr import OcrConfig
from pathlib import Path
o = json.loads(sys.argv[2])
limits = ParserLimits(**o["limits"]) if o["limits"] else None
t.work = functools.partial(t.work, limits=limits, command=o["command"], work_root=Path(o["root"]))
if o["ocr"]:
    t.OcrConfig = lambda **_: OcrConfig(**o["ocr"])
sys.exit(t.main(["--emulator", sys.argv[1]]))
"""

# For a hostile task: ``job`` as given, and ``put(body, **headers)``.
HOSTILE = """
import json, os, sys, time, urllib.request, urllib.error
job = json.loads(os.environ["PSC_PARSE_JOB"])
def put(body, url=None, **headers):
    h = {"Content-Type": "application/json", "If-None-Match": "*", "x-amz-meta-run": job["run"],
         "x-amz-expected-bucket-owner": job["owner"]} | headers
    request = urllib.request.Request(url or job["write"], data=body, headers=h, method="PUT")
    try:
        urllib.request.urlopen(request)
    except urllib.error.HTTPError as e:
        return e.code
"""


@dataclass
class Ecs:
    """What the launcher uses of botocore's ECS client."""

    aws: Aws
    client: Any
    root: Path
    program: str | None = None
    limits: ParserLimits | None = None
    command: tuple[str, ...] | None = None
    ocr: OcrConfig | None = None
    stop_code: str | None = "EssentialContainerExited"
    image_missing: bool = False
    image: str | None = None  # the parser image: a container of it instead of a process (Linux only)
    before_start: Callable[[], None] = lambda: None
    calls: list[tuple[str, dict[str, Any]]] = field(default_factory=list)
    processes: dict[str, subprocess.Popen[bytes]] = field(default_factory=dict)
    logs: list[Path] = field(default_factory=list)

    def run_task(self, **call: Any) -> dict[str, Any]:
        self.calls.append(("run_task", call))
        self.before_start()
        answer: dict[str, Any] = self.client.run_task(**call)
        [container] = call["overrides"]["containerOverrides"]
        assert container["name"] == "parser"
        environment = {
            "PSC_AWS_REGION": REGION,
            "PSC_QUARANTINE_BUCKET": self.aws.buckets["quarantine"],
            "PSC_INTERMEDIATE_BUCKET": self.aws.buckets["intermediate"],
            "PATH": os.environ["PATH"],
        } | {entry["name"]: entry["value"] for entry in container["environment"]}
        options = {
            "limits": self.limits.to_json() if self.limits else None,
            "command": self.command,
            "root": str(self.root),
            "ocr": {n: getattr(self.ocr, n) for n in OcrConfig.__slots__} if self.ocr else None,
        }
        log = self.root.parent / f"task-{len(self.logs)}.log"
        self.logs.append(log)
        if self.image:
            self.processes[answer["tasks"][0]["taskArn"]] = self._container(environment, log)
            return answer
        with log.open("wb") as out:
            self.processes[answer["tasks"][0]["taskArn"]] = subprocess.Popen(  # noqa: S603 - fixed argv
                [sys.executable, "-I", "-c", self.program or _PARSER, self.aws.url, json.dumps(options)],
                env=environment,
                stdout=out,
                stderr=out,
            )
        return answer

    def _container(self, environment: dict[str, str], log: Path) -> subprocess.Popen[bytes]:
        """With the restrictions of the real task, but on this machine's network, where the emulator is."""
        given = {name: value for name, value in environment.items() if name.startswith("PSC_")}
        command = ["docker", "run", "--rm", "--network", "host", "--read-only", "--cap-drop", "ALL"]
        command += ["--security-opt", "no-new-privileges", "--ulimit", "nofile=1024:1024", "--memory", "8g"]
        for name in given:
            command += ["--env", name]
        with log.open("wb") as out:
            return subprocess.Popen(  # noqa: S603 - fixed argv
                [*command, str(self.image), "--emulator", self.aws.url],
                env=given | {name: os.environ[name] for name in ("PATH", "HOME") if name in os.environ},
                stdout=out,
                stderr=out,
            )

    def describe_tasks(self, **call: Any) -> dict[str, Any]:
        self.calls.append(("describe_tasks", call))
        [arn] = call["tasks"]
        code = self.processes[arn].poll()
        container: dict[str, Any] = {"name": "parser", "lastStatus": "RUNNING"}
        task = {"taskArn": arn, "lastStatus": "RUNNING", "startedAt": datetime.now(UTC)}
        if code is not None:
            container |= {"lastStatus": "STOPPED", "exitCode": code}
            task |= {"lastStatus": "DEPROVISIONING"} | (
                {"stopCode": self.stop_code} if self.stop_code else {}
            )
        if self.image_missing:  # the container has ended without having run, the task not yet
            container = {"name": "parser", "lastStatus": "STOPPED", "reason": "CannotPullContainerError"}
            task = {"taskArn": arn, "lastStatus": "PENDING"}
        return {"tasks": [task | {"containers": [container]}], "failures": []}

    def stop_task(self, **call: Any) -> dict[str, Any]:
        self.calls.append(("stop_task", call))
        self.processes[call["task"]].kill()
        self.processes[call["task"]].wait()
        answer: dict[str, Any] = self.client.stop_task(**call)
        return answer

    def list_tasks(self, **call: Any) -> dict[str, Any]:
        self.calls.append(("list_tasks", call))
        answer: dict[str, Any] = self.client.list_tasks(**call)
        return answer

    def called(self, name: str) -> list[dict[str, Any]]:
        return [call for made, call in self.calls if made == name]

    def output(self) -> str:
        return "".join(log.read_text() for log in self.logs)

    def end(self) -> None:
        for process in self.processes.values():
            process.kill()
            process.wait()


def make_ecs(aws: Aws, root: Path) -> tuple[Ecs, ParserTasks]:
    client = ecs_client(REGION, aws.url)
    name = aws.buckets["quarantine"].split("-quarantine")[0] + "-parser"
    client.create_cluster(clusterName=name)
    definition = client.register_task_definition(
        family=name,
        requiresCompatibilities=["FARGATE"],
        networkMode="awsvpc",
        cpu="1024",
        memory="8192",
        containerDefinitions=[
            {"name": "parser", "image": "parser", "essential": True, "cpu": 1024, "memory": 8192}
        ],
    )["taskDefinition"]["taskDefinitionArn"]
    network = aws_client("ec2", REGION, attempts=1, emulator=aws.url)
    subnets = [s["SubnetId"] for s in network.describe_subnets()["Subnets"]][:2]  # moto's default network
    group = network.describe_security_groups()["SecurityGroups"][0]["GroupId"]
    tasks = ParserTasks(
        cluster=f"arn:aws:ecs:{REGION}:{ACCOUNT}:cluster/{name}",
        task_definition=definition,
        subnets=tuple(subnets),
        security_group=group,
        account_id=ACCOUNT,
    )
    root.mkdir(parents=True, exist_ok=True, mode=0o700)
    return Ecs(aws, client, root), tasks


def launcher(
    ecs: Ecs, tasks: ParserTasks, quarantine: Any = None, intermediate: Any = None, **options: Any
) -> FargateParser:
    settings: dict[str, Any] = {"sleep": lambda s: time.sleep(min(s, 0.05))} | options
    return FargateParser(
        ecs,
        tasks,
        quarantine or ecs.aws.store("quarantine"),
        intermediate or ecs.aws.store("intermediate"),
        **settings,
    )
