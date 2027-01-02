# ADR-0023 — Outbound connectors: credentials, SSRF-safe egress, sandboxed rendering

| Status | Proposed · rev 2 · 2026-11-30 (AR-12; SR-05, SR-21, SR-23 applied) |
|---|---|
| Sources | P07-S36…S39, P09-S47, P09-S53, P08-S44, SECURITY_REVIEW |

**Decision.**
1. **Credentials are handed to collectors per job, never fetched by them.** Connector secrets are stored one per connection in Secrets Manager under the tenant key. Collectors have **no** Secrets Manager or tenant-key permissions. When Core dispatches a collection job, Core's connections module (a) for AWS connections assumes a **per-cell assumer role** with the connection's external ID, `sts:SourceIdentity = <tenant>/<connection>`, and a session policy restricted to the job's read-only actions, and passes the resulting 15-minute credentials to the job; (b) for OAuth/API connections, reads the secret and passes a short-lived access token (refreshing as needed) in the job message, encrypted to the collector job (envelope with a job-scoped data key). Each collection job runs as its own short-lived task/pod with a per-job identity; KMS key policies require `kms:EncryptionContext:SecretARN` and `kms:ViaService` for any decrypt.
2. **Customer AWS trust** templates trust the per-cell assumer role only (not a global collector principal). CloudTrail alarms on unusual AssumeRole patterns (volume, new source IPs, unexpected session names).
3. **SSRF-safe egress proxy** for every platform-initiated outbound fetch: collectors, ownership-proof fetches and DNS lookups, connection verification, webhooks, report asset fetches (none allowed), pack bundle downloads (none — see 6). The proxy resolves once, connects by IP with SNI, re-checks every redirect, enforces per-connection host allowlists, and denies the **canonical deny list**:
   - IPv4: `0.0.0.0/8`, `10.0.0.0/8`, `100.64.0.0/10`, `127.0.0.0/8`, `169.254.0.0/16` (incl. `169.254.169.254`, `169.254.170.2`, `169.254.170.23`), `172.16.0.0/12`, `192.0.0.0/24`, `192.0.2.0/24`, `192.168.0.0/16`, `198.18.0.0/15`, `198.51.100.0/24`, `203.0.113.0/24`, `224.0.0.0/4`, `240.0.0.0/4`, `255.255.255.255/32`.
   - IPv6: `::/128`, `::1/128`, `::ffff:0:0/96`, `64:ff9b::/96`, `64:ff9b:1::/48`, `2001::/32`, `2002::/16`, `fc00::/7`, `fe80::/10`, `ff00::/8`, and AWS internal endpoints `fd00:ec2::/32`.
   - The VPC CIDRs, VPC endpoint addresses and the platform's own public endpoints (customer and admin ALBs, Cognito domain).
   - Hostnames are normalised (decimal, octal, hex and zero-padded IPv4 forms are parsed to canonical IPs before the check).
   The list is a versioned file shared by the proxy configuration and the SSRF test suite.
4. **On-premises systems** are not collected directly in the initial product (exports or customer-owned tools only, D-10).
5. **Report rendering** runs in a network-less sandbox with embedded assets only; DOCX/PDF outputs are stripped of external references (INCLUDEPICTURE, remote templates, external links rendered as text); CSV/XLSX formulas are neutralised (ADR-0029).
6. **Pack bundles** are never fetched from arbitrary URIs: the admin API accepts `{packId, version, sha256}` and Core reads the bundle from a fixed artifact bucket written only by the pack-signing service (SR-21).

**Security.** A compromised collector holds only one job's short-lived credentials; no shared principal is trusted by every customer.
**Cost.** Per-job collector tasks and an egress proxy fleet.
**Requirement impact.** FR-COL-02, FR-COL-03, FR-COL-08, FR-COL-09, FR-REP-07.

**Amendment 1 · 2026-12-28 (milestone M3, approved with the M3 plan). Reports are written directly from the data.** Replaces point 5: there is no web page, no browser and no separate sandbox.

