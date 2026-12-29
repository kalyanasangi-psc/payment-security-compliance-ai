"""An AWS emulator (moto) with the buckets and queues of infrastructure/modules/s3-evidence and sqs.

It refuses a second create-only write, sends S3's events to the scan queue and moves messages to a
dead-letter queue. It does not enforce bucket, queue or key policies, and answers 404, not 403, for a
missing object."""

from __future__ import annotations

import contextlib
import itertools
import json
from collections.abc import Iterator
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any
from uuid import UUID, uuid4

import pytest
from moto.server import ThreadedMotoServer

from psc_evidence.pipeline.aws_s3 import S3ObjectStore, TenantKeyFile, aws_client, s3_client
from psc_evidence.pipeline.aws_sqs import SqsStageQueue, sqs_client

REGION = "eu-central-1"
ACCOUNT = "123456789012"  # moto's own
KINDS = ("quarantine", "intermediate", "evidence")
QUEUES = ("scan", "parse", "dlp")
_CELLS = itertools.count(1)  # one per test: the emulator is shared by all


@dataclass
class Aws:
    url: str
    s3: Any
    sqs: Any
    keys_file: Path
    buckets: dict[str, str] = field(default_factory=dict)
    queues: dict[str, str] = field(default_factory=dict)

    def add_tenant(self, tenant: UUID) -> str:
        """Gives the tenant a key; returns its ARN."""
        keys = json.loads(self.keys_file.read_text())
        keys[str(tenant)] = f"arn:aws:kms:{REGION}:{ACCOUNT}:key/mrk-{uuid4().hex}"
        self.keys_file.write_text(json.dumps(keys))
        return str(keys[str(tenant)])

    def store(self, kind: str, client: Any = None) -> S3ObjectStore:
        keys = TenantKeyFile(self.keys_file, REGION, ACCOUNT) if kind == "evidence" else None
        return S3ObjectStore(client or self.s3, self.buckets[kind], ACCOUNT, keys)

    def queue(self) -> SqsStageQueue:
        return SqsStageQueue(self.sqs, self.queues)

    def upload(self, key: str, data: bytes, content_type: str) -> None:
        """As a browser does: S3 then sends its event to the scan queue."""
        self.s3.put_object(Bucket=self.buckets["quarantine"], Key=key, Body=data, ContentType=content_type)

    def keys(self, kind: str) -> list[str]:
        listed = self.s3.list_objects_v2(Bucket=self.buckets[kind])
        return [entry["Key"] for entry in listed.get("Contents", [])]

    def messages(self, queue: str) -> list[dict[str, Any]]:
        """Takes what is visible in the queue."""
        found: list[dict[str, Any]] = []
        while True:
            answer = self.sqs.receive_message(
                QueueUrl=self.queues[queue], AttributeNames=["All"], WaitTimeSeconds=0
            )
            if not answer.get("Messages"):
                return found
            for m in answer["Messages"]:
                self.sqs.delete_message(QueueUrl=self.queues[queue], ReceiptHandle=m["ReceiptHandle"])
                found.append(m)


@pytest.fixture(scope="session")
def emulator() -> Iterator[str]:
    server = ThreadedMotoServer(ip_address="127.0.0.1", port=0, verbose=False)
    server.start()
    host, port = server.get_host_and_port()
    try:
        yield f"http://{host}:{port}"
    finally:
        server.stop()


@pytest.fixture
def aws(emulator: str, tmp_path: Path) -> Aws:
    keys = tmp_path / "tenant-keys.json"
    keys.write_text("{}")
    made = Aws(emulator, s3_client(REGION, emulator), sqs_client(REGION, emulator), keys)
    name = f"psc-cell-{next(_CELLS)}-dev"
    # The emulator now and then drops a connection on a busy machine (twice in CI). The product's
    # clients try once, on purpose; making the buckets may try again.
    setup = aws_client("s3", REGION, attempts=4, emulator=emulator)
    for kind in KINDS:
        made.buckets[kind] = f"{name}-{kind}-{REGION}-{uuid4().hex[:8]}"
        # Repeated after a lost answer, it finds its own bucket.
        with contextlib.suppress(setup.exceptions.BucketAlreadyOwnedByYou):
            setup.create_bucket(
                Bucket=made.buckets[kind], CreateBucketConfiguration={"LocationConstraint": REGION}
            )

    def arn(queue: str) -> str:
        return f"arn:aws:sqs:{REGION}:{ACCOUNT}:{name}-ingest-{queue}"

    for stage in QUEUES:
        redrive = {"deadLetterTargetArn": arn(f"{stage}-dead"), "maxReceiveCount": 3}
        for queue, options in ((f"{stage}-dead", {}), (stage, {"RedrivePolicy": json.dumps(redrive)})):
            made.queues[queue] = made.sqs.create_queue(
                QueueName=f"{name}-ingest-{queue}", Attributes=options
            )["QueueUrl"]
    setup.put_bucket_notification_configuration(
        Bucket=made.buckets["quarantine"],
        NotificationConfiguration={
            "QueueConfigurations": [{"QueueArn": arn("scan"), "Events": ["s3:ObjectCreated:*"]}]
        },
    )
    made.messages("scan")  # S3's test event
    return made
