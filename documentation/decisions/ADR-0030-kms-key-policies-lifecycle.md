# ADR-0030 — KMS key policies, key lifecycle and destruction guard

| Status | Proposed · 2026-11-30 (resolves SR-14, SR-26; supports SR-04, SR-05); amendment 1 approved 2026-12-26 |
|---|---|
| Sources | P09-S47, P09-S53, ADR-0008, SECURITY_REVIEW |

1. **Per-purpose grants.** Tenant key policies grant each principal only the operations and purposes it needs, with conditions on `kms:EncryptionContext:purpose` (e.g. `evidence-object`, `column`, `secret`, `trace`, `checkpoint`) and `kms:ViaService` where applicable. The AI service has **no direct** permission on tenant keys: Core issues it **wrapped per-thread data keys** (GenerateDataKey with context `{tenant, thread, purpose=checkpoint}`), returned only with a valid OBO token for that thread; the AI service caches the plaintext data key in memory for the run only.
2. **Destruction guard.** An SCP denies `kms:ScheduleKeyDeletion`, `kms:DisableKey` and key-policy changes on tenant keys to every principal except an **offboarding role** that requires two-person approval (ticket + second approver) and runs only the offboarding workflow. CloudTrail alarms on any such call.
3. **Asymmetric key rotation** (job, token, export, pack, image signing): manual, annual or on suspicion — create new key, publish in JWKS alongside the old key, switch the signing alias, keep old public keys for verification of existing artefacts; worker manager pinned-key set updated through a signed configuration change.
4. **Symmetric tenant and environment keys:** automatic annual rotation.

**Requirement impact.** NFR-SEC-03, SECURITY_ARCHITECTURE §3.

**Amendment 1 · 2026-12-26 (approved by the product owner, with ADR-0014 amendment 1).** The guard of point 2 is attached by `modules/org-guardrails` to each core account, with that account's DR region. Its text
is unchanged. A second rule protects its exceptions: `psc-tenant-offboarding` and `psc-tenant-key-provisioner` change only from the management account; `psc-core` and `psc-dlp-stage` only through
`psc-iac-deployer` or the management account; nobody inside the account can take any of them. The wider guard list in `infrastructure/policies/kms/README.md` still needs its own approval.

**Amendment 2 · 2026-12-29 (milestone M7, approved with the M7 plan).** Test jobs and the withdrawal list (ADR-0012) are signed with an ECDSA P-256 key used for nothing else. Until M8 the private part is given to Core as a setting (`PSC_TESTING_JOB_PRIVATE_KEY`); `make local` makes it on the machine with mode 0600, outside the source. The testing service gets the public part only. Core signs nothing and hands out no job if a part is missing or the two do not fit. On AWS the key moves into KMS, and rotation follows point 3.
