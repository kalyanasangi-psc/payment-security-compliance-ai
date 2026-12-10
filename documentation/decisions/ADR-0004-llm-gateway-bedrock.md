# ADR-0004 — In-process LLM gateway; Bedrock-only at launch

| Status | **Approved** 2026-11-30 at Checkpoint B (D-03, `planning/APPROVAL_DECISIONS.md`); originally Proposed · 2026-11-30 |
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

## Amendment 1 — Gateway implementation in increment 1.6b (approved 2026-12-09)

| Status | **Approved** 2026-12-09 by the product owner (increment 1.6b plan; fake model until B-03) |
|---|---|

1. **Interface.** `Gateway.complete(GatewayRequest) → GatewayResponse` (LLD shapes). The system prompt comes only from pinned, versioned prompt files whose digests are checked at start-up; the prompt version is recorded per call.
2. **DLP first.** Every unit passes the shared DLP library (`libs/psc-dlp`, the same versioned rule set as Core and the evidence pipeline) before rendering; units DLP would reject are withheld, redactions are applied, and a final DLP pass covers every outgoing message. Untrusted tenant content is only ever delimited data in user turns, never the system role, and delimiter characters are escaped.
3. **Output.** Validated against the task schema, two repair retries (never echoing the model's previous answer), then `OUTPUT_INVALID`.
4. **Budgets.** Per run and per assessment; the worst case is reserved atomically before a call and settled afterwards with at least the estimate when a provider reports no usage.
5. **Adapters.** `FakeLlm` (scripted, plus an adversarial mode that obeys injected instructions, for gates #15 and #17) — local and test only. `BedrockConverse` is written against the interface but refused in configuration and at construction until B-03 and the dependency (boto3) are approved. Third-party tracing (LangSmith, pulled in by langchain-core) is switched off before import in every entry point and checked by a behavioural test; network egress controls follow in 1.7.

**Residuals.** Real-model evaluation (accuracy, refusal behaviour, cost) after B-03; orjson (MPL-2.0, transitive) recorded for legal sign-off.

