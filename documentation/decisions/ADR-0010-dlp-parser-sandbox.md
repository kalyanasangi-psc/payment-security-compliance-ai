# ADR-0010 — Untrusted content pipeline: quarantine, scanner, microVM parser, independent DLP stage

| Status | **Approved** 2026-11-30 at Checkpoint B (D-03, `planning/APPROVAL_DECISIONS.md`) · rev 3 · amendments 1–3 approved 2026-12-07, amendment 4 on 2026-12-10, amendment 5 on 2026-12-24, amendments 6–14 on 2026-12-25, amendments 15–17 on 2026-12-28 |
|---|---|
| Sources | P07-S35, P09-S49, C-06, C-07, R-06 |

**Decision.** The Evidence Collection Service is **Python** (Docling and Presidio are Python). Every untrusted input — uploads, collector output, **security-testing results** and enterprise documents — enters the same staged pipeline:

| Stage | Runs in | Can read | Can write | Network |
|---|---|---|---|---|
| 1 Upload | Browser → S3 | — | **Quarantine bucket** via presigned **POST** with `content-length-range` and a server-generated key `tenant/job/uuid` | — |
| 2 Scan | Scanner task | One object (presigned GET) | Verdict to Core | ClamAV signatures from an internal mirror refreshed by a separate job |
| 3 Parse | **Fargate task per file** (microVM isolation), no IAM role, started by the parser launcher (amendment 12) | One object (presigned GET) | Parse output to the **intermediate bucket** (presigned PUT) | A VPC of its own (amendment 13): those two buckets, AWS's image layers and the parser image's repository, each through an endpoint limited to it. Never Core: the launcher reports |
| 4 DLP | Separate **DLP service** (own node group / tasks) | Parse output as data | **Sole writer** to the evidence bucket (tenant CMK) and sole caller of Core's evidence API | Core API + S3 only |

- **Quarantine and intermediate buckets:** separate from the evidence bucket, **unversioned**, excluded from replication and AWS Backup, encrypted with an environment key (not tenant keys), Object Ownership enforced, lifecycle expiry 24 h. Deletion is a plain `DeleteObject` (no versions exist).
- **Rejected content:** the original is deleted; only its hash, size, type and rejection reason are recorded in provenance.
- **DLP service** is one versioned service used by every unit (Evidence, Core for reports and notifications, AI for chat input). Recognisers: Luhn/BIN PAN with allowed truncation formats (configurable, pending B-01), track data, CVV context, PIN-block patterns, PEM/JWK/PKCS keys, cloud credentials, JWTs and OAuth tokens, generic high-entropy secrets, password fields in configs, **ISO 8583 messages and EMV TLV tags (e.g. 5A, 57, 9F26)**. OCR runs for images and scanned PDFs; embedded objects, hidden sheets and comments are extracted before DLP. The recogniser-set version is recorded in provenance.
- **Log scrubbing** (ADR-0013) uses a regex subset **generated from the same versioned rule definitions**; it is a secondary control, not a substitute.
- **Residual limits:** PIN blocks and some keys resemble random data; detection is contextual and imperfect. The seeded regression corpus is a release gate.
- **Evaluation pending (CLAUDE.md §3):** Docling, Presidio and ClamAV are *proposed*; adoption requires an evaluation record (recall on the seeded corpus, false-positive rate, CVE history, latency).

**Alternatives.** DLP inside the parser sandbox (rejected: a parser exploit would control the verdict, AR-04); parser pool as a node group of the core cluster (rejected: shared kubelet/CNI/node role).
**Security.** No stage holds both untrusted-parsing capability and write access to trusted stores; no stage has cross-tenant decrypt.
**Compliance.** Prohibited data is never persisted beyond a 24 h unversioned quarantine; nothing reaches backups.
**Cost.** One Fargate task per file; acceptable at NFR-PERF-07 volumes (to cost at Step 7).
**Requirement impact.** FR-ING-02…05, FR-TEST-11, NFR-PRV-02; resolves C-07.

**Rev 3 · 2026-11-30 (SR-17, SR-27).** **All** binary handling — OCR, embedded-object and hidden-content extraction — runs in the parser microVM stage; the DLP service receives only text and structured output (supersedes the OCR mention under stage 4). The evidence API derives the tenant and the target assessment from the server-side upload or job record keyed by `uploadId`/`jobId`, enforces one-time stage transitions (received → scanned → parsed → cleaned), and ignores any tenant value in queue messages. Raw security-test output is stored only after DLP with redaction markers; prohibited items found by tests are kept as hash + location only.

## Amendment 1 — Own DLP engine and the 1.5a scope (approved 2026-12-07)

| Status | **Approved** 2026-12-07 by the product owner (increment 1.5a plan: "DLP first", "own recognisers") |
|---|---|
| Deviation (§72) | Presidio, proposed above, is not adopted for Phase 1. Evaluation record: `review/EVALUATION_DLP_ENGINE.md` |

1. **Engine.** The DLP engine is our own (`libs/psc-dlp/src/psc_dlp/`, Python standard library only). The recogniser set is one declarative, versioned file, `psc_dlp/rules/dlp-rules.json` (schema `psc-dlp-ruleset/1`; version 1.0.0; a SHA-256 digest over canonical JSON). A test records every released version with its digest, so the file cannot change without a new version. Every repetition in a pattern must carry an upper bound; the loader refuses unbounded quantifiers.
2. **Categories and actions** (rule set 1.0.0, 23 rules). A keyword may sit inside an identifier (`DB_PASSWORD`, `card_cvv`, `userPassword`, `cvv_code`, `passwordValue`); the match starts at the beginning of the identifier (up to 128 characters before the keyword), and a lowercase continuation (`passport`, `pinball`) is not a keyword. The `secret_key`, `pin` and `pin_block` rules, which reject the whole unit, skip identifiers with a whole segment that names metadata (`public`, `cache`, `fingerprint`, `checksum`, `kcv`, `hash`, `digest`, `id`; `retry`, `timeout`, `attempt`, `count`, `length`, `max`, `min`, `policy`, `expiry`, `ttl`, `size`), so `key_id` and `pin_retry_timeout_ms` are skipped while `android_key` and `account_pin` are not:

   | Category | Action | Detection |
   |---|---|---|
   | `pan` | redact | 13–19 digits with up to four separators (space, tab, line break, form feed, `.`, `-`, `/`, `_`, `|`, `+`) between digits, normalised; Luhn plus payment-network first digit; the longest run of whole digit groups. A candidate that fails validation does not consume the text after its start, so a PAN after an unrelated number is still found; scanning continues after the confirmed PAN, so two PANs side by side are both found. No truncation format is allowed until B-01/HLD-O9, so every full PAN is redacted |
   | `track_data` | reject | Track 1 and track 2 layouts with a PAN at the start |
   | `cvv` | redact | 3–4 digits after a CVV/CVC/CSC/CID or "security code" keyword or field name |
   | `pin` | reject | Digits after a PIN keyword or field name |
   | `pin_block` | reject | 16 hex digits after a PIN-block keyword or field name (encrypted blocks look random, so the keyword is the signal) |
   | `private_key` | reject | PEM/PKCS#8/OpenSSH private-key headers; base64 DER bodies of PKCS#8, PKCS#1 and SEC1 private keys without a header; JWK `"d"` near `"kty"` |
   | `secret_key` | reject | 32/48/64 hex digits after a key keyword (ZMK, ZPK, TMK, BDK, KEK, AES/DES key, …) |
   | `cloud_credential` | redact | AWS access-key ids; secret access keys after their keyword; Azure `AccountKey`/`SharedAccessKey`/`sig` values |
   | `token` | redact | JWTs with a JSON header; bearer, access/refresh/id tokens, API keys, client secrets; HTTP Basic credentials; GitHub, GitLab, Slack and Stripe tokens by prefix |
   | `password` | redact | Values of password-like keys in key-value, JSON, YAML, INI and XML (quoted values in full); passwords in URLs (`scheme://user:password@host`) |
   | `secret` | redact | High-entropy values of token/secret/signing/HMAC/salt-like keys |
   | `iso8583` | reject | MTI, bitmap with field 2, and a Luhn-valid PAN as field 2 |
   | `emv_tlv` | reject | A run of hex that parses completely as BER-TLV and contains a sensitive tag (5A with a valid PAN, 57, 56, 9F6B, 9F1F, 9F20, 99, 9F26), or that contains a 5A element with a valid PAN or a 57 element with a PAN and separator at any offset; long dumps are scanned in overlapping windows, also shifted by half a byte |

   `reject` discards the whole unit (the original is deleted in the pipeline, stage 4); `redact` replaces each value with `[REDACTED:<category>]` and the result is scanned again until stable.
