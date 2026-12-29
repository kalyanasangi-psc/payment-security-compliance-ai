# Compliance Standard Pack Framework Specification

| Field | Value |
|---|---|
| Status | **DRAFT — pending approval at Checkpoint B** |
| Version | 0.1 · 2026-11-30 |
| Sources | P02-S05 §5.8, P02-S06, P02-S07, P06-S30…S33, FR-PACK-01…11, FR-RULE-01…06; ADR-0007, ADR-0015, ADR-0025 |
| Schemas | `architecture/schemas/*.schema.json` (JSON Schema 2020-12), validated with Ajv 8.17.1 against 14 valid and 5 invalid synthetic examples |
| Companion | `COMPLIANCE_PACK_SDK.md`, `DATA_MODEL.md`, diagrams D07, D08, D14 |

## 1. Purpose

The framework lets the platform support any compliance standard **without standard-specific code in the common platform** (CLAUDE.md §4). A pack is a signed, versioned bundle of **data** (catalogue, rules, definitions, mappings, templates, datasets). The core reads packs through fixed extension points. Adding a simple standard requires no change to LangGraph workflows, frontend code or the core database schema (FR-PACK-08).

## 2. Pack bundle

| Bundle file | Schema | Content | Required |
|---|---|---|---|
| `manifest.json` | `pack-manifest` | Identity, standard version and dates, source-register link, licensing, contents index, dependencies, compatibility, approvals | Yes |
| `catalogue.json` | `requirement-catalogue` | Requirement hierarchy, testing procedures, critical tags, source references; normative text only if licensed | Yes |
| `rules/*.json` | `rule` | Scope, applicability, evidence, test, validation, sufficiency, freshness, consistency, dependency, approval, remediation rules | Yes (≥ 1) |
| `evidence-definitions.json` | `evidence-definition` | Evidence requirements with 12 attributes, methods, minimum trust level | Yes |
| `test-definitions.json` | `security-test-definition` | Test catalogue entries (25 fields, 7 modes, safety class) | When the standard requires tests |
| `status-mapping.json` | `status-mapping` | Internal → official result terms, only where permitted | Yes |
| `workflow/*.json` | `workflow-extension` | Additional approvals, specialist reviews or required facts at fixed hook points | Optional |
| `ui.json` | `ui-configuration` | Terminology, grouping, dashboard widgets, disclaimers | Optional |
| `reports/*.json` | `report-template` | Report sections, formats, mandatory label, official-template guard | Optional |
| `knowledge/*.json` | `knowledge-document` | Guidance with source, version, date and licence; sections name the requirements they explain. Only with `fullTextPermitted` (ADR-0033 amendment 5) | Optional |
| `discovery.json` | `discovery` | Questions for the `environment.*` and `component.*` facts that scope and applicability rules use, and how to ask for the components | Needed if rules use such facts |
| `cross-standard-mappings.json` | (Phase 7, B-06) | Expert-reviewed mappings to common controls | Optional |
| `datasets/regression/*`, `datasets/ai-eval/*` | (Step 7 test strategy) | Expert-reviewed regression and evaluation sets | Required before publication |

## 3. Guard constraints enforced by schema

These are machine-checked; each has an invalid example that is rejected.

| Constraint | Schema | Proven by |
|---|---|---|
| A pack cannot reference a source that is not `available` in the Standards Dependency Register | pack-manifest | `invalid-manifest-blocked-source.json` |
| If the licence does not permit full text, catalogue entries cannot carry normative text | requirement-catalogue | `invalid-catalogue-fulltext-not-permitted.json` |
| Every evidence-sufficiency rule must state a minimum trust level and required procedure types | rule | `invalid-rule-sufficiency-missing-bar.json` |
| Intrusive tests must require the platform Testing Operations approver | security-test-definition | `invalid-test-intrusive-without-platform-approver.json` |
| `Satisfied` requires applicable status and sufficient evidence; critical `Satisfied` requires a verification record | assessment | `invalid-assessment-satisfied-without-sufficient-evidence.json` |
| Executable extensions must be empty until an ADR enables them | pack-manifest | `maxItems: 0` |
| Approved items need at least two approvers | common `approval` | — |
| Assessable requirements need at least one testing procedure | requirement-catalogue | — |

Constraints that need data outside one document (e.g. rule ids referenced by evidence definitions exist; requirement ids in rules exist in the catalogue; dependencies resolvable) are checked by the **validation CLI** (SDK §4).

## 4. Pack lifecycle

