# Phase 1 exit review

| Field | Value |
|---|---|
| Status | **Draft for the product owner.** Review only: no requirement, ADR or gate text is changed |
| Date | 2026-12-21 (main at `628ff2a`) |
| Criteria | `planning/RELEASE_GATES.md` §3, Phase 1: gates 1, 2, 3 (automated part), 7, 15, 16, 17, 18, 19, 20, 21, 22 (drill), 24, 28 on synthetic tenants; sample pack installs and assesses without core changes. Scope: `planning/ROADMAP.md`, Phase 1 row |
| Method | The evidence was read in `IMPLEMENTATION_STATUS.md`, the gate suites and the security reviews. Every cited path was checked to exist. The gate suites were run through `make ci` on this branch (result below). Licensed standards were not read |

## Verdict

**Phase 1 cannot exit yet.** The automated, synthetic part of the gates is in place and passing, except image signing and admission (gate 24). The gates that stay open fall into four groups:

- **Not built: blocked.** Gate 22 needs the drill, which needs the AWS cell. Gate 24 needs image signing and admission. Both wait for B-03, ADR-0014 and the AWS dev account.
- **Not built: unblocked.** None left: gate 20's check and gate 7's provenance-completeness check were added on 2026-12-21 (see their rows).
- **Signed off: not by the delivery team.** Gates 1, 2, 3, 15, 16 and 22 name an independent verifier, and none has been engaged. Only internal `security-reviewer` reviews exist.
- **Partly covered: blocked.** Gate 1 covers vectors, objects and queues only partly, and gate 28 has no infrastructure part. Both wait for the AWS increments.

Four Phase 1 scope items are not built or only partly built: retrieval, the metering model, the observability export path and the regional cell.

## 1. Exit gates

Status key:
- **Met (automated):** the automated suite exists and passes on synthetic data.
- **Partly:** part of the criterion has no evidence.
- **Independent:** the gate names a verifier outside the delivery team, not yet engaged.
- **Blocked:** waits on a named decision or account.

Test paths are under `backend/src/test/java/com/psc/core/` unless they start with another root.

