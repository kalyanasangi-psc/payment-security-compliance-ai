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
SYSTEM_PROMPTS: dict[str, str] = {
    "discovery": "1.1.0",
    "draft_finding": "2.2.0",
    "justification": "1.0.0",
    "planning": "1.0.0",
    "reporting": "1.0.0",
    "verification_review": "2.1.0",
}
INSTRUCTIONS: dict[str, str] = {
    "discovery_task": "1.1.0",
    "draft_finding_task": "2.2.0",
    "justification_task": "1.0.0",
    "planning_task": "1.0.0",
    "repair": "1.0.0",
    "reporting_task": "1.0.0",
    "verification_task": "2.0.0",
}

# SHA-256 of each pinned prompt file. A prompt that does not match stops the service at start-up: a
# prompt change is a reviewed release that updates this table (and its regression evidence).
PINNED_DIGESTS: dict[str, str] = {
    "instructions/discovery_task@1.1.0": "d0e868beb1cbcbabaed98cd1947e8df5a8fb7d10fc10957180d782dfc151bdaf",
    "instructions/draft_finding_task@2.2.0": (
        "72944a8113582e628ea1e3c82110989bcbee7586a807aa11e1f13d37834d00e9"
    ),
    "instructions/justification_task@1.0.0": (
        "2e68d55f85b5fb97925ae6bba454cd3d4f7a361edd0661eb96643bee56bed9ef"
    ),
    "instructions/planning_task@1.0.0": "3782fa447a32c46db32356ae7f35173345612340cbe787b98769d22c8b3da259",
    "instructions/repair@1.0.0": "a9226b0cdc991053025d7ad08172fa929040abb4257ed575295c9828b247920f",
    "instructions/reporting_task@1.0.0": "2201d39a4694b880b87851a2a010bbf70eb7e602beadc9f7164386c2b19fc6c5",
    "instructions/verification_task@2.0.0": (
        "7845d3cd772740e227e85f9b8114760cd8a69216419d71a9a85c97a038979f91"
    ),
    "system/discovery@1.1.0": "52bf69c4bbdd7447669668b53f4c804d749d9c537c11fc653229da433b0b76fc",
    "system/draft_finding@2.2.0": "3068671d4fdf738b29948185fcdbb1c17ef96482ae6b3fdc77a727a876f40806",
    "system/justification@1.0.0": "43762b866d0cf7076ea2698ece6fc6dd1b20896d91e57d012e95124ab202c247",
    "system/planning@1.0.0": "40fecd17a39bd11be2358a1fd7bc13082fb6f35d6c6861c2a87ae550a65e8ef8",
    "system/reporting@1.0.0": "0c6057e4d509b2a69025ef1c7895bf1fbf053be338361b0c0ed20360b977f89a",
    "system/verification_review@2.1.0": "ea437f86243aaa579b612ef6c73e586ce37d1ebdc02aaa9bc7998648e11c4f56",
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
