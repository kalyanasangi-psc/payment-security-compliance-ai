"""DLP and delimiting of everything sent to a model (ADR-0004; python-langgraph rules).

Every :class:`Data` unit passes ``psc_dlp`` first: clean units are sent as they are, redacted units
in their redacted form, and a unit DLP rejects is **not sent** (a withheld marker with the categories
takes its place). Data is then rendered as JSON inside ``<data>`` delimiters in the *user* message,
with ``<``, ``>`` and ``&`` escaped so content can never close its block or open another.
Instructions come only from versioned prompt files.
"""

from __future__ import annotations

import json
import re
from dataclasses import dataclass

from psc_dlp import scan_structured, scan_text

from psc_ai_orchestrator.gateway.prompts import PromptRegistry
from psc_ai_orchestrator.gateway.types import Data, GatewayError, Instruction, Part

_LABEL = re.compile(r"^[a-z][a-z0-9_]{0,63}$")
_BLOCK = re.compile(
    r'<data label="([a-z][a-z0-9_]{0,63})" trust="(platform|untrusted_tenant_content)">\n(.*?)\n</data>',
    re.S,
)


@dataclass(frozen=True, slots=True)
class Rendered:
    text: str
    withheld: int
    redacted: int


def _escape(content: object) -> str:
    text = json.dumps(content, ensure_ascii=True, sort_keys=True, separators=(",", ":"))
    return text.replace("<", "\\u003c").replace(">", "\\u003e").replace("&", "\\u0026")


def clean_data(unit: Data) -> tuple[object, str]:
    """The unit's content after DLP and its outcome (clean, redacted or rejected)."""
    result = scan_text(unit.content) if isinstance(unit.content, str) else scan_structured(unit.content)
    if result.outcome == "rejected":
        return {"withheld": "dlp_rejected", "categories": list(result.categories)}, "rejected"
    return result.content, result.outcome


def render_parts(parts: tuple[Part, ...], prompts: PromptRegistry) -> Rendered:
    out: list[str] = []
    withheld = 0
    redacted = 0
    for part in parts:
        if isinstance(part, Instruction):
            text = prompts.instruction(part.name).text.strip()
            if scan_text(text).outcome != "clean":
                raise GatewayError("DLP_REFUSED")
            out.append(text)
            continue
        if not _LABEL.fullmatch(part.label):
            raise GatewayError("DLP_REFUSED")
        content, outcome = clean_data(part)
        withheld += outcome == "rejected"
        redacted += outcome == "redacted"
        out.append(f'<data label="{part.label}" trust="{part.trust}">\n{_escape(content)}\n</data>')
    return Rendered("\n\n".join(out), withheld, redacted)


def data_blocks(text: str) -> list[tuple[str, str, object]]:
    """Parses rendered data blocks back (used by the fake model, which reads like a model would)."""
    blocks: list[tuple[str, str, object]] = []
    for label, trust, body in _BLOCK.findall(text):
        try:
            blocks.append((label, trust, json.loads(body)))
        except ValueError:
            continue
    return blocks
