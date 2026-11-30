# ADR-0006 — Embedding model chosen by evaluation (decision open)

| Status | Proposed · decision **open** |
|---|---|
| Sources | P03-S11, P09-S49, TECHNOLOGY_EVALUATION §6 |

**Context.** BGE-M3 self-hosted keeps data in our account but needs GPU/CPU capacity; Bedrock-hosted embeddings are simpler but send content to the provider. Embeddings are not anonymous (P09-S49).

**Decision (proposed process).** Evaluate both on a synthetic retrieval set in Phase 1. Default if evaluation is inconclusive: Bedrock-hosted embeddings for the authoritative corpus; tenant evidence follows the tenant's model-provider policy. Embedding model version stored per vector; re-embedding is a versioned migration.

**Alternatives.** BGE-M3 on EKS (GPU node group); Titan/Cohere embeddings on Bedrock.
**Security.** Either path applies DLP first; embeddings stored under the same tenant controls as source text.
**Compliance.** Provider choice affects sub-processor register (M-04) and residency.
**Cost.** GPU nodes vs per-token cost — to be estimated at Step 7.
**Scalability.** Both adequate at CAP-07.
**Requirement impact.** FR-KNOW-03.
**Consequences.** Blocks final cost estimate only, not design.
