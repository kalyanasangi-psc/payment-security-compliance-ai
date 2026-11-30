# ADR-0012 — Testing workers: separate account, signed jobs, no return path, per-task network control

| Status | Proposed · rev 2 · 2026-11-30 (AR-02, AR-03, AR-11, AR-25, AR-33 applied) |
|---|---|
| Sources | P08-S43, P08-S44, P08-S45, A-15, U-04, R-03 |

**Decision.**
1. **Accounts.** A dedicated testing AWS account per environment. There is **no network route** between the testing account and the core account in either direction.
2. **Signed jobs, offline revalidation.** Core's authorization service signs each job with a KMS asymmetric key: tenant, job id, test ids, targets with **pinned IPs and ports**, profile, window, rate and concurrency limits, expiry, nonce. The **worker manager** (testing account, not exposed to targets) verifies the signature with the public key and re-checks window and expiry locally — no call into the core account.
3. **Control channels are queues, not routes.** Core → testing: job queue and a **control queue** (cancel, revoke, kill switch); the worker manager also reads a signed revocation list object. Testing → core: a **status queue** in the core account (SendMessage only). Cancellation and status therefore need no network path.
4. **Workers.** ECS Fargate tasks per job; **per-job ephemeral EC2 instances** (IMDSv2, hop limit 1, no instance profile) only for tools needing raw sockets; terminated after the job. **No task role and no instance role**: the worker manager hands the task presigned URLs for its own job prefix only. Tool containers therefore cannot obtain AWS credentials from the task metadata endpoint.
5. **Network control per task.** Each task gets its **own security group** whose egress allows only the pinned target IPs and ports from the signed job. HTTP-based tools go through a **per-job egress proxy sidecar** that enforces host and IP allowlists and rejects redirects outside them. AWS Network Firewall and DNS Firewall remain the **outer** control (deny private, link-local and internal ranges; static egress IPs). Phase 4a uses a shared public-testing VPC with per-task SGs; Phase 4b adds per-tenant testing VPCs for VPN/peering/TGW and overlapping CIDRs.
6. **Kill switch:** the worker manager first swaps affected tasks' SGs to deny-all (immediate cut-off), then stops tasks and invalidates presigned URLs (NFR-PERF-09).
7. **Results** go to a testing-account **results quarantine** (per-job prefix, unversioned, 24 h expiry, no tenant-CMK grants). Core's ingestion pipeline pulls them and runs scan → parse → DLP (ADR-0010) before anything reaches the evidence store.
8. **Server-type scanners** (Nessus, Greenbone, Burp DAST Enterprise): customer-owned instances via API import are preferred. If platform-operated, they run as **per-tenant** instances with results purged after export — subject to licence review.
9. **Scan credentials** (authenticated scans) are stored per connection in Core Secrets Manager under the tenant CMK, delivered by the worker manager to the adapter for one job, never logged, never visible to the LLM, and destroyed at job end.

**Alternatives.** Workers calling Core to revalidate (rejected: return path, AR-02); per-job Network Firewall rules (rejected: per-VPC scope and asynchronous updates, AR-11).
**Security.** No route into the control plane; per-task SG + proxy; no credentials in tool processes; results treated as untrusted.
**Compliance.** Every job is provably authorized and auditable.
**Cost.** Fixed network baseline (Network Firewall endpoints, NAT, static IPs) runs regardless of jobs; only workers scale to zero (NFR-COST-02). Non-prod uses a single AZ.
**Requirement impact.** FR-TEST-04…11, FR-TEST-14…16.
**Consequences.** AWS penetration-testing policy must be verified (HLD-O6). Target ownership verification is defined in ADR-0022.
