# ADR-0001 — Core backend as a modular monolith; six deployment units

| Status | Proposed · 2026-11-30 |
|---|---|
| Sources | P03-S10, P03-S09 §9.1, P17-S74, C-05, A-01, TECHNOLOGY_EVALUATION §2 |

**Context.** The master defines 13 engines, 15 agents and ~30 repository modules but forbids unnecessary microservices. Assessment correctness depends on consistent state across scope, applicability, evidence, findings and approvals.

**Decision.** Six deployment units at launch: Web Portal, Core SaaS Backend, AI Orchestration Service, Evidence Collection Service, Security Testing Service, Security Testing Workers. The Core backend is a Spring Boot **modular monolith**: one deployable, one PostgreSQL database, module boundaries enforced by architecture tests (Spring Modulith-style). A seventh unit requires a new ADR.

**Alternatives.** (a) Service per engine: rejected; distributed transactions across scope/applicability/coverage would weaken the "no silent omission" guarantee. (b) Single deployable including AI: rejected; Python runtime, scaling profile and blast radius differ.

**Security.** Fewer network trust boundaries inside the core; isolation boundaries kept where they matter (parsing, testing workers, AI).
**Compliance.** Single transactional store makes coverage completeness and audit lineage easier to prove.
**Cost.** Lower: fewer pods, one database cluster.
**Scalability.** Core scales horizontally as stateless replicas; hot spots (ingestion, AI, testing) are already separate units.
**Requirement impact.** Satisfies P03-S10; directory → unit map in HLD §5 resolves C-05.
**Consequences.** Module boundaries must be policed in CI; extraction of a module later is possible because modules communicate through published interfaces and events.
