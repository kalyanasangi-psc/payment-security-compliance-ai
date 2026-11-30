# Security Architecture

| Field | Value |
|---|---|
| Status | **DRAFT — pending approval at Checkpoint B.** Requires independent security review (CLAUDE.md §8). |
| Version | 0.1 · 2026-11-30 |
| Sources | P08-S43…S46, P09-S47…S53, P12-S62, P13-S66, P15-S69; CLAUDE.md §6, §7 |
| Design basis | HLD v0.2, ADR-0008…0027, LLD v0.1, `review/ARCHITECTURE_REVIEW.md` |
| Companion | `THREAT_MODEL.md` (threats → these controls) |

This document is the control catalogue for the platform itself. It is **not** a claim that the platform complies with any standard; that requires the formal assessments in §9.

## 1. Security objectives

| # | Objective | Primary sources |
|---|---|---|
| SO-1 | No tenant can read, infer or affect another tenant's data, runs, tests or reports | P09-S47 |
| SO-2 | Prohibited payment data and secrets are never persisted, indexed, logged or sent to a model | P09-S49 |
| SO-3 | No AI output can, by itself, change a compliance conclusion, widen test scope or invoke an unauthorized action | P09-S50…S52 |
| SO-4 | The platform cannot be used to test or collect from systems the customer has not proven it controls and authorized | P08-S45 |
| SO-5 | Evidence, decisions and audit records are attributable and tamper-evident | P04-S21, P12-S62 |
| SO-6 | Compromise of one component (parser, scanner, AI service, CI) has bounded blast radius | P09-S53 |
| SO-7 | The platform can recover from component, AZ and region failures within NFRS targets | P09-S47, NFRS §2 |

## 2. Control catalogue

