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
| Status | **Proposed.** Draft rev 3, after two independent security reviews; nothing implemented. A blocking precondition of the gate 22 DR drill (`operations/DR_DRILL_RUNBOOK.md` §3.3a, §5 step 4a) |
| Supersedes | In amendment 1, "Roles": "no owner policy or definer function is added". That stays true for `psc_audit` and `psc_audit_verifier`, but amendment 2 adds one definer function for `psc_audit_restore` (point 12) |
| Sources | ADR-0017 rev 3 and amendment 1, ADR-0024, ADR-0030 §2, RELEASE_GATES 7 and 22, THREAT_MODEL TM-24/TM-62, `AuditBatcher` (`runOnce`, `anchorPending`, `batch`), `AuditSources` (boundary cap), `AuditVerifier`, `AnchorStore`, `LocalAnchorStore`, `AnchorDocument`, `AuditBatchStore`, V6 (`audit_batch`, `stamp_audit_batch`, `restrict_audit_role_events`) |

### Problem

A database restore that loses committed rows breaks the chains as built, because anchors live in the
log-archive account and are not restored.

- **Orphan anchors.** Batches sealed after the restore point are gone from `audit_batch`, but their
  anchors remain, so the verifier reports `BATCH_ROW_MISSING`.
- **Batch numbers collide.** `AuditBatcher` continues from the restored database's last batch. It
  commits new, immutable batches over different rows. Each gets `EXISTS_DIFFERENT`
  (`Audit anchor differs from its batch`), stays unanchored and is retried every run. Once its
  numbers pass the old anchors, the chain advances with permanent epoch-0 mismatches.
- **xid reuse.** `xid8` values are reused across the two timelines.
- **Gates.** Gate 7 and DR check C4 then fail permanently, which pushes operators towards
  weakening the verifier.

### Which events run the procedure

The event type in CloudTrail decides, never a person:

- **Always run the procedure:** every restore from a snapshot or recovery point, every
  point-in-time restore (PITR), every Aurora Global unplanned failover or detach-and-promote, and
  every promotion of an asynchronous replica. This includes restores that lose only rows that were
  never anchored, because the record documents those losses too.
- **Exempt, provided the batcher pre-check (point 6) and one verifier run then pass:** RDS
  Multi-AZ failover, Aurora failover within a cluster, and a planned Aurora Global switchover. If
  either check fails, the procedure runs.

### Decision

**1. Chain epochs.**
- Every chain gains an epoch number. Today's chains are epoch 0, with unchanged rows and anchor
  keys. The key form `e0000/` is forbidden, so a batch never has two keys.
- A procedure run starts one new epoch for all chains of the database. Its number is max(epochs in
  the anchor store, epochs in the database) + 1.
- The epoch is recorded in a new insert-only table, `audit_epoch`. It holds `epoch`, `restore_id`,
  `record_body_key`, `record_body_sha256`, `restore_point`, `tail_horizon` and `target_cluster`.
  The database sets `created_at`.
- `audit_batch` gains `epoch`, which a BEFORE INSERT trigger sets from the newest `audit_epoch`
  row, never `psc_audit`. Its primary key becomes `(chain, epoch, batch_no)`, and within an epoch
  `batch_no` restarts at 1.
- New anchor keys are `chains/<chain>/e<epoch, 4 digits>/<batch_no, 12 digits>.json`.
- The anchor document stays format `psc-audit-v1`, extended for epochs ≥ 1 with two fields:
  - `epoch`;
  - `cutAt`: the batch's database-set `created_at`, in epoch microseconds.

  The V6 `algorithm` CHECK is unchanged. Anchor-conflict events carry `epoch` in `details`, and
  their unique index includes it.

**2. The restore point R comes from evidence, never from a person.**
- **Snapshot or recovery point:** R is the original creation time of the source snapshot, or the
  recovery point's time. It comes from the `CreateDBClusterSnapshot` / `CopyDBClusterSnapshot`
  events (source ARN included), or from the AWS Backup recovery-point metadata, kept as evidence.
