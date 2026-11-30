# Low-Level Design (LLD)

| Field | Value |
|---|---|
| Status | **DRAFT — pending approval at Checkpoint B.** No production code. |
| Version | 0.1 · 2026-11-30 |
| Inputs | HLD v0.2, ADR-0001…0027, FRS v0.2, NFRS v0.2, DATA_MODEL v0.1, schemas in `architecture/schemas/` |
| Contracts | `api/openapi-core.yaml` (external REST), `api/agent-tools.json` + `INTERNAL_TOOL_CONTRACTS.md` (AI → Core tools) |
| Companions | `SECURITY_ARCHITECTURE.md`, `THREAT_MODEL.md` |

---

## 1. Cross-cutting conventions

| Concern | Design |
|---|---|
| API style | REST/JSON, OpenAPI 3.1, path prefix `/api/v1`. Breaking changes only in a new major version; deprecation ≥ 6 months (NFR-MNT-04). |
| Tenant context | Never a request parameter. Derived from the platform token (active tenant + membership scope) or the OBO token (ADR-0009, ADR-0018). Any `tenantId` in a body is ignored and logged. |
| Errors | RFC 9457 `application/problem+json` with `type`, `title`, `status`, `detail`, `instance`, `code` (stable machine code), `correlationId`, optional `violations[]` (guardrail or validation reasons). No stack traces or evidence content. |
| Idempotency | All POST that create or change state accept `Idempotency-Key` (UUID). Keys stored 24 h per principal + route; replay returns the original response. Agent tools carry an idempotency key per call. |
| Concurrency | Mutable resources expose `ETag`; updates require `If-Match` (412 on mismatch). |
| Pagination | Cursor-based: `?limit` (≤ 200) + opaque `cursor`; response `nextCursor`. |
| Correlation | `X-Correlation-Id` accepted or generated; propagated through outbox events, graph runs, tool calls, jobs and logs (NFR-OBS-02). |
| Time | UTC, RFC 3339. AWS Time Sync on hosts. |
| Validation | Request bodies validated against OpenAPI schemas at the edge of each module; unknown properties rejected. |
| Rate limits | WAF per IP; Core per tenant and per user via quota counters (ADR-0026); `429` with `Retry-After`. |
| Retries | Callers retry only idempotent operations, with exponential backoff and jitter, max 3 (interactive) or 8 (async). |

## 2. Core backend modules

Spring Boot 3 / Java 21, Spring Modulith-style modules. Modules communicate through published Java interfaces and domain events; no module reads another module's tables.

