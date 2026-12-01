# Security Review — Increment 1.3b (tamper-evident audit: Merkle batches, anchors, verifier)

| Field | Value |
|---|---|
| Date | 2026-12-01 |
| Reviewer | `security-reviewer` subagent (independent, read-only; CLAUDE.md §8) |
| Scope | Branch `phase1/1.3b-audit-merkle` on `c349079`: V6 migration, audit roles, `audit/internal/merkle/**`, `audit/internal/persistence/{AuditSources,AuditBatchStore}`, configuration, `auditVerify` task, tests |
| Result | 0 critical, 1 high, 5 medium, 9 low, 6 info. All fixed or recorded below. Independent re-review: see the last section |

The reviewer ran no code. The core detection logic was confirmed sound: any change, deletion, insertion, reordering or backdating inside an anchored range, and any tampering with batch rows or anchors, is detected. Fixes were verified by the tests named below (`make ci`, 271 tests).

## Findings and resolution

| ID | Finding | Resolution | Verified by |
|---|---|---|---|
| H1 | No liveness check: a stalled or disabled batcher left rows unanchored while the verifier still said "verified" | Verifier reports `CHAIN_MISSING` and `UNBATCHED_BACKLOG` (finished rows unbatched longer than a limit, default 15 min); `psc_app` idle-in-transaction timeout 60 s; residual recorded in ADR-0017 and TM-24 | `AuditMerkleIntegrationTest.aStalledOrMissingChainIsReported` |
| M1 | Timestamp encoding not injective (era dropped, ±infinity → null) | Epoch microseconds; CHECK `isfinite` on the four tables | `AuditMerkleIntegrationTest` (all chains verify with the new encoding) |
| M2 | One salt per row defeats later field removal | Per-field salt `HMAC-SHA256(row salt, "psc-audit-field-salt-v1" ‖ L(name))`; vectors re-derived independently | `AuditMerkleTest.fieldSaltsAreDerivedPerFieldAndMatchIndependentVector` |
| M3 | Non-atomic anchor write; conflict event repeated every run | Temp file, fsync, hard link (fails if the key exists), directory fsync; conflict event once per batch | `LocalAnchorStoreTest.anchorsAreCreatedOnceAndNeverReplaced`; `AuditMerkleIntegrationTest.tamperedBatchRowsAndAnchorsAreDetected` (event count 1 over three runs) |
| M4 | Every run scanned the whole history | Tenants enumerated by id; each chain probed from its head through the `(tenant_id, txid)` index | Code review; full suite |
| M5 | False `BATCH_ROW_MISSING` for anchors written after the snapshot | Anchors listed before the snapshot; orphans beyond the snapshot re-checked on a fresh snapshot | Code review |
| L1 | No timeouts; shared single scheduler thread | JDBC connect/socket timeouts; role statement and lock timeouts; dedicated scheduler | Code review |
| L2 | Oversized transaction removed the cap; one batch per run | Such a transaction gets its own batch; up to 10 batches per chain per run; streaming tree builder (equivalence tested for 0–70 leaves) | `largeBacklogsDrainInCappedBatchesWithoutSplittingTransactions`, `theStreamingBuilderEqualsTheLevelByLevelRoot` |
| L3 | Loose UUID pattern could turn a mismatch into exit 2 | Strict UUID pattern in the store, the verifier and the database CHECK | `LocalAnchorStoreTest.keysAreStrictAndLinksAreRefused` |
| L4 | Gradle hid the 0/1/2 exit codes | The task reports the verifier's code; production runs the class directly | Code review |
| L5 | Callers could set the content timestamp | The stamping trigger also sets `occurred_at`/`created_at` | `timestampsAndPlatformEventsCannotBeForged` |
| L6 | `psc_audit` could insert any platform event | Column grant plus trigger: only `anchorAuditBatch` | same test |
| L7 | Batcher credentials live in Core | Recorded: moves to its own deployment in 1.7 | — |
| L8 | No TRUNCATE guard on the two history tables | Triggers added | same test |
| L9 | Anchor directories could be symlinked | Links refused on write and read; listed as unexpected keys | `LocalAnchorStoreTest.keysAreStrictAndLinksAreRefused` |
| I1 | Leaf order ambiguous | Documented in ADR-0017 amendment 1 and `AuditSources` | — |
| I2 | Hashing assumes a UTF8 database | Batcher and verifier refuse other encodings | Code review |
| I3 | No guarantee every column is committed | Test: each audited table's columns equal the committed fields plus `salt` | `everyColumnOfTheAuditedTablesIsCommitted` |
| I4 | Anchor squatting in S3 compliance mode | Recorded for 1.7 (restrict `PutObject` to the batcher role, alert on other principals) | — |
| I5 | SECURITY_ARCHITECTURE and TM-24/TM-55 described wider coverage than Phase 1 | Phase 1 coverage noted in both, pointing to ADR-0017 amendment 1 (`review_task`, `scope_decision` not yet covered) | — |