- **PITR:**
  - R is the `restoreTime` request parameter.
  - With "latest restorable time", R is the `LatestRestorableTime` kept from a describe call made
    just before the restore. The interval from it to the event time is uncertain, and
    recomputation (point 5) decides.
- **Promotions** (Aurora Global unplanned failover, replica promotion): R is derived from the data.
  It is the latest of `audit_batch.created_at` and the audited rows' own database-set timestamps
  below the tail horizon. It is bounded by the failover event time and the 1-minute RPO.
- **Source and target.** The source must be the production cluster's resource id, or an AWS Backup
  recovery point in a locked vault. The restored cluster's identifier in the event's response must
  equal `target_cluster`.
- **Content check, for every type:** no audited row below the tail horizon may carry a timestamp
  later than R plus a few seconds (`RESTORE_CONTENT_AFTER_POINT`).

**3. CloudTrail evidence** is checked once, by the restore tool, and kept.
- **What is checked:**
  - each log file is validated against the trail's digest chain;
  - event ids are unique across epochs;
  - the restore event lies after the previous epoch's creation, after R, and before this epoch.
- **What is kept.** The log files, the digests and any kept describe output are stored by hash
  beside the record. The daily verifier re-checks those hashes and never calls `LookupEvents`.
- **Tool exit codes:**
  - 0: declared;
  - 1: refused (a check failed);
  - 2: environment error (e.g. CloudTrail unreachable).

**4. The loss bound.**
- R must equal the newest recovery point available when the restore call was made:
  - the newest completed cross-region snapshot copy;
  - for PITR, the `LatestRestorableTime` at that moment;
  - for promotions, within the 1-minute RPO of the failover.
- Choosing an older point is `RESTORE_LOSS_EXCESSIVE`, a mismatch, unless a separate
  product-owner approval in the record accepts it.
- The measured RPO (R to the failure time) is reported separately and judged against
  NFR-AVL-04, not here. A routine region-loss restore therefore passes, while a deliberately early
  point does not.

**5. Recover what can be recomputed.** This covers the database's current epoch only. Anchors in
later epochs that the database no longer knows are superseded (point 9).
- **Order.** The tool takes each anchor beyond the database's last surviving batch, in order.
- **Recovered.** Each anchor whose batch can be recomputed from the restored database becomes a
  recovered batch:
  - the tool inserts the identical batch row;
  - it checks the anchor by GET and compare;
  - it then sets `anchored_at` itself. Recovered rows never pass through `anchorPending`.
- **Lost.** The first anchor that does not reproduce, and every anchor after it, are lost in
  restore. Each must have `cutAt` after R. In epoch 0 there is no `cutAt`, so the anchor's creation
  time is used, and the residual is recorded.
- **Mismatch.** A non-reproducing anchor cut at or before R is `LOST_BATCH_MISMATCH`.

**6. The batcher fails closed on a restored database.**
- **Default.** A restored cell starts with batching disabled until the procedure completes.
- **Pre-check.** It runs at the start of `runOnce`, **before** `anchorPending`. Per chain it reads
  the anchor at the database's head + 1, and on a slower cycle (hourly) it lists every chain's
  keys.
- **What makes a chain behind.** Any anchor in an epoch at or above the database's current epoch
  that is beyond the head stops that chain. So does an anchor run that is not contiguous beyond the
  head. The batcher logs `Audit chain <chain> is behind its anchors: restore detected` (alarm D-09).
- **Delivery order.** The pre-check ships before or with the S3 anchor adapter (gap G-09). Until
  then, batching outside local/test is refused anyway (`AuditBatchJob`).
- **Target cluster.** The batcher refuses to write in epoch *e* unless its configured cluster is
  `target_cluster`.

**7. The procedure, in this order.** No other writer touches the database until step 8.
1. **Evidence.** Collect and validate the evidence (points 2 and 3), and derive R.
2. **Anchor pending batches.** Under supervision, the batcher role anchors any surviving batches
   that were not yet anchored. The record lists them.
