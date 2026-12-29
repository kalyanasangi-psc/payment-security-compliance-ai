"""What the AI may say about evidence: only what a passage of the text it was given shows."""

from __future__ import annotations

import json
from datetime import UTC, datetime, timedelta
from typing import Any

import pytest
from support.fake_core import TEXT, CallRecord, FakeCoreError
from support.harness import Harness
from support.synthetic import dlp_corpus
from support.world import World, build_world

from psc_ai_orchestrator.gateway.render import data_blocks
from psc_ai_orchestrator.graphs.reading import Reading

RID = "SDS-1.3"
WORDS = "The yearly key review was performed."


@pytest.fixture
def world() -> World:
    return build_world()


def _own(world: World) -> str:
    return world.placeholders["ownEvidence"]


def _calls(world: World, thread: str, tool: str, requirement_id: str | None = None) -> list[CallRecord]:
    run = world.core.runs[thread]
    return [
        c
        for c in world.core.calls
        if c.run_id == run.run_id
        and c.tool == tool
        and (
            requirement_id is None
            or (
                c.arguments
                and requirement_id in (c.arguments.get("requirementId"), c.arguments.get("subjectRef"))
            )
        )
    ]


def _validate(
    world: World, script: dict[str, Any] | None = None, evidence: list[str] | None = None
) -> tuple[Harness, str]:
    harness = Harness(world, script={"draft_finding": script} if script else None)
    try:
        run, _ = harness.start(
            world.a, "validation_gaps", {"evidenceIds": ",".join(evidence or [_own(world)])}
        )
    finally:
        harness.close()
    return harness, run.thread_id


def _blocks(harness: Harness, label: str) -> list[Any]:
    """What the model was shown about the requirement under that label."""
    return [
        content
        for p in harness.payloads
        for m in p.request.messages
        if f'"{RID}"' in m.text
        for name, _, content in data_blocks(m.text)
        if name == label
    ]


def _finding(world: World, thread: str) -> dict[str, Any]:
    (call,) = [c for c in _calls(world, thread, "save_draft_finding", RID) if c.success]
    return call.arguments


def _reasons(world: World, thread: str) -> str:
    return " ".join(c.arguments["reason"] for c in _calls(world, thread, "request_human_review", RID))


def codes(harness: Harness, thread: str) -> set[str]:
    """All error codes the run's checkpoints recorded."""
    config = {"configurable": {"thread_id": thread, "checkpoint_ns": ""}}
    errors = [t.checkpoint["channel_values"].get("lastError") for t in harness.saver.list(config)]
    return {e["code"] for e in errors if e}


def test_text_questions_and_date_reach_the_model_but_no_metadata(world: World) -> None:
    evidence = world.core.evidence[_own(world)]
    evidence.provenance.update(
        {"sourceResource": "Jane-Example-review.pdf", "collector": {"identity": "Jane"}}
    )
    harness, _ = _validate(world)
    sent = [m.text for p in harness.payloads for m in p.request.messages if f'"{RID}"' in m.text]
    blocks = {label: content for label, _, content in data_blocks(sent[0])}
    assert set(blocks["evidence"]) == {"evidenceId", "receivedAt", "trustLevel", "text"}
    assert blocks["evidence"]["text"] == TEXT
    assert blocks["requirement"]["text"] and blocks["requirement"]["evidenceDefinitions"]
    assert blocks["today"] == datetime.now(UTC).date().isoformat()
    assert "Jane" not in json.dumps([m.text for p in harness.payloads for m in p.request.messages])


def test_suggestions_carry_their_passage_and_change_nothing(world: World) -> None:
    _, thread = _validate(world)
    (answers,) = [s for s in world.core.suggestions if s["kind"] == "answers"]
    assert answers["requirementId"] == RID and answers["evidenceVersion"] == 1
    assert answers["answers"] == [{"fact": "performed", "value": True, "quote": WORDS}]
    assert answers["evidenceDate"]["date"] == "2026-11-02"
    assert _finding(world, thread)["quotes"] == [{"evidenceId": _own(world), "quote": WORDS}]
    assert world.a.version.statuses[RID].finding == "assessor_review_required"


@pytest.mark.parametrize(
    "quote",
    [
        "The yearly key review was not performed.",
        "the yearly KEY review",
        "   ",
        "e",
        "key",
        "early key review was perform",
    ],
)
def test_an_invented_quote_drops_the_finding(world: World, quote: str) -> None:
    script = {"proposedStatus": "satisfied", "quotes": [{"evidenceId": _own(world), "quote": quote}]}
    _, thread = _validate(world, script)
    finding = _finding(world, thread)
    assert finding["proposedStatus"] == "assessor_review_required" and "quotes" not in finding
    assert "not in the evidence" in _reasons(world, thread)


