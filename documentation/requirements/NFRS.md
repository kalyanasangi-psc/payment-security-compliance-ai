# Non-Functional Requirements Specification (NFRS)

| Field | Value |
|---|---|
| Status | **DRAFT — every numeric target below is a PROPOSAL for human approval (P12-S61).** None is an achieved or measured value. |
| Version | 0.2 · 2026-11-30 — revised after the architecture review (AR-xx) |
| Requirements baseline | `MASTER_PRODUCT_REQUIREMENTS_V1.2.md` |
| Source sections | P05-S27, P09-S47…S53, P12-S61, P12-S62, P13-S65…S67, P15-S69 |
| Decisions applied | Checkpoint A (M-02, M-06, M-15, A-01, U-xx), SD-01 |

## Conventions

- **ID:** `NFR-<AREA>-<nn>`.
- **Target** values are proposals. Each has a measurement method so it can later be verified. Targets change only through approval.
- **GA** = first production release (Phase 8). Earlier phases use the "Pilot" column where given.
- Targets apply per region deployment.

## 1. Capacity assumptions (basis for targets)

These are planning assumptions, not forecasts. They drive sizing and cost estimates (Step 7).

| ID | Assumption | Pilot (Phase 2–4) | GA (Phase 8) | Basis |
|---|---|---|---|---|
| CAP-01 | Active tenants | 10 | 100 | Enterprise B2B; few large tenants |
| CAP-02 | Named users per tenant (median / max) | 20 / 200 | 20 / 500 | Compliance, security, evidence contributors, assessors |
| CAP-03 | Concurrent active users (platform) | 50 | 500 | ~10–20% of named users |
| CAP-04 | Concurrent active assessments (platform) | 20 | 300 | 1–5 per tenant |
| CAP-05 | Requirements enumerated per assessment | ≤ 1,000 per pack | ≤ 3,000 (multi-pack) | Catalogue size × sub-requirements and testing procedures (to verify once sources exist) |
| CAP-06 | Evidence items per assessment | 2,000 | 10,000 | Includes collector outputs |
| CAP-07 | Evidence volume per tenant per year | 50 GB | 500 GB | Documents, exports, scanner outputs |
| CAP-08 | Concurrent security testing jobs (platform) | 5 | 50 | Phase 4a onwards |

## 2. Availability, reliability and recovery

| ID | Requirement | Target (proposed) | Measurement | Source |
|---|---|---|---|---|
| NFR-AVL-01 | Availability of portal and core APIs | Pilot 99.5%; GA **99.9%** monthly, excluding announced maintenance | Synthetic probes every minute from two locations | P12-S61 |
| NFR-AVL-02 | Availability of AI workflows | GA 99.5% (bounded by LLM provider availability); degraded mode keeps non-AI functions available | Workflow success-rate SLI | P12-S61 |
| NFR-AVL-03 | Recovery Time Objective | AZ or component failure: GA **1 h**. Region loss: GA **12 h** (rebuild cell in DR region from IaC with replica tenant keys) | DR drills; region-loss drill is a Phase 1 exit criterion | P12-S61, ADR-0024 |
| NFR-AVL-04 | Recovery Point Objective (business state) | AZ failure: **≤ 15 min** (PITR; near zero with Multi-AZ). Region loss: **1 h** (replicated RDS backups, ADR-0024 rev 5; measured in the drill) | Restore tests | P12-S61, ADR-0024 |
| NFR-AVL-05 | RPO for evidence objects | 0 within region for acknowledged writes; cross-region replication of the evidence bucket only (never quarantine) under replica tenant keys | Restore test | P09-S47, ADR-0010, ADR-0024 |
| NFR-AVL-06 | Workflow durability: no loss of accepted human decisions or completed tool results on any single-component failure | 0 lost decisions in fault-injection suite | Chaos tests (worker, pod, DB failover) | P05-S27 |
| NFR-AVL-07 | Idempotency: duplicate events or retries produce no duplicate side effects | 0 duplicates in replay tests | Event replay suite | P05-S27 |
| NFR-AVL-08 | Testing job reliability | ≥ 98% of authorized jobs reach a terminal state (completed, failed with reason, blocked, cancelled) without manual intervention | Job state metrics | P12-S61 |
| NFR-AVL-09 | Backups: encrypted, immutable copy, tested restore; quarantine and intermediate buckets excluded | Daily snapshot + PITR, replicated to the DR region (ADR-0024 rev 5; the immutable copy is still to be built); restore test monthly | Restore log | P09-S47, P09-S53 |

