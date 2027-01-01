# Low-Level Design (LLD)

| Field | Value |
|---|---|
| Status | **DRAFT — pending approval at Checkpoint B.** No production code. |
| Version | 0.2 · 2026-11-30 — revised after the security review (SR-xx) |
| Inputs | HLD v0.2, ADR-0001…0027, FRS v0.2, NFRS v0.2, DATA_MODEL v0.1, schemas in `architecture/schemas/` |
| Contracts | `api/openapi-core.yaml` (external REST), `api/agent-tools.json` + `INTERNAL_TOOL_CONTRACTS.md` (AI → Core tools) |
| Companions | `SECURITY_ARCHITECTURE.md`, `THREAT_MODEL.md` |

---

## 1. Cross-cutting conventions

| Concern | Design |
|---|---|
| API style | REST/JSON, OpenAPI 3.1, path prefix `/api/v1`. Breaking changes only in a new major version; deprecation ≥ 6 months (NFR-MNT-04). |
| Sessions | BFF: server-side session cookie (`__Host-`, HttpOnly, Secure, SameSite=Strict) + `X-CSRF-Token` on state-changing requests; no bearer tokens in the browser; separate token types per listener (ADR-0028) |
| Tenant context | Never a request parameter. Derived from the session (active tenant + membership scope) or the certificate-bound OBO token (ADR-0009, ADR-0018). Any `tenantId` in a body is ignored and logged. |
| Scope errors | Objects outside the caller's scope return **404**, never 403 (no existence oracle). |
| Authorization metadata | Every operation carries `x-authz` (action, resource, listener, scope, stepUp, sod); the permission-matrix tests are generated from it. |
| Step-up | Transaction-bound WebAuthn over a single-use challenge (ADR-0028) on the operations flagged `stepUp: true`. |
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
| architecture-model (code: `architecture`) | Architecture versions, components, flows, diff; facts are in `discovery` | `ArchitectureService` | — | architecture_* |
| compliance-intelligence | Scope and applicability decisions, rule invocation | `ScopeService`, `ApplicabilityService` | — | scope_decision, applicability_decision |
| coverage | Deterministic enumeration and coverage counters | `CoverageService.compute(assessmentVersion)` | `coverage.changed` | (projections) |
| pack-registry | Pack install, verification, lifecycle, advisories, entitlement checks | `PackRegistry` | `pack.published`, `pack.advisory_raised` | pack_*, requirement, testing_procedure |
| rules-runtime | CEL + decision tables, fact resolver, evaluation log | `RulesRuntime.evaluate(ruleSet, facts)` | — | rule, rule_version, rules_runtime_version, rule_evaluation |
| retrieval | Hybrid search with tenant + ABAC predicates | `RetrievalService.search(query, scope)` | — | evidence_chunk (partitioned), knowledge chunks |
| evidence-metadata | Evidence records/versions, provenance, mappings, export manifests | `EvidenceService` | `evidence.updated`, `evidence.expired` | evidence_* |
| evidence-planning | Evidence requirements, requests, assignments | `EvidencePlanningService` | — | evidence_requirement |
| connections | Connections with their credentials, collection plans and jobs (ADR-0023 amendment 2) | `ConnectionService`, `CollectionSteps`; implements the port `CollectionOrigins` | `connection.paused` | connection, evidence_collection_plan, evidence_collection_job |
| validation | Sufficiency and freshness evaluation, contradiction records | `ValidationService` | — | (validation results) |
| verification | Verification records, escalation | `VerificationService` | — | verification_result |
| findings-remediation (package `findings`) | Gaps (computed from the statuses), remediation; security findings from M7 | `Remediations`; implements the port `ClosureEvidence` | `remediation.completed` | compliance_finding, security_finding, remediation |
| test-catalogue / tool-registry (package `testcatalogue`) | The tests of the pinned pack, joined with the tools that are switched on | `TestCatalogue` | — | security_tool (the tests are artefacts of the pack) |
| test-planning (package `testing`) | Needed and blocked tests, plans, ownership proofs, permissions, signed jobs, their results and the stop (ADR-0022, ADR-0012 amendment 1) | implements the ports `TestPreparation` and `TestRecords`, and the review kind `test_plan_approval` | — | security_test_plan, security_test_plan_revision, security_test_block, target_ownership_proof, security_test_authorization, security_test_job |
| commoncontrols | Control library in use, links between assessments, which requirements have a control in common (ADR-0035) | `CommonControls` | — |
| review-approval | Review queue, approvals (three kinds), SoD | `ReviewService` | `approval.granted` | human_review, approval |
| reporting | Reports as fixed copies of the results; writes PDF, Excel and JSON from them (ADR-0023 amendment 1) | implements the port `DraftReports` | — | report |
| continuous | Event intake, impact analysis, migration proposals | `ContinuousService` | — | (impact records) |
| assessors | Qualification, independence and notes of outside assessors; whether somebody may sign off (ADR-0025 amendment 6) | `AssessorStanding`, `AssessorQualifications` | — | assessor_qualification, independence_declaration, assessor_note |
| commercial | Plans, bookings, monthly statements, entitlements, metering, quota counters (ADR-0026) | `EntitlementService`, `Quotas`, `PlanAdministration` | — | subscription, entitlement, usage_record, quota_counter |
| notification | In-app and email notifications (no evidence content) | `NoticeSource` (each module says who is told about its subjects, and whether that still holds), `MailSender` | domain events | notification, notification_preference, email_outbox, due_reminder |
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
| G5 Critical requirement has verification record | finding → satisfied | ESCALATE (confirmation by a second assessor, ADR-0025 amendment 5) |
| G6 Citations resolve to pinned catalogue / knowledge | any AI-proposed status with rationale | REJECT |
| G7 N/A needs justification + granted approval | applicability → not_applicable | ESCALATE (approval task) |
| G8 Missing evidence never → N/A or not_satisfied | applicability, finding | REJECT |
| G9 Scope exclusion not justified only by encryption / tokenization / segmentation | scope decision → out_of_scope | REJECT |
| G10 Testing status `blocked` never counted as completed | testing | REJECT |
| G11 Remediation closure needs validated closure evidence + reviewer | remediation → closed | ESCALATE |
| G12 Assessment completion: coverage complete, no conditional applicability, no pending approvals, no pack advisory | lifecycle → approved_readiness | REJECT with blocking list |
| G13 Restricted vocabulary in rationale ("certified", "PCI compliant") | any free text | REJECT |
| G14 A requirement whose required test is `blocked` or not done yet cannot be Satisfied (G12 checks this again at completion); `blocked` findings must reference a Core-recorded blocked test; the testing dimension is written only by Core | finding, testing | REJECT |
| G15 SoD: acceptor is not the run initiator, proposal author, or uploader/collector of cited evidence (ADR-0018 rev 3) | acceptance, approvals | REJECT |
| G16 AI conclusion needs review: an AI-sourced finding of satisfied, not satisfied or not applicable that the other guards allow is escalated to `assessor_review_required` with a finding-acceptance review; an assessor's approval applies the escalated value (increment 1.6a, ADR-0018 amendment 1) | finding (AI source) | ESCALATE |

