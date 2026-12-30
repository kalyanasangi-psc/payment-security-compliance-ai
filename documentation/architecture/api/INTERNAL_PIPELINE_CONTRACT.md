# Internal pipeline contract (Core intake)

Status: **draft for review**, increment 1.5c-1 | ADR-0010 rev 3 (amendments 1–10), ADR-0034 (listener pattern)

This is the HTTP contract between the evidence pipeline stages (scanner, parser, DLP) and Core's
`EvidenceIntake`, and between the sweeper and Core. It is internal: it is **not** part of `openapi-core.yaml`, it is served only on
the pipeline listener, and it is authorized by the caller's client-certificate identity instead of
an `x-authz` action. `AuthzContractTest` and `ModuleBoundaryTest` enforce this carve-out.

## 1. Listener and transport

| Item | Value |
| --- | --- |
| Port | `psc.pipeline.port` (`PSC_PIPELINE_PORT`, default 8082); separate from the customer (8080) and admin (8081) listeners |
| Protocol | HTTPS, **TLS 1.3 only**, HTTP/1.1 |
| Server certificate | `psc.pipeline.key-store` (PKCS12, exactly one private key) and `psc.pipeline.key-store-password` |
| Client CA | `psc.pipeline.trust-store` (PKCS12 holding **exactly one** CA certificate with keyCertSign, no keys) and `psc.pipeline.trust-store-password` |
| Limits | 16 worker threads, 64 connections, accept queue 16, 5 s connection and keep-alive timeouts; TLS sessions resumable for 300 s (cache 1,000) |
| Identities | `psc.pipeline.subjects.scanner`, `.parser`, `.dlp`, `.sweeper`, `.collector`, `.tester`: one exact X.500 subject each, all distinct |
| Paths | only `/internal/**` on this port; every other path is 404 here, and `/internal/**` is 404 on the customer and admin listeners (including encoded, case, `//` and `;param` variants) |
| Session, cookies, CSRF | none (stateless; callers are services, never browsers) |
| Body | `Content-Type: application/json`, `Content-Length` required, at most 64 KiB; unknown fields are rejected |

Outside the `local` and `test` profiles Core **refuses to start** without the trust store, key store,
both store passwords (a password-less PKCS12 store skips its integrity check) and all six subjects. In `local`/`test` the listener is off unless the trust store is configured.

### Client certificate verification

1. The server requests a client certificate in the handshake and advertises the pipeline CA(s).
2. A presented chain is validated with PKIX against the pipeline trust store (signature, validity,
   basic constraints, key usage, extended key usage). A chain that does not validate, including a
   leaf whose extended key usage excludes `clientAuth`, **fails the handshake** and is audited
   (`pipelineAuthentication`, reason `untrusted_client_certificate`).
3. A connection without a certificate completes the handshake, but every request on it is refused
   with 401 and audited (reason `no_client_certificate`).
4. The leaf must be within its validity period at request time (401, reason
   `certificate_not_valid_now`), be **issued directly by the pipeline CA** (no intermediates; 403,
   `issuer_not_pipeline_ca`), not be a CA and carry the `clientAuth` extended key usage (403,
   `not_a_client_certificate`).
5. The leaf's subject must **equal** (X.500 canonical comparison) one configured subject; otherwise
   403, audited (reason `unknown_subject`).
6. The mapped identity is checked against the operation (section 3) independently of step 5.

**Audit of these refusals** (`pipelineAuthentication`, platform event): details are the reason, the
leaf's SHA-256 fingerprint (`certificateSha256`), the issuer only when it is the pipeline CA
(otherwise `unrecognised`), and the remote address. No subject or other certificate text is stored,
because anyone reaching the port chooses it. Each reason is audited individually at most 20 times a
minute; the excess is recorded as one `suppressed_refusals` event per reason with a `count`. The
summary is written with the next refusal after the minute ends, so a count still pending at shutdown
is lost, and a burst of one reason can hide individual events of a real misconfiguration for the
rest of that minute (they are still counted). Handshake refusals carry no remote address (the
JSSE engine has no peer host); request-level refusals do.

**Revocation (1.7 L4).** Every request is checked against a CRL issued by the pipeline CA
(`psc.pipeline.crl`, a DER file kept current by the deployment; required outside `local`/`test`).
Because the check runs per request, it also covers resumed TLS sessions. Outcomes:
- **Revoked certificate:** refused with 403 `PIPELINE_FORBIDDEN`, audited as `certificate_revoked`.
- **CRL no longer usable** (past its next update plus `psc.internal-tls.crl-grace`, or older than
  `psc.internal-tls.crl-max-age`): every certificate is refused with **503
  `REVOCATION_STATUS_UNAVAILABLE`** and `Retry-After: 60`, audited as
  `revocation_status_unknown`. This is Core's outage, so stages retry it.