- **Why.** The sandbox was there because a browser that renders HTML can load things. The writers that replace it have no function that loads anything, so there is nothing to lock in. This also removes a service, an image and its patches.
- **PDF** is written with Apache PDFBox (Apache 2.0) and the font it contains: text, lines and boxes only. No links, scripts, forms, attachments or pictures. **Excel** is written by our own small code: text cells, one sheet per section, no formulas or outside references; a cell that starts with `=`, `+`, `-` or `@` gets an apostrophe. **JSON** is the stored content, unchanged, inside an envelope with label, statement and checksum. Word follows with M9 under the same rules.
- **What a report is.** A copy of the results in PostgreSQL that never changes. Its SHA-256 is in the audit trail; the database recomputes it on insert, and Core compares it whenever it is read. Reading a report on the page is audited like a download. Files are made from this copy on each download, so Core needs no write access to file storage.
- **Label.** A new report is `internal_readiness`. After approval by a second person with a passkey it is `customer_reviewed`. The other labels cannot be reached yet (M9, B-02); the database accepts these two only. Label and the sentence that this is no certification are on every page and sheet, and in the JSON.
- **Honest by construction.** What nobody decided, accepted or approved is named as open: results without acceptance, undecided applicability, exclusions without an approval. A conclusion that no longer stands does not explain the result beside it. What an AI wrote stays marked after its approval. Text is stored as people see it, without invisible characters, and checked in that form (now also for every other text, G13).
- **Final review.** It needs a gap assessment of the present results of that version; an older one does not count.
- **Limits.** Per assessment 20 reports an hour and one at a time; after 100 of one type and version only for results that no report shows yet, so nobody can be locked out. 4 MiB of content, 2,000 PDF pages. Two files are made at a time, one per company.

**Consequences.** FR-REP-07 asks for a sandbox without a network; its purpose (nothing outside is fetched) is met by the design of the writers and by tests that look for links, scripts and outside references. The PDF font has Latin, Greek and Cyrillic; other characters appear as □ with a note, and are complete in Excel, JSON and the portal. The PDF has no tags for screen readers; the page in the portal is the accessible version. Alternative considered: HTML in a locked-in browser (nicer layout, but one more service with a large attack surface).

**Amendment 2 · 2026-12-29 (milestone M6, approved with the M6 plan). GitHub and Jenkins, first without a proxy and with stored tokens.** Changes points 1 and 3 until the deployment on AWS (M8).

- **What is connected.** GitHub (`https://api.github.com` only) and Jenkins servers that can be reached from the internet. A connection belongs to one environment. Jenkins inside a company network stays out (point 4); an export can be uploaded.
- **Credential.** Stored in PostgreSQL, encrypted with the tenant's key and bound to its connection; never returned, logged, queued or given to the AI. Deleting the connection deletes it at once. Creating and deleting need a passkey. The passkey confirms the request **without** the credential, and the idempotency record leaves it out too: both keep a checksum, from which a weak password could be guessed. **Difference to point 1:** the token lives longer than the job. Short-lived tokens of a GitHub App follow with M8.
- **One job, one credential.** The collector has a certificate of its own (`COLLECTOR`). It can only take a job, hand in its result, or report a failure. A job is valid for one lease; afterwards its calls are refused. Before each job Core checks again that the person who asked for it still may.
- **Outgoing requests** go through one module (`psc_evidence.net`) that does what the proxy will do: HTTPS only, only the host of the connection, one look-up whose address is then used, no redirects, limits for size, time and number. The forbidden addresses of point 3 are a versioned file. **Difference to point 3:** no separate proxy yet, so a mistake in this module is not caught by a second barrier.
- **Practice servers** on this machine are the only exception, by exact address and port, and only in the profiles `local` and `test`; otherwise neither Core nor the collector starts.
- **What is read.** Settings, results and counts as a small JSON file, never source code, build logs, job configuration, or names and addresses of people. What could not be read is listed as not read, never as missing. The file goes through the same virus scan, parser and DLP as an upload.
- **Limits.** One job at a time and ten an hour per connection. After three failures in a row a connection pauses and the administrators are told; trouble on our side does not count. The company with the fewest recent runs goes first. `psc.collection.enabled` switches everything off.
- **AI.** What comes from a real system is not given to a real model, neither as text nor in search results; its source name is left out. Only invented data is approved for it (ADR-0004).

**Consequences.** Local use is possible now. Before the first customer: proxy, GitHub App, own tasks for the collector. Alternative considered: start with the proxy (one more service, without use on one machine).

**Amendment 3 · 2027-01-02 (milestone P4; carries out FR-REP-03 as approved with the pilot plan, for the product owner to confirm with the P4 report). The label of a draft.** Changes "Label" in amendment 1.

- A new report is `ai_generated_draft` as soon as one text in it was written by an AI: a reason, a scope justification or the section "Written by an AI". Each such text says so, and the limitations of the report do too. Otherwise it is `internal_readiness`. The database derives the label from that sentence, so Core has to put it in; no table right can make up for a program that leaves it out.
- The label ends with the customer's review by a second person, or with the sign-off of an outside assessor. Whoever made the draft cannot sign it off, whichever account they use.
- The report "Security test requirements" is not shown to people limited to single assessments, as the test plan itself is not (TM-79).
