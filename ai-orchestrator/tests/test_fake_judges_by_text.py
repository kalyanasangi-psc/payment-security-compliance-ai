"""The option that the demonstration uses: the simulated AI goes by the first line of the evidence."""

import pytest

from psc_ai_orchestrator.gateway.adapters.fake import FakeLlm


def _status(script: dict[str, object], *first_lines: str) -> object:
    blocks: list[tuple[str, str, object]] = [
        ("requirement", "", {"requirementId": "SDS-1.1"}),
        *(
            ("evidence", "", {"evidenceId": f"e{n}", "text": f"{line}\nNo other line counts here."})
            for n, line in enumerate(first_lines)
        ),
    ]
    return FakeLlm(script={"draft_finding": script})._draft(blocks)["proposedStatus"]


@pytest.mark.parametrize(
    ("lines", "status"),
    [
        (["The disk is encrypted today."], "satisfied"),
        (["The disk is not encrypted today."], "not_satisfied"),
        (["The disk is encrypted today.", "No key was ever reviewed."], "not_satisfied"),
        ([], "insufficient_evidence"),
    ],
)
def test_the_first_line_decides(lines: list[str], status: str) -> None:
    assert _status({"judgeByText": True}, *lines) == status


def test_without_the_option_a_text_decides_nothing() -> None:
    assert _status({}, "The disk is encrypted today.") == "insufficient_evidence"
