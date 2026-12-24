"""orjson's serializer and parser are blocked: the basis of the scan exception (ci-cd/trivyignore.yaml)."""

from __future__ import annotations

import os
import subprocess  # noqa: S404 - a fresh interpreter, so the import order is under control
import sys

import pytest

# Representative calls, and then a search for any module-level name that still holds a real function, with
# every module of the installed libraries that uses orjson loaded.
_ATTEMPTS = """
import sys, orjson, langgraph_sdk._sync.http, langgraph_sdk._async.http
import langgraph_sdk.errors, langgraph_sdk.sse
from langgraph_sdk.stream.transport import http, sync_http, sync_ws, ws
from psc_ai_orchestrator import orjson_block
from langsmith._internal import _orjson, _serde
from psc_ai_orchestrator.orjson_block import OrjsonBlockedError
blocked = 0
for call in (
    lambda: orjson.dumps([]), lambda: orjson.loads(b"[]"),
    lambda: orjson.orjson.dumps([]), lambda: orjson.orjson.loads(b"[]"),
    lambda: _orjson.dumps([]), lambda: _orjson.loads(b"[]"),
    lambda: langgraph_sdk._sync.http.orjson.dumps([]), lambda: langgraph_sdk._async.http.orjson.loads(b"[]"),
):
    try:
        call()
    except OrjsonBlockedError:
        blocked += 1
left = [
    (key, name) for key, module in list(sys.modules.items()) if key != orjson_block.__name__
    for name, value in list(getattr(module, "__dict__", {}).items())
    if any(value is original for original in orjson_block._ORIGINALS)
]
print(blocked, left)
"""


@pytest.mark.parametrize(
    "first",
    [
        "import psc_ai_orchestrator.server",
        # A library loaded before the service must not keep the real functions.
        "import langsmith._internal._orjson; import psc_ai_orchestrator.server",
    ],
)
def test_orjson_is_blocked_however_it_is_reached(first: str) -> None:
    out = subprocess.run(  # noqa: S603 - fixed argv
        [sys.executable, "-I", "-c", first + _ATTEMPTS],
        capture_output=True, text=True, check=True, timeout=60, env=dict(os.environ),
    )  # fmt: skip
    assert out.stdout.strip() == "8 []"
    assert out.stderr.count("SECURITY: orjson call blocked") == 8