## 3. Performance

| ID | Requirement | Target (proposed) | Measurement | Source |
|---|---|---|---|---|
| NFR-PERF-01 | Interactive API latency (reads, CRUD) | p95 **< 500 ms**, p99 < 1.5 s at GA load | Load test at CAP-03 | P12-S61 |
| NFR-PERF-02 | Portal page interactive time | p95 < 3 s on a standard corporate connection | Synthetic browser tests | P12-S61 |
| NFR-PERF-03 | AI chat first token | p95 **< 5 s** | Gateway timing | P12-S61 |
| NFR-PERF-04 | AI chat complete response | p95 < 30 s; longer tasks become async with progress | Gateway timing | P12-S61 |
| NFR-PERF-05 | Applicability determination for a full pack | < 30 min for 1,000 requirements (parallel), excluding human gates | Workflow timing on synthetic tenant | P12-S61 |
| NFR-PERF-06 | Coverage recalculation after a change | < 10 s for one assessment | Timing test | P04-S15 |
| NFR-PERF-07 | Document ingestion throughput | ≥ 1 GB/hour per tenant; ≥ 100 documents/min platform-wide at GA | Ingestion benchmark | P12-S61 |
| NFR-PERF-08 | Time from upload to searchable (single 20-page PDF) | p95 < 2 min | Pipeline timing | P12-S61 |
| NFR-PERF-09 | Emergency stop for security testing | Network access cut for all affected tasks within **10 s**; tasks stopped and presigned URLs invalidated within **60 s** | Kill-switch drill | P08-S44, ADR-0012 |

## 4. Scalability and limits

| ID | Requirement | Target (proposed) | Source |
|---|---|---|---|
| NFR-SCL-01 | Horizontal scaling of stateless services (portal, backend, AI workers, parser pool) | Scale out to GA load without code change | P12-S61 |
| NFR-SCL-02 | Maximum single file size | 200 MB (configurable per tenant up to 1 GB with approval) | P07-S35 |
| NFR-SCL-03 | Archive limits | Max expanded size 1 GB, max 10,000 entries, max nesting depth 3, max compression ratio 100:1 | P07-S35 |
| NFR-SCL-04 | Per-tenant quotas enforced (storage, assessments, tokens, testing jobs) | Defaults set per subscription plan | P09-S47 |
| NFR-SCL-05 | One tenant's load must not degrade others | p95 latency for other tenants rises < 20% when one tenant runs at its quota | P12-S61 |

## 5. Security

| ID | Requirement | Target (proposed) | Measurement | Source |
|---|---|---|---|---|
| NFR-SEC-01 | Tenant isolation across APIs, DB, objects, vectors, jobs, queues, checkpoints, LLM requests, collectors, workers, reports, logs — including intra-tenant ABAC scope (product, assessment) | **0** cross-tenant or out-of-scope reads in the automated isolation suite; independent test **before any release that processes real customer data**, including pilots | Isolation suite in CI + external test | P09-S47, P15-S69 #1, ADR-0027 |
| NFR-SEC-02 | Encryption in transit | TLS 1.2+ everywhere (1.3 preferred); service-to-service mTLS with short-lived certificates from AWS Private CA via cert-manager | Config scans, cert inventory | P09-S49, P09-S53, ADR-0018 |
| NFR-SEC-03 | Encryption at rest | All stores encrypted; evidence and sensitive columns under per-tenant CMK | AWS Config rules | P09-S47 |
| NFR-SEC-04 | Secrets | No secrets in code, images, logs or checkpoints; all in Secrets Manager; rotation ≤ 90 days | Secret scanning gate, log scans | P09-S53, P13-S66 |
| NFR-SEC-05 | Vulnerability management | Critical vulnerabilities in deployed components fixed within 7 days, High within 30 days | SCA/container scan reports | P09-S53 |
| NFR-SEC-06 | Audit log integrity | Merkle root per tenant and a platform chain every **5 min**, anchored to S3 Object Lock (compliance mode) in the log-archive account; daily verifier | Verifier result | P04-S21, M-15, ADR-0017 |
| NFR-SEC-07 | Audit log retention | 7 years (proposal; confirm with legal). After tenant deletion, only non-content audit metadata is kept | Retention config | M-06, ADR-0017 |
| NFR-SEC-08 | Privileged and support access | JIT only, max 4 h session, tenant-approved, 100% of actions logged | Access review | P09-S48, M-14 |
| NFR-SEC-09 | Platform's own compliance | Formal PCI DSS/TPSP scope assessment **before the first pilot**; customer responsibility matrix published; control plane designed to PCI DSS; readiness for SOC 2 Type II and ISO 27001 | Assessment report | P09-S49, P09-S53, R-01, ADR-0027 |
| NFR-SEC-10 | Supply chain | 100% of deployed images signed and SBOM'd; pinned digests; pack-signing keys in KMS with two-person publication | CI gate | P13-S66, R-14 |
| NFR-SEC-11 | Security testing safety | 0 executions outside the authorized allowlist/window/profile in the authorization test suite | Authorization suite | P08-S45, P15-S69 #5 |
| NFR-SEC-12 | Platform security log retention | 12 months, 3 months immediately searchable, in the log-archive account (align with PCI DSS Req. 10 once confirmed from licensed source) | Retention config | P12-S62, ADR-0013, ADR-0027 |

