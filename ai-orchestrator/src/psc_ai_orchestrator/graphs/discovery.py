"""Discovery graph (HLD §4.2, FR-DISC-01 to 03, FR-ARCH-02), version 0.4.0.

read (chat, known facts, accepted evidence -> model -> save_customer_facts, propose_architecture_version,
post_assistant_message) ->
ask (what is still missing, in the pack's words) -> finish.

The model only finds passages that answer the pack's questions or name systems. Core labels all of it as
inferred, and it counts for nothing until a person confirms it. Which question is still open is decided here
from Core's list of facts, never by the model. Chat, evidence and answers live in one node: nothing of them
is checkpointed.
"""

from __future__ import annotations

import hashlib
from collections.abc import Iterable, Mapping
from typing import Any

from langgraph.graph import END, START, StateGraph
from langgraph.runtime import Runtime

from psc_ai_orchestrator.core.client import ToolRefusedError
from psc_ai_orchestrator.core.models import (
    ArchitectureProposed,
    AskClarificationInput,
    ChatMessage,
    ChatMessages,
    CompleteRunInput,
    CustomerFacts,
    FactSaved,
    FactSource,
    GetChatMessagesInput,
    GetCustomerFactsInput,
    KnownFact,
    MessagePosted,
    PostAssistantMessageInput,
    ProposeArchitectureVersionInput,
    QuestionAsked,
    RunCompleted,
    SaveCustomerFactsInput,
)
from psc_ai_orchestrator.gateway.schemas import DiscoveryNotes, FactFound
from psc_ai_orchestrator.gateway.types import Data, GatewayError, Instruction, Part
from psc_ai_orchestrator.graphs.common import (
    GraphState,
    RunContext,
    RunStoppedError,
    boundary,
    check_state,
    counters,
    stop_on_run_refusal,
)
from psc_ai_orchestrator.graphs.reading import (
    MAX_TEXT,
    IncompleteEvidenceError,
    Reading,
    holds,
    names,
    read_evidence,
)
from psc_ai_orchestrator.guard import text as text_guard

NAME = "discovery"
VERSION = "0.4.0"

MAX_NEW_QUESTIONS = 5  # per run: a person answers a few questions, not a form
MAX_NUMBER = 999_999_999

# Fixed platform texts (never model text).
REPLY = {
    "read": "I have read your messages. Please check what I noted in the list of facts, and confirm or "
    "correct it there.",
    "unread": "I could not work through your messages this time. Please answer the open questions in the "
    "list of facts directly.",
}


def get_facts(ctx: RunContext, step: str) -> CustomerFacts:
    return ctx.tools.call(
        ctx.thread_id,
        "get_customer_facts",
        GetCustomerFactsInput(),
        CustomerFacts,
        step=step,
        log=ctx.log,
    ).data


def _messages(ctx: RunContext, step: str) -> list[ChatMessage]:
    return ctx.tools.call(
        ctx.thread_id, "get_chat_messages", GetChatMessagesInput(), ChatMessages, step=step, log=ctx.log
    ).data.messages


def hashed(value: str) -> str:
    """For step names: a component's name is the customer's word and stays out of them."""
    return hashlib.sha256(value.encode()).hexdigest()[:16]


def _evidence(ctx: RunContext, evidence_ids: list[str]) -> tuple[list[Reading], int]:
    """What can be read completely, and how many pieces could not. Nothing is concluded from their
    absence: what no source answers is asked."""
    readings: list[Reading] = []
    left = MAX_TEXT
    skipped = 0
    for evidence_id in evidence_ids:
        try:
            reading = read_evidence(ctx, [evidence_id], f"read|{ctx.segment}")[0]
        except IncompleteEvidenceError:
            skipped += 1
            continue
        if len(reading.text) > left:
            skipped += 1
            continue
        left -= len(reading.text)
        readings.append(reading)
    return readings, skipped


def unanswered(messages: list[ChatMessage]) -> bool:
    """Whether a person wrote after the assistant's last message."""
    return bool(messages) and messages[-1].role == "person"


def _parts(facts: CustomerFacts, messages: list[ChatMessage], readings: list[Reading]) -> list[Part]:
    parts: list[Part] = [
        Instruction("discovery_task"),
        Data("questions", "platform", [q.model_dump(mode="json") for q in facts.questions]),
        Data(
            "known_facts",
            "untrusted_tenant_content",
            {
                "environment": [f.model_dump(mode="json") for f in facts.environment],
                "components": [
                    c.model_dump(mode="json", include={"component", "facts"}) for c in facts.components
                ],
            },
        ),
    ]
    parts += [
        Data("chat_message", "untrusted_tenant_content", m.model_dump(mode="json", exclude_none=True))
        for m in messages
    ]
    parts += [r.data() for r in readings]
    return parts


