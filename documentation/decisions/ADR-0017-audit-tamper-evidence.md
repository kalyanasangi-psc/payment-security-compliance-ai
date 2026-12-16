# ADR-0017 — Tamper-evident audit: Merkle batches anchored to Object Lock

| Status | Proposed · rev 3 · 2026-11-30 (AR-28 applied); approved through Checkpoint B (D-03); amendment 1 approved 2026-12-01; amendment 2 **proposed** 2026-12-16 |
|---|---|
| Sources | P04-S21, P12-S62, M-15, M-05 |

**Decision.**
1. Audit events are inserted freely (no per-row chaining, so no write serialisation). Application roles have INSERT only; UPDATE/DELETE are revoked and blocked by trigger.
2. Every **5 minutes** a batcher computes a Merkle root per tenant over new events, chains it to the tenant's previous root, and writes it to an **S3 Object Lock (compliance mode)** bucket in the **log-archive account**. A **platform chain** covers platform-level events (pack publication, admin actions, support access, key operations).
3. Migrations and owner-role sessions run only through a break-glass procedure that raises an alert; any change between anchors is detected at the next verification.
4. A verifier recomputes roots daily and alerts on mismatch.
5. **Tenant deletion:** audit records are reduced to non-content metadata (actor id, event type, object ids and hashes, timestamps), retained 7 years on the legal basis of record-keeping, and this is stated in the deletion attestation.
6. Non-production uses Object Lock **governance mode** with short retention to avoid long-lived cost.
**Alternatives.** Per-row hash chain (write bottleneck); QLDB (end of support — verify).
**Requirement impact.** FR-PROV-04, NFR-SEC-06/07.
**Consequences.** Time source: AWS Time Sync; UTC.

**Rev 3 · 2026-11-30 (SR-16).** (1) Batches are cut at a **snapshot horizon** (the oldest in-progress transaction at batch time), so late-committing rows are anchored in the next batch. (2) Leaves are **salted per-field commitments**; content fields can be removed at tenant deletion without changing leaf hashes. (3) Anchors use deterministic keys with conditional writes (`If-None-Match: *`) in the Object Lock bucket. (4) The **verifier runs in the log-archive account** against a read-only replica. (5) Leaves also include hashes of `requirement_status` history rows, `approval` rows and issued-report digests. (6) **pgaudit** logs owner/break-glass sessions to Firehose → Object Lock storage. (7) SCP denies deletion of security log groups and retention reductions. Residual: an insider with owner rights can still fabricate events within one 5-minute window; break-glass alerts and pgaudit make this detectable.

**Amendment 1 · 2026-12-01 (increment 1.3b, approved with the 1.3b plan).** Implementation decisions for Phase 1.
- **Covered records.** Tenant chains (`tenant:<uuid>`) cover `audit_event`, `requirement_status_history` and `lifecycle_history`; the platform chain covers `platform_audit_event`. Review and approval decisions are covered through their audit events (`decideReview` records actor, decision and step-up evidence). Issued-report digests join when reports exist.
- **Batch boundary.** Each audited row carries `txid xid8` and `salt uuid`. A BEFORE INSERT trigger always sets them (`pg_current_xact_id()`, `gen_random_uuid()`) and the row's own timestamp (`now()`), so callers cannot backdate a row or choose its salt. A batch covers `previous to_xid ≤ txid < horizon`, where the horizon is `pg_snapshot_xmin(pg_current_snapshot())` at batch time. Every transaction below the horizon has finished, so a late-committing row lands in a later batch. xid8 never wraps. A chain with no new rows writes no batch.
- **Format `psc-audit-v1`** (L(x) = 4-byte big-endian length ‖ UTF-8 bytes; field names ordered by their bytes):
  - field salt `HMAC-SHA256(key = row salt (16 bytes), "psc-audit-field-salt-v1" ‖ L(name))`, so each field can later lose its value and its salt independently;
  - field commitment `SHA-256("psc-audit-field-v1" ‖ field salt ‖ L(name) ‖ L(value))`, over canonical text values (timestamps as integer epoch microseconds, finite by CHECK; `jsonb::text`; lower-case UUIDs; decimal integers; a null value is encoded as the length 0xFFFFFFFF with no bytes);
  - leaf `SHA-256(0x00 ‖ L(table) ‖ L(row key) ‖ commitments in field-name order)`;
  - node `SHA-256(0x01 ‖ left ‖ right)`, odd node promoted; leaves ordered by table name, then primary key (numeric for `seq`, PostgreSQL uuid byte order for `id`); the empty tree is `SHA-256("")`. Text is hashed as UTF-8 and both batcher and verifier refuse a non-UTF8 database;
  - chained root `SHA-256("psc-audit-chain-v1" ‖ prev chained root (32 zero bytes for the first) ‖ L(chain) ‖ batch_no ‖ from_xid ‖ to_xid ‖ leaf_count (8-byte big-endian each) ‖ merkle root)`.
  Removing a content field later (tenant deletion) keeps the leaf: its commitment is stored in its place.
