# ADR-0022 — Target authority model and two-person test authorization

| Status | Proposed · rev 2 · 2026-11-30 (SR-01, SR-03, SR-22 applied) |
|---|---|
| Sources | P08-S45, P09-S48, M-03, R-03, SECURITY_REVIEW |

## 1. Two kinds of target

A proof of control over a **name** never authorizes testing of the **IP addresses** that name resolves to (SR-01).

| Target kind | What it authorizes | Proof | Re-verified at execution |
|---|---|---|---|
| **L7 hostname** (`https://host[:port]/path`) | HTTP(S) tests sent with that exact Host/SNI, through the out-of-task egress proxy (ADR-0012). No port scans, no network-layer tests. | DNS TXT token at `_psc-challenge.<host>`, or HTTP file at `/.well-known/psc-challenge/<token>` fetched **from each resolved IP with the Host header and no redirects**, through the SSRF-safe proxy | TXT/file still present; proxy connects only with the approved Host/SNI |
| **Network / IP** (address or CIDR + ports) | Network-layer tests (port and vulnerability scans) | Either (a) an Elastic IP / ENI public IP owned by an AWS account linked through a verified collector connection, checked via the AWS API at signing **and** immediately before execution; or (b) RDAP registrant match **and** a signed letter from the testing signatory **and** platform Testing Operations review | Ownership re-checked; mismatch → Blocked |
| **Third-party hosted** (SaaS, payment provider, managed hosting) | As authorized by the third party | Written third-party authorization verified by platform Testing Operations through a contact obtained independently of the customer | Authorization not expired |

**Shared edges are banned for IP-pinned tests:** a maintained deny list of provider-shared ranges (CloudFront, API Gateway, Global Accelerator, other CDN and shared load-balancer ranges, refreshed from published provider IP lists) rejects network tests against them. L7 tests to hostnames on shared edges are allowed only through the proxy with Host/SNI pinning.

Verifications expire after 90 days. A target without a valid proof cannot be included in a signed job (ADR-0012).

## 2. Two-person authorization

- The **authorization record** (M-03) is created by Core from the plan: Core computes `planDigest` (tests, targets, profiles, windows, limits) and the hash of the uploaded signed document. The **testing signatory** (Organization Administrator or Security Manager designated by two tenant admins) signs over `planDigest` with a WebAuthn step-up bound to that digest (ADR-0028).
- **Plan approval** must be by a different principal than the signatory and the plan author; the approval carries `If-Match` on the plan version.
- **Intrusive profiles and all network/IP targets of kind (b)** additionally require a platform **Testing Operations** approver (workforce identity, step-up).
- Customers can **revoke** an authorization or **cancel** a job at any time without step-up (stopping is always easy; starting is hard).
- Shared Phase 4a scanner IPs are published with guidance to allowlist them only for the test window.

**Security / Compliance.** Closes the attack-as-a-service path; satisfies "verified target ownership or testing authority" and independent authorization.
**Requirement impact.** FR-TEST-04, FR-TEST-14, FR-TEST-15, FR-TEST-17.
**Open.** Legal templates (B-05); AWS penetration-testing policy (HLD-O6).
