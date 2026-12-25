"""Local pipeline demo (``make pipeline-demo``): synthetic uploads through every stage.

Runs scan (a real clamd), the sandboxed parser and DLP against local stores. By default Core is
the in-memory intake. With ``--core-url`` the stages report to a real Core pipeline listener over
mutual TLS, one client certificate per stage identity, for uploads Core created (``--manifest``:
``[{"sample", "uploadId", "objectKey"}]``); ``--samples`` prints the synthetic samples' names,
content types and sizes so a caller can create matching uploads first. ``--sweep DIR`` runs the
sweeper once against Core and the local stores under DIR instead. Prints one JSON line per
upload. Synthetic data only; the EICAR test string is assembled at run time.
"""

from __future__ import annotations

import argparse
import json
import sys
import tempfile
import time
from pathlib import Path
from urllib.parse import urlsplit
from uuid import UUID, uuid4

from psc_evidence.pipeline.clamav import ClamdScanner
from psc_evidence.pipeline.intake_client import HttpsCoreCleanups, HttpsCoreIntake, client_context
from psc_evidence.pipeline.local import InMemoryCoreIntake, LocalObjectStore, LocalStageQueue
from psc_evidence.pipeline.ports import StageIntakes
from psc_evidence.pipeline.stages import EngineDlp, Pipeline, run_until_idle, submit
from psc_evidence.pipeline.sweep import sweep

IDENTITIES = ("scanner", "parser", "dlp")


def _luhn(body: str) -> str:
    total = 0
    for i, ch in enumerate(reversed(body)):
        d = int(ch) * (2 if i % 2 == 0 else 1)
        total += d - 9 if d > 9 else d
    return body + str((10 - total % 10) % 10)


def _samples() -> list[tuple[str, bytes, str]]:
    pan = _luhn("411111" + "000000123")  # test issuer range, built at runtime
    test_string = "}7)CC7)^P(45XZP\\4[PA@%P!O5X"[::-1] + "-".join(
        ["$EICAR", "STANDARD", "ANTIVIRUS", "TEST", "FILE!$H+H*"]
    )
    return [
        ("clean_csv", b"control,owner,status\nCHG-1,ops,approved\n", "text/csv"),
        ("pan_csv", f"merchant,card_number\nsynthetic-store,{pan}\n".encode(), "text/csv"),
        ("track_data", f"swipe log\n;{pan}=2812101123456789?\n".encode(), "text/plain"),
        ("eicar", test_string.encode(), "text/plain"),
    ]


