# Risk Register

| Field | Value |
|---|---|
| Status | **DRAFT — pending Checkpoint B.** Owners are roles until people are named. |
| Version | 0.1 · 2026-11-30 |
| Sources | REQUIREMENTS_REVIEW §6 (R-01…R-14), THREAT_MODEL §7, ARCHITECTURE_REVIEW, blockers B-01…B-06, ESTIMATES |
| Scale | Likelihood L/M/H; Impact L/M/H/VH; residual after planned mitigation |

## 1. Security and compliance risks

| ID | Risk | L | I | Mitigation (design) | Residual | Owner |
|---|---|---|---|---|---|---|
| RK-01 | Platform is in PCI DSS scope as a TPSP (R-01) | H | H | TPSP scope assessment before first pilot; DLP before persistence; control plane built to PCI DSS (ADR-0027) | M | Security lead |
| RK-02 | Cross-tenant data leakage (R-07) | M | VH | Core-only tenant context, FORCE RLS, partitioned vectors, isolation gates (ADR-0008, ADR-0021) | L | Security lead |
| RK-03 | DLP false negatives store prohibited data (R-06, TM-08) | M | VH | Independent DLP stage, extended recognisers, OCR, seeded corpus gate, incident runbook | M | AI security engineer |
| RK-04 | False "Satisfied" reaches a report (R-05, TM-39) | M | VH | Guarded transitions, trust levels, critical verification, per-requirement acceptance, NFR-AIQ-02 | M | Product + qualified reviewers |
| RK-05 | Indirect prompt injection influences outcomes (R-04, TM-30) | H | H | AI proposes only; guards; injection suite gate | M | AI security engineer |
| RK-06 | Harmful or unauthorized security testing (R-03) | M | VH | Ownership proofs, two-person authorization, signed jobs, per-task SG, kill switch (ADR-0012, ADR-0022) | L | Security lead |
| RK-07 | Confused deputy in AWS collection (R-02) | M | VH | External IDs, account checks, no LLM-supplied ARNs | L | Security lead |
| RK-08 | Model provider data handling / residency (R-10) | M | H | Geography policy, minimisation, provider terms verified (ADR-0004, ADR-0024) | L | Architect |
| RK-09 | Supply-chain compromise (R-14) | M | VH | Signed images, separate pack-signing service, SBOM, pinned plugins (ADR-0015) | L | DevOps |
| RK-10 | Over-claiming certification in UI or marketing (R-13) | M | H | Output vocabulary guard, report labels, marketing review | L | Product |
| RK-11 | Assessor conflict of interest (R-11) | M | H | SoD, independence declarations, verification (FR-ASR-03) | L | Product |

## 2. Dependency and delivery risks

| ID | Risk | L | I | Mitigation | Residual | Owner |
|---|---|---|---|---|---|---|
| RK-12 | PCI SSC usage rights unavailable or restrictive (B-01, R-08) | H | VH | Reference-only fallback mode designed (framework §7); start licence discussion now | **H** until resolved | Product owner |
| RK-13 | No qualified reviewers named (B-02, R-12) | H | VH | Engage QSA/QPA partners before Phase 2; budget reviewer effort | **H** until resolved | Product owner |
| RK-14 | Required Claude models unavailable in a launch geography. Europe first (D-21): EU profiles exist for Opus 5.5 and Sonnet 5.5, not yet 5.6. India: some models. Middle East: none | M | H | Geography-based policy; verify inference profiles before each cell; no global routing by default | M | Architect |
| RK-15 | Scanner licences prohibit SaaS use (R-09) | H | M | Prefer customer-owned scanner integrations; licence gate 25 | M | Legal |
| RK-16 | Terraform BUSL position. **Closed** 2026-12-22: OpenTofu approved (ADR-0014, D-22) | — | — | Code stays compatible with both tools | — | — |
| RK-17 | CEL insufficient for real rules (HLD-O5) | M | M | Pilot 20–30 rules early in Phase 2; Drools fallback | L | Architect |
| RK-18 | Estimates too optimistic (low confidence before prototypes) | M | H | Re-estimate at Phase 1 exit; scope phases by gates, not dates | M | Programme lead |
| RK-19 | Expert-reviewed datasets take longer than engineering | H | H | Start dataset work with reviewers in Phase 1; synthetic scenario generator (M-11) | M | AI eval engineer |
| RK-20 | Key-person dependency on architect/security lead | M | H | Documented ADRs, pairing, independent reviews | M | Programme lead |
| RK-21 | Legal templates for testing authorization late (B-05) | M | M | Start with legal in Phase 2 | L | Legal |
| RK-22 | LLM cost per assessment above plan | M | M | Budgets, caching, deterministic-first design, measured in Phase 2 (NFR-AIQ-13) | L | Architect |
| RK-23 | Bedrock quota limits throughput at peak | M | M | Request quotas from CAP-04 × fan-out; fair share (ADR-0026) | L | SRE |

## 3. Review cadence

Review at every phase exit and after any ADR change, security incident or blocker resolution. Residual-**H** risks (RK-12, RK-13) block Phase 2 completion until resolved.