3. **Fence.** Revoke write access to every `chains/` prefix in epochs at or above the database's
   current epoch, for the old timeline and for the batcher, through the role or bucket policy. Keep
   the CloudTrail event. From then on, writes to fenced prefixes are **expected to be denied (403)**.
   The tool's own GETs are unaffected.
4. **List.** List the anchors: all chains, all epochs, all versions.
5. **Recover** batches (point 5).
6. **Tail commitment.** Per chain, record the Merkle root of the rows in `[last recovered to_xid,
   H)`, where H is the horizon at this moment. It is stored in the record as `tail_horizon`.
7. **Record body.** Write the record body and collect the approval signatures (point 8).
8. **Epoch row.** Insert the epoch row and write the platform event `declareAuditEpoch` through the
   definer function. Unfence the new epoch's prefixes for the batcher only. Then migrations, Core
   and batching may start.

**8. The restore record.**
- **Body.** It sits at `restores/<restore id>/body.json`, written create-only, with deterministic
  content. It holds:
  - restore id, new epoch, restore type, target cluster, R, the evidence hashes (point 3);
  - per chain: the last surviving batch, the batches anchored in step 2, the recovered batches, and
    the lost batches with key, chained root, `toXid`, `cutAt` and anchor creation time;
  - per chain: the tail commitment and H;
  - superseded epochs and abandoned record bodies (point 9);
  - the fencing evidence;
  - any loss-bound approval.
- **Approvals.** Each approver signs `SHA-256(body)` with their own KMS key, stored as a separate
  create-only object at `restores/<restore id>/approvals/<approver id>.sig`. Two approvers are
  needed (two-person rule, as in ADR-0030 §2), named by pseudonymous workforce ids. Their public
  keys are kept with the record, so signatures stay verifiable after key retirement.
- **Retry after a crash.** The tool first reads any existing body for the same restore id. If that
  body still matches the database and the store, the tool reuses it and its approvals. If it does
  not, the tool writes a new body under a new restore id and lists the old one as abandoned.

**9. Restores back past an epoch, and abandoned bodies.**
- The new body lists every epoch the database no longer knows (superseded) and every abandoned body
  (key and hash). The verifier reports them as information: `EPOCH_LOST_IN_RESTORE` and
  `RESTORE_RECORD_SUPERSEDED`. They are not `EPOCH_GAP` or `RESTORE_RECORD_UNBOUND` mismatches.
- Anchors in superseded epochs are lost in restore as a whole. Their creation times must be after R.

**10. The anchor store** (S3, Object Lock compliance mode, versioning on).
- **In production:**
  - the bucket policy and an SCP deny `s3:DeleteObject` and `s3:DeleteObjectVersion`;
  - they deny `PutObject` without `If-None-Match: *`;
  - writes are allowed only under `chains/` (batcher role, unfenced prefixes) and `restores/`
    (restore role);
  - the SCP also denies `PutBucketLifecycleConfiguration` and `PutBucketVersioning` on the bucket,
    because lifecycle rules can add delete markers that bucket policies do not stop.

  Non-production governance-mode buckets keep cleanup.
- **Creation time** is the `LastModified` of a key's oldest version, in the bucket where it was
  first written. A replica's time counts only if open question 1 places that bucket in a region
  lost with the cell. That is decided with the answer, after verifying how replication sets
  `LastModified`.
- **Verifier version check.** The verifier lists versions: more than one version, or a delete
  marker, is `ANCHOR_VERSIONED`.
- **Alarms.** D-09 needs CloudTrail S3 data events on the anchor bucket (write events only; a cost
  item).

**11. Fencing the old timeline.** Point 7, step 3 covers every epoch at or above the database's
current epoch. An anchor in a fenced epoch created after the epoch row is `ANCHOR_AFTER_EPOCH`.
`target_cluster` comes from configuration that the IaC deployer controls, which is a residual.

