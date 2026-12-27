# KMS key policies (increment 1.7 L3)

Reviewed key policy templates for one regional cell and for the image and pack signing keys all cells share
(D-23), written as data before any IaC tool or AWS
account exists. They implement ADR-0030 and the key inventory in SECURITY_ARCHITECTURE §3.
`make infra-check` runs `ci-cd/scripts/kms_policy_lint.py` and its self-tests on every change.

| File | Keys | Class |
|---|---|---|
| `tenant-key.json` | Per-tenant multi-region CMK (and its DR replica) | tenant |
| `cell-database-key.json` | Cell database key (RDS/Aurora storage, snapshots) | service (rds) |
| `quarantine-key.json` | Quarantine and intermediate buckets | service (s3) |
| `results-quarantine-key.json` | Results quarantine, testing account | service (s3) |
| `signing-key.json` | Job, export, session, workforce, OBO, image and pack signing keys (one template, per-key variables in `manifest.json`) | signing |
| `scp-tenant-key-guard.json` | Destruction guard SCP for keys tagged `psc:key-class=tenant` | SCP |

## Rules the linter enforces

The linter has two layers. Fixed invariants live in `kms_policy_lint.py`, so the manifest cannot
relax them; the manifest's `grants` list is the reviewed allowlist of who may do what on each key.

- Every (principal, action) in an Allow statement must be in that key's `grants`. Action names are
  matched case-insensitively against a closed table of KMS actions; `*`, `?` and unknown actions
  fail. Principals are role ARNs in a declared account variable: no `*`, no account root (which
  would hand the key to IAM policies), no literal account ids, no `NotAction`/`NotPrincipal`.
- The AI service role (`psc-ai-orchestrator`) appears in no key policy and in no grant. It gets
  Core-issued wrapped per-thread data keys only (ADR-0030 §1); the SCP also denies it every action
  on tenant keys.
- Tenant keys: one purpose per cryptographic statement, bound by `kms:EncryptionContext:purpose`
  and `kms:EncryptionContext:tenant`; `kms:ViaService` for S3 evidence objects; checkpoint grants
  need a `thread` context key; connector secrets are bound by `kms:EncryptionContext:SecretARN`
  under `psc/tenants/${tenant_id}/` via Secrets Manager, which sets its own context.
- Tenant keys: deletion, cancelling deletion, disabling, `PutKeyPolicy`, key material, primary
  region moves, `CreateGrant` and alias changes only for the offboarding role. `ReplicateKey` only
  for the provisioner, only to `${dr_region}` and only with `psc:key-class=tenant` on the replica.
- The DR replica (`tenant-replica` in the manifest) is checked as its own policy, rendered with
  `region = ${dr_region}`. The provisioning workflow must pass this policy explicitly: no
  condition key can check `ReplicateKey`'s `Policy` parameter, and a replica created without it
  gets the default key policy (account root), which hands the key to IAM. The SCP's crypto
  allowlist (below) is the preventive backstop; a detective check is listed under "Not verified".
- Service keys: every cryptographic grant goes through `kms:ViaService` for the declared service;
  `kms:CreateGrant` only with `kms:GrantIsForAWSResource`, and in a statement of its own: AWS sends that key with grant
  requests only, so it would switch off any other action beside it.
- Signing keys: `kms:Sign` only with `kms:SigningAlgorithm=ECDSA_SHA_256` (D-23) and `kms:MessageType=DIGEST`;
  no encrypt or decrypt. Key admins can switch aliases for rotation (ADR-0030 §3).
- Every key keeps one `PutKeyPolicy` holder, so no key becomes unmanageable.
- The SCP must be exactly the expected Deny statements, conditions included (an extra condition
  silently narrows a Deny). It guards the tenant-key actions above for everyone but the
  offboarding role in the core account, denies replicas outside the DR region or without the tag,
  denies changing the `psc:key-class` tag, denies cryptographic use of tenant keys to every
  principal except `psc-core` and `psc-dlp-stage` in the core account (so IAM delegation through a
  wrong key policy cannot reach tenant data, whatever a role is called), and denies the AI service
  every action on tenant keys.
- Non-tenant keys: destructive actions only for a `psc-key-admin` role.
- Tenant grants name the purposes each principal may use (the DLP stage: `evidence-object` only).
- Tenant keys are addressed by key ARN, never by alias: the SCP blocks alias changes on them.
- Duplicate JSON keys, other `Effect` or `Version` values and unsafe manifest variable values fail.

## Placeholders

`${core_account_id}`, `${testing_account_id}`, `${ci_account_id}`, `${pack_signing_account_id}`,
`${region}`, `${dr_region}` and `${tenant_id}` are filled at deployment by the IaC tool ADR-0014
selects (Terraform `templatefile` and OpenTofu use the same syntax). Region and accounts wait on
B-03 and the AWS account approval; nothing here assumes either. The provisioning code must
validate `tenant_id` (UUID only): a `*` or `/` would widen the `SecretARN` condition.

