# DR drill report — release gate 22

> **Template (increment 1.7 L5).** Copy it for each drill and fill in every field.
> - The result is computed from the measured values (runbook §8).
> - Do not change any value after the observer signs.
> - A missed target is a failed drill.
> - An interrupted drill is reported as aborted.

| Field | Value |
|---|---|
| Drill id | |
| Date and window (UTC) | |
| Cell, primary region, DR region | |
| Database option (HLD-O7) | RDS Multi-AZ / Aurora Global Database |
| Pinned versions | IaC commit, application image digests, pack versions |
| Synthetic tenants used | (ids only) |
| Drill lead (SRE) | |
| Independent observer | |
| Runbook version | `documentation/operations/DR_DRILL_RUNBOOK.md` @ commit |
| Outcome | Passed / Failed / **Aborted (reason)** |

## Results

Take T0 from CloudTrail `eventTime` and T1 from the probe logs.

| Scenario | T0 (failure) | T1 (restored) | RTO measured | RTO target | RPO measured, worst tenant | RPO analytic worst case | RPO target | Pass? |
|---|---|---|---|---|---|---|---|---|
| A — AZ or component loss | | | | 1 h | | | ≤ 15 min | |
| B — region loss | | | | 12 h | | | 1 h (≤ 1 min with Aurora Global) | |

**Scenario B, primary-region calls during isolation** (CloudTrail; must be zero):

## Checks (runbook §6)

| # | Check | Scenario A | Scenario B | Notes |
|---|---|---|---|---|
| C1 | Row counts, both databases | | | |
| C2 | Evidence ↔ database consistency | | | |
| C3 | Tenant isolation | | | |
| C4 | Audit chain: up to the restore point, lost anchors listed, new epoch | | | |
| C5 | Keys: replica keys, policies, guarded calls, no primary-region calls | | | |
| C6 | Session limits and listener revocation | | | |
| C7 | Network policy reachability | | | |
| C8 | Alarms fired and cleared, none unexplained | | | |
| C9 | Security changes after the restore point re-applied; offboarded tenant stays deleted | | | |
| C10 | Identity rebuild | | | |

## Timeline

| Time (UTC) | Source (CloudTrail event id / probe log / other) | Event | Witnessed by observer |
|---|---|---|---|
| | | | |

## Evidence manifest

Stored under Object Lock. Secrets and tokens are redacted, and the secret scan and DLP have
passed on every file.

| Artefact | Location | SHA-256 |
|---|---|---|
| | | |

## Deviations, failures and follow-ups

| # | What happened | Impact on targets | Owner | Due |
|---|---|---|---|---|
| | | | | |

## Statement

The measured values above come from the recorded sources and were witnessed as they happened.
Only synthetic data was used. No security control was weakened to complete the drill.

| Role | Name | Signature / date |
|---|---|---|
| Drill lead (SRE) | | |
| Independent observer | | |
| Product owner (acknowledges the computed outcome) | | |
