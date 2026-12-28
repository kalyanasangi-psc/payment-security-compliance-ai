# ADR-0021 — Data-access boundaries and core cluster segmentation

| Status | Proposed · 2026-11-30 (resolves AR-01, AR-20) |
|---|---|
| Sources | P09-S47, P09-S53, P05-S27, R-04, R-07 |

**Decision.**
1. **Who may hold database credentials**

| Unit | Business / evidence / knowledge DB | Checkpoint DB | Notes |
|---|---|---|---|
| Core backend | Read/write, sets tenant context | — | Only unit that sets `app.tenant_id` |
| AI orchestration | **None** — all data through Core tools | Read/write (own DB) | ADR-0003, ADR-0005 |
| Evidence collection (DLP stage) | None — writes through Core evidence API | — | ADR-0010 |
| Testing control plane | None — through Core API | — | |
| Workers / parsers | None | — | No IAM role |

2. **EKS segmentation** in the core cluster: a node group per unit (Core, AI, Evidence/DLP, Testing control, Collectors) with taints; **default-deny NetworkPolicy** (VPC CNI network policy) with explicit flows only; **security groups for pods** so only Core pods and the AI checkpoint role reach RDS on their own databases.
3. **Egress control:** all core-VPC internet egress passes AWS Network Firewall with a per-workload domain allowlist. Bedrock is reachable only through its VPC endpoint, whose security group admits only AI pods and whose endpoint policy restricts to approved model ARNs. Collectors use the dedicated egress tier of ADR-0023.
4. The web portal is static (CloudFront + S3). There is no "portal-api"; APIs are served by Core (AR-20).

**Alternatives.** Separate clusters per unit (higher ops cost; revisit if a unit needs a different security posture).
**Security.** The most injection-exposed service cannot reach tenant data except through Core's authorization.
**Cost.** Extra node groups; Network Firewall endpoints.
**Requirement impact.** FR-IAM-04, FR-KNOW-03, NFR-SEC-01.

**Rev 2 · 2026-11-30 (SR-19).** The checkpoint database runs on a **separate RDS instance/cluster** with its own security group; only AI pods reach it, and AI pods have no network path to the business database instance. Platform-wide jobs (audit batcher, pack advisory fan-out, provisioning) run under dedicated roles that set tenant context per tenant they process; **no application role has BYPASSRLS**. NetworkPolicy enforcement for pods using security groups for pods is verified in the reachability gate for the pinned VPC CNI version.

**Note · 2026-12-25.** The parser tasks have a VPC of their own with an allowlist for DNS (ADR-0010 amendment 13). The DNS allowlist for the core VPC stays open (THREAT_MODEL TM-60).

**Rev 3 · 2026-11-30 (verified behaviour).** NetworkPolicy and security groups for pods are supported together only when the VPC CNI runs with `POD_SECURITY_GROUP_ENFORCING_MODE=standard`; the default strict mode routes pod traffic so it is not subject to network-policy enforcement. The clusters therefore use **standard** mode and a VPC CNI version at or above the minimum the EKS user guide lists for network policy; the reachability gate verifies that NetworkPolicy is enforced for SG-for-pods pods.

**Rev 4 · 2026-12-28 (how programs log in, D-30; approved by the product owner).** On AWS every program that may use the business database logs in with its own AWS role, as its own database user, and has no password. A login token is
valid for 15 minutes; the connection it opened stays. The users, their limits and the job that creates them are in ADR-0024 rev 6. The audit batcher does this already; the others follow with their code. How the AI service logs in to the checkpoint database is open.
