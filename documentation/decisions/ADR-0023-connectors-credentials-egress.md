# ADR-0023 — Outbound connectors: credential storage, SSRF-safe egress, sandboxed rendering

| Status | Proposed · 2026-11-30 (resolves AR-12) |
|---|---|
| Sources | P07-S37…S39, P09-S47, P09-S53, P08-S44 |

**Decision.**
1. **Connector credentials** (OAuth refresh tokens, API tokens for Jenkins, scanners, document stores): one Secrets Manager secret per connection, encrypted with the **tenant CMK**, resource policy allowing only the collector role with ABAC session tags `tenant`, `connection`. Never returned by any API, never passed to the LLM, rotated where the provider supports it. AWS connections use STS + external ID and store no secret.
2. **Collector egress tier:** collectors run on a dedicated node group whose only internet path is an **SSRF-safe egress proxy**. The proxy denies private, link-local, loopback, IMDS and VPC-endpoint ranges; resolves DNS itself and pins the result; re-checks every redirect; and allows only hosts on the connection's allowlist (customer-supplied base URL, validated at connection time).
3. **On-premises systems** (self-hosted GitLab, Jenkins, scanners not reachable from the internet) are **not collected directly** in the initial product. Options: customer export upload, or customer-owned tooling that exposes an internet-reachable API. A private route through the Phase 4b tenant testing VPC would need its own ADR. Customer networks never connect to the core application network.
4. **Report rendering** (HTML→PDF) runs in a sandbox with no network access and only embedded assets. CSV and Excel exports neutralise formulas (prefix cells starting with `= + - @`).
5. **Webhooks** (Phase 7) use the same egress proxy and allowlist.
6. **Deviation:** the master shows a separate Evidence Collection Data Plane (P03-S09). Collectors stay in the core account but in a separate node group and egress tier — recorded as D-9 in ADR-0020.

**Security.** Closes SSRF to IMDS, VPC endpoints and internal services; credentials isolated per tenant and connection.
**Cost.** Egress proxy (managed or self-run), small.
**Requirement impact.** FR-COL-02, FR-COL-08, FR-COL-09, FR-REP-07.