Implementation (increment 1.3, ADR-0025 amendment 1): guards live in `transition/internal/guard`, one class each. ESCALATE writes `not_applicable_pending_approval` (applicability), `assessor_review_required` (finding) or `closure_submitted` (remediation) and raises the review task; a reviewer's approval re-enters the transition service and is applied exactly or refused. G2–G5, G8, G11 and G14 read evidence, verification, test and closure data through ports that are empty until 1.5, 1.6 and Phase 4, so they fail closed. G9, G12 and G15 run at their own entry points (scope decisions, completion, acceptance and reviews).

## 4. Assessment lifecycle state machine

Core owns state; graphs are workers. `RunCoordinator` starts or resumes a graph run with a fresh OBO token (ADR-0018) and records the run in `assessment_version.runs`.

| State | Entry action (Core) | Graph run | Exit condition → next |
|---|---|---|---|
| discovery | — | Graph 1 | Profile proposed → profile_confirmation |
| profile_confirmation | Review task for customer | — | Confirmed → scoping; rejected → discovery |
| scoping | — | Graph 2 (scope part) | Scope proposals saved → scope_review |
| scope_review | Review task | — | Approved → applicability; revise → scoping; missing facts → discovery |
| applicability | — | Graph 2 (applicability, parallel per requirement) | All requirements have a status (N/A may be pending) → planning |
| planning | — | Graph 3 (planning) | Evidence requested or received for at least one requirement that applies, or recorded as missing for all → collection |
| collection | Evidence requests issued | Graph 3 (collection) | → testing_authorization (if tests) or validation. Every way into validation needs, for every requirement not approved as not applicable, requested or received evidence or a person's reasoned record that it is missing |
| testing_authorization | Authorization tasks | — | All plans authorized or declared blocked → pending_test_results |
| pending_test_results | Jobs signed and queued | — | All jobs terminal → validation |
| validation | — | Graph 4 (validation, cross-evidence) | Scope/applicability change → scoping; else → verification |
| verification | — | Verification graph (critical / high-risk only) | No confirmation of a critical result is open (approved or rejected) → gap_analysis |
| gap_analysis | Coverage recomputed | Graph 4 (gaps, remediation) | → reporting |
| reporting | — | Graph 5 | Draft report generated → final_review |
| final_review | Per-requirement acceptance + review tasks | — | More evidence → collection; approved → approved_readiness |
| approved_readiness | Version becomes immutable | — | Monitoring enabled → monitoring |
| monitoring | Event subscriptions | Core-started targeted runs | Material change → new assessment version |

