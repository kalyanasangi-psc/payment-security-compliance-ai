# High-Level Design (HLD)

| Field | Value |
|---|---|
| Status | **DRAFT — pending approval at Checkpoint B.** Not an approved architecture. |
| Version | 0.2 · 2026-11-30 — revised after the independent architecture review (`review/ARCHITECTURE_REVIEW.md`, AR-01…AR-38) |
| Inputs | `MASTER_PRODUCT_REQUIREMENTS_V1.2.md` (P03–P09, P12, P13), `REFERENCE_ARCHITECTURE.md`, `requirements/PRD.md`, `FRS.md`, `NFRS.md`, Checkpoint A decisions |
| Decisions | ADR-0001 … ADR-0027 in `documentation/decisions/` (all Proposed) |
| Diagrams | 26 Mermaid diagrams in `architecture/diagrams/` (D01–D26), rendered with mermaid 10.9.1 |
| Open dependencies | exact EU regions for the first cell (§7, ADR-0024 rev 3); ADR-0006 embedding model; HLD-O6/O7 |

---

## 1. Purpose and scope

This HLD turns the master reference architecture into a buildable shape: deployment units, module boundaries, runtime flows, AWS topology, trust boundaries and cross-cutting controls. The LLD (Step 6) adds interface schemas, state machines and per-module internals. The data model and pack schemas follow at Step 5.

In scope: the five packs of SD-01 (DSS, MPoC, PIN, Secure SLC, Secure Software) through one framework. Out of scope: TSP, 3DS Core, customer-side software (interfaces only).

## 2. Architecture principles

| # | Principle | Source |
|---|---|---|
| AP-1 | One platform, standard-agnostic core; all standard-specific behaviour from signed, declarative packs | P02-S07, CLAUDE.md §4 |
| AP-2 | PostgreSQL business state in Core is authoritative; Core owns the assessment lifecycle; LangGraph checkpoints are execution state | P05-S27, ADR-0025 |
| AP-3 | Deterministic before probabilistic: enumeration, coverage and objective checks are rules, not RAG or LLM | P04-S15, P06-S31 |
| AP-4 | Security and compliance controls are enforced in Core and infrastructure, independent of prompts, LangGraph and the LLM; the AI only proposes | P09-S50, P09-S51, ADR-0025 |
| AP-5 | Only Core sets tenant context, from authenticated principals and memberships; no other unit holds tenant-data credentials | P09-S47, ADR-0021 |
| AP-6 | Every untrusted input — uploads, collector output, scanner results — goes through quarantine, microVM parsing and an independent DLP stage before it is stored, indexed or sent to a model | P07-S35, P09-S49, ADR-0010 |
| AP-7 | Testing is isolated by account with no network return path; jobs are signed; missing authorization or access means Blocked | P08-S43…S45, ADR-0012 |
| AP-8 | Logical engines and agents are modules, not microservices | P03-S09 §9.1, P03-S10 |
| AP-9 | Every decision carries lineage: pinned versions (incl. rules runtime), inputs, actor, rationale | P05-S27, P04-S22 |
| AP-10 | Readiness, not certification; labels and vocabulary enforced | P01-S02, P11-S57 |
| AP-11 | History is immutable: approvals and pinned versions change only through a new assessment version | P02-S07, P11-S58, ADR-0025 |

## 3. System context

See **D01**. Users: customer roles, external assessors and laboratories, platform operators (separate workforce identity). External systems: customer IdPs (federation), Amazon Bedrock, email. Authorized customer environments: AWS accounts (read-only STS), data centers (VPN for testing in Phase 4b; collection via exports, D-10), public apps/APIs (authorized tests), Git/CI and document SaaS (scoped connectors through the SSRF-safe egress tier), customer-owned scanners (API import).

## 4. Logical architecture

See **D02** (logical) and **D03** (components). The master reference diagram (P03-S09) is preserved with the deviations recorded in **ADR-0020** (D-1…D-11).

### 4.1 Engines → modules

