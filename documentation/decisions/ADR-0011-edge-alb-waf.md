# ADR-0011 — Edge: ALB + WAF instead of API Gateway + NGINX Ingress

| Status | Proposed · 2026-11-30 |
|---|---|
| Sources | P03-S11 (API Gateway, NGINX), U-06 — **deviation from the mandated technology list** |

**Proposed change.** CloudFront (optional, static portal) → AWS WAF → Application Load Balancer (AWS Load Balancer Controller) → EKS services. JWT validation in the services (Spring Security resource server). API Gateway and NGINX Ingress are not used initially.

**Justification.** The mandated chain API Gateway → NLB/VPC link → NGINX → pods adds two hops and components without a requirement that needs them (no usage plans or API keys in initial scope; public API is Phase 7+, M-16).

**Alternatives.** (a) API Gateway HTTP API + VPC link + ALB (keeps API Gateway features; +latency, +cost); (b) mandated chain as written.
**Security.** WAF managed rules + rate rules on ALB; admin hostname with stricter WAF/IP policy (FR-ADM-01). Equivalent JWT validation moves into services (already required at every boundary, P09-S48).
**Compliance.** No change in controls; fewer components to assess.
**Cost.** Lower (no API Gateway request charges).
**Scalability.** ALB scales automatically.
**Requirement impact.** Deviates from P03-S11 "AWS API Gateway" and "NGINX Ingress". Re-introduce API Gateway in Phase 7 if public API usage plans are needed.
**Consequences.** Needs explicit approval as a significant deviation (P16-S72).

**Rev 2 · 2026-11-30 (AR-08, AR-21).** Two ALB listeners/hostnames: customer and admin. Admin APIs are served only on the admin listener (workforce identity, stricter WAF and IP rules). Per-tenant rate limits are enforced in Core (ADR-0026); WAF provides per-IP limits only.
