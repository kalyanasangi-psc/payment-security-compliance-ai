# Implementation Status

| Field | Value |
|---|---|
| Current phase | **Phase 0 complete → Phase 1 (Core Platform Foundation) authorised.** Phase 2 needs B-01/B-02; synthetic data only (CLAUDE.md §6). |
| Architecture approval | **Granted 2026-11-30** by the product owner (Checkpoint B; `planning/APPROVAL_DECISIONS.md`) |
| Last updated | 2026-11-30 |

## Phase 0 progress

| Step | Deliverable | Status |
|---|---|---|
| 0 | Documentation folders, `.gitignore`, this tracker | Done. Git initialised 2026-11-30 on branch `main` (no commits yet). All files under `knowledge-base/authoritative/` except README files are git-ignored. |
| 1 | Requirement ID baseline: `requirements/REQUIREMENT_INVENTORY.csv` (v1.2: 2,490 statements; v1.1 IDs mapped in `REQUIREMENT_ID_MAP_V1.1_TO_V1.2.csv`; script `tools/requirements/build_inventory.pl`) | Done (draft) |
| 2 | Requirements review, standards register, licensing register, technology evaluation (`review/`) | Done. **Checkpoint A passed 2026-11-30** (all proposals accepted; open items are blockers below). |
| 3 | PRD, FRS, NFRS (`requirements/PRD.md`, `FRS.md` 189 FRs, `NFRS.md` 77 NFRs (v0.2)) | Done (draft, pending Checkpoint B). All cited section codes verified against the inventory. Sections not cited (P03-S09, P12-S59, P13, P16, P18) are covered by Steps 4–7. |
| 4 | HLD, ADRs, 26 Mermaid diagrams (`architecture/HLD.md`, `decisions/ADR-0001…0027`, `architecture/diagrams/D01…D26`) | Done (draft, pending Checkpoint B). All 26 diagrams parsed and rendered with mermaid 10.9.1 in the in-app browser (1 syntax fix in D11). All FR/NFR/ADR/section references resolve. Open: ADR-0006 embedding model, ADR-0014 IaC licence; ADR-0011 is a deviation needing approval.  **Independent review 2026-11-30: 37 findings (2 Critical, 13 High) all resolved in design — HLD v0.2, ADR-0001…0027, FRS v0.2 (189 FRs), NFRS v0.2 (77 NFRs), diagrams rev 2 re-rendered 26/26. See `review/ARCHITECTURE_REVIEW.md`.** |
| 5 | Pack framework/SDK spec, JSON Schemas, data model/ERD (`architecture/COMPLIANCE_PACK_FRAMEWORK.md`, `COMPLIANCE_PACK_SDK.md`, `DATA_MODEL.md`, `architecture/schemas/` 14 schemas + 19 examples, `compliance-packs/pci-dss/README.md` skeleton) | Done (draft, pending Checkpoint B). Schemas validated with Ajv 8.17.1: 14/14 meta-valid and compiling; 14/14 valid examples pass, 5/5 invalid rejected. 5 new Mermaid diagrams render. PCI DSS content BLOCKED (B-01). |
| 6 | LLD, OpenAPI skeleton, internal tool contracts, security architecture, threat model (`architecture/LLD.md`, `api/openapi-core.yaml` 58 operations, `api/agent-tools.json` + `INTERNAL_TOOL_CONTRACTS.md` 41 tools, `SECURITY_ARCHITECTURE.md`, `THREAT_MODEL.md` 50 threats) | Done (draft, pending independent security review and Checkpoint B). OpenAPI valid against OAS 3.1 meta-schema (Ajv; `$dynamicRef` neutralised, schema objects compiled strictly: 127/127); 222 refs resolve; no tenant parameters; 82 tool schemas compile; all 28 P12-S60 tools covered. |
| 7 | RTM, roadmap, estimates, risk register, release gates, dev subagent specs, approval decisions (`requirements/REQUIREMENT_TRACEABILITY_MATRIX.csv` + `.md` 2,490/2,490 statements; `planning/` ROADMAP, ESTIMATES, RISK_REGISTER, RELEASE_GATES, TEST_STRATEGY, CUSTOMER_RESPONSIBILITY_MATRIX, DEV_SUBAGENTS, APPROVAL_DECISIONS) | Done (draft). **Checkpoint B package ready. Independent security review done 2026-11-30: 27 findings (1 Critical, 8 High) all resolved in design (`review/SECURITY_REVIEW.md`): ADR-0028…0030 added, 10 ADRs revised, OpenAPI v0.2 (74 operations), 44 agent tools, FRS v0.3 (193), threat model v0.2 (58 threats); re-validated; the five verify items confirmed against AWS docs and LangGraph source (ADR revisions applied). Ready for Checkpoint B decisions.** |

## Blockers

| ID | Blocker | Affects | Owner |
|---|---|---|---|
| B-01 | Licensed PCI SSC standards and testing procedures not available | All pack catalogues and rules (framework work is not blocked) | TBD |
| B-02 | No named qualified domain reviewers (QSA/QPA etc.) | Rule/pack approval, Phase 2 release | TBD |
| B-03 | Launch region and data-residency stance undecided | HLD, LLM gateway, cost estimates | TBD |
| B-05 | Owner of legal templates for testing authorization / rules of engagement not named (M-03) | Phase 4 security testing | TBD |
| B-06 | Common Control Library source undecided: in-house vs licensed framework (A-11) | Cross-standard reuse design, cost | TBD |

## Scope

