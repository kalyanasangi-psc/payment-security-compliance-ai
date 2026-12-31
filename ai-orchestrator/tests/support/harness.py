"""Runs the AI service's run manager in-process against the fake Core (the gates and graph tests)."""

from __future__ import annotations

import logging
from collections.abc import Callable
from dataclasses import dataclass, field
from typing import Any

from langgraph.checkpoint.base import BaseCheckpointSaver

from psc_ai_orchestrator.checkpoint.memory import MemoryCheckpointSaver
from psc_ai_orchestrator.core.client import CoreToolClient
from psc_ai_orchestrator.gateway.adapters.base import ModelAdapter
from psc_ai_orchestrator.gateway.adapters.fake import FakeLlm, Mode
from psc_ai_orchestrator.gateway.audit import AuditedPayload, TraceSink
from psc_ai_orchestrator.gateway.budget import BudgetLedger, Budgets
from psc_ai_orchestrator.gateway.gateway import Gateway
from psc_ai_orchestrator.gateway.prompts import PromptRegistry
from psc_ai_orchestrator.graphs import GRAPHS
from psc_ai_orchestrator.graphs.common import Limits
from psc_ai_orchestrator.runtime.runs import RunHandle, RunManager
from psc_ai_orchestrator.tokens import TokenStore

from .fake_core import Run
from .world import Tenant, World


def version_of(graph: str) -> str:
    """The version Core pins on a new run: the only one the service has."""
    return next(version for name, version in GRAPHS if name == graph)


def token_guard(tokens: TokenStore) -> Callable[[str, bytes], bool]:
    """The service's plaintext guard: a checkpoint blob must not contain the thread's token."""

    def guard(thread_id: str, plaintext: bytes) -> bool:
        token = tokens.get(thread_id)
        return token is None or not token.contains_in(plaintext.decode("utf-8", "ignore"))

    return guard


class LogCapture(logging.Handler):
    def __init__(self) -> None:
        super().__init__(logging.DEBUG)
        self.lines: list[str] = []

    def emit(self, record: logging.LogRecord) -> None:
        self.lines.append(self.format(record))


@dataclass
class Harness:
    world: World
    mode: Mode = "scripted"
    script: dict[str, Any] | None = None
    saver: Any = None
    limits: Limits = field(default_factory=Limits)
    payloads: list[AuditedPayload] = field(default_factory=list)
    adapter: ModelAdapter | None = None
    ledger: BudgetLedger | None = None
    saver_factory: Callable[[Callable[[str, bytes], bool]], Any] | None = None

    def __post_init__(self) -> None:
        self.tokens = TokenStore()
        self.model = FakeLlm(self.mode, script=self.script)
        self.trace = TraceSink()
        self.gateway = Gateway(
            self.adapter or self.model,
            PromptRegistry(),
            self.ledger or BudgetLedger(Budgets()),
            audit=self.payloads.append,
            trace=self.trace,
            sleep=lambda s: None,
        )
        guard = token_guard(self.tokens)
        if self.saver is None and self.saver_factory is not None:
            self.saver = self.saver_factory(guard)
        if self.saver is None:
            self.saver = MemoryCheckpointSaver(plaintext_guard=guard)
        self.transport = self.world.core.transport()
        self.tools = CoreToolClient(self.transport, self.tokens, sleep=lambda s: None)
        checkpointer: BaseCheckpointSaver[Any] = self.saver
        self.manager = RunManager(
            saver=self.saver,
            checkpointer=checkpointer,
            tools=self.tools,
            gateway=self.gateway,
            tokens=self.tokens,
            limits=self.limits,
        )

    def start(
        self,
        tenant: Tenant,
        graph: str,
        run_input: dict[str, str] | None = None,
        *,
        subject: str | None = None,
    ) -> tuple[Run, RunHandle]:
        core = self.world.core
        run = core.create_run(tenant.version, graph, tenant.manager, subject)
        token = core.mint(run)
        values = dict(run_input or {})
        if subject is not None:
            values["requirementId"] = subject
            # As Core does: the evidence of the subject.
            values.setdefault("evidenceIds", ",".join(sorted(core._own_evidence(tenant.version, subject))))
        self.manager.start(run.thread_id, graph, version_of(graph), tenant.version.version_id, values, token)
        return run, self.manager.wait(run.thread_id)

    def resume(self, run: Run, decision: dict[str, str] | None = None) -> RunHandle:
        self.world.core.resume_run(run)
        self.manager.resume(run.thread_id, decision or {}, self.world.core.mint(run))
        return self.manager.wait(run.thread_id)

    def close(self) -> None:
        self.manager.shutdown()