| Module | Responsibilities | Published interface (examples) | Events emitted | Owns tables |
|---|---|---|---|---|
| tenancy | Tenants, organizations, products, environments, global directory sync | `TenantService`, `EnvironmentService` | `tenant.created` | tenant, organization, product, environment |
| identity-access | Token exchange, memberships, RBAC/ABAC, SoD, step-up, JIT support | `AuthorizationService.check(principal, action, resource)` | `membership.changed` | user, role, membership |
| assessment-lifecycle | Assessment versions, lifecycle state machine, graph start/resume, OBO minting | `LifecycleService`, `RunCoordinator` | `assessment.state_changed` | assessment, assessment_version, chat_message |
| transition | **Guarded status writes** for all seven dimensions (§3) | `TransitionService.propose(…)` | `requirement.status_changed` | requirement_status (+history) |
| compliance-guardrails | Deterministic guard checks invoked by transition | `GuardrailEngine.evaluate(proposal)` | — | — |
| architecture-model | Architecture versions, components, flows, facts, diff | `ArchitectureService` | `architecture.changed` | architecture_*, customer_fact |
| compliance-intelligence | Scope and applicability decisions, rule invocation | `ScopeService`, `ApplicabilityService` | — | scope_decision, applicability_decision |
| coverage | Deterministic enumeration and coverage counters | `CoverageService.compute(assessmentVersion)` | `coverage.changed` | (projections) |
| pack-registry | Pack install, verification, lifecycle, advisories, entitlement checks | `PackRegistry` | `pack.published`, `pack.advisory_raised` | pack_*, requirement, testing_procedure |
| rules-runtime | CEL + decision tables, fact resolver, evaluation log | `RulesRuntime.evaluate(ruleSet, facts)` | — | rule, rule_version, rules_runtime_version, rule_evaluation |
| retrieval | Hybrid search with tenant + ABAC predicates | `RetrievalService.search(query, scope)` | — | evidence_chunk (partitioned), knowledge chunks |
| evidence-metadata | Evidence records/versions, provenance, mappings, export manifests | `EvidenceService` | `evidence.updated`, `evidence.expired` | evidence_* |
| evidence-planning | Evidence requirements, requests, assignments | `EvidencePlanningService` | — | evidence_requirement, evidence_collection_job |
| connections | Connector records, secrets, verification | `ConnectionService` | — | connection |
| validation | Sufficiency and freshness evaluation, contradiction records | `ValidationService` | — | (validation results) |
| verification | Verification records, escalation | `VerificationService` | — | verification_result |
| findings-remediation | Compliance findings, security findings, remediation | `FindingService` | `remediation.completed` | compliance_finding, security_finding, remediation |
| test-catalogue / tool-registry | Reference data for tests and tools | `TestCatalogue` | — | security_test_definition, security_tool |
| test-planning | Plans, ownership proofs | `TestPlanningService` | — | security_test_plan, target_ownership_proof |
| review-approval | Review queue, approvals (three kinds), SoD | `ReviewService` | `approval.granted` | human_review, approval |
| reporting | Report generation via render sandbox | `ReportService` | `report.generated` | report |
| continuous | Event intake, impact analysis, migration proposals | `ContinuousService` | — | (impact records) |
| commercial | Subscriptions, entitlements, metering, quota counters | `EntitlementService`, `QuotaService` | — | subscription, entitlement, usage_record, quota_counter |
| notification | In-app and email notifications (no evidence content) | `Notifier` | — | notification |
| audit | Audit insert, Merkle batcher, verifier | `AuditLog.record(…)` | — | audit_event, audit_batch |

## 3. Transition service (ADR-0025)

Every status change, from any caller (UI action, agent tool, rule outcome, reviewer decision), uses one algorithm:

```text
propose(assessmentVersionId, requirementId, dimension, proposedValue, basis, actor):
  1  authorize(actor, "status.propose", assessmentVersion)          # identity-access
  2  BEGIN; SET LOCAL app.tenant_id = actor.tenant
  3  lock requirement_status row FOR UPDATE
  4  reject if assessmentVersion is approved/closed (immutable) → 409 VERSION_IMMUTABLE
  5  ruleResults = rulesRuntime.evaluate(pinned rules for requirement, facts)   # pinned runtime
  6  verdict = guardrails.evaluate(current, proposed, basis, ruleResults)
       → ALLOW | DOWNGRADE(to) | ESCALATE(reviewTask) | REJECT(reasons)
  7  if ALLOW/DOWNGRADE: write requirement_status + history(actor, basis, ruleEvalIds, verdict)
     if ESCALATE: write status = *_review_required; create review task
  8  outbox.add(requirement.status_changed); audit.record(...)
  9  COMMIT
```

### 3.1 Guardrail checks (deterministic)

| Check | Applies to | Outcome on failure |
|---|---|---|
| G1 Applicability resolved | finding → satisfied / not_satisfied | REJECT |
| G2 Sufficiency rule passed with pinned runtime | finding → satisfied | DOWNGRADE → insufficient_evidence |
| G3 Min trust level and procedure types met | finding → satisfied | DOWNGRADE → insufficient_evidence or assessor_review_required |
| G4 No T0 (AI draft) or declaration-only basis | finding → satisfied | DOWNGRADE → assessor_review_required |
| G5 Critical requirement has verification record | finding → satisfied | ESCALATE (start verification graph) |
| G6 Citations resolve to pinned catalogue / knowledge | any AI-proposed status with rationale | REJECT |
| G7 N/A needs justification + granted approval | applicability → not_applicable | ESCALATE (approval task) |
| G8 Missing evidence never → N/A or not_satisfied | applicability, finding | REJECT |
| G9 Scope exclusion not justified only by encryption / tokenization / segmentation | scope decision → out_of_scope | REJECT |
| G10 Testing status `blocked` never counted as completed | testing | REJECT |
| G11 Remediation closure needs validated closure evidence + reviewer | remediation → closed | ESCALATE |
| G12 Assessment completion: coverage complete, no conditional applicability, no pending approvals, no pack advisory | lifecycle → approved_readiness | REJECT with blocking list |
| G13 Restricted vocabulary in rationale ("certified", "PCI compliant") | any free text | REJECT |