| Gate | Evidence (suites; report) | Built by | Status | Not covered / caveats |
|---|---|---|---|---|
| 1 Multi-tenant isolation | `tenancy/DatabaseIsolationTest.java`, `tenancy/ApiIsolationTest.java`, `tenancy/SchemaGuardTest.java`, `shared/persistence/TenantJdbcGuardTest.java`, `assessment/ReviewMigrationIsolationTest.java`; queue: `recovery/OutboxRecoveryGateTest.java` (tampered tenant); checkpoints and LLM: `ai-orchestrator/tests/gates/leakage/test_leakage_gate.py`, `ai-orchestrator/tests/test_checkpoint_saver.py`. report `backend/build/gate-reports/gate-1.json` (2026-12-22) | 1.2; extended in 1.3, 1.5d, V21–V23 | Met (automated) for API, DB, local queue and checkpoints. **Partly:** vectors (no retrieval), objects (S3) and SQS are not built. **Independent:** security tester not engaged | Intra-tenant ABAC is covered by the permission matrix (gate 3) |
| 2 Evidence confidentiality | `libs/psc-dlp/tests/dlp/test_corpus_gate.py` (seeded corpus; report `libs/psc-dlp/build/dlp-corpus-report.json`); `shared/dlp/ScrubbedLoggingTest.java`; `evidence/PipelineEndToEndTest.java`; DLP seam scanning (1.5d) | 1.5a, 1.5c, 1.5d | Met (automated) for the corpus and Core logs. **Independent:** not engaged | No notifications exist yet; log scrubbing covers Core only. Known debt: a PAN split across two units is not detected, and some embedded content (EMF, WMF, altChunk, some images) is listed, not read (1.5c-2) |
| 3 AuthN/AuthZ (automated part) | `identityaccess/RolePermissionMatrixTest.java` (every endpoint against 10 roles, with an independent copy of the matrix), `identityaccess/internal/AuthzContractTest.java`, session tests (`identityaccess/SessionFlowTest.java` and others), `identityaccess/stepup/`, `admin/AdminListenerTest.java`. report `backend/build/gate-reports/gate-3.json` (2026-12-22) | 1.2, 1.2b, 1.3c | Met (automated). The pen-test part is outside Phase 1's "automated part", but gate 3 still needs it before real data | One unexplained failure of `SessionFlowTest.uninvitedUserIsDenied` recorded (1.6b debt). Several state-changing endpoints take no Idempotency-Key (gate 21 debt) |
| 7 Evidence integrity and provenance | `audit/AuditMerkleIntegrationTest.java`, `audit/AuditEpochIntegrationTest.java`, `audit/AuditRestoreIntegrationTest.java`, `audit/internal/merkle/AuditMerkleTest.java`, `audit/internal/restore/AuditRestoreUnitTest.java`; verifier `make audit-verify`. Provenance (added 2026-12-21, V24): `evidence/ProvenanceCompletenessGateTest.java`, `evidence/internal/provenance/ProvenanceCheckTest.java`; command `make provenance-verify`; report `backend/build/provenance-completeness-report.json` | 1.3b; ADR-0017 amendment 2 (A1, A2a, A2b); gate 7 provenance check (2026-12-21) | **Partly.** First half met (automated): every evidence version in the test database is checked and complete, and a negative control is detected. Missing: the 30-day zero-mismatch run, which needs the deployed verifier and the S3 Object Lock anchors. **Blocked:** ADR-0017 increment B (AWS) | Not tested end to end: the superseded-epoch path, prepared transactions, and the `to_xid > X0` rule (A2a/A2b notes). Only uploaded evidence exists; collector evidence (Phase 3) will need its own pipeline checks |
| 15 Prompt injection | `ai-orchestrator/tests/gates/injection/test_injection_gate.py` (212 cases against an adversarial fake model); `agentrun/AgentRuntimeEndToEndTest.java`; report `ai-orchestrator/build/injection-gate-report.json` | 1.6b | Met (automated) against the fake model. **Independent:** not engaged. **Partly:** never run against a real model (Bedrock waits for B-03) | Known debt: the assessment budget is per process (ADR-0026) |
| 16 Unauthorized tool invocation | `agentrun/ToolAbuseSuiteTest.java` with `backend/src/test/resources/agentrun/tool-abuse-cases.json` (66 cases); report `backend/build/tool-abuse-report.json` | 1.6a; one case added in 1.7 L4 | Met (automated). **Independent:** not engaged | Token binding uses a single certificate thumbprint; OBO signing keys are not in KMS yet (1.7) |
| 17 LLM data leakage | `ai-orchestrator/tests/gates/leakage/test_leakage_gate.py` (two canary tenants, payload audit, decrypted checkpoints, planted positive control); report `ai-orchestrator/build/leakage-gate-report.json` | 1.6b | Met (automated) against the fake model | Checkpoint keys are not in KMS yet (1.7); a real model is not tested (B-03) |
| 18 Pack compatibility | `psc-pack compat` (`compliance-pack-sdk/src/main/java/com/psc/pack/cli/PscPack.java`), `compliance-pack-sdk/src/test/java/com/psc/pack/cli/PscPackTest.java`; `make packs` runs it on every pack. report `build/gate-reports/gate-18.json` (2026-12-22) | 1.4 | Met (automated) for the sample packs SDS-1 and SDS-2 | 1.4 calls this the static part; no published pack exists (PCI DSS content waits for B-01) |
| 19 Pack version migration | `assessment/ReviewMigrationIsolationTest.java` (new version, history intact); report `backend/build/gate-reports/gate-19.json` (2026-12-22) | 1.3 | Met (automated) | — |
| 20 Historical preservation | `assessment/HistoricalPreservationGateTest.java` (added 2026-12-21); `assessment/AssessmentLifecycleTest.java` (`VERSION_IMMUTABLE`), the closed-version triggers; report `backend/build/historical-preservation-report.json` | 1.3; gate 20 suite (2026-12-21) | Met (automated). A completed SDS-1 version stays unchanged (version API document and 10 row sets, 45 rows) after five updates, and a tampered history row is detected | The SDS-1 path records no rule evaluations (no evidence), so evaluation rows are compared but empty. The version view's `packs[].advisory` is a live notice and is excluded (it is asserted to turn true). The rules-runtime update registers a runtime row; no second runtime is shipped |
| 21 Workflow failure recovery | `recovery/WorkflowRecoveryGateTest.java`, `agentrun/WorkflowRecoveryAiGateTest.java`, `recovery/OutboxRecoveryGateTest.java`, `evidence-collection/tests/pipeline/test_recovery_gate.py`; reports `backend/build/workflow-recovery-report.json`, `backend/build/workflow-recovery-ai-report.json`, `backend/build/workflow-recovery-outbox-report.json`, `evidence-collection/build/workflow-recovery-pipeline-report.json` | Gate 21 suite (PR #33), R1–R3 (PRs #36, #39, #41), ADR-0002 local (PRs #43, #45, #47) | Met (automated) for the local part: 0 lost, 0 duplicates. **Blocked:** SQS redelivery, pod kill and database failover (AWS increment) | Crashes are simulated in-process; one outbox partition; no production consumer. Known debt is listed in the gate 21 entry of `IMPLEMENTATION_STATUS.md` (412 for some same-key If-Match duplicates, replays counted against the run cap, missing Idempotency-Keys, 409 against 422) |
| 22 Backup and DR (drill) | `documentation/operations/DR_DRILL_RUNBOOK.md`, `documentation/operations/DR_DRILL_REPORT_TEMPLATE.md`, `documentation/operations/ALARMS.md`; audit restore in local mode (`backend/src/main/java/com/psc/core/audit/internal/restore/AuditRestore.java`) | 1.7 L5 (documents) | **Blocked:** no cell exists. Needs B-03, HLD-O7, ADR-0014, the AWS dev account, and a named SRE and independent observer (1.7 question 9) | The drill also needs the ADR-0017 increment B controls, the restore and replication roles, a CA and CRL in the DR region, and DR copies of keys and images |
| 24 Supply chain | `make sbom` (CycloneDX and Syft; `build/sbom/`), `make sca` (Trivy; `ci-cd/trivy.yaml`), `make licences`, `make sast`, `make secrets`; `.github/workflows/ci.yml`; `Jenkinsfile` | 1.1 | **Partly.** The SBOM, SCA, licence, SAST and secret gates run on every PR. **Not built:** image build, signing (cosign with KMS) and admission by signer identity (`Jenkinsfile`: "arrive with increment 1.7"; ADR-0015 design only). **Blocked:** the AWS account and ADR-0014 | No Jenkins server yet (interim GitHub CI, ADR-0015 amendment 1). The weak-copyleft licence category needs legal confirmation |
| 28 Malicious-file handling | `evidence-collection/tests/pipeline/test_malicious_gate.py` with `evidence-collection/tests/pipeline/malicious_corpus.py` (84 items); `evidence/PipelineEndToEndTest.java`; report `evidence-collection/build/malicious-gate-report.json` | 1.5c-1, 1.5c-2 (local) | Met (automated, local). **Blocked:** the isolated Fargate parser with no egress (1.5c-2 AWS) | `RLIMIT_AS` is not enforced on macOS, and `RLIMIT_NPROC` is not enforced for root (local runs only) |
| Sample pack installs and assesses without core changes | `packregistry/NoPackSpecificCodeTest.java`; `assessment/AssessmentLifecycleTest.java` (SDS-1 end to end to an immutable version); `compliance-packs/sds-1/`, `compliance-packs/sds-2/` | 1.4, 1.3 | Met (automated) | — |

Since 2026-12-22 every Phase 1 gate with an automated suite writes a report: gates 1, 3, 19 and 20 through `@ReleaseGate` (`backend/build/gate-reports/gate-<n>.json`), gate 18 from `make packs` (`build/gate-reports/gate-18.json`), gate 7 from the provenance verifier, and the others as before. CI uploads them in the `ci-reports` artifact (O-05 closed).

## 2. Phase 1 scope (ROADMAP)

| Scope item | State | Evidence or gap |
|---|---|---|
| Tenancy, memberships, BFF sessions, RLS | Built | 1.2 |
| Identity: step-up, workforce IdP | Built (mock OIDC locally) | 1.2b (WebAuthn), 1.3c (admin listener, operator sign-in). `workforce:` principals are not bound to an issuer; the ALB, WAF and bootstrap subject come with IaC |
| Lifecycle, transition service, guards G1–G15 | Built | 1.3 |
| Guardrails (tool authorization, injection, leakage) | Built | 1.6a, 1.6b (gates 15–17) |
| Pack registry, SDK CLI, sample packs, rules runtime | Built | 1.4 (CEL pilot; LLD-O1 cel-java licence and maturity check still open) |
| Untrusted-content pipeline and DLP | Built locally | 1.5a–1.5d; the AWS part (S3, SQS, Fargate parser) is blocked |
| **Retrieval** | **Not built** | No pgvector or embedding code; the AI run receives evidence ids in its input (`backend/src/main/java/com/psc/core/agentrun/internal/RunInput.java`). ADR-0006 (embedding model) is open |
| LangGraph runtime and gateway | Built (fake LLM) | 1.6b; R1–R3 resume. Bedrock waits for B-03 |
| Audit (Merkle, anchors, verifier, restore) | Built locally | 1.3b, ADR-0017 amendment 2 A1–A2b; increment B (S3 Object Lock, CloudTrail, KMS approvals) is blocked |
| **Observability** | **Partly built** | Logs with scrubbing; Micrometer gauges (role guard, event backlog). No exporter or OpenTelemetry (ALARMS G-05); alarms are specified only (`documentation/operations/ALARMS.md`) |
| CI/CD and signing | Partly built | `make ci` gates on GitHub; pack signing (P-256, re-verified by Core). Image signing and admission are not built (gate 24) |
| Minimal reviewer queue | Built (API only) | 1.3 (`backend/src/main/java/com/psc/core/review/`); there is no portal UI (`frontend/` is the skeleton). Review delegation and conflict declarations are open |
| **Metering model** | **Not built** | Only run limits exist (call caps, per-tool limits); the admin API answers `cellsKeysQuotas: not_yet_available` |
| **One regional cell** | **Not built (blocked)** | 1.7 L1–L6 are local deliverables: session limits, KMS policies, network policies, CRL revocation, alarm and drill documents, IaC contracts. The cell waits for B-03, ADR-0014 and the AWS account |
| DR drill | Not done (blocked) | Gate 22 |
| Domain events (ADR-0002) | Built locally | V21–V23: outbox relay, local queue, `psc_events` role, backlog gauges. The SQS adapter is part of the AWS increment |

## 3. Open items

Grouped by what they hold up. Each item points to its entry in `IMPLEMENTATION_STATUS.md` or the named document.

**Blocks Phase 1 exit**

| ID | Item | Source |
|---|---|---|
| O-01 | One regional cell in dev with IaC, and the gate 22 drill | 1.7 entries; `DR_DRILL_RUNBOOK.md` |
| O-02 | Image build, signing and admission (gate 24) | `Jenkinsfile`; ADR-0015 |
| O-03 | ~~Gate 7 provenance-completeness report~~ (added 2026-12-21, V24); 30-day verifier run with S3 Object Lock anchors (ADR-0017 increment B) | 1.3b, A2b entries |
| O-04 | ~~Gate 20 test across a pack, rule or runtime update~~ Closed 2026-12-21 (`HistoricalPreservationGateTest`) | This review |
| O-05 | ~~Machine-readable reports for gates 1, 3, 7, 18 and 19~~ Closed 2026-12-22 (gate 7 by V24; the others by `@ReleaseGate` and the gate 18 report) | This review |
| O-06 | Independent verification for gates 1, 2, 3, 15, 16 and 22 (the drill observer): engage the parties | RELEASE_GATES §1 |
| O-07 | Retrieval (pgvector; tenant-scoped retrieval tool), metering model, metrics exporter (ALARMS G-05). Phase 1 scope items not built: build them, or move them by a roadmap decision | ROADMAP; this review |

**Can carry into Phase 2** (recorded debt, none affects a gate's pass)

| ID | Item | Source |
|---|---|---|
| C-01 | Gate 21 known debt: 412 for same-key If-Match duplicates; replays counted against the run cap; DENIED audit rows from retried refusals; missing Idempotency-Keys on several endpoints; 409 against 422 for a reused key; a redelivery after acceptance is dead-lettered | Gate 21 entry |
| C-02 | 1.5c-2 parsing debt: a PAN split across two units; embedded content listed but not read; Tesseract version drift between CI and local | 1.5c-2 entry |
| C-03 | 1.6b debt: per-process budget; `unreviewedRequirements` is AI-reported; a database connection is held during the runtime call; single thumbprint binding | 1.6b entry |
| C-04 | Session limits for the migration job, `PackOperatorMain`, `AuditVerifierMain` and the batcher outside local/test (IaC role defaults); no Semgrep rule against session-level SETs | 1.7 L1 entry |
| C-05 | CRL residuals: rollback protection lost on restart; revocation not checked by Core as a client or by the Python clients; no CRL metrics (ALARMS G-07) | 1.7 L4 entry |
| C-06 | Review fixes never re-reviewed (most increments since 1.6b say so) | Each entry's "Security review" row |
| C-07 | Alarm runbooks (G-01), including a dead-message redrive procedure; inactive-tenant queue visibility (V23 I1) | ALARMS.md; V23 entry |
| C-08 | `IMPLEMENTATION_STATUS.md` still shows 1.2 and 1.2b as "Implemented, not committed" and 1.3–1.6b as "Implemented"; they are on `main`. Status hygiene only | Status file |

**Document conflicts for human resolution** (not changed here)

| ID | Conflict | Source |
|---|---|---|
| K-01 | LLD §13 says Core retries a run segment once; the internal tool contract says Core never retries | Gate 21 entry |
| K-02 | ADR-0010's stage table gives the parser "S3 VPC endpoint only"; amendment 3 gives it the pipeline listener (8082) | 1.7 L2 entry |
| K-03 | ~~ADR-0014's default, Terraform (BUSL-1.1), against the licence policy's "BUSL-1.1 forbidden"~~ Settled 2026-12-22: OpenTofu (D-22) | Pre-requisites; 1.7 question 2 |
| K-04 | 1.7 L3 L-R4: ADR-0030 needs an amendment for the wider tenant-key guard | 1.7 L3 entry |
| K-05 | OCR placement: ADR-0010 rev 3 against diagram D10 | 1.5a "Open for 1.5c" |
| K-06 | **Decided 2026-12-24: P-256 for every key in the manifest (D-23); tokens and packs changed the same day. The restore approvers' keys (Ed25519, ADR-0017) are open.** As found: the KMS key manifest gives every signing key P-256 (`ECDSA_SHA_256`), but SECURITY_ARCHITECTURE §3, ADR-0012 and LLD §9.1 said so for the job-signing key only. OBO tokens (ADR-0018) and packs (ADR-0033) used Ed25519, as the code did | Found 2026-12-22 while writing `infrastructure/modules/kms` |

## 4. Decisions needed from the product owner

Options, trade-offs and recommendations are in `../planning/PHASE1_DECISION_BRIEF.md` (2026-12-22).

| Decision | Unblocks |
|---|---|
| B-03: Europe first (D-21, 2026-12-22); **still open:** the exact primary, DR and third regions | The cell, Bedrock (real-model runs of gates 15 and 17), KMS, gate 22, the 1.5c-2 AWS pipeline |
| ~~ADR-0014 Terraform or OpenTofu; local CLI (1.7 Q3)~~ Decided 2026-12-22: OpenTofu, CLI allowed for checks without AWS access (D-22) | IaC code, the cell, gate 24 admission |
| AWS dev account, budget and ownership (1.7 Q4) | Every AWS increment: cell, S3, SQS, KMS, Object Lock anchors, image signing |
| ~~HLD-O7: RDS Multi-AZ or Aurora Global (1.7 Q8)~~ Decided 2026-12-27: RDS (D-28) | The region-loss RPO in the drill |
| SRE and independent observer for the drill (1.7 Q9); independent security tester and pen tester (gates 1, 3, 16) | Signing gates 1, 3, 16 and 22 |
| Retrieval, metering and the metrics exporter: build them in Phase 1, or move them (roadmap change) | O-07; the exporter is a new telemetry egress path (CLAUDE.md §10) |
| ADR-0006 embedding model | Retrieval |
| `kubeconform` as a dev tool (1.7 Q7); Docker prerequisite met by Colima (1.7 Q10) | Manifest validation; status hygiene |
| K-01, K-02, K-04, K-05 | Consistent design documents |
| B-01 licensed standards, B-02 qualified reviewers | Phase 2 (PCI DSS pack; gates 8–14, 26, 27), not Phase 1 |
| B-05 legal templates, B-06 Common Control Library | Phases 4 and 7 |

## 5. Gate run for this review

**Commands run and results** (2026-12-21, branch `docs/phase1-exit-review` at `628ff2a`, before this document was added):
- `make ci` exited 0 with "make ci: all gates passed".
- Backend: 578 tests, 0 failures. Gradle treated the backend test task as up to date: its code is identical to the 16:2x run of the same day (PR #47, `make ci` exit 0), so the backend gate reports below are from that run.
- Python suites (ai-orchestrator 476, libs/psc-dlp 43, evidence-collection 163) all passed, and the Gitleaks, SBOM, licence and Mermaid (42/42) gates ran.
- The GitHub `make-ci` runs on PR #47 and PR #48 (`main`) ran every suite from clean and passed.

Gate reports present after the run:
- `ai-orchestrator/build/injection-gate-report.json` (gate 15) and `ai-orchestrator/build/leakage-gate-report.json` (gate 17), written by this run.
- `libs/psc-dlp/build/dlp-corpus-report.json` (gate 2), written by this run.
- `evidence-collection/build/malicious-gate-report.json` (gate 28) and `evidence-collection/build/workflow-recovery-pipeline-report.json` (gate 21), written by this run.
- `backend/build/tool-abuse-report.json` (gate 16), and `backend/build/workflow-recovery-report.json`, `backend/build/workflow-recovery-ai-report.json` and `backend/build/workflow-recovery-outbox-report.json` (gate 21), from the earlier run.

**Not run:** the drill (gate 22); image signing (not built); any independent verification; any run against a real model.