| Engine (P04) | Deployment unit | Module(s) |
|---|---|---|
| Customer Architecture Intelligence | Core | `architecture-model` |
| Compliance Intelligence | Core + AI | `compliance-intelligence` + Graph 1/2 nodes |
| Assessment Coverage | Core | `coverage` |
| Payment Security Technical Intelligence | Core + AI | rule sets in `rules-runtime` + prompt templates (AI) |
| Evidence Planning and Collection | Core + Evidence | `evidence-metadata`, `connections` (Core); pipeline and `collectors` (Evidence) |
| Security Test Planning | Core + AI | `test-planning`, `test-catalogue` + `tool-registry` data (Core, available from Phase 2, AR-27) + Graph 3 node |
| Security Test Execution | Testing service + Workers | `authorization` + job signing, `job-manager`, result intake; worker manager, adapters |
| Evidence Validation | Core + AI | `validation` + Graph 4 nodes |
| Evidence Trust, Provenance and Chain of Custody | Core + Evidence | `evidence-metadata` (provenance), `audit` |
| Independent Assessment Verification | Core + AI | `verification` records + **separate Verification graph** (AR-38) |
| Compliance Reporting | Core | `reporting` (writes the files itself, ADR-0023 amendment 1) |
| Continuous Compliance | Core + AI | `continuous` + Core-started graph runs |
| Commercial SaaS Management | Core | `commercial` (+ quotas, ADR-0026) |
| Common Control Library (pack framework) | Core | `common-controls` (source open, B-06) |
| AI Security Guardrail Engine (cross-cutting) | AI + Evidence | `ai-guardrails`; DLP service |
| Compliance Guardrail Engine (cross-cutting) | Core | `compliance-guardrails`, invoked by the transition service |

### 4.2 Agents → graphs (U-01)

See **D06**. Core's lifecycle state machine (ADR-0025) implements P05-S26 and starts each graph.

| Graph | Logical agents (P05-S25) | Human interrupts (owned by Core) |
|---|---|---|
| 1 Discovery | Customer Discovery, Architecture Intelligence | Profile confirmation |
| 2 Scoping & Applicability | Scope Determination, Requirement Applicability | Scope approval (+ Revise scope, D-2); N/A approvals (planning continues on pending items) |
| 3 Planning & Collection | Evidence Planning, Security Test Planning, Evidence Collection, Evidence Document Preparation | Two-person test authorization; intrusive approval (ADR-0022) |
| 4 Validation & Gaps | Evidence Validation, Cross-Evidence Validation, Gap Analysis, Remediation | Escalations |
| Verification (separate) | Assessment Verification | Escalations for critical / high-risk conclusions |
| 5 Reporting | Compliance Reporting | Per-requirement acceptance; qualified human review |
| (Core-started event runs) | Continuous Compliance | Reviewer tasks for affected conclusions |

## 5. Deployment units and repository map (ADR-0001, C-05)

| Unit | Runtime | Responsibilities | Data access |
|---|---|---|---|
| Web Portal | React SPA (CloudFront/S3) | Customer, Assessor/Lab, Admin areas (ADR-0016) | None |
| Core SaaS Backend | Java 25, Spring Boot 4.2, EKS (ADR-0031) | Business state, lifecycle, guarded transitions, retrieval, rules, coverage, authorization, connections, reporting, commercial | Only unit with tenant-data DB credentials (ADR-0021) |
| AI Orchestration Service | Python 3.13, LangGraph, EKS | Graphs, verification graph, LLM gateway, AI guardrails, indexing jobs | Own checkpoint DB only |
| Evidence Collection Service | **Python**, EKS + Fargate parser tasks | Upload, quarantine, scan, microVM parsing, DLP service, collectors (egress tier) | Through Core APIs; DLP stage is sole writer to evidence bucket |
| Security Testing Service | Java, EKS (core account) | Authorization and job signing, job manager, status and result intake | Through Core APIs |
| Security Testing Workers | Testing account: worker manager + Fargate / ephemeral EC2 tasks | Adapter + tool execution | None (presigned URLs only) |

The §64 directories become modules or packages inside these units. No directory becomes a service by itself.

