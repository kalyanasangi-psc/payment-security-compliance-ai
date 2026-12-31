# ADR-0017 — Tamper-evident audit: Merkle batches anchored to Object Lock

| Status | Proposed · rev 3 · 2026-11-30 (AR-28 applied); approved through Checkpoint B (D-03); amendment 1 approved 2026-12-01; amendment 2 approved 2026-12-16 (D-19), not yet implemented; amendments 3, 4 and 5 approved 2026-12-26; amendment 6 approved 2026-12-28 |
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



## Amendment 2 — Audit chains across a database restore (**Approved 2026-12-16; not yet implemented**)

| | |
|---|---|
| Status | **Approved** 2026-12-16 by the product owner (rev 5; APPROVAL_DECISIONS D-19), after four independent security reviews (the fourth judged the design close; its five design-blocking items are fixed here). **Increments A1, A2a and A2b implemented and merged** (see "Implementation status"); B is not. It is a blocking precondition of the gate 22 DR drill (`operations/DR_DRILL_RUNBOOK.md` §3.3a, §5 step 4a) |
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
  - every **fail-back** to a cluster that does not hold the newest epoch (point 11).
- **Forbidden for the audited database:** blue/green switchovers, restores from S3, and logical
  copies (pg_dump/COPY, logical replication).
  - **Why.** Replication apply and COPY either keep the old cluster's `txid` values or let the
    stamp trigger regenerate salts, txids and timestamps. Either way the xid layout and the leaves
    no longer fit the chain.
  - **If one happens anyway**, it fails closed: `RESTORE_UNDECLARED`, and batching stops.
  - **Version upgrades** therefore use in-place or snapshot-based paths. Lifting this needs a
    separate, approved xid-remap design.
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
  number is the maximum of the **bound** epochs, plus 1. Bound epochs are those named by a validly
  signed restore body under `restores/`, or held in the database.
  - Anchor keys in an epoch that no valid body or database row binds are mismatches
    (`BATCH_IN_UNKNOWN_EPOCH`). They never drive numbering, so a planted `e9999` key cannot exhaust
    the numbers.
- **`audit_epoch`.** A new insert-only table holds `epoch`, `restore_id`, `record_body_key`,
  `record_body_sha256`, `restore_point`, `restore_event_time`, `next_xid_at_restore` (X0) and
  `tail_horizon`, plus `target_cluster`. The database sets `created_at`.
- **New columns on `audit_batch`.**
  - `epoch` and `cut_at`, set by a BEFORE INSERT trigger.
    - `epoch` comes from the newest `audit_epoch` row.
    - `cut_at` is `transaction_timestamp()`, set by the server and never by the client (point 2).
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

**2. `cutAt` is set by the server, at the cut.**
- **The batcher.** It takes the horizon as the **first statement** of each chain's transaction.
  Today it is taken once per run, before the chain loop (`AuditBatcher.runOnce`); this changes.
- **The insert trigger.**
  - It sets `cut_at := transaction_timestamp()`, which is therefore the cut time.
  - It refuses a `psc_audit` insert whose transaction began more than a few seconds before
    `clock_timestamp()`, so a held-open transaction cannot backdate the cut.
- **No client-supplied values.** Only the `psc_audit_restore` path supplies `cut_at`, and it copies
  it from the verified anchor.

**3. The restore point R comes from evidence, never from a person.**
- **Snapshot or recovery point.** R is the source's original creation time, read by the tool and
  again by the verifier, independently:
  - from AWS Backup recovery-point metadata; or
  - from `DescribeDBClusterSnapshots` plus the `CopyDBClusterSnapshot` events. Automated snapshots
    have no create event, so their describe record is the source.
- **Point-in-time restore.** The tool always issues an explicit `RestoreToTime`, never "latest
  restorable", and R is that time. CloudTrail carries cluster identifiers; the tool resolves them
  to resource ids using evidence from the same time.
- **Promotions.** R = min(promotion event time, newest commit timestamp of an audited row or an
  `audit_batch` row below H). Cluster-wide commits, such as service heartbeats after promotion, do
  not count. A batch cut after the promotion event counts as "after R". The rule needs
  `track_commit_timestamp` on (point 6), and it is derived after X0 and H are recorded.
- **Source and target.**
  - The source must be the production cluster's resource id, or an AWS Backup recovery point in a
    locked vault.
  - A recovery point's `ResourceArn` must be the production cluster.
  - It must come from the approved backup plan (`CreatedBy.BackupPlanId`), not from an on-demand
    job started by a person.
  - The restored cluster must be `target_cluster`.
- **Content checks.** These are mismatches if they fail:
  - no audited row below H may carry a commit timestamp later than R plus a few seconds
    (`RESTORE_CONTENT_AFTER_POINT`);
  - no audited row may have a commit timestamp after the restore event, or an `xmin` at or above
    X0, before the epoch row (`RESTORE_REBUILD_WRITE`).

**4. CloudTrail evidence.**
- **What the tool collects.** The tool collects the log files and digest files. It stores them by
  hash, beside the record.
- **What the verifier checks.** The verifier runs in the log-archive account.
  - It validates the digest-file signatures itself, against pinned CloudTrail public keys, and
    follows the digest chain itself.
  - It checks that each kept file equals the object at the same key in the organisation-trail
    bucket.
  - It re-derives the recovery-point set and the source.
