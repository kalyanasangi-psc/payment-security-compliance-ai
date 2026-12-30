"""The practice website and the gateway in threads of the test, on this machine only."""

from __future__ import annotations

import importlib.util
import socket
import threading
from collections.abc import Callable, Iterator
from datetime import timedelta
from pathlib import Path
from types import ModuleType

import pytest
from signing import Signer

from psc_testing import certificates
from psc_testing.inside.gateway import Gateway, Settings

HOST = "practice.psc.test"


def _website() -> ModuleType:
    path = Path(__file__).parents[1] / "practice" / "website.py"
    spec = importlib.util.spec_from_file_location("website", path)
    assert spec is not None and spec.loader is not None
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


class Practice:
    def __init__(self) -> None:
        self.module = _website()
        self.certificate, key = certificates.make(HOST, timedelta(days=30))
        self.module.contexts(self.certificate + key)
        self.server = self.module.SecureServer(("127.0.0.1", 0), self.module.Shop)
        self.port: int = self.server.server_address[1]
        threading.Thread(target=self.server.serve_forever, daemon=True).start()

    def repair(self, repaired: bool = True) -> None:
        self.module.State.repaired = repaired


@pytest.fixture
def practice() -> Iterator[Practice]:
    site = Practice()
    yield site
    site.server.shutdown()
    site.server.server_close()


Open = Callable[..., tuple[Gateway, int]]


@pytest.fixture
def gateway(practice: Practice) -> Iterator[Open]:
    listeners = []

    def open_one(mode: str = "tunnel", **other: int) -> tuple[Gateway, int]:
        certificate = "".join(certificates.make(HOST, timedelta(hours=1))) if mode == "http" else ""
        numbers = {"per_second": 100, "concurrent": 4, "max_requests": 100, "max_seconds": 60, **other}
        one = Gateway(Settings(mode, HOST, practice.port, "127.0.0.1", certificate=certificate, **numbers))
        listener = socket.create_server(("127.0.0.1", 0))
        listeners.append(listener)

        def run() -> None:
            try:
                one.accept(listener)
            except OSError:
                return

        threading.Thread(target=run, daemon=True).start()
        return one, listener.getsockname()[1]

    yield open_one
    for listener in listeners:
        listener.close()


@pytest.fixture
def signer() -> Signer:
    return Signer()