| §64 directory | Unit | Becomes |
|---|---|---|
| `frontend/` | Web Portal | SPA |
| `backend/` | Core | Spring Boot application (module root) |
| `architecture-intelligence/` | Core | module `architecture-model` |
| `technical-intelligence/` | Core (+ AI prompts) | rule sets + prompt templates |
| `compliance-framework/` | Core | `pack-registry`, `compliance-intelligence`, `common-controls`, `test-catalogue` |
| `compliance-pack-sdk/` | Build artefact | SDK library + validation CLI (not deployed) |
| `compliance-packs/<pack>/` | Data | Signed pack bundles |
| `knowledge-base/` | Data | Registered knowledge sources (licensed files git-ignored) |
| `knowledge-ingestion/` | Evidence pipeline + AI indexing job | authoritative knowledge ingestion |
| `rules-engine/` | Core | `rules-runtime` (versioned, ADR-0025) |
| `assessment-coverage/` | Core | `coverage` |
| `evidence-collection/` | Evidence | service root |
| `evidence-validation/` | Core | `validation` |
| `evidence-provenance/` | Core | part of `evidence-metadata` |
| `security-test-planning/` | Core | `test-planning` |
| `security-test-execution/` | Testing service | service root |
| `security-tool-adapters/` | Workers | adapter images |
| `assessment-verification/` | Core + AI | `verification` records + verification graph |
| `compliance-guardrails/` | Core | `compliance-guardrails` |
| `ai-security-guardrails/` | AI + Evidence | `ai-guardrails`; DLP service |
| `llm-gateway/` | AI | package `llm-gateway` (ADR-0004) |
| `reporting-engine/` | Core | `reporting` |
| `continuous-compliance/` | Core | `continuous` |
| `ai-orchestrator/` | AI | service root |
| `api-contracts/` | Build | OpenAPI + tool schemas |
| `database/` | Build | Flyway migrations (Core), checkpoint schema (AI) |
| `infrastructure/` | Build | IaC (ADR-0014), Kubernetes manifests, testing account, cells |
| `ci-cd/` | Build | Jenkins pipelines, pack-signing service (ADR-0015) |
| `tests/`, `evaluation-datasets/` | Build | Test suites; synthetic and expert datasets |

## 6. Key runtime flows

| Flow | Diagram | Summary |
|---|---|---|
| Discovery and scope | D09 | Upload → quarantine/scan/parse/DLP → facts with labels → profile confirmation → scope with justification → review → applicability → N/A approvals |
| Evidence planning and collection | D10 | Requirements enumerated → existing evidence mapped → requests for gaps → uploads and collectors, all through the same pipeline → provenance |
| Security testing | D11 | Plan with ids → ownership proofs → signatory + different approver (+ platform approver for intrusive) → KMS-signed job → offline verification → per-task SG and egress proxy → results to quarantine → ingestion pipeline |
| Validation and verification | D12 | AI proposes → Core transition service runs rules and compliance guardrails in-transaction → separate verification graph for critical/high-risk → per-requirement human acceptance before Satisfied is reported |
| Continuous compliance | D21 | Events → Core → impact analysis; standard/pack/rule events → migration proposal only; environment events → targeted reassessment → new assessment version |
| Assessor collaboration | D25 | Qualification check → time-limited membership → requirement review → sign-off → signed export |

Interfaces (**D04**): REST and chat streaming from the portal to Core; Core starts/resumes AI runs with a fresh OBO token over mTLS (ADR-0018); the AI service reaches data only through Core tools; SQS outbox events consumed by Core and Evidence (ADR-0002); presigned POST into quarantine; signed jobs, control and status queues between Core and the testing account with no network route (ADR-0012).

## 7. AWS deployment

See **D05**. The deployable unit is a **regional cell** (ADR-0024); one cell at launch, in Europe (D-21). The exact regions stay configuration until they are decided.

| Account (per cell) | Contents |
|---|---|
| Production core | VPC (3 AZ); EKS with a node group per unit, default-deny NetworkPolicy, security groups for pods; RDS for PostgreSQL, Multi-AZ (business + checkpoint instances); S3 quarantine/intermediate (unversioned, 24 h by the pipeline and a sweep, ADR-0010 amendments 5 and 10) and evidence (tenant keys); KMS multi-region tenant keys; Secrets Manager (connector secrets); SQS; Cognito (customers); VPC endpoints incl. Bedrock; Network Firewall; SSRF-safe egress proxy. Fargate parser tasks in a separate small VPC without internet (ADR-0010 amendment 13) |
| Production testing | Job, control and results-quarantine resources; worker manager; Fargate tasks and ephemeral EC2 per job; Network Firewall + DNS Firewall; static egress IPs; per-tenant testing VPCs (4b) |
| Non-production core / testing | Same shape, synthetic data, single-AZ testing network |
| Shared | Global tenant directory; CI (Jenkins, ECR); pack-signing service; log archive (audit anchors, Object Lock); workforce IdP |

