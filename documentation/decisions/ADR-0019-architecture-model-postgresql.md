# ADR-0019 — Customer architecture model in PostgreSQL (no graph database)

| Status | Proposed · 2026-11-30 |
|---|---|
| Sources | P04-S13 ("Evaluate PostgreSQL relationship modeling before introducing a dedicated graph database") |

**Decision.** Components, relationships, data flows and trust boundaries as versioned relational tables (node/edge with typed attributes in JSONB), queried with recursive CTEs for path questions (e.g. "which components can reach the CDE"). Each architecture version is immutable; edits create a new version with a diff.
**Alternatives.** Neptune / Neo4j (extra store, sub-processor, isolation work).
**Security / Compliance.** Same tenant controls as all business state.
**Scalability.** Expected graphs are hundreds to a few thousand nodes per environment — well within PostgreSQL.
**Requirement impact.** FR-ARCH-01…06.
**Consequences.** Revisit if path queries exceed NFR-PERF targets.