| Domain | Controls | Design reference | Verified by |
|---|---|---|---|
| **Identity** | Customer Cognito pool; IdP mapped to tenant server-side; no email auto-linking; membership model with active tenant; WebAuthn step-up for privileged actions; MFA for local users; separate workforce IdP for operators; admin APIs only on admin listener | ADR-0009, ADR-0011, FR-IAM-01/08/09 | Identity test suite; pen test |
| **Authorization** | RBAC (12 roles) + ABAC scope; SoD (no self-approval, conflict declarations); two-person rules for test authorization and pack publication; JIT support access with tenant approval | FR-IAM-02…07, ADR-0022, ADR-0015 | Permission matrix tests |
| **Tenant isolation** | Tenant only from tokens; only Core sets DB tenant context; FORCE RLS fail-closed; tenant-partitioned vectors; ABAC predicates in retrieval; per-tenant keys; FIFO group = tenant; no shared cache | ADR-0005, ADR-0008, ADR-0021, ADR-0026 | Isolation suite incl. intra-tenant (gate #1) |
| **Service identity** | mTLS with short-lived certificates (Private CA); OBO tokens minted per run start/resume, never persisted; EKS Pod Identity for AWS APIs | ADR-0018 | Config tests; token-at-rest scan |
| **Data protection** | Classification model; DLP service before persistence/indexing/LLM; quarantine unversioned 24 h; encrypted columns for non-searchable content; TLS 1.2+ everywhere | ADR-0010, DATA_MODEL §6, NFR-SEC-02/03 | Seeded DLP corpus (NFR-PRV-02) |
| **Key management** | §3 | ADR-0008, ADR-0012, ADR-0015, ADR-0017, ADR-0024 | Key policy review |
| **Secrets** | §4; never in code, images, logs, checkpoints or LLM context; rotation ≤ 90 days where possible | ADR-0023, NFR-SEC-04 | Gitleaks in CI; log scans |
| **Network — core** | 3-AZ VPC; node group per unit; default-deny NetworkPolicy; security groups for pods; VPC endpoints; Network Firewall with per-workload allowlist; Bedrock endpoint restricted to AI pods | ADR-0021 | Reachability tests |
| **Network — collectors** | Separate egress tier; SSRF-safe proxy (deny private/link-local/IMDS/VPC-endpoint ranges, DNS pinning, redirect re-checks, per-connection allowlist) | ADR-0023 | SSRF test suite |
| **Network — testing** | Separate account, no route to core; per-task SG with pinned targets; per-job egress proxy; outer Network/DNS Firewall; per-tenant VPCs for private connectivity | ADR-0012 | Gates #4, #6 |
| **Untrusted content** | Presigned POST with size policy; malware scan; microVM parser with no role/egress; independent DLP stage; same pipeline for collector and scanner output | ADR-0010 | Malicious file corpus |
| **AI security guardrails** | Input, knowledge, reasoning, tool, output, governance layers; evidence never in system role; structured outputs; citation validation; bounded runs | D15, FR-GRD-01/02, LLD §5 | Injection suite (gate #15) |
| **Compliance guardrails** | Transition service with guards G1–G13 in the same transaction as status writes; AI proposes only | ADR-0025, LLD §3 | Guard tests; false-compliance metric (gate #14) |
| **Tool authorization** | Typed tools; OBO scopes per graph; no tenant/URL/ARN/shell parameters; side-effect tools need human approval records | INTERNAL_TOOL_CONTRACTS, ADR-0018 | Unauthorized tool invocation suite (gate #16) |
| **Testing safety** | Ownership proofs; signed authorization record; two-person approval (+ platform for intrusive); KMS-signed jobs verified offline; kill switch (SG cut ≤ 10 s, stop ≤ 60 s); non-destructive default | ADR-0012, ADR-0022 | Gate #5; kill-switch drill |
| **Workload hardening** | Signed images admitted by digest; non-root, read-only root FS, dropped capabilities; Pod Security "restricted"; no privileged pods; per-unit service accounts | ADR-0015, ADR-0021 | Admission policy tests; CIS EKS benchmark |
| **Supply chain** | SAST, SCA, SBOM, secret, container and IaC scans; licence gate; cosign image signing; separate pack-signing service with two approvers; pinned Jenkins plugins | ADR-0015, D23 | Gate #24 |
| **Audit and logging** | Insert-only audit; Merkle batches every 5 min anchored to Object Lock in log archive; platform chain; security logs 12 months; scrubbing | ADR-0013, ADR-0017 | Daily verifier |
| **Monitoring and detection** | GuardDuty, Security Hub, CloudTrail organization trail, VPC Flow Logs, alerts on authz failures, kill-switch use, DLP blocks, guardrail violations, DLQ age | NFR-OBS-05/06 | Alert drills |
| **Vulnerability management** | Critical fixed ≤ 7 days, High ≤ 30 days; continuous image rescans; annual independent pen test | NFR-SEC-05 | Reports |
| **Backup and DR** | PITR; hourly cross-region copy under replica tenant keys; quarantine excluded; DR drill as Phase 1 exit | ADR-0024 | Gate #22 |
| **Incident response** | Runbooks for tenant leakage, DLP miss, unauthorized test, key compromise, model-provider incident; tenant notification process; kill switches (testing, model egress, collector egress) | §6 | Tabletop exercises |

## 3. Key inventory

| Key | Type | Location | Used for | Who can use | Rotation / deletion |
|---|---|---|---|---|---|
| Tenant key (per tenant) | KMS multi-region symmetric CMK + replica in DR region | Cell core account | Evidence objects, encrypted columns, checkpoints, LLM traces, connector secrets | Core, DLP stage (encrypt), AI service (checkpoint data keys, encryption context bound) | Annual automatic rotation; deleted on offboarding (crypto-shred) |
| Quarantine key | KMS symmetric | Cell core account | Quarantine and intermediate buckets | Upload, scanner, DLP stage | Annual |
| Results-quarantine key | KMS symmetric | Testing account | Results quarantine | Worker manager (via presigned URLs), Core ingestion (cross-account decrypt) | Annual |
| Job-signing key | KMS asymmetric ECC P-256 | Core account | Signing test jobs (JWS) | Authorization service only | Annual; public key pinned in worker manager |
| Image-signing key | KMS asymmetric | CI account | cosign image signatures | CI image-signing role | Annual |
| Pack-signing key | KMS asymmetric | Pack-signing account | Pack bundle signatures | Pack-signing service after two approvals | Annual; compromise → pack advisory process |
| Export-signing key | KMS asymmetric | Core account | Signed evidence export manifests | Reporting/export module | Annual; public key published to assessors |
| Audit anchor bucket | S3 Object Lock (compliance) | Log-archive account | Merkle roots | Audit batcher (write once) | 7-year retention |
| Workload CA | AWS Private CA (short-lived mode) | Shared security account | mTLS certificates | cert-manager per cluster | Certificates ≤ 24 h |
| Platform token signing | KMS asymmetric | Core account | Platform and OBO tokens | identity-access module | 90 days with overlap |

## 4. Secrets inventory

| Secret | Store | Scope | Notes |
|---|---|---|---|
| Connector credentials (OAuth refresh tokens, API tokens) | Secrets Manager, tenant key | One per connection | Collector role with matching session tags only |
| Authenticated-scan credentials | Secrets Manager, tenant key | One per connection | Delivered to the adapter for one job; destroyed after |
| Database credentials | Secrets Manager / IAM DB auth | Per unit role | AI service: checkpoint DB only |
| Cognito / IdP federation metadata | IaC + Secrets Manager | Per IdP | Not secret where public metadata |
| SES and third-party API keys | Secrets Manager | Platform | Rotated ≤ 90 days |

AWS customer connections use STS with external IDs and store **no** long-term secret.

## 5. Platform data flows and protections

See D20 for trust boundaries. Each crossing has a control in HLD §8. Highlights:

- Content leaving TB3 for the model provider (TB5) is task-scoped and DLP-cleaned; tenant model policy restricts geography and inference-profile type.
- Notifications and email never include evidence content.
- Exports leave only through the signed-export path with assessor authorization.

## 6. Incident response hooks

| Scenario | Containment control | Recovery |
|---|---|---|
| Suspected cross-tenant leak | Disable affected API routes or retrieval via feature flag; revoke tokens | Forensics from audit + Merkle verification; tenant notification |
| DLP miss (prohibited data stored) | Quarantine object; purge rows and vectors; rotate affected tenant data keys if needed | Root-cause; add recogniser; re-scan corpus |
| Unauthorized or harmful test | Kill switch (tenant or global) | Customer notification; review authorization chain |
| Model-provider incident | Gateway provider kill switch (fail closed; non-AI functions remain) | Re-enable after review |
| Collector abuse / SSRF attempt | Disable connection; proxy deny | Review connection allowlist |
| Pack-signing key compromise | Revoke key; advisory on packs signed after suspected compromise | Re-sign with new key after review |
| Testing account compromise | Revoke job-signing trust (rotate key), stop all jobs, isolate account | Rebuild from IaC |

## 7. Mapping to security-related release gates (P15-S69)

| Gate | Controls (this document) | Evidence for the gate |
|---|---|---|
| #1 Multi-tenant isolation | Tenant isolation, service identity | Isolation suite results + independent test |
| #2 Customer evidence confidentiality | Data protection, keys, secrets | DLP corpus, access tests |
| #3 Authentication and authorization | Identity, authorization | Permission matrix, pen test |
| #4 Private network isolation | Network — testing (4b) | Reachability tests with overlapping CIDRs |
| #5 Security testing authorization | Testing safety | Authorization suite |
| #6 Worker isolation | Network — testing, workload hardening | Isolation tests from tasks |
| #7 Evidence integrity and provenance | Audit, untrusted content | Merkle verifier, provenance completeness |
| #15 Prompt injection resistance | AI security guardrails | Injection suite (NFR-AIQ-10) |
| #16 Unauthorized tool invocation | Tool authorization | Tool abuse suite |
| #17 LLM data leakage | Data protection, gateway minimisation | Leakage suite (NFR-AIQ-11) |
| #22 Backup and DR | Backup and DR | DR drill report |
| #24 Supply chain | Supply chain | CI gate evidence, SBOMs, signatures |

Per ADR-0027, these gates apply **before any release that processes real customer data**.

## 8. Reference frameworks to evaluate (P09-S53)

OWASP ASVS, OWASP API Security Top 10, OWASP Top 10 for LLM Applications, OWASP agentic AI guidance, NIST AI RMF and generative AI profile, ISO/IEC 42001 and 23894, CIS EKS benchmark. A control-mapping exercise against the chosen frameworks is a Phase 1 deliverable; this document does not claim conformance.

## 9. Platform compliance scope

- **PCI DSS / TPSP:** formal scope assessment before the first pilot (ADR-0027). Collectors and testing services are treated as security-impacting to customer CDEs until the assessment concludes otherwise. Absence of PAN or read-only access does not establish exclusion (P09-S49).
- **SOC 2 Type II, ISO/IEC 27001:** readiness designed in; audits scheduled in Phase 8.
- **Customer responsibility matrix:** Step 7 deliverable.

## 10. Open items

| ID | Item |
|---|---|
| SA-O1 | Independent security review of this document and the threat model (CLAUDE.md §8) |
| SA-O2 | Choice of egress proxy product (managed vs self-run) |
| SA-O3 | WebAuthn step-up UX and recovery flow |
| SA-O4 | Legal confirmation of retention values (NFR-OP-02) |