Exit conditions in the table are **Core-computed predicates** over business state; the AI's `complete_run` outcome is advisory and never advances the lifecycle by itself (SR-11). Completion (`approved_readiness`) is allowed with blocked tests only when each is listed as a limitation in the report and none of the affected requirements is Satisfied (G14).

Interrupts are implemented as Core review tasks; graphs end their run at an interrupt and are resumed by Core when the task is decided. Pending human-approval requests expire per FR-REV-03 (a).

## 5. AI orchestration service

### 5.1 Run protocol

| Step | Detail |
|---|---|
| Start | `POST /internal/runs` from Core (mTLS) with `{graph, graphVersion, threadId, assessmentVersionId, input}` plus the OBO token in a separate field that the framework stores **only** in an in-memory map keyed by thread id — never in LangGraph `configurable`, state, metadata or checkpoint writes. Every tool call carries `X-Run-Thread-Id`; Core rejects a mismatch with the token's thread. OBO lifetime 15 min, certificate-bound, re-minted on resume or via `refresh_obo` (ADR-0018 rev 3). |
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
| Discovery | read (chat, facts, evidence; one model call; facts and systems to confirm, reply) → ask (what is still missing, in the pack's words) → finish (0.4.0; the profile is fixed by a person, not by the AI) | One after the other |
| Scoping & Applicability | plan → applicability (one undetermined requirement per step: rules, reason, proposal) → components (all undecided) → finish, naming what stays undetermined (0.4.0) | One after the other |
| Planning & Collection | plan_evidence → plan_tests → map_existing → request_collection → prepare_documents | Per evidence definition |
| Validation & Gaps | plan → index_evidence → validate (one requirement per step: read, guidance of the pack, one model call, quote check, suggestions, finding, measure; of evidence that is too long the best matching passages, which give suggestions but no finding) → wait_for_review → finish (0.3.0; correlation across requirements and change detection later) | One after the other |
| Verification | rerun_rules → read requirement and evidence → independent_review_prompt → quote check, compare → propose_verification_result (0.3.0) | Per conclusion |
| Reporting | assemble_report_data → draft_narrative → submit_report | — |

Every node that reaches a conclusion calls a `propose_*` tool. It never writes status directly.

### 5.4 LLM gateway contract

```text
GatewayRequest  { taskType, schemaId, messages[], tools?, budgetKey, assessmentVersionId, maxTokens }
GatewayResponse { output (schema-validated), citations[], model, modelVersion, promptVersion, usage{in,out}, costMicros, latencyMs }
```

| Step | Rule |
|---|---|
| Policy | Allowed providers and geography from tenant model policy; global inference profile denied unless allowed (ADR-0024). Bedrock model-invocation logging kept disabled by SCP/Config and data retention set to `none`, which rules out models that require retention (ADR-0013 amendment 1); external tracing SDKs blocked (ADR-0013 rev 3) |
| Budget | Atomic decrement of assessment and tenant budgets; fair-share semaphore (ADR-0026) |
| Minimisation | Only task-scoped context; evidence content passes the DLP service first; evidence never in the system role |
| Output | JSON-schema validation; up to 2 repair retries; then fail with `OUTPUT_INVALID` |
| Fallback | Only to another approved model in the same policy; recorded |
| Record | Usage and versions to Core; prompts/responses to the LLM trace store (encrypted, 30 days) |

## 6. Retrieval (Core)

Built in M5 with words only (ADR-0005 amendment 1); ranking by meaning joins later by reciprocal rank fusion.

```text
search(query, scope{tenant and products from the session or token}, assessment?, requirements?, k):
  all  = websearch_to_tsquery(query);  some = the same words joined by "or"
         (only `all` counts if the person used quotation marks, a minus or "or")
  SELECT best passage per page FROM evidence_chunk JOIN the current evidence version, assessment
   WHERE tenant AND product in scope AND words @@ some
   ORDER BY words @@ all DESC, ts_rank_cd DESC LIMIT k
```

| Item | Design |
|---|---|
| Index | A consumer of `evidence.updated` reads the evidence through `EvidenceTexts` (checksum checked) and replaces its pieces. Existing evidence was announced again by V34. What is still not searchable ten minutes after acceptance is announced again every six hours (`IndexSweep`) |
| Result for a person | Assessment, file, page, passage; how many files they may open were not searched. Never a count of anything else |
| Result for the AI | Only the assessment of the run's token, without drafts written by AI; untrusted text |
| Guidance | Separate operation, tool and table; sections about the requirement first. May be cited in a draft finding (stored apart from quotes), never as evidence |
| Cost | A search needs a word to look for; three searches by people at once per Core, three seconds each, otherwise 503 `TRY_AGAIN`. Texts are read for the best matches only |
| Coverage | Search never decides it (FR-COV-01) |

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

Standard queues with a dead-letter queue each; message group = tenant for `ingest.scanned` and `ingest.parsed` (ADR-0010 amendment 8). In AWS
they are the `scan`, `parse` and `dlp` queues of `infrastructure/modules/sqs`.

| Queue | Producer → consumer | Message |
|---|---|---|
| `ingest.received` | S3 event → scanner | The S3 event; the upload comes from the object key |
| `ingest.scanned` | scanner → parser launcher | `{uploadId, quarantineKey, sha256}`; only clean files are sent |
| `ingest.parsed` | parser task (incl. OCR and embedded/hidden-content extraction) → DLP service, sent by the parser launcher | `{uploadId, quarantineKey, intermediateKey, sha256, intermediateSha256}` — the DLP service receives text and structured output only |
| `ingest.cleaned` | DLP → Core evidence API (HTTP) | Evidence record + provenance |

The evidence API derives tenant and assessment from the server-side upload/job record keyed by `uploadId`/`jobId` and enforces one-time stage transitions; any tenant value in a message is ignored (ADR-0010 rev 3). Retries: each stage tries 4 times with backoff (a parser task without a result: 2), then reports the upload `failed` (visible to the uploader) and alerts an operator through the DLQ if it could not. If the stage itself dies, SQS delivers the message again, up to 3 deliveries (so at most 12 tries), and then moves it to the DLQ. The upload then has no outcome until Core fails it 12 hours after its creation. After 13 hours the sweeper deletes the original and parser output of every finished upload and reports that to Core (ADR-0010 amendment 10; the sweeper does not run on AWS yet). The code for S3 and SQS deletes a message only after its stage has returned and keeps it hidden until then; if Core cannot be reached, it keeps message and original for the next delivery (amendment 11). The parse stage is a launcher: it starts one isolated task per file with two links valid for 15 minutes, and judges the stored output itself (amendment 12). A repeated message changes nothing: Core answers a matching late report as a no-op, and only the stage whose turn it is can fail an upload (ADR-0010 amendment 9). A parser task has 3 minutes for parsing and 8 for OCR, and ends itself when its links expire.

### 8.2 Collector interface

```text
interface Collector:
  provider
  readers: { capability -> read(client, resource, findings) }
  client(assignment, practice) -> SafeClient      # only the host of the connection
  verify(client, resource)
```

Built in M6 (`psc_evidence.collectors`, ADR-0023 amendment 2): GitHub and Jenkins, one program with its own certificate. It takes one job from Core, reads, reports checksum, size and what was not read, and posts the JSON file with the form Core signed. `tests/collectors` holds one suite for the 18 requirements of FR-COL-02 for every collector.

The rest of this section describes the deployment on AWS (M8).

Each collection job runs as its own short-lived task with a per-job identity and **receives** short-lived credentials from Core (assumed with the connection's external ID and `sts:SourceIdentity`, or a short-lived OAuth access token); collectors cannot read Secrets Manager or tenant keys. They reach customers only through the SSRF-safe proxy with the canonical dual-stack deny list, and write output into quarantine like any upload (ADR-0023 rev 2).

## 9. Security testing

> **Built so far (M7):** the local form of ADR-0012 amendment 1 in `security-testing/`: Docker containers instead of Fargate tasks, a gateway container instead of the proxy task, a file instead of DynamoDB. What follows is the target on AWS (M8).

### 9.1 Signed job (JWS, KMS ECDSA P-256)

```text
header  { alg: ES256, kid: <job-signing key id> }
claims  { jti, iss: "psc-authorization", aud: "psc-worker-manager:<cell>",
          tenant, assessmentVersionId, planId, planDigest, authzRecordId, authzDocSha256,
          testId, toolId, toolVersion, imageDigest, profileId,
          targets: [{ kind: l7_host|ip, host?, ip, ports: [..], proofId }],
          window: { notBefore, notAfter }, rate: { rps, concurrency }, maxRuntimeSec, maxRequests,
          intrusive: bool, approvals: [principalIds], credentialJwe?, resultsPrefix: results/<tenant>/<jobId>/,
          iat, exp }
```

`credentialJwe` is the scan credential re-encrypted by Core to the worker manager's ephemeral per-job public key; the JWS covers its hash (ADR-0012 §9).

### 9.2 Worker manager loop (testing account, management VPC)

```text
every 15 s: fetch signed revocation list; if missing or older than 60 s → fail closed (start nothing, stop running jobs)
on job message:
  verify JWS (pinned JWKS), aud, exp, window; DynamoDB conditional put on jti (TTL = exp; same message idempotent)
  re-check ownership proofs for IP targets via AWS-linked accounts where applicable (ADR-0022)
  create proxy SG and worker SG; revoke default IPv4/IPv6 egress; add pinned rules
    (worker SG → proxy only; proxy SG → targets[].ip:ports only); read back and compare with the job → mismatch = Blocked
  launch per-job egress proxy task (Host/SNI allowlist, no off-allowlist redirects, rate, concurrency, maxRequests)
  launch worker task (no task role; execution role pulls imageDigest only); presigned POST (key prefix = resultsPrefix, TTL 5 min, re-issued)
  report RUNNING to status queue
  watch: control queue, revocation list, window end, maxRuntimeSec
on cancel/kill: subnet NACL deny + Network Firewall stateless drop rule for job addresses (stateful changes affect only new flows); bucket-policy deny on resultsPrefix;
                StopTask; report CANCELLED
on completion: report COMPLETED with result keys under resultsPrefix only; delete SGs, proxy task, credentials
break-glass (independent): Core-account EventBridge → testing-account Lambda applies firewall/NACL deny and stops tasks
```

### 9.3 Adapter interface (inside the worker task)

```text
interface ToolAdapter:
  capabilities(); validateTarget(target); validateProfile(profileId)
  run(job) -> RawResult            # fixed argument templates; traffic only via the job's proxy (or pinned IPs for raw-socket tools)
  normalize(raw) -> NormalizedFindings
```

Core accepts results only under the job's `resultsPrefix`, runs them through the full ingestion pipeline, and assigns trust level T3; platform scan results alone cannot satisfy a critical requirement.

## 10. Verification, reporting, notifications

| Component | Design |
|---|---|
| Verification graph | Inputs: proposal id, evidence ids, rule evaluations. Separate prompt set and model tier; cannot read the originating node's reasoning. Output: agree / disagree / insufficient, with reasons. Disagreement or insufficiency → review task. |
| Reporting | Core copies the results into one JSON document (only accepted results shown as final) with its checksum; PDF, XLSX and JSON are written from it on each download, without a browser or anything that loads (ADR-0023 amendment 1). Sections come from the pack's template, else from the platform's standard one. Mandatory label; formulas neutralised; restricted words checked over the whole report. The final review needs a gap assessment of the same version (`LIFECYCLE_NO_DRAFT_REPORT`). |
| Notifications | A consumer of the domain events asks the module of the subject for the recipients, checks that each is still a member who may open it, and stores kind and subject; from the event itself it takes only who acted (they are not told) and whose key was suspended. Reading asks again, so a notice goes when it no longer applies. Runs and refused files are announced by database triggers, because database functions end them too. An hourly job announces what is due within 3 days or overdue, once each. Emails: security kinds always, others by preference and at most one per kind, person and hour. Until M8 they are written to a folder (`local`/`test` only); Core does not start with email switched on and no sender. The portal asks for the count when the screen changes, not by a timer, which would keep an abandoned session alive. Webhooks in Phase 7 through the egress proxy with HMAC signature. |

## 11. Commercial, quotas and fairness

| Item | Design |
|---|---|
| Entitlement check | On assessment creation, pack selection, test plan submission, AI run start |
| Quota counters | `Quotas.require(quota, amount)` in the transaction that creates something: lock the company's row in `quota_counter`, count live use, refuse with 429 `QUOTA_EXCEEDED` above the limit (ADR-0026 amendment 1). Requests per minute: one atomic counter, 429 `TOO_MANY_REQUESTS` with `Retry-After` |
| Fair share | Gateway keeps per-tenant concurrency semaphores and allocates Bedrock TPM by weight (plan) across active tenants every 10 s |
| Metering | Usage records emitted per AI call, storage day, test job, assessment |

## 12. Audit batcher

Every 5 minutes: per tenant, take events committed up to the **snapshot horizon** (oldest in-progress transaction at batch time), build leaves as salted per-field commitments that also cover `requirement_status` history, `approval` rows and issued-report digests, compute the Merkle root, chain it with the previous root, and write `{tenant, fromSeq, toSeq, root, prevRoot}` to the Object Lock bucket in the log-archive account with a deterministic key and `If-None-Match: *`. A platform chain covers platform events. The verifier runs **in the log-archive account** against a read-only replica; pgaudit records owner and break-glass sessions to Object Lock storage (ADR-0017 rev 3). Implementation and the `psc-audit-v1` format: ADR-0017 amendment 1 (`audit/internal/merkle`; verifier command `auditVerify`).

## 13. Failure handling matrix

| Failure | Detection | Behaviour |
|---|---|---|
| LLM timeout / throttling | Gateway | Retry with backoff (max 3); then node fails; run pauses with `lastError`; Core retries the run segment once, then raises an operator alert. **Conflict for review (gate 21, 2026-12-17):** the implemented contract says Core never retries a start or resume (`INTERNAL_TOOL_CONTRACTS.md` §5); this row is not changed silently |
| Output schema invalid | Gateway | 2 repair attempts; then `OUTPUT_INVALID`, item marked `assessor_review_required` |
| Tool call 409/412 | Tool client | Re-read and re-propose once |
| Worker task crash | Worker manager | Job `FAILED` with reason; never `COMPLETED`; coverage shows test not completed |
| AI service killed mid-run (gate 21) | Core's segment deadline | Completed tool results stay in Core; the run stays `running` until its deadline, then `AgentRunExpiry` ends it `interrupted` (`segment_lost`) and owes the thread a stop (ADR-0003 amendment 2). A resume is refused with `STOP_PENDING` until a restarted AI service confirms the stop; the initiator's resume then continues the same thread from its PostgreSQL checkpoint, and a re-executed tool call replays by its key (no duplicate proposal or open review). A graceful shutdown (SIGTERM) keeps the thread open and takes the same path. A third lost segment, or 7 days without a resume, fails the run. Measured by gate 21 (`WorkflowRecoveryAiGateTest`, A1 SIGKILL, A2 SIGTERM) |
| Parser crash / timeout | Stage retry | DLQ after 3; upload `failed` |
| DB failover | Connection pool | Retries idempotent operations; outbox ensures events are not lost |
| Outbox relay stops after publishing, before marking (gate 21 O1) | Relay lease (30 s) | The events are published again after the lease; the queue's message id and the consumer's ledger absorb the repeat (V21) |
| Consumer crashes after committing its effect, before deleting the message (gate 21 O2) | Visibility lease | Redelivered; the consumer's ledger entry, committed with the effect, skips it |
| Queue poison message | DLQ alarm | Dead-lettered at the sixth receive (`max_receives_exceeded`) or at once when the envelope does not match its row (`invalid_envelope`), audited as `eventDeadLettered` in the event's tenant (V21, local queue); operator replay after fix (idempotent consumers). The DLQ alarm comes with SQS |
| Relay or consumer stalls (no error on the request path) | Backlog gauges (V23) | `EventBacklogMetrics` reports the age of the oldest unrelayed outbox event and of the oldest ready message per queue, and a heartbeat; alarms D-11 and D-12 (`operations/ALARMS.md`) |

## 14. Open items

| ID | Item |
|---|---|
| LLD-O1 | cel-java licence and maturity check (ADR-0007) |
| LLD-O2 | Exact token-budget defaults per plan (Step 7 estimates) |
| LLD-O3 | Discovery fact catalogue format (`discovery.json`) — first draft with the PCI DSS pack once B-01 clears |
| LLD-O4 | Closed: SSE through Core with single-use stream tickets (ADR-0028) |