## Decisions still needed

- **Lockout safety check.** The tenant-key provisioner does not hold `PutKeyPolicy`; only the
  offboarding role does. So `CreateKey` and `ReplicateKey` will need
  `BypassPolicyLockoutSafetyCheck=true`. The alternative, letting the offboarding role create keys,
  conflicts with ADR-0030 ("runs only the offboarding workflow").
- **Rolling out a revised tenant template.** Today only the two-person offboarding role can change
  a tenant key's policy, so every rollout runs through it. A separate two-person policy-admin
  role, exempted for `PutKeyPolicy` only, is the alternative.
- **Cancelling a tenant-key deletion.** Nobody can do it today, which protects the deletion
  attestation but leaves no recovery from a wrong offboarding inside the 7-day window. This should
  be recorded in ADR-0030.
- **S3 and Secrets Manager replication to the DR region** (ADR-0024): no replication role is
  granted yet. It needs Decrypt on the primary and Encrypt on the replica, and the replicated
  objects must keep the `purpose`/`tenant` context. This waits until that behaviour is confirmed
  in the account. For S3, ADR-0024 rev 4 recommends a second copy by the DLP stage instead.
- **DLP-stage multipart writes.** The DLP stage has `GenerateDataKey` only on tenant keys
  (inventory: encrypt only). S3 multipart uploads with SSE-KMS also need `Decrypt`, so evidence
  objects must be written with a single `PutObject` (≤ 5 GB) unless this is widened.
- **IaC deployer and the database key.** `psc-iac-deployer` can use the cell database key via RDS,
  so it can restore a snapshot and read tenant database data. `kms:GrantOperations` is not limited
  yet. A dedicated restore role and a threat-model entry are open.

## Not verified yet (needs the AWS dev account)

- IAM Access Analyzer `ValidatePolicy` and a real `CreateKey`/`PutKeyPolicy`/`ReplicateKey`
  round trip. The linter checks the templates; `kms_render_check.py` checks the service and signing key
  policies as `modules/kms` renders them, and `scp_render_check.py` the SCP as `modules/org-guardrails` renders it.
  Nothing checks the rendered tenant key policies yet.
- **S3 encryption context:** S3 must pass the `purpose`/`tenant` context supplied with SSE-KMS
  (`x-amz-server-side-encryption-context`), including with S3 Bucket Keys off for evidence buckets.
- **`aws:RequestTag` on `ReplicateKey`**, as both the key-policy condition and the SCP use it.
- **Signing message type:** signers must send a digest (`MessageType=DIGEST`), for cosign and for
  Core's JWS signer.
- **SCP evaluation details:** that `aws:ResourceTag/psc:key-class` is evaluated for the alias
  actions (which authorise both alias and key); that the provisioner's `ReplicateKey` with `Tags`
  is not blocked by the tag-immutability Deny; and that S3 and Secrets Manager call KMS with the
  caller's identity, so the crypto allowlist keeps the S3 and Secrets Manager paths working.
- **Replica policy and tag in place after provisioning:** needs a detective control that
  compares each tenant key and replica with the reviewed template. AWS Config gets no read access to these keys
  (ADR-0013 amendment 4), so this must be a small check of our own (S-12). It is not built.

## Not covered here

- **Two-person approval** for the offboarding role (trust policy, session tags, MFA) and for pack
  signing ("after two approvals"); CloudTrail alarms on guarded calls (ADR-0030 §2).
- **Trust policies:** anyone who can assume `psc-core` or `psc-dlp-stage` gets their tenant-key
  access. An SCP stops only callers inside the account, not a cluster or another account.
- **SCP limits:** SCPs do not apply to the management account or to service-linked roles. The AI
  deny matches the role name, so a renamed or pathed AI role would escape it (key policies would
  still refuse it, because the role is in no grant).
- **One role for Core's signing keys and checkpoint wrapping:** Core is one deployment unit, so
  the job, export, session, workforce and OBO keys share `psc-core`. Core can wrap checkpoint keys
  for any thread; binding a thread to its OBO token is an application control. LLM traces must be
  encrypted through Core, the only holder of the `trace` purpose.
- **The other SCPs** are in `policies/scp`. One of them protects the roles that this guard excepts
  (ADR-0030 amendment 1). None is attached yet.
- **Decrypt for multipart uploads:** `psc-upload` (quarantine key) and `psc-worker-manager`
  (results-quarantine key) now hold `Decrypt` through S3, so they can read objects if their IAM
  policies allow `s3:GetObject`. Their IAM policies must not grant it; the worker manager hands out
  presigned URLs only.
- **ADR-0030 amendment:** the guarded action list, the replica denies, the crypto allowlist and
  the decisions above go beyond ADR-0030 §2 as approved; an amendment needs product-owner approval.
- **No CODEOWNERS** entry yet requires security review of `infrastructure/policies/`.
