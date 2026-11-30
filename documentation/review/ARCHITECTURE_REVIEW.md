# Architecture Review — HLD v0.1, ADR-0001…0020, D01–D26

| Field | Value |
|---|---|
| Date | 2026-11-30 |
| Method | Independent review by a separate agent (not anchored on the author's reasoning), reading CLAUDE.md, master v1.2, review decisions, FRS, NFRS, HLD, ADRs and diagrams. Cited lines were then spot-checked by the author against the files. |
| Result | 37 open findings (2 Critical, 13 High, 18 Medium, 4 Low). AR-36 was already resolved (TECHNOLOGY_EVALUATION §7) and is closed. No files were changed by the review. |
| Status | **Resolved in design (2026-11-30)** — all 37 findings addressed in HLD v0.2, ADR rev 2 / ADR-0021…0027, FRS v0.2, NFRS v0.2 and diagrams rev 2 (see Resolution below). Resolutions are Proposed and still need Checkpoint B approval. |

Severity: **Critical** = could break tenant isolation or testing safety by design; **High** = security/correctness gap that must be fixed before the LLD; **Medium** = fix in the LLD or the next revision; **Low** = consistency.

## Critical

| ID | Finding | Where | Recommended fix |
|---|---|---|---|
| AR-01 | AI service queries PostgreSQL directly and sets its own tenant context, so RLS is not an independent control on retrieval or checkpoints | D04 l.28, ADR-0005, ADR-0008, ADR-0003 | Move retrieval behind a Core/retrieval API that sets tenant context from the OBO token, or bind DB access to a Core-issued credential. FORCE RLS, fail closed when unset, SELECT-only role, tenant-keyed checkpoint encryption |
| AR-02 | Worker "revalidates authorization" by calling the core-account service, contradicting "only inbound path is the queue"; no status/cancel channel designed | D11 l.24, ADR-0012, HLD §8 | Offline revalidation with a KMS-signed authorization token; revocation list pushed into the testing account; status via cross-account queue |

## High

| ID | Finding | Where | Recommended fix |
|---|---|---|---|
| AR-03 | Worker results bypass quarantine/sandbox/DLP and land directly in the trusted evidence store; worker needs every tenant CMK | ADR-0012, D20, D16, D04 | Workers write to a results quarantine with no CMK grants; Core ingestion pipeline promotes results |
| AR-04 | DLP sits in the same zone as the parser, so a parser exploit controls the DLP verdict; sandbox has cross-tenant read/decrypt; sandbox may share the core EKS cluster | D20, ADR-0010, D05 | DLP as a separate stage and sole writer; per-object credentials; microVM isolation (Fargate/Firecracker/gVisor); separate quarantine and evidence buckets |
| AR-05 | Versioning, backup and replication can retain "deleted" prohibited data; presigned PUT cannot enforce size limits | ADR-0010, HLD §7, D05 | Unversioned quarantine excluded from backup/replication with 24 h expiry; presigned POST with size policy; record hash and reason of rejected originals |
| AR-06 | Crypto-shred and deletion attestation are not true for DB rows, embeddings, FTS, checkpoints, traces or snapshots | ADR-0008, FR-TEN-05, NFR-PRV-04, ADR-0003, ADR-0013 | Encrypt tenant content columns per tenant, or restate the claim with snapshot-ageing windows; per-tenant encryption of checkpoints and the trace store |
| AR-07 | Regional KMS, Cognito and RDS make cross-region DR as written unachievable | HLD §7, NFR-AVL-03/04, ADR-0008, ADR-0009 | Multi-region tenant keys or re-encryption on copy; identity DR approach; separate region-loss RPO; DR drill as Phase 1 exit |
| AR-08 | Federated identity not bound to tenant server-side; Cognito cannot enforce MFA for federated users or step-up; multi-tenant principals (assessors, partners, support) undefined; operators share the customer identity plane | ADR-0009, FR-IAM-01, D16 | IdP→tenant mapping in Core; no email auto-linking; amr/acr or platform WebAuthn for privileged actions; membership table + tenant switch; separate workforce IdP for operators |
| AR-09 | Compliance guardrail drawn as advisory to the agent, not enforced on Core's write path | D12 l.21–23, D15 | Core state-transition service runs guardrails in the same transaction as every status write; AI only proposes; redraw D12/D15 |
| AR-10 | How target ownership/testing authority is verified is undefined | D11, FR-TEST-04, ADR-0012 | Define proof methods per target type (DNS/HTTP challenge, AWS account linkage, signed letter), re-verification at execution, third-party infrastructure handling |
| AR-11 | Network Firewall/DNS Firewall are per VPC, so a "per-job allowlist" leaks across concurrent tenants in the shared Phase 4a VPC; tools resolve DNS themselves | ADR-0012, D17 | Per-task security groups with pinned IPs; optional per-job egress proxy; firewall as outer control; kill switch revokes SG first |
| AR-12 | Connector credentials storage undesigned; collectors calling customer URLs from the core VPC are an SSRF path; on-prem collection conflicts with network rule | HLD §5/§10, D02, D20 | Per-connection Secrets Manager secrets under tenant CMK; collectors behind an SSRF-safe egress proxy in a separate subnet/account; define on-prem route; sandbox report rendering |
| AR-13 | Retrieval filters by tenant only, not by organisation/product/environment/assessment (ABAC) | ADR-0005, FR-KNOW-03, FR-IAM-03 | Carry OBO ABAC scope into server-side retrieval predicates; intra-tenant isolation tests |
| AR-14 | No path for defects in a published pack version used by pinned assessments; D21 routes standard updates into automatic reassessment | D07, D21, FR-KNOW-05/07 | Pack defect advisory state; human-approved migration only; D21 produces impact report + migration proposal |
| AR-15 | FR-REV-03 "expired approval reverts to pending" can mutate approved history | FRS l.254 | Separate expiry of pending requests, validity windows of forward authorizations, and immutable granted approvals |

## Medium

| ID | Finding | Where | Recommended fix |
|---|---|---|---|
| AR-16 | Bar for AI "Satisfied" under-specified; 1% false-compliance target allows several false results per assessment; "critical" undefined | FR-VER-01, NFR-AIQ-02, FR-PROV-02, D06 | Minimum trust level and procedure types per sufficiency rule; declaration/AI-only → Insufficient; define critical in pack schema; per-requirement human acceptance before Satisfied is reported; revisit threshold with reviewers |
| AR-17 | Rule results depend on unpinned CEL extension functions and fact resolver | ADR-0007, D14, D22 | Version and pin both per assessment; log in evaluations; regression on change |
| AR-18 | D06 deviates from mandatory P05-S26 beyond ADR-0020: no "testing required?" decision, validation proceeds before test results, REM/REP order swapped, HLD interrupts missing, lifecycle owner unstated | D06, HLD §4.2 | Redraw to P05-S26 + D-2; pending-test state; gate planning on N/A approval; Core owns lifecycle; record any remaining deviation |
| AR-19 | OBO lifecycle undefined for event-driven and resumed runs; tokens could land in checkpoints; "IRSA-backed mTLS" is not a real mechanism | ADR-0018, D04 | Only Core starts/resumes runs with a fresh OBO; never persist tokens; define system-principal scopes; choose a real mTLS/workload-token mechanism |
| AR-20 | Single core EKS cluster without segmentation or egress control; "portal-api" is not one of the six units | D05, ADR-0004 | Node groups per unit, default-deny NetworkPolicy, security groups for pods, egress proxy; remove portal-api |
| AR-21 | No mechanism for per-tenant rate limits, quotas, budgets or fair sharing of Bedrock quota and queues; "cache" referenced but none designed | ADR-0011, ADR-0004, NFR-SCL-04/05, D16 | Shared counter store (ADR), per-tenant semaphores, fair queueing, Bedrock quota planning; name or remove the cache |
| AR-22 | "Same DLP recognisers" across Python, Java and the Go ADOT collector is infeasible as written; recogniser list misses passwords, generic secrets, ISO 8583/EMV payloads, OCR content | ADR-0010, ADR-0013, FR-ING-04 | One DLP service or one versioned rule set compiled per runtime; add missing detectors and OCR; pin recogniser version in provenance |
| AR-23 | Checkpoints will hold chat/message content, contradicting "IDs not content" | ADR-0003, ADR-0013 | Messages stored in Core; references in checkpoints; encrypted serializer |
| AR-24 | pgvector HNSW + tenant filter loses recall for small tenants | ADR-0005 | Tenant-partitioned embedding tables or pgvector ≥ 0.8 iterative scans; per-tenant recall measurement |
| AR-25 | Persistent EC2 pool and server-type scanners (Nessus, Greenbone, Burp Enterprise) break per-job isolation; Fargate task-role endpoint can't be firewalled; scan credentials undesigned | ADR-0012, D05 | Per-job ephemeral EC2 with IMDSv2 hop limit 1; per-tenant scanner instances or managed APIs; credentials only in adapter sidecar; per-job target credentials from Secrets Manager |
| AR-26 | Same user can supply authorization and approve tests, including intrusive ones | D11, HLD §6 | Second principal (customer signatory; platform approver for intrusive) enforced by SoD |
| AR-27 | Test catalogue/registry live in a unit arriving in Phase 4a, but test planning ships in Phase 2 | HLD §4.1, D03, FRS | Host catalogue/registry data in Core, or move FR-TEST-01/02 to Phase 2 |
| AR-28 | Audit chain vs tenant deletion conflict; per-tenant chain is a write bottleneck; 1 h unanchored window; no platform-level chain | ADR-0017, NFR-SEC-07, NFR-PRV-04 | Define audit retention on deletion; sharded/Merkle chaining; faster anchoring; platform chain; governance mode in non-prod |
| AR-29 | Gates and platform PCI/TPSP scope tied to GA, but pilots with real customers come earlier | NFR-SEC-01/09, PRD §8 | Re-key gates to "before processing real customer data"; TPSP scope assessment before first pilot; platform log retention per PCI DSS Req 10; responsibility matrix |
| AR-30 | Residency modelled as an attribute but there is one regional stack; Claude on Bedrock may need cross-region inference profiles | FR-TEN-02, HLD §7, ADR-0004 | Regional cells + global tenant directory; model policy as allowed geography; B-03 as HLD sign-off precondition |
| AR-31 | One Jenkins role could sign both images and packs; two-person control not technically enforced | ADR-0015, D23 | Separate keys/roles; pack signing service requiring two recorded approvers; admission verifies signing identity |
| AR-32 | D20 omits real flows (AI→DB, checkpoint DB, trace store, collectors with tokens, email, support access, CI deploy, chat streaming) and misattributes STS collection to Core | D20, D04, D10 | Add flows and controls; make D04/D10/D20 consistent |
| AR-33 | Testing-account fixed costs (firewall endpoints, NAT, EIPs, EC2 pool) contradict "scale to zero" | NFR-COST-02, D05 | Restate NFR; cheaper non-prod network; cost at Step 7 |

## Low

| ID | Finding | Where | Recommended fix |
|---|---|---|---|
| AR-34 | Common Control Library missing from D02/D03/HLD (present in master P03-S09) | D02, D03, HLD §4.1 | Add `common-controls` module; source open (B-06) |
| AR-35 | FR-IAM-06 (external assessor access) is Phase 2, but external assessors arrive in Phase 5 | FRS | Set to Phase 5 or clarify internal-only in Phase 2 |
| AR-37 | Docling, Presidio, ClamAV adopted without the evaluation CLAUDE.md §3 requires; ClamAV signature updates in a no-egress sandbox | ADR-0005, ADR-0010 | Mark "pending evaluation" with criteria; design signature mirroring |
| AR-38 | Verification described three different ways | HLD §4.1/§4.2, D12 | Use a separate verification graph with its own prompts and no shared state |
| ~~AR-36~~ | ~~Old ADR names in TECHNOLOGY_EVALUATION~~ | — | **Closed**: mapping already in TECHNOLOGY_EVALUATION §7 |

## Open questions raised by the review

1. Under the PCI licence fallback (IDs + own paraphrase, B-01), what does the citation validator resolve against, and what text does the LLM assess evidence against?
2. Is the Evidence Collection Service Java or Python? (Affects AR-22.)
3. Who is the authorized signatory for testing authorization, and how is their identity verified? (M-03, B-05)
4. Outbox relay: single active instance or partitioned? Failover and FIFO ordering behaviour.
5. Which PAN truncation formats are permitted (first 6/last 4 vs first 8/last 4)? Needs the licensed source (B-01).
6. Source of expert assessment examples and evaluation datasets; consent and de-identification if any derive from tenant data.
7. Aurora Global Database vs RDS — changes the DR answer (AR-07); cost envelope?

## Strengths noted by the reviewer

- Tenant context only from authenticated principals and OBO tokens; LLM-supplied tenant ids and role ARNs rejected.
- DLP before persistence, no PAN override, sandboxed parsing.
- Deterministic enumeration and coverage separate from RAG; completion blocked on gaps.
- Separate testing account, Blocked-not-passed, per-tenant VPCs, measurable kill switch.
- Deviations recorded with §72 fields; numeric NFR proposals with measurement methods; honest Proposed/open status.

## Resolution (2026-11-30)

All diagrams re-rendered (26/26 with mermaid 10.9.1); all FR/NFR/ADR/section references resolve.

| Finding | Resolution | Where |
|---|---|---|
| AR-01 | AI service has no tenant-data credentials; retrieval moved to Core; FORCE RLS fail-closed; tenant-encrypted checkpoints | ADR-0003, ADR-0005, ADR-0008, ADR-0021; D04, D16; FR-KNOW-03, FR-AI-10 |
| AR-02 | KMS-signed jobs verified offline; control and status queues; no network route either way | ADR-0012; D04, D11, D17; FR-TEST-06, FR-TEST-16 |
| AR-03 | Results to testing-account results quarantine, ingested through full pipeline; no tenant-CMK grants to workers | ADR-0010, ADR-0012; D04, D20; FR-TEST-11 |
| AR-04 | Separate stages: microVM parser without role, independent DLP service as sole writer; separate buckets | ADR-0010; D05, D20 |
| AR-05 | Unversioned 24 h quarantine excluded from backup/replication; presigned POST with size policy; hash+reason only for rejects | ADR-0010; FR-ING-09; NFR-AVL-05/09 |
| AR-06 | Honest deletion: logical delete + key crypto-shred + 35-day backup expiry stated in attestation; encrypted non-search columns, checkpoints, trace store | ADR-0008, ADR-0013, ADR-0024; FR-TEN-05; NFR-PRV-04 |
| AR-07 | Multi-region tenant keys; identity DR; separate AZ vs region RTO/RPO; DR drill as Phase 1 exit | ADR-0024; NFR-AVL-03/04; PRD §8 |
| AR-08 | IdP→tenant mapping in Core; no email linking; membership model + active tenant; WebAuthn step-up; workforce IdP for operators | ADR-0009, ADR-0011; D16; FR-IAM-01/08/09 |
| AR-09 | Core transition service runs guardrails in-transaction; AI only proposes | ADR-0025; D12, D15; FR-GRD-06 |
| AR-10 | Ownership proof per target type, expiry, re-verification | ADR-0022; FR-TEST-14 |
| AR-11 | Per-task security groups, per-job egress proxy, firewall as outer control; SG swap in kill switch | ADR-0012; D17; FR-TEST-07/08; NFR-PERF-09 |
| AR-12 | Per-connection secrets under tenant key; SSRF-safe egress tier; on-prem via exports; sandboxed rendering; deviation D-9/D-10 | ADR-0023, ADR-0020; D20; FR-COL-08/09, FR-REP-07 |
| AR-13 | ABAC scope enforced in Core retrieval; intra-tenant isolation tests | ADR-0005; D16; FR-KNOW-03; NFR-SEC-01 |
| AR-14 | Pack Advisory/Withdrawn states; human-approved migration only; updates produce migration proposals | ADR-0025; D07, D21; FR-PACK-10/11 |
| AR-15 | Three approval kinds; granted approvals immutable | ADR-0025; FR-REV-03 |
| AR-16 | Minimum trust level and procedure types per sufficiency rule; critical tag; per-requirement human acceptance; threshold tightened and deferred to reviewers | ADR-0025; FR-VAL-06, FR-VER-01; NFR-AIQ-02 |
| AR-17 | Versioned, pinned rules runtime | ADR-0025; D07, D22; FR-RULE-06 |
| AR-18 | D06 redrawn to P05-S26 + D-2 + D-11; N/A handling; Core owns lifecycle | ADR-0025, ADR-0020; D06; HLD §4.2 |
| AR-19 | Only Core starts/resumes runs with fresh OBO; tokens never persisted; Private CA mTLS | ADR-0002, ADR-0003, ADR-0018; NFR-SEC-02 |
| AR-20 | Node group per unit, default-deny NetworkPolicy, SGs for pods, egress firewall; portal-api removed | ADR-0021; D05 |
| AR-21 | PostgreSQL counters, per-tenant semaphores, fair share of Bedrock quota, FIFO group = tenant; no cache at launch | ADR-0026, ADR-0004, ADR-0008; D16, D24; FR-TEN-04 |
| AR-22 | One versioned DLP service; extended recognisers incl. ISO 8583/EMV; OCR; log scrubbing generated from same rules | ADR-0010, ADR-0013; FR-ING-04 |
| AR-23 | Messages kept in Core; checkpoints hold references only, encrypted | ADR-0003 |
| AR-24 | Tenant-partitioned evidence vectors; iterative scans; per-tenant recall measurement | ADR-0005 |
| AR-25 | Ephemeral EC2 per job; no task/instance roles; per-tenant server scanners or customer-owned; per-job scan credentials | ADR-0012 |
| AR-26 | Two-person authorization + platform approver for intrusive | ADR-0022; D11; FR-TEST-15 |
| AR-27 | Catalogue and registry data in Core from Phase 2 | HLD §4.1; D03; FR-TEST-01/02; PRD F-26 |
| AR-28 | Merkle batches every 5 min; platform chain; break-glass migrations; audit metadata retention on deletion; governance mode in non-prod | ADR-0017; NFR-SEC-06/07 |
| AR-29 | Gates before any real customer data; TPSP scope before first pilot; responsibility matrix; security-log retention | ADR-0027, ADR-0013; NFR-SEC-01/09/12; PRD §8 |
| AR-30 | Regional cells + global tenant directory; geography-based model policy; B-03 as HLD sign-off precondition | ADR-0024, ADR-0004; D05; FR-TEN-02; NFR-PRV-01; HLD §12 |
| AR-31 | Separate image key and pack-signing service requiring two approvers; admission verifies signer | ADR-0015; D07, D23 |
| AR-32 | D20 redrawn with all flows; D04/D10/D20 consistent | D04, D10, D20 |
| AR-33 | NFR-COST-02 restated; single-AZ non-prod testing network | ADR-0012; NFR-COST-02 |
| AR-34 | `common-controls` module added | HLD §4.1; D02, D03 |
| AR-35 | FR-IAM-06 moved to Phase 5 | FRS |
| AR-37 | Docling, Presidio, ClamAV marked pending evaluation; signature mirror | ADR-0005, ADR-0010; HLD-O11 |
| AR-38 | Separate verification graph everywhere | ADR-0003; HLD §4; D06, D12; FR-VER-01 |

### Open questions — disposition

| # | Disposition |
|---|---|
| 1 Citation basis under licence fallback | Open → HLD-O8 (B-01, B-02) |
| 2 Evidence service language | **Decided: Python** (ADR-0010) |
| 3 Testing signatory identity | Partly decided (testing-signatory attribute + WebAuthn, ADR-0022); legal template still B-05 |
| 4 Outbox relay | **Decided**: advisory-lock leader per partition, at-least-once, idempotent consumers (ADR-0002) |
| 5 PAN truncation formats | Open → HLD-O9 (B-01) |
| 6 Evaluation dataset source | Proposed default: synthetic and expert-authored only → HLD-O10 (needs approval) |
| 7 Aurora vs RDS | Open → HLD-O7 (Step 7 cost) |
