# Compliance Pack SDK Specification

| Field | Value |
|---|---|
| Status | **DRAFT — pending approval at Checkpoint B** |
| Version | 0.1 · 2026-11-30 |
| Sources | P02-S07 §7.3, U-05, FR-PACK-06…08, ADR-0007, ADR-0015, ADR-0025 |
| Companion | `COMPLIANCE_PACK_FRAMEWORK.md`, diagram D08 |

## 1. Deliverables (P02-S07 §7.3)

| Deliverable | Form | Status |
|---|---|---|
| Pack manifest schema | `schemas/pack-manifest.schema.json` | Draft, validated |
| Requirement schema | `schemas/requirement-catalogue.schema.json` | Draft, validated |
| Declarative rule schema | `schemas/rule.schema.json` | Draft, validated |
| Evidence requirement schema | `schemas/evidence-definition.schema.json` | Draft, validated |
| Security testing requirement schema | `schemas/security-test-definition.schema.json` | Draft, validated |
| Workflow extension schema | `schemas/workflow-extension.schema.json` | Draft, validated |
| UI configuration schema | `schemas/ui-configuration.schema.json` | Draft, validated |
| Report template schema | `schemas/report-template.schema.json` | Draft, validated |
| Sample pack | `schemas/examples/sample-*.json` (synthetic SDS-1) | Draft |
| Reference implementation | PCI DSS pack (Phase 2) | BLOCKED (B-01) |
| Developer documentation | This document + framework spec; full guide in Phase 1 | Outline |
| Pack validation CLI | `psc-pack` (Phase 1) | Specified below |
| Compatibility test suite | Phase 1 | Specified below |
| Pack regression test harness | Phase 1 | Specified below |
| Pack signing and publication workflow | Pack-signing service (ADR-0015) | Specified in framework §4 |

## 2. Provider interfaces → pack artefacts

The 16 SDK providers of P02-S07 are satisfied **declaratively** in the initial product (U-05). Each provider is a platform extension point that reads pack data.

| Provider (P02-S07) | Pack artefact | Platform consumer (module) |
|---|---|---|
| Standard Metadata | `manifest.standard` | pack-registry |
| Requirement Catalogue | `catalogue.json` | coverage, compliance-intelligence |
| Knowledge | `knowledge/*.json` | retrieval |
| Discovery | `discovery.json` | discovery module; Discovery graph via Core tools |
| Scope | `rules/` type `scope`, `manifest.contents.scopeCategories` | compliance-intelligence |
| Applicability | `rules/` type `applicability` | compliance-intelligence |
| Evidence Requirement | `evidence-definitions.json`, `rules/` type `evidence_requirement` | evidence-planning |
| Evidence Collection Mapping | `evidence-definitions.json → collectorMappings`; for the result of a security test: provider `security_test`, capability = the test's id, answers from `atLeast.<severity>` (how many findings of at least that severity) | connections, collectors, testing |
| Security Test Planning | `test-definitions.json`, `rules/` type `test_requirement` | test-planning |
| Technical Validation | `rules/` type `configuration_validation` | validation |
| Deterministic Rule | all `rules/` | rules-runtime |
| Workflow Extension | `workflow/*.json` | assessment-lifecycle |
| UI Extension | `ui.json` | portal (data only) |
| Reporting | `reports/*.json`, `status-mapping.json` | reporting |
| Assessor Approval | `rules/` type `assessment_approval`, `assessorApprovalRequirements` | review-approval |
| Cross-Standard Mapping | `cross-standard-mappings.json` (Phase 7) | common-controls |
| Migration | `manifest.migrationFrom` + migration notes | pack-registry |

**Scope categories** (`manifest.contents.scopeCategories`) are the kinds of components that people choose from. `inScope` says which decision a category goes with: `no` only with "out", everything else only with "in". `defaultFor` (`in` or `out`, optional, platform interface 1.1) names the category that a proposal of the AI gets. Without it the AI gets the only category with `yes` or `no`; if there are several, or none, a person decides. The validation CLI refuses a category listed twice, two with the same name, an English name that is not made of plain printable characters with single spaces, `defaultFor` in a pack that also claims platform interface 1.0, two defaults for one decision and a default that its category does not allow (`SCOPE_CATEGORY`). A category never justifies an exclusion.