3. **Guarantees.** Results say what and where (rule, category, offsets, structured path), never the value or any hash of it; a PAN hash can be brute-forced, so the "hash + location" form for security-test output (rev 3) uses a keyed hash and is defined in 1.5c. Input is normalised per character (NFKC; Unicode digits to ASCII, dashes to `-`, spaces, line and paragraph separators to ` `; format controls such as zero-width and bidi characters and combining marks removed) with offsets mapped back to the original. Text containing URL escapes (including `+` for space) or HTML character references is also scanned decoded, up to three nested layers; prohibited content that only the decoded form shows rejects the unit, since it cannot be redacted in place. Structured input is scanned leaf by leaf with its key, joined to its parent's key, and CSV rows given as a list of lists use the header row as each column's key; spaces and punctuation in keys become `_` (`CVV Code`). Any engine error, input over 5 million characters, too many findings (also counted across a structured document), too-deep structure or redaction that does not converge gives `rejected`, never `clean`.
4. **Library first.** In 1.5a the engine is a library. The DLP stage (1.5c) and the AI service call it in-process; Core's calls for reports and notifications go through a service interface defined with the Core evidence module (1.5b).
5. **Core.** The same file is packaged into the Core jar. Rules marked `logScrub` are applied to every formatted log line by `ScrubbingEncoder` (`logback-spring.xml`), including a normalised form of lines with non-ASCII characters; if the rule set cannot load, lines are withheld. A test requires every configured appender to use the scrubbing encoder. `logback-spring.xml` replaces Spring Boot's base configuration: console output only (Core does not use `logging.file.*`); `logging.level.*` still applies. New assessments pin `dlpRecogniserVersion` to the rule-set version.
6. **Gate.** The seeded corpus (`libs/psc-dlp/tests/dlp/`, generated at test time from a fixed seed; 1,115 items in rule set 1.0.0, including the evasions found by the security review and both re-reviews) must be 100% blocked or redacted under the right category, with no seeded value surviving even in part (any 6 consecutive characters of a value of 8 or more), and false positives at most 1% of clean documents. It runs in `make ci` and GitHub CI.

**Residuals.**
- CVV without a keyword or field name (for example a bare three-digit number after an expiry date) is not detected.
- Values encoded as base64 or hex text, letters interleaved with digits, and look-alike characters in keywords are not detected. Values split across separate fields, or context given by a sibling field (`{"type": "pin", "value": ...}`), are not linked.
- A PAN inside an unseparated run of 20 or more digits, and ISO 8583 messages captured as binary hex dumps, are not detected (a sliding check would flag too many identifiers).
- The rule loader refuses unbounded repetition but does not analyse bounded nested or ambiguous patterns; the shipped patterns were reviewed and a test times adversarial input (including spaced hex dumps).
- In a hex dump longer than one 4,096-byte window, only the PAN (5A) and track-2 equivalent (57) elements are found; the other sensitive tags need a complete TLV parse of the window.
- A metadata word in any segment of the identifier, including a parent key, exempts the value from the reject rules (`{"retry_policy": {"pin": "1234"}}`, `{"cache": {"zmk": …}}`, `public_api.aes_key=…`); limiting exclusions to the last segment is a follow-up. Identifiers with more than 128 characters before the keyword are not matched.
- Patterns are compiled with ASCII semantics in both Python and Java, so look-alike letters in keywords (`İ`, `ſ`) are not matched (see the homoglyph residual above).
- Identifier keywords followed by an uppercase letter count as camelCase (`PASSPORT: …` is redacted as a password); this errs towards redaction.
- The false-positive rate is measured on generated clean text, not on real evidence; it is to be re-measured on synthetic evidence documents in 1.5c.
- Personal data other than payment data and secrets (names, addresses) is not detected; see the evaluation record.

## Amendment 2 — Core evidence module: uploads, intake and evidence facts (approved 2026-12-07)

| Status | **Approved** 2026-12-07 by the product owner (increment 1.5b plan; chat choices: upload requires an assessment, intake as a Java interface first, storage behind a port) |
|---|---|

1. **Upload record.** `createUpload` requires `assessmentId` and 1–50 `requirementIds`, which must exist in the pinned pack version and be enumerated on the assessment's current version; that version is pinned on the upload. The object key is generated by Core. `evidenceRequestId` is refused (422 `EVIDENCE_REQUESTS_NOT_AVAILABLE`) until evidence planning exists. Allowed roles: org admin, compliance manager, security manager, product owner, evidence contributor, internal assessor; reads need product access (404 otherwise).
2. **Stages.** Internal stages and the API's `getUploadStatus` values: created → `awaiting_upload`, received → `scanning`, scanned → `parsing`, parsed → `dlp`, then `accepted`, `rejected` or `failed`. Each transition happens once (database trigger and service); repeating the same outcome is a no-op, anything else is refused and audited.
3. **Intake.** `evidence.EvidenceIntake` (`received`, `scanned`, `parsed`, `accepted`, `rejected`, `failed`) is the interface the pipeline calls; none of its methods takes a tenant. The tenant is read from the upload row (definer function `evidence_upload_tenant`) and bound by `shared.security.SystemContext`, which only `evidence.internal` may use, with no user and no roles. `accepted` refuses DLP outcome `rejected`, a DLP rule-set version other than Core's packaged one, and an object key outside `<tenant>/<upload>/`; reasons are machine codes; the received size may not exceed the declared size. The file name passes the log-scrubbing rules before it is stored and is cleared on rejection.
4. **On acceptance**, in one transaction: an evidence record and an immutable version (`T2_manual_upload`, `manual_upload`, provenance), mappings to the upload's requirements, the requirements' evidence collection moved from `not_requested`/`requested` to `partially_collected` through the Core-sourced transition API (`transition.CoreTransitions`), audit and an `evidence.updated` outbox event.
5. **Evidence facts.** The `transition.EvidenceFacts` port now reports accepted evidence per requirement (evidence ids, highest trust level, contributors for segregation of duties). Procedure types and extracted facts stay empty until extraction exists (1.6). Guard G2 treats an empty fact set as not evaluable (`GUARDRAIL_G2_NO_EVIDENCE_FACTS`), and G2 and G8 require the evidence a proposal cites to be a non-empty subset of the requirement's accepted evidence (`*_EVIDENCE_NOT_CITED`); the Core-sourced transition checks the same.
6. **Database backstops.** Uploads can only be inserted in stage `created`; an evidence version needs its upload in `parsed`, the same assessment and an object key under `<tenant>/<upload>/` that is not the quarantine key; a mapping needs an accepted upload, its pinned version and one of its requirements; an upload becomes `accepted` only with its version row; each stage's columns stay empty before that stage. `evidence_upload_tenant` returns nothing for a tenant that is not active.
7. **Idempotency.** A replayed `createUpload` stores and returns only the upload id and presigns again; once the upload has left `created`, a replay gets 409 `UPLOAD_NOT_AWAITING`. No presigned fields are stored.
8. **Storage.** `evidence.UploadTarget` creates the presigned upload. Only a local/test implementation exists; outside local and test Core does not start until the S3 implementation arrives (1.5c).

