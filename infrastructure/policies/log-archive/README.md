# Bucket policies of the log archive

Policies for the two locked buckets in the log-archive account (ADR-0017 amendment 4): the audit anchors of a cell, and the organisation's CloudTrail record.
`modules/audit-anchors` and `modules/trail-archive` fill the placeholders. `make infra-check` checks the templates; `make iac-check` checks what the modules make of them.

| Audit anchors | Account | May |
|---|---|---|
| `psc-audit-batcher` | Core | Create anchors of the current epoch; read; list |
| `psc-audit-restore` | Core | Create files under `restores/`, except the verifier's report; read; list; both also for old versions |
| `psc-audit-verifier` | Log archive | Create only `restores/<id>/verification.json`; read; list; both also for old versions; see until when an object is locked |
| `psc-iac-deployer`, `psc-iac-plan` | Log archive | List, if their own rights allow it. No file contents |

| CloudTrail record | May |
|---|---|
| The CloudTrail service, for the named trail only | Write under `AWSLogs/<management account>/` and `AWSLogs/<organisation>/`; read the bucket's ACL |
| `psc-audit-verifier` | Read and list, old versions too; see until when an object is locked |
| `psc-iac-deployer`, `psc-iac-plan` | List, if their own rights allow it. No file contents |

Everybody else is refused, administrators of the account included. Nobody may delete, tag, lock or unlock an object, change its ACL or encryption, or do whatever S3 adds later.

- **Anchors are created, never overwritten.** Every write must carry `If-None-Match: *`; a second write to the same name gets 412. Uploads in parts carry no such header and are refused.
- **The current epoch** (`writable_objects`) limits which anchors can be written. With `none` no anchor can be, only the records of a restore.
- **Why these rules are here and not in the organisation rule:** the batcher and the restore tool live in another account, which that rule does not reach.
- **Settings of the bucket** (policy, lock, expiry, versioning) are not in these policies. The organisation rule `policies/scp/log-archive.json` leaves them to `psc-iac-deployer`,
  also those by which S3 itself would pass on the names of objects, such as inventories and events. Without that rule an administrator of the account could still get the names.
- **Anchors go to the class `STANDARD` only.** From an archive class nobody could bring them back.

## Rules the linter enforces (`ci-cd/scripts/log_archive_policy_lint.py`)

- Each policy has exactly the statements that the linter builds. A missing, changed or extra one fails.
- `manifest.json` holds the names of anchors, and they equal the linter's. The tests compare them with `LocalAnchorStore.java`, so the code and the policy cannot drift apart.
- The tests ask every caller for every object action on AWS's list (`tests/data/s3_object_actions.json`, read on 2026-12-26), for each epoch, with right and wrong names,
  with and without the create-only header. The evaluator is ours, not AWS's.

## What the S3 adapter does (`S3AnchorStore.java`, ADR-0017 amendment 5)

Built and tested against an emulator, which checks no permissions.

- Writes with a single `PutObject`, `If-None-Match: *` and a checksum: S3 asks for one when an object gets a lock. It sends no lock settings, ACL or tags; the bucket sets the lock.
- **The verifier looks at versions.** An expiry rule or a delete marker hides an object, even a locked one, and its name can then be written again. Only the verifier can find that: it lists versions
  (`ANCHOR_VERSIONED`), and checks each object's lock mode and date (`ANCHOR_LOCK_WEAK`). The batcher may not list versions. It notices a hidden anchor only at the next number of a chain, where S3's answer names the delete marker.
- **Pending anchors are written by the batcher program** (`anchor-pending`), in a workload of its own, before the fence and before the restore tool. `AuditRestore`, which exists for local mode only, still calls the same step in its own process; as `psc-audit-restore` it would get 403.
  The restore role must not be widened for it.
- On 412 it reads the object and compares it. On 409 it tries again.
- 403 on a write means that the epoch is fenced or the role is wrong. It counts as a failure, never as "already there", and the run reports `attention` (D-01).

## Not covered

- **The network.** The way from a cell to a third region is not decided, so the policy does not check where a call comes from.
- **A wrong anchor by the batcher's own role,** for a number not yet used. The verifier finds it; the bucket cannot.
- **`?` stands for any character.** A name of the right length with wrong characters could be written. The code never does, and the verifier ignores or reports such files.
- **CloudTrail's files can be overwritten by CloudTrail itself,** because AWS does not say whether it sends `If-None-Match`. The earlier version stays and is locked.

## To confirm in a test organisation

1. **First: CloudTrail delivers into a bucket with a default lock,** and also its digest files. We found no AWS page that says so. Use `environment = "dev"`, whose lock ends after a day. Nobody can lift it earlier, because bypassing is denied to everybody.
2. A second write, a write without the header, an upload in parts and a delete are refused, each with the real roles. A delete is refused to the root user too.
3. `current_epoch = "none"` refuses a batcher's write within how long.
4. A missing anchor answers 404 with the code `NoSuchKey` to all three roles, and a name hidden by a delete marker answers with `x-amz-delete-marker`.
5. Expiry deletes objects after the lock and not before.
6. The administrator of the log-archive account can neither read nor list.
