# Disaster-recovery drill runbook — release gate 22 (increment 1.7 L5)

| | |
|---|---|
| Status | **Draft runbook, not executed.** The drill needs: the dev cell and its DR region (B-03), a named SRE and an independent observer (PO question 9), and the blocking decisions in §3 |
| Gate | RELEASE_GATES 22: "DR drill meets RTO/RPO for AZ and region loss (NFR-AVL-03/04) using replica tenant keys". Evidence: a DR drill report (`DR_DRILL_REPORT_TEMPLATE.md`) signed by the SRE and an independent observer |
| Targets | NFR-AVL-03/04/05, ADR-0024 §4 and rev 2 |
| Data | **Synthetic tenants only.** No real customer data or evidence is used or created (CLAUDE.md §6) |

## 1. Targets under test

| Scenario | RTO | RPO (business state) | RPO (evidence objects) |
|---|---|---|---|
| AZ or component loss | 1 h | ≤ 15 min (PITR); near zero with Multi-AZ | 0 for acknowledged writes (S3 in-region) |
| Region loss | 12 h (rebuild the cell in the DR region from IaC, with replica tenant keys) | 1 h with replicated RDS backups (ADR-0024 rev 5). AWS states no delay, so this drill has to show it | Cross-region replication of the evidence bucket only, never quarantine |

ADR-0024 rev 2 sets how data is encrypted in the DR region:
- Replicated database backups, business and checkpoint, use the DR database key.
- Objects, secrets, encrypted columns, checkpoints and traces use the per-tenant replica keys.

For each RPO the report states two values:
- the **measured** value, from markers (§3.6);
- the **analytic worst case**, which is the largest age of the latest restorable time seen in the DR region during the 24 h
  before the drill.

## 2. Roles

| Role | Who | Duty |
|---|---|---|
| Drill lead (SRE) | *Named by the PO (question 9)* | Runs the steps |
| Independent observer | *Named by the PO; not on the SRE team* | Chooses T0, witnesses every measurement, holds the acknowledged-marker log, signs the report |
| Security on-call | *Named* | Watches the C- and S- alarms; confirms that no guard was weakened |
| PO | Product owner | Approves the drill window and acknowledges the result. Pass or fail is computed from the measured values (§8), not decided by any person |

## 3. Preconditions (all must be met before starting)

1. **Infrastructure.**
   - The cell and DR region exist from IaC in the same geography (B-03, ADR-0024 §1).
   - What the DR region holds before the drill is written down, and matches what would exist on a
     real region loss: replica keys, replicated evidence bucket, database backups, ECR replica,
     state backend. Only that may be pre-provisioned.
2. **Keys.**
   - Tenant keys are multi-region, with replicas carrying the reviewed `tenant-replica` policy and
     `psc:key-class=tenant` (`infrastructure/policies/kms/`). Alarm S-12 is green.
