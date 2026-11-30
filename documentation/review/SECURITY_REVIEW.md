# Independent Security Design Review — Step 6 documents

| Field | Value |
|---|---|
| Date | 2026-11-30 |
| Method | Independent reviewer (separate agent, not anchored on the author's reasoning). Scope: SECURITY_ARCHITECTURE, THREAT_MODEL, LLD, openapi-core.yaml, agent-tools.json, 15 security ADRs, 7 diagrams. Cited lines spot-checked by the author against the files (all checked claims confirmed). |
| Result | **27 open findings: 1 Critical, 8 High, 15 Medium, 3 Low.** Satisfies prerequisite P-1 (review performed); fixes not yet applied. |
| Earlier review | Most ARCHITECTURE_REVIEW fixes hold. Four do not fully hold: AR-06 (→ SR-15), AR-10 (→ SR-01), AR-11 (→ SR-02), AR-25 (→ SR-04). |
| Status | **Resolved in design (2026-11-30)** — all 27 findings addressed (see Resolution). Items marked *verify* remain to be confirmed against pinned AWS / LangGraph versions in Phase 1 prototypes. Resolutions are Proposed pending Checkpoint B. |

## Critical

| ID | Finding | Where | Recommended fix |
|---|---|---|---|
| SR-01 | Hostname ownership proof is unsound: a tenant proves a name it controls, points it at any victim IP, and the platform pins and scans the victim. Shared/recycled cloud edge IPs have the same problem; two-person approval is within the same tenant | ADR-0022 l.11–12; FR-TEST-14; AB-01 | Separate L7 hostname targets (HTTP(S) to that Host/SNI only) from IP targets (RDAP + signed letter + platform review, or AWS-linked EIP/ENI re-checked at signing and execution); deny IP-pinned tests on shared edges; `http_file` fetched per pinned IP without redirects; AB-01 residual → M until fixed |

## High

| ID | Finding | Where | Recommended fix |
|---|---|---|---|
| SR-02 | In-task egress proxy can be bypassed (shared network namespace on Fargate); SG allows targets directly; default SG egress rules not revoked; rate limits only in-task | ADR-0012 §5; LLD §9.2; D17 | Proxy outside the task (per-job proxy task or shared fleet keyed by job credential); task SG allows egress only to the proxy; worker manager revokes default rules (IPv4/IPv6) and reads back before `RunTask` |
| SR-03 | Kill switch: SG changes don't drop tracked connections; SG swap on Fargate ENI questionable (*verify*); presigned URLs can't be invalidated; depends on a healthy worker manager; tenant stop needs step-up; no per-job cancel / authorization revoke API | SECURITY_ARCHITECTURE l.43; ADR-0012 §6; `emergencyStopTenantTesting` | Stateless cut (NACL deny / Network Firewall drop) then `StopTask`; bucket-policy deny on job prefix + ≤ 5 min URLs; independent break-glass path (EventBridge → testing-account Lambda); stop without step-up; add cancel and revoke operations; drill with long-lived connections |
| SR-04 | Scan-credential delivery requires the testing account to read tenant secrets and decrypt tenant keys | ADR-0012 §9 vs §1, §7 | Core re-encrypts the credential per job (JWE to an ephemeral worker-manager key or a `jti`-bound testing-account key); no tenant-key or Secrets Manager access from the testing account |
| SR-05 | Collector secret isolation relies on session tags chosen by shared collector code; one collector principal trusted by every customer AWS account | ADR-0023 §1; FR-COL-08; TM-17 | Core assumes tenant/connection-scoped role and hands short-lived scoped credentials (or per-job task identity); KMS conditions on secret ARN + ViaService; per-cell assumer roles, `sts:SourceIdentity`, AssumeRole anomaly alarms; add "platform as pivot" threat |
| SR-06 | Step-up design incomplete: no challenge endpoint; header accepts a replayable "reference"; assertion not bound to action/object; enrolment and recovery undefined; header missing on acceptance, completion, export, connections and several admin operations; `amr` shortcut | OpenAPI l.1047 and listed operations; ADR-0009 | `POST /step-up/challenges` with single-use nonce bound to action + resource digest; drop "reference"; enrolment/recovery rules; declare step-up on all listed operations; platform WebAuthn regardless of `amr` for cross-tenant, testing, pack and export actions |
| SR-07 | Compromise of an assessor or partner firm's IdP reaches every tenant where its users are members | ADR-0009; THREAT_MODEL §8 | Platform WebAuthn for entering any non-home tenant; per-tenant re-approval and periodic re-attestation of external members; correct the threat-model assumption |
| SR-08 | Model-output exfiltration and unsafe rendering: markdown images/links, Mermaid labels, DOCX remote references; token streaming defeats output DLP; chat/narrative sinks not in any contract | D15; agent-tools.json; `streamChat`; ADR-0016 | Typed sinks (`post_assistant_message`, `ask_clarification`, `submit_report_narrative`) with Core-side DLP, G13 and sanitisation; segment-buffered streaming; plain/allowlisted markdown; strict CSP + Trusted Types; Mermaid strict; strip external refs from DOCX/PDF; add exfil-by-rendering cases to gate #15 |
| SR-09 | Session/token lifecycle not designed: no refresh/logout/revocation, lifetimes unspecified, ID token used as API credential, SPA bearer tokens exposed to XSS, SSE auth open, one signing key for platform and OBO tokens | `exchangeToken`; TM-01; LLD-O4 | BFF with PKCE + HttpOnly SameSite cookies + CSRF token (or DPoP); ≤ 10 min access tokens, rotating refresh with reuse detection, logout, `jti` denylist; single-use SSE tickets; separate keys or strict `aud`/`typ` for platform, OBO and workforce tokens |

## Medium

| ID | Finding | Where | Recommended fix |
|---|---|---|---|
| SR-10 | Agent write tools allow mass assignment (untyped facts/model objects can set labels and trust) and persistent self-injection via drafts; verification can target any subject | `save_customer_facts`, `propose_architecture_version`, `save_draft_document`, `propose_verification_result` | Strict schemas with server-assigned label/source/trust; exclude T0 drafts from retrieval; DLP on drafts; bind `subjectRef` to the run |
| SR-11 | Side-effect scopes and limits: AI has `testing:submit` and can cancel tests; unbounded collection requests; review-task spam; `complete_run` predicates undefined; caller-supplied embeddings; large search payloads; `get_requirement` not limited to pinned packs; idempotency-key scope undefined | INTERNAL_TOOL_CONTRACTS; agent-tools.json | Remove `testing:submit` and cancel from AI; bind connection/environment/pack to the assessment; per-run quotas; Core computes embeddings; byte caps; Core-defined exit predicates; provenance envelope on tool outputs |
| SR-12 | Self-approval through the AI: proposals made with an OBO token may not count as authored by the initiating user | ADR-0018; FR-IAM-05 | Attribute proposals to the initiating principal and to uploaders/collectors of cited evidence; enforce SoD at acceptance |
| SR-13 | OBO token may land in checkpoint metadata or writes (*verify* LangGraph); cross-run token mix-up in async code; token not bound to mTLS cert | ADR-0018; LLD §5 | Non-persisted side channel keyed by thread; thread-id header checked by Core; RFC 8705 certificate binding; scan metadata/writes tables |
| SR-14 | KMS key policies not designed; AI service can decrypt broadly; no guard against tenant-key deletion or disabling | SECURITY_ARCHITECTURE §3; ADR-0008 | Per-principal/purpose key policies with encryption-context and ViaService conditions (or Core-issued wrapped data keys); SCP denying key deletion/disable except a two-person offboarding role; alarms |
| SR-15 | Backup/DR/purge claims not achievable: DB snapshots use one key; crypto-shred doesn't touch DB backups; CRR needs versioning; key rotation doesn't purge | SECURITY_ARCHITECTURE l.49, l.92; ADR-0008; ADR-0024 | Correct the claims; runbook deletes all object versions in both regions; prohibited-data-in-backup register; consider shorter PITR or separate evidence DB; include in TPSP scope assessment |
| SR-16 | Audit gaps: late-committing rows never anchored; insider edits before anchor; anchor overwrite; verifier inside Core; deletion breaks Merkle leaves; business tables outside chain; CloudWatch logs mutable | ADR-0017; LLD §12 | Anchor to snapshot horizon / commit-ordered outbox; salted per-field commitments; conditional anchor writes; verifier in log-archive account; hash status history, approvals and report digests; pgaudit to Object Lock; SCP on log deletion |
| SR-17 | DLP stage performs OCR/extraction (untrusted binaries) and trusts the tenant named in messages | ADR-0010; LLD §8.1 | All binary extraction and OCR in the parser microVM; evidence API derives tenant from server-side upload/job record with one-time stage transitions |
| SR-18 | Test status/results integrity: forged completion or cross-job result keys; revocation-list staleness behaviour; replay cache durability; missing JWS claims | LLD §9; ADR-0012 | Accept results only under `results/<tenant>/<jobId>/`; trust level for platform scan results; signed, time-bounded revocation list with fail-closed; DynamoDB conditional `jti`; add image digest, authorization record/doc hash, plan digest, max runtime and requests |
| SR-19 | Checkpoint and business DBs on one RDS instance (SGs are per instance); NetworkPolicy + SG-for-pods interaction (*verify*) | ADR-0021; D05 | Separate checkpoint instance/cluster with its own SG; confirm enforcement in reachability gate |
| SR-20 | Export is the largest exfiltration path but has no body, scope, recipient, step-up or download operation; embedded verification key enables re-signing | `createSignedExport`; FR-PROV-05; AB-04 | Scoped body + step-up + rate limit + tenant-admin notification + per-recipient watermark; `kid` only, out-of-band key; ≤ 5 min download URLs; AB-04 → M until fixed |
| SR-21 | Admin API: arbitrary `bundleUri` fetched in trusted zone; single-operator assessor verification; listener separation not specified | `adminInstallPack`, `adminRecordAssessorVerification`; ADR-0011 | Fixed artifact bucket lookup by `{packId, version, sha256}`; two-person + step-up + out-of-band assessor confirmation; separate target groups/ports with issuer pinning |
| SR-22 | OpenAPI lacks authorization annotations; decisions not bound to object version; client-supplied authorization hash; owner ids not validated; 403/404 existence oracle; missing operations (memberships, signatory designation, support-access approval, revoke, logout, step-up challenge, audit read) | openapi-core.yaml | `x-authz` per operation driving generated tests; `If-Match`/digest on every decision; server-computed hashes over plan digest; 404 outside scope; add missing operations |
| SR-23 | SSRF deny list incomplete (IPv6 ULA/link-local/mapped/NAT64, CGNAT, benchmark ranges, AWS IPv6 IMDS and ECS endpoints, platform's own endpoints, alternative IP encodings); proofs and connection verification not routed through the proxy | ADR-0023; FR-COL-09 | Canonical dual-stack deny list shared by proxy and tests; route every platform-initiated fetch through the proxy; resolve once and connect by IP with SNI |
| SR-24 | LLM data sinks outside tenant controls: Bedrock invocation logging, tracing SDK env vars, trace-store access | ADR-0013; LLD §5.4 | SCP/Config rule on invocation logging; CI check + firewall deny for tracing SaaS; trace-store reads only via JIT tenant-approved support |

## Low

| ID | Finding | Where | Recommended fix |
|---|---|---|---|
| SR-25 | Fargate needs an execution role and ECR/Logs endpoints; presigned PUT is per object; task metadata endpoint answers without a task role; S3 gateway endpoint needs policy | ADR-0010; ADR-0012; LLD §9.2 | State execution-role scope; presigned POST with key prefix condition; endpoint policies limited to quarantine/results buckets |
| SR-26 | KMS asymmetric keys don't auto-rotate | SECURITY_ARCHITECTURE §3 | Manual rotation procedure with overlapping JWKS and pinned-key updates |
| SR-27 | Raw scanner-output storage vs DLP undefined; 1-year retention conflicts with 24 h results quarantine | NFR-PRV-03; ADR-0012 | Store raw results after DLP with redaction markers; prohibited items found by tests kept as hash + location only |

## Threat-model corrections required

- **Missing threats:** denial-of-wallet; SSE exhaustion; step-up enrolment / account-recovery takeover; phishing via notifications; malicious pack content (CEL cost, template injection, workflow extensions); operator workstation / workforce IdP compromise; compromised testing account forging results; platform as pivot into customer AWS accounts; timing side channels; insider edits outside the audit chain; tenant-key destruction; model-output rendering exfiltration; token confusion.
- **Residual ratings to raise:** AB-01, TM-17, TM-21, AB-04 → M; TM-01, TM-24, TM-12 depend on SR-09, SR-16, SR-13.
- **Mitigations named but not designed:** refresh rotation and anomaly alerts (TM-01); presigned URL invalidation (FR-TEST-08); out-of-task egress proxy (SR-02); input guardrail component (D15).

## Open questions raised

1. Can completion proceed while required tests are `blocked`, and can the AI propose `blocked`?
2. How are customer users invited and bound to memberships in the shared Cognito pool (writable attributes, email-change capture)?
3. Which DB role do platform-wide jobs use (batcher, advisories, provisioning)? Any BYPASSRLS role?
4. Who verifies third-party testing authorizations, and how?
5. OBO lifetime for 30-minute segments; re-minting?
6. Phase 4b: is the worker manager in the same VPC/account as tenant VPN termination?
7. Are T0 drafts and chat-derived facts indexed into evidence retrieval?

## Strengths noted

- AI service holds no tenant-data DB credentials; FORCE RLS fails closed.
- Guardrails run in the same transaction as status writes; AI proposes only.
- Untrusted-content pipeline with microVM parser and separate DLP writer; scanner results go through it.
- Testing account with no network route, offline-verified signed jobs, Blocked never counted as passed.
- Honest deletion attestation; gates before any real customer data.

## Resolution (2026-11-30)

Validation after the fixes: 31/31 Mermaid diagrams render; OpenAPI structure valid against OAS 3.1 (74 operations, 143 schema objects compiled strictly, 315 refs resolve, 0 tenant parameters, x-authz on every operation with step-up flags matching headers, CSRF on every state-changing cookie-authenticated operation); 88 tool schemas compile; all FR/NFR/ADR/section references resolve.

| Finding | Resolution | Where |
|---|---|---|
| SR-01 | Target authority model: hostname proofs authorize only L7 tests to that Host/SNI; IP targets need AWS-linked ownership or RDAP + letter + platform review; shared-edge deny list; per-IP `http_file` fetch without redirects | ADR-0022 rev 2; FR-TEST-14; D11; AB-01 |
| SR-02 | Per-job egress proxy **task** outside the worker's namespace; worker SG → proxy only; default SG rules revoked and read back | ADR-0012 rev 3 §6–7; LLD §9.2; D17; TM-21 |
| SR-03 | Stateless kill switch (firewall drop + NACL deny), bucket-policy deny, StopTask, break-glass Lambda; ≤ 5 min presigned POSTs; cancel/revoke/stop without step-up; new cancel and revoke operations | ADR-0012 §8; ADR-0022; OpenAPI `cancelTestJob`, `revokeTestAuthorization`, `emergencyStopTenantTesting`; FR-TEST-08, FR-TEST-17 |
| SR-04 | Scan credentials re-encrypted by Core as per-job JWE; no tenant-key or Secrets Manager access from the testing account | ADR-0012 §9; LLD §9.1; SECURITY_ARCHITECTURE §4 |
| SR-05 | Collectors receive short-lived per-job credentials from Core; per-cell assumer roles with `sts:SourceIdentity`; KMS conditions; new TM-53 | ADR-0023 rev 2; FR-COL-08; TM-17, TM-53 |
| SR-06 | Transaction-bound WebAuthn over single-use challenges; enrolment/recovery rules; step-up declared on 18 operations; no "reference" values | ADR-0028 §5–6; OpenAPI `createStepUpChallenge`, StepUpAssertion; FR-IAM-11 |
| SR-07 | Platform WebAuthn to enter non-home tenants; per-tenant approval and 90-day re-attestation of external members; invitation binding | ADR-0009 rev 3; THREAT_MODEL §8 |
| SR-08 | Typed output sinks with DLP/G13/sanitisation; segment-checked streaming; safe rendering, strict CSP, Trusted Types; DOCX/PDF external refs stripped | ADR-0029; tools `post_assistant_message`, `ask_clarification`, `submit_report_narrative`; FR-GRD-07; D15; TM-57 |
| SR-09 | BFF cookie sessions with CSRF; ≤ 10 min access tokens; rotating refresh with reuse detection; logout; separate token keys/audiences; SSE stream tickets | ADR-0028 §1–4; OpenAPI session operations; FR-IAM-10; TM-01, TM-47, TM-58 |
| SR-10 | Strict fact and architecture schemas with server-assigned labels/trust; drafts DLP-checked, excluded from retrieval, lineage recorded; verification subject bound to run | agent-tools.json; INTERNAL_TOOL_CONTRACTS |
| SR-11 | Submit/cancel not AI-callable; per-run tool limits; Core computes embeddings; response caps; pinned-pack binding; Core exit predicates; idempotency scope; untrusted output envelope | agent-tools.json; INTERNAL_TOOL_CONTRACTS; LLD §4 |
| SR-12 | AI proposals attributed to initiator and evidence uploaders/collectors; guard G15 | ADR-0018 rev 3; LLD §3.1 |
| SR-13 | OBO only in an in-memory map; thread-id header checked; certificate-bound; 15 min lifetime | ADR-0018 rev 3; LLD §5.1; TM-12 |
| SR-14 | Per-purpose key policies; AI gets Core-issued wrapped data keys; SCP destruction guard with two-person offboarding role | ADR-0030; SECURITY_ARCHITECTURE §3; TM-56 |
| SR-15 | Claims corrected: DB backups use cell keys and expire ≤ 35 days; all object versions purged in both regions; prohibited-data-in-backup register | ADR-0008 rev 3; ADR-0024 rev 2; SECURITY_ARCHITECTURE §6 |
| SR-16 | Snapshot-horizon batches; salted commitments; conditional anchors; verifier in log archive; status/approval/report digests in leaves; pgaudit; log-deletion SCP | ADR-0017 rev 3; LLD §12; TM-24, TM-55 |
| SR-17 | All binary handling incl. OCR in the parser microVM; tenant from server-side records; one-time stage transitions | ADR-0010 rev 3; LLD §8.1 |
| SR-18 | Results only under job prefix; T3 trust cap; signed revocation list failing closed; DynamoDB `jti`; extended JWS claims | ADR-0012 §2–4; LLD §9.1–9.3; TM-52 |
| SR-19 | Separate checkpoint DB instance and SG; no BYPASSRLS roles; NetworkPolicy/SG-for-pods check in reachability gate | ADR-0021 rev 2; D05 |
| SR-20 | Scoped export body, step-up, rate limit, notification, watermark, `kid`-only manifests, separate ≤ 5 min download | OpenAPI `createSignedExport`, `getExport`; AB-04 |
| SR-21 | Pack install by `{packId, version, sha256}` from fixed bucket; two-person assessor verification; admin listener separation | ADR-0023 §6; OpenAPI admin operations (x-authz sod); ADR-0011 |
| SR-22 | x-authz on all operations; 404 outside scope; If-Match on decisions; server-computed plan digest; owner validation; missing operations added (memberships, signatory designation, support-access decisions, audit read, logout, step-up challenge, revoke) | openapi-core.yaml; LLD §1 |
| SR-23 | Canonical dual-stack deny list with IP normalisation; every platform-initiated fetch through the proxy | ADR-0023 §3 |
| SR-24 | Bedrock invocation logging disabled by SCP/Config; tracing SaaS blocked; trace-store access only via JIT support | ADR-0013 rev 3; LLD §5.4 |
| SR-25 | Minimal execution role and endpoint policies; presigned POST with key-prefix condition | ADR-0012 §5 |
| SR-26 | Manual asymmetric key rotation with overlapping JWKS | ADR-0030 §3; SECURITY_ARCHITECTURE §3 |
| SR-27 | Raw results stored after DLP with redaction markers; prohibited items as hash + location | ADR-0010 rev 3; ADR-0012 §10; NFR-PRV-03 |

### Open questions — disposition

| # | Disposition |
|---|---|
| 1 Completion with blocked tests | **Decided:** allowed only with each blocked test listed as a limitation and no affected requirement Satisfied; testing status written only by Core (G14) |
| 2 Invitations in the shared Cognito pool | **Decided:** invitation bound to email and mapped IdP; app client cannot write security attributes; email changes re-verified and don't transfer invites (ADR-0009 rev 3) |
| 3 Platform-wide job roles | **Decided:** dedicated roles set tenant context per tenant; no BYPASSRLS (ADR-0021 rev 2) |
| 4 Third-party authorizations | **Decided:** verified by platform Testing Operations via an independently obtained contact (ADR-0022) |
| 5 OBO lifetime | **Decided:** 15 min, re-minted on resume or via `refresh_obo` (ADR-0018 rev 3) |
| 6 Phase 4b worker manager placement | **Decided:** management VPC separate from tenant VPN VPCs, no route (ADR-0012 §1) |
| 7 T0 drafts and chat facts in retrieval | **Decided:** T0 drafts excluded by default; chat-derived facts are facts, not indexed evidence (agent-tools.json) |

### Verify items — resolved (2026-11-30)

Checked against official AWS documentation and the LangGraph source; design updated accordingly.

| Item | Verified behaviour | Design change |
|---|---|---|
| SG changes on running Fargate tasks | Security groups are set at `RunTask`; the ECS-managed network interface cannot be modified afterwards | None needed: SGs are created and verified before launch and never changed on running tasks; kill switch uses NACL + stateless firewall (ADR-0012 rev 4) |
| LangGraph checkpoint metadata | `get_checkpoint_metadata` copies str/int/float/bool values from `configurable` and run `metadata` (except `__`-prefixed and excluded keys) into metadata stored as plain JSON | Only identifiers allowed in `configurable`/metadata; unit test + token-at-rest scan of the metadata column; OBO stays in the in-memory map (ADR-0018 rev 4, ADR-0003 rev 3) |
| VPC CNI NetworkPolicy with security groups for pods | Supported together only with `POD_SECURITY_GROUP_ENFORCING_MODE=standard`; strict (default) bypasses network-policy enforcement | Clusters use standard mode and a VPC CNI version at or above the documented minimum; reachability gate verifies (ADR-0021 rev 3) |
| Cognito upstream `amr` | OIDC: recognised `amr` passed through; SAML: always `["fed"]`; claims cannot be changed by Lambda triggers and are still rolling out | IdP `amr` is never used for step-up; platform WebAuthn always required (ADR-0009 rev 4, ADR-0028, FR-IAM-01) |
| Network Firewall rule-update latency | Stateful changes apply only to new flows; stateless changes apply to all packets; propagation seconds, up to minutes for policy changes | Kill switch: NACL deny first, then stateless (not stateful) firewall drop; 10 s target rests on the NACL step and is measured in the drill (ADR-0012 rev 4, FR-TEST-08) |

Sources:
- [EKS: Limit Pod traffic with Kubernetes network policies](https://docs.aws.amazon.com/eks/latest/userguide/cni-network-policy.html)
- [EKS best practices: Security groups per Pod](https://docs.aws.amazon.com/eks/latest/best-practices/sgpp.html)
- [Cognito: Authentication levels with ACR and AMR claims](https://docs.aws.amazon.com/cognito/latest/developerguide/cognito-user-pools-step-up-authentication.html)
- [Cognito: Using OIDC identity providers with a user pool](https://docs.aws.amazon.com/cognito/latest/developerguide/cognito-user-pools-oidc-idp.html)
- [Network Firewall: Updating a firewall policy](https://docs.aws.amazon.com/network-firewall/latest/developerguide/firewall-policy-updating.html)
- [Network Firewall: Updating a stateless rule group](https://docs.aws.amazon.com/network-firewall/latest/developerguide/rule-group-updating.html)
- [ECS: RunTask API](https://docs.aws.amazon.com/AmazonECS/latest/APIReference/API_RunTask.html)
- [LangGraph checkpoint base module (get_checkpoint_metadata)](https://github.com/langchain-ai/langgraph/blob/main/libs/checkpoint/langgraph/checkpoint/base/__init__.py)

The ECS "cannot modify the managed interface" point comes from AWS re:Post rather than the developer guide; the design does not depend on it either way.
