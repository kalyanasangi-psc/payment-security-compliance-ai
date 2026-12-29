"""The connection to Claude and what it may cost (ADR-0004 amendment 2). No request leaves the machine."""

from __future__ import annotations

import json
import multiprocessing
import os
from datetime import UTC, datetime
from pathlib import Path
from types import SimpleNamespace
from typing import Any

import anthropic
import httpx2
import pytest

from psc_ai_orchestrator.gateway.adapters.anthropic_api import AnthropicApi, wire_schema
from psc_ai_orchestrator.gateway.audit import TraceRecord
from psc_ai_orchestrator.gateway.budget import BudgetLedger, Budgets
from psc_ai_orchestrator.gateway.gateway import Gateway
from psc_ai_orchestrator.gateway.prompts import PromptRegistry
from psc_ai_orchestrator.gateway.schemas import TASK_SCHEMAS, DraftFinding
from psc_ai_orchestrator.gateway.spend import SpendFile, SpendFileError
from psc_ai_orchestrator.gateway.types import GatewayError, GatewayRequest, Instruction

MODEL = "claude-opus-5-5"
REQUEST = GatewayRequest("draft_finding", (Instruction("draft_finding_task"),), "thread", "tenant", "version")


def _valid() -> str:
    return json.dumps(
        {"proposedStatus": "insufficient_evidence", "rationale": "Too little.", "confidence": 0.8}
    )


class Provider:
    """Answers like the SDK's client; an exception in the queue is raised."""

    def __init__(self, *answers: Any) -> None:
        self.answers = list(answers)
        self.requests: list[dict[str, Any]] = []
        self.messages = self

    def create(self, **request: Any) -> Any:
        self.requests.append(request)
        answer = self.answers.pop(0)
        if isinstance(answer, Exception):
            raise answer
        return answer


def answer(text: str = "", stop: str = "end_turn", tokens: tuple[int, int] = (1000, 500)) -> Any:
    content = [SimpleNamespace(type="thinking", thinking=""), SimpleNamespace(type="text", text=text)]
    usage = SimpleNamespace(
        input_tokens=tokens[0],
        output_tokens=tokens[1],
        cache_creation_input_tokens=None,
        cache_read_input_tokens=0,
    )
    return SimpleNamespace(content=content, usage=usage, stop_reason=stop, model=MODEL)


def status(code: int) -> anthropic.APIStatusError:
    request = httpx2.Request("POST", "https://api.anthropic.com/v1/messages")
    return anthropic.APIStatusError("no", response=httpx2.Response(code, request=request), body=None)


def gateway(provider: Provider, spend: SpendFile | None = None) -> tuple[Gateway, list[TraceRecord]]:
    records: list[TraceRecord] = []
    adapter = AnthropicApi(MODEL, Path("unused"), client=provider)
    built = Gateway(adapter, PromptRegistry(), BudgetLedger(Budgets(), spend), sleep=lambda s: None)
    return built, records


def test_a_call_names_the_schema_and_no_setting_the_model_rejects() -> None:
    provider = Provider(answer(_valid()))
    built, records = gateway(provider)
    response = built.complete(REQUEST, DraftFinding, observe=records.append)
    (request,) = provider.requests
    assert set(request) == {"model", "system", "messages", "max_tokens", "output_config"}
    assert request["output_config"]["format"]["type"] == "json_schema"
    assert response.cost_micros == 1000 * 4 + 500 * 20 == records[0].cost_micros
    assert records[0].outcome == "ok" and records[0].attempts == 1


def test_the_schema_sent_has_no_free_form_part() -> None:
    for model in TASK_SCHEMAS.values():
        text = json.dumps(wire_schema(model.model_json_schema()))
        assert "toolRequests" not in text and "ToolRequest" not in text
        assert '"additionalProperties": true' not in text


@pytest.mark.parametrize(
    ("first", "code", "calls"),
    [
        (answer(stop="refusal"), "MODEL_REFUSED", 1),
        (answer('{"proposedStatus": "sat', stop="max_tokens"), "OUTPUT_INVALID", 1),
        (status(400), "MODEL_UNAVAILABLE", 1),
        (status(401), "MODEL_UNAVAILABLE", 1),
        (anthropic.APITimeoutError(httpx2.Request("POST", "https://x.test")), "MODEL_UNAVAILABLE", 1),
    ],
)
def test_an_unusable_answer_is_not_paid_twice(first: Any, code: str, calls: int) -> None:
    provider = Provider(first, answer(_valid()))
    built, records = gateway(provider)
    with pytest.raises(GatewayError) as e:
        built.complete(REQUEST, DraftFinding, observe=records.append)
    assert e.value.code == code == records[0].outcome and len(provider.requests) == calls
    assert records[0].cost_micros > 0  # it may have been charged


def test_throttling_and_a_broken_schema_are_tried_again() -> None:
    provider = Provider(status(529), status(429), answer(_valid()))
    gateway(provider)[0].complete(REQUEST, DraftFinding)
    assert len(provider.requests) == 3
    provider = Provider(answer(_valid(), stop="schema_enforcement_failed"), answer(_valid()))
    assert gateway(provider)[0].complete(REQUEST, DraftFinding).attempts == 2


