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
| Status | **Proposed.** Draft for approval (rev 2 after an independent security review); nothing implemented. It is a blocking precondition of the gate 22 DR drill (`operations/DR_DRILL_RUNBOOK.md` §3.3a) |
| Sources | ADR-0017 rev 3 and amendment 1, ADR-0024 (regional cells, DR), ADR-0030 §2, RELEASE_GATES 7 and 22, THREAT_MODEL TM-24, `AuditBatcher`, `AuditVerifier`, `AnchorStore`, `LocalAnchorStore`, `AnchorDocument`, `AuditBatchStore`, V6 `audit_batch` |

### Problem

A database restore that loses committed rows breaks the chains as built, because anchors live in
the log-archive account and are not restored. Such restores are: a snapshot copy in the DR region,
point-in-time recovery (PITR), an Aurora Global unplanned failover, or promoting an asynchronous
replica.

- **Batches vanish but anchors remain.** Batches sealed after the restore point are gone from
  `audit_batch`, but their anchors remain. The verifier reports `BATCH_ROW_MISSING`.
- **New batches collide with old anchors.** `AuditBatcher` continues from the restored database's
  last batch, whether anchored or not. It commits new, immutable batches N+1, N+2, … over different
  rows. Each gets `EXISTS_DIFFERENT` (log line `Audit anchor differs from its batch`), stays
  unanchored and is retried every run. Once its numbers pass the old anchors the chain advances
  again, but epoch-0 `ANCHOR_MISMATCH` entries remain permanently.
- **Transaction ids repeat.** The restored database hands out `xid8` values that the lost timeline
  also used.
- **Gate 7 and C4 fail.** Gate 7 ("0 mismatches over 30 days") and DR check C4 then fail
  permanently. That pushes operators towards weakening the verifier or misreporting the drill.
- **Unanchored losses leave no trace.** A restore that loses only rows never anchored leaves no
  trace in the anchors at all. The procedure below records it anyway.

### What is not a restore

- **RDS Multi-AZ failover** (synchronous) and **Aurora failover within a cluster** (shared
  storage) lose no committed rows.
- **This is never decided by hand.** After any failover the batcher pre-check (point 5) and one
  verifier run must both pass. Only then does the event count as "not a restore". Otherwise the
  procedure applies.

### Decision

1. **Chain epochs.** Every chain gains an epoch number.
   - Today's chains are epoch 0, with unchanged rows and anchor keys. The form `e0000/` is
     forbidden, so a batch never has two keys.
   - A lossy restore starts one new epoch for all chains of the database. Its number is
     **max(epochs in the anchor store, epochs in the database) + 1**. A restore back past an
     earlier epoch therefore never reuses a number.
   - The epoch is recorded in a new insert-only table `audit_epoch`, with columns `epoch`,
     `restore_id`, `restore_record_key`, `restore_record_sha256`, `restore_point` and
     `target_cluster`. The database sets `created_at`.
   - `audit_batch` gains `epoch`, set by a BEFORE INSERT trigger from the newest `audit_epoch` row,
     never by `psc_audit`. Its primary key becomes `(chain, epoch, batch_no)`. Within an epoch
     `batch_no` restarts at 1, and xid ranges are compared only within the epoch.
   - New anchor keys are `chains/<chain>/e<epoch, 4 digits>/<batch_no, 12 digits>.json`. The anchor
     document gains an `epoch` field for epochs ≥ 1.
2. **The restore point comes from AWS, never from people.** The restore tool takes the restore
   point R from validated CloudTrail evidence (point 8):
   - **PITR:** the `restoreTime` request parameter, or the event time when the latest restorable
     time was used.
   - **Snapshot:** the original creation time of the source snapshot. For a copy, that is the
     original's time, not the copy's.
   - **Aurora Global unplanned failover, or replica promotion:** the secondary's last replayed
     commit time, captured from the database before promotion and stored with the evidence.

   The restore source must be the production cluster's resource id, or an AWS Backup recovery point
   in a locked vault. The restored cluster's identifier in the event's response must equal the
   cluster the batcher is configured for (`target_cluster`).
3. **Commit to the tail first.** The restore tool runs before any migration, before Core starts
   and before the IaC deployer touches the database. Per chain, it records the Merkle root of every
   row from the last surviving batch's `to_xid` up to the current horizon. The first batch of the
   new epoch must reproduce exactly these rows, so a change made during the rebuild is detected.