- **Attestation.** These checks happen **once**, while the evidence can still be described. The
  verifier then writes a signed, create-only attestation at `restores/<id>/verification.json`,
  signed with its own key in the log-archive account. Later daily runs check the attestation and
  the hashes of the kept evidence. Expiring snapshots, deleted source clusters and trail retention
  therefore cannot turn a valid boundary into a mismatch over the 7 years.
- **Pending evidence.** Digest files arrive with a delay of up to about an hour. Until the
  verifier has validated them, the boundary reports `RESTORE_EVIDENCE_PENDING`, a mismatch. Core
  may still start after the epoch row (point 8, step 8).
- **Ordering rules.**
  - Event ids are unique across epochs.
  - The restore event is later than the newest epoch anywhere, including superseded epochs and
    abandoned bodies.
  - The declaration must come within a per-engine limit after the restore's **completion** event
    (the RDS "restore completed" or promotion-completed event). The limit is measured in the drill;
    4 h is proposed. A later declaration gives `RESTORE_STALE`, so an old restore cannot be reused.
  - **Recovery from `RESTORE_STALE`:** redo the restore from the same recovery point, which gives a
    new event, and record the stale attempt as abandoned (point 11).
- **Tool exit codes:** 0 = declared, 1 = refused, 2 = environment error.

**5. The loss bound.**
- **The rule.** R must be the newest recovery point of **any** type that existed for that source
  when the restore call was made **and that can be restored in the restore region**.
  - **Which points count.** Cross-region copies, replicated automated backups and Global
    secondaries count. Points only in a lost or isolated primary region are recorded as
    unavailable.
  - **Who derives them.** The tool and the verifier derive the set themselves from AWS (point 3);
    an operator never supplies it.
  - **Deleted points.** Recovery points deleted or expired in the 7 days before the restore event
    count as if they still existed: `DeleteDBClusterSnapshot`, `DeleteRecoveryPoint` and failed
    copy jobs. Deletion of snapshot copies and recovery points is denied by SCP except to the
    lifecycle role, and is alarmed (D-10).
  - **Point-in-time restore:** R must lie within a configured maximum lag of the restore event
    time. The lag is 15 minutes (decision 4 below), confirmed against the engine's measured lag in the account.
  - **Promotion:** the per-engine RPO applies. That is 1 minute with Aurora PostgreSQL managed RPO
    (`rds.global_db_rpo`). For asynchronous RDS replicas, it is the replica lag observed in the
    evidence.
- **Excessive loss.** Choosing an older point, or a type that loses more, is
  `RESTORE_LOSS_EXCESSIVE`, unless a separate product-owner approval in the record accepts it.
- **Measured RPO.** The measured RPO (from R to the failure) is reported separately against
  NFR-AVL-04.

**6. The restored cluster, from creation to the epoch row.** Tuple data alone cannot prove that an
owner did not write during the rebuild: frozen tuples hide `xmin`, and the stamp trigger can be
disabled. So the window is controlled at the session and API level.
- **Configuration from the start.** The restore API call must itself carry:
  - the IaC parameter group, with pgaudit loaded and `track_commit_timestamp` on;
  - the log exports.

  This is verified from CloudTrail request parameters, so it is not only the current state. No
  prepared transactions may exist (`pg_prepared_xacts` empty).
- **Control-plane changes are mismatches.** Any of these for the target between the restore event
  and the epoch row is `RESTORE_REBUILD_CHANGE`:
  - `ModifyDBCluster*`;
  - `ModifyDB*ParameterGroup`;
  - `RebootDB*`;
  - a master-password reset;
  - a Secrets Manager rotation of its credentials.
- **Sessions are mismatches.** Any database session other than the tool's between the cluster
  becoming available and the epoch row is `RESTORE_REBUILD_SESSION`. The verifier reads pgaudit
  and connection logs, exported from creation.
- **Vacuum and freeze.** The vacuum counters and timestamps (`pg_stat_all_tables`) and
  `relfrozenxid` of the audited tables must show no vacuum or freeze since the restore, other than
  the tool's own reads.

**7. The batcher fails closed on a restored or unknown database.**
- **When.** A restored cell starts with batching disabled. Batching stops for **all chains** when
  the cluster identity is unknown, or is not `target_cluster` for the current epoch. A chain found
  behind by the pre-check stops **that chain** only, and raises D-09. A planted anchor in one chain
  therefore cannot stop the platform. Recovery is the procedure, or, for a single planted anchor, a
  recorded investigation that leaves it as a reported mismatch.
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

**8. The procedure.** It is a resumable state machine keyed by `restore_id`.
- **Where state lives.** Each completed step writes a create-only object
  `restores/<restore id>/steps/<n>.json`. X0 and H are durable before step 2. A retry resumes
  after the last written step.
- **No other writer** touches the database until step 8.

