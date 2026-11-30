# ADR-0010 — Untrusted content pipeline: quarantine, scanner, microVM parser, independent DLP stage

| Status | Proposed · rev 2 · 2026-11-30 (AR-03, AR-04, AR-05, AR-22, AR-37 applied) |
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
