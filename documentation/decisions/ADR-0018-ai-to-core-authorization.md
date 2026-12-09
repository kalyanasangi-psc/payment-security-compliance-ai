# ADR-0018 — Service identity and on-behalf-of tokens

| Status | Proposed · rev 2 · 2026-11-30 (AR-19 applied) |
|---|---|
| Sources | P09-S47, P09-S53, P12-S60, CLAUDE.md §6, R-04 |

**Decision.**
1. **Workload identity / mTLS:** cert-manager with **AWS Private CA** (short-lived certificate mode) issues X.509 certificates per service account; services authenticate each other with mTLS at the application layer. IAM roles for AWS APIs come from EKS Pod Identity (separate concern).
2. **OBO token:** Core mints a short-lived, signed token on every **start or resume** of a graph run, bound to tenant, ABAC scope, assessment, thread id, initiating principal (user or system) and allowed tools. It is passed in the run configuration and **never persisted** in state, checkpoints or logs.
3. **System principals:** Core-started runs for continuous compliance or indexing use a system principal scoped to read and *propose* only; any status change still goes through Core's guarded transition service (ADR-0025) and, where required, a human approval.
4. Tool parameters contain resource ids, which Core checks against the token's tenant, scope and assessment. Side-effecting tools (test submission, approvals) additionally require a recorded human approval.
**Alternatives.** Shared service credential with tenant in parameters (rejected).
**Cost.** Private CA short-lived mode (verify pricing).
**Requirement impact.** FR-API-02/03, FR-IAM-04, NFR-SEC-02.

**Rev 3 · 2026-11-30 (SR-12, SR-13).** (1) OBO tokens are held in a **non-persisted in-memory map keyed by thread id**, never in LangGraph `configurable`, state, metadata or checkpoint writes; the token-at-rest scan covers checkpoint metadata and writes tables. (2) Every tool call carries `X-Run-Thread-Id` set by the framework; Core rejects calls whose header does not match the token's thread. (3) OBO tokens are bound to the AI service's mTLS certificate (`cnf.x5t#S256`) and use their own signing key and audience (ADR-0028). Lifetime 15 min; Core re-mints on resume and on request through a `refresh_obo` call authenticated by the run's existing token and certificate. (4) **Attribution for segregation of duties:** every AI proposal is attributed to the initiating principal **and** to the uploaders/collectors of the evidence it cites; FR-IAM-05 blocks those principals from accepting or approving the resulting conclusion.

**Rev 4 · 2026-11-30 (verified behaviour).** LangGraph's `get_checkpoint_metadata` copies string, integer, float and boolean values from `config["configurable"]` and `config["metadata"]` (except keys starting with `__` and an exclusion list) into checkpoint metadata, which savers store as plain JSON outside the encrypting serializer. Rules: `configurable` and run `metadata` may contain **only identifiers** (thread id, assessment version id, graph version); no tokens, evidence or user text — enforced by a unit test over the run-start code path and by the token-at-rest scan of the metadata column. The OBO token stays in the in-memory map (rev 3). The double-underscore exclusion is not relied on.
