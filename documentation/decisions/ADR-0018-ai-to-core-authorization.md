# ADR-0018 — Service identity and on-behalf-of tokens

| Status | **Approved** 2026-11-30 at Checkpoint B (D-03, `planning/APPROVAL_DECISIONS.md`); originally Proposed · rev 2 · 2026-11-30 (AR-19 applied) |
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

## Amendment 1 — Implementation in increment 1.6a: OBO tokens, tool listener, agent runs (approved 2026-12-08)

| Status | **Approved** 2026-12-08 by the product owner (increment 1.6a plan; chat choices: Core tool API first, minimal Python dependencies, fake LLM until B-03) |
|---|---|

1. **Tool listener.** A fourth connector (TLS 1.3; client certificates issued directly by the single internal CA; only the AI service subject `ai-orchestrator`) serves only `/internal/tools/**`. The customer, admin and pipeline listeners return 404 for it. Shared TLS setup with the pipeline listener (`MutualTls`). Outside local and test, Core does not start without its stores, subject and OBO signing key.
2. **OBO token.** (Signature changed to ES256 by amendment 3.) A compact JWS signed with Ed25519 (JDK, no library): header `typ=obo+jwt`, `alg=EdDSA`, `kid`; claims `iss=psc-core`, `aud=psc-internal-tools`, `sub`, `tenant`, `membership`, `scope`, `assessmentVersionId`, `threadId`, `graph`, `tools[]`, `iat`, `exp` (15 minutes or less, 30 s skew), `jti`, `seg`, `cnf.x5t#S256`. Exact member sets, no duplicate keys, bounded size, signature over the received bytes. Every call checks the certificate binding, `X-Run-Thread-Id`, the run (version, graph, initiator, membership, product, running, inside its segment), the tool against both `tools[]` and the graph's scopes, and the principal's active membership and role. The tenant comes only from the token. `refresh_obo` never adds tools and never passes the segment end. The signing key is in memory in local and test; KMS signing comes with 1.7.
3. **Runs.** `agent_run` and `agent_tool_call` (Flyway V13); customer operations `startAgentRun`, `getAgentRun`, `resumeAgentRun`, `cancelAgentRun`. Core calls the AI service through the `AgentRuntime` port after the run's status is committed; every runtime failure surfaces as `AgentRuntimeUnavailable`, a failed start or resume marks the run failed (a replay then answers 503), and a failed cancel is audited while the cancellation stands (the HTTP client is 1.6b).
4. **Phase 1 tools.** `get_requirement`, `get_applicable_requirements`, `get_evidence`, `validate_compliance_rule` (evaluates without recording), `propose_applicability`, `propose_scope_decision`, `save_draft_finding`, `propose_verification_result`, `request_human_review`, `complete_run`, `refresh_obo`; every other tool answers `TOOL_NOT_AVAILABLE`, and the security-testing tools are never callable. Results use the `{trust, data}` envelope; idempotency per tenant, run, tool and key with a body hash; 64 KB per call, 500 calls per run, per-tool limits; every call audited without content. Proposals go through the transition, scope and review services as AI-sourced, attributed to the initiator and the evidence uploaders. Model text that DLP would alter, or that holds links or markup, is refused rather than rewritten.
5. **AI conclusions need review (guard G16).** Any AI-sourced finding of satisfied, not satisfied or not applicable that the other guards allow is escalated to `assessor_review_required` with a finding-acceptance review; only an assessor's approval applies it. AI proposals never override people: an AI scope proposal never supersedes a decision a person made or one that is accepted, and an AI status proposal is refused (`STATUS_HUMAN_OWNED`, 409) while a review task is live on the requirement, after a human acceptance, when the value was last set by a person or a review decision, or when it would reopen a Satisfied finding. AI proposals therefore never cancel or replace review tasks; the AI cannot re-propose a requirement while its own escalation is pending. Tokens carry a `seg` claim, so a token from an earlier run segment cannot be used or refreshed after a resume, and the initiator must still hold a role that may start runs.
6. **AI review requests.** A new review kind, `ai_review_request`, records requests for human attention; deciding it changes no status. AI verification results are recorded but do not yet satisfy guard G5 (which stays fail-closed).
7. **Gate #16.** A data-driven tool-abuse suite (65 cases; the state of 16 business tables and the run is hashed for both tenants before and after each case) (`resources/agentrun/tool-abuse-cases.json`) proves that every case is refused, audited and leaves the state of both tenants unchanged; 1.6b's adversarial fake model replays the same table end to end.

**Residuals.** KMS signing and certificate issuance and revocation (1.7); the AI service's HTTP side, checkpoints and gateway (1.6b); how AI verification results may count towards G5 needs a decision with the qualified-reviewer model (B-02).

## Amendment 2 — Workload CA in a CRL-capable mode; revocation checked by Core (approved 2026-12-16)

| Status | **Approved** 2026-12-16 by the product owner (increment 1.7 L4; chat choice "CRL-capable CA mode") |
|---|---|

1. **Change to §1.** The workload CA is **AWS Private CA in general-purpose mode** instead of the short-lived certificate mode.
   - It publishes a **complete CRL**: not partitioned, no critical issuing-distribution-point extension. The CRL is copied to a file that each Core pod reads.
   - Certificates stay short-lived (at most 24 h, issued by cert-manager), so revocation is a second control beside expiry.
   - Reason: short-lived mode has no revocation, and Core's internal listeners now refuse revoked certificates and refuse to start without a CRL outside local/test (1.7 L4, `CrlRevocation`).
2. **Revocation on Core's listeners.**
   - The pipeline and tool listeners check the CA's CRL on every request.
   - A revoked certificate is refused.
   - A CRL past its next update plus the grace, or older than the maximum age, makes every request answer 503 `REVOCATION_STATUS_UNAVAILABLE`. That is fail-closed, and clients retry it.
   - The CRL rules are in INTERNAL_PIPELINE_CONTRACT §1.