4. **Recover what can be recomputed.**
   - **Background.** A batch cut at or before R has all its rows below its `to_xid`. All of them had
     finished by then, and the restored database still holds them.
   - **Method.** The tool takes each anchor beyond the last surviving batch, in order, and
     recomputes it from the restored database. While anchors reproduce, the tool re-inserts the
     identical batch rows, whose anchor writes then return `EXISTS_SAME`. These are **recovered**
     batches.
   - **Truly lost batches.** Only the first anchor that does not reproduce, and every anchor after
     it, may be lost in restore. Each of those must have been written after R.
5. **The batcher fails closed on a restored database.**
   - **Pre-check.** Each run, before batching, the batcher lists the anchor prefix once (starting
     after the last key it saw). If any anchor exists in an epoch at or above the database's
     current epoch beyond the database's highest batch, or there is a gap, it does not batch that
     chain. It logs `Audit chain <chain> is behind its anchors: restore detected`.
   - **When batching resumes.** Only once the procedure completes. A restored cell starts with
     batching **disabled** until then.
   - **Order of delivery.** This pre-check is delivered **before or with** the S3 anchor adapter
     (gap G-09). Until then, batching outside local/test is refused anyway (`AuditBatchJob`).
   - **Fencing.** The batcher refuses to write epoch *e* unless its configured database cluster is
     the record's `target_cluster`.
6. **The restore record.** It is written create-only, at a key chosen by restore id
   (`restores/<restore id>.json`), before the epoch row; `audit_epoch.restore_record_key` points
   to it. Its content is deterministic: no wall-clock time; the time of writing is the object's
   own. It holds:
   - the restore id, the new epoch, the restore type, the target cluster and the restore point R,
     with the CloudTrail evidence of point 8;
   - per chain: the last surviving batch (epoch, number, chained root), the recovered batches, and
     the batches lost in restore. Each lost batch is listed with its key, chained root, `toXid` and
     the creation time of its anchor (point 7);
   - per chain: the tail commitment of point 3;
   - the **fencing evidence**: the CloudTrail event that revoked the old timeline's write access to
     the anchor prefix (point 10);
   - the approvals: each approver signs the record's hash with their own KMS key (workforce
     identity, two-person rule as in ADR-0030 §2). Approvers are named by pseudonymous workforce ids.
7. **The anchor store** (S3, Object Lock compliance mode, versioning on). These rules close the
   gaps that versioning leaves open:
   - **Bucket policy and SCP:**
     - deny `s3:DeleteObject` and `s3:DeleteObjectVersion` to everyone, so no delete markers can
       hide anchors;
     - deny `PutObject` without the `If-None-Match: *` condition, so no newer version can shadow a
       key;
     - allow writes under `chains/` only to the batcher role, and under `restores/` only to the
       restore role.

     Alarm C-04 is extended to every `DeleteObject` and every unconditional `PutObject`.
   - **Creation time** is the `LastModified` of the **oldest version** of the key, in the bucket
     the anchor was first written to. A replica's time never counts.
   - **Location.** The anchor bucket's home region and its DR copy (replication to the DR region or
     a third region) must be decided. The DR drill's region-isolation deny must explicitly exempt
     the anchor store (DR runbook §5.1). This is an open question below.
8. **CloudTrail evidence.** It is checked once, at epoch creation, then kept:
   - **What is checked:**
     - the log file holding the restore event, verified against the trail's digest chain (log file
       integrity validation);
     - the event id is unique across all epochs;
     - the event time is after the previous epoch's creation, after R, and before this epoch's
       creation.
   - **What is kept.** The log file and its digest are stored, by hash, beside the record. The daily
     verifier re-checks those hashes; it never calls `LookupEvents`, which keeps only 90 days.
   - **CloudTrail unreachable** at creation is an environment error (exit 2), not a mismatch.
9. **Bounded loss.** If R is earlier than the restore time minus the RPO target (1 h for region
   loss) plus a tolerance, the verifier reports `RESTORE_LOSS_EXCESSIVE` (a mismatch). It stays
   one unless a separate product-owner approval, recorded in the record, accepts it. A
   point-in-time restore cannot quietly erase days of history.
10. **Fencing the old timeline.** Before the record is written, the restore procedure revokes the
    old timeline's write access to the anchor prefix, through the role or bucket policy. Its
    CloudTrail event goes in the record. An epoch *e−1* anchor created after the epoch row is
    `ANCHOR_AFTER_EPOCH`. This covers an in-region PITR whose source still runs, and a "lost" region
    that comes back.
