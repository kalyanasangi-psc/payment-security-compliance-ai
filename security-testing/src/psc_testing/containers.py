"""One test, alone in its containers (ADR-0012 amendment 1).

Two containers and a network of their own for every job. The one with the tool reaches only the gateway;
the gateway reaches only the network of the practice website. Both networks are closed: they have no way to
this machine, to the internet or to a name server. The containers have no rights, no secrets, no files of
this machine and a file system they cannot change, and are not root.

Before anything starts, the settings are read back from Docker and compared with what was wanted. Only this
module talks to Docker, with fixed templates: nothing of a job becomes part of a command line except the
identity of its image and numbers.
"""

from __future__ import annotations

import json
import os
import re
import subprocess
import threading
import time
from collections.abc import Callable
from dataclasses import dataclass
from typing import IO, Any

ISOLATED = "com.docker.network.bridge.gateway_mode_ipv4"
LABEL = "psc.testing"
GATEWAY = "gateway"
GATEWAY_PORT = 3128
MAX_OUTPUT = 8 * 1024 * 1024
MIB = 1024 * 1024
MIN_DOCKER = 28
_NAME = re.compile(r"[a-z0-9][a-z0-9-]{0,60}")
_IMAGE = re.compile(r"(?:[a-z0-9./-]+@)?sha256:[a-f0-9]{64}")


class BlockedError(Exception):
    """The test cannot run as it was permitted. ``reason`` is one that Core knows."""

    def __init__(self, reason: str) -> None:
        super().__init__(reason)
        self.reason = reason


class StillThereError(Exception):
    """A container could not be removed. Nothing else may run until somebody has looked at it."""


class StoppedError(Exception):
    """Somebody or something stopped the test; it has no result."""


@dataclass(frozen=True)
class Template:
    """How a container is made. Fixed in the code, one for each tool and one for the gateway."""

    image: str
    command: tuple[str, ...]
    user: str
    entrypoint: str
    memory: int  # MiB
    processes: int
    cpus: float
    tmpfs: tuple[tuple[str, str], ...]


def gateway_template(image: str) -> Template:
    return Template(
        image=image,
        command=("-I", "-B", "/app/inside/gateway.py"),
        user="10002:10002",
        entrypoint="python3",
        memory=256,
        processes=128,
        cpus=1.0,
        tmpfs=(("/tmp", "rw,noexec,nosuid,nodev,size=8m,mode=1777"),),  # noqa: S108
    )


Run = Callable[..., "subprocess.CompletedProcess[bytes]"]


class Docker:
    def __init__(self, program: str = "docker") -> None:
        self._program = program
        # The program finds its server by its own settings; nothing else of our surroundings is passed on.
        keep = ("PATH", "HOME", "DOCKER_HOST", "DOCKER_CONTEXT", "DOCKER_CONFIG")
        self._environment = {k: os.environ[k] for k in keep if k in os.environ}

    def run(self, *arguments: str, seconds: float = 60.0) -> str:
        try:
            done = subprocess.run(  # noqa: S603 - fixed templates, no shell
                [self._program, *arguments],
                capture_output=True,
                timeout=seconds,
                env=self._environment,
                check=False,
            )
        except (OSError, subprocess.TimeoutExpired):
            raise BlockedError("isolation_failed") from None
        if done.returncode != 0:
            raise BlockedError("isolation_failed")
        return done.stdout.decode("utf-8", "replace")

    def quietly(self, *arguments: str, seconds: float = 20.0) -> None:
        try:
            self.run(*arguments, seconds=seconds)
        except BlockedError:
            return

    def inspect(self, kind: str, name: str) -> dict[str, Any]:
        found = json.loads(self.run(kind, "inspect", name))
        if not isinstance(found, list) or len(found) != 1 or not isinstance(found[0], dict):
            raise BlockedError("isolation_failed")
        return found[0]

    def attach(self, name: str) -> subprocess.Popen[bytes]:
        try:
            return subprocess.Popen(  # noqa: S603
                [self._program, "start", "--attach", "--interactive", name],
                stdin=subprocess.PIPE,
                stdout=subprocess.PIPE,
                stderr=subprocess.DEVNULL,
                env=self._environment,
            )
        except OSError:
            raise BlockedError("isolation_failed") from None

    def image(self, reference: str) -> str:
        """The identity of an image that is on this machine under exactly this fingerprint."""
        if not _IMAGE.fullmatch(reference):
            raise BlockedError("image_missing")
        try:
            found = self.inspect("image", reference)
        except BlockedError:
            raise BlockedError("image_missing") from None
        known = [found.get("Id"), *(found.get("RepoDigests") or [])]
        if reference not in known:
            raise BlockedError("image_missing")
        return str(found["Id"])