**Residuals.**
- The HTTP intake endpoint and the pipeline's service identity (mTLS) are 1.5c; until then nothing outside Core calls the intake.
- `collected` (all evidence for a requirement) needs evidence planning; uploads move a requirement only to `partially_collected`.
- Re-uploading a new version of the same evidence is not supported yet.
- The DLP rule-set version and outcome are what the pipeline reports (TM-07): whoever controls the pipeline, or the application database role, can still report a forged clean result. 1.5c adds the pipeline's mTLS service identity and a signed DLP attestation that Core verifies.
- Until facts are extracted (1.6), a requirement whose evidence basis has no facts is not evaluated for sufficiency, so no Satisfied finding can come from uploads alone.

## Amendment 3 — Local pipeline, ClamAV, malicious-file gate and mTLS intake (approved 2026-12-07)

| Status | **Approved** 2026-12-07 by the product owner (increment 1.5c-1 plan; chat choices: ClamAV with a licence exception, a synthetic malicious-file release gate) |
|---|---|
| Deviation (§72) | ClamAV (GPL-2.0) runs under a recorded licence exception: the unmodified official image `clamav/clamav-debian:1.5.1`, pinned by digest, as a separate process reached over the clamd socket, never linked or bundled (`ci-cd/licence-exceptions.json`, `review/LICENSING_REGISTER.md`) |

1. **Split.** 1.5c-1 runs the whole pipeline behind ports with local implementations (filesystem object store, in-process queues). 1.5c-2 adds the AWS implementations (S3 presigner, quarantine and intermediate buckets, SQS, Fargate parser tasks), PDF and Office parsing with OCR after a Docling evaluation, and the NFR-PERF-08 measurement.
2. **Stages** (`evidence-collection/src/psc_evidence/pipeline/`). Messages carry only the upload id, object keys and hashes; the tenant is never taken from a message.
   - *Scan:* the quarantine object is streamed to clamd (`INSTREAM`, size cap, timeouts; any error fails closed).
   - *Parse:* a child process (`python -I`) with CPU, memory, file-size and open-file limits, sockets disabled and a wall-clock timeout. Text formats (text, log, CSV, JSON, XML, YAML as text) and zip archives of them; archive depth ≤ 2, ≤ 1,000 entries, ≤ 100 MB uncompressed, compression ratio ≤ 100, no absolute or `..` paths; type checked by content against the declared type; XML without DOCTYPE or entities; bounded JSON depth. PDF and Office are refused (`unsupported_type`) until 1.5c-2. The input cap equals the published upload limit (209,715,200 bytes); an object over it is reported `failed` (`too_large`) without being read, as a capacity limit rather than a verdict on its content. The parser child's memory limit is 3 GiB (measured peak about 1.6 GiB for a 200 MiB worst-case text input); inputs that expand further are rejected (`parse_resource_limit`). The 1.5c-2 parser task needs at least 4 GiB.
   - *DLP:* the 1.5a engine on the parse output; the cleaned output is written under `<tenant>/<upload>/`.
   - Each stage retries three times with backoff, then reports `failed`. Terminal outcomes delete the quarantine and intermediate objects. A refusal for an upload that has already finished, or an exact replay, drops the message; stage-order and conflicting-outcome refusals are dead-lettered with an operator alert and leave the upload as it is. The scan stage hashes exactly the bytes it streams to ClamAV; the hash travels with the messages, the parse stage re-hashes what it reads (`object_changed` on a mismatch; the DLP stage did too until amendment 6), and Core refuses an acceptance or rejection whose original hash differs from the one recorded on receipt. ClamAV runs with a pinned `clamd.conf` that reports content it could not fully scan (limits, encryption, broken files) instead of passing it.
3. **Core intake over mTLS.** A third connector (TLS 1.3, client certificates issued directly by the single pipeline CA and marked for client use) maps the certificate's exact subject to a pipeline identity. Each identity may report only its own stage: scanner — received, scanned, failed; parser — parsed, rejected (parse stage), failed; DLP — accepted, rejected (DLP stage), failed. Anything else is refused with 403 and audited; the customer and admin listeners return 404 for `/internal/**`. Outside local and test, Core does not start without the trust store, key store and the three subjects. Contract: `architecture/api/INTERNAL_PIPELINE_CONTRACT.md`.
4. **Signed DLP attestation** is not added: with per-stage identities only the DLP identity can report a DLP result. TM-07 now concerns compromise of the DLP host itself, which ADR-0021's separate node group and the absence of database access address (1.7).
5. **Gate #28** (malicious-file handling) is defined in `planning/RELEASE_GATES.md` and run in CI: the corpus is generated at test time.

**Residuals.**
- The pipeline port must be reachable only by the pipeline tasks (network policy, 1.7); recorded for the infrastructure gates.
- No certificate revocation for pipeline identities yet (short-lived certificates from the private CA, 1.7).
- Locally, macOS refuses the address-space limit, so a memory watchdog is used; the hard limit applies on Linux and in the Fargate task (1.5c-2), which is also where "no egress, no database secret" is verified.
- With SQS (1.5c-2), a duplicate DLP message would be dead-lettered as a conflicting outcome; messages need de-duplication first. *(Closed by amendment 9.)*
- From the 1.5c-1 security review of the Python pipeline, still open for 1.5c-2: messages between stages need binding (a keyed signature from the previous stage) once they travel over SQS; Core should return distinct codes for "already ahead" and "behind" so the pipeline can tell a replay from a skipped stage *(closed by amendment 9)*; the presigned POST policy must sign `Content-Type`, so the declared type cannot be changed by the uploader; the parser's isolation (separate user, read-only root, no store mounts, no egress) is part of gate #28 sign-off only with the Fargate task.
- The local start-up sweep removes intermediate objects by age; with durable queues or several workers sharing a store (1.5c-2) it must be replaced by S3 lifecycle rules so objects that queued messages still need are not deleted. *(Closed by amendment 10.)*

## Amendment 4 — PDF, Office and OCR parsing, minimal stack (approved 2026-12-10)

| Status | **Approved** 2026-12-10 by the product owner (increment 1.5c-2 local plan; chat choices: minimal stack instead of Docling, Tesseract OCR now) |
|---|---|
| Deviation (§72) | Docling is not adopted for the pipeline; evaluation in `review/EVALUATION_PARSING_OCR.md` |

1. **Split.** 1.5c-2 is split: the local part (this amendment) adds PDF, Office and OCR; the AWS part (S3, SQS, Fargate parser, message binding, signed `Content-Type`, NFR-PERF-08) stays blocked on B-03, ADR-0014 and the AWS account.
2. **Formats.** PDF through pypdf 7.3.1 inside the parser child; DOCX, XLSX and PPTX through first-party code on the standard library (`zipfile` with the existing archive checks, the existing hardened XML parser on every part); PNG, JPEG and TIFF for OCR. Legacy binary Office files, macro-enabled files, `vbaProject.bin`, ActiveX, Excel 4 macro sheets and OLE embeddings are refused (`unsupported_type` or `macro_content`).
3. **Extraction.** Page text, annotations, form fields, outline titles and embedded files (recursed within the archive depth and entry limits); DOCX deleted, hidden and field-code text, comments, headers, footers and properties; every XLSX sheet including hidden ones, formulas, comments and defined names; PPTX slides, notes and comments. Active content (JavaScript, OpenAction, Launch, URI, external relationships, DDE fields) is written out as text for DLP and never executed, followed or fetched.
4. **Bounds.** Every stream pypdf decodes is counted (one stream over 64 MiB: `compression_ratio`; over 512 MiB in total: `archive_too_large`); page, object and walk-depth limits; encrypted PDFs refused without trying passwords (`pdf_encrypted`); data after `%%EOF` or a zip directory inside a PDF is `polyglot`; pypdf's `jbig2dec` subprocess is switched off. The parser child's memory limit is 4 GiB for PDF, OOXML and zip inputs.
5. **OCR.** Tesseract runs in the parse stage's parent process after the child exits; the child's audit hook is unchanged. Each image the child exported is checked from its header alone (at most 40 megapixels and 50 MiB, with per-document count and pixel limits), and Tesseract receives exactly the checked bytes on stdin, with CPU, memory, file-size and process limits, a minimal environment, one thread, a timeout and a per-document time budget. Any Tesseract error refuses the document (`ocr_failed`); a missing binary refuses it (`ocr_unavailable`). OCR is recorded as the `ocr` transformation.
6. **Reasons and version.** New parse reasons `pdf_encrypted`, `pdf_malformed`, `pdf_too_many_pages`, `ooxml_malformed`, `macro_content`, `image_too_large`, `ocr_failed`, `ocr_unavailable` (Core accepts any reason of the documented format, so no Core change). Parser version `psc-parser-1.1.0`.
7. **Gate #28** now passes an item when it is rejected, or accepted only in neutralised form: one evidence object, the expected text present, any synthetic PAN redacted, and the expected transformations.

