# Security Architecture

| Field | Value |
|---|---|
| Status | **DRAFT — pending approval at Checkpoint B.** Requires independent security review (CLAUDE.md §8). |
| Version | 0.2 · 2026-11-30 — revised after the independent security review (`review/SECURITY_REVIEW.md`) |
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
| **Identity and sessions** | Customer Cognito pool; IdP mapped to tenant server-side; invitation-bound joins; no email auto-linking; membership model with active tenant; platform WebAuthn to enter non-home tenants and re-attestation of external members; BFF cookie sessions with CSRF; ≤ 10 min access tokens, rotating refresh with reuse detection, logout and revocation; separate token types and keys per listener; transaction-bound WebAuthn step-up with defined enrolment/recovery; separate workforce IdP; admin APIs only on admin listener (separate target group, issuer pinned). Phase 1 (ADR-0034 and amendment 1): second port in Core with path isolation, own session store (`psc_admin` only) and cookie, operator status per request, activation of new operators by a different platform_admin (one-time IaC bootstrap), two-person admin requests, tenant and pack writes only through definer functions (pack writes under a per-transaction write grant; amendment 2), pack versions re-verified against their signatures before use (ADR-0033 amendment 2), migrations as a separate job so Core holds no owner credential | ADR-0009, ADR-0011, ADR-0028, FR-IAM-01/08…11 | Identity and session test suite; pen test |
| **Authorization** | RBAC (12 roles) + ABAC scope; `x-authz` on every operation; 404 outside scope; SoD incl. AI-proposal attribution (G15); decisions bound to object version (`If-Match`/digest); two-person rules for signatory designation, test authorization, pack publication, assessor verification and key destruction; JIT support access with tenant approval | FR-IAM-02…07, ADR-0018, ADR-0022, ADR-0015, ADR-0030 | Generated permission-matrix tests |
| **Tenant isolation** | Tenant only from tokens; only Core sets DB tenant context; FORCE RLS fail-closed; tenant-partitioned vectors; ABAC predicates in retrieval; per-tenant keys; FIFO group = tenant; no shared cache | ADR-0005, ADR-0008, ADR-0021, ADR-0026 | Isolation suite incl. intra-tenant (gate #1) |
| **Service identity** | mTLS with short-lived certificates (Private CA); OBO tokens certificate-bound, 15 min, held only in memory, thread-id header checked by Core; EKS Pod Identity for AWS APIs, and for the audit batcher's login to the business database (ADR-0017 amendment 6). How the other programs log in to a database is open | ADR-0018, ADR-0028, ADR-0017 | Config tests; token-at-rest scan incl. checkpoint metadata and writes |
| **Data protection** | Classification model; DLP service before persistence/indexing/LLM; quarantine unversioned, deleted within 24 h (ADR-0010 amendments 5 and 10; the sweep does not run on AWS yet); encrypted columns for non-searchable content; TLS 1.2+ everywhere | ADR-0010, DATA_MODEL §6, NFR-SEC-02/03 | Seeded DLP corpus (NFR-PRV-02) |
| **Key management** | §3 | ADR-0008, ADR-0012, ADR-0015, ADR-0017, ADR-0024 | Key policy review |
| **Secrets** | §4; never in code, images, logs, checkpoints or LLM context; rotation ≤ 90 days where possible | ADR-0023, NFR-SEC-04 | Gitleaks in CI; log scans |
| **Network — core** | 3-AZ VPC; node group per unit; default-deny NetworkPolicy; security groups for pods; VPC endpoints; Network Firewall with per-workload allowlist; Bedrock endpoint restricted to AI pods | ADR-0021 | Reachability tests |
| **Network — collectors and outbound** | Per-job collector tasks receiving short-lived credentials from Core; SSRF-safe proxy for every platform-initiated fetch with the canonical dual-stack deny list, IP normalisation, connect-by-IP with SNI, redirect re-checks, per-connection allowlist; per-cell assumer role with `sts:SourceIdentity` | ADR-0023 | SSRF and collector-isolation suites |
| **Network — testing** | Separate account, no route to core; management VPC separate from tenant VPN VPCs; worker SG → per-job proxy task only; proxy SG → pinned targets only; default egress rules revoked and read back; outer Network Firewall (SNI/IP) and DNS Firewall; per-tenant VPCs for private connectivity | ADR-0012 | Gates #4, #6 |
| **Untrusted content** | Presigned POST with size policy; malware scan; microVM parser with no role, in a VPC of its own without internet and with a DNS allowlist, doing all binary handling incl. OCR; independent DLP stage on text only; tenant derived from server-side records; same pipeline for collector and scanner output | ADR-0010 | Malicious file corpus |
| **AI security guardrails** | Input, knowledge, reasoning, tool, output, governance layers; evidence never in system role; strict tool schemas with server-assigned labels and trust; typed output sinks with DLP, G13 and sanitisation; segment-buffered streaming; safe rendering (no images/external refs, strict CSP, Trusted Types); bounded runs and per-run tool limits | D15, ADR-0029, FR-GRD-01/02/07, LLD §5 | Injection suite incl. exfiltration-by-rendering (gate #15) |
| **Compliance guardrails** | Transition service with guards G1–G13 in the same transaction as status writes; AI proposes only | ADR-0025, LLD §3 | Guard tests; false-compliance metric (gate #14) |
| **Tool authorization** | Typed tools; OBO scopes per graph; no tenant/URL/ARN/shell parameters; side-effect tools need human approval records | INTERNAL_TOOL_CONTRACTS, ADR-0018 | Unauthorized tool invocation suite (gate #16) |
| **Testing safety** | Target authority model (L7 hostname vs IP; shared-edge deny list); server-computed plan digest signed by the testing signatory; two-person approval (+ platform for intrusive and IP targets); KMS-signed jobs with full claims, verified offline, durable `jti` cache, signed revocation list failing closed; stateless kill switch (NACL deny + stateless firewall drop, then stop) with independent break-glass path; cancel and revoke without step-up; non-destructive default | ADR-0012, ADR-0022 | Gate #5; kill-switch drill with long-lived connections |
| **Workload hardening** | Signed images admitted by digest; non-root, read-only root FS, dropped capabilities; Pod Security "restricted"; no privileged pods; per-unit service accounts | ADR-0015, ADR-0021 | Admission policy tests; CIS EKS benchmark |
| **Supply chain** | SAST, SCA, SBOM, secret, container and IaC scans; licence gate; cosign image signing; one registry with fixed tags where repository policies let only CI roles push (ADR-0015 amendment 3), backed by an organisation rule that the account's administrators cannot change (amendment 4; written, not attached yet; depends on who may take the CI roles); separate pack-signing service with two approvers; pinned Jenkins plugins | ADR-0015, D23 | Gate #24 |
| **Audit and logging** | Insert-only audit; Merkle batches to the snapshot horizon every 5 min with salted per-field commitments covering status history, approvals and report digests (Phase 1 coverage: ADR-0017 amendment 1); conditional anchor writes in log archive; verifier in log-archive account; pgaudit for owner sessions; SCPs against log deletion, against deleting from the log archive and against Bedrock's request logging and data retention (written, not attached yet); security logs 12 months; scrubbing | ADR-0013, ADR-0014 amendment 1, ADR-0017 | Daily verifier |
| **Monitoring and detection** | GuardDuty, Security Hub, CloudTrail organization trail, VPC Flow Logs, which only the management account can remove and only it or `psc-iac-deployer` can reconfigure (SCP, not attached yet); alarms on CloudTrail for the whole organisation (`modules/org-trail`, not deployed; its log group holds names, IP addresses and tenant IDs, ADR-0013 amendment 2); GuardDuty in every account and default region, managed from the security account, with an alarm from severity 7 (`modules/guardduty`, not deployed, amendment 3); Security Hub's checks of the settings in every account and the regions we use, with an alarm on critical failures (`modules/security-hub`, not deployed, amendment 4); alerts on authz failures, kill-switch use, DLP blocks, guardrail violations, DLQ age | NFR-OBS-05/06 | Alert drills |
| **Vulnerability management** | Critical fixed ≤ 7 days, High ≤ 30 days; continuous image rescans; annual independent pen test | NFR-SEC-05 | Reports |
| **Backup and DR** | PITR, 35 days; the databases' backups replicated to the DR region (`modules/data-copy`, not deployed), not yet as an unchangeable copy; evidence copy to the DR region open (ADR-0024 rev 4); quarantine excluded; DR drill as Phase 1 exit | ADR-0024 | Gate #22 |
| **Incident response** | Runbooks for tenant leakage, DLP miss, unauthorized test, key compromise, model-provider incident; tenant notification process; kill switches (testing, model egress, collector egress) | §6 | Tabletop exercises |

## 3. Key inventory

| Key | Type | Location | Used for | Who can use | Rotation / deletion |
|---|---|---|---|---|---|
| Tenant key (per tenant) | KMS multi-region symmetric CMK + replica in DR region | Cell core account | Evidence objects, encrypted columns, checkpoints, LLM traces, connector secrets | Per-purpose grants with encryption-context and ViaService conditions: Core; DLP stage (encrypt evidence objects); AI service **only** via Core-issued wrapped per-thread data keys | Annual automatic rotation; deletion only via two-person offboarding role (SCP guard, ADR-0030) |
| Cell database key | KMS symmetric (+ DR-region key) | Cell core account | RDS storage, snapshots, PITR | RDS service | Annual; backups expire ≤ 35 days |
| Quarantine key | KMS symmetric | Cell core account | Quarantine and intermediate buckets | Upload, scanner, parser launcher, DLP stage | Annual |
| Results-quarantine key | KMS symmetric | Testing account | Results quarantine | Worker manager (via presigned URLs), Core ingestion (cross-account decrypt) | Annual |
| Job-signing key | KMS asymmetric ECC P-256 | Core account | Signing test jobs (JWS) | Authorization service only | Manual annual rotation with overlapping JWKS; pinned set updated by signed config (ADR-0030) |
| Image-signing key | KMS asymmetric ECC P-256 (D-23) | CI account; one key for all cells | cosign image signatures | CI image-signing role | Manual annual rotation |
| Pack-signing key | KMS asymmetric ECC P-256 (D-23) | Pack-signing account; one key for all cells | Pack bundle signatures | Pack-signing service after two approvals | Manual annual rotation; compromise → pack advisory process |
| Export-signing key | KMS asymmetric ECC P-256 (D-23) | Core account | Signed evidence export manifests | Reporting/export module | Manual annual rotation; public key published out of band; manifests carry `kid` only |
| CloudTrail bucket | S3 Object Lock (compliance), S3's own key | Log-archive account, third region | The organisation's CloudTrail record | CloudTrail writes, for our trail only; `psc-audit-verifier` reads | Locked 1 year, deleted after 400 days (ADR-0017 amendment 4) |
| Audit anchor bucket | S3 Object Lock (compliance), S3's own key | Log-archive account, third region; one per cell and environment | Merkle roots, restore records | `psc-audit-batcher`, `psc-audit-restore`, `psc-audit-verifier`: each creates its own files, nobody overwrites (ADR-0017 amendment 4) | 7-year retention, no expiry; development and staging 30 days in governance mode (Phase 1: local write-once directory until 1.7, ADR-0017 amendment 1) |
| Workload CA | AWS Private CA (general-purpose mode, complete CRL; certificates ≤ 24 h; ADR-0018 amendment 2) | Shared security account | mTLS certificates | cert-manager per cluster | Certificates ≤ 24 h |
| Session token signing | KMS asymmetric ECC P-256 (D-23) | Core account | Internal platform session tokens (`aud=psc-api`) | identity-access | Manual rotation, overlapping JWKS (ADR-0030) |
| Workforce token signing | KMS asymmetric ECC P-256 (D-23) | Core account | Operator tokens (`aud=psc-admin`) | identity-access | Manual rotation |
| OBO token signing | KMS asymmetric ECC P-256 (D-23) | Core account | OBO tokens (`aud=psc-internal-tools`, certificate-bound) | assessment-lifecycle | Manual rotation |

## 4. Secrets inventory

| Secret | Store | Scope | Notes |
|---|---|---|---|
| Connector credentials (OAuth refresh tokens, API tokens) | Secrets Manager, tenant key | One per connection | Read only by Core's connections module; collectors receive short-lived credentials per job (ADR-0023 rev 2) |
| Authenticated-scan credentials | Secrets Manager, tenant key | One per connection | Core re-encrypts per job as JWE to the worker manager's ephemeral key; testing account never reads tenant secrets (ADR-0012 §9) |
| Database credentials | Secrets Manager / IAM DB auth | Per unit role | AI service: checkpoint DB only |
| Cognito / IdP federation metadata | IaC + Secrets Manager | Per IdP | Not secret where public metadata |
| SES and third-party API keys | Secrets Manager | Platform | Rotated ≤ 90 days |

AWS customer connections use STS with external IDs and store **no** long-term secret.

## 5. Platform data flows and protections

See D20 for trust boundaries. Each crossing has a control in HLD §8. Highlights:

- Content leaving TB3 for the model provider (TB5) is task-scoped and DLP-cleaned; tenant model policy restricts geography and inference-profile type.
- Notifications and email never include evidence content.
- The activity log names people by their email address, for every role that may read it (administrator, compliance manager, security manager, read-only auditor); only administrators see open invitations.
- Emails go to members only at a domain verified for their company's sign-in (TM-59), to invited addresses at most three times a day and 200 a day per company; security emails go first and companies take turns.
- Exports leave only through the signed-export path with assessor authorization.

## 6. Incident response hooks

| Scenario | Containment control | Recovery |
|---|---|---|
| Suspected cross-tenant leak | Disable affected API routes or retrieval via feature flag; revoke tokens | Forensics from audit + Merkle verification; tenant notification |
| DLP miss (prohibited data stored) | Purge rows, chunks and vectors; delete **all** object versions in both regions; record residual copies in DB backups in the prohibited-data-in-backup register with expiry dates (≤ 35 days) | Root-cause; add recogniser; re-scan corpus; include in TPSP scope records |
| Unauthorized or harmful test | Kill switch (tenant or global): NACL deny + stateless firewall drop, then stop; break-glass Lambda if the worker manager is unhealthy | Customer and affected-party notification; review authorization chain and ownership proofs |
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