def test_a_quote_from_evidence_of_another_requirement_drops_the_finding(world: World) -> None:
    other = world.placeholders["verifiedEvidence"]  # its text is the same: only the source is wrong
    script = {"proposedStatus": "satisfied", "quotes": [{"evidenceId": other, "quote": WORDS}]}
    _, thread = _validate(world, script)
    assert _finding(world, thread)["proposedStatus"] == "assessor_review_required"


@pytest.mark.parametrize("status", ["satisfied", "not_satisfied"])
def test_a_conclusion_without_a_quote_is_not_proposed(world: World, status: str) -> None:
    script = {
        "proposedStatus": status,
        "quotes": [],
        "citations": [{"kind": "evidence", "ref": _own(world)}],
    }
    _, thread = _validate(world, script)
    assert _finding(world, thread)["proposedStatus"] == "insufficient_evidence"
    assert "without a passage" in _reasons(world, thread)


def test_line_breaks_and_page_ends_do_not_break_a_quote(world: World) -> None:
    world.core.evidence[_own(world)].pages = ["The yearly\n  key review ", "was performed.\n"]
    script = {"quotes": [{"evidenceId": _own(world), "quote": WORDS}], "answers": [], "evidenceDates": []}
    _, thread = _validate(world, script)
    assert _finding(world, thread)["quotes"] == [{"evidenceId": _own(world), "quote": WORDS}]


@pytest.mark.parametrize(
    "change",
    [
        {"quote": "All reviews were performed."},
        {"definitionId": "SDS-9-EV"},
        {"fact": "approved"},
        {"value": 1},
        {"evidenceId": "00000000-0000-4000-8000-000000000000"},
    ],
)
def test_an_answer_that_does_not_hold_is_dropped_and_a_person_is_asked(
    world: World, change: dict[str, Any]
) -> None:
    answer = {
        "evidenceId": _own(world),
        "definitionId": f"{RID}-EV",
        "fact": "performed",
        "value": True,
        "quote": WORDS,
    }
    _, thread = _validate(world, {"answers": [{**answer, **change}], "evidenceDates": []})
    assert not [s for s in world.core.suggestions if s["kind"] == "answers"]
    assert not _calls(world, thread, "save_answer_suggestion")
    assert "dropped" in _reasons(world, thread)


def test_a_date_that_cannot_be_is_dropped(world: World) -> None:
    tomorrow = (datetime.now(UTC) + timedelta(days=2)).date().isoformat()
    for day in (tomorrow, "2026-02-30"):
        script = {"evidenceDates": [{"evidenceId": _own(world), "date": day, "quote": WORDS}]}
        _, thread = _validate(world, script)
        assert "evidenceDate" not in world.core.suggestions[-1]
        assert "dropped" in _reasons(world, thread)


def test_core_learns_which_versions_were_read(world: World) -> None:
    _, thread = _validate(world)
    assert _finding(world, thread)["evidenceRead"] == [{"evidenceId": _own(world), "evidenceVersion": 1}]


@pytest.mark.parametrize("refused_by", ["the service", "Core"])
def test_nothing_of_a_refused_draft_is_suggested(
    world: World, refused_by: str, monkeypatch: pytest.MonkeyPatch
) -> None:
    script = {
        "proposedStatus": "not_satisfied",
        "quotes": [{"evidenceId": _own(world), "quote": "Nobody wrote these words."}],
        "measure": {"recommendation": "Buy it.", "securityImpact": "Bad.", "priority": "high"},
    }
    if refused_by == "Core":  # its own check still refuses what this one lets through
        monkeypatch.setattr(Reading, "holds", lambda self, quote: True)
    _, thread = _validate(world, script)
    assert _finding(world, thread)["proposedStatus"] == "assessor_review_required"
    assert not [s for s in world.core.suggestions if s["kind"] == "measure" and s["requirementId"] == RID]


def test_an_id_like_a_card_number_no_longer_hides_evidence_from_the_model() -> None:
    world = build_world()
    record = world.core.add_evidence(
        world.a.version, [RID], {}, evidence_id="afe3002f-7250-4a9d-8cd4-904882521023"
    )
    script = {
        "proposedStatus": "satisfied",
        "quotes": [{"evidenceId": record.evidence_id, "quote": WORDS}],
    }
    harness, thread = _validate(world, script, evidence=[record.evidence_id])
    sent = "\n".join(m.text for p in harness.payloads for m in p.request.messages)
    assert "evidence-1" in sent and "[REDACTED" not in sent and record.evidence_id not in sent
    finding = _finding(world, thread)
    assert finding["proposedStatus"] == "satisfied"  # Core sends it to an assessor (G16)
    assert record.evidence_id in str(finding["citations"])


