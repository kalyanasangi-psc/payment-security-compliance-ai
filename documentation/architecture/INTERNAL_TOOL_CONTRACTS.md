# Internal Agent Tool Contracts

| Field | Value |
|---|---|
| Status | **Approved** at Checkpoint B (D-03); Phase 1 tool set implemented in increment 1.6a (§4) |
| Version | 0.3 · 2026-12-08 — Phase 1 tool set, availability codes, transport details (1.6a); 0.2 · 2026-11-30 — revised after the security review (SR-08, SR-10, SR-11, SR-13) |
| Sources | P12-S60 (representative tools), P09-S51 (tool guardrails), ADR-0018, ADR-0021, ADR-0025, ADR-0029 |
| Machine-readable contract | `api/agent-tools.json` (input/output JSON Schemas per tool; this page is generated from it) |

## 1. Rules for every tool

- **Transport and identity:** HTTPS + mTLS (Private CA) to Core /internal/tools/{name}. OBO token required on every call; tenant, ABAC scope, assessment and allowed tools come only from the token (ADR-0018). OBO tokens are certificate-bound and every call carries `X-Run-Thread-Id`, which Core checks against the token (ADR-0018 rev 3).
- **No tenant parameter:** no tool accepts a tenant id; resource ids, connections, environments and packs are checked against the token's tenant, scope and assessment.
- **No free-form targets:** tools take catalogue ids, connection ids and approved target ids — never URLs, ARNs, hostnames, shell or SQL.
- **Proposals, not writes:** `propose` tools go through Core's transition service (ADR-0025); labels, trust levels and verification state are assigned by Core, never by the model.
- **Output sinks:** model text reaches users only through `post_assistant_message`, `ask_clarification`, `submit_report_narrative` and rationale fields, all checked by Core (ADR-0029).
- **Idempotency:** Idempotency-Key scoped to (tenant, run, tool, key) with a request-body hash; replay with the same body returns the original result, a different body returns 409.
- **Outputs:** Tool results are wrapped as {trust: untrusted_tenant_content | platform, data}; tenant-derived content is always marked untrusted. Response caps: 64 KB per call, 2 MB per run segment.
- **Errors:** problem+json with stable code: NOT_FOUND, FORBIDDEN, INVALID_INPUT, GUARDRAIL_REJECTED (violations listed), VERSION_IMMUTABLE, QUOTA_EXCEEDED, CONFLICT (idempotency key reused with another body, or a state conflict such as no change), TOOL_NOT_AVAILABLE (404: in the token, but its Core module does not exist yet), TIMEOUT. Before a call is authenticated the listener answers 401 UNAUTHENTICATED (certificate, including a certificate revoked by the internal CA's CRL, token, binding, thread or membership; one undifferentiated answer, the reason is audited), 503 REVOCATION_STATUS_UNAVAILABLE with `Retry-After: 60` when the CRL can no longer be used (stale or too old; Core's outage, retried by the AI service), 413 PAYLOAD_TOO_LARGE or 411 LENGTH_REQUIRED. Revocation (1.7 L4) is checked on every request against `psc.tools.crl` (required outside `local`/`test`); see INTERNAL_PIPELINE_CONTRACT §1 for the CRL rules.
- **Limits:** Request body 64 KB. Per-run tool-call cap 500 (LLD 5.1), counting refused calls too; the last 10 are only for `complete_run` and `refresh_obo`, so that a run at its limit can still say what it leaves open; per-tool per-run limits below, counting successful calls; response 64 KB per call and 2 MB per run segment; a run segment lasts 30 minutes.
- **Not callable by the AI:** Tools with aiCallable=false are not in any OBO scope; they are listed for P12-S60 traceability. Test submission and cancellation are human or Core actions (SR-11).
- **Name change:** `get_pci_requirement` (P12-S60) is implemented as the generic `get_requirement` (CLAUDE.md §4).

## 2. Tool catalogue