In-scope packs: PCI DSS (reference), MPoC, PIN, Secure SLC, Secure Software. **PCI TSP and PCI 3DS Core are out of scope** (SD-01, 2026-11-30; `review/SCOPE_DECISIONS.md`).

## Decisions recorded

| ID | Decision | Date |
|---|---|---|
| SD-01 | Exclude PCI TSP and PCI 3DS Core packs | 2026-11-30 |
| SD-02 | Master requirements revised to v1.2 (TSP/3DS removed); v1.1 retained | 2026-11-30 |
| CP-A | Checkpoint A: all review proposals accepted (C, M, A, U items; ID scheme) | 2026-11-30 |
| CP-B | Checkpoint B: architecture, contracts, security design, RTM, roadmap, estimates, gates and policy defaults PD-01…PD-06 approved; PD-07 (TSP/3DS) unchanged as deferred | 2026-11-30 |

## Open decisions

See `review/REQUIREMENTS_REVIEW.md` §7 (outcomes) and blockers B-01, B-02, B-03, B-05, B-06. `CLAUDE.md` §4/§12 updated for SD-01 on 2026-11-30 (owner approved).

## Resolved blockers

| ID | Blocker | Resolution |
|---|---|---|
| B-04 | Xcode Command Line Tools not installed | Installed 2026-11-30 (CLT for Xcode 26.6; git 2.50.1, Python 3.9.6). Git repository initialised. |

## Phase 1 — Core Platform Foundation (authorised 2026-11-30)

Development setup created: `.claude/agents/` (10), `.claude/rules/` (7), `.claude/skills/` (6), `.claude/settings.json` (denies access to licensed standards and edits to the requirements baseline).

Proposed increments (each planned in Plan Mode, small reviewable changes, security review for sensitive paths):

| # | Increment | Exit evidence |
|---|---|---|
| 1.1 | Repository scaffolding per HLD §5; build tooling (Gradle, uv/pytest, Vite); CI skeleton with secret scan, SAST, SCA, SBOM; Gitleaks and `.claude` hooks | Green CI on an empty skeleton |
| 1.2 | Core: tenancy, memberships, BFF sessions (ADR-0028), tenant context + FORCE RLS, audit insert path | Isolation and session suites pass |
| 1.3 | Core: assessment lifecycle, transition service with guards G1–G15, review queue | Guard test suite passes |
| 1.4 | Pack registry, schemas, `psc-pack` CLI, sample SDS-1 pack, rules runtime (CEL pilot) | Sample pack installs and assesses with no core change |
| 1.5 | Evidence pipeline: quarantine, scanner, microVM parser, DLP service | Malicious-file and DLP corpora pass |
| 1.6 | AI service: LangGraph runtime, gateway (Bedrock, fake LLM locally), Core tool API, output sinks | Injection and tool-abuse suites pass on synthetic data |
| 1.7 | Infrastructure: one cell in dev (IaC), KMS policies, DR drill | Gate #22 drill report |

Pre-requisites still open: B-03 launch geography (needed for 1.7), ADR-0014 IaC licence (needed for 1.7), Docker Desktop for local development, AWS dev account approval (cost, CLAUDE.md §10).

### Increment 1.1 — Repository scaffolding, toolchain and CI gates: **Done (2026-11-30)**

| Item | Result |
|---|---|
| Toolchain (Homebrew) | Temurin 25.0.5.1, Gradle 9.9.3, Node 26.13.1, uv 0.13.10 (Python 3.13.18), Gitleaks 8.30.1, Semgrep 1.187.0, Trivy 0.76.2, Syft 1.57.2, Colima 0.10.3, Docker CLI 29.10.1 |
| Versions | ADR-0031 approved; Spring Boot 4.2.0; TypeScript 6.0.3 and ArchUnit (no Modulith milestone) — see ADR-0031 notes |
| Skeletons | `backend/` (fail-closed security baseline, 5 module boundaries, dependency locking, CycloneDX), `ai-orchestrator/`, `evidence-collection/`, `frontend/` |
| Gates | `Makefile` + `Jenkinsfile`: lint, test, secrets, SAST (self-authored Semgrep rules), SCA incl. dev deps, licence gate (690 packages across Java/Python/npm), SBOM, Mermaid check |
| Hooks | `.githooks/pre-commit` (Gitleaks, licensed-path block); Claude PostToolUse Mermaid check |

**Commands run and results:** `make bootstrap && make ci` → exit 0. Tests: backend 6/6 (context, 3 security-baseline, 2 ArchUnit rules); ai-orchestrator 1 passed + 1 declared skip (pending 1.6); evidence-collection 1/1; frontend 1/1. Gitleaks: no leaks (history + tree). Semgrep: 0 findings. Trivy: 0 HIGH/CRITICAL in 5 lockfiles (incl. `backend/gradle.lockfile`). Licence gate: 690 packages, 0 disallowed, weak-copyleft notices listed (logback, jakarta.annotation, lightningcss, pathspec, test/build tools). Mermaid: 42/42.

**Negative checks (each gate fails on bad input):** Gitleaks on a synthetic token → exit 1; Semgrep on `shell=True` → exit 1; broken Mermaid block → exit 1; pre-commit hook with a staged synthetic token → exit 1; ArchUnit with an injected cross-module `internal` access → test failure.

**Not run:** pre-commit block of a licensed path (the sandbox denies writing into `knowledge-base/authoritative/`; run manually if needed); Jenkins server execution (no server yet); container-based tests (none yet; Colima installed, not started).

**Open:** licence policy's weak-copyleft category needs legal confirmation; Jenkins server and Git remote; Spring Modulith adoption when 2.2 is GA.
