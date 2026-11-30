# ADR-0014 — IaC tool: Terraform or OpenTofu (decision open)

| Status | Proposed · decision **open** pending legal review |
|---|---|
| Sources | P03-S11 (Terraform), CLAUDE.md §3, LICENSING_REGISTER §2 |

**Context.** Terraform ≥ 1.6 is under BUSL-1.1 (verify). Internal use to deploy our own SaaS is generally permitted; the restriction concerns offering competing services. Customer onboarding templates (FR-COL-03) are distributed to customers.

**Options.** (a) Terraform (mandated; legal confirms BUSL use is acceptable) — **default**. (b) OpenTofu (MPL-2.0, drop-in for most HCL).
**Proposal.** Write HCL compatible with both; decide after legal review. Customer onboarding role templates also provided as CloudFormation (no licence question).
**Security / Compliance.** Same; state in encrypted S3 with locking; plans reviewed in CI.
**Cost.** None for either OSS CLI.
**Requirement impact.** P03-S11; switching to OpenTofu would be a deviation needing approval.
