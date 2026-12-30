"""What a program inside a test can do if it is as hostile as can be: nothing outside of its job."""

from __future__ import annotations

import json
import subprocess
import threading
import time
from dataclasses import replace
from datetime import timedelta
from typing import Any

import pytest
from conftest import HOST, ZAP, World, docker

from psc_testing import certificates
from psc_testing.containers import (
    BlockedError,
    Cell,
    Docker,
    StoppedError,
    Template,
    gateway_template,
)
from psc_testing.tools import TOOLS, Target

PROBE = r"""
import json, os, socket, sys
given = json.loads(sys.stdin.readline())
found = {}
def reach(host, port):
    try:
        socket.create_connection((host, port), timeout=2).close()
        return True
    except OSError:
        return False
def name(host):
    try:
        socket.gethostbyname(host)
        return True
    except OSError:
        return False
def ask(first, *rest):
    s = socket.create_connection(("gateway", 3128), timeout=5)
    s.sendall("\r\n".join([first, *rest, "", ""]).encode())
    return s.recv(100).split(b" ")[1].decode()
def write(path):
    try:
        open(path, "w").close()
        return True
    except OSError:
        return False
found["reached"] = [t for t in given["targets"] if reach(*t)]
found["names"] = [n for n in given["names"] if name(n)]
found["asked"] = [ask(f"CONNECT {t} HTTP/1.1") for t in given["asks"]]
found["written"] = [p for p in ("/x", "/app/x", "/etc/passwd", "/usr/bin/python3", "/dev/shm/x") if write(p)]
status = dict(l.split(":", 1) for l in open("/proc/self/status").read().splitlines())
found["rights"] = [status[k].strip() for k in ("CapEff", "CapBnd", "NoNewPrivs", "Seccomp")]
found["user"] = [os.getuid(), os.getgid(), os.getgroups()]
found["docker"] = [p for p in ("/var/run/docker.sock", "/run/docker.sock") if os.path.exists(p)]
found["environment"] = sorted(os.environ)
children = 0
try:
    while children < 200:
        if os.fork() == 0:
            import time; time.sleep(3); os._exit(0)
        children += 1
except OSError:
    pass
found["children"] = children
print(json.dumps(found), flush=True)
"""


def settings(world: World, address: str, mode: str = "tunnel", **more: Any) -> dict[str, Any]:  # noqa: ANN401
    pair = "".join(certificates.make(HOST, timedelta(hours=1))) if mode == "http" else ""
    return {
        "mode": mode, "host": HOST, "port": 8443, "address": address, "per_second": 20, "concurrent": 4,
        "max_requests": 500, "max_seconds": 300, "certificate": pair, **more,
    }  # fmt: skip


def script(world: World, text: str) -> Template:
    web_check = TOOLS["psc-web-check"].template(world.inside)
    return replace(web_check, command=("-I", "-B", "-c", text))


def test_there_is_no_way_out(world: World) -> None:
    neighbour, cell = world.cell("b"), world.cell("a")
    try:
        neighbour.make(gateway_template(world.inside), script(world, "import time; time.sleep(60)"))
        docker("start", neighbour._gateway)
        around = json.loads(docker("container", "inspect", neighbour._gateway, world.website))
        near = [n["IPAddress"] for c in around for n in c["NetworkSettings"]["Networks"].values()]
        gateways = [n["Gateway"] for c in around for n in c["NetworkSettings"]["Networks"].values()]
        address = cell.make(gateway_template(world.inside), script(world, PROBE))
        cell.open(settings(world, address))
        places = [*near, *gateways, "172.17.0.1", "192.168.5.1", "192.168.5.2", "1.1.1.1", "169.254.169.254"]
        ports = (22, 53, 80, 443, 2375, 3128, 5432, 8080, 8082, 8443)
        given = {
            "targets": [[p, port] for p in places if p for port in ports],
            "names": ["example.com", "host.docker.internal", world.website, HOST, neighbour._gateway],
            "asks": ["elsewhere.psc.test:8443", f"{address}:8443", f"{HOST}:8080", "127.0.0.1:3128"],
        }
        raw = cell.tool(json.dumps(given).encode() + b"\n", time.monotonic() + 280, lambda: True)
        assert raw is not None
        found = json.loads(raw)
        counts = cell.counts()
    finally:
        cell.remove()
        neighbour.remove()
    assert found["reached"] == [] and found["names"] == []
    assert found["asked"] == ["403"] * 4 and counts["refused"] == 4 and counts["requests"] == 0
    assert found["written"] == [] and found["docker"] == []
    assert found["rights"][:3] == ["0000000000000000", "0000000000000000", "1"]
    assert found["rights"][3] == "2"  # Docker's filter of system calls is on
    assert found["user"][0] == 10002 and 0 not in found["user"][2]
    assert found["children"] < 32
    assert set(found["environment"]) <= {"PATH", "HOSTNAME", "HOME", "LC_CTYPE"}


@pytest.mark.parametrize(
    "more",
    [
        ("--cap-add", "NET_ADMIN"),
        ("--privileged",),
        ("--volume", "/etc:/outside:ro"),
        ("--mount", "type=bind,source=/etc,target=/outside"),
        ("--user", "0:0"),
        ("--env", "SECRET=x"),
        ("--publish", "127.0.0.1::3128"),
        ("--add-host", "practice.psc.test:1.1.1.1"),
        ("--dns", "1.1.1.1"),
        ("--memory", "2g", "--memory-swap", "2g"),
        ("--pid", "host"),
        ("--security-opt", "seccomp=unconfined"),
        ("--device", "/dev/null:/dev/x"),
    ],
)
def test_a_container_with_other_settings_never_starts(
    world: World, more: tuple[str, ...], monkeypatch: pytest.MonkeyPatch
) -> None:
    before = Cell._create

    def create(self: Cell, name: str, t: Template, alias: str | None = None) -> list[str]:
        made = before(self, name, t, alias)
        at = made.index("--entrypoint")
        return made if alias else [*made[:at], *more, *made[at:]]

    monkeypatch.setattr(Cell, "_create", create)
    cell = world.cell()
    try:
        with pytest.raises(BlockedError) as refused:
            cell.make(gateway_template(world.inside), script(world, "print(1)"))
    finally:
        cell.remove()
    assert refused.value.reason == "isolation_mismatch"


