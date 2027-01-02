"""Reporting graph (HLD §4.2 graph 5, FR-REP-01), version 0.1.0.

write -> finish.

Core makes the report from the recorded results. The model writes up to three short texts for it, which the
report shows as written by an AI. It states no number: it names a count, and Core puts the number in. Core
alone judges the texts; one that it refuses is left out.
"""

from __future__ import annotations

from typing import Any, Literal

from langgraph.graph import END, START, StateGraph
from langgraph.runtime import Runtime

from psc_ai_orchestrator.core.client import ToolRefusedError
from psc_ai_orchestrator.core.models import (
    CompleteRunInput,
    GetReportBasisInput,
    ReportBasis,
    RunCompleted,
    SubmitReportNarrativeInput,
    TextSaved,
)
from psc_ai_orchestrator.gateway.schemas import ReportTexts
from psc_ai_orchestrator.gateway.types import ENDS_RUN, Data, GatewayError, Instruction
from psc_ai_orchestrator.graphs.common import (
    GraphState,
    RunContext,
    RunStoppedError,
    boundary,
    check_state,
    counters,
    stop_on_run_refusal,
)

NAME = "reporting"
VERSION = "0.1.0"


def write(state: GraphState, runtime: Runtime[RunContext]) -> dict[str, Any]:
    ctx = runtime.context
    boundary(ctx)
    step = f"reporting|{ctx.segment}"
    kept = 0
    why: str | None = None
    basis = ctx.tools.call(
        ctx.thread_id,
        "get_report_basis",
        GetReportBasisInput(),
        ReportBasis,
        step=f"{step}|basis",
        log=ctx.log,
    )
    try:
        answer = ctx.ask(
            "reporting",
            [
                Instruction("reporting_task"),
                Data("results", basis.trust, basis.data.model_dump(mode="json", exclude={"results"})),
            ],
            ReportTexts,
            step=step,
            requirement_id=None,
        )
        texts = ReportTexts() if answer.withheld_units else answer.output
    except GatewayError as e:
        if e.code in ENDS_RUN:
            raise RunStoppedError("failed", e.code) from None
        texts, why = ReportTexts(), e.code
    parts: list[tuple[Literal["overview", "gaps", "next_steps"], str]] = [
        ("overview", texts.overview),
        ("gaps", texts.gaps),
        ("next_steps", texts.nextSteps),
    ]
    for part, text in parts:
        if not text.strip():
            continue
        try:
            ctx.tools.call(
                ctx.thread_id,
                "submit_report_narrative",
                SubmitReportNarrativeInput(
                    results=basis.data.results, sectionId=part, text=" ".join(text.split())
                ),
                TextSaved,
                step=f"{step}|{part}",
                log=ctx.log,
            )
            kept += 1
        except ToolRefusedError as e:
            stop_on_run_refusal(e)
            why = e.code
    return dict(
        check_state(
            {
                "threadId": ctx.thread_id,
                "assessmentVersionId": ctx.assessment_version_id,
                "graphVersion": ctx.graph_version,
                "totals": {"texts": kept},
                "proposals": [],
                "unescalated": [],
                "counters": counters(state, ctx),
                "lastError": {"code": why, "at": "report"} if why is not None else None,
            }
        )
    )


def finish(state: GraphState, runtime: Runtime[RunContext]) -> dict[str, Any]:
    ctx = runtime.context
    boundary(ctx)
    texts = (state.get("totals") or {}).get("texts", 0)
    ctx.tools.call(
        ctx.thread_id,
        "complete_run",
        CompleteRunInput(
            outcome="completed",
            summary=f"{texts} of 3 texts written for the draft of the report. The results are unchanged.",
        ),
        RunCompleted,
        step=f"complete|completed|{ctx.segment}",
        log=ctx.log,
    )
    return dict(check_state({"outcome": "completed", "counters": counters(state, ctx)}))


def build() -> StateGraph[GraphState, RunContext, GraphState, GraphState]:
    graph = StateGraph(GraphState, context_schema=RunContext)
    graph.add_node("write", write)
    graph.add_node("finish", finish)
    graph.add_edge(START, "write")
    graph.add_edge("write", "finish")
    graph.add_edge("finish", END)
    return graph
