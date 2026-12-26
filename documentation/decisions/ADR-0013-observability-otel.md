# ADR-0013 — OpenTelemetry → ADOT collector → CloudWatch/X-Ray with scrubbing

| Status | Proposed · rev 2 · 2026-11-30 (AR-06, AR-22, AR-29 applied); amendment 1 (Bedrock data retention) approved 2026-12-26 |
|---|---|
| Sources | P03-S11, P12-S62, NFR-OBS-01…06 |

**Decision.** OTel SDKs in Java, Python and the portal; ADOT collectors run a scrubbing processor whose regex set is **generated from the versioned DLP rule definitions** (ADR-0010) as a secondary control; payload bodies are never exported. Tenant id and correlation id are standard attributes. LLM prompts and responses are **not** exported to observability. They go to an **LLM trace store**: a Core-owned PostgreSQL table set with FORCE RLS, content encrypted with the tenant data key, retention 30 days. **Platform security logs** (authentication, authorization decisions, admin actions, tool authorizations, testing control events) are retained **12 months, with 3 months immediately searchable** (aligned with PCI DSS Requirement 10 log-retention practice — confirm against the licensed standard, B-01), and shipped to the log-archive account.
**Alternatives.** Third-party APM (sub-processor); self-hosted Prometheus/Grafana.
**Security / Compliance.** No evidence in logs; LLM traces under tenant keys (crypto-shred applies).
**Cost.** CloudWatch ingestion; sample traces, keep error traces.
**Requirement impact.** P12-S62, NFR-SEC-12.

**Rev 3 · 2026-11-30 (SR-24).** Bedrock **model-invocation logging** is kept disabled by an SCP/Config rule (or pointed only at a tenant-keyed, access-controlled destination after approval). Tracing SDK environment variables for external SaaS (e.g. LangSmith) are blocked by a CI check and a Network Firewall deny. The LLM trace store is readable only by the AI evaluation pipeline on synthetic tenants and by JIT, tenant-approved support sessions; every read is audited.

**Amendment 1 · 2026-12-26 (approved by the product owner, with the plan of the organisation rules).** Bedrock has a second setting that keeps requests, besides logging: **data retention**.
- **Rule.** In every platform account nobody can switch request logging on. Data retention can only be set to `none`, on both endpoints (`bedrock` and `bedrock-mantle`), and nobody can set up
  storage for retained data (`infrastructure/policies/scp/platform.json`). The alternative in rev 3, a tenant-keyed logging destination, would now need a change of this rule.
- **Why.** Requests are kept only in our LLM trace store, under the tenant's key. A copy at AWS would not become unreadable when a customer leaves.
- **Consequence.** By AWS's documentation, Claude Opus 5.6 and Claude Fable 5, 5.1 and 5.2 are not available under `none`, because AWS keeps their inputs and outputs for up to 30 days. Allowing them
  is a separate decision, with customers informed.
- **Precondition for the first real request.** The rule sets nothing, and an account starts with what the model prescribes (`inherit`). Retention must be set to `none` in every account and region used, on both
  endpoints; alarm S-07 checks it. Creating a Bedrock project must name `none` explicitly.
- **Not covered:** Bedrock features that store content as their purpose, such as sessions, agent memory, batch jobs, files and knowledge bases. We use none of them.
  The `bedrock-mantle` endpoint may also store the response of an ordinary request; a request there must switch that off. What `none` does to them is not known;
  using one needs its own decision.
