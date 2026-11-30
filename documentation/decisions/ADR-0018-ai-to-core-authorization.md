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
