"""Short names: the model never sees an id, and an answer gets back exactly the ids it was given."""

from __future__ import annotations

import json
import uuid

from psc_ai_orchestrator import ids
from psc_ai_orchestrator.gateway.names import ShortNames, named_schema
from psc_ai_orchestrator.gateway.schemas import TASK_SCHEMAS
from psc_ai_orchestrator.gateway.types import Data, Instruction


def test_ids_become_names_and_names_become_ids() -> None:
    one, two, message = (str(uuid.uuid4()) for _ in range(3))
    names = ShortNames()
    task, first, second = names.hide(
        (
            Instruction("draft_finding_task"),
            Data("evidence", "untrusted_tenant_content", {"evidenceId": one, "text": "a"}),
            Data("x", "platform", [{"evidenceId": two}, {"messageId": message}, {"evidenceId": one}]),
        )
    )
    assert isinstance(task, Instruction) and isinstance(first, Data) and isinstance(second, Data)
    assert first.content == {"evidenceId": "evidence-1", "text": "a"}
    assert second.content == [
        {"evidenceId": "evidence-2"},
        {"messageId": "message-1"},
        {"evidenceId": "evidence-1"},
    ]
    answer = {
        "citations": [{"kind": "evidence", "ref": "evidence-2"}, {"kind": "catalogue", "ref": "SDS-1.1"}],
        "procedures": [{"procedureId": "SDS-1.1.a", "evidenceIds": ["evidence-2", "evidence-9"]}],
        "facts": [{"source": "message-1", "quote": "evidence-1"}],
        "toolRequests": [{"tool": "get_evidence", "arguments": {"evidenceId": "evidence-1"}}],
    }
    assert names.restore(answer) == {
        "citations": [{"kind": "evidence", "ref": two}, {"kind": "catalogue", "ref": "SDS-1.1"}],
        "procedures": [{"procedureId": "SDS-1.1.a", "evidenceIds": [two, "evidence-9"]}],
        "facts": [{"source": message, "quote": "evidence-1"}],  # words stay words
        "toolRequests": [{"tool": "get_evidence", "arguments": {"evidenceId": one}}],
    }


def test_a_name_nobody_gave_stays_a_name() -> None:
    assert ShortNames().restore({"evidenceId": "evidence-3"}) == {"evidenceId": "evidence-3"}


def test_the_schema_asks_for_names_and_leaves_the_original_alone() -> None:
    for model in TASK_SCHEMAS.values():
        schema = model.model_json_schema()
        before = json.dumps(schema)
        assert json.dumps(ids.UUID.pattern) not in json.dumps(named_schema(schema))
        assert json.dumps(schema) == before
