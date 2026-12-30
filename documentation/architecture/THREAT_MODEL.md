# Threat Model

| Field | Value |
|---|---|
| Status | **DRAFT — pending independent security review and Checkpoint B** |
| Version | 0.2 · 2026-11-30 — revised after the independent security review (`review/SECURITY_REVIEW.md`) |
| Method | STRIDE per trust boundary (D20) + AI/agentic threats + abuse cases + compliance-integrity threats. Ratings are design-time judgements, not measurements. |
| Inputs | HLD v0.2, D20, LLD, SECURITY_ARCHITECTURE, REQUIREMENTS_REVIEW §6 (R-01…R-14), ARCHITECTURE_REVIEW |
| Rating | Likelihood (L/M/H) × Impact (L/M/H/VH) → inherent risk; **residual** after listed mitigations |

## 1. Assets

| Asset | Why it matters |
|---|---|
| A1 Tenant evidence and architecture models (CDE maps) | Confidentiality; attacker roadmap to customer CDEs |
| A2 Compliance conclusions and reports | Integrity; false compliance harms customers and assessors |
| A3 Connector credentials and STS trust | Access to customer environments |
| A4 Testing capability (static IPs, tools) | Could attack third parties |
| A5 Signing keys (job, pack, image, export, token) | Root of trust for execution and content |
| A6 Audit and provenance records | Non-repudiation, chain of custody |
| A7 Licensed standards content | Contractual / IP |
| A8 Platform availability | Assessment deadlines |

## 2. Adversaries

| Actor | Capability |
|---|---|
| T-EXT | Internet attacker, no account |
| T-TEN | Malicious or compromised tenant user (incl. tenant admin, malicious IdP admin) |
| T-DOC | Author of a malicious document or target system (indirect injection, parser exploits, hostile scan targets) |
| T-INS | Malicious or compromised insider / operator |
| T-SUP | Supply-chain attacker (dependency, image, Jenkins plugin, pack) |
| T-PRV | Compromised or misconfigured sub-processor (model provider, scanner SaaS) |

## 3. Threats by trust boundary (STRIDE)