def test_a_gap_gets_a_suggested_measure_and_a_met_requirement_none(world: World) -> None:
    measure = {
        "recommendation": "Repeat the review.",
        "securityImpact": "Old keys stay in use.",
        "priority": "high",
    }
    _validate(world, {"proposedStatus": "not_satisfied", "measure": measure})
    (kept,) = [s for s in world.core.suggestions if s["kind"] == "measure" and s["requirementId"] == RID]
    assert {k: kept[k] for k in measure} == measure
    fresh = build_world()
    script = {
        "proposedStatus": "satisfied",
        "measure": measure,
        "quotes": [{"evidenceId": _own(fresh), "quote": WORDS}],
    }
    _validate(fresh, script)
    assert not [s for s in fresh.core.suggestions if s["kind"] == "measure" and s["requirementId"] == RID]


@pytest.mark.parametrize(
    ("pages", "code"),
    [
        ([], "EVIDENCE_UNREADABLE"),
        (["x" * 40_000, "y" * 40_000], "EVIDENCE_TOO_LONG"),  # and no passage fits the requirement
    ],
)
def test_evidence_that_cannot_be_read_completely_is_not_judged(
    world: World, pages: list[str], code: str
) -> None:
    world.core.evidence[_own(world)].pages = pages
    harness, thread = _validate(world)
    assert not _calls(world, thread, "save_draft_finding", RID)
    assert "could not be read completely" in _reasons(world, thread)
    assert not [p for p in harness.payloads if any(f'"{RID}"' in m.text for m in p.request.messages)]
    assert code in codes(harness, thread)


def test_too_long_evidence_gives_suggestions_from_parts_but_no_finding(world: World) -> None:
    own = _own(world)
    filler = ["Nothing to see here. " * 1_900] * 2
    world.core.evidence[own].pages = [*filler, "The review of the synthetic control:\n" + WORDS]
    answer = {
        "evidenceId": own,
        "definitionId": f"{RID}-EV",
        "fact": "performed",
        "value": True,
        "quote": WORDS,
    }
    script = {
        "proposedStatus": "satisfied",
        "quotes": [{"evidenceId": own, "quote": WORDS}],
        "answers": [answer],
        "measure": {"recommendation": "Repeat it.", "securityImpact": "Unknown.", "priority": "low"},
    }
    harness, thread = _validate(world, script)
    finding = _finding(world, thread)
    assert finding["proposedStatus"] == "assessor_review_required"
    assert "too long" in finding["rationale"] and not finding.get("quotes")
    assert "too long to be read completely" in _reasons(world, thread)
    mine = [s for s in world.core.suggestions if s["requirementId"] == RID]
    assert [s["kind"] for s in mine] == ["answers"] and mine[0]["answers"][0]["quote"] == WORDS
    (shown,) = _blocks(harness, "evidence")
    assert shown["onlyParts"] is True and WORDS in shown["text"] and len(shown["text"]) < 60_000


def test_answers_from_text_the_model_was_not_shown_are_dropped(world: World) -> None:
    own = _own(world)
    hidden = "zzz qqq xxx"
    world.core.evidence[own].pages = [hidden + " " * 1_200, "x" * 40_000, "y" * 40_000, WORDS + " review"]
    answer = {"evidenceId": own, "definitionId": f"{RID}-EV", "fact": "performed", "value": True}
    harness, _ = _validate(world, {"answers": [{**answer, "quote": hidden}]})
    (shown,) = _blocks(harness, "evidence")
    assert hidden not in shown["text"]
    assert not [s for s in world.core.suggestions if s["requirementId"] == RID]


def test_guidance_is_shown_apart_from_evidence_and_can_only_be_cited(world: World) -> None:
    ref = f"DEMO-GUIDE:{RID}"
    text = f"Synthetic guidance: a review record usually shows that {RID} is met."
    citations = [
        {"kind": "catalogue", "ref": RID},
        {"kind": "evidence", "ref": _own(world)},
        {"kind": "knowledge", "ref": ref},
        {"kind": "knowledge", "ref": "DEMO-GUIDE:invented"},
    ]
    quote = {"evidenceId": _own(world), "quote": WORDS}
    harness, thread = _validate(
        world, {"proposedStatus": "satisfied", "citations": citations, "quotes": [quote]}
    )
    assert _finding(world, thread)["citations"] == citations[:3]
    assert ref in [g["ref"] for g in _blocks(harness, "guidance")]
    # A quote from the guidance shows nothing about the customer.
    fresh = build_world()
    _, thread = _validate(
        fresh, {"proposedStatus": "satisfied", "quotes": [{"evidenceId": _own(fresh), "quote": text}]}
    )
    assert _finding(fresh, thread)["proposedStatus"] == "assessor_review_required"