**Coverage.** Anything not read is listed by kind and location in a `coverage:unread` text unit (images on text pages, inline and annotation appearance images, deep Form XObjects, appearance-only annotations, unread OOXML parts such as EMF, WMF, GIF or altChunk content, SVG data-URI images); SVG is read as XML text; unit names and the coverage unit pass DLP like any text.

**Residuals.** Listed items are not OCR'd or read (a DLP coverage gap, recorded in the evaluation); a PAN split across two units is not detected, because DLP checks each unit separately; JBIG2, JPX, CCITT and CMYK page images are refused rather than read; the parser's process isolation is still the local runner until the Fargate task (amendment 3 residuals).

## Amendment 5 — How the 24-hour limit is met (approved 2026-12-24)

| Status | **Approved** 2026-12-24 by the product owner, with the plan for the evidence storage module (increment 1.7 I1, part 5) |
|---|---|

The stage table asks for "lifecycle expiry 24 h". S3 cannot do that: a lifecycle rule counts whole days from creation,
rounds up to the next midnight UTC and runs asynchronously. A one-day rule can therefore take about 48 hours, and longer
if S3 is behind. The limit of 24 hours stays (FR-ING-09, TM-09). It is met differently:

1. **The pipeline deletes** the quarantine and intermediate objects at every terminal outcome, as today.
2. **A scheduled sweep** in the evidence service deletes what is left of uploads that got stuck, before they are 24
   hours old. It is built with the S3 adapters (1.5c-2 AWS), must not delete an object a queued message still needs
   without failing that upload, and raises an alarm when it cannot delete. It replaces the lifecycle rule that
   amendment 3's residuals proposed for this. It needs its own review: to find the objects it must read the keys from
   Core's upload records, because no pipeline role may list a bucket.
3. **The one-day lifecycle rule** is only the safety net, and also removes unfinished multipart uploads.

**Residuals.** Until the sweep exists, a stuck upload can stay longer than 24 hours, so FR-ING-09 is not met for that case.
*(The sweep is amendment 10. It is built, but does not run on AWS yet.)*

**Overwrites.** The intermediate and evidence buckets refuse a write to an existing key. For quarantine this is open:
AWS does not document create-only writes for browser form uploads (`infrastructure/policies/s3/README.md`). Pinning a
version, as the pipeline contract proposed, is not possible in an unversioned bucket.

## Amendment 6 — The DLP stage never reads the original (approved 2026-12-25)

| Status | **Approved** 2026-12-25 by the product owner |
|---|---|

The stage table lets the DLP stage read parse output only, but its code also hashed the quarantined original again. The
bucket policies refuse that read, so every upload would have failed on S3.

1. The DLP stage reports the scanner's hash, which it gets with the message. The parse stage has checked that hash
   against the bytes it parsed. Core compares it with the hash recorded on receipt and refuses another one
   (`ORIGINAL_HASH_MISMATCH`), so forging a DLP message alone does not get other content accepted.
2. **What is given up.** An original swapped or deleted after the parse no longer fails the upload. The evidence still
   comes from the scanned and parsed bytes, and the DLP stage deletes the original without reading it.
3. A test runs every stage with only the object actions in `infrastructure/policies/s3/manifest.json`.

**Residuals (security review, 2026-12-25).** Both need someone who can tamper with the queues, which exist only locally today.
- **Unscanned content with a clean scan record.** Someone who overwrites the quarantined file after the scan, forges the
  parse message with the new file's hash, and then intercepts the DLP message and puts the old hash back, gets the new file
  accepted. It passes the parser and DLP, but not the malware scan, and its provenance names the wrong original. The
  DLP stage's second read made this harder. Closed by amendment 7.
- **Original left behind.** A forged last segment in the quarantine key makes the DLP stage delete a file that does not
  exist, so the original stays until the lifecycle rule. The sweep (amendment 5) must therefore also cover accepted uploads. *(It does: amendment 10.)*

**Required of the `sqs` module.** Queue policies that let only the right role send to **and receive from** each queue, or
signed messages (amendment 3 residual). One of them must be in place before the pipeline runs on AWS.

## Amendment 7 — The parser reports which original it read (approved 2026-12-25)

| Status | **Approved** 2026-12-25 by the product owner |
|---|---|

`parsed` gets a third required field, `originalSha256`: the hash of the bytes the parser read. Core compares it with the
hash recorded on receipt and refuses another one (`ORIGINAL_HASH_MISMATCH`), so the upload never reaches the DLP stage.
This closes the first residual of amendment 6: forged stage messages can no longer pass off unscanned content under the
scanned file's hash. A replay that names another original is refused as `CONFLICTING_OUTCOME`.

Core stores nothing new, so there is no migration. Core and the parser must be deployed together; nothing is deployed yet.

**Unchanged.** A compromised parser can still report the expected hash (TM-07). Tampering with the queues can still make
uploads fail or leave an original behind, so the requirement on the `sqs` module stays.

**Residuals (security review, 2026-12-25).** Both need someone who can overwrite the quarantined file.
- The binding starts at the scan. A file replaced before it is scanned and accepted normally, but the provenance names
  the original uploader. Only create-only uploads would prevent this (`infrastructure/policies/s3/README.md`).
- The hash does not cover the content type. The same bytes stored again with another type are parsed differently, which
  can cost the DLP stage context. *To decide with the S3 adapters:* the parser reports the type it used and Core compares
  it with the upload record.

## Amendment 8 — Standard queues, restricted by queue policies (approved 2026-12-25)

| Status | **Approved** 2026-12-25 by the product owner (plan of the `sqs` module) |
|---|---|

1. **Standard queues instead of FIFO** (LLD §8.1, ADR-0026). S3 cannot send its events to a FIFO queue. In a FIFO queue
   grouped by tenant, one file being parsed would also hold back all other files of that tenant. The order is not needed:
   uploads are independent, and Core checks the order of the stages.
2. **Fairness.** The parse and DLP messages carry the tenant as message group. On standard queues SQS then prefers other
   tenants when one has most of the messages in flight ("fair queues"). It sets no limit per tenant. AWS documents no way for S3 to set the group,
   so the scan queue has no such fairness. The upload limits in Core that ADR-0026 plans are the control there.
3. **Access.** Each queue policy names one sender and one receiver and denies everyone else
   (`infrastructure/policies/sqs`). This is meant to meet the requirement of amendment 6, once it is applied and proven in the dev account. **Messages are not signed**, which closes that
   residual of amendment 3: a signature would only guard against the same roles that may send, and these can report
   false results to Core anyway (TM-07).

**Given up.** FIFO's duplicate filter. It covers five minutes only, so the stages must handle duplicates either way.

**Required before the pipeline runs on AWS**
- **Duplicates.** A repeated DLP message is dead-lettered today as a conflict, with an operator alert. Core must tell a
  repeat of finished work from a wrong order (also open since amendment 3). *(Closed by amendment 9.)*
- **Stuck uploads.** A lost or expired message, or one that SQS moves to a dead-letter queue, leaves the upload without an
  outcome. The sweep of amendment 5 must cover these cases and report the upload as `failed`. *(It does: amendment 10.)*

## Amendment 9 — Repeated messages (approved 2026-12-25)

| Status | **Approved** 2026-12-25 by the product owner (plan "Handle repeated messages") |
|---|---|

SQS may deliver any message twice, at any time. A repeat must change nothing and alert nobody; a contradiction must alert.