| ID | Boundary | STRIDE | Threat | L | I | Mitigations | Residual |
|---|---|---|---|---|---|---|---|
| TM-01 | TB0→TB1 | S | Stolen or replayed session | M | H | BFF HttpOnly/SameSite cookies + CSRF; no bearer tokens in browser; ≤ 10 min access tokens; rotating refresh with reuse detection; logout/revocation; step-up for privileged actions (ADR-0028) | L |
| TM-02 | TB0→TB1 | S/E | Malicious customer IdP asserts another tenant or victim email | M | VH | IdP→tenant mapping in Core; tenant/email claims ignored; no auto-linking (ADR-0009) | L |
| TM-03 | TB0→TB1 | E | Broken object-level authorization (IDOR) across tenants or scopes | M | VH | Tenant from token; ABAC on every resource; FORCE RLS fail-closed; isolation + intra-tenant suites (ADR-0008, ADR-0021) | L |
| TM-04 | TB0→TB1 | D | Volumetric or expensive-request abuse | M | M | WAF rate rules; per-tenant/user quotas; fair share (ADR-0026) | L |
| TM-05 | TB0→TB2 | T | Oversized or crafted uploads (zip bombs, polyglots) | H | M | Presigned POST size policy; type and archive limits; malware scan; microVM parser (ADR-0010); PDF decode budgets, page, object and depth limits, encrypted PDFs refused, image pixel limits checked from headers before OCR, Tesseract in its own limited process (implemented 1.5c-2 local, ADR-0010 amendment 4; gate #28) | L |
| TM-06 | TB2→TB2P | E | Parser RCE via malformed document | M | H | Fargate microVM per file; no role, no egress; one-object presigned URLs (ADR-0010). The launcher and the task program are built (amendment 12): the task gets two links for 15 minutes, never reaches Core, and its output is judged and hashed by the launcher. The `parser` module gives the tasks a VPC of their own: endpoints limited to two buckets, AWS's image layers and one image, a DNS allowlist of five names, no log, and old tasks are stopped (amendment 13). **Open:** a taken-over task could give away its own file through requests to AWS's image-layer bucket, signed with the attacker's keys; to be closed in the dev account before any real file. The isolation is not proven until it runs in the dev account | M until then, then L |
| TM-07 | TB2P→TB2D | T | Compromised parser forges DLP-clean output | M | H | DLP is a separate service that treats parse output as data; only DLP writes to trusted stores (ADR-0010); Core accepts evidence only through one-time stage transitions with the packaged DLP rule-set version and database backstops (1.5b, ADR-0010 amendment 2); one mTLS identity per stage; no signed attestation (ADR-0010 amendment 3); scanner and parser launcher have separate roles, and no role holds both ends of a queue (amendment 12) | L |
| TM-08 | TB2D→TB3 | I | DLP false negative persists PAN/SAD/keys | M | VH | Extended recognisers, OCR, hidden-content extraction (implemented 1.5c-2 local: hidden sheets, hidden and deleted text, comments, annotations, scanned pages; unread items listed in a `coverage:unread` unit; images on text pages, inline and appearance images not OCR'd; DLP checks each unit separately, so a PAN split across two units, such as two pages or two cells, is not detected); seeded corpus gate (implemented 1.5a: 13 categories, 100% recall gate, ADR-0010 amendment 1); output DLP; incident runbook (ADR-0010) | **M** (inherent detection limits) |
| TM-09 | TB2 | I | "Deleted" prohibited data survives in versions or backups | M | H | Unversioned quarantine, no backup/replication, deletion within 24 h by the pipeline and a sweep whose identity may only delete (ADR-0010 amendments 5 and 10); alarm D-13 when a deletion is not confirmed | M until the sweep runs on AWS, then L |
| TM-10 | TB3↔TB4 | S | AI service impersonates Core or vice versa | L | H | mTLS with Private CA; OBO tokens signed by Core (ADR-0018); CRL revocation checked per request on Core's pipeline and tool listeners (1.7 L4; not yet on Core as TLS client of the AI service, the AI service as TLS server, or the Python clients' view of Core's server certificate) | L |
| TM-11 | TB3↔TB4 | E | AI service (via injection or RCE) reads other tenants' data | M | VH | No tenant-data DB credentials in AI; Core enforces token scope on every tool (implemented 1.6a: certificate-bound OBO tokens, run and segment checks, tool and graph scopes, tenant from the token only; gate #16); checkpoints content-free and tenant-encrypted (ADR-0021, ADR-0003; implemented 1.6b: AES-256-GCM per-tenant data keys, AAD with tenant, thread and checkpoint; OBO tokens verified against Core's key; model tool requests limited to ids shown in the step) | L |
| TM-12 | TB4 | I | OBO tokens or evidence leak through checkpoints/traces | M | H | Tokens only in an in-memory map, never in config/state/metadata/writes; token-at-rest scan covers metadata and writes tables and the decrypted plaintext, with a positive control (verified 1.6b against pinned langgraph 1.3.0; tracing disabled in every entry point; gate #17); checkpoints reference-only and encrypted; traces encrypted per tenant (ADR-0003, ADR-0018 rev 3) | L (after verification) |
| TM-13 | TB4→TB5 | I | Excess data sent to model provider; cross-region processing | M | H | Minimisation; DLP before gateway (shared `psc_dlp`, implemented 1.6b; payload audit in gate #17); geography policy; global profiles denied by default; only the fake model until B-03 (ADR-0004 amendment 1, ADR-0024) | L |
| TM-14 | TB4→TB5 | D | Model outage or quota exhaustion | M | M | Fail closed for AI tasks, non-AI functions continue; fair share; approved fallback only within policy | M |
| TM-15 | TB3→TB4C→TB7 | E | SSRF via customer-supplied connector URLs (IMDS, internal services) | H | H | Egress tier + SSRF-safe proxy, DNS pinning, redirect checks, per-connection allowlist (ADR-0023). Until M8 one module in the collector instead of the proxy (amendment 2): one look-up, no redirects, versioned list, tested with every network and spelling | L; M until M8 |
| TM-16 | TB3→TB7 | E | Confused deputy: tenant A makes platform assume tenant B's role | M | VH | Unique external ID per connection; account-id check; role ARN never from LLM; session tags (FR-COL-03) | L |
| TM-17 | TB3 | I | Connector secrets read across tenants | M | VH | Collectors have no secret or tenant-key access; Core hands short-lived per-job credentials; KMS conditions on secret ARN and ViaService (ADR-0023 rev 2). Until M8 (amendment 2) tokens are encrypted per connection in PostgreSQL and live longer than a job; the collector gets one per job and lease over mTLS | L |
| TM-18 | TB3→TB6 | S/T | Forged or replayed test job | L | VH | KMS-signed JWS; pinned public key; `jti` replay cache; window and expiry checks (ADR-0012). Until M8 the key is a setting of Core and the used numbers are a file of the testing service (ADR-0012 amendment 1) | L |
| TM-18a | TB1→TB3 | E | Somebody permits a test alone, or changes the plan after it was permitted | M | VH | Signatory named by two administrators; passkey over the plan's fingerprint; approval by a third person; a changed plan ends both; enforced again by the database (V37, ADR-0022 amendment 1); only the practice website can be a target | L |
| TM-19 | TB6→TB3 | E | Compromised scanner pivots into core | M | VH | No network route; no task role; results via presigned PUT into quarantine (ADR-0012) | L |
| TM-19a | TB6→host | E | A test breaks out of its container on a developer's machine, where all share one kernel | L | VH | Only our own practice website is tested, so no hostile target; not root, no capabilities, read-only, no Docker socket, closed networks, settings read back before the start; tests try Core, database, Docker, internet and other jobs from inside. The shared kernel remains until M8 (ADR-0012 amendment 1) | M |
| TM-19b | TB6→TB3 | T | A stopped or withdrawn test still delivers a result, or a report is swapped | L | H | Ending the permission ends its jobs in the database; results only for the held lease of a permitted job; checksum of the file compared; a changed origin refused by triggers (V38) | L |
| TM-20 | TB6→TB3 | T | Hostile target returns malicious content in scanner output | H | M | Results go through scan → parse → DLP like uploads (ADR-0010, ADR-0012) | L |
| TM-21 | TB6→TB7 | E | Job reaches non-authorized hosts (redirects, DNS rebinding, tool crawling, proxy bypass) | M | VH | Worker SG allows only the per-job proxy task; proxy SG allows only pinned targets; Host/SNI allowlist and redirect checks in the proxy; default SG rules revoked and read back; outer firewall (ADR-0012 rev 3) | L |
| TM-22 | TB6 | I | Cross-tenant leakage between concurrent jobs | M | H | Per-task SG, no shared task storage, per-tenant scanner instances for server-type tools, per-tenant VPCs in 4b (ADR-0012) | L |
| TM-23 | TB8→TB3 | E | Operator accesses tenant evidence without approval | M | H | Workforce IdP; admin listener; JIT tenant-approved support memberships; audit (ADR-0009) | L |
| TM-24 | TB8 | T | Audit tampering by privileged insider | M | H | Snapshot-horizon Merkle batches covering status history, approvals and report digests; conditional anchors in log archive; verifier outside Core; pgaudit; SCPs on log deletion and on the log-archive account (ADR-0014 amendment 1, not attached yet); locked buckets that take each anchor once and only from the batcher's own role (ADR-0017 amendment 4, not created yet); the batcher seals only the database `psc` on the instance whose address and AWS resource ID it was given (amendment 6) | M (5-minute fabrication window remains, detectable; made visible by the verifier's backlog and stalled-horizon checks, ADR-0017 amendment 1). Phase 1 coverage (ADR-0017 amendment 1): approvals through their audit events; report digests once reports exist; `review_task` and `scope_decision` rows not yet covered. After a lossy database restore the unanchored window grows to the rebuild time (see TM-62, ADR-0017 amendment 2) |
| TM-25 | TB8 (CI) | T/E | Malicious image or pack via CI compromise | M | VH | Image signing key separate from pack-signing service with two approvers; admission verifies signer identity (ADR-0015); fixed tags and restricted pushes in the registry (amendment 3); an SCP that also binds administrators of the CI account (amendment 4, not attached yet). Whoever controls what may take the CI roles, such as Jenkins' cluster, still gets around both. **Not covered yet:** Fargate has no admission check, so for the parser the pipeline must verify the signature before use | M until that check exists, then L |
| TM-26 | Edge→Admin | E | Admin APIs reached via customer hostname | L | VH | Admin APIs only on admin listener with workforce tokens (ADR-0011) | L |
| TM-27 | Email/notifications | I | Evidence content leaked in notifications | M | M | Templates exclude evidence; DLP on rendered text (FR-NOT-03). Built (M5): fixed sentences with at most a requirement number, no file name, reason or AI text; emails name only the company; whoever is told must be able to open the subject, checked when the notice is made and again when it is read | L |
| TM-28 | Reports | E | Report rendering fetches remote resources (SSRF) or spreadsheet formula injection | M | M | Written without a browser by code that cannot load anything; no links, scripts or attachments; text cells only and formulas neutralised (ADR-0023 amendment 1) | L |
| TM-60 | TB3/TB4→internet | I | Data exfiltration from AI or evidence pods through DNS queries to an attacker's domain (CoreDNS forwards to the VPC resolver, which resolves public names; NetworkPolicy and Network Firewall do not see it) | M | H | Default-deny NetworkPolicy allows only DNS to kube-dns (1.7 L2); **proposed:** Route 53 Resolver DNS Firewall allowlist for the core VPC (ADR-0021 amendment, open). The parser tasks' own VPC has one (ADR-0010 amendment 13; not applied to AWS yet) | M (until DNS Firewall) |
| TM-61 | TB3→internet | I/E | Compromised Core reaches arbitrary public hosts on 443 by presenting an allowed SNI (Network Firewall domain rules match SNI, not destination IP), including public AWS endpoints past VPC endpoint policies | L | H | Core is the only pod with internet egress, 443 only, private ranges excluded (1.7 L2); **proposed:** IP-pinned rules or a fixed identity-provider metadata host (open) | M |
| TM-62 | TB8 (DR) | T/R | Restore abuse: an insider stages a database restore (or a point-in-time restore to an early point, an on-demand backup of a forged clone, or reuses an old restore event) to pass deleted or altered audit rows off as lost in restore; alters rows during the rebuild (for example frozen tuples or a parameter-group swap); post-dates batch cut times; deletes the newest recovery point; plants anchors to stop batching; self-approves with keys they created; or keeps an old timeline writing anchors | L | VH | ADR-0017 amendment 2 (approved 2026-12-16, **not implemented**): restore point, source (production cluster or approved backup plan), target and available recovery points derived from AWS, including recently deleted ones, and attested once by the verifier, which validates CloudTrail digests itself; declaration within a per-engine limit of restore completion; server-set `cut_at`; rebuild window controlled by configuration from the restore call, no other sessions, no control-plane changes and no vacuum/freeze; recovery only below the restored next xid; tail commitment; fencing through the bucket-policy epoch allowlist; the batcher's AWS login, which is meant to fail on a restored copy even under the old name (amendment 6; to confirm in the dev account); planted anchors neither drive numbering nor stop other chains; approvals bound to people through a time-delayed approver registry; blue/green and logical copies forbidden; alarms D-09, D-10 | M; collusion of two approvers plus a real restore can erase up to the newest available recovery point; rebuild-window controls depend on log exports from creation |
| TM-63 | TB3 (Core↔PostgreSQL queue) | T/I/E | A domain event is consumed in the wrong tenant or applied twice: a forged or altered queue envelope, a consumer whose lease ran out settling another's delivery, or a redelivery after a crash | M | H | V21: queue rows are copied from the outbox row by a definer (callers name event ids only); psc_app has no table privilege on the queue and, since V22, no relay or queue function (psc_events only); the consumer runs bound to the row's tenant read again through the system binding for the held receipt (active tenants only), never the envelope alone; the ledger is written only by a definer for a held message of the bound tenant; an envelope that does not match its row (id, tenant, type, schema version) is dead-lettered and audited; delete and release are receipt-fenced; the idempotency ledger commits with the effect; SchemaGuardTest pins the definers. Detection (V23): stalls only, through backlog gauges for the unrelayed outbox and the ready and dead messages (alarms D-08, D-11 and D-12; not exported until ALARMS G-05); a mark without an enqueue by a compromised psc_events credential is not detected (it leaves the unrelayed count and never becomes ready). Gate 21 O2, O6 | L (V22: the relay and queue definers run only as psc_events through Core's own events pool; psc_app keeps the ledger definer only. A compromised psc_events credential or a database superuser can still mark, receive or alter queued events, identifiers only) |
| TM-64 | TB3 (Core↔PostgreSQL, operations) | I/E | The evidence provenance check (V24, gate 7) reads every tenant's evidence metadata: its credential, or a definer that inherits its read, discloses metadata across tenants | L | M | A NOLOGIN reader owns the one read-only definer and holds column-level SELECT only (no object key or file name), under SELECT-only policies of its own; the verifier login may only execute it; the definer returns an allow-listed provenance copy with wrong-typed values replaced by a marker; `psc_owner` is the reader's only member, without inheritance (V24 refuses to run otherwise); the report lists identifiers and counts only; SchemaGuardTest and the gate test pin roles, columns, result shape and the absence of owner reads | L (a stolen `psc_provenance_verifier` credential discloses metadata of all tenants: pipeline versions, hashes, classification, user and assessment ids; it never reaches content, keys or file names) |
| TM-65 | TB2 (stage queues) | T | Forged or altered stage messages: unscanned content passed off under a clean scan's hash, an original left undeleted, or uploads made to fail; with an overwritten quarantine object also a wrong uploader in the provenance (replaced before the scan) or another content type for the parser | L | H | Core compares the original's hash that the parser and the DLP stage report with the scanned one, and the DLP input with the parser's output (ADR-0010 amendments 6 and 7); keys are bound to the upload's prefix. queue policies with one sender and one receiver per queue, everyone else denied (`infrastructure/policies/sqs`, ADR-0010 amendment 8; not applied to AWS yet); the consumer accepts only the exact fields, keys of one upload and events of its own bucket (amendment 11). A compromised sender stays TM-07 | M until the policies are proven in the dev account, then L |
| TM-66 | TB8, TB3 (Core↔PostgreSQL) | T/I/R | Misuse of a database login leaves too little trace: the database log holds no refused statement (it would hold customer values), `psc_master` can change its own log settings, and the log very probably does not say to whom it gave a role. Whoever has its password can become every user | L | H | Only pods with the client security group reach a database; connections are logged with user and address; row-level security and grants; Merkle batches (TM-24); only `psc-audit-batcher` may log in through AWS (ADR-0014 amendment 3, not attached yet). CloudTrail does not record these logins; the connection log does, and refused ones appear in the log `iam-db-auth-error` and in RDS metrics, without an alarm yet. The setup job logs what `psc_owner` and `psc_master` change, without text; only its role may read the master password, and each reading raises C-16 (ADR-0024 rev 6, ADR-0014 amendment 4; not on AWS yet). **Open:** alarms on unexpected connections (C-08); the proof in the dev account that these log settings work | M until the conditions are met, then L |
| TM-67 | TB1 (Core), TB4 (evidence store) | I | A person reads evidence outside their company or product, an original, or a file that was exchanged; markup in a file runs in the reader's browser | L | H | Tenant and product from the session, 404 outside; roles without administrators and contributors; Core reads cleaned files only, no path outside their folder and no links; checksum before anything is shown; plain text in the portal under a strict CSP; every opening audited (ADR-0010 amendment 18) | L; DLP misses become visible to these roles |
| TM-68 | TB1 (Core) | T/R | False compliance through recorded answers: about own or old evidence, contradicting ones, ones recorded unnoticed after the judgement, or accepted by whoever recorded them | M | VH | The pack's rule decides; age, contradiction, trust, citation and way of checking are compared; contributor may not record and recorder may not accept, the first also in the database; answers never change; new ones reopen the requirement under the same lock; critical requirements need a verification (ADR-0025 amendment 2) | M; two people of one company can agree on a wrong answer |

## 4. AI and agentic threats

| ID | Threat | L | I | Mitigations | Residual |
|---|---|---|---|---|---|
| TM-29 | **Direct prompt injection** in chat to change instructions or exfiltrate | H | M | Evidence never in system role; input guardrails; structured outputs; tools need OBO scope; output DLP (D15) | M |
| TM-30 | **Indirect prompt injection** in uploaded evidence or scan results to alter conclusions | H | H | AI only proposes; transition service + guards G1–G13; sufficiency rules with trust levels; human acceptance for Satisfied (ADR-0025) | **M** (residual influence on wording and prioritisation) |
| TM-31 | Injection triggers tool misuse (collect from other connections, submit tests) | M | VH | Tools take ids only; Core checks token scope; `submit_security_test` requires human authorization records; no shell/URL/ARN parameters. `request_collection` is not offered: only people and schedules start a collection (M6) | L |
| TM-32 | Hallucinated requirements, citations or evidence | H | H | Deterministic enumeration; citation validator (G6); catalogue as citation basis; draft documents are T0 | L |
| TM-33 | Model-agreement mistaken for verification | M | H | Verification graph separate, deterministic re-checks, human escalation (FR-VER-02) | L |
| TM-34 | Knowledge poisoning of authoritative store | L | H | Authoritative documents registered with hash and approval; tenant content in separate store; retrieval filters by repository | L |
| TM-35 | Cross-tenant leakage through retrieval or embeddings | M | VH | Core retrieval with tenant + ABAC predicates; tenant-partitioned vectors; leakage suite (NFR-AIQ-11). Built (M5): company and products inside the SQL, RLS on every partition, no count of hidden results, only current evidence, search words neither logged nor audited; no embeddings yet | L |
| TM-36 | Excessive agency / runaway loops consuming budget | M | M | Step, tool-call and token caps; budgets; fair share (LLD §5.1, ADR-0026) | L |
| TM-37 | Unsafe output (certification claims, misleading labels) | M | H | Output guardrails; restricted vocabulary (G13); mandatory report labels | L |
| TM-38 | Model/prompt regression silently lowers accuracy | M | H | Pinned model and prompt versions; regression gates on change (NFR-AIQ-12) | L |

### 4.1 Additional threats (security review)

| ID | Threat | L | I | Mitigations | Residual |
|---|---|---|---|---|---|
| TM-46 | Denial-of-wallet via chat, run fan-out and trial tenants | H | M | Per-tenant budgets, fair share, per-run tool limits, chat rate limits, trial quotas (ADR-0026). Built (M5): limits per company for AI cost, AI runs, evidence, open assessments and requests, counted under a lock | L |
| TM-47 | SSE connection exhaustion | M | M | Single-use stream tickets; per-user stream cap; idle timeouts; WAF rate rules (ADR-0028) | L |
| TM-48 | Step-up enrolment or account-recovery takeover (incl. MFA reset by support) | M | H | Enrolment needs existing credential or tenant-admin-approved recovery with out-of-band check and 24 h cool-down; support cannot reset (ADR-0028) | L |
| TM-49 | Phishing through platform email or notifications with tenant- or AI-controlled text | M | M | Templates without free text links; AI text rendered as plain text; review reasons marked untrusted (ADR-0029). Built (M5): one link, to the configured portal address; the company's name on one line and only after DLP; security emails cannot be switched off | L |
| TM-50 | Malicious or defective pack content (CEL cost, template injection, workflow extensions) | L | H | Two approvers; CEL cost limits; report templates only choose sections and titles; declarative extensions only; executable extensions disabled | L |
| TM-51 | Operator workstation or workforce IdP compromise → intrusive approval, assessor verification, pack install | M | VH | Workforce IdP with hardware-backed MFA; transaction-bound step-up; two-person rules on these actions; admin listener with IP rules; IdP groups alone never make an operator able to act: new operators and first-key re-enrolments stay pending until a different active platform_admin approves (one-time IaC bootstrap only), so an IdP compromise cannot create a second approver (ADR-0034 amendment 1, review 1.3c H1); pack writes only through gated definer functions and every pack version re-verified against its signature before use, so stolen database credentials cannot bring unsigned content into use; Core holds no owner credential (ADR-0034 amendment 2, ADR-0033 amendment 2) | L |
| TM-52 | Compromised testing account forges results to create false compliance | L | H | Results only under the job's prefix; full ingestion pipeline; T3 trust cap; platform results cannot alone satisfy critical requirements (ADR-0012 rev 3) | L |
| TM-53 | Platform compromise as a pivot into every customer AWS account | L | VH | Per-cell assumer roles; per-job short-lived sessions with SourceIdentity; AssumeRole anomaly alarms; collectors hold no standing credentials (ADR-0023 rev 2); administrators of an account cannot remove or reconfigure detection; `psc-iac-deployer` can reconfigure it (ADR-0014 amendment 1, not attached yet) | M |
| TM-54 | Cross-tenant timing side channels (prompt-cache latency, existence oracles) | L | M | 404 outside scope; no cross-tenant prompt caching (cache keys include tenant content only within a tenant); constant-shape errors | L |
| TM-55 | Insider edits to business tables outside the audit chain | L | H | Status history, approvals and report digests hashed into audit leaves; pgaudit on owner sessions (ADR-0017 rev 3). Phase 1 coverage (ADR-0017 amendment 1): approvals through their audit events; report digests once reports exist; `review_task` and `scope_decision` rows not yet covered. | L |
| TM-56 | Destruction or disabling of tenant KMS keys | L | VH | SCP guard, and a second SCP that keeps administrators from changing or taking the roles it excepts (ADR-0030 amendment 1; neither attached yet); two-person offboarding role; CloudTrail alarms (ADR-0030) | L |
| TM-57 | Model-output rendering exfiltration (markdown images, links, DOCX fields, Mermaid labels) | H | H | Typed sinks with sanitisation; no images or auto-fetch; strict CSP and Trusted Types; DOCX/PDF stripped of external refs (ADR-0029) | L |
| TM-58 | Token confusion between OBO, session and workforce tokens | M | H | Separate keys, `aud`/`typ` per listener, certificate binding for OBO (ADR-0028) | L |
| TM-59 | A customer IdP (malicious, compromised, or allowing self-edited email) asserts another organisation's verified email to claim that address's guest invitations in other tenants | M | H | Guest invitations usable only when the email domain is platform-verified for the guest's own IdP (`identity_provider.verified_domains`), the granting admin is still an active tenant-wide administrator, and acceptance needs WebAuthn step-up; no automatic email linking (ADR-0032 rev 1) | L |

### 4.2 With a real model (milestone M4)

| ID | Threat | L | I | Mitigations | Residual |
|---|---|---|---|---|---|
| TM-71 | Data of a customer leaves through the provider's API | M | H | Refused outside `local`/`test`; synthetic data only, said on every page; a restricted view of evidence without names and ids; DLP before every call; test of the outgoing requests (ADR-0004 amendment 2) | L (M if somebody enters real data locally) |
| TM-72 | Stolen provider key, or a bug, spends money | M | M | Key file readable by its owner only; $50 counter that reserves the worst case; the limit in the owner's own provider account | L |
| TM-73 | Invented or altered quote makes a wrong conclusion believable | H | H | Quotes looked up twice, in the AI service and in Core, as whole words of a minimum length; a conclusion without one is refused, and so is one about evidence that was replaced since; a person sees the passage beside the suggestion; suggestions have no effect | M (a real passage can still be misread) |
| TM-74 | People accept suggestions without reading | M | H | Nothing is filled in before "Take over"; the assessor confirms how it was checked; the run's initiator cannot accept; no "accept all" | M |
| TM-75 | Words in the chat or in evidence make the AI record a false fact, and with it change scope or applicability | H | H | Only the pack's questions can be answered; words looked up in the source by the AI service and Core; label set by Core and enforced by the database; rules use confirmed facts only; Core calculates the result itself and refuses another; exclusions need a second person who recorded none of the facts, and are checked against the facts again at approval, at the next steps and at completion (ADR-0018 amendment 5) | M (a person can confirm something false) |
| TM-76 | Card data or secrets typed into the chat are stored or sent to the provider | H | H | All DLP rules before storage and again before the model call; the text is encrypted and never in a log, a checkpoint or a stored response; hint at the field | M (wording no pattern knows) |
| TM-77 | Evidence accepted for one standard makes a requirement of another look fulfilled, or a wrong control library connects what does not belong together (M9) | M | H | An offer counts for nothing; an assessor who neither offered nor contributed the evidence confirms scope, age, method and coverage; the database refuses the mapping without that; own questions and rules for each standard; library only with two approvers who are not its author or the operator, complete once installed; an offer is checked again against the library in use; withdrawn evidence and its answers no longer count and conclusions made on it are open again; no combined score | M (a wrong confirmation; library not signed before M8) |
| TM-78 | A result is outdated and nobody notices, or a hint changes a result (M9) | M | M | Daily look for four causes, each told once with its requirements; hints write no status; a person starts a new version, closed versions never change | M (after completion a connection is no longer read) |

## 5. Compliance-integrity threats

| ID | Threat | L | I | Mitigations | Residual |
|---|---|---|---|---|---|
| TM-39 | False "Satisfied" reaches an issued report | M | VH | Guards G1–G5; trust levels; critical verification; per-requirement human acceptance; NFR-AIQ-02 threshold | **M** (depends on reviewer diligence and pack quality) |
| TM-40 | Requirement silently omitted | L | VH | Deterministic enumeration; coverage blocks completion (G12) | L |
| TM-41 | Historical assessment altered by pack update | L | H | Pinning; human-approved migration only; advisories (ADR-0025) | L |
| TM-42 | Defective pack rule spreads across tenants | M | H | Two qualified approvers; regression harness; advisory state blocks completions | M |
| TM-43 | Missing evidence treated as failure or as N/A | M | H | Guard G8 | L |
| TM-44 | Self-approval or conflicted assessor sign-off | M | H | SoD; independence declarations; assessor verification (FR-IAM-05, FR-ASR-03) | L |
| TM-45 | Licensed standard text leaked beyond licence | M | M | Licensing mode in manifest; catalogue schema forbids text when not licensed; licensed files git-ignored | L |
| TM-70 | A report says more than the results do, or is changed or passed on under a better label (M3) | M | H | A result nobody accepted is shown as waiting; label and statement on every page; restricted words refused over the whole report; content fixed by the database, checksum in the audit trail and compared before each download; approval by somebody who neither created it nor asked for it, with a passkey, and the database sets the label only with that decision; text checked as people see it; limits per assessment; every download audited | L (a downloaded file can be edited outside the platform; compare it with a new download. Signed files: M9) |
| TM-69 | A gap reported as fixed without a real fix: old or unrelated proof, or accepted by whoever fixed it (M3) | M | H | Proof received after the measure opened, answers meet the pack's rules, date checked; everybody involved excluded in Core and in the database; history insert only; judged again afterwards (ADR-0025 amendment 3) | L |

## 6. Abuse cases

| ID | Abuse case | Mitigations | Residual |
|---|---|---|---|
| AB-01 | Tenant uses the platform to scan a third party ("attack-as-a-service") | Target authority model: hostname proofs authorize only L7 tests to that Host/SNI; IP targets need AWS-linked ownership or RDAP + letter + platform review; shared-edge deny list; re-verification at execution (ADR-0022 rev 2) | L |
| AB-02 | Tenant uploads real cardholder data "for analysis" | Client warnings; DLP rejects; no override (C-06) | L |
| AB-03 | Partner/reseller harvests data across managed tenants | One active tenant per token; memberships time-limited and scoped; audit | L |
| AB-04 | Assessor exports evidence beyond assignment | Scoped export body (version, requirements, recipient, purpose); step-up; rate limit; tenant-admin notification; per-recipient watermark; ≤ 5 min download URLs (OpenAPI createSignedExport/getExport) | L |
| AB-05 | Trial accounts used for free scanning at scale | Entitlements, testing credits, quotas; ownership proofs still required | L |

## 7. Top residual risks

| Rank | Risk | Why residual remains | Further action |
|---|---|---|---|
| 1 | TM-08 DLP false negatives | Pattern detection cannot be perfect (e.g. PIN blocks resemble random data) | Grow seeded corpus; monitoring; incident runbook; consider ML classifiers after evaluation |
| 2 | TM-39 False "Satisfied" in reports | Final defence is human acceptance quality | Reviewer training; sampling audits; NFR-AIQ-02 tracking per pack |
| 3 | TM-30 Indirect injection influence | Models can still be steered in non-status outputs | Injection suite expansion; output review for narrative sections |
| 4 | TM-42 Defective pack rules | Expert error | Regression datasets; advisory process; post-release monitoring |
| 5 | TM-14 Model availability | Dependency on one provider at launch (C-01) | Approved second provider only after an approval ADR |

## 8. Assumptions and exclusions

- AWS shared-responsibility controls (physical, hypervisor) are relied upon.
- Customer IdP security is the customer's responsibility. A customer IdP compromise is limited to that tenant; an assessor or partner firm's IdP could reach the tenants where its users hold memberships, which is limited by platform WebAuthn on tenant entry, per-tenant approval and re-attestation (ADR-0009 rev 3).
- Customer-side software does not exist in the initial product (C-03).
- Physical security evaluation is out of scope for automated testing (A-10).
- This model must be revisited at each phase gate and after any ADR change.

## 9. Traceability to requirements-review risks

| R-xx (REQUIREMENTS_REVIEW §6) | Threats |
|---|---|
| R-01 Platform in PCI scope | TM-08, TM-09, TM-16, TM-19 (and ADR-0027 assessment) |
| R-02 Confused deputy | TM-16 |
| R-03 Harmful testing | TM-18, TM-21, AB-01 |
| R-04 Indirect injection | TM-29, TM-30, TM-31 |
| R-05 False compliance | TM-39, TM-40, TM-43 |
| R-06 DLP miss | TM-08, TM-09 |
| R-07 Cross-tenant leakage | TM-03, TM-11, TM-22, TM-35 |
| R-08 Standards licensing | TM-45 |
| R-09 Scanner licensing | (licensing register; not a security threat) |
| R-10 Model data handling | TM-13 |
| R-11 Assessor independence | TM-44 |
| R-12 Expertise dependency | TM-42 |
| R-13 Over-claiming | TM-37 |
| R-14 Supply chain | TM-25 |
