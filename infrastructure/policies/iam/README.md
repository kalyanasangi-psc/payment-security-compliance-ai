# Role policies (increment 1.7 I1, parts 7, 18 and 19)

Reviewed trust and permission policies. `modules/parser`, `modules/audit-batcher` and `modules/database-setup` fill the placeholders. `make infra-check` checks the templates
(`ci-cd/scripts/parser_policy_lint.py`), `make iac-check` what the module makes of them. The other roles that the KMS, S3 and
SQS policies name are not written yet.

| Role | Who may take it | What it may do |
|---|---|---|
| `psc-parser-launcher` | Pods of the service account `parser-launcher` in `psc-evidence`, in this cell's EKS cluster | Start, describe, list, stop and tag tasks of the parser cluster, from the parser task definition; give them the execution role |
| `psc-parser-execution` | ECS | Sign in to ECR; pull the image `psc-parser`, only from the parsers' VPC |
| `psc-audit-batcher` | Pods of the service account `audit-batcher` in `psc-core`, in this cell's EKS cluster | Log in to one business database, given by AWS's resource ID, as `psc_audit`; create anchors of batches, read and list anchors in the cell's anchor bucket |
| `psc-database-setup` | Pods of the service account `database-setup` in `psc-core`, in this cell's EKS cluster | Read the emergency password of one business database, given by the secret's full name |

- **The password's key is AWS's own,** so reading it needs no right on a key. Every reading raises C-16 (ADR-0014 amendment 4).
- **What the launcher may do with buckets, queues and the quarantine key** is in `policies/s3`, `sqs` and `kms`. Those policies grant it by themselves.
- **The batcher's right to log in** is its database login: it has no password. After a restore the new resource ID is a reviewed change (ADR-0017 amendment 6). The anchor bucket's own policy limits its writes further.
- **No remote shell** into a task, and no other cluster.
- **`Resource: "*"`** stands only where AWS offers nothing narrower: signing in to ECR, and listing tasks, which a condition limits to the cluster.
- **The program in the task has no role at all.** ECS uses the execution role before the program starts.

**Limits.** AWS has no condition for the subnets or the overrides of `RunTask`. A launcher that is taken over could start the
parser image with another command or in another network of the account. It can give the program at most the execution role,
which can pull this one image, and outside the parsers' VPC not even that.