3. **Not yet covered** (residuals, THREAT_MODEL TM-10):
   - Core as TLS client of the AI service;
   - the AI service as TLS server;
   - the Python clients' check of Core's server certificate.
4. **Cost.** General-purpose mode is priced higher per CA than short-lived mode (verify current pricing). The CA count (one per cell, or a shared CA in the security account) and its budget belong to the AWS account approval (1.7 question 4).
5. **Still to verify in the account:** the Private CA CRL format against `CrlRevocation`, including the signature algorithm, the CRL number and the absence of critical extensions; the publication interval against `psc.internal-tls.crl-max-age` (default 1 day); and the copy path to the pods.

## Amendment 3 — OBO tokens signed with ES256 (approved 2026-12-24)

| Status | **Approved** 2026-12-24 by the product owner (D-23). Implemented 2026-12-24 with local keys; signing with KMS comes with the AWS account |
|---|---|

1. **Change to amendment 1 §2.** OBO tokens are signed with ECDSA P-256 and SHA-256: header `alg=ES256`. All other rules of the token stay.
2. **Why.** The reviewed key policies pin `ECDSA_SHA_256` on a digest for every signing key (`infrastructure/policies/kms`), and test jobs are already specified as ES256 (ADR-0012, LLD §9.1).
3. **For the implementation.**
   - JWS carries the signature as exactly 64 bytes: `r` then `s`, each left-padded to 32. Core asks the JDK for this form directly (`P256`, shared with the pack SDK). KMS returns DER, which its signer must convert. The AI service converts the 64 bytes to DER for its library. Both check the length.
   - KMS is sent the SHA-256 of the signing input as a digest, so nothing may hash it twice.
   - Verification keys must be on P-256; another curve is refused when the key is loaded.
   - Validators (Core and the AI service) accept `ES256` only. There is no period with two algorithms, because tokens live 15 minutes at most and nothing is deployed.
   - An ECDSA signature is not unique for a message. `jti` stays the token's identity, never the signature or the whole token.

## Amendment 4 — Reading evidence text and suggesting answers (approved 2026-12-29)

| Status | **Approved** 2026-12-29 by the product owner with the plan of milestone M4 |
|---|---|

1. **Scope table version 2.** Validation & Gaps and Verification may also read the catalogue (`catalogue:read`): the requirement's text, where the pack's licence allows it, and the pack's questions.
2. **`get_evidence` returns text,** one cleaned page per call, after the checksum check. A page that is too large, a changed file or evidence without text is refused, never cut silently; the requirement then goes to a person.
3. **`save_answer_suggestion`** is new and `propose_remediation` is switched on. Both store a suggestion without any effect (`ai_suggestion`, V30). An assessor takes over answers, a planner takes over a measure, under the rules that apply to their own work (ADR-0025 amendments 2 and 3), or rejects it.
4. **Quotes.** Every suggested answer and every conclusion names the words it rests on. The AI service and Core each look them up in the evidence; words that are not there refuse the call. A quote is made of whole words and is at least 8 characters or a whole line. Conclusions and second opinions also name the versions of the evidence that were read: if one was replaced, Core refuses the call, and a stored result about an earlier version is marked for the reader.
5. **Second opinion.** It sees the evidence and the conclusion that waits for an assessor (`proposedFinding`), not its reasons. It is shown to people and does **not** satisfy G5.
6. **`record_ai_call`** reports what a model call used: counts, versions, outcome, cost. No prompt and no answer. It is a control endpoint, not a tool, with its own limit of 1,000 per run.

## Amendment 5 — Chat, customer facts, and scope and applicability from the rules (approved 2026-12-29)

| Status | **Approved** 2026-12-29 by the product owner with the plan of milestone M4 |
|---|---|

1. **Scope table version 3.** Discovery may also read the chat (`chat:read`) and the facts (`facts:read`); Scoping & Applicability may read the facts, not the chat.
2. **Questions come from the pack** (`discovery.json`). `ask_clarification` names a fact; Core takes the words from the pack and asks each question once. The platform holds no question of its own.
3. **Core sets the label, never the model** (V31). What a person records is a declaration, what the AI reads is an inference, no value is unknown. Different values are shown as a contradiction and nobody chooses for the person. **Rules use only what a person confirmed.**
4. **`save_customer_facts`** needs its source: a message a person wrote in the same chat, or evidence of the same assessment, with words that stand in it. The assistant's own messages are no source.
5. **`propose_applicability` and `propose_scope_decision`** are refused (`AI_RESULT_NOT_FROM_RULES`) unless they say what the pack's rules say of the confirmed facts. The model writes the reason only. "Applicable" and "in scope" then take effect, marked as written by the AI; "not applicable" and exclusions wait for approval (G7 to G9). A missing fact leaves the result undetermined. The AI does not repeat what a person rejected.
6. **An approval checks the facts again.** If the rules no longer lead to the AI's exclusion or "not applicable", it can only be rejected (`REVIEW_SUBJECT_CHANGED`). If the facts change after the approval, the assessment does not move on from scope review or applicability and cannot be completed (`LIFECYCLE_FACTS_CHANGED`) until the facts are corrected or a new version is started. Changes of facts and decisions on them wait for each other.
7. **Segregation (G15).** Whoever ever recorded one of the facts, or started the run, cannot approve what follows from it, also if somebody else recorded the same later.
8. **Quotes** follow the rules of amendment 4, also in the chat.
9. **Chat texts and quotes** are checked by all DLP rules before storage, encrypted, never changed, and not repeated in answers to changing calls, because those are kept for repeated requests. Never cached.