**Edge:** CloudFront for the static portal; WAF + ALB with separate customer and admin listeners (ADR-0011, deviation needing approval).

**Availability and DR** (ADR-0024, NFRS §2): AZ/component failure — RTO 1 h, RPO ≤ 15 min. Region loss — RTO 12 h, RPO 1 h (replicated RDS backups, to be measured in the drill), restore with replica tenant keys in a DR region inside the same geography. A DR restore drill is a Phase 1 exit criterion.

## 8. Trust boundaries and data flow

See **D20** and **D16**.

| Boundary | Crossing | Control |
|---|---|---|
| TB0 → TB1 | Browser → edge | TLS, WAF, platform token (Core token exchange, ADR-0009) |
| TB0 → TB2 | File upload → quarantine | Presigned POST with size policy; server-generated keys; no app read access |
| TB2 → TB2P | Quarantine → parser | One-object presigned GET; microVM; no role; own VPC without internet, endpoints and DNS limited to what a task needs (ADR-0010 amendment 13) |
| TB2P → TB2D | Parser → DLP | Parse output passed as data; DLP is a separate service |
| TB2D → TB3 | DLP → trusted stores | DLP is the sole writer to the evidence bucket and evidence API |
| TB3 ↔ TB4 | Core ↔ AI | mTLS (Private CA) + fresh OBO token; AI has no tenant-data credentials |
| TB4 → TB5 | AI → Bedrock | Gateway only; VPC endpoint admits AI pods only; geography policy; minimisation |
| TB3 → TB4C → TB7 | Collectors → customer SaaS/AWS | Connector secrets under tenant key; SSRF-safe proxy; STS + external ID |
| TB3 → TB6 | Core → testing account | Signed jobs and control messages via queues; **no network route either way** |
| TB6 → TB7 | Tasks → targets | Ownership-proven targets; per-task SG; egress proxy; Network/DNS Firewall; kill switch |
| TB6 → TB2 | Results → ingestion | Results quarantine pulled by Core ingestion; full pipeline |
| TB8 → TB3 | Operators, CI → Core | Workforce IdP on admin listener; JIT support; signed images verified at admission |

The platform's own PCI DSS / TPSP scope is assessed formally **before the first pilot** (ADR-0027). Collectors and testing services are treated as potentially security-impacting to customer CDEs until that assessment concludes.

## 9. Cross-cutting architecture

| Concern | Design | Reference |
|---|---|---|
| Tenancy | Pool + Core-only tenant context + FORCE RLS + tenant partitions for evidence vectors + multi-region tenant keys | ADR-0008, ADR-0021, D16 |
| Identity | Customer Cognito pool with IdP→tenant mapping in Core; membership model; WebAuthn step-up; workforce IdP for operators | ADR-0009 |
| Lifecycle and guarded writes | Core state machine; transition service runs compliance guardrails in-transaction; three approval kinds; pack advisories | ADR-0025 |
| AI security guardrails | Input, knowledge, reasoning, tool, output, governance layers | D15, FR-GRD |
| Untrusted content and DLP | Quarantine → scan → microVM parse → DLP service; one versioned rule set | ADR-0010 |
| Rules | CEL + decision tables in a versioned rules runtime; Drools fallback | ADR-0007, ADR-0025 |
| Knowledge and RAG | Core retrieval with tenant + ABAC predicates; enumeration not RAG | ADR-0005, D13 |
| LLM gateway | Bedrock-only; geography policy; fair share of quota | ADR-0004, ADR-0026, D24 |
| Workflow reliability | Core-started runs, content-free encrypted checkpoints, idempotency, DLQs, budgets | ADR-0003, ADR-0002 |
| Quotas and fairness | PostgreSQL counters; per-tenant semaphores; message group = tenant (ingestion: standard queues, ADR-0010 amendment 8) | ADR-0026 |
| Connectors and egress | Secrets per connection; SSRF-safe proxy; sandboxed rendering | ADR-0023 |
| Testing isolation | Signed jobs, no return path, per-task SG, ownership proofs, two-person authorization | ADR-0012, ADR-0022 |
| Audit | Merkle batches every 5 min anchored to Object Lock in log archive; platform chain | ADR-0017 |
| Observability | OTel → ADOT (scrubbing) → CloudWatch; LLM traces in tenant-encrypted store; security logs 12 months | ADR-0013 |
| Supply chain | Jenkins gates; image key and separate pack-signing service; admission verifies signer | ADR-0015, D23 |
| Platform scope and gates | Gates before real customer data; TPSP scope before pilot; responsibility matrix | ADR-0027 |