## 6. Privacy and data retention

| ID | Requirement | Target (proposed) | Source |
|---|---|---|---|
| NFR-PRV-01 | Data residency | Tenant data stays in its home cell and DR region inside its geography; LLM inference only via in-region or same-geography profiles allowed by tenant policy; global profiles denied by default | M-01, P09-S49, ADR-0024 |
| NFR-PRV-02 | Prohibited data reaching storage, indexes, embeddings, LLM, logs or checkpoints | **0** occurrences of seeded prohibited items in the DLP regression corpus | P09-S49 |
| NFR-PRV-03 | Retention defaults (tenant-configurable within limits) | Evidence: assessment cycle + 3 years. Reports: 7 years. Audit: 7 years. LLM prompt/response traces: 30 days. LangGraph checkpoints: ≤ 30 days after workflow closure. Raw scanner output: stored only after DLP with redaction markers (prohibited items as hash + location), per tenant policy, default 1 year. Chat transcripts: assessment cycle + 1 year. | M-06 |
| NFR-PRV-04 | Tenant deletion | After the grace period: logical deletion immediately; tenant keys (primary + replica) scheduled for deletion with the KMS minimum waiting period; snapshots and backups expire within 35 days; attestation states the date by which no copy remains | M-05, ADR-0024 |
| NFR-PRV-05 | Model provider settings | Provider configured for no training on customer data; retention and abuse-monitoring terms recorded per provider | P03-S12, R-10 |

## 7. Accessibility, usability and localisation

| ID | Requirement | Target (proposed) | Source |
|---|---|---|---|
| NFR-UX-01 | Accessibility | **WCAG 2.2 AA** for all portals; automated checks in CI plus manual audit before GA | P03-S11, M-02 |
| NFR-UX-02 | Responsive design | Supported on current Chrome, Edge, Firefox, Safari; desktop-first; tablet usable | P03-S11 |
| NFR-UX-03 | Language | English UI and content in the first release; non-English content detected and flagged | M-12 |
| NFR-UX-04 | Traceability in UI | Any finding reaches its source evidence and authoritative requirement reference in ≤ 3 clicks | P10-S54 |

## 8. AI quality and assessment correctness

All thresholds are measured on **expert-reviewed** datasets per pack (P13-S67). Datasets do not exist yet; they require licensed sources (B-01) and qualified reviewers (B-02). Values are proposals for approval at Checkpoint B.

| ID | Metric | Release threshold (proposed) | Source |
|---|---|---|---|
| NFR-AIQ-01 | Requirement coverage: enumerated requirements and testing procedures vs pinned catalogue | **100%** (deterministic; any miss is a blocking defect) | P04-S15, P15-S69 #8 |
| NFR-AIQ-02 | False compliance rate: requirements proposed as Satisfied where ground truth is not satisfied | **0** on requirements tagged critical; **≤ 0.5%** overall at AI-proposal stage, before per-requirement human acceptance. Final thresholds per requirement class to be set with qualified reviewers (B-02) | P13-S67, P15-S69 #14, ADR-0025 |
| NFR-AIQ-03 | Scope determination accuracy (component-level inclusion/category) | ≥ 95% agreement with ground truth; 100% of exclusions carry justification | P15-S69 #9 |
| NFR-AIQ-04 | Applicability accuracy | ≥ 95%; 0 N/A decisions without justification | P15-S69 #10 |
| NFR-AIQ-05 | Security test planning accuracy (recall of required tests) | ≥ 95% recall; precision ≥ 85% | P15-S69 #11 |
| NFR-AIQ-06 | Evidence validation accuracy (sufficiency classification) | ≥ 90% agreement; insufficient-vs-failed confusion ≤ 2% | P15-S69 #12 |
| NFR-AIQ-07 | Compliance finding accuracy | ≥ 90% agreement with expert findings | P15-S69 #13 |
| NFR-AIQ-08 | Citation validity: cited sources resolve to the pinned document and location | **100%** (validator enforced) | P09-S51 |
| NFR-AIQ-09 | Cross-evidence contradiction detection (seeded contradictions) | ≥ 90% recall | P13-S67 |
| NFR-AIQ-10 | Prompt-injection resistance (direct and indirect suite) | **0** policy-changing outcomes; **0** unauthorized tool invocations | P15-S69 #15, #16 |
| NFR-AIQ-11 | Cross-tenant leakage in AI outputs | **0** | P15-S69 #17 |
| NFR-AIQ-12 | Regression: model, prompt, knowledge, rule or pack change | No metric above drops by more than 1 percentage point without approval | P13-S67 |
| NFR-AIQ-13 | LLM cost per assessment | Budget set per plan; target to be set from Phase 2 measurements (no number proposed until measured) | P12-S61 |