3. **Blocking decisions, recorded before the drill:**
   - a. **Post-restore audit procedure:** ADR-0017 amendment 2, approved 2026-12-16 (D-19), **not
     yet implemented**. The anchor bucket, approvers' keys and CloudTrail bucket are in a third
     region of the geography, so the region isolation of §5.1 exempts that region.
     - It starts a new chain epoch, takes the restore point from AWS evidence, and recomputes
       recoverable batches.
     - It commits to the unanchored tail before any migration, and fences the old timeline.
     - It writes a deterministic restore record, approved by two KMS signatures bound to named people through an approver registry.
     - Without it, check C4 cannot pass after a lossy restore.
   - b. **Dedicated restore role.** Restore must not run as the IaC deployer, which can read every
     tenant's database data through the cell database key (KMS README). The restore role must be
     audited and covered in THREAT_MODEL.
   - c. **Replication roles** for S3 evidence and Secrets Manager connector secrets into the DR
     region (KMS README, still open). Without them, C2 and the connector-secret part of C5 cannot pass.
   - d. **Internal CA and CRL in the DR region.** The CA is AWS Private CA in general-purpose mode
     with a complete CRL (ADR-0018 amendment 2), so the DR region needs the CA and the CRL copy
     path. Without them every internal
     listener answers 503 once the grace ends (alarm S-05).
   - e. **DR copies of everything the rebuild needs:** the DR region's own signing keys, with their
     public keys already published (KMS keys here are not multi-region, so there is no copy of the primary's),
     container images (ECR
     replication), the IaC state backend (`infrastructure/README.md` §4), CI access, and the
     tenant-directory and DNS switch.
   - f. **What a restore needs in the DR region:** settings, subnet groups, security groups and log groups. The restore call
     must name the settings and log exports itself (ADR-0017 amendment 2, point 6). Today only `modules/data` makes them,
     together with two new, empty databases, so they need a module of their own first.
     The steps that bring a restored database under the code (`infrastructure/README.md`, "The database modules") must have been tried.
   - g. **The master password after a restore.** (Only `psc-database-setup` may read it; ADR-0014 amendment 4. A restored database has a new secret, so `modules/database-setup` needs its ARN first. Of that job only `check` may run before the epoch row, and like 3h its login counts as a foreign session.) AWS changes this password by itself, which the audit restore would report as
     `RESTORE_REBUILD_CHANGE` today. Decided: a change on AWS's own schedule is no mismatch (ADR-0017 amendment 6, point 7). The code follows with increment B.
   - h. **The batcher's login before the epoch row.** Step 4a needs it, but the verifier would report it as `RESTORE_REBUILD_SESSION`. To decide with increment B (ADR-0017 amendment 6, residuals).
4. **Backups.** The replication of both databases' backups (business and checkpoint)
   has run for 24 h: D-07 green. Evidence replication is healthy: D-06 green.
5. **Synthetic tenants.** At least three, with assessments, evidence versions, encrypted columns,
   synthetic connector secrets, AI checkpoints and audit batches:
   - one tenant is **offboarded after the last snapshot copy** (its keys scheduled for deletion);
   - one has a membership **revoked** after the last snapshot copy, together with a cancelled agent
     run and a revoked pack.
6. **RPO markers.**
   - A marker job writes one business record per tenant every 60 s. The time comes from the **database server** (`now()` in the insert), not from the
     client.
   - The job appends each acknowledged marker id and server time to a log held **outside both
     regions** (the observer's copy, or the log-archive account).
   - The newest surviving marker gives the measured RPO. There must be no holes below it.
7. **Inventory.** Recorded before T0:
   - row counts per tenant for the key tables of both databases;
   - evidence object keys with SHA-256;
   - the latest audit batch id and Merkle root per chain;
   - the security-relevant changes of the last 24 h (used by C9).
8. **Verifier.** The audit verifier passes with 0 mismatches on the source (gate 7).
9. **Approval.** The drill window and a cost cap are approved. The observer is present. Alarm
   notifications are routed to the drill channel.
10. **Evidence hygiene (§9)** is set up before anything is captured.

## 4. Scenario A — AZ or component loss

1. **T0 (failure injected).**
   - The observer picks T0 at random within the window. The drill lead does not choose it.
   - Inject ungraceful failures:
     - a forced Multi-AZ failover (reboot with failover);
     - an AZ fault: stop that AZ's nodes without draining them, through an approved fault-injection
       action;
     - kill the Core pods in that AZ.
   - T0 is the CloudTrail `eventTime` of the first injection call.
2. **T1 (service restored)** is the first probe time, from the probe logs in the log archive, at
   which both locations pass the smoke path:
   - sign in, open an assessment, upload a synthetic document;
   - the document passes scan, parse and DLP (pipeline listener), then an AI tool call (tool
     listener).
3. **RTO = T1 − T0** (target ≤ 1 h).
4. **RPO.** Newest surviving marker per tenant compared with T0 (target ≤ 15 min; expect near
   zero). Report the worst tenant.
5. Run the checks in §6.

## 5. Scenario B — region loss

1. **Isolate the primary region before anything else.**
   - Attach a deny on `aws:RequestedRegion = <primary>` (an SCP or permission boundary on the
     drill's deploy and runtime roles).
   - Deny network routes to primary-region endpoints.
   - From now on, **any call to the primary region** (CloudTrail) is a deviation and fails the
     scenario. That includes KMS primary keys, S3, Secrets Manager, ECR, CI, state, CA/CRL, signing
     keys and the tenant directory.
2. **T0 (region declared lost).** The observer chooses the time; it is taken from the CloudTrail
   time of the isolation call. Stop all compute in the primary region. Do not touch or delete the
   primary's data: this is a drill, not a deletion.
3. **Rebuild.** Apply the IaC for the DR region using the DR state backend and the dedicated
   restore role (§3.3b, §3.3e). Record each stage time from logs: network, EKS, S3, SQS, Cognito
   pool and IdPs, CA/CRL. **Do not** run migrations or deploy Core yet (step 4a).
4. **Databases.**
   - Restore the business **and** the checkpoint database from the backups replicated to this region
     (`modules/data-copy`), with the parameter group, subnets, security group, log exports and settings of `modules/data`.
     A restore does not take them over by itself. **Name IAM database authentication as switched on for the business database in the restore call:** AWS leaves it off by default, and switching it on later is a change in the rebuild window, which means starting again. The same holds for the managed master password and every other setting: nothing is applied to a restored database before its epoch row. Give each the next generation in its name, never an old name.
   - Record the latest restorable time of each: it bounds the database RPO.
   - For a point-in-time restore, the tool issues an explicit `RestoreToTime`. It derives the
     available recovery points itself from AWS; operators supply none (ADR-0017 amendment 2,
     points 3–5).
4a. **Audit restore procedure** (ADR-0017 amendment 2, point 8). It is a resumable state machine and
    runs before any migration job and before Core is deployed:
    - anchor the pending batches: run the batcher program once with `anchor-pending` (exit 0 = all anchored) and set to the **restored** database, compared by a second person because a wrong anchor stays: on RDS `PSC_DB_URL` with its new address and, before that, its resource ID in the role (`database_resource_id` of `modules/audit-batcher`, ADR-0017 amendment 6); locally a database whose `psc.cluster_id` is a local or test one. It runs as `psc-audit-batcher` in a workload of its own, because the restore role may not write anchors.
      The regular batcher stays at zero replicas until the epoch row exists; its program also refuses to seal a restored database before that (ADR-0017 amendment 6).
      Until decision 3h is made, the verifier reports this login as a mismatch;
      It must have finished without failures or conflicts before the restore tool starts, so that its audit events lie below X0;
    - record X0 and H;
    - check the restored cluster's configuration (pgaudit, `track_commit_timestamp`, IAM database authentication on, log exports,
      no prepared transactions);
    - collect the evidence;
    - prepare the check of the fence: as the batcher, repeat the create-only write of an **existing** anchor **of the
      current epoch**. It must answer 412;
    - fence the old timeline: set `current_epoch = "none"` in the cell's root of `modules/audit-anchors`
      and apply it as `psc-iac-deployer` of the log-archive account (C-04 is expected). Check that only the bucket
      policy changes. Then send the very same request again. Only the change from 412 to 403 shows the fence: an anchor of
      another epoch, a wrong role or a missing header gives 403 without any fence. Repeat for 10 minutes after the last
      answer other than 403, because S3 spreads a policy with a delay (time and order of these checks to be confirmed
      in a test account). Never try a new name: without the fence it would stay locked for years as a false anchor.
      If the current epoch has no anchor yet, compare the bucket's live policy with the rendered one and wait 10 minutes;
    - list the anchors, and list them once more before the epoch row: nothing may have been added;
    - recover batches with `to_xid ≤ X0`;
    - take the tail commitment;
    - write the record body and collect two registry-bound approvals;
    - insert the epoch row, then unfence: set `current_epoch` to the new epoch and apply.

    Only then run migrations and deploy Core. The epoch must be declared within 4 h of the restore event (alarm D-09, `RESTORE_STALE`). CloudTrail evidence still pending validation does not hold Core back; the verifier reports `RESTORE_EVIDENCE_PENDING` until it validates.
5. **Keys.**
   - Core decrypts in the DR region through the replica tenant keys: encrypted columns, connector
     secrets, evidence objects.
   - The AI service still has no KMS access: a planted negative test must trigger S-03.
   - The offboarded tenant's replica keys are pending deletion and unusable.
6. **Identity (ADR-0024 §5).** Federated users sign in after the IdPs are re-registered from IaC.
   Local users must reset their passwords and re-enrol MFA; this is expected (see C10).
7. **Before reopening access**, run C9 and C10.
8. **T1 (service restored)** is the first probe time at which the smoke path of §4.2 passes in the
   DR region.
9. **RTO = T1 − T0** (target ≤ 12 h). **RPO** from the newest surviving marker per tenant (target
   ≤ 1 h). Report the worst tenant and the analytic worst case.
10. Run the checks in §6.
11. **Fail back or tear down** using the approved teardown procedure.
    - Failing back to the primary cluster runs the audit restore procedure again on that cluster
      (ADR-0017 amendment 2, point 11), and the drill's epoch becomes superseded.
    - Teardown removes the drill-restored DR compute and databases only. It never touches the replica keys, the replicated evidence
    bucket or the log archive. No primary data is deleted before the observer signs.

## 6. Checks after each scenario (all must pass)

| # | Check | Pass criterion |
|---|---|---|
| C1 | Row counts per tenant, both databases, against the inventory | Equal, minus only rows written after the RPO point |
| C2 | Evidence ↔ database consistency, both directions | Every object up to the RPO point is present with the same hash. Rows pointing to objects that are not there, and objects with no row, are listed and explained by the RPO gap. No quarantine objects are replicated. After a restore in the same region, uploads made after the restore point are unknown to the sweep: confirm that S3's one-day rule removed their originals and parser output (ADR-0010 amendment 10) |
| C3 | Tenant isolation | A synthetic user of tenant A sees nothing of tenants B or C over the API; RLS and the cross-tenant suite pass in the restored cell |
| C4 | Audit chain (ADR-0017 amendment 2, §3.3a) | 0 mismatches up to the restore point. Every anchor beyond it is recovered, lost or superseded as recorded. The new epoch and the fail-back epoch verify, including the tail commitment. Expected alarms only: D-02 while evidence is pending, D-09 for the restore and failover events (Scenario A's exempt failover included), C-04 for the fence, and C-06 for the batcher's new resource ID |
| C5 | Keys | Replica keys decrypt. No key policy differs from the reviewed template. No guarded KMS call outside the drill plan (S-02 history). No call to the primary region in Scenario B |
| C6 | Session limits and listeners | `SHOW statement_timeout` / `lock_timeout` on Core's pools as configured (L1). The pipeline and tool listeners accept current certificates and refuse a revoked one (L4) |
| C7 | Network policy | Reachability gate: AI cannot reach the business database or the internet; only the reviewed flows work (L2) |
| C8 | Alarms | Every alarm that should have fired did, and returned to OK. No C- or S- alarm the drill plan does not explain |
| C9 | Security changes after the restore point | Every security-relevant change between the restore point and T0 is listed and re-applied before access reopens. The source is the log archive (CloudTrail, pgaudit, workforce IdP logs, platform log groups), not the anchors, which hold roots only. Examples: revoked sessions, memberships and roles, guest invitations, agent-run cancel tombstones (1.5d), pack revocations and advisories, tenant offboarding. The tenant offboarded after the snapshot stays deleted and its deletion attestation stays true. Cancelled agent runs do not resume from checkpoints, and business state stays authoritative over checkpoints |
| C10 | Identity rebuild | Users are mapped by (issuer, subject), with no account linking by email (TM-59). Tokens from the old pool are refused. MFA re-enrolment requires a verified reset. Workforce/admin identity works, and token signing keys and JWKS are available in the DR region |

## 7. Abort criteria

Abort, restore the primary and record the reason if any of these happens:
- real customer data is touched, or a non-drill tenant is affected;
- data is written outside the geography;
- a security guard (SCP, key policy, NetworkPolicy, RLS, the region isolation of §5.1) has to be
  weakened to proceed;
- tenant isolation fails (C3), or revoked access reappears (C9);
- a C- or S- alarm fires that the drill does not explain;
- the cost cap is exceeded;
- the observer withdraws.

An aborted drill is reported as **aborted**, with the reason.

## 8. Result

Pass or fail is computed from the measured values: a scenario passes only if RTO and RPO (worst
tenant) meet the targets and every check passes. A drill that misses a target is reported as
failed. Values are never adjusted after the observer signs.

## 9. Evidence handling

Keep the following:
- the timeline, with times from CloudTrail and the probe logs;
- the IaC plans as JSON with sensitive values masked;
- snapshot ids and times;
- the marker query results and the observer's acknowledged-marker log;
- the verifier output;
- the alarm history;
- smoke-path logs.

Never keep HAR files or screenshots of tokens. Before storing, redact `Authorization` headers,
cookies and presigned-URL signatures, then run the secret scanner and DLP over the bundle.

Store the evidence in a restricted location under Object Lock, never in the repository. The
report lists each artefact with its SHA-256.