def test_every_request_that_may_have_been_charged_counts(tmp_path: Path) -> None:
    once, records = gateway(Provider(status(400)))
    with pytest.raises(GatewayError):
        once.complete(REQUEST, DraftFinding, observe=records.append)
    built, _ = gateway(Provider(status(500), status(500), status(500)))
    with pytest.raises(GatewayError):
        built.complete(REQUEST, DraftFinding, observe=records.append)
    assert records[1].cost_micros == 3 * records[0].cost_micros > 0
    assert built._ledger.used("thread") == 3 * once._ledger.used("thread")
    # Too busy to do any work: nothing is charged.
    busy, _ = gateway(Provider(status(429), status(529), answer(_valid())))
    busy.complete(REQUEST, DraftFinding, observe=records.append)
    assert records[2].cost_micros == 1000 * 4 + 500 * 20 and busy._ledger.used("thread") == 1500


def test_a_retry_stops_at_the_limit() -> None:
    provider = Provider(status(500), answer(_valid()))
    built, records = gateway(provider)
    built._ledger._budgets = Budgets(per_run_tokens=20_000)
    with pytest.raises(GatewayError) as e:
        built.complete(REQUEST, DraftFinding, observe=records.append)
    assert e.value.code == "BUDGET_EXCEEDED" and len(provider.requests) == 1


def test_negative_usage_is_not_a_credit() -> None:
    built, records = gateway(Provider(answer(_valid(), tokens=(-5000, -5000))))
    built.complete(REQUEST, DraftFinding, observe=records.append)
    assert records[0].cost_micros > 0 and built._ledger.used("thread") > 0


def test_settings_of_the_environment_do_not_redirect_the_calls(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    key = tmp_path / "key"
    key.write_text("synthetic\n")
    monkeypatch.setenv("ANTHROPIC_BASE_URL", "https://elsewhere.example.test")
    monkeypatch.setenv("ANTHROPIC_CUSTOM_HEADERS", "X-Extra: 1")
    monkeypatch.setenv("ANTHROPIC_LOG", "debug")
    monkeypatch.setenv("HTTPS_PROXY", "http://proxy.example.test:3128")
    client = AnthropicApi(MODEL, key)._client
    assert str(client.base_url).startswith("https://api.anthropic.com") and client.max_retries == 0
    assert client.api_key == "synthetic" and "X-Extra" not in client.default_headers
    assert client._client.trust_env is False and not any(client._client._mounts.values())
    assert not [name for name in os.environ if name.startswith("ANTHROPIC_")]


def test_a_model_without_a_price_is_refused() -> None:
    with pytest.raises(ValueError):
        AnthropicApi("claude-unknown", Path("unused"), client=Provider())


# ---------- The month's limit ----------


def test_the_limit_stops_calls_and_survives_a_restart(tmp_path: Path) -> None:
    file = tmp_path / "spend.json"
    provider = Provider(*[answer(_valid()) for _ in range(9)])
    first = SpendFile(file, 340_000)  # room for one worst case of about 0.32 dollars
    gateway(provider, first)[0].complete(REQUEST, DraftFinding)
    assert first.spent_micros() == 14_000
    again = SpendFile(file, 340_000)
    assert again.spent_micros() == 14_000
    again.reserve("version", 10, 20_000, 10**9)
    with pytest.raises(GatewayError) as e:
        gateway(provider, again)[0].complete(REQUEST, DraftFinding)
    assert e.value.code == "BUDGET_EXCEEDED" and len(provider.requests) == 1


def test_an_assessment_does_not_get_a_new_budget_after_a_restart(tmp_path: Path) -> None:
    file = tmp_path / "spend.json"
    assert SpendFile(file, 100).reserve("a", 60, 0, 100) is not None
    assert SpendFile(file, 100).reserve("a", 60, 0, 100) is None
    assert SpendFile(file, 100).reserve("b", 60, 0, 100) is not None


def test_a_new_month_starts_at_nothing_but_a_clock_that_steps_back_does_not(tmp_path: Path) -> None:
    now = [datetime(2026, 12, 31, 23, 59, tzinfo=UTC)]
    spend = SpendFile(tmp_path / "s", 100, clock=lambda: now[0])
    late = spend.reserve("a", 1, 100, 100)
    now[0] = datetime(2027, 1, 1, tzinfo=UTC)
    assert late is not None and spend.reserve("a", 1, 90, 100) is not None
    spend.settle(late, 1, 5)  # belongs to December
    assert spend.spent_micros() == 90
    now[0] = datetime(2026, 12, 1, tzinfo=UTC)
    assert spend.spent_micros() == 90 and spend.reserve("a", 1, 20, 100) is None


@pytest.mark.parametrize("content", ["", "{", "[]", '{"month":"2099-01","micros":-5,"assessments":{}}'])
def test_a_damaged_file_stops_model_calls(tmp_path: Path, content: str) -> None:
    file = tmp_path / "spend.json"
    spend = SpendFile(file, 10**9)
    file.write_text(content)
    provider = Provider(answer(_valid()))
    with pytest.raises(GatewayError) as e:
        gateway(provider, spend)[0].complete(REQUEST, DraftFinding)
    assert e.value.code == "BUDGET_EXCEEDED" and provider.requests == []
    with pytest.raises(SpendFileError):
        SpendFile(file, 1)


def _reserve_many(path: str, results: Any) -> None:
    spend = SpendFile(Path(path), 100)
    results.put(sum(spend.reserve("a", 1, 10, 1000) is not None for _ in range(20)))


def test_two_programs_cannot_spend_the_same_money(tmp_path: Path) -> None:
    context = multiprocessing.get_context("spawn")
    results = context.Queue()
    programs = [context.Process(target=_reserve_many, args=(str(tmp_path / "s"), results)) for _ in range(3)]
    for program in programs:
        program.start()
    granted = [results.get(timeout=30) for _ in programs]
    for program in programs:
        program.join()
    assert sum(granted) == 10 and SpendFile(tmp_path / "s", 100).spent_micros() == 100
