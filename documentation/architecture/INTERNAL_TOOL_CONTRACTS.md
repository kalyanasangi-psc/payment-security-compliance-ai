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
- **Errors:** problem+json with stable code: NOT_FOUND, FORBIDDEN, INVALID_INPUT, GUARDRAIL_REJECTED (violations listed), VERSION_IMMUTABLE, QUOTA_EXCEEDED, CONFLICT (idempotency key reused with another body, or a state conflict such as no change), TOOL_NOT_AVAILABLE (404: in the token, but its Core module does not exist yet), TIMEOUT. Before a call is authenticated the listener answers 401 UNAUTHENTICATED (certificate, token, binding, thread or membership; one undifferentiated answer, the reason is audited), 413 PAYLOAD_TOO_LARGE or 411 LENGTH_REQUIRED.
- **Limits:** Request body 64 KB. Per-run tool-call cap 500 (LLD 5.1), counting refused calls too; per-tool per-run limits below, counting successful calls; response 64 KB per call and 2 MB per run segment; a run segment lasts 30 minutes.
- **Not callable by the AI:** Tools with aiCallable=false are not in any OBO scope; they are listed for P12-S60 traceability. Test submission and cancellation are human or Core actions (SR-11).
- **Name change:** `get_pci_requirement` (P12-S60) is implemented as the generic `get_requirement` (CLAUDE.md §4).

## 2. Tool catalogue

| Tool | Category | AI-callable | Permissions | Side effects | Human approval | Per-run limit | Timeout (ms) | Description |
|---|---|---|---|---|---|---|---|---|
| `get_customer_environment_profile` | read | yes | assessment:read | none | no | — | 10000 | Confirmed Customer Environment Profile for the assessment environment |
| `get_customer_architecture` | read | yes | architecture:read | none | no | — | 10000 | Architecture version with labelled, sourced facts (customer-architecture schema) |
| `get_requirement (§60: get_pci_requirement)` | read | yes | catalogue:read | none | no | — | 10000 | Requirement from the pinned pack catalogue. Generic name because the platform is standard-agnostic (CLAUDE.md §4); replaces get_pci_requirement. packId must be one of the assessment's pinned packs |
| `get_applicable_requirements` | read | yes | assessment:read | none | no | — | 10000 | Deterministically enumerated requirements with applicability for the pinned assessment version |
| `search_customer_documents` | read | yes | evidence:search | none | no | 200 | 5000 | Core retrieval over tenant evidence; tenant and ABAC scope from the OBO token; Core computes the query embedding; excludes T0 drafts by default (ADR-0005, SR-10, SR-11) |
| `search_authoritative_knowledge` | read | yes | knowledge:search | none | no | 200 | 5000 | Retrieval over the authoritative knowledge store at the pinned knowledge version; packId must be pinned to the assessment; text only where the licence permits |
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
| `save_customer_facts` | propose | yes | architecture:propose | appends customer_fact rows | no | 50 | 10000 | Record extracted facts. Label, trust and verification state are assigned by Core (ai_inference or customer_declaration), never by the model; sources must belong to the assessment |
| `propose_architecture_version` | propose | yes | architecture:propose | creates unconfirmed architecture version | no | — | 10000 | Propose a new architecture version. Structure only; facts are referenced by id and keep the labels Core assigned |
| `propose_profile` | propose | yes | architecture:propose | creates review task | yes | — | 10000 | Submit the Customer Environment Profile for customer confirmation |
| `propose_scope_decision` | propose | yes | scope:propose | transition service | yes | — | 10000 | Scope decision with justification; guard G9; approval required |
| `propose_applicability` | propose | yes | applicability:propose | transition service | no | — | 10000 | Applicability per requirement; N/A needs approval (guards G7, G8) |
| `propose_evidence_requirements` | propose | yes | evidence:plan | creates evidence requirements | no | — | 10000 | Evidence requirements from pack definitions for gaps not covered by existing evidence |
| `request_collection` | side_effect | yes | evidence:collect | queues collection job | no | 50 | 5000 | Request read-only collection through a verified connection of the assessment environment; capability must be one the connection advertises; Core authorizes and queues; no ARNs or URLs from the model |
| `save_draft_document` | propose | yes | evidence:draft | creates draft evidence record | no | 20 | 10000 | Store an AI-prepared draft (trust level T0): DLP-checked, excluded from evidence retrieval by default, never implementation evidence; lineage of source evidence recorded |
| `create_security_test_plan` | propose | yes | testing:plan | creates draft plan | no | — | 10000 | Plan using catalogue test ids and approved target ids only |
| `request_test_approval` | side_effect | yes | testing:plan | creates review tasks | yes | — | 10000 | Create signatory and approver review tasks for a plan |
| `submit_security_test` | side_effect | **no** | core-only | signed jobs queued to the testing account | yes | — | 10000 | NOT callable by the AI (SR-11). Core submits an authorized plan for signing when the lifecycle enters pending_test_results; listed for P12-S60 traceability |
| `cancel_security_test` | side_effect | **no** | human-or-core-only | job cancelled | no | — | 10000 | NOT callable by the AI (SR-11). Humans cancel via the API (cancelTestJob); listed for P12-S60 traceability |
| `save_draft_finding` | propose | yes | finding:propose | transition service | no | — | 10000 | Propose a finding status with rationale and citations; the transition service decides (ADR-0025) |
| `propose_remediation` | propose | yes | finding:propose | creates draft remediation | no | — | 10000 | Remediation recommendation for a finding |
| `propose_verification_result` | propose | yes | verification:propose | verification record; may create review task | no | — | 10000 | Verification graph output for the conclusion the run was started for (subject bound by Core, SR-10); disagreement or insufficiency escalates |
| `generate_compliance_report` | side_effect | yes | report:generate | report job | no | — | 30000 | Assemble report data; only accepted conclusions shown as final; mandatory label |
| `request_human_review` | side_effect | yes | review:request | creates review task | no | 10 | 10000 | Escalate an ambiguous or high-risk item; deduplicated per subject; reason shown as untrusted text |
| `complete_run` | side_effect | yes | run:complete | advances lifecycle if conditions are met | no | — | 10000 | Signal graph-segment completion. Advisory only: Core evaluates its own exit predicates for the lifecycle state (LLD §4) and ignores the model outcome for advancement |
| `post_assistant_message` | propose | yes | chat:post | stores and streams a chat message | no | 100 | 10000 | Assistant chat reply. Core applies DLP, restricted vocabulary and markup sanitisation, then streams in checked segments (ADR-0029) |
| `ask_clarification` | propose | yes | chat:post | stores a clarification question | no | 50 | 10000 | Clarification question to the customer, linked to a required fact |
| `submit_report_narrative` | propose | yes | report:generate | stores narrative section | no | 50 | 10000 | Narrative section for a draft report; Core sanitises (no images, no external references) and stores it as AI-generated draft text |