- **Roles.** The batcher connects as `psc_audit`: read-only on the audited tables through policies `TO psc_audit`, insert on `audit_batch`, and setting `anchored_at` once. The verifier connects as `psc_audit_verifier`: read-only. Neither has any other access, and no owner policy or definer function is added.
- **Anchors.** An `AnchorStore` port with deterministic keys `chains/<chain>/<batch_no, 12 digits>.json` and create-only writes. Phase 1 uses a local write-once directory. The S3 Object Lock (compliance mode) adapter with `If-None-Match: *` in the log-archive account replaces it in 1.7. A batch row is committed before its anchor is written; unanchored batches are completed on the next run. An existing anchor that differs from its batch is reported, never overwritten.
- **Verifier.** A separate command (`auditVerify`) recomputes every chain from the database and checks it against the batch rows and the anchors: contiguous batch numbers and xid ranges, Merkle roots, chained roots, an anchor for every batch and a batch for every anchor. Exit 0 = verified, 1 = mismatch, 2 = environment error. Daily scheduling and alerting, the log-archive account, pgaudit and the SCPs remain in 1.7.
- **Liveness and residuals (after the 1.3b security review).** The verifier also reports `CHAIN_MISSING` (a tenant with audited rows but no chain) and `UNBATCHED_BACKLOG` (finished rows left unbatched longer than a limit, default 15 minutes), so a stalled or disabled batcher cannot hide changes. Any open transaction with an xid, in any role, holds the horizon back; the verifier then reports `HORIZON_STALLED` for committed rows older than the limit that are still above it. `psc_app` gets `idle_in_transaction_session_timeout` (60 s); idle and transaction-age limits for every login role, statement and lock timeouts for `psc_audit`, and `max_prepared_transactions = 0` are to be enforced in IaC (open blocker for the production release gate). Residuals: an insider with owner rights can still alter rows in the window before they are anchored (the batch interval plus the backlog limit; a held-back horizon is reported, not prevented), and in Phase 1 the local anchor directory can be deleted by someone with file-system access (detected as missing anchors; prevented by Object Lock in 1.7). The batcher runs inside Core with its own credentials until it moves to its own deployment in 1.7.
- **Operations (after re-review 2).** The batcher holds a session-level advisory lock across per-chain commits, so it needs a direct or session-pinned database connection, never a transaction-mode pooler. The lock key is public and `pg_try_advisory_lock` is executable by every role; a session holding it stops batching, which the batcher logs after three consecutive misses and the verifier reports as a backlog (revoking PUBLIC execute on the advisory-lock functions is an IaC option for 1.7). Anchor-store adapters report every failure as `IOException`, so one failing anchor or chain never stops the others. Only `psc_audit` may write `anchorAuditBatch` events, and the database sets each batch's `created_at`.



## Amendment 2 — Audit chains across a database restore (**Proposed · 2026-12-16; needs product-owner approval**)

