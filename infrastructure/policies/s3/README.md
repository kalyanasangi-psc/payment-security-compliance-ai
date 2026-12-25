# S3 bucket policies of the evidence pipeline (increment 1.7 I1, part 5)

Reviewed bucket policies for the quarantine, intermediate and evidence buckets of one cell (ADR-0010).
`modules/s3-evidence` fills the placeholders. `make infra-check` checks the templates; `make iac-check` checks
what the module makes of them.

| | Quarantine | Intermediate | Evidence |
|---|---|---|---|
| Write | `psc-upload` | `psc-scanner`, which signs the parser's upload | `psc-dlp-stage` |
| Read | `psc-scanner` | `psc-dlp-stage` | `psc-core` |
| Delete | `psc-scanner`, `psc-dlp-stage` | `psc-scanner`, `psc-dlp-stage` | `psc-dlp-stage` (leaves a delete marker) |
| Key | Quarantine key only | Quarantine key only | A multi-Region key (`mrk-…`) of this account and region, named in every write |
| Only through the cell's S3 endpoints | Yes, except uploads, which come from browsers | Yes | Yes |
| Writing to an existing key refused | **No** (see below) | Yes | Yes |

**Why so many Deny statements.** In one account an IAM policy can allow S3 access without the bucket policy. So the
Deny statements decide who gets in, and the Allow statements repeat it. Everyone is refused any object action other
than read, write and delete: versions, tags, ACLs and whatever S3 adds later. Only the IaC roles
(`psc-iac-deployer`, and `psc-iac-plan`, the name chosen here for the read-only plan role) may list a bucket.

## Rules the linter enforces (`ci-cd/scripts/s3_policy_lint.py`)

- Each policy has exactly the Deny statements the linter builds. A missing, changed or extra one fails.
- The Allow statements and the Deny exceptions match `manifest.json`, with role ARNs of the core account only.
- Fixed in the code, whatever the manifest says: the AI service has no access; who reads quarantine, who writes and
  reads intermediate, and who writes and deletes evidence; no role both reads quarantined originals and writes
  evidence; nobody may delete an object version.
- Each reader and writer also holds the matching right in `policies/kms/manifest.json`.

## What the adapters in the evidence service must do (1.5c-2)

- **Open, blocks 1.5c-2: the DLP stage reads the quarantined original.** `stages.py` hashes it once more, to detect a
  swap after the parse. ADR-0010 lets this stage read parse output only, and these policies and the quarantine rules
  above refuse the read, so every upload would fail. Proposed: use the scan's hash from the message, which the parser has
  checked against the bytes it parsed. A swap after the parse would then go unnoticed, but nothing processes those bytes any
  more. The messages must be signed first (ADR-0010 amendment 3). It removes a check, so it needs approval.
- Sign the browser upload as `psc-upload`. Core creates that upload today, so Core must assume this role for it; signed
  as `psc-core` it is refused.
- Send `If-None-Match: *` with every write to intermediate and evidence. A retry whose first attempt had succeeded
  gets 412. The DLP stage cannot read evidence to check. Before the first `accepted` report it may use a new key;
  after it, it must repeat only the report, because Core refuses the same upload with another key.
- Write evidence with a single `PutObject`, naming the tenant key by its full ARN and sending the `tenant` and
  `purpose` encryption context. Multipart uploads are refused.
- Expect 403, not 404, for a missing object, because the stages may not list the bucket.

## Not covered

- **Overwriting a quarantined file.** AWS documents create-only writes for `PutObject`, not for the browser's form
  POST. Today the stages' hashes detect a swap; nothing prevents it. Test POST in the dev account. If it does not
  work, decide between POST and a signed PUT with a fixed length.
- **Wrong tenant's key.** The policy cannot tell whose `mrk-…` key it is. The key policies bind each key to its
  tenant's encryption context.
- **Delete, then write again.** The DLP stage may delete and write evidence, so it can replace an object in two steps;
  the scanner can do the same in intermediate. Core does not notice (`INTERNAL_PIPELINE_CONTRACT.md`). The old evidence version
  stays for 30 days.
- **Restoring deleted evidence.** Nobody may read an old version, so a restore within the 30 days needs an approved,
  temporary policy change. That procedure is still to be written. Alarm C-12 reports deletes. Taking the delete away from
  the DLP stage, and leaving unrecorded objects to a clean-up job, is an alternative to decide with the adapters.
- **The roles themselves.** The policies trust role names, and a role deleted and created again under the same name
  passes the Deny statements. Trust and permission policies of these roles are part of the boundary. Alarm C-06 watches them.
- **Changes to the bucket itself** (policy, versioning, lifecycle, replication). IAM limits them; alarm C-05 reports them.
- **Permanent deletion of evidence at the end of its retention.** No role can do it yet. Offboarding destroys the
  tenant's keys instead.

Lifecycle deletions are not affected: AWS documents that a bucket policy cannot stop them.

## Not verified yet (needs the AWS dev account)

- AWS accepts the policies, and IAM Access Analyzer finds nothing.
- Requests carry what the conditions read: the role ARN for assumed roles, `aws:SourceVpce` through the interface
  endpoint, `s3:if-none-match`, and the key ARN when the bucket default applies.
- The pipeline's normal path works, and each refusal in the table above is really refused.
