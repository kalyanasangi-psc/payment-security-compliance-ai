"""Everything that would leave for Anthropic, recorded where the provider's own library sends it
(ADR-0004 amendment 2): requirement text, cleaned evidence text, chat messages, answers people confirmed
and rule results, and nothing else."""

from __future__ import annotations

import json
import re
from pathlib import Path
from typing import Any

import anthropic
import httpx2
import pytest
from support.fake_core import TEXT
from support.harness import Harness
from support.synthetic import test_pan
from support.world import World, build_world

from psc_ai_orchestrator.gateway.adapters.anthropic_api import BASE_URL, AnthropicApi
from psc_ai_orchestrator.gateway.adapters.fake import FakeLlm
from psc_ai_orchestrator.gateway.render import data_blocks
from psc_ai_orchestrator.gateway.types import AdapterMessage, AdapterRequest

RID = "SDS-1.3"
BLOCKS = {
    "requirement",
    "today",
    "evidence",
    "rule_results",
    "requirement_status",
    "questions",
    "known_facts",
    "chat_message",
    "proposal",
    "confirmed_facts",
}
_UUID = re.compile(r"[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")


class Recorder:
    """Stands where the network is; answers with what the simulated model says."""

    def __init__(self) -> None:
        self.sent: list[httpx2.Request] = []
        self._model = FakeLlm()

    def __call__(self, request: httpx2.Request) -> httpx2.Response:
        self.sent.append(request)
        body = json.loads(request.content)
        said = self._model.invoke(
            AdapterRequest(
                model_id=body["model"],
                system=body["system"],
                messages=tuple(AdapterMessage(m["role"], m["content"]) for m in body["messages"]),
                max_tokens=body["max_tokens"],
                output_schema=body["output_config"]["format"]["schema"],
            )
        )
        return httpx2.Response(
            200,
            json={
                "id": "msg_test",
                "type": "message",
                "role": "assistant",
                "model": body["model"],
                "content": [{"type": "text", "text": said.text}],
                "stop_reason": "end_turn",
                "stop_sequence": None,
                "usage": {"input_tokens": 100, "output_tokens": 50},
            },
        )


def _record(world: World) -> tuple[list[httpx2.Request], list[str]]:
    """All workflows with the real library; the requests, and what must not be in them."""
    recorder = Recorder()
    client = anthropic.Anthropic(
        api_key="test-only",
        base_url=BASE_URL,
        max_retries=0,
        http_client=httpx2.Client(transport=httpx2.MockTransport(recorder)),
    )
    harness = Harness(world, adapter=AnthropicApi("claude-opus-5-5", Path("unused"), client=client))
    evidence = world.placeholders["ownEvidence"]
    tenant = world.a
    secret = [tenant.tenant_id, tenant.product_id, tenant.version.version_id, tenant.version.assessment_id]
    secret += [tenant.manager.user_id, tenant.manager.membership_id]
    try:
        for graph, subject in (
            ("validation_gaps", None),
            ("verification", RID),
            ("discovery", None),
            ("scoping_applicability", None),
        ):
            if graph == "scoping_applicability":
                for status in tenant.version.statuses.values():
                    status.applicability, status.set_by = "undetermined", None
            given = {} if graph == "scoping_applicability" else {"evidenceIds": evidence}
            run, handle = harness.start(tenant, graph, given, subject=subject)
            assert handle.status in ("completed", "interrupted")
            secret += [run.run_id, run.thread_id, world.core.mint(run)]
    finally:
        harness.close()
    return recorder.sent, secret


def _everything(sent: list[httpx2.Request]) -> str:
    return "\n".join(
        f"{r.method} {r.url}\n{dict(r.headers)}\n{json.dumps(json.loads(r.content), ensure_ascii=False)}"
        for r in sent
    )


@pytest.fixture
def world() -> World:
    return build_world()


def test_only_the_agreed_data_leaves(world: World) -> None:
    record = world.core.evidence[world.placeholders["ownEvidence"]]
    pan = test_pan()
    # The upload's DLP check would have stopped it; the service checks again.
    record.pages = [f"{TEXT}Card on the form: {pan}\n"]
    hidden = {
        "sourceResource": "Jane-Example-Blue-River.pdf",
        "collector": {"identity": "jane@blue-river.example.test"},
        "organization": "Blue River Payments",
    }
    record.provenance.update(hidden)
    said = world.core.say(world.a.version, f"The vault stores demo data: yes. Old card {pan}")
    world.core.declare(world.a.version, "component.stores_demo_data", True, "Card vault")
    sent, secret = _record(world)
    secret += [said, *world.placeholders.values()]
    secret.remove(world.placeholders["requirement"])
    secret.remove(world.placeholders["concludedRequirement"])
    text = _everything(sent)
    assert "The yearly key review was performed." in text  # it did read the evidence
    assert "The vault stores demo data" in text and "Card vault" in text  # and the chat and the answers
    # Guidance of a pack is not among the data agreed for an outside provider.
    assert "Synthetic guidance" not in text
    assert not _UUID.search(text)  # short names, no ids at all
    for value in [*secret, pan, "Jane", "jane@", "Blue River", "Blue-River", "blue-river", ".pdf"]:
        assert value not in text, value
    for request in sent:
        assert str(request.url) == f"{BASE_URL}/v1/messages"
        body: dict[str, Any] = json.loads(request.content)
        assert set(body) == {"model", "system", "messages", "max_tokens", "output_config"}
        assert "evidence" not in {label for label, _, _ in data_blocks(body["system"])}
        for message in body["messages"]:
            assert {label for label, _, _ in data_blocks(message["content"])} <= BLOCKS
