# Security review — increment 1.5c-1 (local evidence pipeline, ClamAV, malicious-file gate, mTLS intake)

| Item | Value |
|---|---|
| Date | 2026-12-08 |
| Scope | Python pipeline (`evidence-collection/src/psc_evidence/pipeline/`, gate #28 corpus and tests, `clamav/clamd.conf`, `compose.yaml`, `Makefile`); Core pipeline listener and intake endpoints (`identityaccess/internal/listener/`, `evidence/internal/PipelineIntakeController`, `shared/security/PipelineAuthz`), `INTERNAL_PIPELINE_CONTRACT.md` |
| Reviewer | Independent `security-reviewer` subagents (read-only): Core side review and re-reviews; Python side review and re-review |
| Decisions | ADR-0010 amendment 3; ClamAV licence exception (`ci-cd/licence-exceptions.json`); release gate #28 |

## Core pipeline listener — 0 high, 4 medium, 6 low

Fixed: refusals before an identity is known are capped per reason, and the connector's threads and connections are limited (audit flooding); audit stores a certificate fingerprint, never subject text; certificates must be issued directly by the single pipeline CA and marked for client use; TLS 1.3 only with a 5-minute session lifetime; store passwords required; filter errors return 5xx, and any non-pipeline handler on the pipeline port returns 404; each identity may report `rejected` only for its own stage (parser: parse, DLP: DLP); the reporting identity is recorded in every intake audit event; Core refuses an acceptance or rejection whose original hash differs from the one recorded on receipt (`ORIGINAL_HASH_MISMATCH`).

Recorded: the pipeline port must be reachable only by the pipeline tasks (network policy, 1.7); no certificate revocation yet (short-lived certificates, 1.7); a count of suppressed refusals pending at shutdown is lost; no test forces a filter error.

## Python pipeline — review: 2 high, 4 medium, 6 low, gate gaps

| # | Finding | Resolution |
|---|---|---|
| H1 | Parsed bytes were not tied to scanned bytes | Single-pass hash and scan; hash carried in messages and re-checked by parse and DLP (`object_changed`); Core checks the original hash on acceptance and rejection; gate item swaps the object after scanning |
| H2 | ClamAV defaults report OK for content they skipped | Pinned `clamd.conf` with limit, encryption and broken-content alerts and explicit limits; any detection rejects with its own code; gate items exceed clamd limits |
| M1 | Stage-order refusals dropped silently | Dead-lettered with an operator alert |
| M2 | Local sandbox not a filesystem boundary | Child output opened without following links and checked; address-space limit failure fatal except on macOS; local runner documented as development-only; isolation sign-off for gate #28 depends on the 1.5c-2 task |
| M3 | Parent memory exhaustion from child output | Output cap 4× input; single decode |
| M4 | Crash leftovers | Dedicated temp root, start-up sweep, kill tests |
| L1–L6 | Non-finite floats, child reason codes, proxy errors, macOS watchdog, duplicate forwarding | Fixed or documented; content type from object metadata deferred to 1.5c-2 (signed `Content-Type`) |
| G1–G4 | Gate gaps | Leftover checks include sidecars and temp dirs; 11 corpus items added (44 in total); deterministic timeout; exact reason set |

## Python pipeline — re-review: nothing blocking

Fixed: an upload could get stuck when forwarding failed after Core recorded the stage (retry now only resends; redelivery after a crash progresses); the in-memory Core checks the original hash on rejection too; direct parser tests for inputs ClamAV now stops first; cleanup failures dead-lettered under their own stage; over-cap objects are not read. Recorded for 1.5c-2: the age-based start-up sweep must become S3 lifecycle rules once queues are durable.

During the fixes the pipeline's input cap was aligned with the published upload limit (209,715,200 bytes); over-cap objects are reported `failed` (`too_large`).

## Verification

- Gate #28: 44 of 44 corpus items stopped at the expected stage, with no DLP call, no acceptance and nothing left behind.
- Negative checks (reverted): archive ratio limit removed → gate fails (43/44); scanner bypassed → gate fails (33/44); pipeline identity check removed → Core test fails.
- Cross-language end to end (Java test running the Python stages, real ClamAV and Core over mTLS): clean CSV accepted; synthetic PAN redacted and accepted; track data rejected with only the hash kept; EICAR rejected at scan.