11. **Roles.**
    - `psc_audit_restore` is a PostgreSQL login role used only by the restore tool. It may:
      - read the audited tables and `audit_batch` (to recompute, and for the tail commitment);
      - insert recovered batch rows identical to their anchors;
      - insert into `audit_epoch`;
      - write one platform audit event through a dedicated definer function.
    - It is **separate** from the AWS IAM role that performs the restore (DR runbook §3.3b), so
      performing a restore and declaring it stay apart.
    - Neither Core nor `psc_audit` can create epochs.
12. **Verifier checks across an epoch boundary.** The verifier recomputes every chain per epoch.
    At each boundary it reports the following as mismatches (exit 1):
    - `RESTORE_RECORD_MISSING`: an epoch row with no record.
    - `RESTORE_RECORD_UNBOUND`: a record with no epoch row, e.g. after a crash or a later restore.
    - `RESTORE_RECORD_INVALID`: schema, hash or approval signatures wrong.
    - `RESTORE_RECORD_MISMATCH`: lost or recovered lists that differ from the actual anchors in
      key, chained root, `toXid` or creation time.
    - `RESTORE_UNPROVEN`: CloudTrail evidence or digest invalid, R not derived from it, wrong source
      or target, or the event id reused.
    - `RESTORE_LOSS_EXCESSIVE`: point 9.
    - `LOST_BATCH_MISMATCH`: an anchor before the first non-reproducing one that does not reproduce,
      or a lost anchor created before R.
    - `TAIL_MISMATCH`: the first new-epoch batch differs from the tail commitment.
    - `EPOCH_LINK_MISMATCH`: point 13.
    - `EPOCH_GAP`: missing epoch numbers.
    - `BATCH_IN_UNKNOWN_EPOCH`: a batch in an epoch with no epoch row.
    - `ANCHOR_AFTER_EPOCH`: point 10.
    - `ANCHOR_VERSIONED`: a key with more than one version, or a delete marker.
    - `BATCH_ROW_MISSING`, as today: a batch missing from the database whose anchor was created
      before R. **Check order matters:** this check comes first, and no clock tolerance in the
      permissive direction is allowed beyond a few seconds of S3/database clock difference.

    These are information, not mismatches: `LOST_IN_RESTORE` (a correctly listed lost anchor) and
    `RECOVERED_IN_RESTORE` (a recovered batch). The report has a separate warnings list; local
    stores report `UNVERIFIABLE_LOCALLY` there (point 16).
13. **Epoch link.** The first batch of epoch *e* in each chain chains from
    `SHA-256("psc-audit-epoch-v1" ‖ chained root of the chain's last surviving or recovered batch in any earlier epoch (32 zero bytes only if the chain never had a batch) ‖ L(chain) ‖ epoch (8-byte big-endian) ‖ restore record SHA-256)`.
    Its `from_xid` is that batch's `to_xid` (zero only if the chain never had a batch). A chain
    that was quiet in the last epoch keeps its history.
14. **The pause, and liveness.** Batching may stay paused for at most **4 h**; past that, P1
    escalation. While a restore is approved and in progress, `UNBATCHED_BACKLOG` findings for rows
    covered by the tail commitment are warnings. After the epoch exists, normal liveness rules apply.
15. **Gate 7, C4 and tenants.**
    - A restore that passes point 12 is not a mismatch.
    - The gate 7 evidence and the DR drill report list every epoch boundary, its record, and its
      recovered and lost batches.
    - C4 reads: "0 mismatches up to the restore point; every anchor beyond it recovered or listed as
      lost; the new epoch verifies".
    - Tenant audit and provenance exports show the boundary, R and the lost interval, and never
      another tenant's chain ids.
    - A tenant offboarded after R comes back in the restored database. Its deletion is re-applied
      under DR check C9.
16. **Local anchor directory** (Phase 1, development and tests only). The same layout applies.
    File times and a CloudTrail stub replace the S3 and CloudTrail evidence. The verifier reports
    checks needing them as `UNVERIFIABLE_LOCALLY` warnings, never as a pass.
17. **Alarms.** A new P1 alarm, D-09, fires on:
    - the pre-check log line;
    - any `audit_epoch` insert (pgaudit for `psc_audit_restore`);
    - any write under `restores/`;
    - a pause beyond 4 h.

    These are not covered by C-08 or D-04.