**12. Roles.**
- `psc_audit_restore` is a PostgreSQL login role, used only by the restore tool. It may:
  - read the audited tables and `audit_batch`;
  - insert recovered batch rows, and set their `anchored_at`;
  - insert into `audit_epoch`;
  - write `declareAuditEpoch` through one definer function (action reserved to this role;
    `anchorAuditBatch` stays reserved to `psc_audit`).
- It is separate from the AWS IAM role that performs the restore (DR runbook §3.3b).
- Neither Core nor `psc_audit` can create epochs.

**13. Verifier checks across an epoch boundary.** The verifier recomputes every chain per epoch.

These are mismatches (exit 1):
- `BATCH_ROW_MISSING`: an anchor created before R without its batch. **Checked first.** Tolerance
  in the permissive direction is only a few seconds of clock difference.
- `RESTORE_RECORD_MISSING`, `RESTORE_RECORD_INVALID`: schema, hashes, approvals or evidence wrong.
- `RESTORE_RECORD_MISMATCH`: the record's lists differ from the actual anchors in key, root,
  `toXid`, `cutAt` or creation time.
- `RESTORE_UNPROVEN`: R is not derived from the evidence; wrong source or target; an event id is
  reused.
- `RESTORE_LOSS_EXCESSIVE`: point 4.
- `RESTORE_CONTENT_AFTER_POINT`: point 2.
- `LOST_BATCH_MISMATCH`: point 5.
- `TAIL_MISMATCH`: the verifier recomputes exactly `[last recovered to_xid, H)` against the
  commitment, whatever the batch boundaries.
- `EPOCH_LINK_MISMATCH`.
- `EPOCH_GAP` or `RESTORE_RECORD_UNBOUND`: not explained by point 9.
- `BATCH_IN_UNKNOWN_EPOCH`, `ANCHOR_AFTER_EPOCH`, `ANCHOR_VERSIONED`.

These are information: `LOST_IN_RESTORE`, `RECOVERED_IN_RESTORE`, `EPOCH_LOST_IN_RESTORE`,
`RESTORE_RECORD_SUPERSEDED`.

The report has a separate **warnings** list (point 17).

**14. The epoch link and the first batch.**
- The first new-epoch batch of each chain starts at `from_xid` = the last recovered (or surviving)
  batch's `to_xid`, the start of the tail.
- It chains from `SHA-256("psc-audit-epoch-v1" ‖ chained root of the chain's last recovered or surviving batch in any earlier epoch (32 zero bytes only if the chain never had a batch) ‖ L(chain) ‖ epoch (8-byte big-endian) ‖ SHA-256(record body))`.
- Batches may be split by the normal boundary cap. The tail check (point 13) does not depend on
  where the splits fall.

**15. The pause.**
- The 4-hour limit starts at the restore event time. Past it, P1 escalation (D-09).
- Until the epoch row exists, liveness findings (`UNBATCHED_BACKLOG`, `HORIZON_STALLED`) stay
  **mismatches**. The C4 and gate 7 evidence explains them by reference to the record. No "pause"
  marker exists that could hide findings.
- Core stays down until step 8 (point 7), so no row escapes the tail commitment.

**16. Gate 7, C4 and tenants.**
- A boundary that passes point 13 is not a mismatch. Gate 7 evidence and the drill report list
  every boundary with its record and its recovered, lost and superseded items.
- C4 reads: "0 mismatches up to R; every anchor beyond it recovered, lost or superseded as
  recorded; tail and new epoch verify".
- Tenant exports show the boundary, R and the lost interval, never another tenant's chain id.
- A tenant offboarded after R comes back with the restore. Its deletion is re-applied under DR check C9.

**17. The local anchor directory** (Phase 1, development and tests only). The layout is the same.
File times and a CloudTrail stub stand in for the evidence. Checks that need real evidence are
reported as `UNVERIFIABLE_LOCALLY` warnings, never as passes.

**18. Alarms.** D-09 (P1) fires on:
- the pre-check log line;
- `audit_epoch` inserts (pgaudit for `psc_audit_restore`);
- writes under `restores/`;
- a pause beyond 4 h.

C-04 also covers `DeleteObject`, unconditional `PutObject`, `PutBucketLifecycleConfiguration` and
`PutBucketVersioning` on the anchor bucket.