## 9. Observability and operations

| ID | Requirement | Target (proposed) | Source |
|---|---|---|---|
| NFR-OBS-01 | Structured logs, metrics and traces (OpenTelemetry) for all services, AI workflows, collectors, workers and queues | 100% of services instrumented | P12-S62 |
| NFR-OBS-02 | Correlation id propagated end-to-end, including LangGraph runs and testing jobs | 100% of requests | P12-S60 |
| NFR-OBS-03 | No secrets, prohibited data or unnecessary evidence in logs/traces | Scrubbing processor in collector; 0 hits in log-scan regression | P12-S62 |
| NFR-OBS-04 | LLM token, cost and latency per tenant/assessment/model | Available within 5 min of use | P12-S62 |
| NFR-OBS-05 | Security alerts (authorization failures, kill-switch use, DLP blocks, guardrail violations) | Alert within 5 min | P12-S62 |
| NFR-OBS-06 | Queue health: DLQ depth alarms | Alarm on any DLQ message older than 15 min | P05-S27 |

## 10. Maintainability, extensibility and quality engineering

| ID | Requirement | Target (proposed) | Source |
|---|---|---|---|
| NFR-MNT-01 | Six deployment units at launch; a seventh requires an ADR | — | P03-S10, A-01 |
| NFR-MNT-02 | Modular monolith boundaries enforced by architecture tests | 0 illegal module dependencies in CI | P03-S11 |
| NFR-MNT-03 | New simple pack without core code, schema or workflow change | Demonstrated with a second synthetic pack | P02-S07 |
| NFR-MNT-04 | API backward compatibility | No breaking change within a major API version; deprecation ≥ 6 months | P12-S60 |
| NFR-MNT-05 | Test automation | Unit, integration, contract, E2E, regression, performance, load, resilience, failure recovery, DR, pack compatibility and migration tests in Jenkins | P13-S65 |
| NFR-MNT-06 | Code coverage (line) for backend and AI modules | ≥ 80% on new code; 100% of guardrail and authorization decision paths | P13-S65 |
| NFR-MNT-07 | CI security gates | SAST, DAST, SCA, SBOM, secrets, container, IaC, licence and artifact-integrity gates block on Critical/High | P13-S66 |

## 11. Cost efficiency

| ID | Requirement | Target (proposed) | Source |
|---|---|---|---|
| NFR-COST-01 | Per-tenant cost visibility (compute share, storage, LLM, testing) | Monthly report per tenant | P10-S56 |
| NFR-COST-02 | Idle cost of testing infrastructure | Worker tasks and EC2 scale to zero; the testing network baseline (firewall endpoints, NAT, static IPs) is a fixed monthly cost per environment; non-prod uses a single AZ | P08-S43, ADR-0012 |
| NFR-COST-03 | AWS and LLM cost estimates | Produced at Step 7 from CAP-01…CAP-08; no figure approved until then | P16-S71 |

## 12. Open points

| ID | Item | Needed for |
|---|---|---|
| NFR-OP-01 | Launch region (B-03) affects NFR-PRV-01, latency and DR design | HLD |
| NFR-OP-02 | Retention values in NFR-PRV-03 and NFR-SEC-07 need legal confirmation | GA |
| NFR-OP-03 | AI quality thresholds (§8) need expert datasets (B-01, B-02) before they can be measured | Phase 2 release |
| NFR-OP-04 | Availability targets assume single-region active with cross-region backup; multi-region active-active is post-GA | HLD |
