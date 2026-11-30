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