| Tool | Category | AI-callable | Permissions | Side effects | Human approval | Per-run limit | Timeout (ms) | Description |
|---|---|---|---|---|---|---|---|---|
| `get_customer_environment_profile` | read | yes | assessment:read | none | no | — | 10000 | Confirmed Customer Environment Profile for the assessment environment |
| `get_customer_architecture` | read | yes | architecture:read | none | no | — | 10000 | Architecture version with labelled, sourced facts (customer-architecture schema) |
| `get_requirement (§60: get_pci_requirement)` | read | yes | catalogue:read | none | no | — | 10000 | Requirement from the pinned pack catalogue. Generic name because the platform is standard-agnostic (CLAUDE.md §4); replaces get_pci_requirement. packId must be one of the assessment's pinned packs |
| `get_applicable_requirements` | read | yes | assessment:read | none | no | — | 10000 | Deterministically enumerated requirements with applicability for the pinned assessment version |
| `search_customer_documents` | read | yes | evidence:search | none | no | 200 | 5000 | Built in M5 (words only). Core retrieval over the current evidence of the run's assessment; scope from the OBO token; excludes T0 drafts (ADR-0005, SR-10, SR-11) |
| `search_authoritative_knowledge` | read | yes | knowledge:search | none | no | 200 | 5000 | Built in M5. Sections of the guidance in the pinned pack version, those about `requirementId` first; packId must be the pinned pack; empty where the licence does not permit the text. Explains, is never evidence |
| `get_evidence` | read | yes | evidence:read | none | no | — | 10000 | Evidence record version with provenance; content only as DLP-cleaned excerpts |
| `get_aws_inventory` | read | yes | evidence:read | none | no | — | 10000 | AWS resource inventory facts. Reads already-collected evidence; collection itself uses request_collection |
| `get_api_gateway_config` | read | yes | evidence:read | none | no | — | 10000 | API Gateway configuration facts. Reads already-collected evidence; collection itself uses request_collection |
| `get_iam_policies` | read | yes | evidence:read | none | no | — | 10000 | IAM policy facts (no secret values). Reads already-collected evidence; collection itself uses request_collection |
| `get_security_group_rules` | read | yes | evidence:read | none | no | — | 10000 | Security group and NACL facts. Reads already-collected evidence; collection itself uses request_collection |
| `get_s3_security_config` | read | yes | evidence:read | none | no | — | 10000 | S3 encryption, access and logging facts. Reads already-collected evidence; collection itself uses request_collection |
| `get_cloudtrail_config` | read | yes | evidence:read | none | no | — | 10000 | CloudTrail and logging facts. Reads already-collected evidence; collection itself uses request_collection |
| `get_jenkins_pipeline_config` | read | yes | evidence:read | none | no | — | 10000 | CI pipeline security facts. Reads already-collected evidence; collection itself uses request_collection |
| `get_code_analysis_findings` | read | yes | evidence:read | none | no | — | 10000 | Imported SAST/SCA findings (metadata; no code bodies by default). Reads already-collected evidence; collection itself uses request_collection |
| `get_sbom_report` | read | yes | evidence:read | none | no | — | 10000 | SBOM summary. Reads already-collected evidence; collection itself uses request_collection |
| `get_vulnerability_report` | read | yes | evidence:read | none | no | — | 10000 | Imported vulnerability scan findings. Reads already-collected evidence; collection itself uses request_collection |
| `get_available_security_tools` | read | yes | testing:read | none | no | — | 10000 | Tools from the registry with confirmed licences and approved profiles |
| `get_approved_test_targets` | read | yes | testing:read | none | no | — | 10000 | Targets with valid ownership proofs (ADR-0022) |
| `get_security_test_status` | read | yes | testing:read | none | no | — | 10000 | Job status |
| `get_security_test_results` | read | yes | testing:read | none | no | — | 10000 | Normalised results after the ingestion pipeline |
| `validate_test_coverage` | read | yes | assessment:read | none | no | — | 10000 | Deterministic test coverage for the assessment |
| `validate_compliance_rule` | read | yes | rules:evaluate | none | no | — | 10000 | Evaluate pinned rules for a requirement against current facts; no status change |
| `save_customer_facts` | propose | yes | architecture:propose | stores a fact to confirm | no | 50 | 10000 | One fact with its source and the words it rests on; Core sets the label (M4) |
| `propose_architecture_version` | propose | yes | architecture:propose | creates unconfirmed architecture version | no | 5 | 10000 | Parts to add, by the names of the components, each with its source and the words it rests on; Core sets ids and label (P1) |
| `propose_profile` | propose | yes | architecture:propose | creates review task | yes | — | 10000 | Submit the Customer Environment Profile for customer confirmation |
| `propose_scope_decision` | propose | yes | scope:propose | transition service | yes | — | 10000 | Scope decision with justification; guard G9; approval required |
| `propose_applicability` | propose | yes | applicability:propose | transition service | no | — | 10000 | Applicability per requirement; N/A needs approval (guards G7, G8) |
| `propose_evidence_requirements` | propose | yes | evidence:plan | stores a remark of the AI; the plan stays as it is | no | 100 | 10000 | For the planned evidence of one requirement: the components it should come from, and why (P3) |
| `request_collection` | side_effect | yes | evidence:collect | queues collection job | no | 50 | 5000 | Request read-only collection through a verified connection of the assessment environment; capability must be one the connection advertises; Core authorizes and queues; no ARNs or URLs from the model |
| `save_draft_document` | propose | yes | evidence:draft | creates draft evidence record | no | 20 | 10000 | Store an AI-prepared draft (trust level T0): DLP-checked, excluded from evidence retrieval by default, never implementation evidence; lineage of source evidence recorded |
| `create_security_test_plan` | propose | yes | testing:plan | stores a remark of the AI | no | 100 | 10000 | Which security tests of the pack one requirement needs, and why. No plan, no target, no start (P3) |
| `request_test_approval` | side_effect | yes | testing:plan | creates review tasks | yes | — | 10000 | Create signatory and approver review tasks for a plan |
| `submit_security_test` | side_effect | **no** | core-only | signed jobs queued to the testing account | yes | — | 10000 | NOT callable by the AI (SR-11). Core submits an authorized plan for signing when the lifecycle enters pending_test_results; listed for P12-S60 traceability |
| `cancel_security_test` | side_effect | **no** | human-or-core-only | job cancelled | no | — | 10000 | NOT callable by the AI (SR-11). Humans cancel via the API (cancelTestJob); listed for P12-S60 traceability |
| `save_draft_finding` | propose | yes | finding:propose | transition service | no | — | 10000 | Propose a finding status with rationale and citations; the transition service decides (ADR-0025) |
| `save_answer_suggestion` | propose | yes | finding:propose | stores a suggestion | no | — | 10000 | Suggested answers about one piece of evidence, each with its quote (M4) |
| `propose_remediation` | propose | yes | finding:propose | stores a suggestion | no | — | 10000 | Remediation recommendation for a finding |
| `propose_verification_result` | propose | yes | verification:propose | verification record; may create review task | no | — | 10000 | Verification graph output for the conclusion the run was started for (subject bound by Core, SR-10); disagreement or insufficiency escalates |
| `generate_compliance_report` | side_effect | yes | report:generate | report job | no | — | 30000 | Assemble report data; only accepted conclusions shown as final; mandatory label |
| `request_human_review` | side_effect | yes | review:request | creates review task | no | 10 | 10000 | Escalate an ambiguous or high-risk item; deduplicated per subject; reason shown as untrusted text |
| `complete_run` | side_effect | yes | run:complete | advances lifecycle if conditions are met | no | — | 10000 | Signal graph-segment completion. Advisory only: Core evaluates its own exit predicates for the lifecycle state (LLD §4) and ignores the model outcome for advancement |
| `get_chat_messages` | read | yes | chat:read | — | no | — | 10000 | The latest 100 messages of the assessment's own chat (M4) |
| `get_customer_facts` | read | yes | facts:read | — | no | — | 10000 | The pack's questions, what is known, and what the scope rules say of each component (M4) |
| `get_planning_basis` | read | yes | evidence:plan | none | no | — | 10000 | What is planned for one requirement: evidence with its state, tests of the pack, fitting components (P3) |
| `post_assistant_message` | propose | yes | chat:post | stores a chat message | no | 100 | 10000 | Assistant chat reply. Core refuses text that DLP would change, links, markup and restricted vocabulary (ADR-0029); no streaming yet |
| `ask_clarification` | propose | yes | chat:post | stores a question | no | 50 | 10000 | Asks for a fact in the pack's own words, once per fact and component |
| `submit_report_narrative` | propose | yes | report:generate | stores a text | no | 10 | 10000 | A short text about the results for the report draft, shown there as written by an AI. Core puts the numbers in and refuses any other number, and any requirement without a gap (P3) |
| `get_report_basis` | read | yes | report:generate | none | no | — | 10000 | The numbers of the results and the requirements with a gap, as the report shows them (P3) |