**Collector mappings** say which collected value answers which question of the same evidence definition: `answers[]` with the `fact` and either the field to take or `every` (all entries of a list whose name contains one of the words must have ended with one of the `passed` values; if a list has no entry that fits, nothing is suggested). The field is optional, so older packs stay valid. The validation CLI checks that the fact is asked, the types fit and the provider is an accepted source. `acceptableSources` is enforced: Core offers and records answers only for evidence from these sources, and `manual_export` means an uploaded file.

**Report templates** choose the sections, their order, titles and formats; the content comes from Core. `dataSource` is one of `gap_summary`, `management_summary`, `results`, `findings`, `measures`, `applicability`, `scope`, `evidence`, `tests`. Offered now: the types `compliance_gap_assessment`, `remediation_plan`, `requirement_applicability_matrix`, `scope_assessment`, `security_test_requirement` and `executive_management`, as `pdf`, `xlsx` and `json`; `docx` is ignored before M9. Without a template the platform uses its standard one. A template marked official is not used yet (FR-REP-05). The label in a template never raises the label of a report.

**Executable extensions** (code in packs) are designed but disabled: `executableExtensions` must be empty. Enabling them requires an ADR, a signed package, a sandbox without network or evidence access, and typed inputs only (FR-PACK-07).

## 3. Authoring workflow

1. Confirm the source is `Available` in the Standards Dependency Register with usage rights recorded.
2. Scaffold: `psc-pack init --standard <id> --version <v>`.
3. Author catalogue, rules, definitions and templates as JSON (YAML accepted and normalised).
4. Run `psc-pack validate` and `psc-pack test` locally and in CI.
5. Submit for review; two qualified approvers (author excluded) approve the exact bundle digest. Authors and approvers are named as principals: `email:<lower-case address>` or `workforce:<workforce IdP subject>`, one principal per person (ADR-0033 amendment 1). Operators who install or withdraw the pack may not be one of them, and need a verified e-mail when the pack names e-mail principals.
6. The pack-signing service signs; the registry installs and checks compatibility.
7. Publish to selected environments; entitle tenants.

## 4. Validation CLI (`psc-pack`)

| Command | Checks |
|---|---|
| `validate` | JSON Schema 2020-12 validation of every file; cross-references: rule `requirementIds` and `testingProcedureRefs` exist in the catalogue; `requiredEvidence` ids exist; evidence definitions reference existing requirements and procedures; each of their `questions` (optional: what a person answers after reading the evidence, ADR-0025 amendment 2) needs a `factKey`, is unique and is an input of an `evidence_sufficiency` rule; test definitions reference existing requirements and tools in the registry; status mapping covers only permitted statuses; every assessable requirement has ≥ 1 applicability rule and ≥ 1 sufficiency rule; every `critical` requirement has a sufficiency rule with `minTrustLevel` ≥ T3 |
| `lint` | CEL compiles against the declared rules-runtime range; decision tables complete for declared hit policy; no unused facts; no `not_applicable` outcome reachable from a missing fact |
| `test` | Runs every rule's `regressionCases` and the pack regression dataset against the rules runtime |
| `compat` | Compatibility suite against the target platform API and rules-runtime versions; dependency resolution |
| `diff` | Requirement, rule, procedure and evidence changes between two pack versions (feeds FR-KNOW-05 impact reports) |
| `bundle` | Produces the canonical bundle and its SHA-256 digest for approval and signing |
| `controls` | A control library (`compliance-packs/common-controls/`, schema `control-library.schema.json`): every requirement exists in the packs of the named versions, two approvers who are not the author; prints the SHA-256 for `install-controls` (ADR-0035) |

Exit codes: 0 pass, 1 validation failure, 2 environment error. Machine-readable report in JSON for CI.

## 5. Compatibility and regression

- **Compatibility suite:** installs the pack into an ephemeral platform instance with synthetic tenants, runs enumeration, applicability, planning and report generation end-to-end, and asserts no core schema or workflow change was needed (FR-PACK-08).
- **Regression harness:** expert-reviewed scenarios (architecture + facts + evidence → expected scope, applicability, sufficiency and findings), including negative, ambiguous, contradictory and adversarial cases (P13-S67). Results feed NFRS §8 metrics.

## 6. Versioning

- Pack versions use semantic versioning: **major** = requirement set or normative logic change; **minor** = new rules, evidence or tests without changing existing outcomes; **patch** = metadata, labels, templates.
- Any change to rule outcomes for existing regression cases is at least **minor** and requires re-approval.
- Rules-runtime compatibility is declared per pack (`compatibility.rulesRuntime`).
