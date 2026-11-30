# ADR-0005 — Hybrid retrieval on pgvector + PostgreSQL FTS, served by Core

| Status | Proposed · rev 2 · 2026-11-30 (AR-01, AR-13, AR-24, AR-37 applied) |
|---|---|
| Sources | P03-S11, P06-S28, P06-S29, P09-S47, U-03 |

**Decision.**
1. **Retrieval is a Core module** (`retrieval`), not code in the AI service. The AI service calls `search_*` tools with its OBO token; Core derives tenant **and ABAC scope** (organisation, product, environment, assessment) from the token and applies them as mandatory SQL predicates. The AI service holds **no credentials** for business, evidence or knowledge tables (ADR-0021).
2. Hybrid ranking: pgvector similarity + PostgreSQL FTS, fused by reciprocal rank. Query embeddings are computed by the AI service's gateway and passed to Core with the query text.
3. Separate schemas and DB roles for the authoritative knowledge index and the tenant evidence index. Evidence tables use **FORCE ROW LEVEL SECURITY** with policies that return no rows when tenant context is unset.
4. **Recall for small tenants:** tenant evidence chunk/embedding tables are **list-partitioned by tenant** with a local HNSW index per partition, so ANN search runs only over the tenant's own vectors. pgvector ≥ 0.8 iterative index scans are enabled for intra-tenant ABAC filters. Per-tenant recall is measured in the retrieval evaluation set.
5. Indexing: the Evidence service emits "cleaned content ready"; Core starts an AI indexing job that reads cleaned chunks through Core, embeds them through the gateway and writes vectors back through Core.
6. Docling for parsing is **proposed, pending evaluation** (criteria: extraction quality on the synthetic corpus, CVE history, CPU and latency against NFR-PERF-08). LlamaIndex is not adopted unless evaluation shows clear value.

**Alternatives.** Retrieval inside the AI service with RLS (rejected: the caller would set its own tenant context, AR-01); dedicated vector DB (extra store and sub-processor).
**Security.** Tenant and ABAC scope enforced in Core from the token; partitioning also limits blast radius.
**Compliance.** Requirement enumeration never uses RAG (FR-COV-01).
**Cost.** No extra store; partition count grows with tenants (acceptable at CAP-01 GA = 100).
**Scalability.** Re-evaluate partitioning above ~1,000 tenants (hash partitions with tenant filter + iterative scans).
**Requirement impact.** FR-KNOW-01, -03, -04, -06; FR-IAM-03.
