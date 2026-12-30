"""Real containers. Run by `make testing-check`, which builds the images first."""

from __future__ import annotations

import json
import os
import subprocess
import time
from collections.abc import Iterator
from dataclasses import dataclass
from datetime import timedelta

import pytest

from psc_testing import certificates
from psc_testing.containers import ISOLATED, Cell, Docker, remove_all

HOST = "practice.psc.test"
INSTANCE = f"psc-testing-check-{os.getpid()}"
ZAP = "ghcr.io/zaproxy/zaproxy@sha256:d0fa70b1d435b883ed66ab97f8b50a5406dc75e9fbaeef80a8884293c8f9437c"


def docker(*arguments: str) -> str:
    done = subprocess.run(["docker", *arguments], capture_output=True, text=True, check=True)  # noqa: S603, S607
    return done.stdout.strip()


@dataclass
class World:
    docker: Docker
    inside: str
    network: str
    website: str
    certificate: str
    control: str

    def cell(self, job: str = "a", network: str | None = None) -> Cell:
        return Cell(self.docker, INSTANCE, job, network or self.network, self.website)


@pytest.fixture(scope="session")
def world() -> Iterator[World]:
    network, website = f"{INSTANCE}-site-net", f"{INSTANCE}-site"
    certificate, key = certificates.make(HOST, timedelta(days=30))
    docker("network", "create", "--internal", "--opt", f"{ISOLATED}=isolated", network)
    try:
        docker(
            "create", "--interactive", "--name", website, "--publish", "127.0.0.1::8080",
            "psc-testing-practice",
        )  # fmt: skip
        docker("network", "connect", network, website)
        program = subprocess.Popen(["docker", "start", "-ai", website], stdin=subprocess.PIPE)  # noqa: S603, S607
        assert program.stdin is not None
        program.stdin.write(json.dumps({"certificate": certificate + key}).encode() + b"\n")
        program.stdin.close()
        time.sleep(1.5)
        inside = docker("image", "inspect", "psc-testing-inside", "--format", "{{.Id}}")
        control = docker("port", website, "8080").splitlines()[0]
        yield World(Docker(), inside, network, website, certificate, control)
    finally:
        remove_all(Docker(), INSTANCE)
        docker("rm", "--force", website)
        docker("network", "rm", network)


@pytest.fixture(autouse=True)
def nothing_left(world: World) -> Iterator[None]:
    yield
    assert docker("ps", "-aq", "--filter", f"label=psc.testing={INSTANCE}") == ""
    assert docker("network", "ls", "-q", "--filter", f"label=psc.testing={INSTANCE}") == ""