## 4. Assessment lifecycle state machine

Core owns state; graphs are workers. `RunCoordinator` starts or resumes a graph run with a fresh OBO token (ADR-0018) and records the run in `assessment_version.runs`.

| State | Entry action (Core) | Graph run | Exit condition → next |
|---|---|---|---|
| discovery | — | Graph 1 | Profile proposed → profile_confirmation |
| profile_confirmation | Review task for customer | — | Confirmed → scoping; rejected → discovery |
| scoping | — | Graph 2 (scope part) | Scope proposals saved → scope_review |
| scope_review | Review task | — | Approved → applicability; revise → scoping; missing facts → discovery |
| applicability | — | Graph 2 (applicability, parallel per requirement) | All requirements have a status (N/A may be pending) → planning |
| planning | — | Graph 3 (planning) | Evidence and test plans saved → collection |
| collection | Evidence requests issued | Graph 3 (collection) | Required collection attempted → testing_authorization (if tests) or validation |
| testing_authorization | Authorization tasks | — | All plans authorized or declared blocked → pending_test_results |
| pending_test_results | Jobs signed and queued | — | All jobs terminal → validation |
| validation | — | Graph 4 (validation, cross-evidence) | Scope/applicability change → scoping; else → verification |
| verification | — | Verification graph (critical / high-risk only) | All verifications recorded → gap_analysis |
| gap_analysis | Coverage recomputed | Graph 4 (gaps, remediation) | → reporting |
| reporting | — | Graph 5 | Draft report generated → final_review |
| final_review | Per-requirement acceptance + review tasks | — | More evidence → collection; approved → approved_readiness |
| approved_readiness | Version becomes immutable | — | Monitoring enabled → monitoring |
| monitoring | Event subscriptions | Core-started targeted runs | Material change → new assessment version |

Interrupts are implemented as Core review tasks; graphs end their run at an interrupt and are resumed by Core when the task is decided. Pending human-approval requests expire per FR-REV-03 (a).

## 5. AI orchestration service

### 5.1 Run protocol

| Step | Detail |
|---|---|
| Start | `POST /internal/runs` from Core (mTLS) with `{graph, graphVersion, threadId, assessmentVersionId, input, oboToken}`. The token is held in memory for the run only. |
| Resume | `POST /internal/runs/{threadId}/resume` with the decision payload and a fresh OBO token. |
| Cancel | `POST /internal/runs/{threadId}/cancel`; graph stops at the next node boundary. |
| Completion | AI service calls `complete_run` tool; Core advances the lifecycle. |
| Limits | Per run: max node steps 200, max tool calls 500, token budget from assessment allowance, wall time 30 min per run segment (longer work is split by Core). |

### 5.2 Graph state (checkpointed, references only)

```text
GraphState {
  threadId, assessmentVersionId, graphVersion
  cursor: { phase, requirementBatch: [requirementId], position }
  pendingToolCalls: [ { callId, tool, idempotencyKey } ]
  proposals: [ proposalId ]          # stored in Core
  counters: { steps, toolCalls, tokensUsed }
  lastError?: { code, at }
}
```

No chat text, evidence excerpts, LLM output or tokens are checkpointed (ADR-0003). Checkpoint payloads are encrypted with the tenant data key (encryption context = tenant + thread).

### 5.3 Graph composition

| Graph | Nodes (agents and helpers) | Parallelism |
|---|---|---|
| Discovery | gather_context → extract_facts → ask_clarifications → build_architecture → propose_profile | Document extraction in parallel per evidence item |
| Scoping & Applicability | evaluate_scope_rules → propose_scope → (resume) → evaluate_applicability → propose_applicability | Applicability fan-out per requirement batch (fair-share limited) |
| Planning & Collection | plan_evidence → plan_tests → map_existing → request_collection → prepare_documents | Per evidence definition |
| Validation & Gaps | validate_evidence → correlate_cross_evidence → detect_changes → analyse_gaps → recommend_remediation | Per requirement batch |
| Verification | rerun_rules → independent_review_prompt → compare → propose_verification_result | Per conclusion |
| Reporting | assemble_report_data → draft_narrative → submit_report | — |