1. **Evidence.**
   - Record X0 (the restored cluster's next xid) and H (the horizon) first. They must be equal: no
     transaction may hold an xid (`pg_snapshot_xmin = pg_snapshot_xmax`). Otherwise the tool
     retries, then refuses.
   - Then check the cluster (point 6), collect the evidence and derive R (points 3–5).
   - The tool refuses if any committed audited row lies at or above H.
2. **Anchor pending.** Under supervision, `anchorPendingOnly` anchors the surviving batches that
   were never anchored. The record lists them.
3. **Fence.**
   - **Who.** The fencing actor is the IaC role that writes the log-archive bucket policy. It is
     separate from the restore role and from the Core account.
   - **How.** The bucket policy holds the batcher's allowlist, controlled by an approved IaC
     variable `current`:
     - for epoch 0, exact key patterns (`chains/platform/????????????.json` and
       `chains/tenant:<uuid pattern>/????????????.json`);
     - for epoch ≥ 1, `chains/*/e<current>/*`.
   - **Step 3 sets `current` to "none"**, which denies every `chains/` write. Only step 8 sets it
     to the new epoch.
   - **Evidence.** The CloudTrail event is kept.
   - **Expected side effects.**
     - Writes to fenced prefixes return 403.
     - Alarm C-04 (`PutBucketPolicy`) is expected and listed in the record.
     - C-09 does not fire for an approved IaC apply.
4. **List.** List the anchors: all chains, all epochs, all versions.
5. **Recover** batches (point 9).
6. **Tail commitment.** Per chain, record the Merkle root of the rows in `[tail start, H)`.
   - **Tail start.** The last recovered batch's `to_xid`. If nothing was recovered, the last
     surviving batch's `to_xid`. If the chain never had a batch, 0.
   - **Bounds.** The tail start is always ≤ X0 = H.
7. **Record body and approvals** (point 10).
8. **Epoch row.** Insert the epoch row and write `declareAuditEpoch` in **one transaction**.
   - **Unfence:** set `current` to the new epoch, through the same IaC variable.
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
- **Data test (best effort).** It applies only to batches with `to_xid ≤ X0`; NULL counts as not
  committed. If every xid in a lost batch's range is committed in the restored database
  (`pg_xact_status`), the batch must reproduce whatever its `cutAt`; otherwise
  `LOST_BATCH_MISMATCH`. Real ranges almost always contain aborted xids, so this is weak. The
  primary control is the server-set `cutAt` (point 2).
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

**11. Restores back past an epoch, fail-back, and abandoned bodies.**
- **Fail-back** to a cluster that does not hold the newest epoch runs the procedure on that
  cluster, even without an RDS restore call. This covers returning to the original primary after a
  drill or a real regional failover. The writer change itself, the switch of the cell's database
  endpoint in IaC, is the evidence event, and the newer epoch becomes superseded. The gate 22 drill
  exercises this path on the dev cell's own anchor bucket.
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
  first written, which is in the third region (decision 1 below). Replica times never count.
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
  - `RESTORE_LOSS_EXCESSIVE`, `RESTORE_CONTENT_AFTER_POINT`, `RESTORE_REBUILD_WRITE`,
    `RESTORE_REBUILD_CHANGE`, `RESTORE_REBUILD_SESSION`.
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
- **Time limit.** The per-engine limit from restore completion (point 4); 4 h is proposed. After
  that, P1 escalation (D-09) and `RESTORE_STALE`, recovered by redoing the restore.
- **Liveness during the pause.** Liveness findings during the pause are mismatches like any other.
  There is **no manual override**.
- **Effect on gate 7.**
  - A real lossy restore therefore restarts gate 7's 30-day zero-mismatch window, once the boundary
    verifies.
  - A boundary that passes every check is not itself a mismatch.
  - This wording is approved and added to RELEASE_GATES gate 7.

**17. C4, the DR drill and tenants.**
- **C4.** "0 mismatches up to R; every anchor beyond it recovered, lost or superseded as recorded;
  tail and new epoch verify".
- **Expected alarms in the drill:**
  - D-02 for `RESTORE_EVIDENCE_PENDING` until the evidence validates;
  - D-09 for the restore and failover events, including Scenario A's exempt failover;
  - C-04 for the fence.
- **Drill report.** It lists every boundary, and the fail-back.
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
  - a pause beyond the per-engine limit (4 h proposed).
- **C-04** also covers `DeleteObject`, unconditional `PutObject`, lifecycle, versioning and
  replication changes on the anchor bucket.
- **D-10** fires on any deletion of a snapshot copy or recovery point outside the lifecycle role,
  and on failed copy jobs.

### Why this design

Every anchor ever written is kept. Every batch the restored database can prove, and can no longer
be confused with, is recovered. People cannot decide the facts:
- R, the source, the target and the available recovery points come from AWS. The verifier rederives
  them, and it validates CloudTrail itself.
- The declaration must follow the restore within hours.
- The restored cluster's configuration is checked.
- The rebuild window is controlled at the session and API level: no other sessions, no
  control-plane changes, and the configuration verified from the restore call itself.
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
- **Window before the tail commitment.** Between the restore and the tail commitment, writes by an
  owner are detected through the session and API controls of point 6: no other sessions, no
  control-plane changes, configuration verified from the restore call, and no vacuum or freeze.
  They are not reliably detected from tuple data. `RESTORE_REBUILD_WRITE` only catches unfrozen
  tuples with `xmin ≥ X0`. These controls depend on pgaudit and connection logs being exported
  from creation. TM-24 and TM-62 record this.
- **Forbidden paths.** Blue/green, logical copies and restores from S3 are forbidden for the
  audited database until an xid-remap design is approved.
- **Epoch 0 has no `cutAt`.** A non-reproducing epoch-0 batch is judged by anchor creation time
  and the (weak) data test.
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

### Implementation requirements from review round 4 (do not change the design's guarantees)

- **Approver MFA and binding.** `aws:MultiFactorAuthPresent` is absent on federated sessions, so
  MFA is enforced at the identity provider. Key policies bind each key by role ARN plus
  `aws:userid` / `sts:SourceIdentity` conditions. Confirm that the organisation trail logs
  `kms:Sign` (it is a read-class event).
- **Approver registry history.** Entries carry a validity period. An entry must predate the restore
  event by at least 7 days, judged from the oldest object version. Old records verify against the
  registry version in force at that time.
- **FORCE RLS.** `audit_batch` has FORCE RLS, so `psc_audit_restore` needs insert, select and
  update policies.
- **Role checks.** `restrict_audit_role_events` moves to `session_user` while keeping
  `anchorAuditBatch` limited to `psc_audit`. The definer function is EXECUTE-granted to
  `psc_audit_restore` only.
- **Upgrade order.** The verifier's anchor-key regex must accept `e####/` before any epoch ≥ 1
  exists. `AuditBatchStore.last` must order by epoch, then batch.
- **Pre-check cost and permissions.** HEAD on a missing key returns 403 without `s3:ListBucket`,
  so grant listing on the prefix. HEAD-per-chain cost grows with tenants; it may be replaced by a
  prefix listing.
- **Commit timestamps.** `pg_xact_commit_timestamp` takes `xid`, not `xid8`, so a conversion is
  needed. Commit-timestamp and commit-status data are truncated together.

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
   - **Round-4 cases:** a frozen tuple written during the rebuild (must fail through `RESTORE_REBUILD_SESSION`); a parameter-group swap after restore (`RESTORE_REBUILD_CHANGE`); a planted `e9999` key (it must not drive numbering); a planted anchor in one chain (only that chain stops); a client-supplied `cut_at` (refused); a fail-back after a drill; an on-demand backup from a forged clone (`RESTORE_UNPROVEN`); a deleted newest snapshot copy (`RESTORE_LOSS_EXCESSIVE`); a stale restore redone from the same recovery point.

### Implementation status

**Increment A1 implemented and merged (2026-12-16; PR #27, merge `265b1d6`).**
- **Migration** `V18__audit_epochs.sql`:
  - `audit_epoch` (insert-only, strictly increasing, read by the audit roles only);
  - `audit_batch.epoch`, `cut_at` and `restore_id`, set by the database, with the primary key
    `(chain, epoch, batch_no)`, a key/epoch CHECK and a 12-digit batch bound;
  - batches inserted by `psc_audit` only, refused when their transaction is older than 10 s;
  - the per-epoch conflict index.
- **Batcher:**
  - one transaction per batch, with the horizon as its first statement;
  - the pre-check before anchoring (chain-scoped; outages reported as `unchecked`, not as a
    restore);
  - stop on an unknown restore record, or when the server's `psc.cluster_id` is not the epoch's
    target cluster;
  - current-epoch anchoring only;
  - `anchorPendingOnly`;
  - the cap halves on a stale-transaction refusal.
- **Verifier:**
  - per-epoch numbering and ranges;
  - the epoch link and tail start of a new epoch's first batch checked against the declared
    record's hash;
  - `BATCH_IN_UNKNOWN_EPOCH`, `EPOCH_LINK_MISMATCH`, `RESTORE_RECORD_UNBOUND`;
  - a warnings list. The verifier command exits **3 ("unverified")** while warnings remain.
- **Implementation choice:** the cluster identity is the server's own `psc.cluster_id` setting,
  set per cluster in its parameter group by IaC, never by application configuration.

**Increment A2a implemented and merged (2026-12-16; PR #29, merge `39b8b77`): the restore procedure in local mode.**
- **Migration** `V19__audit_restore_role.sql`:
  - role `psc_audit_restore` (created by IaC; locally by `db/init/00-roles.sql`): reads the audit
    data, inserts recovered batches, declares epochs only through `declare_audit_epoch`;
  - a recovered row needs an undeclared restore id, the current epoch, `to_xid` at or below every
    running transaction, contiguity with the chain's head (a new epoch's first batch from the epoch
    link, computed in SQL) and an anchor in the same transaction (deferred constraint trigger). The
    batcher never anchors restore rows. The A1 `restore_id` foreign key is replaced by these checks,
    because the epoch row is written after recovery;
  - `declare_audit_epoch` (SECURITY DEFINER, `psc_audit_restore` only) writes the epoch row and the
    `declareAuditEpoch` event in one transaction, refuses epoch jumps over 100, an X0 above any
    running transaction and any batch beyond X0;
  - `restrict_audit_role_events` keyed on `session_user`.
  - **Defect found and fixed:** under FORCE RLS the definer had no read policy, so V18's "strictly
    increasing" check saw an empty `audit_epoch` inside the definer path. No epoch could be declared
    before V19, so nothing was affected; V19 adds definer-path read policies and a test.
- **Procedure** `AuditRestore` (command `./gradlew auditRestore`; exit 0 declared, 1 refused,
  2 environment, 4 waiting for approvals): resumable step objects under `restores/<id>/steps/`;
  holds the batcher's lock for the whole run.
- **Implementation choices** (no change to the approved design's guarantees):
  - step 2's anchoring runs before X0 is fixed, so its `anchorAuditBatch` events lie below the
    horizon; step 2 then confirms nothing is unanchored under the lock;
  - X0 = H is checked with two snapshots and `pg_locks` (no granted transaction-id lock anywhere in
    the cluster): since PostgreSQL 14 a snapshot's xmax does not reveal running transactions;
  - the record body (`psc-audit-restore-v1`) lists every other restore body with its hash
    (`otherBodies`). The batcher treats a body listed by a declared body as accounted for, so an
    abandoned attempt never stops batching. Later-epoch keys no approved body explains are listed as
    `unboundEpochKeys`, not as superseded;
  - approvals are `restores/<id>/approvals/<approver>/<sha256 of signature>.sig`, Ed25519 over
    `"psc-audit-restore-approval-v1\n" + restore id + "\n" + body sha`; two distinct registry keys,
    never the operator; the registry refuses one key under two ids;
  - local mode needs `PSC_AUDIT_RESTORE_MODE=local` and a server `psc.cluster_id` of `local-…` or
    `test-…`.
- **Until A2b** the verifier does not read the record body: after a restore it reports the lost
  batches (`BATCH_ROW_MISSING`) and any abandoned body (`RESTORE_RECORD_UNBOUND`) as mismatches
  (exit 1). It never reports a pass.

**Increment A2b implemented (2026-12-17; merged as PR #31, merge `3611a7e`): the verifier's boundary checks.**
- **Per declared epoch** (`RestoreBoundaries`, sharing `RestoreRecord` with the procedure):
  - the body exists at the key derived from the restore id, hashes to `record_body_sha256`, is
    canonical JSON without duplicate keys, follows `psc-audit-restore-v1`, was approved under the
    registry whose hash it records, and carries two valid approvals other than its operator.
    Otherwise `RESTORE_RECORD_MISSING` / `RESTORE_RECORD_INVALID`;
  - its fields equal the epoch row (restore id, epoch, X0 = H, R and event time to the microsecond,
    target), and `previousEpoch` is the declared epoch before it. Otherwise
    `RESTORE_RECORD_MISMATCH`;
  - per chain: the last surviving batch (no restore id), then the recovered rows (by this restore
    or a listed attempt, at or below X0), then the lost batches, contiguous. A lost batch must equal
    its anchor, have no row, chain from the batch before it (recomputed from the anchor's own
    fields) and, from epoch 1, be cut after R. Otherwise `RESTORE_RECORD_MISMATCH` /
    `LOST_BATCH_MISMATCH`. Every recovered row must be listed by a valid record;
  - the tail `[start, H)` of every chain recomputes (`TAIL_MISMATCH`).
- **Accounted outcomes are information**, never a pass: `LOST_IN_RESTORE`, `RECOVERED_IN_RESTORE`,
  `RESTORE_RECORD_SUPERSEDED` (a body listed with its hash), `EPOCH_LOST_IN_RESTORE` (per anchor;
  only for an epoch between the record's previous and new epochs that an approved, re-verified body
  names). Anything else stays `RESTORE_RECORD_UNBOUND`, `BATCH_ROW_MISSING` or
  `BATCH_IN_UNKNOWN_EPOCH`.
- **Warnings:** one `UNVERIFIABLE_LOCALLY` per declared epoch for what only B can check (R and the
  CloudTrail evidence, `kms:Sign` events, anchor creation times including epoch-0 lost batches,
  fencing, object versions of bodies and signatures). B removes them check by check. A correct
  local restore therefore exits 3 ("unverified").
- **Configuration:** `PSC_AUDIT_APPROVER_REGISTRY` is required once an epoch is declared (exit 2
  otherwise), and refused inside the anchor directory.
- **Procedure changes:** `lastSurviving` excludes rows recovered by an earlier attempt; R and the
  event time are stored to the microsecond; a lost anchor that does not continue the chain refuses
  the restore. Restore ids started under A2a code must be abandoned (development only).
- **Residual until B:** the registry hash is compared exactly, so a registry rotation needs B's
  registry history; versions of bodies and signatures are not checked.

Not yet built:
- **B:** the AWS adapters and controls (evidence, anchor creation times for epoch-0 lost batches,
  KMS approvals with a registry history, fencing).

### Decisions on the open questions (product owner, 2026-12-16)

1. **Region.** The anchor bucket, the approvers' KMS keys and the organisation CloudTrail bucket
   live in a **third region in the same geography**, outside both the primary and the DR cell
   regions (B-03 still names the regions). Consequences:
   - Creation time is always the `LastModified` in that home bucket. Replica times never count.
   - The gate 22 drill's region isolation exempts that region.
   - Scenario B can run the procedure without the primary region.
2. **Approvers.** The **platform security lead** and the **SRE lead** sign. Neither may be the
   operator who runs the restore tool, and both are entered in the approver registry.
3. **Tenant notice.** Affected tenants get an **active security notification** naming the restore
   point and the lost interval, in addition to their audit and provenance exports. The notification
   names only the tenant's own chain.
4. **Point-in-time lag.** The maximum lag between a point-in-time restore's R and its event time is
   **15 minutes** (point 5), to be confirmed against the engine's measured lag in the account.

The gate 7 wording of point 16 is approved and added to RELEASE_GATES.

## Amendment 3 — The organisation rules for backups and the log archive (approved 2026-12-26)

Approved by the product owner with ADR-0014 amendment 1; not attached yet. It gives amendment 2 its SCPs.

- **The lifecycle role** of amendment 2, point 5 is called `psc-backup-lifecycle`. In a core account only it deletes snapshots, automated backups and recovery points, or shortens their
  life. It changes only from the management account. Nobody shares a snapshot with another account or exports it to a bucket.
  Backup plans, vault locks and the databases themselves change only through `psc-iac-deployer` or the management account.
- **Copies to another account** by AWS Backup are possible only if the management account switches on cross-account backup. It must stay off.
- **The log archive** (amendment 2, point 12). Nobody in the account deletes objects or buckets, bypasses a lock, or changes which key encrypts an object. Bucket policy, expiry rules, versioning, replication and lock
  settings change only through `psc-iac-deployer`. Its keys are disabled, deleted or given another policy only from the management account.
- **Development buckets** are emptied by their expiry rules, not by a caller.
- **Left to the bucket policy,** in the later `log-archive` module: refusing `PutObject` without `If-None-Match: *`, and delete-marker replication. Expiry rules must not select objects by tag, because
  administrators can still set tags. The SCP does not reach writers from other accounts.
- **To try in a test account:** which role AWS Backup uses to delete an expired recovery point. If it is ours, it must be `psc-backup-lifecycle`.
- **Deleting a whole database** can take its automated backups with it. Only `psc-iac-deployer` and the management account can do it; the later `data` module must also set deletion protection.
  Its backup selections must name resources and not go by tag, because removing a tag would end the backups.

## Amendment 4 — The buckets of the log archive (approved 2026-12-26)

Approved by the product owner with the plan. The modules and policies exist; nothing is created on AWS, and creating it needs a separate approval. It carries out amendment 2, points 8 and 12, and decision 1.

1. **Two modules.** `audit-anchors` makes one bucket per cell and environment, so that blocking writes after a restore touches one cell only. `trail-archive` makes one bucket for the organisation's
   CloudTrail record.
2. **Lock and expiry,** fixed per environment in the modules and not an input:

   | | Production | Development and staging |
   |---|---|---|
   | Anchors | 7 years (2,557 days), compliance mode. No expiry; deleting them afterwards is a later decision | 30 days, governance mode; expiry after one year |
   | CloudTrail record | 1 year (366 days), compliance mode; expiry after 400 days | None of its own: one trail serves the whole organisation. A separate test organisation gets 1 day, governance mode, and expiry after 7 days |

   **Compliance mode cannot be undone.** Nobody can delete an object earlier or shorten its lock, not even AWS's root user.
3. **Three roles of their own:** `psc-audit-batcher` and `psc-audit-restore` in the core account, `psc-audit-verifier` in the log-archive account. Core's role `psc-core` no longer writes anchors: otherwise a
   break-in at Core could. The rights are in `infrastructure/policies/log-archive/README.md`. The restore cannot write the verifier's report about it.
4. **Every write is create-only.** The bucket policy refuses `PutObject` without `If-None-Match: *`, for writers of every account.
5. **`current_epoch`** is a number or `none`. For an epoch from 1 on the policy names the full pattern of the anchors, which is narrower than point 8 asked. `none` refuses every anchor and leaves `restores/` open.
6. **S3's own encryption key,** not a KMS key of ours. AWS recommends KMS for CloudTrail. We do not follow it here, because whoever loses or destroys that key makes the archive unreadable, lock or no lock.
   Anchors hold checksums, chain names and tenant ids; the bucket policy limits who reads.
   The configuration scan has a permanent exception for exactly these two buckets (D-25).
7. **The organisation rules protect the three roles** (ADR-0014 amendment 1). They change only through `psc-iac-deployer` or the management account, and nobody inside the account can take them.
   **Condition for the verifier's deployment:** whoever can change or enter the program that runs as `psc-audit-verifier` acts as it without taking the role (ADR-0014 amendment 1, conditions).
8. **After the security review** the rule of the log-archive account also reserves for `psc-iac-deployer`: inventories, metadata tables, events, analytics, metrics, Storage Lens, website, CORS, requester-pays, tiering and the default
   storage class. The verifier may read an object's lock date. Anchors in another storage class than `STANDARD` are refused.

**Open conflict with amendment 2, point 4.** The restore tool must collect CloudTrail's log and digest files, but only `psc-audit-verifier` may read them. As the policies stand, a restore outside local
mode cannot finish step 1. To decide before the adapters of increment B: either `psc-audit-restore` reads the record of its own account, or the verifier copies the evidence, for which its write right would have to grow.
Do not loosen the policy during an emergency.

**Alternatives.** One bucket for everything: a mistake while blocking one cell would hit all. A KMS key with a deletion guard: better protection against reading, but one more way to lose the archive.
Expiry of production anchors after seven years: possible later, whereas a deletion cannot be taken back.

**Residuals**
- **CloudTrail and a locked bucket.** We found no AWS page that confirms delivery into a bucket with a default lock. It is tried in a test organisation first; failed deliveries would leave gaps.
- **Whoever controls `psc-iac-deployer` in the log-archive account** can change the policy and shorten the lock for new objects. With an expiry rule they can also hide locked
  objects behind delete markers, and the hidden names can be written again. The locked versions stay, but a plain read does not show them. The verifier's version listing and alarm C-04 report it.
- **The batcher's role can write a false anchor** for a number not yet used. The verifier finds it.
- **Closing the account** would end the archive. The organisation rule denies it from inside; whether that also stops the root user is to be tried.
- **Development and staging anchors expire after a year, their batch rows do not.** From then on the verifier reports them as missing (D-02). Such an environment must be rebuilt within the year, or
  the verifier must learn the limit; to decide with the adapter.
- **The trail's encryption.** `iac_lint.py` refuses a KMS key on a trail. The bucket policy does not, until a test shows which header CloudTrail sends.
- **The network path** from a cell to the third region is undecided, so the policy does not check it.

**Not in this amendment:** the S3 adapter in Core's code and the batcher and verifier as deployments of their own (G-09), the roles, the trail, the approver registry, a bucket for platform and database session logs.

**Cost.** About 8,640 writes a month per tenant, roughly 5 cents, and a few dollars a month of CloudTrail storage at first. CloudTrail data events on the anchor bucket (C-04, D-09) cost extra; ADR-0013 amendment 2 decides them.

## Amendment 5 — Anchors go to S3 (approved 2026-12-26)

Approved by the product owner with the plan. It builds the code part of gap G-09. Nothing is created or called on AWS; the code runs against an emulator.

1. **New library: AWS SDK for Java 2** (`s3`, `url-connection-client`; Apache-2.0). Later adapters for keys, queues and uploads use it too. It sends through the JDK's own HTTP client. Netty, Apache HTTP and
   the native `aws-crt` are excluded, and a test fails if one returns. Only the adapter classes named in `ModuleBoundaryTest` may use the library.
2. **`S3AnchorStore`** writes with one `PutObject`, `If-None-Match: *`, a SHA-256 checksum and the account that must own the bucket.
   - **412:** the stored object is read and compared. **409:** tried again, three times at most.
   - **Only S3's `NoSuchKey` means "absent".** A refusal, a timeout, a missing bucket or a list that breaks off is an error. The chain is skipped and the next run tries again. An oversized object under an anchor's name counts as a conflict,
     or as an anchor ahead of the chain; both stop that chain until somebody looks.
   - **The check before each run reads the object** instead of using `HeadObject`, because a HEAD answer cannot tell a missing object from a missing bucket. S3 marks the answer for a name that a delete marker hides;
     such a name counts as existing, so the chain stops.
   - **Credentials** come only from the workload's own role (EKS Pod Identity or an ECS task role). The programs refuse to start with a setting that would send the library, or the workload's token, to
     another address or through a proxy, with any `aws.*` system property, and with the name of an access point, directory or table bucket.
3. **The batcher is a program of its own,** `AuditBatchMain`, run as `psc-audit-batcher`: every five minutes until it is stopped, or once with `anchor-pending` (amendment 2, point 8, step 2).
   It prints one line per run with counts only. The job inside Core stays for local and test environments, for good.
   **It anchors only for the cluster it was told** (`PSC_AUDIT_CLUSTER_ID`). It compares this with the server's `psc.cluster_id` and checks that the session is `psc_audit`, on every connection: an anchor of the
   wrong database, such as a copy made for an investigation, could never be taken back.
   **On RDS this is replaced by amendment 6.** The setting stays for local and test databases.
   The setting must belong to the server and not to the database, whose settings travel with a copy. **Condition:** every cluster has a parameter group of its own; a copy that shares one passes this check.
   The database address may carry TLS parameters only. With local anchors the database must be a local or test one.
   It is packaged on its own (`auditBatchJar`) and left out of Core's artefact.
4. **The verifier** lists versions and reads each object's lock. All findings are mismatches:
   - `ANCHOR_VERSIONED`: more than one version, or a delete marker.
   - `ANCHOR_LOCK_WEAK`: no lock, another mode, or a shorter time than expected. The expected lock is a setting of the verifier, so the bucket does not vouch for itself.
   - `ANCHOR_INVALID`: an object too large to be an anchor.

   If the verification breaks off midway, the report says `incomplete` and keeps what was found: exit 1 with findings, 2 without. It also names the store, bucket and expected lock.
5. **Logs of the two programs** go to standard error through the same scrubbing as Core's; the library's debug lines are off. Before, a command without Spring wrote debug lines to standard output.

**Alternatives.** Signing requests ourselves: one library less, but security code of our own. Letting Core write anchors: a break-in at Core could then forge them (amendment 4, point 3).

**Residuals**
- **The emulator is not AWS.** It checks no permissions and enforces locks only in part. The list in `infrastructure/policies/log-archive/README.md` stays open.
- **A hidden anchor** is seen by the batcher only at the next number of a chain. For all others the verifier finds it.
- **Development and staging anchors expire after a year.** The verifier then reports them as missing and hidden. Not solved here: such an environment must be rebuilt within the year.
- **The verifier reads every anchor, one after the other,** and the batcher lists the whole bucket once an hour. A busy tenant makes about 8,640 anchors a month. At an assumed 20 ms per read, a year of ten such
  tenants takes about six hours, and forty tenants take longer than the 26 hours of alarm D-02. Before that the verifier needs parallel reads or a verified starting point, and the listing must not be kept in memory.
- **An S3 outage makes a run long:** each chain waits up to 90 seconds in turn. Nothing is lost, but D-01 fires.
- **The verifier accepts local anchors for any database.** Whoever sets it up wrongly gets a report that names the store `local`; D-02 must check that name.
- **The network path** to the third region is undecided, so the batcher cannot reach the bucket in production yet.

**Not in this amendment:** the restore procedure on AWS (`auditRestore` refuses S3), who reads its CloudTrail evidence, container images, roles and Kubernetes manifests, metrics (G-03) and the verifier's schedule (G-04).

**Cost.** None now. Later one small container per cell.

## Amendment 6 — The batcher recognises its database on AWS (approved 2026-12-28)

Approved by the product owner with the plan (D-29). It replaces the check of `psc.cluster_id` wherever anchors go to S3. RDS takes only the settings AWS lists, so it very probably refuses ours. Nothing is created on AWS.

1. **Two proofs, both needed on every connection:**
   - **The address.** The server's certificate must carry the expected name (`sslmode=verify-full`). The program accepts only the address of a business database of ours, `psc-<cell>-<env>-business-g<n>.….rds.amazonaws.com`, with a named file of certificate authorities and no other setting in the URL. Both proofs name the instance and not a database inside it, so the program accepts only the name `psc`.
   - **The AWS login.** The batcher has no password. It logs in with its AWS role, which may connect to one database instance only, named by AWS's resource ID, and only as `psc_audit`. Each connection gets a new token, valid for 15 minutes.
   The address stands for a name, which a restored copy could take over. The resource ID is AWS's own and does not follow the name. AWS says that it is unique in a region and never changes, but **not outright that a restored copy gets a new one**; see the condition below.
2. **The programs refuse the old way** together with S3: `PSC_DB_AUDIT_PASSWORD` and `PSC_AUDIT_CLUSTER_ID` stop the batcher. The check that the session is `psc_audit` stays. Local and test databases keep the password and `psc.cluster_id`. The anchor bucket must be of the same cell and environment as the database.
3. **`target_cluster` of a restore record is the database's address** on AWS. The name carries the generation. The batcher stops when the current epoch names another address.
   **A restored database seals nothing before its epoch is declared:** with a generation above 1 and no epoch the batcher stops; only `anchor-pending` works. Without this, the first restore of a cell could have been sealed before the fence.
4. **Only `psc-audit-batcher` may log in to a database through AWS** in a core account (ADR-0014 amendment 3). Without this rule, anybody with the permission could act as the batcher without a password.
5. **`modules/audit-batcher`** makes the role. AWS login is switched on for the business database only.
6. **New library part:** `software.amazon.awssdk:rds`, in the version and under the licence of the S3 part. It makes the token, so we write no signing code.
7. **The master password after a restore.** AWS changes it by itself on a schedule. Such a change is no mismatch: it changes no data, and every session of `psc_master` in the rebuild window still is `RESTORE_REBUILD_SESSION`. A change that a person starts stays `RESTORE_REBUILD_CHANGE`. The code follows with the restore on AWS (increment B).
8. **The verifier** needs the same kind of verified address with S3 and names it in its report. It still logs in with a password, because its network path and its database are not decided.

**Added while building, after the security review, and confirmed by the product owner on 2026-12-28:** (a) only the database name `psc` is accepted (point 1); (b) bucket and database must be of the same cell and environment (point 2); (c) a restored database seals nothing before its epoch is declared (point 3); (d) RDS's log of refused logins, `iam-db-auth-error`, is switched on for the business database.

**Condition before the first real anchor,** in the dev account: restore a copy, give it the old name, and see the batcher's login refused. If the copy keeps the resource ID, this amendment is opened again.

**Alternatives.** The address alone: a renamed copy passes. Asking the RDS API for the resource ID: it answers for a name, not for the server at the other end of the connection. A mark inside the database: a copy carries it along.

**Residuals**
- **CloudTrail does not record these logins.** The database's connection log does (TM-66). For refused ones RDS has CloudWatch metrics (`IamDbAuthConnectionFailure` and others) and the log `iam-db-auth-error`, which `modules/data` switches on for the business database. The alarm on them is still to be built (C-08).
- **A copy inside the same instance** that takes over the name `psc` passes both proofs. That takes `psc_master` or the owner of the database. Logical copies stay forbidden (amendment 2).
- **Open conflict with amendment 2, point 6:** every session before the epoch row, other than the restore tool's, is a mismatch (`RESTORE_REBUILD_SESSION`). The runbook lets the batcher anchor pending batches in that window. To decide with increment B: allow this one recorded run, and how the verifier recognises it, or move the step. Do not loosen the verifier before.
- **After a restore the role must get the new resource ID,** through `psc-iac-deployer` and a review. Until then the batcher cannot connect, which is the safe side; D-01 reports the standstill.
- **The verifier does not judge the address,** it only reports it, and its password opens a copy too. D-02 compares the address. With increment B the verifier itself should report a restored database without an epoch, or one that the epoch does not name.
- **Whoever can change the role** can point it at a copy. C-06 reports the change; the bucket's `current_epoch` and the review remain.
- **Whoever can start a pod with the service account `audit-batcher`** has its rights.
- `GRANT rds_iam TO psc_audit` belongs to the job that creates the database roles. After it, PostgreSQL on RDS takes no password for this user.

**To confirm in the dev account, besides:** that PostgreSQL 18 on RDS supports the login; that the organisation rule covers it; whether switching it on restarts the database; that it works with our setting for password methods; and that `iam-db-auth-error` works with PostgreSQL 18 and holds no customer data.

**Not in this amendment:** how Core and the AI service log in, the batcher's image and manifest, and its way to the third region.

**Cost.** None by itself. AWS asks for 300 to 1000 MiB of spare memory on the database.

## Amendment 7 — The local product seals its audit (approved 2026-12-31)

Approved with the plan for A5. `make local` switches the batcher of amendment 1 on, every five minutes, with a folder as the store.

- **One folder for one database.** The folder is named after the number PostgreSQL gives a server when it is made (`system_identifier`). A new database starts without seals, and the seals of another database are never used. `make local-reset` deletes the database and the folder together.
- **`make local-audit`** runs the existing verifier and only reads.
- The first start of this version seals the entries that already exist and changes none of them.

**Residual.** Database and seals are on the same computer. A change to the database shows, but there is no protection against somebody who controls the computer. Only locked storage (amendment 5, on AWS) gives that. If a volume is copied, the copy has the same number and expects the same folder.