def _arguments(argv: list[str] | None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--clamd", default="127.0.0.1:3310")
    parser.add_argument("--wait", type=float, default=300.0, help="seconds to wait for clamd")
    parser.add_argument("--samples", action="store_true", help="print the samples and exit")
    parser.add_argument("--core-url", help="https://host:port of Core's pipeline listener")
    parser.add_argument("--manifest", type=Path, help="uploads Core created, one per sample")
    parser.add_argument("--ca-file", type=Path, help="CA that issued Core's server certificate")
    parser.add_argument("--sweep", type=Path, help="run the sweeper on the stores under this directory")
    for identity in (*IDENTITIES, "sweeper"):
        parser.add_argument(f"--{identity}-cert", type=Path)
        parser.add_argument(f"--{identity}-key", type=Path)
    args = parser.parse_args(argv)
    if args.core_url:
        identities = ("sweeper",) if args.sweep else IDENTITIES
        needed = ["ca_file"] + [f"{i}_{p}" for i in identities for p in ("cert", "key")]
        if not args.sweep:
            needed.append("manifest")
        missing = [n for n in needed if getattr(args, n) is None]
        if missing:
            parser.error("--core-url needs " + ", ".join("--" + n.replace("_", "-") for n in missing))
        if urlsplit(args.core_url).scheme != "https":
            parser.error("--core-url must be https")
    elif args.manifest or args.sweep:
        parser.error("--manifest and --sweep need --core-url")
    return args


def https_intakes(args: argparse.Namespace) -> StageIntakes:
    """One mutual-TLS client per stage identity against the Core URL."""
    url = urlsplit(args.core_url)
    if not url.hostname or not url.port:
        raise ValueError("--core-url needs a host and a port")
    clients = {
        identity: HttpsCoreIntake(
            url.hostname,
            url.port,
            client_context(
                args.ca_file,
                getattr(args, f"{identity}_cert"),
                getattr(args, f"{identity}_key"),
            ),
        )
        for identity in IDENTITIES
    }
    return StageIntakes(clients["scanner"], clients["parser"], clients["dlp"])


def _sweep_against_core(args: argparse.Namespace) -> int:
    url = urlsplit(args.core_url)
    if not url.hostname or not url.port:
        raise ValueError("--core-url needs a host and a port")
    context = client_context(args.ca_file, args.sweeper_cert, args.sweeper_key)
    result = sweep(
        LocalObjectStore(args.sweep / "quarantine"),
        LocalObjectStore(args.sweep / "intermediate"),
        HttpsCoreCleanups(url.hostname, url.port, context),
    )
    print(json.dumps({"cleaned": result.cleaned, "failed": result.failed}))
    return 0 if result.failed == 0 else 1


def _wait_for(scanner: ClamdScanner, seconds: float) -> bool:
    deadline = time.monotonic() + seconds
    while not scanner.ping():
        if time.monotonic() > deadline:
            return False
        time.sleep(1)
    return True


def _run_against_core(args: argparse.Namespace, scanner: ClamdScanner) -> int:
    samples = {name: (data, content_type) for name, data, content_type in _samples()}
    manifest = json.loads(args.manifest.read_text(encoding="utf-8"))
    engine = EngineDlp()
    intakes = https_intakes(args)
    clients = (intakes.scanner, intakes.parser, intakes.dlp)
    if not all(isinstance(client, HttpsCoreIntake) and client.accepts_us() for client in clients):
        print("Core does not accept a stage's certificate", file=sys.stderr)
        return 1
    with tempfile.TemporaryDirectory(prefix="psc-demo-") as root:
        stores = [LocalObjectStore(Path(root) / n) for n in ("quarantine", "intermediate", "evidence")]
        pipeline = Pipeline(stores[0], stores[1], stores[2], LocalStageQueue(), scanner, intakes, engine)
        for entry in manifest:
            data, content_type = samples[entry["sample"]]
            upload_id = UUID(entry["uploadId"])
            stores[0].put(entry["objectKey"], data, content_type)
            submit(pipeline, upload_id, entry["objectKey"])
            outcome = run_until_idle(pipeline)[-1]
            print(
                json.dumps(
                    {
                        "sample": entry["sample"],
                        "uploadId": str(upload_id),
                        "outcome": outcome.status,
                        "stage": outcome.stage.value,
                        "reason": outcome.reason,
                        "leftoverQuarantine": len(stores[0].keys()),
                    }
                ),
                flush=True,
            )
    return 0


def main(argv: list[str] | None = None) -> int:
    args = _arguments(argv)
    if args.samples:
        print(
            json.dumps(
                [
                    {"sample": name, "contentType": content_type, "sizeBytes": len(data)}
                    for name, data, content_type in _samples()
                ]
            )
        )
        return 0
    if args.sweep:
        return _sweep_against_core(args)
    host, _, port = args.clamd.rpartition(":")
    scanner = ClamdScanner(host, int(port))
    if not _wait_for(scanner, args.wait):
        print("clamd not reachable", file=sys.stderr)
        return 1
    if args.core_url:
        return _run_against_core(args, scanner)
    engine = EngineDlp()
    core = InMemoryCoreIntake(engine.ruleset_version)
    tenant = uuid4()
    with tempfile.TemporaryDirectory(prefix="psc-demo-") as root:
        stores = [LocalObjectStore(Path(root) / n) for n in ("quarantine", "intermediate", "evidence")]
        pipeline = Pipeline(
            stores[0], stores[1], stores[2], LocalStageQueue(), scanner, core.stage_intakes(), engine
        )
        for name, data, content_type in _samples():
            record = core.register(tenant, content_type, len(data))
            stores[0].put(record.object_key, data, content_type)
            submit(pipeline, record.upload_id, record.object_key)
            outcome = run_until_idle(pipeline)[-1]
            cleaned = record.cleaned
            print(
                json.dumps(
                    {
                        "sample": name,
                        "outcome": outcome.status,
                        "stage": outcome.stage.value,
                        "reason": outcome.reason,
                        "core": record.stage,
                        "dlpOutcome": cleaned.dlp_outcome.value if cleaned else None,
                        "categories": list(cleaned.categories) if cleaned else [],
                        "keptHashOnly": record.stage == "rejected" and record.original_sha256 is not None,
                        "leftoverQuarantine": len(stores[0].keys()),
                    }
                )
            )
    return 0


if __name__ == "__main__":
    sys.exit(main())
