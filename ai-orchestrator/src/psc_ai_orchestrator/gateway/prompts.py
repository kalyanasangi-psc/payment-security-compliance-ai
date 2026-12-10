"""Versioned prompts with digests (ADR-0004: prompt templates versioned; every call records them).

Prompts are files ``prompt_files/system/<task>/<version>.md`` and
``prompt_files/instructions/<name>/<version>.md`` shipped in the package. The versions in use are
pinned here; the digest (SHA-256 of the exact bytes) is recorded with every call so a result can
be traced to the prompt text that produced it.
"""

from __future__ import annotations

import hashlib
import re
from dataclasses import dataclass
from pathlib import Path

_ROOT = Path(__file__).resolve().parent / "prompt_files"
_NAME = re.compile(r"^[a-z][a-z0-9_]{0,63}$")
_VERSION = re.compile(r"^[0-9]+\.[0-9]+\.[0-9]+$")

# Pinned prompt versions (a change is a reviewed release; regression tests pin the digests).
SYSTEM_PROMPTS: dict[str, str] = {"draft_finding": "1.0.0", "verification_review": "1.0.0"}
INSTRUCTIONS: dict[str, str] = {
    "draft_finding_task": "1.0.0",
    "verification_task": "1.0.0",
    "repair": "1.0.0",
}

# SHA-256 of each pinned prompt file. A prompt that does not match stops the service at start-up: a
# prompt change is a reviewed release that updates this table (and its regression evidence).
PINNED_DIGESTS: dict[str, str] = {
    "instructions/draft_finding_task@1.0.0": (
        "0ab5ea3bec92ed24889e8576c75c49ba907d7091a217fe752886ac34885bfccd"
    ),
    "instructions/repair@1.0.0": "a9226b0cdc991053025d7ad08172fa929040abb4257ed575295c9828b247920f",
    "instructions/verification_task@1.0.0": (
        "b3a86461eba9dcffd6c7ab0589f0a375cdb52bc4a4aefd64463bdc5ca65bf34b"
    ),
    "system/draft_finding@1.0.0": "6235a6f84e4b42fa0e9cf3a8e7508688d651c66ecdeb130f26e934ce4aeb13a4",
    "system/verification_review@1.0.0": "e22af44ed575096266ac6472d85d0e329effc73187d523eab3cb27ba73dfe903",
}


@dataclass(frozen=True, slots=True)
class Prompt:
    name: str
    version: str
    text: str
    digest: str

    @property
    def ref(self) -> str:
        return f"{self.name}@{self.version}"


class PromptError(LookupError):
    pass


def _load(kind: str, name: str, version: str) -> Prompt:
    if not _NAME.fullmatch(name) or not _VERSION.fullmatch(version):
        raise PromptError("invalid prompt name or version")
    path = _ROOT / kind / name / f"{version}.md"
    try:
        raw = path.read_bytes()
    except OSError as e:
        raise PromptError(f"prompt {kind}/{name}@{version} missing") from e
    digest = hashlib.sha256(raw).hexdigest()
    if PINNED_DIGESTS.get(f"{kind}/{name}@{version}") != digest:
        raise PromptError(f"prompt {kind}/{name}@{version} does not match its pinned digest")
    return Prompt(name, version, raw.decode("utf-8"), digest)


class PromptRegistry:
    """Loads every pinned prompt once at start-up (a missing prompt stops the service)."""

    def __init__(
        self, system: dict[str, str] | None = None, instructions: dict[str, str] | None = None
    ) -> None:
        self._system = {k: _load("system", k, v) for k, v in (system or SYSTEM_PROMPTS).items()}
        self._instructions = {
            k: _load("instructions", k, v) for k, v in (instructions or INSTRUCTIONS).items()
        }

    def system(self, task: str) -> Prompt:
        try:
            return self._system[task]
        except KeyError:
            raise PromptError(f"no system prompt for task {task}") from None

    def instruction(self, name: str) -> Prompt:
        try:
            return self._instructions[name]
        except KeyError:
            raise PromptError(f"no instruction {name}") from None

    def digests(self) -> dict[str, str]:
        out = {f"system/{p.ref}": p.digest for p in self._system.values()}
        out.update({f"instructions/{p.ref}": p.digest for p in self._instructions.values()})
        return out
