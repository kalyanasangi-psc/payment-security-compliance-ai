# JSON Schemas (draft 2020-12)

| Status | DRAFT v0.1 — pending Checkpoint B. Base URI `https://schemas.example.invalid/psc/v1/` (placeholder, `.invalid` is reserved). |
|---|---|

| Schema | Purpose | Source |
|---|---|---|
| `common.schema.json` | Shared types: ids, versions, source refs, approvals (≥ 2 approvers), fact labels, trust levels, procedure types | — |
| `pack-manifest.schema.json` | Pack identity, standard, source register (must be `available`), licensing, contents, compatibility; executable extensions forced empty | P02-S07 |
| `requirement-catalogue.schema.json` | Requirement hierarchy and testing procedures; normative text forbidden when not licensed | P02-S07, P04-S15 |
| `rule.schema.json` | 11 rule types, 17 mandatory fields, CEL or decision table; sufficiency bar required for sufficiency rules | P06-S31, ADR-0007, ADR-0025 |
| `evidence-definition.schema.json` | Evidence requirements (12 attributes, 7 methods, min trust level) | P04-S17 |
| `discovery.schema.json` | Questions for customer facts about the environment and its components (M4) | FR-DISC-01 |
| `security-test-definition.schema.json` | Test catalogue (25 fields, 7 modes); intrusive tests require platform approver | P08-S40, ADR-0022 |
| `workflow-extension.schema.json` | Declarative extensions at fixed hook points; cannot remove gates | P05-S26 |
| `ui-configuration.schema.json` | Data-only UI configuration | P02-S07 |
| `report-template.schema.json` | 20 report types, mandatory label, official-template guard | P11-S57, C-09 |
| `status-mapping.schema.json` | Internal → official terms | P06-S33 |
| `dlp-ruleset.schema.json` | Versioned DLP recogniser set shared by the evidence service and Core log scrubbing; 13 categories, redact/reject actions, bounded patterns | ADR-0010 amendment 1 |
| `customer-architecture.schema.json` | Architecture version with labelled, sourced facts | P04-S13 |
| `assessment.schema.json` | Assessment version, pins, lifecycle, seven status dimensions, Satisfied guards | P06-S33, ADR-0025 |
| `evidence-record.schema.json` | Evidence version with 23 provenance fields, trust level, pipeline and DLP outcome | P04-S21, ADR-0010 |
| `common-event.schema.json` | Domain events (ids only), idempotency, ordering key | P11-S58, ADR-0002 |

## Validation (2026-11-30)

Validated in the in-app browser with **Ajv 8.17.1 (Ajv2020)**, `strict: true` except the `strictRequired` lint (which rejects valid conditional `required` clauses):

- 14/14 schemas pass meta-schema validation and compile.
- 14/14 synthetic valid examples pass; 5/5 invalid examples are rejected by the intended constraint (`examples/index.json`).

Formats `uuid`, `date`, `date-time` were checked with regex validators. The validation harness was a temporary page; a repeatable CLI (`psc-pack validate`) is specified in `COMPLIANCE_PACK_SDK.md` for Phase 1.
