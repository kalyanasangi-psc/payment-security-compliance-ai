"""What model calls cost, on this machine (ADR-0004 amendment 2).

One small file, shared by the service, its check and the quality test, holds the money spent this
month and the tokens used per assessment. A call reserves its worst case first and is settled with
what it really cost, so a program that dies between the two leaves the worst case charged. The file
is changed under an exclusive lock and replaced atomically. One that cannot be read stops model
calls: nothing is guessed. The month is UTC, and a clock that steps back does not start a new one.

It holds amounts and assessment-version ids only.
"""

from __future__ import annotations

import fcntl
import json
import os
from collections.abc import Callable, Iterator
from contextlib import contextmanager
from dataclasses import dataclass, field
from datetime import UTC, datetime
from pathlib import Path


class SpendFileError(RuntimeError):
    """The file is unreadable or malformed: no model call is made."""


@dataclass
class _State:
    month: str
    micros: int = 0
    assessments: dict[str, int] = field(default_factory=dict)


@dataclass(frozen=True, slots=True)
class Reservation:
    month: str
    assessment_version_id: str
    tokens: int
    micros: int


def _count(value: object) -> int:
    if not isinstance(value, int) or isinstance(value, bool) or value < 0:
        raise SpendFileError("the spending file holds an invalid amount")
    return value


class SpendFile:
    def __init__(
        self,
        path: Path,
        monthly_limit_micros: int,
        *,
        clock: Callable[[], datetime] = lambda: datetime.now(UTC),
    ) -> None:
        if monthly_limit_micros < 0:
            raise ValueError("a limit cannot be negative")
        self._path = path
        self._limit = monthly_limit_micros
        self._clock = clock
        with self._locked():
            pass  # an unreadable file is found at the start, not at the first call

    def reserve(
        self, assessment_version_id: str, tokens: int, micros: int, assessment_limit: int
    ) -> Reservation | None:
        """Charges the worst case, or nothing when the month or the assessment has no room for it."""
        if tokens < 0 or micros < 0:
            raise ValueError("a reservation cannot be negative")
        with self._locked() as state:
            used = state.assessments.get(assessment_version_id, 0)
            if state.micros + micros > self._limit or used + tokens > assessment_limit:
                return None
            state.micros += micros
            state.assessments[assessment_version_id] = used + tokens
            return Reservation(state.month, assessment_version_id, tokens, micros)

    def settle(self, reservation: Reservation, tokens: int, micros: int) -> None:
        """Replaces the worst case by what the call used, which may be more."""
        with self._locked() as state:
            key = reservation.assessment_version_id
            used = state.assessments.get(key, 0) + max(0, tokens) - reservation.tokens
            state.assessments[key] = max(0, used)
            if state.month == reservation.month:  # else: charged in full to the month it began in
                state.micros = max(0, state.micros + max(0, micros) - reservation.micros)

    def spent_micros(self) -> int:
        with self._locked() as state:
            return state.micros

    @property
    def limit_micros(self) -> int:
        return self._limit

    @contextmanager
    def _locked(self) -> Iterator[_State]:
        lock = self._path.with_name(self._path.name + ".lock")
        with open(os.open(lock, os.O_RDWR | os.O_CREAT, 0o600), "r+b") as handle:
            fcntl.flock(handle, fcntl.LOCK_EX)
            state = self._read()
            yield state
            self._write(state)

    def _read(self) -> _State:
        month = self._clock().strftime("%Y-%m")
        try:
            raw = json.loads(self._path.read_text("utf-8"))
        except FileNotFoundError:
            return _State(month)
        except (OSError, ValueError):
            raise SpendFileError("the spending file cannot be read") from None
        if not isinstance(raw, dict) or not isinstance(raw.get("assessments"), dict):
            raise SpendFileError("the spending file has another shape")
        stored = raw.get("month")
        if not isinstance(stored, str) or len(stored) != 7:
            raise SpendFileError("the spending file has another shape")
        assessments = {str(k): _count(v) for k, v in raw["assessments"].items()}
        if month > stored:
            return _State(month, 0, assessments)
        return _State(stored, _count(raw.get("micros")), assessments)

    def _write(self, state: _State) -> None:
        body = json.dumps({"month": state.month, "micros": state.micros, "assessments": state.assessments})
        temporary = self._path.with_name(self._path.name + ".new")
        with open(os.open(temporary, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600), "w") as handle:
            handle.write(body)
            handle.flush()
            os.fsync(handle.fileno())
        os.replace(temporary, self._path)