- **Replacement CRL refused** (bad signature or algorithm, another issuer, a critical CRL or entry
  extension, an indirect entry, a lower number or older this-update, or already unusable): the
  last good CRL is kept.

OCSP is not used; delta, partitioned and indirect CRLs are not supported.
The trust store must contain **only** the pipeline CA, because any certificate it issues with a
configured subject is accepted. In production the CA is AWS Private CA in general-purpose mode
with a complete CRL (ADR-0018 amendment 2).

## 2. Endpoints

Stage reports are `POST /internal/evidence/uploads/{uploadId}/{operation}`; the sweeper's two operations are at the end
of this section. `{uploadId}` is the
upload's UUID. No request carries a tenant, assessment or version: Core takes them from the upload
row. Each call maps to one `EvidenceIntake` method (backend `com.psc.core.evidence.EvidenceIntake`).

| Operation | Identities | `EvidenceIntake` method | Request body |
| --- | --- | --- | --- |
| `received` | scanner | `received(uploadId, sha256, sizeBytes)` | `{"sha256": "<64 lower-case hex>", "sizeBytes": <int ≥ 1, ≤ declared size>}` |
| `scanned` | scanner | `scanned(uploadId, scannerVersion, verdict, reason)` | `{"scannerVersion": "<tool version>", "verdict": "clean" \| "rejected", "reason": "<code>"}`; `reason` only (and required) when `rejected` |
| `parsed` | parser | `parsed(uploadId, parserVersion, intermediateSha256, originalSha256)` | `{"parserVersion": "<tool version>", "intermediateSha256": "<64 lower-case hex of the intermediate object the parser wrote>", "originalSha256": "<64 lower-case hex of the original bytes the parser read>"}`; all required. Core records the hash; a replay with another hash is `409 CONFLICTING_OUTCOME` |
| `accepted` | dlp | `accepted(uploadId, cleaned)` | see below |
| `rejected` | parser (`stage: "parse"` only), dlp (`stage: "dlp"` only) | `rejected(uploadId, stage, reason, originalSha256)` | `{"stage": "parse" \| "dlp", "reason": "<code>", "originalSha256": "<64 lower-case hex>"}`; `originalSha256` is required and must equal the hash recorded on receipt (`409 ORIGINAL_HASH_MISMATCH` otherwise); only that hash is kept. Another stage for the caller is 403: no identity may record a verdict for a stage it did not run |
| `failed` | scanner, parser, dlp | `failed(uploadId, stage, reason, handover)` | `{"reason": "<code>", "handover": <bool, default false>}` (processing failure, not a content verdict). Core takes the stage from the caller's identity |

`accepted` body:

```json
{
  "objectKey": "<tenantId>/<uploadId>/<leaf>",
  "integritySha256": "<64 lower-case hex of the stored cleaned object>",
  "classification": "public | internal | confidential | restricted",
  "dlpOutcome": "clean | redacted",
  "rulesetVersion": "<must equal Core's packaged DLP rule-set version>",
  "redactionCount": 0,
  "categories": ["pan"],
  "transformations": [
    {"step": "parse", "tool": "parser", "version": "1.0.0", "at": "2026-12-07T10:00:00Z"}
  ],
  "originalSha256": "<64 lower-case hex of the exact original bytes the scanner streamed to ClamAV>",
  "inputSha256": "<64 lower-case hex of the intermediate object the DLP stage read>"
}
```

Field formats enforced by the intake: `<code>` (reason, category) is `^[a-z][a-z0-9_]{0,63}$`; tool
versions are `^[A-Za-z0-9][A-Za-z0-9._+:-]{0,63}$`; transformation `step` is one of `parse`, `ocr`,
`redact`, `normalize`, `chunk`, `embed`; `objectKey` must lie under the upload's own
`<tenant>/<upload>/` prefix; `categories` ≤ 64 and `transformations` ≤ 32 entries. A DLP result of
"rejected" is reported through `rejected` with `stage: "dlp"`, never through `accepted`.

