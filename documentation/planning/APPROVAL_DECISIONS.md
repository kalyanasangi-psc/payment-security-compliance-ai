# Checkpoint B — Approval Package

| Field | Value |
|---|---|
| Status | **APPROVED 2026-11-30** by the product owner (instruction in the Claude Code session: "Approved"), as recommended below. Recorded decisions are in the Decision column. |
| Version | 0.1 · 2026-11-30 |
| Sources | P18-S75 (final approval request), CLAUDE.md §10, all Phase 0 documents |
| How to respond | Mark each row Approve / Amend / Reject (in chat or in the Decision column). Items marked **prerequisite** should be done before approval. |

## 1. Prerequisite before approval

| # | Item | Why |
|---|---|---|
| P-1 | **Independent security review** of SECURITY_ARCHITECTURE.md, THREAT_MODEL.md, ADR-0008/0009/0010/0012/0018/0021/0022/0023/0025 | CLAUDE.md §8 requires independent review of security-sensitive design. The Step 4 architecture review covered an earlier version; Step 6 documents have not been independently reviewed yet.  **Done 2026-11-30: 27 findings (1 Critical, 8 High) in `review/SECURITY_REVIEW.md`, all resolved in design; the five *verify* items were confirmed against AWS docs and LangGraph source and the design updated.** |

## 2. Decisions requested

| # | Decision | Documents | Recommendation | Decision |
|---|---|---|---|---|
| D-01 | Approve the requirements set: PRD, FRS (193), NFRS (77 targets as proposals) | `requirements/PRD.md`, `FRS.md`, `NFRS.md` | Approve | Approved 2026-11-30 |
| D-02 | Approve the architecture: HLD v0.2, 26 diagrams, LLD | `architecture/HLD.md`, `diagrams/`, `LLD.md` | Approve | Approved 2026-11-30 |
| D-03 | Approve ADR-0001 … ADR-0030 as decided, except open ADR-0006 (embedding model, decided by Phase 1 evaluation) and ADR-0014 (IaC licence, legal) | `decisions/` | Approve | Approved 2026-11-30 |
| D-04 | Approve deviations from the master reference architecture D-1 … D-11 (ADR-0020) | ADR-0020 | Approve | Approved 2026-11-30 |
| D-05 | Approve the edge deviation: ALB + WAF instead of API Gateway + NGINX Ingress | ADR-0011 | Approve | Approved 2026-11-30 |
| D-06 | Approve shared contracts: OpenAPI core API (74 operations, x-authz annotated), 44 agent tools (incl. `get_pci_requirement` → `get_requirement`; submit/cancel not AI-callable), 14 JSON Schemas | `api/`, `schemas/`, `INTERNAL_TOOL_CONTRACTS.md` | Approve as v0.1 baseline | Approved 2026-11-30 |
| D-07 | Approve the pack framework, SDK and data model | `COMPLIANCE_PACK_FRAMEWORK.md`, `COMPLIANCE_PACK_SDK.md`, `DATA_MODEL.md` | Approve | Approved 2026-11-30 |
| D-08 | Approve security architecture and threat model (P-1 done; findings resolved) | `SECURITY_ARCHITECTURE.md`, `THREAT_MODEL.md` | Approve after review | Approved 2026-11-30 |
| D-09 | Approve release-gate thresholds and phase exit criteria; gates apply before any real customer data (ADR-0027) | `planning/RELEASE_GATES.md` | Approve | Approved 2026-11-30 |
| D-10 | Approve the RTM classification and the deferral of 45 future-extension statements (§6 future standards, §8 future deployment options) | `REQUIREMENT_TRACEABILITY_MATRIX.md` / `.csv` | Approve | Approved 2026-11-30 |
| D-11 | Acknowledge 106 pack-content statements as BLOCKED pending B-01/B-02 | RTM §4 | Acknowledge | Approved 2026-11-30 |
| D-12 | Approve roadmap phases, milestones and Phase 4a/4b split | `planning/ROADMAP.md` | Approve | Approved 2026-11-30 |
| D-13 | Approve team assumption and effort/cost estimates as planning ranges | `planning/ESTIMATES.md` | Approve as ranges; re-estimate at Phase 1 exit | Approved 2026-11-30 |
| D-14 | Approve test strategy, environments and development standards | `planning/TEST_STRATEGY.md` | Approve | Approved 2026-11-30 |
| D-15 | Approve the risk register and owners | `planning/RISK_REGISTER.md` | Approve; name owners | Approved 2026-11-30 |
| D-16 | Approve dev subagent, rules, skills and hooks specification (files created after approval) | `planning/DEV_SUBAGENTS.md` | Approve | Approved 2026-11-30 |
| D-17 | Approve draft customer responsibility matrix for legal finalisation | `planning/CUSTOMER_RESPONSIBILITY_MATRIX.md` | Approve as draft | Approved 2026-11-30 |