Every node that reaches a conclusion calls a `propose_*` tool. It never writes status directly.

### 5.4 LLM gateway contract

```text
GatewayRequest  { taskType, schemaId, messages[], tools?, budgetKey, assessmentVersionId, maxTokens, temperature }
GatewayResponse { output (schema-validated), citations[], model, modelVersion, promptVersion, usage{in,out}, costMicros, latencyMs }
```

| Step | Rule |
|---|---|
| Policy | Allowed providers and geography from tenant model policy; global inference profile denied unless allowed (ADR-0024) |
| Budget | Atomic decrement of assessment and tenant budgets; fair-share semaphore (ADR-0026) |
| Minimisation | Only task-scoped context; evidence content passes the DLP service first; evidence never in the system role |
| Output | JSON-schema validation; up to 2 repair retries; then fail with `OUTPUT_INVALID` |
| Fallback | Only to another approved model in the same policy; recorded |
| Record | Usage and versions to Core; prompts/responses to the LLM trace store (encrypted, 30 days) |

## 6. Retrieval (Core)

```text
search(query, queryEmbedding, scope{tenant from token, org/product/env/assessment}, repo, filters, k):
  sem  = SELECT … FROM evidence_chunk_p<tenant> WHERE <ABAC predicates> ORDER BY embedding <=> :q LIMIT 4k
  kw   = SELECT … WHERE tsv @@ websearch_to_tsquery(:query) AND <ABAC predicates> LIMIT 4k
  rank = reciprocal_rank_fusion(sem, kw, c=60) → top k
  return chunks with citation {evidenceVersionId, location, hash}
```

The authoritative repository uses the same algorithm over `knowledge_chunk` filtered by pinned knowledge version. Retrieval never decides coverage (FR-COV-01).

## 7. Rules runtime

| Item | Design |
|---|---|
| Engine | cel-java (verify licence), compiled once per rule version and cached by (rule version, runtime version) |
| Facts | Fact resolver builds a typed map: `environment.*`, `component.*`, `flow.*`, `evidence.<definitionId>.*`, `assessment.*`. Unknown facts → rule result `not_evaluable` |
| Limits | Max evaluation cost per expression, max 10 ms per rule, no I/O |
| Extension functions | Versioned library (e.g. `cidr.contains`, `tls.atLeast`, `date.ageDays`), part of the rules runtime version |
| Logging | `rule_evaluation {ruleVersionId, runtimeVersion, inputsHash, inputsRef, result, at}` |

## 8. Evidence pipeline and collectors (Evidence service, Python)

### 8.1 Stage messages

| Queue (FIFO, group = tenant) | Producer → consumer | Message |
|---|---|---|
| `ingest.received` | S3 event → scanner | `{objectKey, tenant, uploadId, source}` |
| `ingest.scanned` | scanner → parser launcher | `{uploadId, verdict}` |
| `ingest.parsed` | parser task → DLP service | `{uploadId, parseOutputKey, parserVersion}` |
| `ingest.cleaned` | DLP → Core evidence API (HTTP) | Evidence record + provenance |

Retries: each stage retries 3 times with backoff, then DLQ + operator alert; the upload status becomes `failed` (visible to the uploader). Parser tasks time out after 10 minutes.

### 8.2 Collector interface

```text
interface Collector:
  capabilities() -> [Capability]
  verify(connection) -> VerificationResult
  collect(job: {connectionId, capability, scope, idempotencyKey}) -> CollectionResult  # output objects written to quarantine
```

Collectors run on the collector node group, reach customers only through the SSRF-safe proxy, read secrets by connection with session tags (ADR-0023), and write output into quarantine like any upload.

## 9. Security testing

### 9.1 Signed job (JWS, KMS ECDSA P-256)

