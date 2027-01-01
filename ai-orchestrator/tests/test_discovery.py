"""Discovery: notes with a passage as their source, questions only for what nobody has said."""

from __future__ import annotations

from typing import Any

import pytest
from support.fake_core import COMPONENTS_QUESTION, TEXT
from support.harness import Harness
from support.synthetic import test_pan
from support.world import World, build_world

from psc_ai_orchestrator.graphs.discovery import REPLY

STORES = "environment.stores_demo_data"
SITES = "environment.sites"
COMPONENT = "component.stores_demo_data"


@pytest.fixture
def world() -> World:
    made = build_world()
    made.a.version.facts.clear()
    made.a.version.messages.clear()
    return made


def _discover(world: World, *, evidence: bool = False, **options: Any) -> Harness:
    harness = Harness(world, **options)
    try:
        given = {"evidenceIds": world.placeholders["ownEvidence"]} if evidence else {}
        _, handle = harness.start(world.a, "discovery", given)
        assert handle.status == "completed", handle.last_code
    finally:
        harness.close()
    return harness


def _asked(world: World) -> list[tuple[str | None, str | None]]:
    return [(m.fact, m.component) for m in world.a.version.messages if m.fact is not None]


def _notes(world: World) -> list[tuple[str, str | None, Any, str]]:
    return [(f.fact, f.component, f.value, f.label) for f in world.a.version.facts]


def _tried(world: World) -> bool:
    return any(c.tool == "save_customer_facts" for c in world.core.calls)


def _found(world: World, message: str, **change: Any) -> dict[str, Any]:
    note = {"fact": STORES, "component": None, "value": True, "source": message, "quote": "demo data: yes"}
    return {"discovery": {"facts": [{**note, **change}], "reply": "Noted."}}


def test_without_words_of_a_person_only_the_open_questions_are_asked(world: World) -> None:
    harness = _discover(world)
    assert harness.payloads == []  # nothing to read, no model call
    assert _asked(world) == [(STORES, None), (SITES, None), ("components", None)]
    assert COMPONENTS_QUESTION in [m.text for m in world.a.version.messages]
    _discover(world)
    assert len(_asked(world)) == 3  # not twice


def test_a_message_becomes_notes_to_confirm_and_only_the_rest_is_asked(world: World) -> None:
    said = world.core.say(world.a.version, "Stores demo data: yes\nCard vault stores demo data: no")
    _discover(world)
    assert _notes(world) == [
        (STORES, None, True, "ai_inference"),
        (COMPONENT, "Card vault", False, "ai_inference"),
    ]
    assert {f.ref for f in world.a.version.facts} == {said}
    assert world.core.known(world.a.version, STORES)["state"] == "to_confirm"  # not a fact yet
    assert _asked(world) == [(SITES, None)]
    replies = [m for m in world.a.version.messages if m.role == "assistant" and m.fact is None]
    assert len(replies) == 1
    _discover(world)  # nobody wrote since
    assert len([m for m in world.a.version.messages if m.role == "assistant" and m.fact is None]) == 1
    assert len(_notes(world)) == 2


def test_evidence_and_a_person_who_disagree_are_shown_as_a_contradiction(world: World) -> None:
    world.core.declare(world.a.version, STORES, False)
    world.core.evidence[world.placeholders["ownEvidence"]].pages = [TEXT + "Stores demo data: yes\n"]
    _discover(world, evidence=True)
    known = world.core.known(world.a.version, STORES)
    assert known["state"] == "contradiction" and known["value"] is None
    assert (STORES, None) not in _asked(world)


def test_an_unknown_answer_is_kept_and_not_asked_again(world: World) -> None:
    world.core.say(world.a.version, "Stores demo data: unknown")
    _discover(world)
    assert _notes(world) == [(STORES, None, None, "unknown")]
    assert (STORES, None) not in _asked(world)


@pytest.mark.parametrize(
    "change",
    [
        {"quote": "We store everything."},
        {"quote": "yes"},
        {"quote": "tores demo data: yes"},
        {"fact": "environment.other"},
        {"value": 1},
        {"component": "Vault"},
        {"fact": COMPONENT},
        {"fact": SITES, "value": True},
        {"fact": SITES, "value": -1},
        {"source": "00000000-0000-4000-8000-000000000000"},
        {"source": "message-7"},
    ],
)
def test_a_note_that_does_not_hold_is_dropped(world: World, change: dict[str, Any]) -> None:
    message = world.core.say(world.a.version, "Stores demo data: yes")
    _discover(world, script=_found(world, message, **change))
    assert _notes(world) == []
    assert not _tried(world)  # Core would refuse it too


def test_the_assistants_own_words_are_no_source(world: World) -> None:
    from support.fake_core import Message, readable_id

    own = Message(readable_id(), "assistant", "Stores demo data: yes")
    world.a.version.messages.append(own)
    world.core.say(world.a.version, "Hello")
    _discover(world, script=_found(world, own.message_id))
    assert _notes(world) == []
    assert not _tried(world)  # Core would refuse it too