| | |
|---|---|
| Status | **Proposed.** Draft rev 4, after three independent security reviews. Nothing is implemented. It is a blocking precondition of the gate 22 DR drill (`operations/DR_DRILL_RUNBOOK.md` §3.3a, §5 step 4a) |
| Supersedes | Amendment 1, "Roles": "no owner policy or definer function is added". That still holds for `psc_audit` and `psc_audit_verifier`. Amendment 2 adds one definer function for `psc_audit_restore` (point 13) |
| Sources | ADR-0017 rev 3 and amendment 1, ADR-0024, ADR-0030 §2, RELEASE_GATES 7 and 22, THREAT_MODEL TM-24/TM-62, `AuditBatcher` (`runOnce`, `anchorPending`, `batch`), `AuditSources` (boundary cap), `AuditVerifier`, `AnchorStore`, `LocalAnchorStore`, `AnchorDocument`, `AuditBatchStore`, V6 (`audit_batch`, `stamp_audit_batch`, `restrict_audit_role_events`) |

### Problem

A database restore that loses committed rows breaks the chains as built, because the anchors live
in the log-archive account and are not restored with the database.

- **Orphan anchors.** Batches sealed after the restore point are gone from `audit_batch`, while
  their anchors remain. The verifier reports `BATCH_ROW_MISSING`.
- **Colliding batches.** `AuditBatcher` continues from the restored database's last batch. It
  commits new, immutable batches over different rows. Each gets `EXISTS_DIFFERENT` (`Audit anchor
  differs from its batch`), stays unanchored and is retried every run. Once its numbers pass the
  old anchors, the chain advances, but with permanent epoch-0 mismatches.
- **Reused transaction ids.** `xid8` values are reused across the two timelines.
- **Failed gates.** Gate 7 and DR check C4 then fail permanently, which pushes operators towards
  weakening the verifier.

### Which events run the procedure

The CloudTrail event decides, never a person. The procedure runs only for the cluster that becomes
the cell's database (`target_cluster`). Restores used only for forensics never start an epoch.

- **Always run the procedure:**
  - every restore from a snapshot or recovery point;
  - every point-in-time restore;
  - every Aurora Global unplanned failover or detach-and-promote;
  - every promotion of an asynchronous replica;
  - every blue/green switchover;
  - every restore from S3 or logical copy that becomes the writer.

  A logical copy breaks the xid layout, so it gets an epoch with an empty recovery step.
- **Exempt, provided the batcher pre-check (point 7) and one verifier run then pass:**
  - RDS Multi-AZ failover;
  - Aurora failover within a cluster;
  - a planned Aurora Global switchover.
- **Any other event** that changes the writer fails closed: batching stops for all chains (point 7).
  The verifier reports `RESTORE_UNDECLARED` until either the procedure has run or a recorded
  product-owner decision classifies the event.

### Decision

**1. Chain epochs.**
- **Numbering.** Every chain gains an epoch number. Today's chains are epoch 0, and their rows and
  anchor keys are unchanged. The key form `e0000/` is forbidden.
- **A new epoch.** Each procedure run starts one new epoch for all chains of the database. Its
  number is the maximum of the epochs found in three places, plus 1:
  - the anchor store's `chains/` keys;
  - the anchor store's `restores/*/body.json` records;
  - the database.
- **`audit_epoch`.** A new insert-only table holds `epoch`, `restore_id`, `record_body_key`,
  `record_body_sha256`, `restore_point`, `restore_event_time`, `next_xid_at_restore` (X0) and
  `tail_horizon`, plus `target_cluster`. The database sets `created_at`.
- **New columns on `audit_batch`.**
  - `epoch` and `cut_at`, set by a BEFORE INSERT trigger: epoch from the newest `audit_epoch` row,
    `cut_at` from the batcher's horizon time (point 2).
  - `restore_id`: null for normal batches.
  - For a restore insert (`session_user = psc_audit_restore`), `cut_at` and `epoch` are copied
    from the verified anchor and `restore_id` is set. `created_at` stays `now()`.
- **Keys and constraints.**
  - Primary key `(chain, epoch, batch_no)`. Within an epoch `batch_no` restarts at 1.
  - A CHECK ties `anchor_key` to the row's epoch.
