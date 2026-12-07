# Security review — increment 1.5b (Core evidence module)

| Item | Value |
|---|---|
| Date | 2026-12-07 |
| Scope | Flyway V11 (`evidence_upload`, `evidence_record`, `evidence_version`, `evidence_mapping`, `evidence_upload_tenant`), `evidence` module (upload API, intake, evidence facts, storage port), `shared.security.SystemContext`, `transition.CoreTransitions`, guards G2/G8, OpenAPI and `evidence-record.schema.json` changes |
| Reviewer | Independent `security-reviewer` subagent (read-only); review and re-review |
| Decisions | ADR-0010 amendment 2 |

## Review — 0 critical, 0 high, 4 medium, 7 low

| # | Finding | Resolution |
|---|---|---|
| M1 | The database did not tie versions and mappings to an accepted upload; the application role could insert forged rows | Insert, version and mapping triggers; acceptance requires the version row; object-key CHECKs; narrowed INSERT grant; database tests as the application role |
| M2 | With uploads present, pack rules ran over empty facts; a rule true on `{}` could give an unearned Satisfied | G2 treats empty facts as not evaluable (`GUARDRAIL_G2_NO_EVIDENCE_FACTS`); unit and integration tests |
| M3 | Evidence ids cited in a proposal were not checked | G2, G8 and the Core-sourced transition require a non-empty subset of the requirement's accepted evidence; tests for fabricated, other-requirement and other-tenant ids |
| M4 | Presigned fields (signatures with real S3) would be stored in the idempotency table | Only the upload id is stored; replay presigns again or gets 409 |
| L1 | Callers of `EvidenceIntake` and `CoreTransitions` unrestricted | ArchUnit rules |
| L2 | Intake ignored tenant status | `evidence_upload_tenant` returns nothing for an inactive tenant |
| L3 | Accepted replay compared the hash only | All acceptance fields compared |
| L4 | Cleaned key could equal the quarantine key | Refused (service and trigger) |
| L5 | Later-stage columns writable early | Per-stage CHECKs |
| L6 | Some intake errors not audited | Data-access and state errors audited independently, then rethrown |
| L7 | Pinned version not tied to the assessment | Composite foreign key |
| Info | TM-07: the DLP outcome and version are what the pipeline reports | Recorded as residual; mTLS identity and signed attestation in 1.5c |

## Re-review — nothing blocking; 1 medium, 3 low, 1 info (all fixed)

| # | Finding | Resolution |
|---|---|---|
| R1 (medium, latent) | Approving an escalated Satisfied proposed it without evidence ids, so the citation check would always downgrade it once facts exist | The approval carries the escalated proposal's evidence ids (read under RLS for the same version and requirement); unit and guard tests |
| R2 | Moving to `failed` or `rejected` could write columns of stages never reached | Terminal moves may change only their own columns (a scan rejection may also record the scan) |
| R3 | `current_version_no` could move without a version row, and the basis then lost its contributors | Records start at version 1 and must point at an existing version (deferred check at commit); versions are numbered without gaps; contributors come from every mapped version |
| R4 | Two uploads for the same requirement accepted at once: the slower one failed and rolled back | Requirement status rows are locked first (definer function bound to the caller's tenant), in sorted order; two-upload concurrency test |
| R5 (info) | An accepted replay did not compare redaction count, categories and transformations | The full provenance is compared |

## Verification

- Negative checks, each run once and reverted: stage-order check removed from the trigger → the one-time-transition test fails; rule-set version check removed → the acceptance test fails.
- Concurrency: two parallel identical stage calls give one change and one no-op.