## 3. Policy defaults needing an explicit yes

| # | Default | Where | Recommendation | Decision |
|---|---|---|---|---|
| PD-01 | Bedrock (Claude) is the only model provider at launch; other providers need a separate approval ADR | ADR-0004, C-01 | Yes | Approved (yes) |
| PD-02 | Evaluation datasets are synthetic or expert-authored only; never derived from tenant data in the initial product | HLD-O10 | Yes | Approved (yes) |
| PD-03 | No full-PAN override for tenants; truncation formats configured only from licensed sources | ADR-0010, HLD-O9 | Yes | Approved (yes) |
| PD-04 | Retention defaults (NFRS §6, DATA_MODEL §5) as proposals pending legal | NFR-OP-02 | Yes, pending legal | Approved (yes) |
| PD-05 | Evidence Collection Service in Python | ADR-0010 | Yes | Approved (yes) |
| PD-06 | Global Bedrock inference profiles denied by default | ADR-0024 | Yes | Approved (yes) |
| PD-07 | TSP / 3DS Core exclusion: permanent or deferred? (currently "deferred, no target release") | SD-01 | Your choice | Unchanged: deferred, no target release (no choice given) |

## 3a. Decisions after Checkpoint B (increment 1.7)

| # | Decision | Documents | Decision |
|---|---|---|---|
| D-24 | A 30-day exception in the dependency scan for `orjson` 3.13.0: CVE-2026-120506 (critical), CVE-2026-111182 and CVE-2026-111186 (high). No fixed release exists. It covers these three entries for `ai-orchestrator/uv.lock` only and **expires on 2027-01-23**, when the scan fails again. The AI service blocks orjson's serializer and parser meanwhile. The block does not cover mypy, a development tool that may use orjson on our own source code. Extending it needs a new decision | `ci-cd/trivyignore.yaml`, `ai-orchestrator/src/psc_ai_orchestrator/orjson_block.py` | Approved 2026-12-24 by the product owner ("Allow 30 days") |
| D-25 | A permanent exception in the configuration scan for AWS-0132 ("Bucket does not encrypt data with a customer managed key"), for the main files of `modules/audit-anchors` and `modules/trail-archive` only. The buckets use S3's own key on purpose: a lost or destroyed key of ours would make the locked archive unreadable (ADR-0017 amendment 4, point 6). The linter refuses every other configuration exception, and ignore comments in infrastructure code | `ci-cd/trivyignore.yaml`, `ci-cd/scripts/scan_exceptions_lint.py` | Approved 2026-12-26 by the product owner ("Permanent exception") |
| D-26 | Two more permanent exceptions in the configuration scan, for the main file of `modules/org-trail` only. AWS-0015 ("CloudTrail should use Customer managed keys"): a lost key of ours would make the locked archive unreadable (ADR-0017 amendment 4, point 6). AWS-0095 ("Unencrypted SNS topic"): CloudWatch can send to an encrypted topic only with a key of ours, and losing it would silence every alarm; messages hold only the alarm's name and text, the account number and the count (ADR-0013 amendment 2) | `ci-cd/trivyignore.yaml`, `ci-cd/scripts/scan_exceptions_lint.py` | Approved 2026-12-27 by the product owner, with the plan |
| D-27 | One more permanent exception in the configuration scan, for the main file of `modules/guardduty` only: AWS-0095 ("Unencrypted SNS topic"). As with D-26, a lost key of ours would silence the alarm. A message holds only the type, severity, account, region, time and number of a finding (ADR-0013 amendment 3) | `ci-cd/trivyignore.yaml`, `ci-cd/scripts/scan_exceptions_lint.py` | Approved 2026-12-27 by the product owner, with the plan |
| D-30 | The users of the business database on AWS: **(1)** every program of Core logs in with its AWS role, without a password; **(2)** what `psc_owner` and `psc_master` change is logged without the statement's text; **(3)** only the new role `psc-database-setup` may read the emergency password, and every reading raises an alarm; **(4)** the library part `software.amazon.awssdk:secretsmanager` (Apache-2.0); **(5)** `psc_pack_admin` cannot log in; **(6)** every user has a limit on the length of a transaction: 5 minutes, 10 minutes or 1 hour | ADR-0024 rev 6, ADR-0021 rev 4, ADR-0014 amendment 4 | Approved 2026-12-28 by the product owner ('AWS login for all', 'Without text'; points 3 to 6 with the plan) |
| D-29 | How the audit batcher recognises its database on AWS: **by the address in the server's certificate and by logging in with its AWS role**, which may connect to one database instance only, named by AWS's resource ID. With it: **(1)** in a core account only `psc-audit-batcher` may log in to a database through AWS; **(2)** a restore record names the database by its address; **(3)** the library part `software.amazon.awssdk:rds` (Apache-2.0); **(4)** a change of the master password by AWS's own schedule is no mismatch after a restore. Condition before the first real anchor: a test in the dev account that the login is refused on a restored copy. **Added from the security review and confirmed separately:** only the database name `psc`; bucket and database of the same cell and environment; a restored database seals nothing before its epoch is declared; the log of refused logins | ADR-0017 amendment 6, ADR-0014 amendment 3 | Approved 2026-12-28 by the product owner ('Address + AWS login'; points 1 to 4 with the plan; the four additions: 'Confirm all four') |
| D-28 | Databases of a cell (HLD-O7): **RDS for PostgreSQL, Multi-AZ instances**, not Aurora Global. The DR copy comes from RDS's backup replication instead of hourly snapshot copies; backups are kept 35 days in both regions; every environment gets the same protection; the database log holds no statement that reads or changes rows. The audit programs will recognise the database by the address in its certificate instead of `psc.cluster_id`. **Added while building and confirmed separately:** errors of statements are not logged at all (the plan said short); a database's name must never be used twice; the conditions before the first customer data (ADR-0024 rev 5) | ADR-0024 rev 5; ADR-0017 amendment 6 (D-29) | Approved 2026-12-27 by the product owner ('RDS, Multi-AZ', 'Verified address'; the rest with the plan; the three additions: 'Confirm all three') |
| D-23 | Signing keys and key administration, four points. **(1)** Every signing key in `policies/kms/manifest.json` is ECDSA P-256 (ES256 in tokens), so OBO tokens and packs move from Ed25519 (K-06). The restore approvers' keys (ADR-0017 amendment 2) were not part of the question and stay open. **(2)** The key administrator of signing keys may call the read-only `kms:GetKeyRotationStatus`. **(3)** The keys have their own `kms` root, applied by `psc-key-admin`, with AWS Config detecting changes made outside it. **(4)** The image and pack signing keys are shared by all cells. Point 3 is only partly settled: Config probably cannot read these keys without a grant in their policies, which is **not** approved here (`infrastructure/README.md` §5) | ADR-0018 amendment 3, ADR-0033 amendment 4, `infrastructure/README.md` §2 and §5, `infrastructure/policies/kms` | Approved 2026-12-24 by the product owner ("Agree with all four") |
| D-22 | IaC tool: **OpenTofu** instead of Terraform. A deviation from P03-S11: the licence policy forbids BUSL-1.1, Terraform's licence. Code is still written to work with both. The OpenTofu CLI may be installed locally for formatting and validation only; nothing is applied to AWS under this decision. Extended the same day with the I1 plan: backend-less `init` and tests with a mocked provider, locally and in CI | ADR-0014, LICENSING_REGISTER §2 | Approved 2026-12-22 by the product owner ("Approve OpenTofu") |
| D-21 | Launch geography (B-03): customers are expected in India, the Middle East, the USA and Europe. **The first cell is in Europe**; the others follow as further cells. Exact regions are not decided | ADR-0024 rev 3 | Decided 2026-12-22 by the product owner ("India, Middle East, USA and Europe"; first cell "Europe") |
| D-20 | ADR-0003 amendment 2 (rev 4): resuming a run whose AI worker was lost (FR-AI-03). A lost, acknowledged segment ends interrupted (`segment_lost`); Core stops the old segment and the initiator resumes; zombies are fenced in Core and in checkpoints. Open questions decided: at most 2 lost segments per run (Q1); an unresumed lost run is failed after 7 days (Q2); no notification of a lost run, the portal shows the end reason (Q3); the AI service deploys with `strategy: Recreate` until routing is sticky by thread (Q4) | ADR-0003 amendment 2, INTERNAL_TOOL_CONTRACTS §5 (to be updated in R3), RELEASE_GATES gate 21 | Approved 2026-12-17 by the product owner ("Approve as proposed"), after three independent security reviews; not yet implemented (R1 Core, R2 AI service, R3 gate 21 tests) |
| D-19 | ADR-0017 amendment 2 (rev 5): audit chains across a database restore. Open questions decided: the anchor bucket, approvers' KMS keys and organisation CloudTrail bucket in a third region of the same geography; approvers are the platform security lead and the SRE lead; affected tenants get an active security notification; point-in-time lag 15 minutes. Includes the gate 7 wording that a real lossy restore restarts the 30-day window | ADR-0017 amendment 2, RELEASE_GATES gate 7 | Approved 2026-12-16 by the product owner ("Approve as proposed"); not yet implemented |
| D-18 | Workload CA in a CRL-capable mode: AWS Private CA in general-purpose mode with complete CRLs, instead of short-lived mode, so Core's internal listeners can refuse revoked certificates (1.7 L4) | ADR-0018 amendment 2, SECURITY_ARCHITECTURE §3 | Approved 2026-12-16 by the product owner ("CRL-capable CA mode") |

## 4. External blockers (not approvals, but needed to proceed)

| ID | Blocker | Needed by |
|---|---|---|
| B-01 | PCI SSC usage rights for the received documents; missing documents (reporting templates, some program guides/FAQs) | Phase 2 start |
| B-02 | Named qualified reviewers (QSA / QPA / SSA / MPoC lab expertise) | Phase 2 start (dataset work from Phase 1) |
| B-03 | Launch geography: **Europe first** (D-21, 2026-12-22). Still open: the exact primary, DR and third regions (proposal in ADR-0024 rev 3) | The IaC for the cell |
| B-05 | Owner of legal templates for testing authorization | Phase 4a |
| B-06 | Common Control Library source (in-house vs licensed) | Phase 7 |

## 5. After approval

1. Record decisions here and in `IMPLEMENTATION_STATUS.md`; set architecture approval to *Granted* with date and approver.
2. Create `.claude/` agents, rules, skills and settings per `DEV_SUBAGENTS.md`.
3. Start Phase 1 with the foundation backlog (tenancy, identity, lifecycle + transition service, pack registry + SDK CLI, DLP pipeline, CI/CD gates) on synthetic data.
4. Begin B-01/B-02 engagement and expert dataset preparation in parallel.