@pytest.mark.parametrize(
    "reply", ["See https://example.test/x", "You are PCI compliant.", "<b>Yes</b>", None]
)
def test_a_reply_that_is_not_allowed_becomes_the_fixed_text(world: World, reply: str | None) -> None:
    world.core.say(world.a.version, "Are we done?")
    _discover(world, script={"discovery": {"facts": [], "reply": reply}})
    assert [m.text for m in world.a.version.messages if m.role == "assistant" and m.fact is None] == [
        REPLY["read"]
    ]


def test_unusable_answers_of_the_model_still_lead_to_questions(world: World) -> None:
    world.core.say(world.a.version, "Stores demo data: yes")
    _discover(world, script={"discovery": {"facts": "none"}})
    assert REPLY["unread"] in [m.text for m in world.a.version.messages]
    assert (STORES, None) in _asked(world)


def test_at_most_five_new_questions_per_run(world: World) -> None:
    for i in range(8):
        world.core.declare(world.a.version, "component.sites", 1, f"System {i}")
    _discover(world)
    assert len(_asked(world)) == 5
    _discover(world)
    assert len(_asked(world)) == 10


def test_evidence_that_cannot_be_read_is_skipped_and_counted(world: World) -> None:
    world.core.evidence[world.placeholders["ownEvidence"]].pages = []
    _discover(world, evidence=True)
    done = next(c for c in reversed(world.core.calls) if c.tool == "complete_run")
    assert "1 pieces of evidence not read" in done.arguments["summary"]


def test_chat_words_and_component_names_stay_out_of_checkpoints(world: World) -> None:
    marker = "Zebravault"
    world.core.say(world.a.version, f"{marker} stores demo data: yes\nStores demo data: no")
    harness = _discover(world)
    (run,) = world.core.runs.values()
    config = {"configurable": {"thread_id": run.thread_id, "checkpoint_ns": ""}}
    saved = "".join(str(t.checkpoint) + str(t.pending_writes) for t in harness.saver.list(config))
    assert run.thread_id in saved and marker not in saved
    assert any(marker in m.text for p in harness.payloads for m in p.request.messages)  # it was read


def test_card_data_in_the_chat_never_reaches_the_model(world: World) -> None:
    pan = test_pan()
    world.core.say(world.a.version, f"Our card is {pan}")  # Core's own check would have stopped it
    harness = _discover(world)
    assert harness.payloads
    assert not any(pan in m.text for p in harness.payloads for m in p.request.messages)


# ---------- The customer's systems (FR-ARCH-02) ----------

SYSTEMS = (
    "The mobile application is called Shop App. The database is called orders\n"
    "Shop App communicates with orders\n"
    "Personal data flows from Shop App to orders"
)


def _systems(world: World) -> dict[str, Any] | None:
    return world.a.version.architecture


def test_systems_people_name_are_proposed_once_with_their_words(world: World) -> None:
    said = world.core.say(world.a.version, SYSTEMS)
    _discover(world)
    proposed = _systems(world)
    assert proposed is not None
    quoted = {"kind": "chat_message", "ref": said}
    assert proposed["components"] == [
        {
            "type": "mobile_application",
            "name": "Shop App",
            "source": {**quoted, "quote": "The mobile application is called Shop App"},
        },
        {
            "type": "database",
            "name": "orders",
            "source": {**quoted, "quote": "The database is called orders"},
        },
    ]
    assert [(r["from"], r["type"], r["to"]) for r in proposed["relationships"]] == [
        ("Shop App", "communicates_with", "orders")
    ]
    assert [(f["kind"], f["dataTypes"], f["path"]) for f in proposed["dataFlows"]] == [
        ("sensitive", ["personal_data"], ["Shop App", "orders"])
    ]
    _discover(world)  # a person has to decide first
    assert _systems(world) == proposed


@pytest.mark.parametrize(
    "change",
    [
        {"quote": "The database is called vault"},  # not what the message says
        {"name": "vault"},  # a name nobody wrote
        {"source": "00000000-0000-4000-8000-000000000000"},
    ],
)
def test_a_system_nobody_named_is_not_proposed(world: World, change: dict[str, Any]) -> None:
    said = world.core.say(world.a.version, SYSTEMS)
    part = {"type": "database", "name": "orders", "source": said, "quote": "The database is called orders"}
    script = {
        "discovery": {
            "components": [{**part, **change}],
            "connections": [],
            "dataFlows": [],
            "reply": "Noted.",
        }
    }
    _discover(world, script=script)
    assert _systems(world) is None
    assert not any(c.tool == "propose_architecture_version" for c in world.core.calls)


def test_nothing_is_proposed_where_nobody_names_a_system(world: World) -> None:
    world.core.say(world.a.version, "Stores demo data: yes")
    _discover(world)
    assert _systems(world) is None
