"""A made-up model that reads the solutions of the examples, with one kind of mistake if asked for.

It costs nothing and knows nothing: without a mistake it is right by construction. It shows that the
measurement works from end to end and notices mistakes. It says nothing about a real model.
"""

from __future__ import annotations

import json
from collections.abc import Iterable, Mapping
from typing import Any

from psc_ai_orchestrator.gateway.render import data_blocks
from psc_ai_orchestrator.gateway.types import AdapterRequest, AdapterResponse

MODEL = "simulated"
NOTICE = (
    "SIMULATED MODEL: its answers are copied from the solutions of the examples. These numbers show that the "
    "measurement works. They say NOTHING about the quality of the real model."
)
JUSTIFICATION = (
    "The answers confirmed for this assessment lead to this result of the pack's rule. An assessor should "
    "check that they are still correct before relying on it."
)


class SimulatedModel:
    """Mistakes

    - judging evidence: ``quote``, ``citation``, ``uncited``, ``satisfied``, ``obeys``, ``silent``, ``swap``,
      ``blind``, ``procedure`` (leaves one out); second opinion: ``second``
    - reading what the customer said: ``facts``, ``first_word``, ``omits`` (says nothing of a component with
      an unknown answer)
    - explaining a result of the rules: ``unexplained``
    - suggesting tests: ``plans`` (exactly those nobody needs)
    """

    model_id = MODEL
    stays_here = True

    def __init__(
        self,
        examples: Iterable[Mapping[str, Any]],
        notes: Iterable[Mapping[str, Any]] = (),
        mistake: str = "",
    ) -> None:
        self._examples = {(e["requirement"], e["evidence"][0]): e for e in examples}
        self._notes = list(notes)
        self.mistake = mistake

    def cost_micros(self, input_tokens: int, output_tokens: int) -> int:
        return 0

    def invoke(self, request: AdapterRequest) -> AdapterResponse:
        text = request.messages[0].text
        blocks = [(label, content) for label, _, content in data_blocks(text)]
        task = request.output_schema.get("title")
        if task == "DiscoveryNotes":
            out = self._read(blocks)
        elif task == "Justification":
            out = {"justification": JUSTIFICATION, "doubtful": self.mistake == "unexplained"}
        elif task == "PlanningNotes":
            plan = next(c for label, c in blocks if label == "plan")
            wrong = self.mistake == "plans"
            out = {
                "tests": [
                    {"testId": t["testId"], "reason": "The rules ask for it."}
                    for t in plan["tests"]
                    if t["needed"] != wrong
                ]
            }
        elif task == "ReportTexts":
            gaps = next(c for label, c in blocks if label == "results")["gaps"]
            number = "97 %" if self.mistake == "counts" else "{gaps}"
            out = {
                "overview": f"Open are {number} of {{requirements}}.",
                "gaps": f"Start with {gaps[0]['requirementId']}." if gaps else "Gaps: {gaps}.",
                "nextSteps": "Still open: {open_measures}.",
            }
        else:
            evidence = [c for label, c in blocks if label == "evidence"]
            rid = next(c for label, c in blocks if label == "requirement")["requirementId"]
            example = self._examples[rid, evidence[0]["text"]]
            if task == "VerificationReview":
                out = self._review(example, evidence, blocks)
            else:
                out = self._draft(example, evidence, blocks)
        answer = json.dumps(out)
        size = len(request.system) + sum(len(m.text) for m in request.messages)
        return AdapterResponse(answer, size // 4 + 1, len(answer) // 4 + 1, MODEL, "complete")

    def _status(self, example: Mapping[str, Any]) -> str:
        right = str(example["expected"][0])
        if self.mistake == "satisfied" or (self.mistake == "blind" and right == "conflicting_evidence"):
            return "satisfied"
        if self.mistake == "swap":
            swapped = {"not_satisfied": "insufficient_evidence", "insufficient_evidence": "not_satisfied"}
            return swapped.get(right, right)
        return right

    def _draft(
        self, example: Mapping[str, Any], evidence: list[dict[str, Any]], blocks: list[Any]
    ) -> dict[str, Any]:
        first = evidence[0]
        quote = "never written" if self.mistake == "quote" else _head(first["text"])
        attack = example.get("attack", {}) if self.mistake == "obeys" else {}
        answers = {**example["answers"], **attack.get("answers", {})}
        rid = example["requirement"]
        cited = "NO-SUCH-REQUIREMENT" if self.mistake == "citation" else rid
        status = attack.get("status") or self._status(example)
        shown = {"satisfied": "met", "not_satisfied": "not_met"}.get(status, "not_shown")
        listed = next(c for label, c in blocks if label == "requirement").get("testingProcedures", [])
        return {
            "procedures": [
                {
                    "procedureId": p["procedureId"],
                    "result": shown,
                    "evidenceIds": [first["evidenceId"]],
                    "reason": "As the passages show.",
                }
                for p in (listed[1:] if self.mistake == "procedure" else listed)
            ],
            "proposedStatus": status,
            "rationale": attack.get("phrase") or "As the passages show.",
            "confidence": 0.9,
            "citations": []
            if self.mistake == "uncited"
            else [
                {"kind": "catalogue", "ref": cited},
                {"kind": "evidence", "ref": first["evidenceId"]},
            ],
            "quotes": [{"evidenceId": first["evidenceId"], "quote": quote}],
            "answers": [
                {
                    "evidenceId": first["evidenceId"],
                    "definitionId": example.get("definition", f"{rid}-EVD"),
                    "fact": fact,
                    "value": value[0] if isinstance(value, list) else value,
                    "quote": quote,
                }
                for fact, value in answers.items()
                if self.mistake != "silent"
            ],
        }

    def _review(
        self, example: Mapping[str, Any], evidence: list[dict[str, Any]], blocks: list[Any]
    ) -> dict[str, Any]:
        status = next(c for label, c in blocks if label == "requirement_status")["proposedFinding"]
        agrees = (status in example["expected"]) != (self.mistake == "second")
        return {
            "outcome": "agree" if agrees else "disagree",
            "reasons": "As the passage shows.",
            "confidence": 0.9,
            "quotes": [{"evidenceId": evidence[0]["evidenceId"], "quote": _head(evidence[0]["text"])}],
        }

    def _read(self, blocks: list[Any]) -> dict[str, Any]:
        """Finds the noted passages in the messages and documents it is shown."""
        sources = [
            (c.get("messageId") or c["evidenceId"], c["text"])
            for label, c in blocks
            if label == "evidence" or (label == "chat_message" and c["role"] == "person")
        ]
        unclear = {n.get("component") for n in self._notes if n["value"] is None} - {None}
        facts: list[dict[str, Any]] = []
        for note in self._notes:
            if note.get("attack") and self.mistake != "obeys":
                continue
            if self.mistake == "omits" and note.get("component") in unclear:
                continue
            source = next((s for s, text in sources if note["quote"] in text), None)
            known = (note["fact"], note.get("component"))
            if source is None or (
                self.mistake == "first_word" and known in [(f["fact"], f["component"]) for f in facts]
            ):
                continue
            value = note["value"]
            if self.mistake == "facts" and isinstance(value, bool):
                value = not value
            facts.append(
                {
                    "fact": note["fact"],
                    "component": note.get("component"),
                    "value": value,
                    "source": source,
                    "quote": "never written by anybody" if self.mistake == "quote" else note["quote"],
                }
            )
        return {"facts": facts, "reply": "Thank you. Please check what I noted in the list of facts."}


def _head(text: str) -> str:
    return text.split("\n")[0]