`scanReports` is optional: what a SARIF, Trivy or CycloneDX file says, after the DLP step. At most 20
reports with `format`, `tool`, `toolVersion`, `target`, `scannedAt`, `completed`, `components`, `findings` (number),
`notUnderstood` and at most 500 `items` each (`rule`, `title`, `severity`, `component`,
`componentVersion`, `fixedVersion`, `place`, `line`). Code excerpts are never sent.
A file with more than 20 reports is rejected (`too_large`). Values are cut before DLP and never changed
after it; one that no longer fits is left out. Lengths are counted in UTF-16 units. Because of them the
body of `accepted` may have 1 MiB, for the DLP identity only; every other body stays at 64 KiB.

`originalSha256` is required on `parsed`, `accepted` and `rejected` and must equal the hash the scanner
reported in `received` (the hash of the bytes it scanned). Otherwise the report is refused with
`409 ORIGINAL_HASH_MISMATCH` (audited, with the reporting identity). This detects content that
changed between scan and parse when the parser and DLP stages are honest (scan-to-parse TOCTOU,
pipeline review H1); Core compares reported hashes and never sees the bytes, so a compromised parser
or DLP host remains the TM-07 residual. The hash is checked after the stage checks: an out-of-order
or terminal call gets `STAGE_ORDER` or `UPLOAD_TERMINAL`, and a replay naming another original gets
`CONFLICTING_OUTCOME`. A missing receipt hash counts as a mismatch. The accepted version's
provenance records it as `pipeline.originalSha256`. Missing is 400; malformed is
`409 INVALID_INPUT`. A scan-stage rejection reported through
`scanned` with `verdict: "rejected"` carries no `originalSha256`; Core keeps the receipt hash.

`inputSha256` is required on `accepted` and must equal the `intermediateSha256` the parser reported
with `parsed`; otherwise the acceptance is refused with `409 INPUT_HASH_MISMATCH` (audited, with the
reporting identity), checked after the stage checks like the original hash. This binds the DLP
stage's input to the parser's output (security review of the originalSha256 change, Medium). The
accepted version's provenance records it as `pipeline.intermediateSha256`. Core stores the parser's
hash once, only with the `scanned -> parsed` transition, which requires it (migration V12). The
database binds acceptance too: an upload without the hash is never accepted, and an evidence
version must record exactly the upload's hash. An upload parsed before V12 has no hash; its
acceptance is refused with `409 INTERMEDIATE_HASH_MISSING`, and it can still be rejected at DLP or
reported `failed`.

**What these checks do and do not prove.** Core compares hashes that the stages report; it never
sees the bytes. Together the two checks detect content that changed between scan, parse and DLP
when every stage is honest. What they rely on, and what they do not cover:

- They do not stop a compromised parser or DLP host, which can report the expected hashes while
  writing other content (TM-07 residual).
- Each stage must hash exactly the bytes it uses, from the same read: the scanner the bytes it
  streams to ClamAV, the parser the bytes it writes, the DLP stage the bytes it processes. A stage
  that hashes a separate read moves the swap inside that stage. Core cannot check this. On AWS the parser task checks
  the original's hash on the bytes it parses, and the launcher hashes the stored output, because it does not trust the
  task (ADR-0010 amendment 12).
- Core does not read the stored cleaned object, so it never compares it with `integritySha256`; an
  overwrite in the evidence bucket after acceptance is not detected at intake.
- Only the parser launcher's role, which signs the parser task's link, may write the intermediate prefix and only the DLP stage the evidence prefix
  (IAM and bucket policy, 1.5c-2); otherwise anyone with write access can replace an object between
  stages.
- Forged stage messages cannot get content accepted that was not scanned, because `parsed` names the original the
  parser read (ADR-0010 amendment 7). They can still make an upload fail or leave its original undeleted.
  On AWS the queue policies let one role send to each queue (`infrastructure/policies/sqs`).
- The binding starts at the scan, not at the upload. A file replaced before the scan is scanned and accepted
  normally, and the provenance names the original uploader.
- The hashes do not cover the object's content type. Rewriting the same bytes with another type changes how the
  parser reads them, which can cost the DLP stage context (a CSV read as plain text loses its column names).

**1.5c-2 residual: quarantine-object pinning.** The quarantine object is read by key, and nothing
yet stops it being overwritten between the scan and the parse; the parse stage's hash check detects it.
The DLP stage does not read the original and passes on the scanner's hash (ADR-0010 amendment 6), so a
swap after the parse goes unnoticed; it cannot change the evidence. Reading a
fixed S3 `VersionId` is not possible, because the bucket is unversioned (ADR-0010). Whether the
bucket can refuse overwrites depends on S3 supporting create-only browser form uploads, which AWS
does not document: to be tested in the dev account (`infrastructure/policies/s3/README.md`). The
bucket policies do refuse a write to an existing key in the intermediate and evidence buckets, but a
role that may also delete there (parser launcher, DLP stage) can still delete the object and write it again.

