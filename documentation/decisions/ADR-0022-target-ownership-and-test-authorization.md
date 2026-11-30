# ADR-0022 — Target ownership verification and two-person test authorization

| Status | Proposed · 2026-11-30 (resolves AR-10, AR-26) |
|---|---|
| Sources | P08-S45, P09-S48, M-03, R-03 |

**Ownership / authority proof by target type**

| Target type | Proof | Re-verified at execution |
|---|---|---|
| Hostname / URL | DNS TXT record with a platform token, or HTTP file at `/.well-known/` | TXT/file still present; hostname resolves only to IPs in the verified set |
| Cloud resource (ELB, CloudFront, API Gateway, EC2 public IP) | Resource found in an AWS account linked through a verified collector connection (ADR-0023) | Resource still present in that account |
| IP address / range | RDAP registrant matches the customer **and** a signed authorization letter from the authorized signatory **and** platform reviewer approval | IP still in approved range |
| Third-party hosted (CDN, SaaS, shared hosting, payment provider) | Written authorization from the third party, or the target is excluded | Authorization not expired |

Verifications expire after 90 days. A target without valid proof cannot appear in a signed job (ADR-0012).

**Two-person authorization**
- The **authorization record** (M-03) is signed by a customer user holding the **testing signatory** attribute (Organization Administrator or Security Manager designated by the tenant), with identity confirmed by WebAuthn step-up (ADR-0009).
- **Plan approval** must be by a different principal than the signatory and the plan author (SoD reason codes).
- **Intrusive profiles** additionally require approval by a platform **Testing Operations** approver (workforce identity).
- Shared Phase 4a scanner IPs are published to customers with guidance to allowlist them only for the test window.

**Security / Compliance.** Prevents using the platform to attack third parties; satisfies "verified target ownership or testing authority" and independent authorization.
**Requirement impact.** FR-TEST-04, FR-TEST-14, FR-TEST-15.
**Open.** Legal templates (B-05); AWS penetration-testing policy (HLD-O6).