1. **A matching late report is a no-op.** `received`, `scanned` (clean) and `parsed` answer `changed: false` with the
   upload's current stage when it is already further on. A report that differs from the record is
   `CONFLICTING_OUTCOME`, and one that comes too early stays `STAGE_ORDER`. A second clean scan matches even with another
   scanner version, because signature updates change the version daily; the first version stays recorded. A second scan
   that finds malware is a conflict.
2. **A stage can fail an upload only while it is its turn.** Core takes the stage from the certificate. Afterwards the
   answer is `STAGE_PASSED`, and the repeat is dropped without touching the upload's objects. That is quiet only
   if something was down, the file is already gone, or Core refused the stage's report for a reason other than a hash that
   does not match. If the repeat found something wrong with the content, such as a changed file, an operator is alerted.
   So is a report whose answer was lost, because then nobody may have sent the next message. Core's audit event names the
   reported reason. Exception: a stage that
   has reported its result but cannot send the next message reports `failed` with `handover: true`, which counts right
   after that result. It does so only if its own report changed Core. Otherwise another run may have sent the message,
   and the case goes to an operator.
3. **A second acceptance of the same content** under another object key is `ALREADY_ACCEPTED`. The DLP stage then deletes
   its own copy.

**Residuals**
- Two runs of the *same* stage at the same time are not told apart: if one fails, the upload fails, and the user uploads
  again. The queue code makes this rare by keeping a message hidden while it is worked on. Preventing it needs a claim
  per attempt in Core.
- If Core cannot be reached, or refuses the worker itself (for example a revoked certificate), a stage still deletes the
  upload's original after its last attempt, as before. If that run was a repeat, the first run may fail for the missing file.
  *(On SQS no longer: amendment 11, point 6.)*
- A second scan that finds malware alerts an operator but does not stop an upload that is already further on. See the next
  point for one that has its outcome.
- **After an outcome Core answers every other report with `UPLOAD_TERMINAL`,** also one that contradicts the first run: a
  scan of a changed file, malware, or a rejection of accepted content. The stage deletes the file and alerts nobody. The
  recorded evidence is not affected, and the refusal is in Core's audit trail, with the reported reason if there is one.
- **Repeats that still alert although nothing is wrong:** the scanner fails while reading (reported as `scan_error`), or a
  new parser or DLP rule set gives another result before the upload has its outcome.
- **Uploads that stay without an outcome until the sweep** (amendment 10, 12 hours): a worker dies between its report and the next
  message, and the redelivery then conflicts; or the answer to its report was lost and the queue is down, so it cannot
  tell its own report from another run's.

## Amendment 10 — The sweep for stuck uploads (approved 2026-12-25)

| Status | **Approved** 2026-12-25 by the product owner (plan "The 24-hour sweep for stuck uploads") |
|---|---|

Amendment 5 asked for a sweep, because S3's one-day rule can take about 48 hours. Amendments 6, 8 and 9 rely on it.

| Age of the upload | What happens |
|---|---|
| 12 h | Core sets an upload without an outcome to `failed` (`not_received_in_time` or `not_finished_in_time`). Its form can no longer be renewed |
| 13 h | The original and the parser output of every finished upload are due for one final deletion, whatever the outcome |
| 20 h, 24 h | Alarm D-13 while the deletion is not confirmed |

1. **Fail first, delete later.** A late message then finds a finished upload, which every stage already handles. The hour
   between covers a form issued just before the 12 hours; forms are valid for 15 minutes. (Since M5 a new form is
   issued only in the first 15 minutes of an upload, so none is valid after 30.)
2. **Every upload is swept once,** accepted and rejected ones too: the normal clean-up may have failed, and a form can be
   used again after it. Core creates the task together with the upload (V25), so none can be missed.
3. **A separate identity, `sweeper`,** with its own client certificate and AWS role `psc-sweeper`. It may only delete, and
   only in the quarantine and intermediate buckets. In Core it may only ask for due uploads and report them cleaned.
4. **Fixed names for parser output,** `parsed-01` to `parsed-16` under the upload's prefix, so that the sweeper can delete
   it without listing a bucket. The bucket policy refuses other names. The parser takes the first free name and never overwrites. If all are taken, the upload
   fails (`output_names_taken`).
5. **A deletion that is not confirmed** is handed out again after 10 minutes. Uploads never tried come first, so failing
   ones cannot block the others. Core measures the backlog itself, so a sweeper that does not run raises the alarm too.
6. The worker's start-up no longer deletes parser output by age (amendment 3, residuals).

**Consequences.** A backlog of more than 12 hours fails uploads that were only waiting, although the queues keep messages
for 4 days. That is the price of the 24-hour limit.

**Residuals.**
- **It does not run on AWS yet.** The S3 adapter is built (amendment 11); a scheduled job is still missing. FR-ING-09 stays open until both have run in
  the dev account.
- Core trusts the sweeper's report: a compromised sweeper can report deletions it did not make, or delete the files of
  uploads still in progress, if it knows their keys. It cannot read content.
- Core tells the sweeper the upload and tenant ids of due uploads of all tenants; both are part of the object key.
  Each hand-out is audited with the certificate.
- A browser upload that began before its form expired and is still running after the sweep is caught only by the
  one-day rule. So is parser output written by a stage that still runs after 13 hours.
- **A repeated delete can hit another run's output.** Run A deletes its `parsed-01` but gets no answer; run B takes the
  free name; A repeats the delete. The DLP stage then finds nothing and the upload fails. Nothing is disclosed.
- **After a database restore** Core does not know the uploads made after the restore point, nor their clean-up. Their files
  stay until the one-day rule, unless a queued message leads a stage to them. Alarm D-13 does not see this.
- Copies in the evidence bucket that Core did not record are not swept. They are cleaned content, and an operator is told
  (amendment 9).

## Amendment 11 — S3 and SQS in the evidence service (approved 2026-12-25)

| Status | **Approved** 2026-12-25 by the product owner (plan "S3 and SQS adapters for the evidence service") |
|---|---|

1. **Library.** `botocore`, pinned, only in the evidence service. Its own retries are off for S3: the stages retry, and a
   hidden retry of a write that had succeeded would report its own object as "name taken".
2. **Tests** use the emulator `moto` instead of LocalStack, whose image needs an account and a token since March 2026.
   The emulator does not enforce bucket, queue or key policies.
3. **The parse stage does not start on AWS.** The worker refuses it until every file is parsed in an isolated task of its
   own (stage 3 above). The scan and DLP stages and the sweeper do start.
4. **The tenant's encryption key** comes from a mounted file, tenant id to key ARN, which must name `mrk-` keys of the
   cell's own account and region, each for one tenant. A tenant without a key fails (`tenant_key_missing`); no other key
   is used. This is an interim source. Tenant provisioning must replace it before there are real customers.
5. **A message is deleted only after its stage has returned.** Until then it is kept hidden, for at most one hour (parse:
   two). If the stage crashes, SQS delivers it again. Of an unreadable message the worker puts only a reason code in the
   dead-letter queue, because S3's event holds the uploader's IP address.
6. **An outage must not use up the queue.** If a stage gives up and Core cannot be told, or refuses the worker's
   certificate, the message and the original stay (before, and still in the local runner: dead letter and deletion).
   A worker takes no message until Core has accepted its certificate and the scanner or key file is usable. It slows
   down, to one message in five minutes, while the platform keeps failing them. Failures that may be the file's or the
   tenant's fault cost 5 seconds each, and up to a minute if several tenants are affected. After the third delivery the upload fails after 12 hours and is swept (amendment 10).
7. **A refused read (403 `AccessDenied`) counts as a missing object,** because S3 answers so when the reader may not list
   the bucket. Any other refusal is a storage error.
8. **The environment cannot redirect the traffic.** Proxies, other endpoints, other certificate authorities and AWS's
   configuration files are ignored, every S3 and SQS request is checked for the region's own host, and only the
   credentials that EKS gives the pod are used, never the node's. Variables that load other code or send the pod's token
   elsewhere stop the start.