### Why this design

It keeps every anchor ever written, and recovers every batch the restored database can still
prove. It also limits what the people involved can decide:
- the restore point, source and target are taken from AWS evidence;
- the losses are bounded;
- the old timeline is fenced off, and the rebuild window is covered by a tail commitment.

Approvers can only confirm facts that the verifier checks again later. Amendment 1 is unchanged for
epoch 0.

### Alternatives considered

- **Replay lost batches from the anchors.** Impossible: anchors hold roots, not rows.
  Recomputation (point 4) is the part that works.
- **Continue numbering in the same epoch.** Rejected: the conflicts stay ambiguous and xid ranges
  overlap with the lost timeline.
- **Delete or hide orphan anchors.** Forbidden. Deletion is denied by policy (point 7), and hiding
  them would destroy the evidence.
- **Manual sign-off instead of checks.** Rejected: it invites weakening the verifier.

### Residuals and limits

- **Lost events stay lost.** Events committed after R are lost; only the roots of their batches
  survive.
- **The rebuild window is wider.** Between the restore and the tail commitment, changes cannot be
  detected through the chain; pgaudit is the only control there. Between the commitment and the
  first new batch, they are detected. The window is longer than the normal 5 minutes. Recorded in
  THREAT_MODEL (TM-24 residual and TM-62).
- **Snapshot contents are trusted.** They are AWS-managed under the DR database key.
- **People can still collude.** Two approvers plus someone able to perform a real restore of
  production to a real earlier point can still erase up to the loss bound. Beyond the bound, a
  separate product-owner approval is needed, and it stays visible in the record.
- **Unverified AWS details.** Several AWS behaviours need checking in the account:
  - `LastModified` semantics for multipart uploads, copies and replicas;
  - `If-None-Match` behaviour on a key whose current version is a delete marker;
  - snapshot-copy creation-time attributes;
  - the `restoreTime` CloudTrail field;
  - Aurora Global failover replay times;
  - reading the cluster id from SQL.

### Implementation sketch (after approval; not part of this amendment)

1. **Migration.**
   - `audit_epoch`, the trigger-set `epoch` column and the new primary key;
   - epoch added to the `platform_audit_event_anchor_conflict` unique index;
   - `psc_audit_restore` with its narrow grants and its definer function;
   - review of the column-level insert grants on `audit_batch`.
2. **Code.**
   - `AuditBatchStore` (`last`, `chain`, `unanchored`, `markAnchored`) and the verifier's batch
     numbering, keyed by epoch;
   - the `AnchorStore` and verifier key patterns, plus `restores/`;
   - `LocalAnchorStore.keys()` covering `restores/`;
   - `AnchorDocument` with `epoch`;
   - the batcher pre-check;
   - the verifier checks of point 12, with a separate warnings list in the report.
3. **An `auditRestore` command** that:
   - collects and validates the CloudTrail evidence and the fencing evidence;
   - takes the tail commitment;
   - recomputes the anchors;
   - builds the deterministic record and collects the approvals' KMS signatures;
   - writes the record, inserts the recovered batches and then the epoch row.
4. **S3:** the bucket policy and SCP of point 7, and version listing in the verifier.
5. **Tests**, using a simulated lossy restore (copy the database at a point R, keep the later
   anchors, run the procedure). They must cover:
   - recovery of reproducible batches;
   - a forged restore with a chosen R (must fail point 2 or 9);
   - rows deleted before R (`BATCH_ROW_MISSING`);
   - a change during the rebuild (`TAIL_MISMATCH`);
   - an epoch reused after a deeper restore (point 1);
   - a late old-timeline anchor (`ANCHOR_AFTER_EPOCH`);
   - a delete marker (`ANCHOR_VERSIONED`);
   - a crash between record and epoch row (`RESTORE_RECORD_UNBOUND`, and recovery by retry).

### Open questions for approval

1. Where does the anchor bucket live: in the log-archive account's home region, with replication to
   the DR region, or in a third region? Its exemption from the drill's region isolation follows from
   this answer.
2. Who are the two approvers for a restore: the platform security lead plus the SRE lead, or the
   key-offboarding approvers?
3. What tolerance applies to the loss bound (point 9) beyond the RPO target? A default of 15 minutes
   is proposed.
4. Should affected tenants be notified actively, as a security notification, or only through their
   audit exports?