Total 49 tools: 15 propose, 27 read, 7 side_effect; 2 not callable by the AI. All 28 tools named in P12-S60 are covered.

## 3. Permission scopes

Scopes are granted per graph in the OBO token (least privilege):

| Graph | Scopes |
|---|---|
| Discovery | assessment:read, architecture:read, architecture:propose, evidence:search, evidence:read, catalogue:read, facts:read, chat:read, chat:post |
| Scoping & Applicability | assessment:read, architecture:read, catalogue:read, knowledge:search, evidence:search, rules:evaluate, scope:propose, applicability:propose, facts:read, chat:post |
| Planning & Collection | assessment:read, catalogue:read, evidence:plan, evidence:collect, evidence:draft, testing:read, testing:plan |
| Validation & Gaps | assessment:read, catalogue:read, evidence:read, evidence:search, knowledge:search, rules:evaluate, testing:read, finding:propose, review:request |
| Verification | assessment:read, catalogue:read, evidence:read, rules:evaluate, verification:propose |
| Reporting | assessment:read, report:generate |
| All | run:complete |

`core-only` and `human-or-core-only` permissions are never placed in an OBO token.

## 4. Phase 1 tool set (increment 1.6a)

Core serves these tools on the internal tool listener (fourth connector, TLS 1.3, client certificate issued directly by the internal CA with the exact `ai-orchestrator` subject). `agent-tools.json` marks them `availability: implemented`; Core refuses to start if the contract and its implementation disagree, and validates inputs against the contract's schemas (tightened in 1.6a: identifier patterns that refuse URLs and ARNs, bounded citations, `decision` on scope proposals, text limits that match storage).