**Residuals.**
- **Not proven on AWS.** The checklists in `infrastructure/policies/s3` and `sqs` stay open, and so does FR-ING-09.
- **A wrong read policy fails uploads** as `object_missing`. The worker slows down and alerts after three in a row, but
  each upload it still takes is lost. So is each one taken during a storage outage, if Core can be told.
- **Two workers on one message.** If the hidden time cannot be extended, or a stage runs longer than the limit, another
  worker gets the same message (see amendment 9), and an alert is logged. The upload may fail; no wrong evidence results.
- Whoever can change the key file can point a tenant to another tenant's key. The key policy then refuses the write,
  because the encryption context names the tenant. This too is unproven until the dev account exists.
- While Core cannot be reached, each delivery of a DLP message can leave one evidence copy that Core may not have
  recorded, so up to three. Each is cleaned content, and an alert names it.
- One tenant can still slow the scan stage: a file that clamd works on for about two minutes looks like a scanner that
  does not answer. So can a disabled tenant key at the DLP stage. *To measure in the dev account:* a time limit in clamd.
- One bad entry in the key file stops the DLP stage for all tenants until it is corrected. Nothing is lost for 12 hours.
- An event that SQS itself moves to `scan-dead` after three deliveries still holds the uploader's IP address.
- The worker does not check which role it was given. The bucket and queue policies refuse a wrong one.
- The switch for the emulator ships with the worker. It accepts only plain HTTP on the same machine and never uses real
  credentials.

**When deploying.** A stopping worker finishes its message, so the pod needs a grace period that covers a stage. Do not
run the scan stage for users before the parse stage exists: clean uploads would wait and fail after 12 hours.

*(Points 3 and the open question of the output name: settled by amendment 12.)*

## Amendment 12 — The parser launcher (approved 2026-12-25)

| Status | **Approved** 2026-12-25 by the product owner (plan "The parser launcher") |
|---|---|

1. **One task per file.** The parse worker is a launcher: it parses nothing. It starts an isolated task, waits for it,
   judges what it wrote, reports to Core and sends the DLP message. The task (`parser_task.py`) gets one job and ends.
2. **Two links per run,** valid for 15 minutes: one to read the upload, one to create one output object. The launcher
   picks the first free name. The links need AWS's signature version 4, which the code demands: version 2, botocore's
   own choice in four of our regions, leaves the create-only header unsigned. Signing all 16 names, as proposed before, does not fit: ECS allows 8,192 characters for all
   that a task is given, and one link has about 2,000.
3. **The task is not trusted.** Before it opens the file it checks that these are the scanned bytes (`object_changed`).
   After that nothing it says counts, not even its exit code. The launcher reads the stored object, checks its size, frame and
   parser version, and computes the hash itself. No usable object means another try, never an outcome for the file. A
   rejection counts only with a known reason. The DLP stage validates the document as before.
4. **Runs cannot be mixed up.** Each write link carries the run's id inside its signature, and S3 keeps it with the
   object. Two runs for one upload may pick the same name; the slower one finds the other's id, leaves the object alone and
   tries again.
5. **A role of its own, `psc-parser-launcher`.** It reads the quarantine bucket, writes, reads and deletes in the
   intermediate bucket, receives from the parse queue and sends to the DLP queue. The scanner's role loses all of this.
   No role holds both ends of a queue any more. A role that signs a link must hold the right itself; reading the
   output is new, because somebody other than the task must compute its hash.
6. **The task never reaches Core.** The network rule that let the parser subnets in is removed.
7. **If no task can run** (no capacity, no image, throttling, refused access) nothing is known about the file: the message
   stays and the upload is not failed. If a task runs but leaves no result, one more is started, then the upload fails
   (`parser_task_failed`). More tries would let a hostile file hold a worker for an hour. If the tasks of three tenants in
   a row end within 3 minutes with the exit codes for wrong settings or no way to S3, that counts as "no task can run". Here
   the exit code is only a hint, and it can only keep a message, never decide about a file.
8. **A task's result is used once it exists.** If Core or S3 does not answer after that, only the report or the read is
   repeated, not the task. Only if S3 stays away for about half a minute does a new task start; the old output is then left to the sweep.
   Otherwise the output is deleted when the stage gives up.
9. **The DLP stage has a memory limit of its own,** at 90 % of its pod's, and does not start without one. It is now the first
   to decode what the task wrote. A document built to fill the memory then fails its own upload
   (`out_of_memory`, a processing failure and not a verdict on the content) and not the worker.
10. **Time.** In a task the parser child has 3 minutes and OCR 8 (locally 10 each), so that both fit into the links' life
   with 4 minutes left for the start and the transfers. The task ends itself when its links do. The launcher stops it if that does not work.

**Residuals.**
- **The isolation is not proven.** It depends on the `parser` module: no task role, no way out but S3, a user other than root, a
  read-only file system. Gate #28's isolation part stays open until the dev account.
- **A compromised task** can return any document or a false rejection for its own file, as before (TM-07). It can use its links
  until they expire, but only from inside the cell's S3 endpoints. The size of its output is not signed; the launcher
  discards what is too large.
- **A hostile file can hold a worker for about 31 minutes** (two tasks until their links end), and the DLP stage for as long as its
  document takes. Several such files slow all tenants of the cell. Tasks per upload and tenant are not measured yet.
- **Uploads fail until a third tenant is seen** if tasks start but cannot work, for example with a wrong bucket setting. This
  holds for each worker, and again after each restart; in a cell with fewer than three active tenants it does not end. Alarm A-06
  reports wrong settings at the first task.
- **A lost race for the name** counts as one of the two tries.
- **The memory that the DLP stage needs is not measured.** A pod that is too small fails large, harmless documents. Alarm A-06
  reports it. *Before use on AWS:* measure the largest permitted documents and set the pod's limit from that.
- **The links' end.** A link also ends with the session of the role that signed it, which may be up to 5 minutes earlier. The file is then
  tried again.
- **Links in AWS's records.** Whoever may describe tasks sees the job with both links while they are valid. The same may be true
  of CloudTrail and of ECS's events in EventBridge, which AWS does not document; to be checked in the dev account.
- **A document with many scanned pages** can run out of OCR time earlier than locally (`ocr_failed`).
- **A launcher that dies** leaves a task that still writes. The next delivery takes the next name; the sweep deletes the rest.
  A compromised task whose launcher died runs on, because ECS has no time limit of its own.
- **Time and throughput are not measured.** Starting a task counts against NFR-PERF-08, and a launcher handles one file at a
  time, which NFR-PERF-07 will need many of.
- If ECS keeps refusing, a message goes to the dead-letter queue after the third delivery and the upload fails after 12
  hours, as with any stage.

*(What was still to decide or build here: settled by amendment 13, except the image.)*

## Amendment 13 — The parsers' own network (approved 2026-12-25)

| Status | **Approved** 2026-12-25 by the product owner (plan "The `parser` module") |
|---|---|

1. **A VPC of its own.** Parser tasks run in a small VPC without internet gateway and without a connection to the core VPC,
   not in subnets of the core VPC as planned before. The main reason is DNS: no security group or network ACL can stop
   queries to a VPC's resolver, and the DNS Firewall applies to a whole VPC. It also keeps S3's normal host names in the links, and one
   wrong security group rule cannot open a way to Core or a database.
2. **What a task can reach,** each through an endpoint with a policy of its own:
   - S3: read in the quarantine bucket and create in the intermediate bucket, both only with links signed by the launcher; and
     read AWS's own bucket with image layers;
   - ECR: the one repository `psc-parser`, only as the execution role. A task needs this path because Fargate pulls the image
     through the task's own network interface. The program cannot get that role's credentials;
   - DNS: exactly the five names this needs. Every other name is refused, also if the firewall fails.
3. **Rights.** The task has no role. The launcher may start, describe, list, stop and tag tasks of this one cluster, from this one task
   definition, and may give a task only the execution role. That role can pull this one image, and only from inside this VPC: a
   task started in another network gets no image.
4. **The container.** The program is the first process, without a shell or init process. A user other than root, a read-only file system
   with one writable directory that ends with the task, no Linux capabilities, the image fixed by digest.