def _input(
    found: FactFound, types: Mapping[str, str], people: Mapping[str, str], readings: Mapping[str, Reading]
) -> SaveCustomerFactsInput | None:
    """The note as a tool call, or None when it does not hold: another question, a wrong type, or words
    that do not stand in the source. Core checks all of it again."""
    kind = types.get(found.fact)
    value = found.value
    if kind is None or (found.component is not None) != found.fact.startswith("component."):
        return None
    if value is not None:
        if isinstance(value, bool) != (kind == "boolean"):
            return None
        if not isinstance(value, bool) and not 0 <= value <= MAX_NUMBER:
            return None
    if found.source in readings:
        if not readings[found.source].holds(found.quote):
            return None
        source = FactSource(kind="evidence", ref=found.source, quote=found.quote)
    elif found.source in people:
        if not holds(people[found.source], found.quote):
            return None
        source = FactSource(kind="chat_message", ref=found.source, quote=found.quote)
    else:
        return None
    return SaveCustomerFactsInput(fact=found.fact, component=found.component, value=value, source=source)


class _Sources:
    """Turns what the model read into a source, or None when the words or names do not stand there."""

    def __init__(self, people: Mapping[str, str], readings: Mapping[str, Reading]) -> None:
        self._people = people
        self._readings = readings

    def of(self, ref: str, quote: str, named: Iterable[str] = ()) -> FactSource | None:
        if not all(names(quote, name) for name in named):
            return None
        reading, said = self._readings.get(ref), self._people.get(ref)
        if reading is not None:
            return FactSource(kind="evidence", ref=ref, quote=quote) if reading.holds(quote) else None
        if said is not None and holds(said, quote):
            return FactSource(kind="chat_message", ref=ref, quote=quote)
        return None


def _architecture(notes: DiscoveryNotes, sources: _Sources) -> ProposeArchitectureVersionInput | None:
    """The systems as one tool call, without what does not hold; None when nothing is left. Core checks
    the words and names again and leaves out what is known."""
    parts: dict[str, list[dict[str, Any]]] = {
        "components": [],
        "relationships": [],
        "dataFlows": [],
        "trustBoundaries": [],
    }
    for c in notes.components:
        if (source := sources.of(c.source, c.quote, filter(None, (c.name, c.componentVersion)))) is not None:
            part = c.model_dump(exclude={"source", "quote"}, exclude_none=True)
            parts["components"].append({**part, "source": source})
    for r in notes.connections:
        if (source := sources.of(r.source, r.quote, (r.fromComponent, r.toComponent))) is not None:
            parts["relationships"].append(
                {"from": r.fromComponent, "to": r.toComponent, "type": r.type, "source": source}
            )
    for f in notes.dataFlows:
        if (source := sources.of(f.source, f.quote, f.path)) is not None:
            parts["dataFlows"].append({**f.model_dump(exclude={"source", "quote"}), "source": source})
    for b in notes.trustBoundaries:
        if (source := sources.of(b.source, b.quote, (b.name, *b.members))) is not None:
            parts["trustBoundaries"].append({**b.model_dump(exclude={"source", "quote"}), "source": source})
    return ProposeArchitectureVersionInput.model_validate(parts) if any(parts.values()) else None


def _propose(ctx: RunContext, step: str, proposal: ProposeArchitectureVersionInput) -> bool:
    try:
        return (
            ctx.tools.call(
                ctx.thread_id,
                "propose_architecture_version",
                proposal,
                ArchitectureProposed,
                step=step,
                log=ctx.log,
            ).data.architectureVersionId
            is not None
        )
    except ToolRefusedError as e:
        stop_on_run_refusal(e)
        return False


def _save(ctx: RunContext, step: str, note: SaveCustomerFactsInput) -> bool:
    try:
        return ctx.tools.call(
            ctx.thread_id, "save_customer_facts", note, FactSaved, step=step, log=ctx.log
        ).data.saved
    except ToolRefusedError as e:
        stop_on_run_refusal(e)
        return False


def _post(ctx: RunContext, text: str) -> None:
    fixed = text in REPLY.values()
    try:
        ctx.tools.call(
            ctx.thread_id,
            "post_assistant_message",
            PostAssistantMessageInput(text=text),
            MessagePosted,
            step=f"read|{ctx.segment}|reply|{'fixed' if fixed else 'model'}",
            log=ctx.log,
        )
    except ToolRefusedError as e:
        stop_on_run_refusal(e)
        if not fixed:
            _post(ctx, REPLY["read"])