| Tool | Envelope trust | Core path |
|---|---|---|
| `get_requirement` | platform | Pinned, integrity-verified pack catalogue; `packId` must be the assessment's pinned pack; its text only where the pack's licence allows it, and the questions of its evidence definitions |
| `get_applicable_requirements` | platform | Deterministic requirement statuses of the run's version, paged (≤ 100) |
| `get_evidence` | untrusted_tenant_content | Current evidence version of the run's assessment: provenance, mappings and one page of cleaned text (checksum checked first); refused if there is no text, it changed or the page is too large |
| `validate_compliance_rule` | platform | Pinned rules of the requirement evaluated with the pinned runtime; nothing recorded, no status change (a read) |
| `save_answer_suggestion` | platform | `ai_suggestion` (V30): answers to the pack's questions with the words they rest on; no effect until an assessor takes them over |
| `propose_remediation` | platform | `ai_suggestion`: a draft measure; no effect until a person plans it |
| `get_planning_basis` | untrusted_tenant_content | The evidence plan, the tests of the pinned pack and the components of the architecture confirmed for the assessment that can give such evidence |
| `propose_evidence_requirements` | platform | `ai_suggestion` of kind `evidence_plan` (V51): only evidence of the plan (`EVIDENCE_NOT_PLANNED`) and components that fit it (`COMPONENT_UNKNOWN`). A remark for people: it changes no plan and asks nobody |
| `create_security_test_plan` | platform | `ai_suggestion` of kind `test_plan` (V51): only tests the pack has for the requirement (`TEST_UNKNOWN`). It creates no plan and starts nothing |
| `get_chat_messages` | untrusted_tenant_content | `discovery`: decrypted texts of the run's assessment version; unreadable ones are left out |
| `get_customer_facts` | untrusted_tenant_content | `discovery`: questions of the pinned pack, derived states, value only when confirmed, result of the scope rules, whether a component is decided |
| `save_customer_facts` | platform | `customer_fact` (V31) with label `ai_inference` or `unknown`; words looked up in the source; returns only whether something new was stored |
| `propose_architecture_version` | platform | A version without confirmation (V47) on top of the newest confirmed one; the quoted words looked up in the source, and every name and version of a part looked up in those words (the kind of a connection or of data cannot be looked up: a person compares it with the linked source); label `ai_inference`; a part that does not fit is left out, the others stay; only adds, leaves out what is known or was rejected, and returns null while a version waits for a person |
| `ask_clarification` | platform | `chat_message` with the pack's words |
| `post_assistant_message` | platform | `chat_message` after the text checks below |
| `propose_applicability` | platform | Transition service, source `ai`, author = run initiator; must be what the applicability rules say of confirmed facts, otherwise 422 with `AI_RESULT_NOT_FROM_RULES` |
| `save_draft_finding` | platform | Transition service, source `ai`; Satisfied / Not Satisfied must cite the requirement's own current evidence; an AI conclusion the other guards allow is escalated to `assessor_review_required` with a finding-acceptance review (G16) |
| `propose_scope_decision` | platform | Assessment scope service (G9, G13, approval task for exclusions), source `ai`, run id and citations recorded; never replaces a person's or an accepted decision (409 CONFLICT); must be what the scope rules say of confirmed facts (422 `AI_RESULT_NOT_FROM_RULES`); the AI names no category, Core takes it from the pinned pack or refuses (422 `SCOPE_CATEGORY_NO_DEFAULT`; ADR-0033 amendment 6) |
| `propose_verification_result` | platform | Verification graph only; subject bound by Core at run start; disagreement or insufficiency is linked to the live `ai_review_request` of the requirement, raised if none |
| `request_human_review` | platform | `ai_review_request` review task on a requirement of the version; an existing live one is returned, never cancelled or replaced; the reason is stored as untrusted text |
| `complete_run` | platform | Ends the run segment (completed / interrupted / failed); advisory, the lifecycle is not advanced |

Tokens carry the run segment (`seg`): a resume starts a new segment and earlier tokens are refused. A token whose tools exceed its graph's scope is refused. The initiator's membership must still be active, cover the product and hold a role that may start runs.

Control endpoint `refresh_obo` (`POST /internal/tools/refresh_obo`, body `{}`): a fresh token for the same run, thread, graph and tools (never more), ending no later than the segment. Its response is never stored.

Every other AI-callable tool returns 404 `TOOL_NOT_AVAILABLE` when the token allows it, and 403 `FORBIDDEN` otherwise; `submit_security_test` and `cancel_security_test` are never in a token. AI free text (rationale, justification, reasons, review reason, run summary) is refused when blank, when the DLP rules would change it, when it contains links or markup, or when it uses restricted vocabulary (G13). Evidence citations must be current evidence of the requirement (scope decisions: of the assessment); catalogue citations must resolve to the pinned catalogue; knowledge and rule-evaluation citations are refused until those stores exist.

Control endpoint `record_ai_call` (M4): what one model call used (counts, versions, outcome, cost; no text). Sent by the AI service itself, at most 1,000 per run, repeated reports included, not counted as tool calls. It is the only call accepted for five minutes after the run was cancelled, failed or stopped (same segment and token): a model call under way cost money all the same (M5).

Basis of a conclusion (M4): `save_draft_finding` and `propose_verification_result` name every piece of evidence the model was given with its version (`evidenceRead`), and the second opinion names the finding it is about. If one of them is no longer current, Core answers 409 `CONFLICT` and stores nothing. A quote must be whole words, at least 8 characters or a whole line. Satisfied, Not Satisfied, agree and disagree need one (agree and disagree only if the requirement has evidence).

Testing procedures (ADR-0025 amendment 9): a proposal of Satisfied or Not Satisfied judges every testing procedure of the requirement in the pinned catalogue once (`procedures`: met, not met or not shown, with the evidence and a reason). Core refuses (422 `GUARDRAIL_REJECTED`) one that is left out, doubled or unknown (`PROCEDURES_INCOMPLETE`), one that rests on evidence the finding does not cite, or a met or not met without any (`PROCEDURE_WITHOUT_EVIDENCE`), an interview or observation called met, as a person carries it out (`PROCEDURE_NEEDS_A_PERSON`), and a conclusion that does not follow: Satisfied needs all met, Not Satisfied at least one not met (`CONCLUSION_AGAINST_PROCEDURES`).

