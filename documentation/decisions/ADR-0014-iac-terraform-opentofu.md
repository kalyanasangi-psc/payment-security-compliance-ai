# ADR-0014 — IaC tool: OpenTofu

| Status | **Approved** 2026-12-22 by the product owner (D-22): OpenTofu |
|---|---|
| Sources | P03-S11 (Terraform), CLAUDE.md §3, LICENSING_REGISTER §2 |

**Context.** Terraform ≥ 1.6 is under BUSL-1.1 (verify). Internal use to deploy our own SaaS is generally permitted; the restriction concerns offering competing services. Customer onboarding templates (FR-COL-03) are distributed to customers.

**Options.** (a) Terraform (mandated; legal confirms BUSL use is acceptable) — **default**. (b) OpenTofu (MPL-2.0, drop-in for most HCL).
**Proposal.** Write HCL compatible with both; decide after legal review. Customer onboarding role templates also provided as CloudFormation (no licence question).
**Security / Compliance.** Same; state in encrypted S3 with locking; plans reviewed in CI.
**Cost.** None for either OSS CLI.
**Requirement impact.** P03-S11; switching to OpenTofu would be a deviation needing approval.

## Decision (2026-12-22, D-22)

**OpenTofu** (option b). This is an approved deviation from P03-S11 and the CLAUDE.md §3 baseline. The text above is kept as the record of the options.

- **Why.** Our licence policy forbids BUSL-1.1 (LICENSING_REGISTER), so Terraform would need an exception. OpenTofu is MPL-2.0, which the policy allows with notice; the general legal confirmation for that category is still open.
- **Compatibility.** Code uses only features both tools support, so a return to Terraform stays possible. OpenTofu-only features, such as built-in state encryption, need their own review, because using one ends that compatibility.
- **CLI.** It may be used locally and in CI for `fmt`, `validate`, `init` without a backend, and `test` with a mocked provider (the last two approved with the I1 plan, 2026-12-22). None of these uses AWS credentials. `plan` and `apply` against an account wait for the account approval.
- **Enforcement.** `ci-cd/scripts/iac_lint.py` rejects the OpenTofu-only features it knows, and `make iac-check` runs with an empty environment.
- **Unchanged.** State in encrypted S3 with locking, plans reviewed in CI, and customer onboarding templates as CloudFormation. The Terraform onboarding templates the HLD plans for customers (D18) are written in HCL that works with both.