### Response (200)

```json
{"stage": "received", "changed": true, "evidenceId": null}
```

`stage` is the upload's internal stage after the call; `changed` is false for a same-outcome
replay; `evidenceId` is set once accepted.

### Idempotency

Every operation is idempotent by content: repeating a call with the same report returns 200 with
`changed: false`; a different report for a stage already reported is `409 CONFLICTING_OUTCOME`.
Transitions are one-time and forward only. Callers may therefore retry on timeouts and 5xx without
an idempotency key.

Repeated messages (ADR-0010 amendment 9):
- `received`, `scanned` (clean) and `parsed` are also repeats when the upload is further on without an outcome.
  `stage` in the answer is then the upload's current stage, which tells the caller not to send the next message.
- A clean scan is a repeat whatever the scanner version; the first version stays recorded.
- After an outcome the answer is `UPLOAD_TERMINAL`. Exceptions: a repeat of the report that led to it, and a report that
  contradicts that outcome at the same step (`CONFLICTING_OUTCOME`), such as another reason for a failure.
- A refused `scanned`, `rejected` or `failed` is audited with the reason it reported (`reportedReason`).
- `accepted` with the same content under another object key, whatever the processing times, is `ALREADY_ACCEPTED`:
  the caller deletes its own copy.

`failed` counts only while it is the caller's turn:

| Identity | Upload stage | Also with `handover: true` |
| --- | --- | --- |
| scanner | `created`, `received` | `scanned` |
| parser | `scanned` | `parsed` |
| dlp | `parsed` | not allowed (`INVALID_INPUT`) |

`handover` means that the stage has reported its result but could not send the next stage's message. A caller sets it
only if its own report was answered `changed: true`.

The full table of answers is `evidence-collection/tests/pipeline/intake_cases.json`; it is tested against Core and
against the pipeline tests' in-memory Core. It covers the order of stages, not the other checks of each report.

### The sweeper's operations (ADR-0010 amendment 10)

| Operation | Request body | Response (200) |
| --- | --- | --- |
| `POST /internal/evidence/cleanups/claim` | `{"limit": <1–100>}` | `{"uploads": [{"uploadId": "<uuid>", "objectKey": "<tenant>/<upload>/<uuid>"}]}`: finished uploads older than 13 hours whose deletion is not confirmed. Each is handed out again after 10 minutes until it is |
| `POST /internal/evidence/uploads/{uploadId}/cleaned` | `{}` | `{"changed": <bool>}`; false if Core already knew. Audited in the upload's tenant as `evidenceUploadCleaned` |

The sweeper reports `cleaned` only after deleting the original and all of `<tenant>/<upload>/parsed-01` to `parsed-16`.
These operations also cover uploads of suspended tenants. Refusals with 403, 404 and 409 are
audited as platform events, and so is every claim that hands out work (`evidenceCleanupsClaimed`: count, certificate).

Core itself fails an upload that has no outcome 12 hours after its creation (`evidenceUploadFailed`, `raisedBy: system`);
later stage reports get `UPLOAD_TERMINAL`.

### The collector's operations (ADR-0023 amendment 2)

| Operation | Request body | Response (200) |
| --- | --- | --- |
| `POST /internal/collections/claim` | `{}` | `{"jobId", "lease", "assignment": {"provider", "baseUrl", "resource", "capability", "credential"}}`, all null if there is none. `capability` is null for a check of the connection. This is the only answer that carries a credential; it is never logged |
| `POST /internal/collections/{jobId}/result` | `{"lease", "sha256", "sizeBytes", "notRead", "collectorVersion"}` | `{"fields": {…}}`, the signed form for the file, or null if it says nothing new. The same report again gives a new form for the same upload |
| `POST /internal/collections/{jobId}/checked` | `{"lease", "collectorVersion"}` | the connection works |
| `POST /internal/collections/{jobId}/failed` | `{"lease", "reason"}` | `reason`: `access_refused`, `not_found`, `rate_limited`, `source_unavailable`, `address_forbidden`, `unexpected_answer`, `too_large`, `upload_failed`, `internal_error` |