Total 44 tools: 14 propose, 23 read, 7 side_effect; 2 not callable by the AI. All 28 tools named in P12-S60 are covered.

## 3. Permission scopes

Scopes are granted per graph in the OBO token (least privilege):

| Graph | Scopes |
|---|---|
| Discovery | assessment:read, architecture:read, architecture:propose, evidence:search, evidence:read, catalogue:read, chat:post |
| Scoping & Applicability | assessment:read, architecture:read, catalogue:read, knowledge:search, evidence:search, rules:evaluate, scope:propose, applicability:propose, chat:post |
| Planning & Collection | assessment:read, catalogue:read, evidence:plan, evidence:collect, evidence:draft, testing:read, testing:plan |
| Validation & Gaps | assessment:read, evidence:read, evidence:search, knowledge:search, rules:evaluate, testing:read, finding:propose, review:request |
| Verification | assessment:read, evidence:read, rules:evaluate, verification:propose |
| Reporting | assessment:read, report:generate |
| All | run:complete |

`core-only` and `human-or-core-only` permissions are never placed in an OBO token.

## 4. Phase 1 tool set (increment 1.6a)

Core serves these tools on the internal tool listener (fourth connector, TLS 1.3, client certificate issued directly by the internal CA with the exact `ai-orchestrator` subject). `agent-tools.json` marks them `availability: implemented`; Core refuses to start if the contract and its implementation disagree, and validates inputs against the contract's schemas (tightened in 1.6a: identifier patterns that refuse URLs and ARNs, bounded citations, `decision` on scope proposals, text limits that match storage).

| Tool | Envelope trust | Core path |
|---|---|---|
| `get_requirement` | platform | Pinned, integrity-verified pack catalogue; `packId` must be the assessment's pinned pack; structure only, no normative text |
| `get_applicable_requirements` | platform | Deterministic requirement statuses of the run's version, paged (≤ 100) |
| `get_evidence` | untrusted_tenant_content | Current evidence version of the run's assessment: provenance and mappings; `content.excerpts` stays empty until retrieval exists |
| `validate_compliance_rule` | platform | Pinned rules of the requirement evaluated with the pinned runtime; nothing recorded, no status change (a read) |
| `propose_applicability` | platform | Transition service, source `ai`, author = run initiator |
| `save_draft_finding` | platform | Transition service, source `ai`; Satisfied / Not Satisfied must cite the requirement's own current evidence; an AI conclusion the other guards allow is escalated to `assessor_review_required` with a finding-acceptance review (G16) |
| `propose_scope_decision` | platform | Assessment scope service (G9, G13, approval task for exclusions), source `ai`, run id and citations recorded; never replaces a person's or an accepted decision (409 CONFLICT) |
| `propose_verification_result` | platform | Verification graph only; subject bound by Core at run start; disagreement or insufficiency is linked to the live `ai_review_request` of the requirement, raised if none |
| `request_human_review` | platform | `ai_review_request` review task on a requirement of the version; an existing live one is returned, never cancelled or replaced; the reason is stored as untrusted text |
| `complete_run` | platform | Ends the run segment (completed / interrupted / failed); advisory, the lifecycle is not advanced |

Tokens carry the run segment (`seg`): a resume starts a new segment and earlier tokens are refused. A token whose tools exceed its graph's scope is refused. The initiator's membership must still be active, cover the product and hold a role that may start runs.

Control endpoint `refresh_obo` (`POST /internal/tools/refresh_obo`, body `{}`): a fresh token for the same run, thread, graph and tools (never more), ending no later than the segment. Its response is never stored.

Every other AI-callable tool returns 404 `TOOL_NOT_AVAILABLE` when the token allows it, and 403 `FORBIDDEN` otherwise; `submit_security_test` and `cancel_security_test` are never in a token. AI free text (rationale, justification, reasons, review reason, run summary) is refused when blank, when the DLP rules would change it, when it contains links or markup, or when it uses restricted vocabulary (G13). Evidence citations must be current evidence of the requirement (scope decisions: of the assessment); catalogue citations must resolve to the pinned catalogue; knowledge and rule-evaluation citations are refused until those stores exist.

Graph scope table: §3, version `1`, pinned on every run.