## Re-review 1 (independent, read-only, 2026-12-01)

All original items verified except H1 and L2, which were partial; new findings fixed as follows (`make ci`: 274 tests, 0 failures):

| ID | Finding | Resolution | Verified by |
|---|---|---|---|
| N1 (medium) | A chain stalled forever when its first pending transaction exceeded the cap (boundary compared with the range start, not the first pending transaction) | Boundary compares with the first pending txid; rows without leaves now fail the chain instead of being skipped | `anOversizedFirstTransactionNeverStallsAChain` (new and horizon-cut chains); negative check with the old comparison fails it |
| N2 (medium) | Any open transaction holding the horizon back hid changes from the batcher and the backlog check | Verifier reports `HORIZON_STALLED` for committed rows older than the limit above the horizon; ADR-0017 residual and TM-24 corrected; idle and transaction-age limits for every login role recorded as an IaC blocker | `aHeldBackHorizonIsReported` |
| N3 | One failing anchor or chain stopped batching for all | Session lock held across per-chain commits; anchor writes and chains fail individually and are counted | `anUnanchoredBatchIsCompletedByTheNextRun` (failure counted, run continues) |
| N4 | Conflict event could be recorded twice | Lock taken before anchoring; unique partial index on (chain, batch) for conflict events | Code review |
| N5 | False `ANCHOR_MISSING` between batch commit and anchor write | Not reported for unanchored batches younger than the backlog limit | Code review |
| N6 | A link at an anchor key could be accepted as the same content | Non-regular files at a key are always a conflict | `LocalAnchorStoreTest.aLinkAtTheKeyIsNeverTrusted` |
| N7 | Some failures printed no JSON report | More failure types caught; exit code 2 with a report | Code review |
| N8 | Role limits only in the local role script | Open blocker for the production release gate (IaC, 1.7) | — |

Also noted (Info): `psc_app` can insert platform audit events, so it could pre-empt a conflict event; the verifier detects anchor mismatches independently of those events.

## Re-review 2 (independent, read-only, 2026-12-01)

N1, N2, N4 and N6 verified fixed; N3, N5 and N7 partial; N8 accepted as recorded. No critical, high or medium findings. Fixes (`make ci`: 276 tests, 0 failures):

| ID | Finding | Resolution | Verified by |
|---|---|---|---|
| N3 (rest) | A failing anchor (database or unchecked error) still stopped all batching | Each anchor is written and committed on its own with rollback on any storage, SQL or state error; chains also contain unchecked state errors; the anchor-store contract requires adapters to wrap SDK errors in `IOException` (the lint forbids catching `RuntimeException`) | `anUnanchoredBatchIsCompletedByTheNextRun`; code review |
| N7 (rest) | Other runtime failures printed no report | `main` prints a report on every path; the error type (not the message) is included | Code review |
| 1 | `psc_app` could forge or pre-empt conflict events | Only `psc_audit` may write `anchorAuditBatch` events; the unique index includes the reason | `onlyTheBatcherWritesConflictEventsAndBatchTimes` |
| 2 | The batcher could be locked out silently | Consecutive lock misses counted and logged after three; ADR notes the public lock key and the IaC option to revoke PUBLIC execute | `aHeldLockIsCountedAndAnInvalidCapIsRefused` |
| 3 | Cleanup could hide errors and leave the lock held | Rollback, unlock and commit guarded; on failure the session is aborted so the server drops it and its lock; suppressed rollback errors kept | Code review |
| 4 | Cap not validated | Cap below 1 refused at start-up | `aHeldLockIsCountedAndAnInvalidCapIsRefused` |
| 5 | Liveness false positives for long transactions | Liveness findings are confirmed on a fresh snapshot after a delay (default 30 s) | `aHeldBackHorizonIsReported`, `aStalledOrMissingChainIsReported` |
| 6 | The batcher role could set `created_at` and stretch the anchor grace period | Column-level insert grant; a trigger sets `created_at` and clears `anchored_at` on insert | `onlyTheBatcherWritesConflictEventsAndBatchTimes` |
| Info | Session lock behind a transaction-mode pooler; unique-index scope; local-store race; test gaps | ADR operations note (direct or session-pinned connection); index includes the reason; local-store race accepted (development store only); concurrency of N4 and per-chain SQL isolation remain code-reviewed, not tested | — |

These last fixes were verified by tests and code review here; no third independent pass was run.