### Why this design

Every anchor ever written is kept, and every batch the restored database can prove is recovered.

People cannot decide the facts:
- R, the source and the target come from evidence;
- the loss is bounded by the recovery points actually available;
- promotions derive R from the data;
- the content is checked against R;
- the old timeline is fenced off before anything is listed;
- the rebuild is covered by a tail commitment taken before any other writer runs.

The approvers confirm facts that the verifier checks again every day. Amendment 1 is unchanged for
epoch 0.

### Alternatives considered

- **Replay lost batches from anchors.** Impossible: anchors hold roots only. Recomputation
  (point 5) is the part that works.
- **Continue numbering in the same epoch.** Rejected: ambiguous conflicts and overlapping xid ranges.
- **Delete or hide orphan anchors.** Denied by policy (point 10).
- **Manual sign-off.** Rejected: it invites weakening the verifier.

### Residuals and limits

- **Events after R are lost.** Only the roots of their batches survive.
- **The rebuild window.** Between the restore and the tail commitment, changes cannot be detected
  through the chain; pgaudit is the only control there. Between the commitment and the first new
  batch, they are detected. The window is longer than the normal 5 minutes (TM-24, TM-62).
- **Epoch 0 has no `cutAt`.** A batch cut before R but anchored after it is judged by the anchor's
  creation time.
- **Trust in AWS and configuration.** Snapshot contents are trusted (AWS-managed, DR database key).
  `target_cluster` is trusted configuration.
- **Collusion.** Two approvers plus someone able to restore production can erase up to the newest
  available recovery point's loss. Choosing an older point needs a recorded product-owner approval.
- **Prepared transactions.** Leftover prepared transactions in a restored database hold the horizon
  back. `max_prepared_transactions = 0` is an IaC item (`infrastructure/README.md` §3).
- **AWS behaviours to verify in the account:**
  - `LatestRestorableTime` lag;
  - `LastModified` on replicas;
  - whether bucket policy is evaluated before `If-None-Match`;
  - lifecycle delete markers;
  - snapshot-copy source attributes in CloudTrail;
  - KMS signature randomness;
  - Aurora Global failover replay times.

### Implementation sketch (after approval; not part of this amendment)

1. **Migration.**
   - `audit_epoch`, the trigger-set `epoch`, and the new primary key;
   - `epoch` added to the anchor-conflict index and its details;
   - `psc_audit_restore` with its narrow grants, including UPDATE `anchored_at`;
   - the `declareAuditEpoch` definer function and its action restriction;
   - review of the column-level insert grants on `audit_batch`.
2. **Code.**
   - `AuditBatchStore` keyed by epoch;
   - the `AnchorStore`, `LocalAnchorStore` and verifier key patterns, plus `restores/`;
   - `AnchorDocument` gains `epoch` and `cutAt`;
   - the pre-check placed before `anchorPending`;
   - the verifier codes of point 13 and a warnings list.
3. **An `auditRestore` command** that runs the point-7 procedure, with exit codes 0, 1 and 2.
4. **S3:** the bucket policy and SCP of point 10, data events, and version listing.
5. **Tests**, using a simulated lossy restore. They cover:
   - recovery;
   - a forged R and an excessive loss;
   - promotion R derived from the data;
   - rows deleted before R;
   - rows after R left in the database;
   - a change during the rebuild;
   - a restore back past an epoch;
   - a late old-timeline anchor;
   - a delete marker;
   - a crash at each procedure step, with the retry reusing or abandoning the body;
   - a non-contiguous anchor beyond the head.

### Open questions for approval

1. Where is the anchor bucket's home region, and where is its DR copy? A region outside both cell
   regions is proposed. The answer also decides which `LastModified` counts in a region loss, and
   how the drill's region isolation exempts the store.
2. Who are the two approvers for a restore: the platform security lead plus the SRE lead, or the
   key-offboarding approvers?
3. Should affected tenants be notified actively (as a security notification) or only through their
   audit exports?
