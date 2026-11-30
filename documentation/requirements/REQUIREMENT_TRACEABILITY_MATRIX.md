# Requirement Traceability Matrix — summary

| Field | Value |
|---|---|
| Status | **DRAFT — pending Checkpoint B** |
| Version | 0.1 · 2026-11-30 |
| Full matrix | `REQUIREMENT_TRACEABILITY_MATRIX.csv` (one row per requirement statement, all §73 columns) |
| Generator | `tools/requirements/build_rtm.py` (re-run after any baseline or design change) |
| Coverage | 2490 of 2490 inventory statements (v1.2); 0 missing, 0 duplicates, 0 empty cells |

Mapping is at section level (statement level for §5 packs, §8 future options and §68 phases). Row-level refinement happens as each phase is planned in detail. Columns: requirement id and description, category, priority, architecture component, responsible module, compliance pack, API or workflow, data model, security controls, milestone, test cases, acceptance criteria, implementation status, external dependencies, human approval, classification (§73 buckets), source section.

## 1. By §73 classification

| Classification | Statements |
|---|---|
| Mandatory architecture foundation | 1365 |
| PCI DSS MVP | 475 |
| Initial commercial release | 456 |
| Additional Compliance Standard Packs | 91 |
| Advanced enterprise capabilities | 58 |
| Future extensions | 45 |

## 2. By implementation status

| Status | Statements |
|---|---|
| Designed (Phase 0 draft) | 2339 |
| Blocked (B-01) — source material and usage rights required | 106 |
| Deferred — extensibility only | 36 |
| Deferred — interface preserved, not built | 9 |

## 3. By compliance pack

| Pack | Statements |
|---|---|
| Common (all packs) | 2384 |
| PCI DSS | 27 |
| PCI MPoC | 24 |
| PCI Secure SLC | 21 |
| PCI PIN | 19 |
| PCI Secure Software | 15 |

## 4. Items needing explicit approval (§73: deferred, blocked or alternative)

| Group | Count | Reason | Approval needed |
|---|---|---|---|
| Blocked pack content (§5.1–5.5) | 106 | Licensed PCI SSC sources and usage rights not confirmed (B-01) | Product owner confirms licence; qualified reviewers (B-02) |
| Deferred future standards (§6) | 36 | Extensibility only; not in programme scope | Product owner |
| Deferred future deployment options (§8) | 9 | Interfaces preserved, not built (C-03, D-8, D-10) | Product owner |
| Out of scope (SD-01) | 0 in v1.2 | TSP and 3DS Core removed from the baseline (SD-02); v1.1 IDs listed in `REQUIREMENT_ID_MAP_V1.1_TO_V1.2.csv` | Recorded (SD-01, SD-02) |
| Alternative architecture | — | Deviations D-1…D-11 (ADR-0020) and ADR-0011 | Checkpoint B |

## 5. By milestone (top entries)

| Milestone | Statements |
|---|---|
| Phase 1 | 750 |
| Phase 2 | 331 |
| Phase 0 | 307 |
| Phase 1–2 | 170 |
| Phase 3 | 109 |
| Phase 4a | 84 |
| Phase 5 | 67 |
| Phase 2 (data), 4a | 65 |
| Phase 7 | 58 |
| Phase 2+ per pack | 54 |
| All phases | 52 |
| Post-roadmap | 45 |