```mermaid
stateDiagram-v2
    [*] --> Draft
    Draft --> Validated: CLI schema + cross-reference + regression pass
    Validated --> InReview: submitted
    InReview --> Draft: changes requested
    InReview --> Approved: two distinct qualified approvers
    Approved --> Signed: pack-signing service
    Signed --> Published: registry install + compatibility check
    Published --> Advisory: defect found
    Advisory --> Withdrawn: replacement published or defect confirmed
    Published --> Superseded: newer version published
    Superseded --> Advisory: defect found later
    Withdrawn --> [*]
```

| Rule | Source |
|---|---|
| Content cannot be authored until its source is `Available` with confirmed usage rights | P02-S05 §5.8, FR-PACK-09 |
| AI-drafted rules (`origin: ai_drafted`) stay in review until qualified approvers sign off | P06-S31, FR-RULE-04 |
| Publication needs two distinct approvers (author excluded) and the separate pack-signing key | ADR-0015, FR-PACK-04 |
| Publishing a new version never changes assessments pinned to older versions | P02-S07, FR-PACK-11 |
| An **Advisory** flags every pinned assessment and report, blocks new completions on that version and creates reviewer tasks | ADR-0025, FR-PACK-10 |
| Moving an open assessment to another pack version is a human-approved migration that creates a new assessment version | ADR-0025 |
| Unvalidated packs are never advertised as production-ready | P14-S68 |

**Implementation note (increment 1.4, ADR-0033 §6).** Draft, Validated, InReview, Approved and Signed are *authoring* states held in the manifest approval block and checked by `psc-pack`; the registry records only the *installed* states `published`, `advisory`, `superseded` and `withdrawn` (as in the OpenAPI `PackSummary`). Installing a newer version supersedes the published one; withdrawal requires a prior advisory; withdrawn versions can never be pinned.

## 5. Version pinning

Each assessment version pins: pack versions, **rules runtime** (CEL extension-function library + fact-resolver schema), knowledge version, workflow version, prompt-set version, model configuration and DLP recogniser version (`assessment` schema `pins`). Every rule evaluation logs the rule version and the rules-runtime version (FR-RULE-05/06).

## 6. Rules

- **Language:** CEL expressions or decision tables (data), evaluated by the Java rules runtime (ADR-0007). No I/O, no network, bounded evaluation.
- **Mandatory metadata:** the 17 fields of P06-S31 are required by the `rule` schema.
- **Inputs:** typed facts (`inputFacts`), resolved by the fact resolver from the architecture model, customer facts and evidence facts. Missing facts make a rule *not evaluable*, never `not_applicable` (FR-APPL-03).
- **Outcomes:** `pass`, `fail`, `applicable`, `not_applicable`, `in_scope`, `out_of_scope`, `investigate`, `sufficient`, `insufficient`, `review`. Rule outcomes are **proposals to Core's transition service**, which applies compliance guardrails before writing (ADR-0025).
- **Regression cases** are mandatory per rule and run in CI on any pack or rules-runtime change.

## 7. Catalogue and licensing modes

| Mode | Manifest licensing | Catalogue content | Citation basis (HLD-O8) |
|---|---|---|---|
| Licensed full text | `usageRights: licensed_commercial_use`, `fullTextPermitted: true` | Normative text + source refs | Authoritative text in knowledge store |
| Reference-only fallback | `usageRights: reference_ids_only`, `fullTextPermitted: false` | Requirement ids, short titles, source refs, **expert-approved paraphrase** | Requirement id + source ref; paraphrase labelled as platform guidance, not normative text |

Which mode applies to each PCI pack depends on B-01.

## 8. Initial packs

| Pack | Phase | Status |
|---|---|---|
| PCI DSS (reference) | 2 | Skeleton only — `compliance-packs/pci-dss/README.md`; content **BLOCKED** (B-01) |
| PCI MPoC, Secure Software, Secure SLC | 5 | Not started; BLOCKED (B-01) |
| PCI PIN | 6 | Not started; BLOCKED (B-01) |
| Synthetic Demo Standard (SDS-1) | 1 | Test-only sample in `schemas/examples/` |

## 9. Open items

| ID | Item |
|---|---|
| PF-O1 | Discovery: done with M4 (`discovery.schema.json`). Cross-standard mapping schemas: Phase 7 (B-06) |
| PF-O2 | Dataset formats for regression and AI evaluation — Step 7 test strategy |
| PF-O3 | CEL sufficiency on real rules — validated once licensed sources exist (HLD-O5) |
