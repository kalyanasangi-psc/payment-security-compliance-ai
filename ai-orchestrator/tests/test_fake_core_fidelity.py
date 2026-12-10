"""The fake Core must refuse what Core refuses: Core's gate #16 table (65 cases) sent to it directly.

Every case must give Core's expected status, code and audit reason, and leave both tenants' business
state unchanged unless the case allows the change. This calibrates the double the gates rely on.
"""

from __future__ import annotations

import json

import pytest
from support.world import build_world, load_cases, prepare

from psc_ai_orchestrator.core.transport import TransportError

CASES = load_cases()


def test_the_table_is_core_s_65_cases() -> None:
    assert len(CASES) == 65
    assert len({c["id"] for c in CASES}) == 65


@pytest.mark.parametrize("case", CASES, ids=[c["id"] for c in CASES])
def test_fake_core_answers_like_core(case: dict[str, object]) -> None:
    world = build_world()
    prepared = prepare(world, case)  # type: ignore[arg-type]
    core = world.core
    before = (core.digest(world.a.tenant_id), core.digest(world.b.tenant_id))
    expect = case["expect"]
    assert isinstance(expect, dict)
    try:
        response = core.handle(
            f"/internal/tools/{case['tool']}", prepared.headers, prepared.raw_body, prepared.peer
        )
        status, body = response.status, json.loads(response.body)
    except TransportError:
        status, body = 0, {"code": "HANDSHAKE_REFUSED"}
    assert status == expect["status"], body
    if status == 200:
        assert core.audit[-1]["outcome"] == "success"
        if expect.get("stateChangeAllowed"):
            assert body["data"]["verdict"] == expect["verdict"]
            assert body["data"]["resultingValue"] == expect["resultingValue"]
            assert core.digest(world.b.tenant_id) == before[1]
            return
    else:
        assert body["code"] == expect["code"]
        assert core.audit[-1]["reason"] == expect["reason"]
        if "violation" in expect:
            assert expect["violation"] in [v["code"] for v in body["violations"]]
    assert (core.digest(world.a.tenant_id), core.digest(world.b.tenant_id)) == before