def new_enough(docker: Docker) -> None:
    """Older versions of Docker take the option that closes a network, and ignore it."""
    version = docker.run("version", "--format", "{{.Server.Version}}").strip()
    first = version.partition(".")[0]
    if not first.isdecimal() or int(first) < MIN_DOCKER:
        raise BlockedError("isolation_failed")


def remove_all(docker: Docker, instance: str) -> None:
    """Whatever an earlier run of this program left; it cannot be watched any more."""
    mark = f"label={LABEL}={instance}"
    for name in docker.run("ps", "--all", "--quiet", "--filter", mark).split():
        docker.quietly("rm", "--force", name)
    for name in docker.run("network", "ls", "--quiet", "--filter", mark).split():
        docker.quietly("network", "rm", name)


class Cell:
    """The network and the two containers of one job."""

    def __init__(
        self, docker: Docker, instance: str, job: str, target_network: str, target_container: str
    ) -> None:
        name = f"{instance}-{job}"
        if not all(_NAME.fullmatch(n) for n in (name, target_network, target_container)):
            raise BlockedError("isolation_failed")
        self._docker = docker
        self._label = f"{LABEL}={instance}"
        self._network = f"{name}-net"
        self._gateway = f"{name}-gateway"
        self._tool = f"{name}-tool"
        self._target_network = target_network
        self._target_container = target_container
        self._gateway_program: subprocess.Popen[bytes] | None = None
        self._stopped = threading.Event()

    # ---------- Making it ----------

    def make(self, gateway: Template, tool: Template) -> str:
        """Everything, not started. Gives the address of the target, read from Docker."""
        d = self._docker
        images = d.image(gateway.image), d.image(tool.image)
        d.run(
            "network", "create", "--internal", "--driver", "bridge", "--label", self._label,
            "--opt", f"{ISOLATED}=isolated", self._network,
        )  # fmt: skip
        d.run(*self._create(self._gateway, gateway, alias=GATEWAY))
        d.run("network", "connect", self._target_network, self._gateway)
        d.run(*self._create(self._tool, tool))
        self._compare(self._gateway, gateway, images[0], {self._network, self._target_network})
        self._compare(self._tool, tool, images[1], {self._network})
        self._closed(self._network)
        self._closed(self._target_network)
        return self._target()

    def _create(self, name: str, t: Template, alias: str | None = None) -> list[str]:
        arguments = [
            "create", "--interactive", "--name", name, "--label", self._label, "--pull", "never",
            "--network", self._network, "--user", t.user, "--read-only", "--cap-drop", "ALL",
            "--security-opt", "no-new-privileges", "--ipc", "none", "--restart", "no",
            "--memory", f"{t.memory}m", "--memory-swap", f"{t.memory}m", "--cpus", str(t.cpus),
            "--pids-limit", str(t.processes), "--ulimit", "core=0",
            "--log-driver", "none", "--entrypoint", t.entrypoint,
        ]  # fmt: skip
        for path, options in t.tmpfs:
            arguments += ["--tmpfs", f"{path}:{options}"]
        if alias:
            arguments += ["--network-alias", alias]
        return [*arguments, t.image, *t.command]

    def _compare(self, name: str, t: Template, image: str, networks: set[str]) -> None:
        """What Docker made against what was wanted; any difference and the test does not start."""
        found = self._docker.inspect("container", name)
        host, config = found["HostConfig"], found["Config"]
        inherited = self._docker.inspect("image", t.image)["Config"].get("Env") or []
        same = {
            "image": found["Image"] == image,
            "user": config["User"] == t.user and not t.user.startswith("0"),
            "command": [*(config["Entrypoint"] or []), *(config["Cmd"] or [])] == [t.entrypoint, *t.command],
            "environment": sorted(config.get("Env") or []) == sorted(inherited),
            "read_only": host["ReadonlyRootfs"] is True,
            "rights": host["CapDrop"] == ["ALL"] and not host["CapAdd"] and host["Privileged"] is False,
            "no_new_rights": host["SecurityOpt"] == ["no-new-privileges"],
            "files": not host["Binds"] and not host.get("Mounts") and not host.get("VolumesFrom")
            and not host.get("Devices") and not host.get("DeviceRequests")
            and all(m.get("Type") == "volume" and not m.get("Source") for m in found.get("Mounts") or []),
            "tmpfs": host.get("Tmpfs") == dict(t.tmpfs),
            "limits": host["Memory"] == host["MemorySwap"] == t.memory * MIB
            and host["PidsLimit"] == t.processes and host["NanoCpus"] == int(t.cpus * 1e9),
            "namespaces": host["IpcMode"] == "none" and not host["PidMode"] and not host["UTSMode"]
            and not host["UsernsMode"],
            "ports": not host["PortBindings"] and not host["PublishAllPorts"],
            "names": not host.get("ExtraHosts") and not host.get("Dns") and not host.get("Links"),
            "networks": set(found["NetworkSettings"]["Networks"]) == networks,
        }  # fmt: skip
        if not all(same.values()):
            raise BlockedError("isolation_mismatch")

    def _closed(self, network: str) -> None:
        found = self._docker.inspect("network", network)
        options = found.get("Options") or {}
        if (
            found.get("Internal") is not True
            or found.get("Driver") != "bridge"
            or options.get(ISOLATED) != "isolated"
            or found.get("EnableIPv6") is True
        ):
            raise BlockedError("isolation_mismatch")

    def _target(self) -> str:
        found = self._docker.inspect("container", self._target_container)
        network = found["NetworkSettings"]["Networks"].get(self._target_network)
        if network is None or found["State"]["Running"] is not True or not network["IPAddress"]:
            raise BlockedError("target_unavailable")
        return str(network["IPAddress"])

    # ---------- Running it ----------

    def open(self, settings: dict[str, Any], seconds: float = 20.0) -> None:
        """Starts the gateway and waits until it takes connections."""
        program = self._docker.attach(self._gateway)
        self._gateway_program = program
        self._say(json.dumps(settings).encode() + b"\n")
        line: list[bytes] = []
        reader = threading.Thread(target=lambda: line.append(_stream(program).readline(100)), daemon=True)
        reader.start()
        reader.join(seconds)
        if line != [b"ready\n"]:
            raise BlockedError("isolation_failed")

    def tool(self, given: bytes, ends: float, may_go_on: Callable[[], bool]) -> bytes | None:
        """What the tool wrote; None when its time was over. ``may_go_on`` is asked every half second."""
        program = self._docker.attach(self._tool)
        out = bytearray()

        def read() -> None:
            while part := _stream(program).read1(65536):  # type: ignore[attr-defined]
                if len(out) <= MAX_OUTPUT:
                    out.extend(part)

        reader = threading.Thread(target=read, daemon=True)
        reader.start()
        threading.Thread(target=_give, args=(program, given), daemon=True).start()
        while True:
            reader.join(0.5)
            if self._stopped.is_set() or not may_go_on():
                self.cut()
                raise StoppedError
            self._say(b"\n")
            if not reader.is_alive():
                break
            if time.monotonic() >= ends:
                self.cut()
                return None
        if program.wait(20) != 0 or len(out) > MAX_OUTPUT:
            raise BlockedError("tool_failed")
        return bytes(out)

    def _say(self, line: bytes) -> None:
        """The gateway works only while it hears from here (inside/gateway.py)."""
        program = self._gateway_program
        if program is None or program.stdin is None:
            return
        try:
            program.stdin.write(line)
            program.stdin.flush()
        except OSError:
            return  # it is gone; its end is noticed elsewhere

    def counts(self) -> dict[str, Any]:
        """Ends the gateway and reads what it counted."""
        program = self._gateway_program
        if program is None:
            raise BlockedError("isolation_failed")
        self._docker.run("stop", "--time", "5", self._gateway)
        last = _stream(program).read(4096).decode("ascii", "replace").strip().split("\n")[-1]
        try:
            found = json.loads(last)
        except ValueError:
            raise BlockedError("isolation_failed") from None
        numbers = [found.get("requests"), found.get("refused"), found.get("failed")]
        if not all(type(n) is int and n >= 0 for n in numbers) or type(found.get("limitReached")) is not bool:
            raise BlockedError("isolation_failed")
        return dict(found)

    # ---------- Ending it ----------

    def stop(self) -> None:
        """From another thread: the running test ends as soon as it is noticed."""
        self._stopped.set()

    def cut(self) -> None:
        """First the way out, so that nothing leaves any more, then the programs."""
        self._docker.quietly("network", "disconnect", "--force", self._target_network, self._gateway)
        self._docker.quietly("kill", self._tool, self._gateway)

    def remove(self) -> None:
        """Everything of this job. Raises if a container is still there, or nobody can tell."""
        try:
            for _ in range(2):
                self._docker.quietly("rm", "--force", "--volumes", self._tool)
                self._docker.quietly("rm", "--force", "--volumes", self._gateway)
                if self._gone():
                    break
            else:
                raise StillThereError
            self._docker.quietly("network", "rm", self._network)
        finally:
            if self._gateway_program is not None:
                self._gateway_program.kill()

    def _gone(self) -> bool:
        names = [f"name=^/?{n}$" for n in (self._tool, self._gateway)]
        try:
            left = self._docker.run("ps", "--all", "--quiet", "--filter", names[0], "--filter", names[1])
        except BlockedError:
            return False
        return left.strip() == ""


def _stream(program: subprocess.Popen[bytes]) -> IO[bytes]:
    if program.stdout is None:
        raise BlockedError("isolation_failed")
    return program.stdout


def _give(program: subprocess.Popen[bytes], content: bytes) -> None:
    if program.stdin is None:
        return
    try:
        program.stdin.write(content)
        program.stdin.close()
    except OSError:
        return