5. **No log.** A task that a file has taken over could write the file's content there, past the DLP stage. The launcher
   logs how each task ended. The task's own short messages are lost, which makes faults harder to find.
6. **Old tasks.** ECS has no time limit. About once a minute, or up to five minutes apart while the stage slows down, each launcher looks at the cluster's tasks and stops those older than 22
   minutes: the links' 15, and room for clocks that differ. If no launcher runs, an old task lives until one does.
7. **Reviewed data.** The policies are in `infrastructure/policies/iam` and `endpoints`. A linter accepts exactly these statements,
   and a second check compares what the module makes of them, and the whole container definition.

**Open, and to be settled before the first real file: one way out remains** (security review, 2026-12-25). Every task
must be able to read AWS's bucket with image layers, and we do not know yet which AWS identity signs those downloads. So the endpoint cannot limit
who reads there. A file that has taken over its task could bring AWS keys of the attacker's account, ask that bucket for objects whose
names carry the file's content, and the refused requests may appear in the attacker's own CloudTrail. It could give away its own
file, before the DLP stage; other tenants' files stay out of reach. *In the dev account:* find the signing identity and
limit the statement `ReadImageLayers` to it, then repeat the attempt with keys of a foreign account, also against ECR and our own
buckets, whose endpoints refuse them. If the identity cannot be named, this design needs another decision.

**Residuals.**
- **Not proven on AWS.** Mocked tests check our logic only. Gate #28's isolation part stays open until the checklist in
  `infrastructure/README.md` §5 is done.
- **Links in AWS's records.** AWS's own example of an ECS task event shows the task's environment in clear. Whoever may create event rules
  or describe tasks in the core account can read links while they are valid. The bucket policies refuse their use from outside
  our endpoints. No rule may forward these events. CloudTrail may hide the environment; AWS does not document it.
- **A launcher that is taken over** can choose another command, subnet or older image version for a task, and could give the program the execution
  role, which can pull this one image. It cannot give it any other right. Deregister old revisions with known weaknesses.
- **ECS does not check the image's signature,** as the cluster's admission does. The digest fixes the image; the deploy
  pipeline must check the signature before it sets the digest.
- **GuardDuty** can add a container of its own to Fargate tasks. The cluster carries the tag `GuardDutyManaged = false` (since 2026-12-27), and runtime monitoring is off (ADR-0013 amendment 3).
- **No flow logs or resolver logs yet.** They come with `detection`.
- **The image** is built since amendment 14. It must hold `python` with the evidence service and Tesseract, and a directory `/work` that belongs
  to user 10001 and is declared as a volume, because AWS otherwise gives it to root. A task without a
  writable directory ends with the exit code for wrong settings, so three tenants in a row stop the stage (amendment 12).

**Cost once applied** (Frankfurt list prices of 2026-12, before tax and data): about 79 USD a month per cell for the endpoints (two for ECR here, one
for ECS in the core VPC, three zones each), and about 0.09 USD per hour of a running task.

## Amendment 14 — The parser image (approved 2026-12-25)

| Status | **Approved** 2026-12-25 by the product owner, with the plan |
|---|---|
| Closes | The image left open in amendments 12 and 13. Push and signature stay open (`registry` module, Jenkins) |

1. **Source: Alpine 3.25,** supported until November 2028. Both candidates were built and scanned on 2026-12-25. The same image from Debian 13 packages had
   68 High or Critical entries without a fix, some of them in the XML parser that reads uploads, and its Tesseract brings curl, Kerberos, LDAP and
   libxml2 along. The one from Alpine had none, and both read the same from 20 synthetic documents. This was a one-time comparison on an ARM machine with
   Trivy's database of that day; its raw results were not kept.
2. **Contents.** The final stage starts from nothing and receives 29 packages, `pypdf` and the parser's own modules. No shell, package manager or other
   program than Python and Tesseract. A file that takes over the program still has Python itself, so this makes an attack harder and is no boundary.
   The boundary is the task and its network.
3. **Python 3.14 for the parser,** because Alpine 3.25 has no 3.13. The rest of the evidence service stays on 3.13. The parser's tests and gate #28's
   corpus run inside the image, under Docker's equivalents of the task's restrictions, except for two tests that need the launcher or the DLP stage, and
   the corpus items that are not about parsing.
4. **Exact versions** in `packages.lock`. Alpine removes old versions, so its updates stop the build until the lock file follows.
5. **Checks** (`make parser-image`): the finished image holds only the listed packages and files, and its settings are those of the task
   definition; licences; vulnerability scan, and that the scanner saw every package; SBOM; tests. Packages' files are compared with the hashes in Alpine's
   database, `pypdf` with its wheel, compiled files with their sources. A CI job of its own runs them, also weekly (ADR-0015 amendment 2).
6. **Licences.** Nine packages have recorded exceptions (`LICENSING_REGISTER.md` §11). They hold while we run the image ourselves. Giving it to customers
   is distribution and needs a new review.

**Residuals.**
- **No findings does not mean no weaknesses.** For Alpine the scanner knows only those with a fix. Known without one, all in `libexpat` up to
  2.11.0: CVE-2026-137992, CVE-2026-141595 (slow attribute declarations) and CVE-2026-154165 (a write outside its memory) need a DOCTYPE,
  where our parser stops; CVE-2026-141596 needs a program that pauses the parser, and CVE-2026-137951 an unusual build. The child's limits
  are the second line. Every change of the lock file includes a look for others by hand (last on 2026-12-30, with `musl` 1.2.6-r9).
- **Not proven on Fargate:** that `/work` gets its owner together with a read-only file system, and Alpine's name lookup behind the DNS Firewall.
- **Not reproducible bit for bit,** because old packages disappear. Digest and SBOM say what was built.
- **What the check proves.** Since 2026-12-26 the repository holds the hash of the package list for both architectures (`packages.sha256`), with every file's
  own hash in it, so an image with changed Alpine files fails. These hashes are SHA-1, as Alpine publishes them. Not covered: the compiled Python files of `pypdf`
  and our modules, which are compared inside the image only. The build's own Python is not locked to a version, only signed by Alpine.
- The open way out of amendment 13 is unchanged.

## Amendment 15 — Uploads on a developer's machine (approved 2026-12-28)

| Status | **Approved** 2026-12-28 by the product owner, with the plan for M1 |
|---|---|
| Applies to | `make local` only. AWS keeps S3, one program per stage and one isolated task per file |

1. **One program** (`psc_evidence.pipeline.local_service`) takes the place of S3, SQS and the three workers. The stages, the scanner, the rules
   and the mutual-TLS contract with Core are the same, with one certificate per stage, made new at every start.
2. **It takes only what Core signed.** Core's `LocalUploadTarget` signs key, content type, size range and end time with HMAC-SHA-256 and a key of this
   machine; the receiver compares every field and takes a form once. Outside the profiles `local` and `test` the class does not exist, and it refuses
   an address on another machine.
3. **The browser sends the file to the portal's own address,** which passes it on, so the content rules (ADR-0029) stay unchanged. The request
   carries no cookie. On AWS `connect-src` needs the bucket's address: decide with the edge (M8).
4. **Messages are files,** removed when their stage is done, so a restart continues.

**Residuals.** The parser runs in a child process with limits, not in an isolated task, and all stages share one user: synthetic files only. Any program
of the same user can read the keys. There is no certificate revocation. While the product is stopped nothing is swept: a file whose checks were interrupted stays on the disk beyond
24 hours (FR-ING-09) until the next start or `make local-reset`. The virus signatures are as old as the pinned image.

## Amendment 16 — Evidence requests (approved 2026-12-28)

| Status | **Approved** 2026-12-28 by the product owner, with the plan for M1 |
|---|---|
| Applies to | V26 `evidence_request`, `createUpload`, FR-EVP-03/04 |

1. **A request asks one member for one evidence definition of the pinned pack.** Administrators and compliance managers make and change them, one at
   a time, also while applicability is undecided. Requirements approved as not applicable are left out. Planning for all requirements (FR-EVP-01) follows after M2.