Parts of a large standard (ADR-0025 amendment 9): when more than 8 requirements wait for validation, or more than 40 for scope and applicability, Core gives the run the next 8 or 40 (planning: 40; `requirementIds` in the run input, kept in `agent_run_requirement`, V49). Tools that propose something, or evaluate rules, for a requirement answer 404 outside the part. What no run has dealt with comes first. A smaller standard is one run without a part, as before.

Graph scope table: §3, version `3`, pinned on every run.

## 5. Runtime API: Core → AI service (increment 1.6b)

Only Core starts, resumes or cancels runs (ADR-0003). Core's client is `HttpAgentRuntime` (the `AgentRuntime` port, LLD §5.1); it is called after the run's transaction commits, outside any transaction, with no database connection held.

**Transport and identity.**
- HTTPS, TLS 1.3 only, HTTP/1.1, no proxy, no redirects followed.
- Core presents its client certificate from the internal CA (`psc.agent-runtime.key-store`, exactly one private key). The AI service accepts only Core's exact subject.
- Core verifies the server by PKIX against the internal CA (`psc.agent-runtime.trust-store`, exactly one CA certificate, no keys) and by host name (the certificate must name the host in `psc.agent-runtime.url`, with the `serverAuth` usage).
- The OBO token is bound (`cnf.x5t#S256`) to the AI service's *client* certificate, the one it presents on the tool listener. Core takes that thumbprint from configuration (`psc.agent-runtime.certificate-thumbprint`: base64url SHA-256 of the DER certificate, 43 characters).
- Configuration: `psc.agent-runtime.{url, key-store, key-store-password, trust-store, trust-store-password, certificate-thumbprint, connect-timeout (PT2S), request-timeout (PT5S)}`; environment `PSC_AGENT_RUNTIME_*`. The URL is `https://host[:port]` with no path, query or user info. Outside the local and test profiles Core refuses to start without the URL, both stores, both passwords and the thumbprint. In local and test Core uses the in-memory recording runtime unless the URL is set.

**Endpoints.** Every request is `POST` with `Content-Type: application/json`. Identifiers are lower-case UUID strings.

| Endpoint | Request body | Success |
|---|---|---|
| `/internal/runs` | `{"threadId", "graph", "graphVersion", "assessmentVersionId", "input": {string: string}, "token"}` | 202 (or 200) `{"threadId": <same>, ...}` |
| `/internal/runs/{threadId}/resume` | `{"decision": {string: string}, "token"}` (a fresh token for the new segment) | 202 (or 200) `{"threadId": <same>, ...}` |
| `/internal/runs/{threadId}/cancel` | `{}` | 202 (or 200) `{"threadId": <same>, ...}`; the run stops at the next node boundary. A cancel of a thread the AI service does not know is also 202 and leaves a tombstone (see Errors) |