- **Anchors.** New anchor keys are `chains/<chain>/e<epoch, 4 digits>/<batch_no, 12 digits>.json`.
  The anchor document stays `psc-audit-v1`, extended for epochs ≥ 1 with `epoch` and `cutAt` (epoch
  microseconds). The V6 `algorithm` CHECK is unchanged.
- **Conflict events.** Anchor-conflict events carry `epoch` in `details`. Their unique index
  includes `coalesce(epoch, 0)`.

**2. `cutAt` is the horizon time.** The batcher records the time at which it takes the horizon as
each batch's `cut_at`. The horizon is taken inside each chain's transaction, so `cut_at` never
trails the cut by the length of a whole run.

**3. The restore point R comes from evidence, never from a person.**
- **Snapshot or recovery point.** R is the source's original creation time, read by the tool and
  again by the verifier, independently:
  - from AWS Backup recovery-point metadata; or
  - from `DescribeDBClusterSnapshots` plus the `CopyDBClusterSnapshot` events. Automated snapshots
    have no create event, so their describe record is the source.
- **Point-in-time restore.** The tool always issues an explicit `RestoreToTime`, never "latest
  restorable", and R is that time. CloudTrail carries cluster identifiers; the tool resolves them
  to resource ids using evidence from the same time.
- **Promotions.** R is the newest commit timestamp in the promoted database (`track_commit_timestamp`
  on, point 6). It is derived after X0 and H are recorded (point 8, step 1), so the derivation is
  not circular.
- **Source and target.** The source must be the production cluster's resource id, or an AWS Backup
  recovery point in a locked vault. The restored cluster must be `target_cluster`.
- **Content checks.** These are mismatches if they fail:
  - no audited row below H may carry a commit timestamp later than R plus a few seconds
    (`RESTORE_CONTENT_AFTER_POINT`);
  - no audited row may have a commit timestamp after the restore event, or an `xmin` at or above
    X0, before the epoch row (`RESTORE_REBUILD_WRITE`).

**4. CloudTrail evidence.**
- **What the tool collects.** The tool collects the log files and digest files. It stores them by
  hash, beside the record.
- **What the verifier checks.** The verifier runs in the log-archive account. It validates the
  digest-file signatures itself, against pinned CloudTrail public keys, and follows the digest chain
  itself. It also checks that each kept file equals the object at the same key in the
  organisation-trail bucket.
- **Pending evidence.** Digest files arrive with a delay of up to about an hour. Until the
  verifier has validated them, the boundary reports `RESTORE_EVIDENCE_PENDING`, a mismatch. Core
  may still start after the epoch row (point 8, step 8).
- **Ordering rules.**
  - Event ids are unique across epochs.
  - The restore event is later than the newest epoch anywhere, including superseded epochs and
    abandoned bodies.
  - The restore event is at most **4 h** before `audit_epoch.created_at`. A later declaration
    gives `RESTORE_STALE`, so an old restore cannot be reused months later.
- **Tool exit codes:** 0 = declared, 1 = refused, 2 = environment error.

**5. The loss bound.**
- **The rule.** R must be the newest recovery point of **any** type that existed for that source
  when the restore call was made. The tool and the verifier derive the set of recovery points
  themselves from AWS (point 3); it is never supplied by an operator.
  - **Point-in-time restore:** R must lie within a configured maximum lag of the restore event
    time. The lag is measured in the account per engine, and 15 minutes is proposed.
  - **Promotion:** the per-engine RPO applies. That is 1 minute with Aurora PostgreSQL managed RPO
    (`rds.global_db_rpo`). For asynchronous RDS replicas, it is the replica lag observed in the
    evidence.
- **Excessive loss.** Choosing an older point, or a type that loses more, is
  `RESTORE_LOSS_EXCESSIVE`, unless a separate product-owner approval in the record accepts it.
- **Measured RPO.** The measured RPO (from R to the failure) is reported separately against
  NFR-AVL-04.

**6. Restored cluster configuration.** The tool refuses to proceed unless the restored cluster
matches IaC:
- the parameter group, with pgaudit loaded and `track_commit_timestamp` on;
- the CloudWatch log exports;
- no prepared transactions (`pg_prepared_xacts` empty).

