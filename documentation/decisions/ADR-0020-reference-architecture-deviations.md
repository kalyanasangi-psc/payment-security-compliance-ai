# ADR-0020 — Recorded deviations from the master reference architecture

| Status | Proposed · 2026-11-30 (Checkpoint A accepted the underlying proposals; this ADR records them formally for Checkpoint B) |
|---|---|
| Sources | P03-S09, P05-S26, P16-S72, Checkpoint A |

Master §72 requires each deviation to state change, justification, alternatives, security, compliance, cost, scalability and requirement impact.

| # | Deviation | Justification | Alternatives | Security | Compliance | Cost | Scalability | Requirement impact |
|---|---|---|---|---|---|---|---|---|
| D-1 | Evidence ingestion is in the Evidence Collection unit with a sandboxed parser pool, not inside the core application VPC (REFERENCE_ARCHITECTURE §12) | Untrusted parsing must not share a trust zone with credentials (C-07) | Keep as drawn | Better | Neutral | Small increase | Independent scaling | ADR-0010 |
| D-2 | Workflow adds a "Revise scope" loop besides SAPP→DISC | Rejected scope usually needs a justification edit, not rediscovery (C-08) | Rediscovery only | Neutral | Neutral (approval still required) | Lower | — | P05-S26 diagram extended, not reduced |
| D-3 | 15 agents implemented inside 5 graphs | Fewer moving parts; agents remain traceable (U-01) | One graph per agent | Neutral | Neutral | Lower | Same | P05-S25 satisfied logically |
| D-4 | API Gateway + NGINX replaced by ALB + WAF | See ADR-0011 | See ADR-0011 | Equivalent | Neutral | Lower | Same | P03-S11 items |
| D-5 | Phase 4 split into 4a (public) and 4b (private connectivity) | De-risk network isolation (U-04) | Single phase | Better | Neutral | Spread | — | P14-S68 Phase 4 |
| D-6 | Minimal internal reviewer role in Phases 1–2 | Phase 2 needs human review before assessor portal (C-04) | Wait for Phase 5 | Better | Better | Small | — | P05-S26, P14-S68 |
| D-7 | Other LLM providers disabled at launch | Approval required for new egress (C-01) | Enable all | Better | Better | — | — | P03-S11 LLM list |
| D-8 | Temporary customer-side workers are an interface only | No customer software in initial product (C-03) | Build now | Better | — | Lower | — | P08-S43, P08-S44 |

Each deviation requires explicit approval at Checkpoint B.

**Rev 2 · 2026-11-30 — added after the architecture review**

| # | Deviation | Justification | Alternatives | Security | Compliance | Cost | Scalability | Requirement impact |
|---|---|---|---|---|---|---|---|---|
| D-9 | Evidence collectors run in the core account in a separate node group and egress tier, not in a separate data plane (P03-S09 "Evidence Collection Data Plane") | Collectors need Core's credential store and tenant authorization; SSRF-safe egress tier gives equivalent isolation (ADR-0023) | Separate collector account | Equivalent with egress tier | Neutral | Lower | Same | P03-S09 |
| D-10 | On-premises sources are collected via customer exports or customer-owned tools only; no direct private route for collectors in the initial product | Keeps customer networks away from the core network (P08-S44) | Route via 4b tenant VPC | Better | Neutral | Lower | — | P03-S08 (site-to-site VPN listed for connectivity) — VPN remains available for testing in Phase 4b |
| D-11 | Workflow adds an explicit "Pending test results" state and a separate Verification graph | Long-running tests must complete before validation; verification independence (ADR-0025, ADR-0003) | As drawn in P05-S26 | Neutral | Better | — | — | P05-S26 extended, not reduced |
