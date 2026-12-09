# ADR-0010 — Untrusted content pipeline: quarantine, scanner, microVM parser, independent DLP stage

| Status | **Approved** 2026-11-30 at Checkpoint B (D-03, `planning/APPROVAL_DECISIONS.md`) · rev 3 · amendment 1 approved 2026-12-07 |
|---|---|
| Sources | P07-S35, P09-S49, C-06, C-07, R-06 |

**Decision.** The Evidence Collection Service is **Python** (Docling and Presidio are Python). Every untrusted input — uploads, collector output, **security-testing results** and enterprise documents — enters the same staged pipeline:

| Stage | Runs in | Can read | Can write | Network |
|---|---|---|---|---|
| 1 Upload | Browser → S3 | — | **Quarantine bucket** via presigned **POST** with `content-length-range` and a server-generated key `tenant/job/uuid` | — |
| 2 Scan | Scanner task | One object (presigned GET) | Verdict to Core | ClamAV signatures from an internal mirror refreshed by a separate job |
| 3 Parse | **Fargate task per file** (microVM isolation), no IAM role | One object (presigned GET) | Parse output to the **intermediate bucket** (presigned PUT) | S3 VPC endpoint only, endpoint policy limited to those two buckets |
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

1. **Engine.** The DLP engine is our own (`evidence-collection/src/psc_evidence/dlp/`, Python standard library only). The recogniser set is one declarative, versioned file, `psc_evidence/dlp/rules/dlp-rules.json` (schema `psc-dlp-ruleset/1`; version 1.0.0; a SHA-256 digest over canonical JSON). A test records every released version with its digest, so the file cannot change without a new version. Every repetition in a pattern must carry an upper bound; the loader refuses unbounded quantifiers.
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
6. **Gate.** The seeded corpus (`evidence-collection/tests/dlp/`, generated at test time from a fixed seed; 1,115 items in rule set 1.0.0, including the evasions found by the security review and both re-reviews) must be 100% blocked or redacted under the right category, with no seeded value surviving even in part (any 6 consecutive characters of a value of 8 or more), and false positives at most 1% of clean documents. It runs in `make ci` and GitHub CI.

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