def read(state: GraphState, runtime: Runtime[RunContext]) -> dict[str, Any]:
    ctx = runtime.context
    boundary(ctx)
    step = f"read|{ctx.segment}"
    last_error = None
    saved = noted = skipped = proposed = 0
    try:
        facts = get_facts(ctx, f"{step}|facts")
        messages = _messages(ctx, f"{step}|chat")
        readings, skipped = _evidence(ctx, state.get("inputEvidence") or [])
    except ToolRefusedError as e:
        stop_on_run_refusal(e)
        raise RunStoppedError("failed", e.code) from None
    people = {m.messageId: m.text for m in messages if m.role == "person"}
    if facts.questions and (people or readings):
        reply = REPLY["unread"]
        try:
            notes = ctx.ask(
                "discovery",
                _parts(facts, messages, readings),
                DiscoveryNotes,
                step=step,
                requirement_id=None,
            ).output
        except GatewayError as e:
            if e.code in ("BUDGET_EXCEEDED", "MODEL_UNAVAILABLE"):
                raise RunStoppedError("failed", e.code) from None
            last_error = {"code": e.code, "at": "chat"}
        else:
            types = {q.fact: q.type for q in facts.questions}
            by_id = {r.evidence_id: r for r in readings}
            noted = len(notes.facts)
            for i, found in enumerate(notes.facts):
                note = _input(found, types, people, by_id)
                if note is not None and _save(ctx, f"{step}|save|{i}", note):
                    saved += 1
            systems = _architecture(notes, _Sources(people, by_id))
            if systems is not None and _propose(ctx, f"{step}|architecture", systems):
                proposed = 1
            reply = notes.reply or REPLY["read"]
            if text_guard.problem(reply) is not None:
                reply = REPLY["read"]
            ctx.forward_model_requests(notes.toolRequests, step, "chat", frozenset(by_id))
        if unanswered(messages):
            _post(ctx, reply)
    return dict(
        check_state(
            {
                "threadId": ctx.thread_id,
                "assessmentVersionId": ctx.assessment_version_id,
                "graphVersion": ctx.graph_version,
                "cursor": {"phase": "ask"},
                "totals": {"noted": noted, "saved": saved, "skipped": skipped, "proposed": proposed},
                "counters": counters(state, ctx),
                "lastError": last_error,
            }
        )
    )


def _open(facts: CustomerFacts) -> list[tuple[str, str | None]]:
    """What nobody has said anything about yet, in the pack's order. Contradictions and inferred values
    are shown to people as they are; "I do not know" is an answer and is not asked again."""

    def missing(known: list[KnownFact]) -> list[str]:
        return [f.fact for f in known if f.state == "missing"]

    out: list[tuple[str, str | None]] = [(f, None) for f in missing(facts.environment)]
    if not facts.components:
        if facts.componentsQuestion is not None:
            out.append(("components", None))
    else:
        out += [(f, c.component) for c in facts.components for f in missing(c.facts)]
    return out


def ask(state: GraphState, runtime: Runtime[RunContext]) -> dict[str, Any]:
    ctx = runtime.context
    boundary(ctx)
    step = f"ask|{ctx.segment}"
    asked = 0
    try:
        facts = get_facts(ctx, f"{step}|facts")
        before = {(m.fact, m.component) for m in _messages(ctx, f"{step}|chat") if m.fact is not None}
        still_open = _open(facts)
        for fact, component in still_open:
            if asked == MAX_NEW_QUESTIONS:
                break
            if (fact, component) in before:
                continue
            ctx.tools.call(
                ctx.thread_id,
                "ask_clarification",
                AskClarificationInput(fact=fact, component=component),
                QuestionAsked,
                step=f"{step}|{fact}|{hashed(component or '')}",
                log=ctx.log,
            )
            asked += 1
    except ToolRefusedError as e:
        stop_on_run_refusal(e)
        raise RunStoppedError("failed", e.code) from None
    totals = {**(state.get("totals") or {}), "asked": asked, "open": len(still_open)}
    return dict(
        check_state({"cursor": {"phase": "done"}, "totals": totals, "counters": counters(state, ctx)})
    )


def finish(state: GraphState, runtime: Runtime[RunContext]) -> dict[str, Any]:
    ctx = runtime.context
    boundary(ctx)
    t = state.get("totals") or {}
    ctx.tools.call(
        ctx.thread_id,
        "complete_run",
        CompleteRunInput(
            outcome="completed",
            summary=f"{t.get('noted', 0)} notes made, {t.get('saved', 0)} new for a person to confirm; "
            f"{t.get('skipped', 0)} pieces of evidence not read; {t.get('open', 0)} questions open, "
            f"{t.get('asked', 0)} newly asked.",
        ),
        RunCompleted,
        step=f"complete|completed|{ctx.segment}",
        log=ctx.log,
    )
    return dict(check_state({"outcome": "completed", "counters": counters(state, ctx)}))


def build() -> StateGraph[GraphState, RunContext, GraphState, GraphState]:
    graph = StateGraph(GraphState, context_schema=RunContext)
    graph.add_node("read", read)
    graph.add_node("ask", ask)
    graph.add_node("finish", finish)
    graph.add_edge(START, "read")
    graph.add_edge("read", "ask")
    graph.add_edge("ask", "finish")
    graph.add_edge("finish", END)
    return graph