- `input` and `decision` carry identifiers only. Keys by graph:
  - **verification:** `requirementId` (exactly this key), the subject Core bound at run start.
  - **validation_gaps:** optional `evidenceIds`, a comma-separated list of evidence ids, absent when there are none. Phase 1 has no retrieval tool, so this is how the run learns which evidence it may read. Core selects:
    - current, accepted evidence (the same tenant-scoped basis as the tool checks, under RLS) mapped on the run's pinned assessment version;
    - mapped to requirements whose applicability is `applicable` or `conditionally_applicable`, taken in `get_applicable_requirements` order, at most 1000 requirements (the graph's own batch limit);
    - per requirement at most 5 items; at most 100 distinct ids in all (the AI service refuses more). Ids are sent requirement by requirement. Within a requirement, new ids are taken in ascending order of their text form. An id already sent for an earlier requirement counts towards a later requirement's 5, which mirrors how the AI service indexes the input.

    The AI service still reads each id through `get_evidence`, which Core checks again, and learns each item's requirements from its mappings.
  - **other graphs:** no keys in Phase 1.
  - **Requirements whose evidence was cut:** optional `evidenceTruncated`, a comma-separated list of requirement ids in plan order, unique, at most 4000 characters. It names the batch requirements that have current evidence but did not receive their full share (up to 5 ids) because the 100-id total was reached. A requirement with no mapped evidence is never named.
    - The AI service must not propose a status for a named requirement, because it has not seen all of its evidence. It requests human review instead (reason `evidence_truncated`).
    - If the list does not fit 4000 characters, `evidenceTruncatedOverflow` gives the number left out (a decimal string). The AI service then treats every batch requirement after the last listed one as cut too. That may escalate requirements that were not cut, which is safe; staying silent is not.
    - Both keys are absent when nothing was cut. The start request stays well inside the AI service's 16 KiB body limit: 100 evidence ids (about 3.7 KB), at most 4000 characters of cut ids, and the token.
  - **Truncation audit:** the `startAgentRun` audit records `inputEvidence`, `inputRequirements`, `inputTruncated` (true when anything was cut, including validated requirements beyond the 1000 batch) and `inputTruncatedRequirements` (how many batch requirements were cut). Counts only, never ids.
  - **resume:** `decision` is `{}` in Phase 1. The evidence ids are not sent again; the AI service keeps them in the run's graph state (identifiers only).
- `token` is the compact OBO JWS. The AI service keeps it only in memory, keyed by thread id: never in `configurable`, state, metadata, checkpoints or logs. Core never logs it, and never puts it in an exception message.
- **Requirements left without review.** `complete_run` takes an optional `unreviewedRequirements` array: the requirements the segment leaves with no escalated proposal and no accepted review request. It holds at most 1000 unique ids with the `requirementId` pattern.
  - Core keeps only ids enumerated on the run's pinned version. Any other id is counted and dropped, never stored.
  - Core stores the list on the run (`agent_run.unreviewed_requirements`, V14) in the same update that ends the segment. A resume resets it to null for the new segment. A database trigger allows the change only at these two moments, and only with ids of the run's version.
  - `getAgentRun` shows the list as `unreviewedRequirements`, labelled AI-reported. `null` means the current segment has not reported: it is running, or it ended without an accepted `complete_run` (crash, refusal, expiry, cancellation). In that case every requirement of the run counts as unreviewed. An empty array means the segment reported none. The `complete_run` audit records `unreviewedCount` and `ignoredCount`.
  - Size: the tool request body limit (64 KiB) bounds the list in practice: 1000 ids of 128 characters do not fit, while 1000 PCI DSS ids (about 14 KB) do. A request that is too large ends the segment unreported (`null`).
  - The summary stays plain prose: Core text-checks it and drops it.
- **Why a run failed (V50).** `complete_run` with the outcome `failed` may carry `stoppedBy`: `spending_limit` (the money of the month or of the assessment) or `model_unavailable`. Neither says anything about the requirements, so in an assessment that Core leads they are tried again later instead of being left to a person. With another outcome it is refused.
- A success answer is `application/json`, at most 4 KiB, a JSON object whose `threadId` equals the request's. Further fields (for example `status`) are allowed and ignored by Core.

**Errors.**
- Core treats anything else as the runtime being unavailable (`AgentRuntimeUnavailable`, with the cause): a connection or TLS failure, a connect timeout (2 s) or overall timeout (5 s, response body included), any status other than 200 or 202 (3xx and 204 included), a non-JSON or oversized body, or a body for another thread.
- After a failed start or resume Core marks the run failed, audits it and answers the customer 503. The audit reason is `runtime_conflict` when the AI service answered 409 and `runtime_unavailable` for every other failure; both are handled the same way, and neither is retried. The request may still have reached the AI service, so Core then sends a best-effort cancel for the thread. The AI service must treat a cancel of an unknown, finished or not-yet-started thread as a success (202, no-op), and drop any token it holds for the thread. Core refuses the thread's tool calls in any case, because the run is no longer `running`. After a failed cancel Core audits it, and the cancellation stands. In both cases the cancel is also queued durably (`agent_run_pending_cancel`). Since V20, a customer's cancel is queued in the cancelling transaction, and the cancel compensating a failed start or resume in the transaction that records the failure, through `queue_agent_run_cancel`, only for a run ended in that transaction. Until V20 it was queued in a short transaction of its own after the failure was recorded. The compensating cancel is not sent when the run left `running` by itself (completed, interrupted, cancelled), so an interrupted thread stays resumable. A cancel the AI service confirms at once is cleared; otherwise the expiry sweep retries it like an expired run's cancel (see "Runs past their deadline").
- **Cancel before start (1.5d).** The start and its compensating cancel travel on separate connections, so the cancel can arrive first. A cancel of a thread the AI service does not know therefore leaves a tombstone for 16 minutes (the 15-minute OBO token lifetime plus a minute for clock skew, after which no start for the thread can carry a valid token). At most 10,000 tombstones are kept in memory; the oldest is dropped first. A start for a tombstoned thread is refused with 409 `RUN_CANCELLED`: the graph never starts and the token is not kept. The check and the run registration happen under one lock, so a cancel either finds the run (and stops it) or leaves the tombstone the start then finds. Tombstones live in memory, per AI service process: after a restart, or with several replicas unless start and cancel for a thread reach the same one (Phase 1 runs one replica; sticky routing by thread id or a shared store is needed before scaling out), a start that arrives later than its own cancel is accepted. Core still refuses its tool calls because the run is failed, and its token lapses within 15 minutes. Evicting the oldest tombstone at the cap is logged.
- Core sends nothing when the calling thread is already interrupted. Timeouts are configurable up to 10 s: the customer's request waits for the answer, so a slow AI service must fail fast.
- Core never retries a start or resume: an answer lost in transit fails the run rather than risking it running twice. The AI service must therefore answer quickly (accept, then run in the background) and treat a repeated thread id as a conflict (409 `THREAD_EXISTS`).
- **Runs past their deadline (1.5d).** A run that is still `running` after its segment deadline (an answer lost in transit, an ambiguous commit, a start that was never dispatched) is ended by Core's scheduled `AgentRunExpiry` job through `expire_agent_runs` (V15). The run becomes `failed` with `unreviewedRequirements` null, and the action is audited as `agentRunExpired` with reason `segment_deadline` in the run's tenant. In the same transaction Core records the cancel each run is owed (`agent_run_pending_cancel`, V16; identifiers only, under FORCE RLS; `psc_app` reads, changes and deletes it only through definer functions, and since V17 may insert run, tenant and thread for a run of its tenant that ended failed or cancelled in the last 10 minutes, checked by a trigger). After that transaction commits, Core sends the cancels outside any transaction: first those of the runs it has just ended, then older pending ones it claims through `claim_agent_run_cancels`. A cancel is cleared (`settle_agent_run_cancels`) only once the AI service confirms it with 202. When the AI service does not confirm a cancel, or the sweep's 10-second cancel budget is spent (checked before each cancel, so a sweep holds the scheduler for at most 10 seconds plus one request timeout), the sweep stops sending. The unconfirmed cancel keeps its attempt; the ones not sent are returned without counting an attempt. A later sweep retries them. Each claim leases the cancel with a backoff of 2, 4, 8 and then 16 minutes, so concurrent sweeps on several Core replicas never send the same cancel at once. The settle is fenced by the claim number, so a late settle from a sweep whose lease has run out does not undo another sweep's claim. A cancel that fails in an unexpected way still counts as an attempt. After 8 attempts or 6 hours, once the last lease has run out, Core gives up and audits `agentRunCancelAbandoned` (outcome `failure`, reason `cancel_unconfirmed`, `claims` = claims made, not confirmed sends) in the run's tenant; the graph's own limits are then the only stop. A cancel lost between sending and settling (Core stopping) is sent again after its lease, which the AI service's idempotent cancel (202, tombstone) absorbs. Tool calls and token refresh are refused after the deadline in any case, and a run's tokens never outlive its segment.
- The AI service should answer errors as problem+json with a stable `code`. Core does not log error bodies. Since ADR-0003 amendment 2 (R1, V20) it reads only the `code` of a 409, bounded and pattern-checked: `STOPPING` and `PREVIOUS_SEGMENT_ACTIVE`.
- **Lost segments (ADR-0003 amendment 2; R1 Core, R2 AI service, R3 on by default):** `psc.agent-run.resume-lost-segments` (`PSC_AGENT_RUN_RESUME_LOST_SEGMENTS`) is on by default since R3. The `local | test` profile turns it off, so the shared test contexts keep the deadline-fails path; `AgentRunLostSegmentTest` and gate 21's AI case turn it on. With it off, a run past its deadline fails as described in "Runs past their deadline".
  - **Expiry.** With the setting on, a segment the AI service acknowledged (202) that passes its deadline ends `interrupted` with `endReason` `segment_lost` (at most 2 per run; the third fails the run). Core then owes the thread a **stop** instead of a cancel. The stop is `POST /internal/runs/{thread}/stop` with body `{"segment": n}`, answered 202 or 409 `STOPPING`.
  - **The queue** (`agent_run_pending_cancel`) may hold a stop row for a `segment_lost` run. The approved statement "never an interrupted one" no longer holds for stops.
    - `STOPPING` is pending, not unavailability: the attempt is not counted, the row is due again in 2 minutes, and the sweep goes on.
    - A stop not confirmed within 6 hours, or after 8 counted attempts, fails the run and becomes a cancel (`agentRunStopAbandoned`).
    - A customer's cancel supersedes a stop through `queue_agent_run_cancel`, with a fresh generation that fences the stop's settle.
    - The stop's 202 must be a JSON object echoing `threadId`, like every other answer, or Core treats it as unavailable.
  - **Resume:**
    - It is refused with 409 `STOP_PENDING` while a stop row exists.
    - The database refuses the resume too (trigger), whatever Core's code does.
    - A resume of a lost segment that the AI service answers with 409 `PREVIOUS_SEGMENT_ACTIVE` returns the run to `segment_lost`, keeping its original loss time, without counting a loss and without a cancel. Only with the setting on. A start, or a resume of a run interrupted for review, takes the ordinary failure path.
  - **Lost runs end** after 7 days without a resume, or when their version closes (`agentRunLostExpired`).
  - **Cancel settling.** The customer's cancel is queued in the cancelling transaction before the dispatch, and the dispatch settles it with (claim, generation), replacing the fixed claim 1.
  - **`complete_run` replay.** A `complete_run` stored under an earlier segment is refused, never replayed (403 `RUN_NOT_ACTIVE`).
- **R2 (AI service and codes, 2026-12-18):**
  - **`RUN_NOT_ACTIVE`** (403) replaces 403 `FORBIDDEN` for `run_not_running` and `token_from_earlier_segment`, and 429 `QUOTA_EXCEEDED` for `run_segment_ended` (calls and `refresh_obo`). The audit reasons are unchanged. The AI service treats it as the end of its segment at every call site: it is not a refusal of the requirement, and no partial result is checkpointed.
  - **409 `IDEMPOTENCY_KEY_REUSED`** is now passed through instead of `CONFLICT`. For a state-changing tool other than `complete_run` it carries `storedResult`: the committed answer of this run's own call (identifiers and verdicts only). The AI service records the call as made.
  - **Stop endpoint.** `POST /internal/runs/{thread}/stop` with body exactly `{"segment": n}` (1–1,000,000).
    - It stops this process's execution of segment n or an earlier one, at its next check: before each node, each Core call and each model call.
    - The answer is 202 `{"threadId", "status": "stopped"}` once nothing of those segments runs here, including an unknown thread, and 409 `STOPPING` while one still does.
    - A later segment's execution is left alone.
    - It always marks the checkpoint thread `stopped` at segment n.
  - **Resume:**
    - While the previous segment's execution still runs here, the AI service stops it and answers 409 `PREVIOUS_SEGMENT_ACTIVE`.
    - If the checkpoint fence cannot move to the new segment, it answers 409 `RUN_STOPPED`.
  - **Per execution.** The token, segment and stop and cancel flags belong to one execution. An old execution never uses a later segment's token (`SEGMENT_SUPERSEDED`), and never drops it.
  - **Shutdown** (SIGTERM) stops executions without closing their threads.
  - **Checkpoint fence.** `ckpt_thread.segment` and `stopped` (schema `ALTER … IF NOT EXISTS`). Writes, pending writes and an execution's close or delete are refused, in the write's own transaction, unless the segment is current and the thread is neither stopped nor closed. Core's cancel closes the thread unconditionally.
  - **Segment end keys.** `complete|interrupted|<n>`, `complete|failed|unescalated|<n>` and `complete|completed|<n>` in the graphs.

**Open points.**
- *Late start after its own cancel (resolved in 1.5d; security review 1.5c-2 L3):* before 1.5d the AI service answered 404 to a cancel of an unknown thread, contrary to this contract. A start that arrived after its compensating cancel would then have run and held a live token, although Core refused its tool calls. The AI service now records a tombstone and answers 202, and refuses a later start with 409 `RUN_CANCELLED` (see Errors). Residual risk: tombstones are per process, so they are lost on restart and not shared between replicas.
- *Runs left running (resolved in 1.5d; security review 1.5c-2 I1):* nothing ended a `running` run after its segment deadline. `AgentRunExpiry` now does (see Errors).
- *Cancels of expired runs lost after a skipped sweep (resolved after 1.5d; 1.5d security re-review, info):* cancels a sweep did not send, or the AI service did not confirm, were never retried, so under a slow AI service an orphaned graph kept spending gateway and LLM budget until its own limits stopped it. They are now kept in `agent_run_pending_cancel` (V16) and retried with bounded attempts and an age limit (see Errors). The compensating cancel after a failed start or resume, and a customer's cancel the AI service did not confirm, use the same queue since V17.
- *Connection held during the runtime call (resolved in 1.5c-2):* until 1.5c-2 Core called the runtime from the request's after-commit synchronisation, so its database connection was held for up to the request timeout, plus the compensating cancel. Now the start, resume and cancel endpoints commit the run, its audit and the idempotency record first, then call the runtime outside any transaction. On failure Core marks the run failed and audits it in a fresh short transaction, then sends the best-effort cancel, again without a transaction; the customer still gets 503. Core refuses to dispatch while a transaction is active. `AgentToolApiTest` checks that no transaction or pooled connection is held during the calls.
- *Certificate rotation:* the token binding takes a single thumbprint, so rotating the AI service's client certificate needs a coordinated redeploy. A current-plus-next pair is a possible extension.
- *Tool-call budget (resolved in P3):* the size of a standard no longer matters, as a run gets a part of it (above). Other limits of a run: 200,000 tokens, 10 review requests, 5 pieces and 60,000 characters of evidence per requirement; what is beyond them goes to a person.
- *End-to-end test ports:* `AgentRuntimeEndToEndTest` reserves Core's tool-listener port and the AI service's port before either process binds it. Core needs the AI URL at start-up, and the AI service is started inside each test once the test data (and the ids an adversarial script needs) exist. Another process could take a port in between: a test flake, not a security issue.
- *Unreviewed requirements are AI-reported (security review 1.6b-3, M2):* Core keeps the list only if it names enumerated requirements, but does not check that it is complete. Deriving the set in Core would need the subject of refused `save_draft_finding` and `request_human_review` calls, which Core does not record today. Until then a faulty or compromised AI service could under-report, and the field is labelled AI-reported.
- *End-of-segment report keys (fixed in gate 21, 2026-12-17):* the AI service reported a segment end it could not report through the graph (a limit, a failure) with the keys `complete|limit|N` and `complete|failed`, where N was a per-process counter that restarts with the service. Core's replay lookup is per run, so after a restart segment 2's report could replay segment 1's stored answer and the run stayed `running` until expiry failed it. The keys now carry Core's segment number from the signed token of the start or resume: `complete|limit|<segment>`, `complete|failed|<segment>`.
- *Replay of `complete_run` (security review 1.6b-3, L1, from 1.6a):* the dispatcher refuses calls on a run that is not running before it looks up an idempotent replay, so a retried `complete_run` after a lost answer gets 403 instead of its stored result. The replay lookup is keyed by run, not by segment. The stored list stays correct in both cases.
