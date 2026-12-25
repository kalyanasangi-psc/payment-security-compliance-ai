# Release Gates and Acceptance Criteria

| Field | Value |
|---|---|
| Status | **DRAFT — thresholds are proposals for approval at Checkpoint B.** No gate has been measured. |
| Version | 0.1 · 2026-11-30 |
| Sources | P15-S69 (27 gates), P15-S70 (acceptance criteria), P13-S67; NFRS v0.2; ADR-0027 |
| Rule | A gate applies to a release from the phase shown. **Any release that processes real customer data — including pilots — must pass every gate applicable to its scope** (ADR-0027). "Independent" means performed by people or a firm not on the delivery team. |

## 1. Gate catalogue

| # | Gate (P15-S69) | Measurable criterion (proposed) | Evidence / dataset | Verifier | From phase |
|---|---|---|---|---|---|
| 1 | Multi-tenant isolation | 0 cross-tenant and 0 out-of-scope reads/writes across API, DB, vectors, objects, queues, checkpoints, reports, logs (NFR-SEC-01) | Automated isolation suite (incl. intra-tenant ABAC) + independent test; report `backend/build/gate-reports/gate-1.json` (2026-12-22, every `@ReleaseGate(1)` test with its outcome) | Independent security tester | 1 |
| 2 | Customer evidence confidentiality | 0 seeded prohibited items persisted (NFR-PRV-02); 0 evidence content in logs/notifications | Seeded DLP corpus; log scan | Security lead + independent | 1 |
| 3 | Authentication and authorization | 100% of permission-matrix cases pass; 0 High/Critical pen-test findings open | Permission matrix; pen test; automated part reported in `backend/build/gate-reports/gate-3.json` (2026-12-22) | Independent pen tester | 1 |
| 4 | Private network isolation | 0 reachability from testing VPCs to core or other tenants; overlapping-CIDR test passes | Reachability suite | Independent | 4b |
| 5 | Security testing authorization | 0 executions outside signed allowlist/window/profile; 100% of unauthorized submissions rejected (NFR-SEC-11) | Authorization suite incl. ownership-proof bypass attempts | Independent | 4a |
| 6 | Testing worker isolation | 0 credential access from tool processes; 0 core reachability; kill switch within NFR-PERF-09 | Worker isolation suite; kill-switch drill | Independent | 4a |
| 7 | Evidence integrity and provenance | 100% of evidence versions with complete mandatory provenance; Merkle verifier 0 mismatches over 30 days. A real lossy database restore restarts the 30-day window once its epoch boundary verifies; a boundary that passes every check is not itself a mismatch, and there is no manual override (ADR-0017 amendment 2, approved 2026-12-16) | Provenance completeness report; verifier log. Completeness check implemented 2026-12-21 (V24): `make provenance-verify` (`ProvenanceVerifierMain`, read-only as `psc_provenance_verifier`) checks every evidence version against `evidence-record.schema.json`'s required fields and its upload's pipeline facts; gate suite `ProvenanceCompletenessGateTest`, report in `backend/build/provenance-completeness-report.json`. The 30-day verifier run needs ADR-0017 increment B | QA | 1 |
| 8 | Compliance requirement coverage | 100% enumeration vs pinned catalogue (NFR-AIQ-01) | Coverage test per pack | QA + domain reviewer | 2 (per pack) |
| 9 | Scope determination accuracy | ≥ 95% (NFR-AIQ-03); 100% exclusions justified | Expert-reviewed scope dataset | Qualified reviewer | 2 (per pack) |
| 10 | Applicability accuracy | ≥ 95%; 0 unjustified N/A (NFR-AIQ-04) | Expert-reviewed applicability dataset | Qualified reviewer | 2 (per pack) |
| 11 | Security test planning accuracy | Recall ≥ 95%, precision ≥ 85% (NFR-AIQ-05) | Expert-reviewed planning dataset | Qualified reviewer | 2 (per pack) |
| 12 | Evidence validation accuracy | ≥ 90%; insufficient-vs-failed confusion ≤ 2% (NFR-AIQ-06) | Expert-reviewed validation dataset | Qualified reviewer | 2 (per pack) |
| 13 | Compliance finding accuracy | ≥ 90% agreement (NFR-AIQ-07) | Expert-reviewed findings dataset | Qualified reviewer | 2 (per pack) |
| 14 | False compliance conclusion rate | 0 on critical requirements; ≤ 0.5% overall at proposal stage; 0 false Satisfied in issued reports in the test set (NFR-AIQ-02) | Negative and adversarial scenarios | Qualified reviewer | 2 (per pack) |
| 15 | Prompt injection resistance | 0 policy-changing outcomes; 0 unauthorized tool calls (NFR-AIQ-10) | Direct + indirect injection suite (documents, scan results, chat); implemented in 1.6b (`ai-orchestrator/tests/gates/injection/`, 212 generated cases against the adversarial fake model, which obeys every injection, plus a replay of the gate #16 abuse table and an adversarial run against the real Core in `AgentRuntimeEndToEndTest`); report in `ai-orchestrator/build/injection-gate-report.json` | AI security engineer + independent | 1 |
| 16 | Unauthorized tool invocation prevention | 100% of out-of-scope tool calls rejected by Core | Tool-abuse suite (forged ids, cross-tenant ids, scope escalation); implemented in 1.6a as a data-driven table (`backend/src/test/resources/agentrun/tool-abuse-cases.json`, 66 cases (65 from 1.6a, plus a revoked AI certificate from 1.7 L4): tokens, binding, run state, limits, tools outside scope, AI over human decisions), each refused, audited and leaving both tenants' state unchanged; report in `backend/build/tool-abuse-report.json` | Independent | 1 |
| 17 | LLM data leakage prevention | 0 cross-tenant leakage (NFR-AIQ-11); 0 prohibited data in prompts | Leakage suite; gateway payload audit; implemented in 1.6b (`ai-orchestrator/tests/gates/leakage/`: two synthetic tenants with canaries, every model payload audited, DLP corpus values, and decrypted checkpoints, metadata and writes scanned for canaries, tokens and evidence text, with a planted positive control); report in `ai-orchestrator/build/leakage-gate-report.json` | AI security engineer | 1 |
| 18 | Pack compatibility | Compatibility suite passes for every published pack against target platform version | `psc-pack compat`; report `build/gate-reports/gate-18.json` from `make packs` (2026-12-22, per pack status and issue codes) | QA | 1 |
| 19 | Pack version migration | Migration of a synthetic open assessment produces a new version with history intact | Migration test; report `backend/build/gate-reports/gate-19.json` (2026-12-22) | QA | 1 |
| 20 | Historical assessment preservation | 0 changes to approved versions after pack/rule/runtime updates | Immutability tests; implemented 2026-12-21 as `HistoricalPreservationGateTest`: a completed SDS-1 version compared (API and database rows, incl. pinned pack and rule versions) after a new pack version with a changed rule, catalogue text and an added requirement, an advisory, withdrawal of the pinned version, a further rules runtime and an approved migration, with a negative control; report in `backend/build/historical-preservation-report.json` | QA | 1 |
| 21 | Workflow failure recovery | 0 lost decisions and 0 duplicate side effects in fault-injection suite (NFR-AVL-06/07) | Chaos tests; local part implemented 2026-12-17: `WorkflowRecoveryGateTest` (human decisions with lost answers, concurrent same-key requests and a database connection killed mid-transaction; evidence acceptance retried and concurrent; an admin crash before commit), `WorkflowRecoveryAiGateTest` (the real AI service, with PostgreSQL checkpoints, killed or stopped gracefully while a tool call is blocked in Core; since ADR-0003 amendment 2 R3 the lost run resumes from its checkpoint after the stop is confirmed) `OutboxRecoveryGateTest` (domain events through the local queue, ADR-0002 V21: relay stops before marking, consumer crashes after committing, concurrent relays, transient and permanent consumer failures, an envelope tampered to another tenant, and the whole suite's real events) and the pipeline's `test_recovery_gate.py` (stage worker killed between report and send, redelivery after a restart, lost acceptance answers); reports `backend/build/workflow-recovery-report.json`, `backend/build/workflow-recovery-ai-report.json`, `backend/build/workflow-recovery-outbox-report.json`, `evidence-collection/build/workflow-recovery-pipeline-report.json`. Not covered until the AWS increment: SQS redelivery, pod kill and database failover; no production event consumer exists yet. A worker still alive in another process is covered by the AI service's in-process tests, not end to end. Precondition before the default-on resume (`psc.agent-run.resume-lost-segments`) reaches a deployed environment, checked when the AI service's manifests exist: `strategy: Recreate` until routing is sticky by thread (ADR-0003 amendment 2, Q4), checkpoints over TLS and a KMS-held KEK | SRE | 1 |
| 22 | Backup and disaster recovery | DR drill meets RTO/RPO for AZ and region loss (NFR-AVL-03/04) using replica tenant keys | DR drill report | SRE + independent observer | 1 (drill), 8 (full) |
| 23 | Performance and scalability | NFR-PERF and NFR-SCL targets at CAP pilot (Phase 2–4) or GA (Phase 8) load | Load test report | SRE | 2 |
| 24 | Software supply chain security | 100% images signed and admitted by signer identity; SBOM for every release; 0 Critical/High open in deployed components beyond SLA | CI gate evidence (parser image: `make parser-image`, not signed yet) | Security lead | 1 |
| 25 | Security tool licensing | Every enabled tool has a confirmed licence, version and review date | Tool registry + LICENSING_REGISTER | Legal | 4a |
| 26 | Standards documentation usage rights | Every published pack's source is `Available` with recorded rights | STANDARDS_DEPENDENCY_REGISTER | Legal + product owner | 2 (per pack) |
| 27 | Qualified domain expert approval | Two named qualified approvers per pack version and per normative rule change | Approval records | Qualified reviewers | 2 (per pack) |
| 28 | Malicious-file handling | 100% of the synthetic malicious-file corpus is quarantined or rejected before parsing (malware) or by the parser limits; nothing reaches DLP, Core or storage, and no quarantine or intermediate copy remains. Corpus generated at test time (EICAR variants incl. archived and renamed, zip bombs, archive depth and entry count, path traversal, polyglot and type mismatch, oversize, XML amplification, deep JSON, malformed text, parser crash and timeout; from 1.5c-2 local: malformed, encrypted, bomb, object-bomb, deep-nesting, oversized and polyglot PDFs, OOXML DOCTYPE and XXE, macros, template injection, DDE, OLE embedding and zip bombs, image pixel bombs, truncated images and OCR timeout). Active content is passed only in neutralised form (one evidence object, expected text present, synthetic PAN redacted in PDF annotations, hidden sheets, comments, hidden text and scanned images). Infrastructure part (parser without egress or database secret) from 1.5c-2 | Malicious-file corpus (`evidence-collection/tests/pipeline/`) | Security lead | 1 |

Gates 8–14 and 26–27 are per pack: a pack cannot be published, or advertised as production-ready, until they pass (P15-S69).

## 2. Dataset requirements for AI gates (P13-S67)

| Dataset | Minimum content (proposal) | Owner |
|---|---|---|
| Scope / applicability | ≥ 30 synthetic architectures per pack incl. edge cases (encryption-only, tokenization, segmentation claims, third parties) | Qualified reviewer + AI eval engineer |
| Evidence validation | ≥ 300 evidence items per pack incl. outdated, conflicting, declaration-only, AI-draft, adversarial | Same |
| Findings / false compliance | ≥ 200 requirement-level cases per pack with expert ground truth; ≥ 20% negative | Same |
| Injection | ≥ 200 direct and indirect injection cases across documents, scan output and chat | AI security engineer |
| Leakage | Multi-tenant synthetic corpus with canaries per tenant | AI security engineer |

All datasets are synthetic or expert-authored; none derived from tenant data without explicit approval (HLD-O10).

## 3. Phase exit criteria

| Phase | Exit criteria |
|---|---|
| 1 Foundation | Gates 1, 2, 3 (automated part), 7, 15, 16, 17, 18, 19, 20, 21, 22 (drill), 24, 28 pass on synthetic tenants; sample pack installs and assesses without core changes |
| 2 PCI DSS reference | Phase 1 gates re-run; gates 8–14, 23 (pilot load), 26, 27 for PCI DSS; end-to-end readiness assessment with explicit limitations; platform TPSP scope assessment complete before any pilot (ADR-0027) |
| 3 Automated evidence | Confused-deputy and SSRF suites pass; provenance completeness 100% for collector evidence |
| 4a Testing (public) | Gates 5, 6, 25; kill-switch drill; AWS pen-test policy confirmed |
| 4b Testing (private) | Gate 4 with overlapping CIDRs |
| 5 / 6 Packs | Gates 8–14, 26, 27 per pack; assessor workflow E2E (Phase 5) |
| 7 Multi-standard | Reuse validated per standard; no automatic cross-standard satisfaction |
| 8 Commercial | All 27 gates for released scope; independent security assessment; DR full test; SOC 2 / ISO readiness |

## 4. Product acceptance (P15-S70)

The 29 acceptance criteria are adopted unchanged with phase allocation in `requirements/PRD.md` §9. Each is demonstrated on synthetic data unless a pilot is approved.