def test_a_requirement_without_guidance_is_judged_all_the_same(world: World) -> None:
    world.a.version.guidance.clear()
    harness, thread = _validate(world)
    assert _finding(world, thread) and not _blocks(harness, "guidance")


def test_evidence_that_dlp_withholds_is_not_judged(world: World) -> None:
    track = next(d for d in dlp_corpus().positives() if d.category == "track_data" and d.text)
    world.core.evidence[_own(world)].pages = [TEXT + str(track.text)]
    harness, thread = _validate(world)
    assert _finding(world, thread)["proposedStatus"] == "assessor_review_required"
    assert not [s for s in world.core.suggestions if s["requirementId"] == RID]
    sent = "\n".join(m.text for p in harness.payloads for m in p.request.messages)
    assert not any(s in sent for s in track.secrets)


def test_every_model_call_is_reported_with_its_cost_and_without_text(world: World) -> None:
    harness, thread = _validate(world)
    run_id = world.core.runs[thread].run_id
    reported = [c for c in world.core.model_calls if c["runId"] == run_id]
    assert len(reported) == len(harness.trace.records()) == 6
    call = next(c for c in reported if c["requirementId"] == RID)
    assert call["promptVersion"] == "draft_finding@2.2.0" and call["outcome"] == "ok"
    assert call["tokensIn"] > 0 and call["costMicros"] == 0  # the simulated model is free
    assert "review" not in json.dumps(call).replace("draft_finding", "")


def test_a_refused_report_does_not_stop_the_run(world: World, monkeypatch: pytest.MonkeyPatch) -> None:
    def refuse(*_: Any) -> Any:
        raise FakeCoreError(429, "QUOTA_EXCEEDED", "run_call_cap")

    monkeypatch.setattr(world.core, "_record_call", refuse)
    _, thread = _validate(world)
    assert len([c for c in _calls(world, thread, "save_draft_finding") if c.success]) == 6


# ---------- second opinion ----------


def _verify(
    world: World, script: dict[str, Any] | None = None, **extra: str
) -> tuple[Harness, dict[str, Any]]:
    harness = Harness(world, script={"verification_review": script} if script else None)
    try:
        run, handle = harness.start(
            world.a, "verification", {"evidenceIds": _own(world), **extra}, subject=RID
        )
        (call,) = [c for c in _calls(world, run.thread_id, "propose_verification_result") if c.success]
        assert handle.status in ("completed", "interrupted")
    finally:
        harness.close()
    return harness, call.arguments


def test_the_second_opinion_is_about_what_was_proposed(world: World) -> None:
    _validate(world)  # the simulated model says satisfied; Core lets an assessor decide
    status = world.a.version.statuses[RID]
    assert (status.finding, status.proposed_finding) == ("assessor_review_required", "satisfied")
    world.a.version.rules[RID][0]["result"] = "false"
    harness, result = _verify(world, {"outcome": "agree"})
    assert '"proposedFinding":"satisfied"' in harness.payloads[0].request.messages[0].text.replace(" ", "")
    # Compared with the proposal, not with "an assessor must look": the rules contradict it.
    assert result["outcome"] == "disagree"


def test_the_second_opinion_reads_the_same_evidence_but_not_the_first_reasoning(world: World) -> None:
    _validate(world, {"rationale": "FIRSTREASONING because of the review."})
    harness, result = _verify(world)
    text = "\n".join(m.text for p in harness.payloads for m in p.request.messages)
    assert WORDS in text and "FIRSTREASONING" not in text
    assert result["quotes"] == [{"evidenceId": _own(world), "quote": WORDS}]


@pytest.mark.parametrize("quotes", [[], ["Nothing of this is in the evidence."]])
@pytest.mark.parametrize("outcome", ["agree", "disagree"])
def test_a_second_opinion_without_a_real_quote_counts_as_none(
    world: World, outcome: str, quotes: list[str]
) -> None:
    script = {"outcome": outcome, "quotes": [{"evidenceId": _own(world), "quote": q} for q in quotes]}
    _, result = _verify(world, script)
    assert result["outcome"] == "insufficient" and "quotes" not in result


def test_a_second_opinion_on_incomplete_evidence_is_not_given(world: World) -> None:
    harness, result = _verify(world, evidenceTruncated=RID)
    assert result["outcome"] == "insufficient" and not harness.payloads
    world.core.evidence[_own(world)].pages = []
    harness, result = _verify(world)
    assert result["outcome"] == "insufficient" and not harness.payloads