The configuration is recorded as evidence.

**7. The batcher fails closed on a restored or unknown database.**
- **When.** A restored cell starts with batching disabled. Batching also stops for **all chains**
  when:
  - the pre-check finds any chain behind;
  - the cluster identity is unknown;
  - the cluster is not `target_cluster` for the current epoch.
- **Where the pre-check runs.** It runs at the start of `runOnce`, before `anchorPending`.
- **What it checks.**
  - Each run, per chain: a HEAD request for the anchor at head + 1.
  - Hourly: a full listing of all chains' keys.
  - Any anchor in an epoch at or above the database's current epoch that lies beyond the head
    stops batching. So does any run of anchors beyond the head that is not contiguous. The batcher
    then logs `Audit chain <chain> is behind its anchors: restore detected` (alarm D-09).
- **Delivery.** The pre-check ships before or with the S3 anchor adapter (gap G-09). Until then,
  batching outside local/test is refused anyway (`AuditBatchJob`).
- **Anchoring during a restore.** A separate anchor-only entry point (`anchorPendingOnly`) serves
  step 2 of point 8. It is not `runOnce`.

**8. The procedure.** It is a resumable state machine keyed by `restore_id`. Each step records its
completion in the record body's working copy, and a retry resumes from the last completed step.
No other writer touches the database until step 8.
1. **Evidence.** Record X0 (the restored cluster's next xid) and H (the horizon) before anything
   else. Then check the configuration (point 6), collect the evidence and derive R (points 3–5).
   The tool refuses if any committed audited row lies at or above H.
2. **Anchor pending.** Under supervision, `anchorPendingOnly` anchors the surviving batches that
   were never anchored. The record lists them.
3. **Fence.** The fencing actor fences the old timeline: a named IaC role, separate from the
   restore role and from the bucket-policy writer.
   - **How.** The batcher's IAM allowlist covers only `chains/*/e<current>/*`, where `current` is
     an approved IaC variable. Setting it to the new epoch (not yet writable) fences every earlier
     epoch in one change.
   - **Evidence.** The CloudTrail event is kept.
   - **Expected side effects.** Writes to fenced prefixes are expected to return 403. Alarms C-04
     and C-09 are expected for this change and are listed in the record.
4. **List.** List the anchors: all chains, all epochs, all versions.
5. **Recover** batches (point 9).
6. **Tail commitment.** Per chain, record the Merkle root of the rows in `[tail start, H)`. The tail
   starts at the last recovered batch's `to_xid`, or, if nothing was recovered, at the last
   surviving batch's `to_xid` (0 if the chain never had a batch). The tail start is always ≤ X0 ≤ H.
7. **Record body and approvals** (point 10).
8. **Epoch row.** Insert the epoch row and write `declareAuditEpoch`.
   - **Unfence** the new epoch for the batcher only, through the same IaC variable.
   - **Then** migrations, Core and batching may start.
   - **Pending evidence.** Evidence still pending validation keeps the boundary in
     `RESTORE_EVIDENCE_PENDING` (point 4). It does not hold the service down, so Scenario A's 1 h
     RTO stays possible.

   **Resume rule.** If an epoch row for this `restore_id` exists, only the unfence remains.

**9. Recover what can be recomputed.**
- **Scope.** Only batches of the database's current epoch, and only those with `to_xid ≤ X0`. A
  batch above X0 can contain xids that the new timeline reuses, so it is never recovered. It is
  lost; its rows that still exist are covered by the tail and by the new epoch.
- **Recovered batches.** The tool takes each anchor beyond the last surviving batch, in order.
  Each anchor whose batch can be recomputed becomes a recovered batch. The tool inserts the batch
  row, checks the anchor by GET and compare, and sets `anchored_at`, all in one transaction. The row
  carries the anchor's `cutAt` and the `restore_id`.
- **Lost batches.** The first anchor that does not reproduce, and every anchor after it, are lost
  in restore. Each must have `cutAt` after R. In epoch 0, where `cutAt` does not exist, the anchor
  creation time is used instead (residual).
- **Data test.** If every xid in a lost batch's range is committed in the restored database
  (`pg_xact_status`), the batch must reproduce whatever its `cutAt`; otherwise
  `LOST_BATCH_MISMATCH`.
- **Cut before R.** A non-reproducing anchor cut at or before R is also `LOST_BATCH_MISMATCH`.

**10. The restore record and its approvals.**
- **The record body.** It lives at `restores/<restore id>/body.json`, written create-only, with
  deterministic content. It holds:
  - restore id, new epoch, restore type and target cluster;
  - R, X0, H and the restore event time;
  - the hashes of the evidence and of the configuration;
  - per chain: the last surviving batch, the anchored pending batches, the recovered batches, and
    the lost batches (key, chained root, `toXid`, `cutAt`, anchor creation time);
  - per chain: the tail start and its commitment;
  - superseded epochs and abandoned bodies;
  - the fencing evidence and the expected alarms;
  - the incident that justified the restore (ticket and summary);
  - any loss-bound approval.
- **Approvals.** Two approvers each sign `SHA-256(body)`. Their signatures are separate
  create-only objects: `restores/<restore id>/approvals/<approver id>.sig`. On retry, an existing
  valid signature is accepted.
- **Approver keys.** These are bound to people through an **approver registry** that lists key ARN,
  public key and pseudonymous workforce id. It is kept in IaC and mirrored as a locked object,
  outside the restore role's control. Each key policy allows `kms:Sign` only to that person's
  federated principal, with MFA.
- **What the verifier checks.**
  - The signatures verify against the registry.
  - The `kms:Sign` CloudTrail events show two distinct principals, neither of them the operator
    who ran the tool.
  - The approvers attest the incident too, so an unnecessary restore cannot be approved silently.

**11. Restores back past an epoch, and abandoned bodies.**
- **Listing.** The new body lists every epoch the database no longer knows (superseded) and every
  abandoned body (key and hash).
- **How they are reported.** The verifier reports them as information, `EPOCH_LOST_IN_RESTORE` and
  `RESTORE_RECORD_SUPERSEDED`, not as `EPOCH_GAP` or `RESTORE_RECORD_UNBOUND`.
- **Anchors in superseded epochs** are lost as a whole. Their creation times must be after R.

**12. The anchor store** (S3, Object Lock compliance mode, versioning on).
- **Production controls.** A bucket policy and an SCP:
  - deny `s3:DeleteObject` and `s3:DeleteObjectVersion`;
  - deny `PutObject` without `If-None-Match: *`;
  - deny `PutBucketLifecycleConfiguration`, `PutBucketVersioning` and `PutBucketReplication`
    except through the IaC role;
  - require delete-marker replication off on any replication rule.

  Writes are allowed only under `chains/` (the batcher, current epoch) and `restores/` (the restore
  role). Non-production governance-mode buckets keep their cleanup.
- **Creation time** is the `LastModified` of the key's oldest version, in the bucket where it was
  first written. Whether a replica's time can count is decided with open question 1.
- **Version listing.** The verifier lists object versions. More than one version, or a delete
  marker, is `ANCHOR_VERSIONED`.
- **D-09** needs CloudTrail S3 data events on the anchor bucket (write events). This is a cost item.

**13. Roles.**
- **`psc_audit_restore`** is a PostgreSQL login role, used only by the tool. It may:
  - read the audited tables and `audit_batch`;
  - insert recovered batch rows and set their `anchored_at`;
  - insert into `audit_epoch`;
  - write `declareAuditEpoch` through one definer function. The restriction checks `session_user`;
    `anchorAuditBatch` stays reserved to `psc_audit`.
- **IAM roles stay separate.** The IAM role that performs the restore (DR runbook §3.3b) and the
  fencing actor are both separate from it.
- **Nobody else creates epochs.** Neither Core nor `psc_audit` can create them.
- **D-09** fires on any `audit_epoch` insert, by any role.

**14. Verifier checks.** The verifier recomputes every chain per epoch.
- **Mismatches** (exit 1):
  - `BATCH_ROW_MISSING`: any anchor without a batch row that a valid record does not list as lost
    or superseded. This covers the current epoch too. "Created before R" only makes an anchor
    ineligible to be listed as lost.
  - `RESTORE_RECORD_MISSING`, `RESTORE_RECORD_INVALID` (schema, hashes, approvals, registry, sign
    events), `RESTORE_RECORD_MISMATCH`.
  - `RESTORE_UNPROVEN`, `RESTORE_EVIDENCE_PENDING`, `RESTORE_STALE`, `RESTORE_UNDECLARED`.
  - `RESTORE_LOSS_EXCESSIVE`, `RESTORE_CONTENT_AFTER_POINT`, `RESTORE_REBUILD_WRITE`.
  - `LOST_BATCH_MISMATCH`, `TAIL_MISMATCH` (exactly `[tail start, H)`), `EPOCH_LINK_MISMATCH`.
  - Any `EPOCH_GAP` or `RESTORE_RECORD_UNBOUND` that point 11 does not explain.
  - `BATCH_IN_UNKNOWN_EPOCH`, `ANCHOR_VERSIONED`.
  - `ANCHOR_AFTER_EPOCH`: an anchor in a fenced epoch created after the fence time.
- **Information:** `LOST_IN_RESTORE`, `RECOVERED_IN_RESTORE`, `EPOCH_LOST_IN_RESTORE`,
  `RESTORE_RECORD_SUPERSEDED`.
- **Warnings list:** a separate list, which includes local mode (point 18).

**15. The epoch link and the first batch.**
- **Where it starts.** The first new-epoch batch of each chain starts at `from_xid` = tail start.
- **What it chains from.** `SHA-256("psc-audit-epoch-v1" ‖ chained root of the chain's last
  recovered or surviving batch in any earlier epoch (32 zero bytes only if the chain never had a
  batch) ‖ L(chain) ‖ epoch (8-byte big-endian) ‖ SHA-256(record body))`.
- **Splits.** Normal boundary-cap splits are allowed.

**16. The pause, and gate 7.**
- **Time limit.** At most 4 h from the restore event time. After that, P1 escalation (D-09) and
  `RESTORE_STALE`.
- **Liveness during the pause.** Liveness findings during the pause are mismatches like any other.
  There is **no manual override**.
- **Effect on gate 7.**
  - A real lossy restore therefore restarts gate 7's 30-day zero-mismatch window, once the boundary
    verifies.
  - A boundary that passes every check is not itself a mismatch.
  - This proposal also asks for that wording to be added to RELEASE_GATES gate 7. That is a
    gate-text change and needs approval with this amendment.

**17. C4, the DR drill and tenants.**
- **C4.** "0 mismatches up to R; every anchor beyond it recovered, lost or superseded as recorded;
  tail and new epoch verify". The drill report lists every boundary.
- **Tenant exports** show the boundary, R and the lost interval, never another tenant's chain id.
- **Offboarded tenants.** A tenant offboarded after R comes back with the restored database. Its
  deletion is re-applied (DR check C9).

**18. Local anchor directory** (Phase 1, development and tests only). The layout is the same. File
times and a CloudTrail stub stand in for the evidence. Checks that need real evidence are reported
as `UNVERIFIABLE_LOCALLY` warnings, never as passes.

**19. Alarms.**
- **D-09 (P1)** fires on:
  - the pre-check log line;
  - any `audit_epoch` insert;
  - writes under `restores/`;
  - the RDS restore, promotion and failover events of point "Which events" (EventBridge or
    organisation trail);
  - a pause beyond 4 h.
- **C-04** also covers `DeleteObject`, unconditional `PutObject`, lifecycle, versioning and
  replication changes on the anchor bucket.

### Why this design

Every anchor ever written is kept. Every batch the restored database can prove, and can no longer
be confused with, is recovered. People cannot decide the facts:
- R, the source, the target and the available recovery points come from AWS. The verifier rederives
  them, and it validates CloudTrail itself.
- The declaration must follow the restore within hours.
- The restored cluster's configuration is checked.
- Writes during the rebuild are detected from the data itself.
- Approvals are bound to named people.

Amendment 1 is unchanged for epoch 0.

### Alternatives considered

- **Replay lost batches from anchors.** Impossible: anchors hold roots only. Recomputation
  (point 9) is the part that works.
- **Continue numbering in the same epoch.** Rejected: conflicts stay ambiguous and xid ranges
  overlap.
- **Delete or hide orphan anchors.** Denied by policy (point 12).
- **Manual sign-off.** Rejected: it invites weakening the verifier.

### Residuals and limits

- **Events after R are lost.** Only the roots of their batches survive.
- **Window before the tail commitment.** Between the restore and the tail commitment, changes are
  detected from commit timestamps and xids (`RESTORE_REBUILD_WRITE`). That relies on
  `track_commit_timestamp`, and on the configuration check. It covers modifying writes; a
  `DELETE` leaves no new tuple, so it is detected only if the row was in a recovered batch or the
  tail. pgaudit remains a second control. TM-24 and TM-62 record this.
- **Epoch 0 has no `cutAt`.** A non-reproducing epoch-0 batch is judged by anchor creation time
  and the data test.
- **Trusted inputs.** Snapshot contents (AWS-managed, DR database key) and `target_cluster`
  (configuration controlled by the IaC deployer) are trusted.
- **Collusion.** Two approvers, plus someone able to restore production for a real incident, can
  erase up to the newest available recovery point's loss. Anything beyond that needs a recorded
  product-owner approval.
- **AWS behaviour still to verify in the account:**
  - default parameter group and log exports on restored clusters;
  - `LastModified` on replicas;
  - snapshot creation time across copies;
  - policy evaluation order against `If-None-Match`;
  - `track_commit_timestamp` and `pg_xact_status` on the chosen engine (HLD-O7);
  - `LatestRestorableTime` lag;
  - Aurora Global replay and RPO.

### Implementation sketch (after approval; not part of this amendment)

1. **Migration.**
   - `audit_epoch`.
   - On `audit_batch`: the trigger-set `epoch` and `cut_at`, `restore_id`, the anchor-key CHECK and
     the new primary key.
   - The conflict index with `coalesce(epoch, 0)` and `details.epoch`.
   - `psc_audit_restore` with narrow grants, plus the `declareAuditEpoch` definer function checking
     `session_user`.
   - `track_commit_timestamp` in the IaC parameter group.
2. **Code.**
   - `AuditBatchStore` keyed by epoch.
   - Horizon and `cut_at` taken per chain transaction.
   - `AnchorStore` and `LocalAnchorStore` patterns, plus `restores/`.
   - `AnchorDocument` with `epoch` and `cutAt`.
   - The pre-check and `anchorPendingOnly`.
   - The verifier codes and the warnings list.
3. **An `auditRestore` command:** the point-8 state machine, with exit codes 0/1/2.
4. **S3 and IAM:** the point-12 policies, the epoch allowlist variable, data events and version
   listing.
5. **Tests.**
   - **Normal recovery:** recovery, including a quiet tenant whose batch was cut after R with
     `to_xid > X0` (must be lost, not recovered).
   - **Restore-point and evidence abuse:** a forged R; an excessive loss; a stale restore event; a
     promotion R from commit timestamps; forged CloudTrail files; a self-made approver key.
   - **Tampering:** rows deleted before R; rows after R; a write during the rebuild; an
     owner-deleted current-epoch batch row.
   - **Epochs and fencing:** a restore past an epoch; a late old-timeline anchor; a delete marker.
   - **Crashes:** a crash at every procedure step, with resume.

### Open questions for approval

1. **Region.** Where is the anchor bucket's home region, and where is its DR copy? A region
   outside both cell regions is proposed. The same answer is needed for the approvers' KMS keys and
   the organisation CloudTrail bucket, given Scenario B's isolation of the primary region.
2. **Approvers.** Who are the two approvers for a restore: the platform security lead and the SRE
   lead, or the key-offboarding approvers?
3. **Tenant notice.** Should affected tenants be notified actively (as a security notification),
   or only through their audit exports?
4. **Point-in-time lag.** What maximum lag between a point-in-time restore's R and its event time
   is acceptable? 15 minutes is proposed.
