"""The in-memory Core of the tests, answering from a whole pack: the invented standard of
``compliance-packs/large-sample``. Only what the pack decides is added; refusals are those of the tests.

The rules are read, not written again: decision tables and constants, the two kinds this pack uses. That
they give what the real rules engine gives is checked with the pack's own regression cases
(``tests/test_evals_assessment.py``), which ``psc-pack test`` runs through that engine.
"""

from __future__ import annotations

import importlib.util
import operator
from functools import cache
from pathlib import Path
from typing import Any

from support.fake_core import FakeCore, Version
from support.pki import Issued

GENERATOR = Path(__file__).resolve().parents[2] / "compliance-packs" / "large-sample" / "generate.py"
_TESTS = {"==": operator.eq, "!=": operator.ne, "<=": operator.le, ">=": operator.ge, "<": operator.lt}
_TESTS[">"] = operator.gt


@cache
def large_pack() -> dict[str, Any]:
    spec = importlib.util.spec_from_file_location("large_sample_pack", GENERATOR)
    assert spec is not None and spec.loader is not None  # noqa: S101
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    files: dict[str, Any] = module.build()
    return files


def rules(pack: dict[str, Any], kind: str) -> list[dict[str, Any]]:
    return [r for p, r in pack.items() if p.startswith("rules/") and r["ruleType"] == kind]


def evaluate(rule: dict[str, Any], facts: dict[str, Any]) -> str:
    """What the rule says of these facts (``environment.x`` -> value)."""
    if any(facts.get(f) is None for f in rule["inputFacts"]):
        return "not_evaluable"
    logic = rule["logic"]
    if logic["kind"] == "cel":
        constant: str = logic["expression"]
        if not (constant.isascii() and constant.startswith("'") and constant[1:-1].isidentifier()):
            raise ValueError(f"{rule['ruleId']}: only constants are understood here")
        return constant[1:-1]
    for row in logic["rows"]:
        if all(_cell(c, facts[f]) for c, f in zip(row["when"], logic["inputs"], strict=True)):
            return str(row["then"][0])
    return "not_evaluable"


def _cell(cell: str, value: bool | int) -> bool:
    if cell == "-":
        return True
    sign, literal = cell.split(" ")
    wanted = {"true": True, "false": False}.get(literal)
    return bool(_TESTS[sign](value, int(literal) if wanted is None else wanted))


class PackCore(FakeCore):
    def __init__(self, ai_identity: Issued) -> None:
        super().__init__(ai_identity)
        self.pack = large_pack()
        self.requirements = {
            r["requirementId"]: r
            for r in self.pack["catalogue.json"]["requirements"]
            if r.get("assessable", True)
        }
        self.definitions: dict[str, list[dict[str, Any]]] = {r: [] for r in self.requirements}
        for d in self.pack["evidence-definitions.json"]["definitions"]:
            for r in d["requirementIds"]:
                self.definitions[r].append(d)
        self.applicability = {
            r: [rule for rule in rules(self.pack, "applicability") if r in rule["requirementIds"]]
            for r in self.requirements
        }
        self.test_rules = rules(self.pack, "test_requirement")
        self.scope_rules = rules(self.pack, "scope")

    def add_pack_version(
        self, tenant_id: str, product_id: str, wanted: list[str], applicability: str
    ) -> Version:
        """An assessment on these requirements of the pack."""
        version = self.add_version(
            tenant_id,
            product_id,
            {
                r: {
                    "title": self.requirements[r]["shortTitle"],
                    "text": self.requirements[r]["normativeText"],
                    "critical": self.requirements[r]["critical"],
                    "applicability": applicability,
                    # As in the product before a person has answered: the rules cannot say anything yet.
                    "rule": "not_evaluable",
                    "definitions": [
                        {
                            "definitionId": d["definitionId"],
                            "title": d["title"],
                            "validityDays": d["validityDays"],
                            "questions": d.get("questions", []),
                        }
                        for d in self.definitions[r]
                    ],
                }
                for r in wanted
            },
            self.pack["manifest.json"]["packId"],
        )
        version.guidance = [
            {
                "ref": f"{g['documentId']}:{s['sectionId']}",
                "documentTitle": g["title"],
                "documentVersion": g["documentVersion"],
                "heading": s["heading"],
                "text": s["text"],
                "requirementIds": s["requirementIds"],
            }
            for path, g in self.pack.items()
            if path.startswith("knowledge/")
            for s in g["sections"]
        ]
        return version

    # ---------- What the pack decides ----------

    def questions(self) -> list[tuple[str, str, str]]:
        return [(q["fact"], q["type"], q["text"]) for q in self.pack["discovery.json"]["questions"]]

    def procedures(self, requirement_id: str) -> list[dict[str, Any]]:
        listed = self.requirements[requirement_id]["testingProcedures"]
        return [{"procedureId": p["procedureId"], "procedureTypes": p["procedureTypes"]} for p in listed]

    def _confirmed(self, version: Version, space: str, component: str | None = None) -> dict[str, Any]:
        names = [q[0] for q in self.questions() if q[0].startswith(space)]
        return {f: self.known(version, f, component)["value"] for f in names}

    def scope_result(self, version: Version, component: str) -> str:
        facts = self._confirmed(version, "component.", component)
        said = {evaluate(r, facts) for r in self.scope_rules}
        if "in_scope" in said:
            return "in_scope"
        return "investigate" if said <= {"investigate", "out_of_scope"} else "undetermined"

    def applicability_of(self, version: Version, requirement_id: str) -> str:
        (rule,) = self.applicability[requirement_id]
        return evaluate(rule, self._confirmed(version, "environment."))

    def planned_evidence(self, version: Version, requirement_id: str) -> list[dict[str, Any]]:
        return [
            {
                "definitionId": d["definitionId"],
                "evidenceType": d.get("evidenceType"),
                "targetComponentTypes": d.get("targetComponentTypes", []),
                "methods": [],
                "state": "needed",
            }
            for d in self.definitions[requirement_id]
        ]

    def tests_of(self, version: Version, requirement_id: str) -> list[dict[str, Any]]:
        facts = self._confirmed(version, "environment.")
        said = [evaluate(r, facts) for r in self.test_rules if requirement_id in r["requirementIds"]]
        return [
            {
                "testId": t["testId"],
                "objective": t["objective"],
                "methodology": t["methodology"],
                "needed": not said or any(s != "not_applicable" for s in said),
                "available": True,
            }
            for t in self.pack["test-definitions.json"]["tests"]
            if requirement_id in t["applicableRequirements"]
        ]

    def needed_tests(self, version: Version, decided: dict[str, str]) -> set[str]:
        """The tests somebody has to do, as Core's ``TestNeeds`` decides, once what is proposed is approved:
        a requirement that does not apply needs none, nor one whose test rules all say so."""
        facts = self._confirmed(version, "environment.")

        def needs(requirement: str) -> bool:
            if requirement not in decided or decided[requirement] == "not_applicable":
                return False
            said = [evaluate(r, facts) for r in self.test_rules if requirement in r["requirementIds"]]
            return not said or any(s != "not_applicable" for s in said)

        return {
            t["testId"]
            for t in self.pack["test-definitions.json"]["tests"]
            if any(needs(r) for r in t["applicableRequirements"])
        }
