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
from psc_ai_orchestrator.gateway.gateway import AGREED_OUTSIDE
from psc_ai_orchestrator.gateway.render import data_blocks
from psc_ai_orchestrator.gateway.types import AdapterMessage, AdapterRequest

RID = "SDS-1.3"
KEPT_HERE = ("planning_collection", "reporting")
READ_EVIDENCE = ("validation_gaps", "verification", "discovery")
_UUID = re.compile(r"[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")


# Under an agreed label exactly these fields leave. A new one is new data: see the list below.
FIELDS: dict[str, set[str]] = {
    "requirement": {
        "definitionId",
        "evidenceDefinitions",
        "fact",
        "packId",
        "procedureId",
        "procedureTypes",
        "questions",
        "requirementId",
        "shortTitle",
        "testingProcedures",
        "text",
        "title",
        "type",
        "validityDays",
    },
    "today": set(),
    "rule_results": {"rationale", "result", "results", "ruleId", "ruleType", "ruleVersion"},
    "evidence": {"evidenceId", "receivedAt", "text", "trustLevel"},
    "requirement_status": {
        "applicability",
        "approval",
        "critical",
        "evidenceValidation",
        "finding",
        "packId",
        "proposedFinding",
        "requirementId",
    },
    "questions": {"fact", "text", "type"},
    "known_facts": {"component", "components", "environment", "fact", "facts", "state", "value"},
    "chat_message": {"messageId", "role", "text"},
    "proposal": {"component", "requirement", "result"},
    "confirmed_facts": {"answer", "question"},
}


def _fields(content: Any) -> set[str]:
    """Names of all fields, at any depth."""
    if isinstance(content, dict):
        return set(content) | {f for v in content.values() for f in _fields(v)}
    return {f for v in content for f in _fields(v)} if isinstance(content, list) else set()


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
            ("planning_collection", None),
            ("reporting", None),
        ):
            if graph == "scoping_applicability":
                for status in tenant.version.statuses.values():
                    status.applicability, status.set_by = "undetermined", None
            if graph == "reporting":  # it writes about gaps
                next(iter(tenant.version.statuses.values())).finding = "not_satisfied"
            given = {"evidenceIds": evidence} if graph in READ_EVIDENCE else {}
            before = len(recorder.sent)
            run, handle = harness.start(tenant, graph, given, subject=subject)
            assert handle.status in ("completed", "interrupted")
            # The evidence plan and the numbers of a report are not agreed: those two steps go on without.
            assert (len(recorder.sent) > before) == (graph not in KEPT_HERE), graph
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
    seen: dict[str, set[str]] = {}
    for request in sent:
        assert str(request.url) == f"{BASE_URL}/v1/messages"
        body: dict[str, Any] = json.loads(request.content)
        assert set(body) == {"model", "system", "messages", "max_tokens", "output_config"}
        assert "evidence" not in {label for label, _, _ in data_blocks(body["system"])}
        for message in body["messages"]:
            for label, _, content in data_blocks(message["content"]):
                assert label in AGREED_OUTSIDE
                seen.setdefault(label, set()).update(_fields(content))
    assert seen == FIELDS


def test_the_agreed_data_is_the_approved_list() -> None:
    """Changing it means new data leaves the platform: only after the owner's approval (ADR-0004)."""
    approved = "requirement today evidence rule_results requirement_status questions known_facts chat_message"
    assert {*approved.split(), "proposal", "confirmed_facts"} == AGREED_OUTSIDE