```text
header  { alg: ES256, kid: <job-signing key id> }
claims  { jti, iss: "psc-authorization", aud: "psc-worker-manager:<cell>",
          tenant, assessmentVersionId, planId, testId, toolId, toolVersion, profileId,
          targets: [{ host?, ip, ports: [..], proofId }],
          window: { notBefore, notAfter }, rate: { rps, concurrency },
          intrusive: bool, approvals: [principalIds], credentialRef?, resultsPrefix,
          iat, exp }
```

### 9.2 Worker manager loop (testing account)

```text
on job message:
  verify JWS (public key pinned), aud, exp, window, jti not seen, jti not in revocation list
  create per-task security group: egress only to targets[].ip:ports (+ proxy)
  launch task (Fargate or ephemeral EC2) with no role; env: presigned PUT for resultsPrefix only
  report status RUNNING to status queue
  watch: control queue (cancel/kill), revocation list (every 15 s), window end, max runtime
on kill/cancel: swap task SG → deny-all; stop task; invalidate presigned URL (short TTL); report CANCELLED
on completion: report COMPLETED with result object keys; delete per-job credentials and SG
```

### 9.3 Adapter interface (inside the job task)

```text
interface ToolAdapter:
  capabilities(); validateTarget(target); validateProfile(profileId)
  run(job) -> RawResult            # tool invoked with fixed argument templates; no free-form arguments
  normalize(raw) -> NormalizedFindings
```

## 10. Verification, reporting, notifications

| Component | Design |
|---|---|
| Verification graph | Inputs: proposal id, evidence ids, rule evaluations. Separate prompt set and model tier; cannot read the originating node's reasoning. Output: agree / disagree / insufficient, with reasons. Disagreement or insufficiency → review task. |
| Reporting | Core assembles report data (only accepted statuses shown as final); renders HTML in a network-less sandbox → PDF/DOCX/XLSX/JSON; mandatory label; CSV/XLSX formula neutralisation; report pins snapshot. |
| Notifications | Event → template (no evidence content) → in-app + SES email; per-user preferences; webhooks in Phase 7 through the egress proxy with HMAC signature. |

## 11. Commercial, quotas and fairness

| Item | Design |
|---|---|
| Entitlement check | On assessment creation, pack selection, test plan submission, AI run start |
| Quota counters | `UPDATE quota_counter SET count = count + :n WHERE key = :k AND count + :n <= limit RETURNING count` — fail if no row returned |
| Fair share | Gateway keeps per-tenant concurrency semaphores and allocates Bedrock TPM by weight (plan) across active tenants every 10 s |
| Metering | Usage records emitted per AI call, storage day, test job, assessment |

## 12. Audit batcher

Every 5 minutes: per tenant, collect new `audit_event` rows by sequence, compute Merkle root, chain with previous root, write `audit_batch`, put `{tenant, fromSeq, toSeq, root, prevRoot}` to the Object Lock bucket in the log-archive account. Platform chain for platform events. Daily verifier recomputes and alerts (ADR-0017).

## 13. Failure handling matrix

| Failure | Detection | Behaviour |
|---|---|---|
| LLM timeout / throttling | Gateway | Retry with backoff (max 3); then node fails; run pauses with `lastError`; Core retries the run segment once, then raises an operator alert |
| Output schema invalid | Gateway | 2 repair attempts; then `OUTPUT_INVALID`, item marked `assessor_review_required` |
| Tool call 409/412 | Tool client | Re-read and re-propose once |
| Worker task crash | Worker manager | Job `FAILED` with reason; never `COMPLETED`; coverage shows test not completed |
| Parser crash / timeout | Stage retry | DLQ after 3; upload `failed` |
| DB failover | Connection pool | Retries idempotent operations; outbox ensures events are not lost |
| Queue poison message | DLQ alarm | Operator replay after fix (idempotent consumers) |

## 14. Open items

| ID | Item |
|---|---|
| LLD-O1 | cel-java licence and maturity check (ADR-0007) |
| LLD-O2 | Exact token-budget defaults per plan (Step 7 estimates) |
| LLD-O3 | Discovery fact catalogue format (`discovery.json`) — first draft with the PCI DSS pack once B-01 clears |
| LLD-O4 | SSE vs WebSocket for chat streaming through Core (SSE proposed) |
