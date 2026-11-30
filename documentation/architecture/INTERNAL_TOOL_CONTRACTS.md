# Internal Agent Tool Contracts

| Field | Value |
|---|---|
| Status | **DRAFT — pending approval at Checkpoint B** |
| Version | 0.1 · 2026-11-30 |
| Sources | P12-S60 (representative tools), P09-S51 (tool guardrails), ADR-0018, ADR-0021, ADR-0025 |
| Machine-readable contract | `api/agent-tools.json` (input/output JSON Schemas per tool; this page is generated from it) |

## 1. Rules for every tool

- **Transport and identity:** HTTPS + mTLS (Private CA) to Core /internal/tools/{name}. OBO token required on every call; tenant, ABAC scope, assessment and allowed tools come only from the token (ADR-0018).
- **No tenant parameter:** no tool accepts a tenant id; resource ids are checked against the token's tenant, scope and assessment.
- **No free-form targets:** tools take catalogue ids, connection ids and approved target ids — never URLs, ARNs, hostnames, shell or SQL.
- **Proposals, not writes:** `propose` tools go through Core's transition service (ADR-0025); the verdict may be allowed, downgraded, escalated or rejected.
- **Idempotency:** Idempotency-Key per call; replays return the original result.
- **Errors:** problem+json with stable code: NOT_FOUND, FORBIDDEN, INVALID_INPUT, GUARDRAIL_REJECTED, VERSION_IMMUTABLE, QUOTA_EXCEEDED, TIMEOUT.
- **Limits:** Per-run tool-call cap 500 (LLD 5.1); per-tool timeouts below.
- **Name change:** `get_pci_requirement` (P12-S60) is implemented as the generic `get_requirement`, because the common platform must not be PCI-specific (CLAUDE.md §4).

## 2. Tool catalogue