2. **The owner** is an active member who may upload and has access to the product. This is checked when the request is made or handed over; losing the
   role later leaves the request as it is.
3. **One open request per definition and version.** If accepted evidence exists, the person must confirm.
4. **Status.** `requested`, then `partially_collected` with the first accepted file, by Core. `collected` and `blocked` (with a reason) are set by a person.
   None of them says that the evidence is sufficient, and none changes the requirement: asking moves it to `requested`, an accepted file to
   `partially_collected`, both through the transition service.
5. **An upload may name a request** of the same version that covers its requirements. Core and the database both check it, and the link never changes.
6. **Who is only an evidence contributor** sees the requests made to them; reading an upload or record by its id keeps its rules.
7. **A reason with forbidden data is refused,** not cleaned.

**Residuals.** No reminders and no history of a request except the audit trail, which has the changes but not the reason's text. The reason is
checked with the rules Core has for logs and names (`logScrub`); key files in JSON, EMV data and long random strings are not among them.

## Amendment 17 — Whom a manager can ask (approved 2026-12-28)

| Status | **Approved** 2026-12-28 by the product owner |
|---|---|
| Applies to | `listEvidenceRequestOwners` |

Administrators and compliance managers, also those limited to single products, see the active members who may upload for the assessment's product: id
and email address, no roles or scope. It is the same check that accepts an owner. Partners who were invited with such a role are among them. The full member list stays with those who have
the whole company.

**Residual.** The address is the one that the person's identity provider sent at the last sign-in, verified or not, and the list does not mark
unverified addresses or partners. A wrong address could misdirect a request; it gives nobody access.

## Amendment 18 — Reading cleaned evidence (approved 2026-12-28)

| Status | **Approved** 2026-12-28 by the product owner (M2 plan) |
|---|---|
| Applies to | `getEvidenceContent`, the port `EvidenceContent` |

Compliance managers, security managers, product owners and assessors may open the cleaned text of accepted evidence of their products.

- Core reads the output of the DLP stage only. It has no access to originals: locally their folders cannot be named, on AWS (M8) Core's role gets read access to the bucket of cleaned files only.
- Core compares the file's SHA-256 with the one recorded at acceptance before it shows anything. A file that differs is not shown (`EVIDENCE_CHANGED`).
- Text only, in pages, not cached, no download. The portal shows it as plain text: no links, pictures or formatting.
- Every opening is in the audit trail, refused ones too, with the evidence, its version and the page, never with content.

**Residual.** DLP finds what its rules know. What it missed becomes visible to these roles. A person can copy what they read.

## Note — Rule set 1.1.0 (2026-12-29)

The rules `pin.clear` and `cvv.keyword` also find values in sentences ("my PIN is …"), because people now type into a chat. Core applies every rule, not only those for logs, to text a person typed before it is stored (`DlpRuleset.clean`); there a run of 20 or more hexadecimal digits is removed whole. It also looks there for PINs and passwords in looser sentences; these patterns find too much to decide about whole files.

## Note — Rule set and engine 1.2.0 (2026-12-31)

Quoted passwords, passwords in XML and in addresses are found up to 8,192 and 1,024 characters instead of 256 and 128. After a hit the search goes on inside the value, because it can hold the label of the next secret. A secret that goes on in URL escapes, or beyond the longest length of its rule, is replaced to its end. Found by Codex during the review of A5. The version is only recorded with a new assessment and changes no earlier one.

## Amendment 19 — Origin and versions of evidence (approved 2026-12-29)

Approved with the M6 plan.

- **Origin.** An upload comes from a person or from a collection job. Core sets trust level, method and source from that, never from what a caller reports: a person's file is `T2_manual_upload`, also if it is a scanner's report; what a job fetched is `T3_automated_scanner` or `T4_direct_system_api`. The database accepts T3 and T4 only with a job of the same company and with the trust level Core recorded for that job.
- **Versions.** A new collection makes the next version of the same evidence; a file can replace an uploaded one. Collected evidence cannot be replaced by a file. Only the current version counts. What people recorded about an earlier one stays readable. A conclusion keeps which versions it was made on. If one was replaced, completing the assessment is refused until the conclusion is made again. Evidence of an earlier version of the assessment is never replaced; there a newer file or collection is new evidence.
- **Nothing new.** A scheduled run that reads the same content makes no new version and only notes the time. A run a person started always makes one.
- **Who took part.** Whoever connected the system, ever planned or started the collection counts as a contributor of that evidence and cannot judge it.

## Amendment 20 — Results of security tests (approved 2026-12-29)

Approved with the M7 plan. Adds to amendment 19.

- **Origin.** A third way in, besides a person and a collection: a test job. Trust level is always `T3_automated_scanner`. Core announces the file only for a running, still permitted job, and the scanner's checksum has to be the announced one.
- **Way.** The same scan, parser and DLP as an upload. The report holds findings with place, never the bodies of requests or answers. DLP applies to it as to every file; a report with something prohibited is rejected.
- **Versions.** The same test on the same target makes the next version of the same evidence. Neither a file nor a collection replaces it.

## Amendment 21 — The same exact rules in Core (approved 2026-12-31)

Approved with the plan for A5. Until then Core checked many texts only with the reduced rules meant for log lines, and some not at all.

- **One check for every stored text.** `DlpRuleset.prohibited` applies every rule with the same exact tests as the evidence service (check digits, card chip data, ISO 8583, tokens, the word "basic" only beside a login), to the text as written, as people see it, and without URL and HTML escapes. One list of examples runs in Java and in Python (`libs/psc-dlp/tests/dlp/examples.json`).
- **Refused:** reasons, comments, names, texts of the AI and of operators (422, the value is never repeated). **Replaced:** file names and names of connections.
- **PINs.** Rules for whole files also find a number that merely follows the word "PIN". For texts people type, a PIN is refused when it is given as one ("PIN is …", "PIN: …"). "The PIN policy of 2026" passes.
- **The chat** stays as strict as before (`DlpRuleset.clean`), and log lines keep their reduced rules. Since 2026-12-31 (product owner) it has a method of its own (`DlpRuleset.chat`): first the exact rules on the text as written, then the looser ones, both also with URL and HTML escapes resolved. A message is withheld completely if a value shows only when decoded, or if it holds data whose rule rejects (track data, private keys, clear keys, chip data); of a PIN only the digits go. The writer sees that something was replaced. Older messages are not rewritten; the AI gets them as this method leaves them.
- **Names and keys of things** (identity providers, domains, e-mail addresses, the subject of a passkey approval, file types) are checked, too, but a UUID or SHA-256 fingerprint in them passes.
- **Withheld completely.** Where a value is replaced instead of refused (file names, reports, audit), a text with data whose rule rejects, such as track data or a private key, is replaced as a whole, because the rule may match only a part of it.
- **No checksum** of a text with prohibited data is kept, because a card number can be found from its checksum by trying.
- **Audit as the last net.** Both writers of audit details replace what the rules find. Identifiers (UUID) and SHA-256 fingerprints keep their form, because about one in 500 contains digits that pass as a card number by chance.
- **Refused packs.** The operator audit keeps the kind and number of the problems. The full messages appear only on the operator's screen, without what the rules find.
- **Texts from before** are not rewritten. A new report shows the replacement instead of the value.
- **New text fields.** `TextFieldsTest` fails for every field of the contract that could hold a card number and has neither a test with prohibited data nor a stated reason why it needs none.

**Residual.** Rules find what they know. A chat message from before 2026-12-31 may hold an encoded value; it stays stored (encrypted) and visible to the people of the assessment, as does a quote the AI took from it. Texts of the assistant are checked by the stricter reading of "PIN" above, so "the terminal uses PIN 4821" passes there. A refused call of an AI tool keeps the SHA-256 of its whole body. Findings that a scanner reports are cleaned by the DLP stage only, not again by Core. The approval of a new connection keeps, for its short life, the checksum the browser computed over the request, including the name. A PIN in a loose sentence ("I use 4711 as my PIN") passes in reasons and names. A card number inside an identifier in the audit stays; the calls that take texts refuse it before.
