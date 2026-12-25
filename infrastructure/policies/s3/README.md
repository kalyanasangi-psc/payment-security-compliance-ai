# S3 bucket policies of the evidence pipeline (increment 1.7 I1, part 5)

Reviewed bucket policies for the quarantine, intermediate and evidence buckets of one cell (ADR-0010).
`modules/s3-evidence` fills the placeholders. `make infra-check` checks the templates; `make iac-check` checks
what the module makes of them.

| | Quarantine | Intermediate | Evidence |
|---|---|---|---|
| Write | `psc-upload` | `psc-parser-launcher`, which signs the parser task's upload | `psc-dlp-stage` |
| Read | `psc-scanner`, `psc-parser-launcher` (signs the task's download) | `psc-parser-launcher` (hashes the output), `psc-dlp-stage` | `psc-core` |
| Delete | `psc-scanner`, `psc-parser-launcher`, `psc-dlp-stage`, `psc-sweeper` | `psc-parser-launcher`, `psc-dlp-stage`, `psc-sweeper` | `psc-dlp-stage` (leaves a delete marker) |
| Key | Quarantine key only | Quarantine key only | A multi-Region key (`mrk-…`) of this account and region, named in every write |
| Only through the cell's S3 endpoints | Yes, except uploads, which come from browsers | Yes | Yes, and not through the parser tasks' own endpoint |
| Writing to an existing key refused | **No** (see below) | Yes | Yes |
| Names | Any | Only `…/parsed-01` to `parsed-16`, which the sweeper deletes | Any |

**Why so many Deny statements.** In one account an IAM policy can allow S3 access without the bucket policy. So the
Deny statements decide who gets in, and the Allow statements repeat it. Everyone is refused any object action other
than read, write and delete: versions, tags, ACLs and whatever S3 adds later. Only the IaC roles
(`psc-iac-deployer`, and `psc-iac-plan`, the name chosen here for the read-only plan role) may list a bucket.

## Rules the linter enforces (`ci-cd/scripts/s3_policy_lint.py`)

- Each policy has exactly the Deny statements the linter builds. A missing, changed or extra one fails.
- The Allow statements and the Deny exceptions match `manifest.json`, with role ARNs of the core account only.
- Fixed in the code, whatever the manifest says: the AI service has no access; who reads quarantine, who writes and
  reads intermediate, who writes evidence, and who deletes in each bucket; the sweeper only deletes, and never
  evidence (ADR-0010 amendment 10); no role both reads quarantined originals and writes
  evidence; nobody may delete an object version.
- Each reader and writer also holds the matching right in `policies/kms/manifest.json`.

The pipeline's own tests run each stage with only the object actions in the manifest (`evidence-collection/tests/pipeline/test_store_access.py`).

## What the adapters must do (1.5c-2)

Built in `pipeline/aws_s3.py` and `pipeline/aws_parser.py` (ADR-0010 amendments 11 and 12), except the browser upload. Tested against
an emulator that does not enforce these policies.

- **Not built:** sign the browser upload as `psc-upload`. Core creates that upload today, so Core must assume this role for it; signed
  as `psc-core` it is refused.
- Send `If-None-Match: *` with every write to intermediate and evidence. A retry whose first attempt had succeeded
  gets 412. The DLP stage cannot read evidence to check. Before the first `accepted` report it uses a new key
  for every attempt and deletes the uncertain one; after it, it repeats only the report (both built), because Core
  refuses the same upload with another key.
- Write evidence with a single `PutObject`, naming the tenant key by its full ARN and sending the `tenant` and
  `purpose` encryption context. Multipart uploads are refused.
- Parser output: the launcher tries to read `parsed-01` to `parsed-16` in turn and signs a link for the first name it
  does not find. The signature covers `If-None-Match: *`, the content type, the bucket's owner and `x-amz-meta-run`, the
  run's id. The launcher takes an object only if it carries its own run's id. 409 `ConditionalRequestConflict` is a
  temporary error.
- Report every storage error as `StoreUnavailableError`, so that it is tried again.
- Expect 403 `AccessDenied`, not 404, for a missing object, because the stages may not list the bucket. The code asks with
  GET only, because the answer to a HEAD does not say why it was refused.

## Not covered

- **Overwriting a quarantined file.** AWS documents create-only writes for `PutObject`, not for the browser's form
  POST. Today the parse stage's hash check detects a swap before the parse; nothing prevents it. Test POST in the dev account. If it does not
  work, decide between POST and a signed PUT with a fixed length.
- **Wrong tenant's key.** The policy cannot tell whose `mrk-…` key it is. The key policies bind each key to its
  tenant's encryption context.
- **Delete, then write again.** The DLP stage may delete and write evidence, so it can replace an object in two steps;
  the parser launcher can do the same in intermediate. Core does not notice (`INTERNAL_PIPELINE_CONTRACT.md`). The old evidence version
  stays for 30 days.
- **Restoring deleted evidence.** Nobody may read an old version, so a restore within the 30 days needs an approved,
  temporary policy change. That procedure is still to be written. Alarm C-12 reports deletes. Taking the delete away from
  the DLP stage, and leaving unrecorded objects to a clean-up job, is an alternative still to be decided.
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
- S3 refuses a parser link without one of its signed headers, for another name, after 15 minutes, for a taken name, and
  from outside the cell's endpoints. A link does not outlive the session of the role that signed it.
- The pipeline's normal path works, and each refusal in the table above is really refused.