| Tool | Category | Permissions | Side effects | Human approval | Timeout (ms) | Description |
|---|---|---|---|---|---|---|
| `get_customer_environment_profile` | read | assessment:read | none | no | 10000 | Confirmed Customer Environment Profile for the assessment environment |
| `get_customer_architecture` | read | architecture:read | none | no | 10000 | Architecture version with labelled, sourced facts (customer-architecture schema) |
| `get_requirement (§60: get_pci_requirement)` | read | catalogue:read | none | no | 10000 | Requirement from the pinned pack catalogue. Generic name because the platform is standard-agnostic (CLAUDE.md §4); replaces get_pci_requirement |
| `get_applicable_requirements` | read | assessment:read | none | no | 10000 | Deterministically enumerated requirements with applicability for the pinned assessment version |
| `search_customer_documents` | read | evidence:search | none | no | 5000 | Core retrieval over tenant evidence; tenant and ABAC scope from the OBO token (ADR-0005) |
| `search_authoritative_knowledge` | read | knowledge:search | none | no | 5000 | Retrieval over the authoritative knowledge store at the pinned knowledge version; text only where the licence permits |
| `get_evidence` | read | evidence:read | none | no | 10000 | Evidence record version with provenance; content only as DLP-cleaned excerpts |
| `get_aws_inventory` | read | evidence:read | none | no | 10000 | AWS resource inventory facts. Reads already-collected evidence; collection itself uses request_collection |
| `get_api_gateway_config` | read | evidence:read | none | no | 10000 | API Gateway configuration facts. Reads already-collected evidence; collection itself uses request_collection |
| `get_iam_policies` | read | evidence:read | none | no | 10000 | IAM policy facts (no secret values). Reads already-collected evidence; collection itself uses request_collection |
| `get_security_group_rules` | read | evidence:read | none | no | 10000 | Security group and NACL facts. Reads already-collected evidence; collection itself uses request_collection |
| `get_s3_security_config` | read | evidence:read | none | no | 10000 | S3 encryption, access and logging facts. Reads already-collected evidence; collection itself uses request_collection |
| `get_cloudtrail_config` | read | evidence:read | none | no | 10000 | CloudTrail and logging facts. Reads already-collected evidence; collection itself uses request_collection |
| `get_jenkins_pipeline_config` | read | evidence:read | none | no | 10000 | CI pipeline security facts. Reads already-collected evidence; collection itself uses request_collection |
| `get_code_analysis_findings` | read | evidence:read | none | no | 10000 | Imported SAST/SCA findings (metadata; no code bodies by default). Reads already-collected evidence; collection itself uses request_collection |
| `get_sbom_report` | read | evidence:read | none | no | 10000 | SBOM summary. Reads already-collected evidence; collection itself uses request_collection |
| `get_vulnerability_report` | read | evidence:read | none | no | 10000 | Imported vulnerability scan findings. Reads already-collected evidence; collection itself uses request_collection |
| `get_available_security_tools` | read | testing:read | none | no | 10000 | Tools from the registry with confirmed licences and approved profiles |
| `get_approved_test_targets` | read | testing:read | none | no | 10000 | Targets with valid ownership proofs (ADR-0022) |
| `get_security_test_status` | read | testing:read | none | no | 10000 | Job status |
| `get_security_test_results` | read | testing:read | none | no | 10000 | Normalised results after the ingestion pipeline |
| `validate_test_coverage` | read | assessment:read | none | no | 10000 | Deterministic test coverage for the assessment |
| `validate_compliance_rule` | read | rules:evaluate | none | no | 10000 | Evaluate pinned rules for a requirement against current facts; no status change |
| `save_customer_facts` | propose | architecture:propose | appends customer_fact rows | no | 10000 | Record extracted facts with label and sources; never verified_fact unless from a collector or customer confirmation |
| `propose_architecture_version` | propose | architecture:propose | creates unconfirmed architecture version | no | 10000 | Propose a new architecture version from facts |
| `propose_profile` | propose | architecture:propose | creates review task | yes | 10000 | Submit the Customer Environment Profile for customer confirmation |
| `propose_scope_decision` | propose | scope:propose | transition service | yes | 10000 | Scope decision with justification; guard G9; approval required |
| `propose_applicability` | propose | applicability:propose | transition service | no | 10000 | Applicability per requirement; N/A needs approval (guards G7, G8) |
| `propose_evidence_requirements` | propose | evidence:plan | creates evidence requirements | no | 10000 | Evidence requirements from pack definitions for gaps not covered by existing evidence |
| `request_collection` | side_effect | evidence:collect | queues collection job | no | 5000 | Request read-only collection through a verified connection; Core authorizes and queues; no ARNs or URLs from the model |
| `save_draft_document` | propose | evidence:draft | creates draft evidence record | no | 10000 | Store an AI-prepared draft (trust level T0); never implementation evidence |
| `create_security_test_plan` | propose | testing:plan | creates draft plan | no | 10000 | Plan using catalogue test ids and approved target ids only |
| `request_test_approval` | side_effect | testing:plan | creates review tasks | yes | 10000 | Create signatory and approver review tasks for a plan |
| `submit_security_test` | side_effect | testing:submit | signed jobs queued to the testing account | yes | 10000 | Submit an authorized plan for signing and execution; fails unless approvals and proofs are valid; cannot widen scope |
| `cancel_security_test` | side_effect | testing:submit | job cancelled | no | 10000 | Cancel a job via the control queue |
| `save_draft_finding` | propose | finding:propose | transition service | no | 10000 | Propose a finding status with rationale and citations; the transition service decides (ADR-0025) |
| `propose_remediation` | propose | finding:propose | creates draft remediation | no | 10000 | Remediation recommendation for a finding |
| `propose_verification_result` | propose | verification:propose | verification record; may create review task | no | 10000 | Verification graph output; disagreement or insufficiency escalates |
| `generate_compliance_report` | side_effect | report:generate | report job | no | 30000 | Assemble report data; only accepted conclusions shown as final; mandatory label |
| `request_human_review` | side_effect | review:request | creates review task | no | 10000 | Escalate an ambiguous or high-risk item |
| `complete_run` | side_effect | run:complete | advances lifecycle if conditions are met | no | 10000 | Signal graph-segment completion to the Core lifecycle |

Total 41 tools: 11 propose, 23 read, 7 side_effect. All 28 tools named in P12-S60 are covered.

## 3. Permission scopes

Scopes are granted per graph in the OBO token (least privilege):

| Graph | Scopes |
|---|---|
| Discovery | assessment:read, architecture:read, architecture:propose, evidence:search, evidence:read, catalogue:read |
| Scoping & Applicability | assessment:read, architecture:read, catalogue:read, knowledge:search, evidence:search, rules:evaluate, scope:propose, applicability:propose |
| Planning & Collection | assessment:read, catalogue:read, evidence:plan, evidence:collect, evidence:draft, testing:read, testing:plan, testing:submit |
| Validation & Gaps | assessment:read, evidence:read, evidence:search, knowledge:search, rules:evaluate, testing:read, finding:propose, review:request |
| Verification | assessment:read, evidence:read, rules:evaluate, verification:propose |
| Reporting | assessment:read, report:generate |
| All | run:complete |

`testing:submit` succeeds only after human authorization records exist; the token scope alone is not sufficient (FR-TEST-15).
