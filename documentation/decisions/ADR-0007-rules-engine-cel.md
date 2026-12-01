# ADR-0007 — Normative rules in Java with CEL expressions and decision tables

| Status | Proposed · 2026-11-30 |
|---|---|
| Sources | P03-S11, P06-S31, P02-S07, C-02, U-02, TECHNOLOGY_EVALUATION §4 |

**Context.** Packs must be declarative and signed; rules must be expert-reviewable, versioned and regression-tested; LangGraph (Python) needs rule results.

**Decision.** A Java **rules module** in the Core backend evaluates pack rules written as **CEL expressions** plus **decision tables** (data). Rules reference typed customer facts; a small library of approved extension functions (e.g. CIDR containment, TLS version comparison) is versioned with the platform. LangGraph calls the rules API. Pydantic is used only for schema validation in Python. OPA is not adopted unless an authorization policy need emerges. **Drools remains the fallback** if CEL proves insufficient on 20–30 sample rules once licensed sources exist.

**Alternatives.** Drools DRL/DMN (powerful, but DRL is code in packs); OPA/Rego (second language for experts, sidecar).

**Security.** CEL is non-Turing-complete and sandboxed; no I/O from rules.
**Compliance.** Each rule carries the 17 metadata fields (FR-RULE-03); evaluations logged with inputs (FR-RULE-05).
**Cost.** Open-source (cel-java, Apache-2.0 — verify).
**Scalability.** In-process evaluation; microsecond-scale per rule.
**Requirement impact.** FR-RULE-01…05; resolves C-02.
**Consequences.** Validation pilot required in Phase 2; outcome recorded as an ADR amendment.

**Amendment 1 · 2026-12-01 (increment 1.4, approved with the 1.4 plan).** Phase 1 synthetic pilot; the Phase 2 validation pilot on licensed rules (when B-01 clears) still decides whether CEL suffices.
- **Library:** `dev.cel:cel` 0.15.0 (Apache-2.0, verified from the published POM; transitive Guava, protobuf-java, re2j, ANTLR runtime go through the licence gate). Recorded in LICENSING_REGISTER §7.
- **Placement:** the runtime lives in `compliance-pack-sdk` (one implementation shared by Core and the `psc-pack` CLI); Core's `rulesruntime` module adds evaluation records.
- **Facts:** expressions see one map variable `facts`; its top-level keys are the namespaces `environment`, `component`, `flow`, `evidence`, `assessment`. `inputFacts` are dotted paths inside `facts`. Evidence facts are `evidence.<factKey>.*`, where each evidence definition declares a lowercase `factKey`.
- **Results:** `{status, outcome, reason}` with status `evaluated`, `skipped` (the rule's `applicabilityCondition` is false) or `not_evaluable` (a declared input fact is missing, the outcome is not a known result value, an evaluation error such as an exceeded iteration limit, no table row matched, or a unique table matched more than one row). A missing fact never produces `not_applicable` (FR-APPL-03).
- **Decision tables:** a `when` cell is `-` (any value) or an operator-prefixed test on that column's input fact (`== true`, `!= 'x'`, `>= 3`, `in [...]`). Hit policies: `first` (first matching row), `unique` (exactly one row must match), `priority` (most conservative outcome wins, in this order: fail, insufficient, review, investigate, in_scope, applicable, out_of_scope, not_applicable, pass, sufficient). `first` and `priority` tables need a final all-`-` row (lint).
- **Limits:** standard CEL functions only (no custom functions in runtime 1.0.0); expression ≤ 8000 characters; ≤ 2000 expression nodes; parse depth ≤ 64; comprehension iterations ≤ 1000. These deterministic bounds replace the LLD's 10 ms wall-clock budget: a time-based cut-off would make the same rule and facts give different results under load, breaking FR-RULE-06. Evaluation time is measured for monitoring only.
- **Versioning:** runtime version 1.0.0 with a function-library digest and a fact-schema digest; evaluations record the runtime version used, and a pinned version always evaluates with its own configuration (FR-RULE-06).
