# ADR-0004 — In-process LLM gateway; Bedrock-only at launch

| Status | Proposed · 2026-11-30 |
|---|---|
| Sources | P03-S11, P03-S12, C-01, A-04, M-01, R-10 |

**Context.** The master lists Bedrock, direct Anthropic and OpenAI. CLAUDE.md requires approval for any new provider or egress.

**Decision.** A gateway **module inside the AI Orchestration Service** (not a separate service initially) exposing one typed interface. Adapters: Bedrock Converse (enabled), Anthropic direct and OpenAI (present, **disabled** until an approval ADR). Model IDs pinned per release; routing and fallback restricted to the tenant's approved provider and region set; per-assessment token budget and per-tenant cost limit enforced; prompt templates versioned; every call records model, prompt version and token usage. Verification (FR-VER-01) uses a separate prompt and may use a different Claude tier on Bedrock.

**Alternatives.** Separate gateway microservice (later, if a second consumer appears); third-party gateway products (adds a sub-processor).

**Security.** Gateway is the only egress to model providers; VPC endpoint for Bedrock; payloads pass DLP first.
**Compliance.** Region pinning supports residency; cross-region inference profiles only where tenant policy allows (open: B-03).
**Cost.** Bedrock on-demand pricing; budgets prevent runaway cost.
**Scalability.** Bedrock quotas per region must be requested ahead of GA.
**Requirement impact.** FR-AI-06, FR-AI-07, FR-AI-09, NFR-PRV-01.
**Consequences.** Model availability in the launch region must be verified before HLD sign-off.

**Rev 2 · 2026-11-30 (AR-21, AR-30).** Region pinning is replaced by an allowed **geography** plus permitted inference-profile types, global denied by default (ADR-0024). Per-tenant budgets and concurrency use the shared counter store and weighted fair share of the Bedrock quota (ADR-0026). The gateway also provides query and chunk **embedding** calls used by Core-mediated retrieval and indexing (ADR-0005).
