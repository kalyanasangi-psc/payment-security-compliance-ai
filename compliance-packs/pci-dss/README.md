# PCI DSS Compliance Standard Pack — reference pack (skeleton only)

| Field | Value |
|---|---|
| Status | **BLOCKED — source material required** (Standards Dependency Register: PCI DSS = BLOCKED; blocker B-01) |
| Planned phase | Phase 2 (reference pack) |
| Planning baseline | PCI DSS v4.0.1 — **unverified**; must be confirmed against the official PCI SSC Document Library |
| Licensing mode | Not yet known: licensed full text, or reference-only fallback (COMPLIANCE_PACK_FRAMEWORK §7) |

No requirement, testing procedure, rule or template content may be added here until:

1. Licensed PCI SSC documents are available and their usage rights are recorded (B-01).
2. Qualified reviewers are named for transcription and rule approval (B-02).
3. Architecture approval is recorded at Checkpoint B (CLAUDE.md §12).

Nothing in this folder is normative content, and nothing may be inferred or invented to fill it (CLAUDE.md §4, §5).

## Planned bundle layout

| Path | Schema | Content (when unblocked) |
|---|---|---|
| `manifest.json` | pack-manifest | Standard id/version/dates, source register link, licensing, contents |
| `catalogue.json` | requirement-catalogue | Requirements, sub-requirements, testing procedures, critical tags |
| `discovery.json` | (LLD) | Required customer facts for scoping (CDE, connected-to, security-impacting systems) |
| `rules/scope/*.json` | rule (`scope`) | Scope categories: CDE, connected-to, security-impacting, potentially out of scope, further investigation |
| `rules/applicability/*.json` | rule (`applicability`) | Requirement-level applicability; never N/A from missing facts |
| `rules/sufficiency/*.json` | rule (`evidence_sufficiency`) | Minimum trust level and procedure types per requirement |
| `rules/validation/*.json` | rule (`configuration_validation`, `evidence_freshness`, `cross_evidence_consistency`) | Objective technical checks |
| `evidence-definitions.json` | evidence-definition | Evidence requirements per testing procedure |
| `test-definitions.json` | security-test-definition | Internal/external scans, penetration and segmentation testing — with explicit "does not replace ASV / qualified penetration testing" limitations |
| `status-mapping.json` | status-mapping | Internal → official result terms (only as permitted) |
| `workflow/*.json` | workflow-extension | DSS-specific approvals or specialist reviews |
| `ui.json` | ui-configuration | Terminology, grouping by principal requirement |
| `reports/*.json` | report-template | Readiness reports; official ROC/SAQ/AOC templates only if rights are confirmed (C-09) |
| `datasets/regression/`, `datasets/ai-eval/` | Step 7 | Expert-reviewed, synthetic scenarios |
