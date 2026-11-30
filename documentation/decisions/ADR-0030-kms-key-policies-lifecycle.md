# ADR-0030 — KMS key policies, key lifecycle and destruction guard

| Status | Proposed · 2026-11-30 (resolves SR-14, SR-26; supports SR-04, SR-05) |
|---|---|
| Sources | P09-S47, P09-S53, ADR-0008, SECURITY_REVIEW |

1. **Per-purpose grants.** Tenant key policies grant each principal only the operations and purposes it needs, with conditions on `kms:EncryptionContext:purpose` (e.g. `evidence-object`, `column`, `secret`, `trace`, `checkpoint`) and `kms:ViaService` where applicable. The AI service has **no direct** permission on tenant keys: Core issues it **wrapped per-thread data keys** (GenerateDataKey with context `{tenant, thread, purpose=checkpoint}`), returned only with a valid OBO token for that thread; the AI service caches the plaintext data key in memory for the run only.
2. **Destruction guard.** An SCP denies `kms:ScheduleKeyDeletion`, `kms:DisableKey` and key-policy changes on tenant keys to every principal except an **offboarding role** that requires two-person approval (ticket + second approver) and runs only the offboarding workflow. CloudTrail alarms on any such call.
3. **Asymmetric key rotation** (job, token, export, pack, image signing): manual, annual or on suspicion — create new key, publish in JWKS alongside the old key, switch the signing alias, keep old public keys for verification of existing artefacts; worker manager pinned-key set updated through a signed configuration change.
4. **Symmetric tenant and environment keys:** automatic annual rotation.

**Requirement impact.** NFR-SEC-03, SECURITY_ARCHITECTURE §3.