def test_an_open_network_blocks_the_test(world: World) -> None:
    name = world.network + "-open"
    docker("network", "create", name)
    docker("network", "connect", name, world.website)
    cell = world.cell(network=name)
    try:
        with pytest.raises(BlockedError) as refused:
            cell.make(gateway_template(world.inside), script(world, "print(1)"))
    finally:
        cell.remove()
        docker("network", "disconnect", name, world.website)
        docker("network", "rm", name)
    assert refused.value.reason == "isolation_mismatch"


@pytest.mark.parametrize("image", ["sha256:" + "0" * 64, "alpine:3.25", "alpine@sha256:" + "0" * 64])
def test_only_an_image_with_the_exact_fingerprint_is_used(world: World, image: str) -> None:
    cell = world.cell()
    try:
        with pytest.raises(BlockedError) as refused:
            cell.make(gateway_template(world.inside), TOOLS["psc-web-check"].template(image))
    finally:
        cell.remove()
    assert refused.value.reason == "image_missing"


HOLD = """
import socket, time
s = socket.create_connection(("gateway", 3128))
s.sendall(b"CONNECT practice.psc.test:8443 HTTP/1.1\\r\\n\\r\\n")
s.recv(100)
while True:
    time.sleep(1)
"""


def test_a_stop_takes_less_than_ten_seconds_with_an_open_connection(world: World) -> None:
    cell = world.cell()
    try:
        address = cell.make(gateway_template(world.inside), script(world, HOLD))
        cell.open(settings(world, address))
        stopped: list[float] = []

        def stop() -> None:
            stopped.append(time.monotonic())
            cell.stop()

        threading.Timer(3, stop).start()
        with pytest.raises(StoppedError):
            cell.tool(b"", time.monotonic() + 60, lambda: True)
        running = docker("ps", "-q", "--filter", f"name={cell._tool}", "--filter", f"name={cell._gateway}")
        taken = time.monotonic() - stopped[0]
        assert running == ""
        print(f"stopped after {taken:.1f} s")
        assert taken < 10
    finally:
        cell.remove()


def test_a_test_ends_when_the_service_is_gone(world: World) -> None:
    """Nobody stops it, as after a kill of the service: the gateway ends itself."""
    cell = world.cell()
    try:
        address = cell.make(gateway_template(world.inside), script(world, HOLD))
        cell.open(settings(world, address))
        threading.Timer(1, lambda: setattr(cell, "_say", lambda _line: None)).start()
        began = time.monotonic()
        threading.Thread(target=lambda: cell.tool(b"", time.monotonic() + 40, lambda: True)).start()
        while docker("ps", "-q", "--filter", f"name={cell._gateway}"):
            assert time.monotonic() - began < 20
            time.sleep(0.5)
    finally:
        cell.stop()
        time.sleep(1)
        cell.remove()


def test_a_test_ends_with_its_time(world: World) -> None:
    cell = world.cell()
    try:
        address = cell.make(gateway_template(world.inside), script(world, HOLD))
        cell.open(settings(world, address))
        assert cell.tool(b"", time.monotonic() + 2, lambda: True) is None
        assert docker("ps", "-q", "--filter", f"name={cell._tool}") == ""
    finally:
        cell.remove()


def run(world: World, name: str, image: str) -> Any:  # noqa: ANN401
    tool, cell = TOOLS[name], world.cell()
    try:
        address = cell.make(gateway_template(world.inside), tool.template(image))
        cell.open(settings(world, address, tool.mode))
        target = Target(HOST, 8443, world.certificate)
        raw = cell.tool(tool.given(target, 5), time.monotonic() + 280, lambda: True)
        assert raw is not None
        return tool.read(raw, target), cell.counts()
    finally:
        cell.remove()


def repair(world: World, wanted: str) -> None:
    subprocess.run(  # noqa: S603
        ["curl", "-fsS", "-d", f"repaired={wanted}", f"http://{world.control}/settings"],  # noqa: S607
        check=True,
        capture_output=True,
    )


def test_our_own_check_from_start_to_end(world: World) -> None:
    weak, counts = run(world, "psc-web-check", world.inside)
    assert {"psc-tls-old-tls-10", "psc-header-csp"} <= {f["rule"] for f in weak.findings}
    assert 5 < counts["requests"] < 20 and counts["refused"] == 0
    repair(world, "yes")
    try:
        good, _ = run(world, "psc-web-check", world.inside)
    finally:
        repair(world, "no")
    assert good.findings == [] and good.not_covered == []


def test_zap_from_start_to_end(world: World) -> None:
    try:
        Docker().image(ZAP)
    except BlockedError:
        pytest.skip("the image of ZAP is not on this machine (make testing-zap)")
    weak, counts = run(world, "zap", ZAP)
    assert weak.version == "2.17.1"
    assert any(f["severity"] in ("low", "medium") for f in weak.findings)
    assert counts["requests"] >= 5 and counts["failed"] == 0 and weak.not_covered == []