## 10. Integration architecture

| Integration | Mechanism | Phase |
|---|---|---|
| Customer IdPs | SAML/OIDC federation via Cognito; IdP mapped to tenant in Core | 1 |
| Operators | Workforce IdP (IAM Identity Center or company IdP) | 1 |
| Amazon Bedrock | Converse + embeddings via VPC endpoint | 1 |
| Email | Amazon SES (verify region); no evidence content | 1 |
| Customer AWS | Cross-account role + external ID; Terraform and CloudFormation templates (D18) | 3 |
| GitHub, GitLab, Bitbucket, Jenkins, CI | OAuth / fine-grained tokens, read-only, via egress tier | 3 |
| Customer scanners | Vendor APIs, import only, via egress tier | 3 / 4a |
| Enterprise documents | OAuth scoped read, via egress tier | 3+ |
| On-premises sources | Customer exports or customer-owned tools with internet-reachable APIs (D-10) | 3 |
| Customer data centers (testing) | Site-to-site VPN into tenant testing VPC (D19) | 4b |
| Billing provider | Phase 8 ADR | 8 |

## 11. Requirement coverage of this HLD

| Master area | HLD section / diagram |
|---|---|
| P03-S08 Central SaaS model | §3, §10, D01, D19 |
| P03-S09 Logical reference architecture | §4, D02, ADR-0020 |
| P03-S10 Deployment units | §5, ADR-0001, ADR-0021 |
| P03-S11 Technology | §5, §7, §9, ADR-0004…0016 |
| P03-S12 LLM gateway | §9, D24, ADR-0004 |
| P04 Engines | §4.1, D03 |
| P05 LangGraph | §4.2, D06, ADR-0003, ADR-0025 |
| P06 Knowledge, rules, status | §9, D13, D14, ADR-0025 |
| P07 Evidence | §6, D10, D18, ADR-0010, ADR-0023 |
| P08 Testing | §6, D11, D17, D19, ADR-0012, ADR-0022 |
| P09 Security, privacy, guardrails | §8, §9, D15, D16, D20, ADR-0009, ADR-0021, ADR-0027 |
| P10 Portals | §5, D25, D26, ADR-0016 |
| P11 Reporting, continuous | §6, D21 |
| P12 Data, API, NFR, observability | D04, D22, §7, §9, ADR-0024, ADR-0026 |
| P13 Methodology, repository, CI/CD | §5, D23, ADR-0015 |
| P16-S72 Diagrams | `architecture/diagrams/README.md` |

## 12. Open items for this design

| ID | Item | Effect |
|---|---|---|
| HLD-O1 | **Geography decided: Europe first (D-21).** Still open: the exact regions, and Claude availability there, incl. whether geographic inference profiles are needed | Cell placement, DR region, residency policy — **precondition for HLD sign-off** |
| HLD-O2 | ADR-0011 deviation (ALB + WAF) needs approval | Edge design |
| HLD-O3 | ADR-0006 embedding model | Cost, sub-processor list |
| HLD-O4 | **Closed** (D-22, OpenTofu): ADR-0014 Terraform licence | IaC tooling |
| HLD-O5 | CEL sufficiency for real pack rules (needs B-01) | Possible switch to Drools |
| HLD-O6 | AWS penetration-testing policy for testing from AWS | Phase 4a |
| HLD-O7 | **Closed** (D-28, RDS Multi-AZ; ADR-0024 rev 5): Aurora (Global Database) vs RDS | Region-loss RPO, cost |
| HLD-O8 | Citation basis under the licence fallback (IDs + own paraphrase): validator resolves against the structured catalogue; paraphrased guidance needs expert approval (B-01, B-02) | Citation validator, evaluation design |
| HLD-O9 | Allowed PAN truncation formats (first 6/last 4 vs first 8/last 4) — from licensed sources only (B-01) | DLP configuration |
| HLD-O10 | Evaluation datasets: proposed default — synthetic and expert-authored only; never derived from tenant data in the initial product | Expert index, AI evaluation |
| HLD-O11 | Docling, Presidio, ClamAV evaluations (CLAUDE.md §3) | Adoption of pipeline components |