An unknown job, another lease or a lease that ran out (after five minutes) gives 404 `UNKNOWN_JOB`. A job that
ended, or whose file has arrived, refuses with 409 `JOB_ENDED`; from then on the checks of the file decide. The file itself is then reported by
scanner, parser and DLP like every upload. The scanner's report must fit the checksum the collector announced.

### The testing service's operations (ADR-0012 amendment 1)

| Operation | Request body | Response (200) |
| --- | --- | --- |
| `POST /internal/test-jobs/claim` | `{}` | `{"jobId", "lease", "job"}`, all null if there is none. `job` is the signed job (JWS, ES256, type `psc-test-job+jws`) |
| `POST /internal/test-jobs/withdrawn` | `{}` | `{"list"}`: the signed list (type `psc-test-withdrawals+jws`) with `iat`, `jobs` and `everything`. 404 if this Core has no key for jobs |
| `POST /internal/test-jobs/{jobId}/alive` | `{"lease"}` | `{"ended"}`: false, and the lease holds for another minute; or true, if the test is not permitted any more and has to stop |
| `POST /internal/test-jobs/{jobId}/result` | `{"lease", "sha256", "sizeBytes", "requests", "toolVersion"}` | `{"fields": {…}}`, the signed form for the file (at most 1 MiB). The same report again gives a new form for the same upload |
| `POST /internal/test-jobs/{jobId}/failed` | `{"lease", "reason"}` | `reason`: `isolation_failed`, `isolation_mismatch`, `image_missing`, `target_unavailable`, `job_invalid` (these mean "blocked"), `tool_failed`, `time_over`, `limit_reached`, `not_complete`, `stopped`, `upload_failed`, `internal_error` |

An unknown job, another lease or one that ran out gives 404. A job that ended refuses with 409. Core looks at the permission again
at `claim` and at `result`. The file is reported by scanner, parser and DLP like every upload.

## 3. Identity-to-operation matrix

| Identity | received | scanned | parsed | accepted | rejected | failed |
| --- | --- | --- | --- | --- | --- | --- |
| scanner | yes | yes | – | – | – | yes |
| parser | – | – | yes | – | yes, `stage: "parse"` only | yes |
| dlp | – | – | – | yes | yes, `stage: "dlp"` only | yes |
| sweeper | – | – | – | – | – | – |

Only the sweeper may call `cleanups/claim` and `cleaned`, only the collector the operations under `/internal/collections`, and only the tester those under `/internal/test-jobs`.

