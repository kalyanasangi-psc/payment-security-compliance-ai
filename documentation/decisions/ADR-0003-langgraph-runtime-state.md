# ADR-0003 — LangGraph OSS runtime; PostgreSQL business state is authoritative

| Status | **Approved** 2026-11-30 at Checkpoint B (D-03, `planning/APPROVAL_DECISIONS.md`); originally Proposed · rev 2 · 2026-11-30 (AR-19, AR-23, AR-38 applied) |
|---|---|
| Sources | P03-S11, P05-S25…S27, CLAUDE.md §3, U-01 |

**Context.** Workflows are long-running with human interrupts, async collection and testing. CLAUDE.md requires checkpoints to be execution state only.

**Decision.**
1. LangGraph open-source library (MIT) in a Python service on EKS. LangGraph Platform/LangSmith are not used.
2. **Core owns the assessment lifecycle state machine** (ADR-0025). Only Core starts or resumes graph runs; the AI service never consumes domain events directly. Each start/resume carries a fresh OBO token in the run configuration; tokens are **never written to graph state or checkpoints** (ADR-0018).
3. Graphs: Discovery; Scoping & Applicability; Planning & Collection; Validation & Gaps; Reporting; plus a **separate Verification graph** with its own prompt set and no shared state with the node that produced the conclusion (AR-38). Continuous Compliance runs are started by Core from events.
4. **Checkpoint content is minimised.** Chat messages, LLM outputs and evidence excerpts are stored in Core (chat transcript and decision stores: DLP-cleaned, tenant CMK). Checkpoints hold references (ids, versions, cursors) and small control values only.
5. Checkpoints live in a separate PostgreSQL database reachable only by the AI service role. Thread ids are minted by Core and bound to tenant + assessment in the OBO token; the AI service may open only the thread named in its token. Checkpoint payloads are serialised with an **encrypting serializer** using a per-tenant data key (KMS envelope under the tenant CMK, encryption context = tenant + thread), so crypto-shred covers them.
6. Retention ≤ 30 days after workflow closure (NFR-PRV-03).

**Residual risk.** A fully compromised AI service could still request decryption of keys for tenants whose runs it is executing. Exposure is limited to references and control state because content is held in Core.

**Alternatives.** Temporal + custom agents; LangGraph Platform (commercial, hosted, data egress).
**Security.** Content-free checkpoints; per-tenant encryption; no tokens at rest.
**Compliance.** Authoritative record in Core; lineage per decision (FR-AI-08).
**Cost.** No licence cost; KMS data-key calls cached per run.
**Scalability.** Stateless graph workers; checkpoint DB sized separately.
**Requirement impact.** FR-AI-01…05, FR-AI-10.
**Consequences.** Graph versions must stay compatible with in-flight checkpoints; migration procedure in LLD.

**Rev 3 · 2026-11-30.** Checkpoint metadata is stored as plain JSON (not encrypted by the serializer); only identifiers may enter `configurable`/run metadata (ADR-0018 rev 4).

## Amendment 1 — Implementation in increment 1.6b: runtime, graphs, encrypted checkpoints (approved 2026-12-09)

| Status | **Approved** 2026-12-09 by the product owner (increment 1.6b plan; chat choices: Starlette + Uvicorn, shared DLP library, Validation & Gaps and Verification graphs first; earlier: minimal dependencies without LGPL, fake model until B-03) |
|---|---|

1. **Service.** `ai-orchestrator` (LangGraph 1.3, langchain-core, pydantic, cryptography, pg8000, Starlette and Uvicorn; versions pinned, licences in the register). Core alone starts, resumes and cancels runs over mTLS (TLS 1.3, Core's certificate issued by the internal CA, client-authentication usage required). Runs execute in the background within the LLD limits per segment; concurrent runs are capped. Outside local and test the service refuses to start with the fake model or without a configured key-encryption key, so it cannot run in production until a real model is approved (B-03).
2. **Tokens.** OBO tokens are held only in memory per thread, are refreshed before expiry (the refreshed token must keep the graph and assessment version), and never reach `configurable`, state, metadata, checkpoints, logs or traces (redacting formatter; tokens cannot be serialised).
3. **Graphs.** Validation & Gaps (per requirement: evidence references from Core's run input, `get_evidence`, `validate_compliance_rule`, a model-drafted finding with citations, `save_draft_finding`; human review on disagreement, low confidence or any refusal) and Verification (independent review, `propose_verification_result`). No requirement is dropped: the cursor carries across batches and segments, every refusal escalates, and `complete_run` reports processed and total counts. Review requests are built by the graph with fixed reason codes, never from model text. Graph state holds ids, cursor and counters only.
4. **Checkpoints.** A custom saver on PostgreSQL (pg8000) in a separate database and role. Every blob is encrypted with AES-256-GCM under a per-tenant data key wrapped by a key-encryption key (local in development; KMS in 1.7), with tenant, thread, checkpoint and channel as additional authenticated data. Metadata is an identifiers-only allowlist. Rows older than 30 days are purged. An in-memory saver exists for local and test only.

**Residuals.** KMS for the key-encryption key (1.7); the Scoping, Discovery, Planning and Reporting graphs follow their Core tools; the Core-owned LLM trace store (ADR-0013) is deferred — until then the gateway's trace sink is local and holds no prompt text outside tests.