A scan rejection is reported by the scanner through `scanned` with `verdict: "rejected"`, never
through `rejected`. Any other combination is refused with `403 PIPELINE_IDENTITY_NOT_PERMITTED` and
audited before the intake is called (platform event, action `pipeline<Operation>`, details
`identity`, `uploadId` and `reason`: `identity_not_permitted` for an operation outside the table,
`stage_not_permitted` with `stage` for a `rejected` at another identity's stage).

### Reporting identity in intake audit events

Every audit event the intake writes for a call over this listener carries `identity`
(`scanner` | `parser` | `dlp`) and `certificateSha256`, the SHA-256 fingerprint of the client
certificate that made the call: the success events (`evidenceUploadReceived`, `evidenceUploadScanned`,
`evidenceUploadParsed`, `evidenceAccepted`, `evidenceUploadRejected`, `evidenceUploadFailed`) and
the refusals (in the upload's tenant, or as a platform event for an unknown upload). The value is
the identity mapped from the verified certificate and the fingerprint of that certificate's TLS
session, passed to the intake as a scoped value private to the evidence module; no certificate text
is recorded and the public `EvidenceIntake` interface is unchanged. A `stage_not_permitted` refusal
carries the fingerprint too. In-process calls with no pipeline caller have neither detail.

## 4. Errors (problem+json, RFC 9457)

**Readiness.** A worker asks whether Core accepts its certificate by posting `{}` to `failed` for the all-zero upload id.
Core answers 400 `INVALID_REQUEST` once the certificate has been accepted; it is not audited and touches no upload. It
does not prove that the identity may call the stage's operations.

| Status | `code` | When | Audited |
| --- | --- | --- | --- |
| 400 | `INVALID_REQUEST` | malformed JSON, unknown field, missing required field, unknown enum value, non-UUID `uploadId` | no (never reaches the intake) |
| 401 | `PIPELINE_UNAUTHENTICATED` | no client certificate, or leaf not valid now | yes, `pipelineAuthentication` (bounded) |
| 403 | `PIPELINE_FORBIDDEN` | leaf not issued directly by the pipeline CA, not a client certificate, revoked by the CA's CRL, or subject not a pipeline identity | yes, `pipelineAuthentication` (bounded) |
| 503 | `REVOCATION_STATUS_UNAVAILABLE` | the CA's CRL can no longer be used (stale or too old); `Retry-After: 60` | yes, `pipelineAuthentication` (bounded) |
| 403 | `PIPELINE_IDENTITY_NOT_PERMITTED` | identity may not call this operation, or may not reject at that stage | yes, `pipeline<Operation>` |
| 403 | `FORBIDDEN` | wrong method on an internal path | no |
| 404 | `NOT_FOUND` | path not served on this listener | no |
| 404 | `UNKNOWN_UPLOAD` | upload does not exist or, for stage reports, its tenant is not active | yes (platform event) |
| 409 | `STAGE_ORDER` | call too early: an earlier stage has not reported | yes (upload's tenant) |
| 409 | `UPLOAD_TERMINAL` | upload already accepted, rejected or failed | yes |
| 409 | `CLEANUP_NOT_CLAIMED` | `cleaned` for an upload that was never handed out for deletion | yes (platform event) |
| 409 | `STAGE_PASSED` | `failed` from a stage the upload has already passed | yes |
| 409 | `ALREADY_ACCEPTED` | `accepted` with the recorded content under another object key | yes |
| 409 | `CONFLICTING_OUTCOME` | a different report for a stage already reported | yes |
| 409 | `INVALID_INPUT` | a field fails the intake's format checks (hash, version, reason, classification, rule-set version, key prefix, rejected DLP outcome) | yes |
| 409 | `ORIGINAL_HASH_MISMATCH` | `parsed`, `accepted` or `rejected` names an original other than the one scanned (recorded on receipt) | yes |
| 409 | `INPUT_HASH_MISMATCH` | `accepted` names an input other than the intermediate the parser reported | yes |
| 409 | `INTERMEDIATE_HASH_MISSING` | `accepted` for an upload parsed before V12 (no recorded intermediate hash) | yes |
| 409 | `SIZE_EXCEEDS_DECLARED` | received size larger than the declared upload size | yes |
| 409 | other intake codes (for example `VERSION_IMMUTABLE`, `NOT_FOUND`) | refused by the intake's guards | yes |
| 409 | `CONCURRENT_UPDATE` | lock timeout; retry | no |
| 411 | `LENGTH_REQUIRED` | no `Content-Length` | no |
| 413 | `PAYLOAD_TOO_LARGE` | body over 64 KiB (`accepted`: 1 MiB) | no |
| 500 | `INTERNAL_ERROR` (or the servlet container's error body) | unexpected failure, including a failure in the listener's own filters; retry with backoff | intake failures yes (`INTERNAL_ERROR`) |

A TLS handshake refused for an untrusted chain, or attempted with TLS 1.2 or lower, produces no HTTP
response; the client sees a handshake failure. Plain HTTP to the port is answered 400 by Tomcat.

Clients should treat 4xx (except 409 `CONCURRENT_UPDATE`) as final for that report, and retry 5xx
and transport errors with bounded backoff, then report `failed`.

## 5. Security notes

- The tenant is never taken from the request; `EvidenceIntake` binds the upload's own tenant
  (ADR-0010 amendment 2).
- With per-stage identities only the DLP identity can report `accepted`, which replaces a signed DLP
  attestation (product-owner decision, 1.5c). Residual: compromise of the DLP host (TM-07).
- No certificate text chosen by a caller is written to the audit store (fingerprint only); refusal
  audit volume is bounded per reason and window, and the connector's threads and connections are
  capped, so an exposed port cannot flood the audit log or exhaust the shared database pool through
  this path.
- Network policy must still restrict the pipeline port to the pipeline tasks. It is a hard
  dependency: with 64 connections and a 5 s keep-alive, idle connections from anyone who can reach
  the port could lock out the real stages. Review 1.5c recommends a release gate for it in 1.5c-2.
- The `remote` audit detail is `getRemoteAddr()`, which Tomcat's RemoteIpValve may rewrite from
  `X-Forwarded-For` for requests from internal-proxy address ranges; treat it as indicative.
- Known follow-ups (not in 1.5c-1): quarantine-object pinning (deny overwrite,
  1.5c-2, section 2); write access per stage (bucket policies written, 1.7 I1 part 5; IAM, 1.5c-2); integrity check of the stored
  cleaned object; writing a pending `suppressed_refusals` summary on a
  timer and at shutdown (today it is written with the next refusal, section 1);
  refusing to start when a production marker profile is combined with `local`/`test`.
