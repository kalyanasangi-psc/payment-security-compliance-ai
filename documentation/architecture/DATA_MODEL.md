# Data Model

| Field | Value |
|---|---|
| Status | **DRAFT — pending approval at Checkpoint B.** Logical model; physical DDL and migrations come in Phase 1. |
| Version | 0.1 · 2026-11-30 |
| Sources | P12-S59 (52 entities), P06-S33 (status model), P04-S21 (provenance), P09-S47/S49 (tenancy, privacy), M-06 (retention); ADR-0005, ADR-0008, ADR-0009, ADR-0017, ADR-0019, ADR-0021, ADR-0024, ADR-0025 |
| Schemas | Interchange schemas in `architecture/schemas/` (assessment, evidence-record, customer-architecture, common-event) |
| Summary ERD | D22 |

## 1. Conventions

- **Store:** PostgreSQL in Core (business, evidence metadata, knowledge, audit, LLM trace store) and a separate checkpoint database owned by the AI service (ADR-0003, ADR-0021). Objects in S3.
- **Keys:** UUID v7 primary keys (time-ordered). Natural ids (requirement ids, rule ids) are unique within their pack version.
- **Tenancy:** every tenant-owned table has `tenant_id NOT NULL`, **FORCE RLS** with a fail-closed policy (`tenant_id = current_setting('app.tenant_id', true)::uuid`, which yields no rows when unset). Only Core sets the setting (ADR-0008, ADR-0021).
- **Versioning styles:** **Immutable-versioned** (new row per version; old rows never updated) · **Append-only** (insert only) · **Mutable with history** (current row + history table via trigger) · **Reference** (platform data, versioned by pack/knowledge release).
- **Encryption:** storage encryption everywhere; columns marked **E** are envelope-encrypted with the tenant data key (ADR-0008).
- **Audit:** every state change emits an `audit_event` and, where relevant, a domain event through the outbox (ADR-0002, ADR-0017).

## 2. Entity catalogue

Columns: owner module · T = tenant-scoped · versioning · retention class (§5) · classification (§6).

### 2.1 Tenancy, identity, commercial

| Entity | Owner | T | Versioning | Retention | Class. | Key attributes |
|---|---|---|---|---|---|---|
| Tenant | tenancy | — | Mutable with history | R-TEN | Internal | id, name, geography, home_cell, dr_region, kms_key_arn, status |
| Organization | tenancy | ✓ | Mutable with history | R-TEN | Internal | id, tenant_id, name, idp_ids |
| User | identity-access | — | Mutable with history | R-TEN | Confidential | id, subject, idp_id, email (E), status |
| Role | identity-access | — | Reference | — | Internal | 12 roles of P09-S48 |
| Membership *(added, ADR-0009)* | identity-access | ✓ | Mutable with history | R-AUD | Internal | user_id, tenant_id, scope (org/product/env/assessment), roles, valid_from, valid_to, granted_by, kind (member, external_assessor, lab, partner, support) |
| Subscription | commercial | ✓ | Mutable with history | R-COM | Internal | plan, term, status |
| Entitlement | commercial | ✓ | Mutable with history | R-COM | Internal | pack_ids, assessment quota, features, testing credits |
| Usage Record | commercial | ✓ | Append-only | R-COM | Internal | metric, quantity, period, cost |
| Quota Counter *(added, ADR-0026)* | commercial | ✓ | Mutable | — | Internal | key, window, count, lease_until |

### 2.2 Customer environment and architecture

| Entity | Owner | T | Versioning | Retention | Class. | Key attributes |
|---|---|---|---|---|---|---|
| Product | tenancy | ✓ | Mutable with history | R-ASM | Confidential | id, org_id, name, type |
| Environment | tenancy | ✓ | Mutable with history | R-ASM | Confidential | id, product_id, kind (prod, test…) |
| Architecture Version | architecture-model | ✓ | Immutable-versioned | R-ASM | Restricted | env_id, version_no, previous_id, confirmed_by/at |
| Component | architecture-model | ✓ | Immutable-versioned (per arch version) | R-ASM | Restricted | element_id, type (16 types), name, component_version |
| Component Relationship | architecture-model | ✓ | Immutable-versioned | R-ASM | Restricted | from, to, type |
| Payment Data Flow | architecture-model | ✓ | Immutable-versioned | R-ASM | Restricted | kind, data_types (no values), path |
| Trust Boundary | architecture-model | ✓ | Immutable-versioned | R-ASM | Restricted | name, members |
| Customer Fact | architecture-model | ✓ | Append-only (superseded flag) | R-ASM | Restricted | subject_ref, key, value (JSONB), **label** (verified/declaration/inference/unknown/contradiction), sources |
| Connection *(added, ADR-0023)* | connections | ✓ | Mutable with history | R-ASM | Confidential | provider, base_url, allowlist, secret_arn, external_id, verified_at |
| Chat Message *(added, ADR-0003)* | assessment-lifecycle | ✓ | Append-only | R-ASM | Restricted | thread_id, role, content (**E**, DLP-cleaned) |

### 2.3 Standards, packs, knowledge, rules

| Entity | Owner | T | Versioning | Retention | Class. | Key attributes |
|---|---|---|---|---|---|---|
| Compliance Standard | pack-registry | — | Reference | R-REF | Internal | standard_id, name, kind |
| Compliance Pack | pack-registry | — | Reference | R-REF | Internal | pack_id |
| Pack Version | pack-registry | — | Immutable-versioned | R-REF | Internal | version, state (draft…published/advisory/withdrawn), bundle_digest, signature, licensing |
| Pack Advisory *(added, ADR-0025)* | pack-registry | — | Append-only | R-REF | Internal | pack_version_id, severity, description, raised_by, affected_requirements |
| Requirement | pack-registry | — | Reference (per pack version) | R-REF | Licensed* | requirement_id, parent_id, level, short_title, source_ref, critical, normative_text (only if licensed), paraphrase |
| Testing Procedure | pack-registry | — | Reference | R-REF | Licensed* | procedure_id, procedure_types, source_ref |
| Common Control | common-controls | — | Reference | R-REF | Internal | control_id, description (source open, B-06) |
| Requirement Mapping | common-controls | — | Reference | R-REF | Internal | requirement → control / requirement, approval |
| Rule | rules-runtime | — | Reference | R-REF | Internal | rule_id, type |
| Rule Version | rules-runtime | — | Immutable-versioned | R-REF | Internal | 17 P06-S31 fields, logic, approval, regression cases |
| Rules Runtime Version *(added, ADR-0025)* | rules-runtime | — | Immutable-versioned | R-REF | Internal | version, function library digest, fact-resolver schema digest |
| Knowledge Document | knowledge | — | Immutable-versioned | R-REF | Licensed* | source, version, dates, licence, hash, approval |
| Prompt Version | ai (registered in Core) | — | Immutable-versioned | R-REF | Internal | prompt_id, version, template digest, approval |
| Model Configuration | ai (registered in Core) | — | Immutable-versioned | R-REF | Internal | provider, model_id, parameters, geography policy |
| Workflow Version | assessment-lifecycle | — | Immutable-versioned | R-REF | Internal | graph versions, state-machine version |

\* Licensed: access restricted by the knowledge licence (B-01); never exported to tenants beyond what the licence allows.

### 2.4 Assessments and decisions

| Entity | Owner | T | Versioning | Retention | Class. | Key attributes |
|---|---|---|---|---|---|---|
| Assessment | assessment-lifecycle | ✓ | Mutable (pointer to current version) | R-ASM | Confidential | env_id, name, current_version_id |
| Assessment Version | assessment-lifecycle | ✓ | Immutable-versioned | R-ASM | Confidential | version_no, supersedes, lifecycle_state, pins (pack, rules runtime, knowledge, workflow, prompts, model, DLP) |
| Scope Decision | compliance-intelligence | ✓ | Append-only (supersession chain) | R-ASM | Restricted | component_ref, category, decision, justification, evidence_refs, proposed_by, guardrail_result, approval_id |
| Applicability Decision | compliance-intelligence | ✓ | Append-only | R-ASM | Confidential | requirement_id, status, justification, rule_evaluations, approval_id |
| Requirement Status *(projection, ADR-0025)* | assessment-lifecycle | ✓ | Mutable, every change via transition service + history | R-ASM | Confidential | 7 status dimensions (§3), human_acceptance, verification_id |
| Human Review | review-approval | ✓ | Append-only | R-ASM | Confidential | subject_ref, reviewer, decision, rationale, step_up_evidence |
| Approval | review-approval | ✓ | Append-only; granted approvals immutable | R-ASM | Confidential | kind (pending request / forward authorization / granted), validity window, approver, SoD check |
| Verification Result | verification | ✓ | Append-only | R-ASM | Confidential | original AI conclusion, deterministic result, verification graph result, human decision, rationale |

### 2.5 Evidence

| Entity | Owner | T | Versioning | Retention | Class. | Key attributes |
|---|---|---|---|---|---|---|
| Evidence Requirement | evidence-planning | ✓ | Append-only per assessment version | R-ASM | Confidential | definition_id, requirement/procedure, owner, due_date, status |
| Evidence Record | evidence-metadata | ✓ | Mutable pointer | R-EVD | Confidential | current_version_id |
| Evidence Version | evidence-metadata | ✓ | Immutable-versioned | R-EVD | Restricted | object_key, hash, trust_level, classification, validity |
| Evidence Provenance | evidence-metadata | ✓ | Immutable (1:1 version) | R-EVD | Confidential | 23 P04-S21 fields, pipeline (scan, parser, DLP version/outcome) |
| Evidence Mapping | evidence-metadata | ✓ | Append-only | R-EVD | Confidential | evidence_version → requirement / definition / finding, per-standard validation (reuse) |
| Evidence Chunk *(added, ADR-0005)* | retrieval | ✓ (partitioned) | Immutable | R-EVD | Restricted | evidence_version_id, text, tsvector, embedding, embedding_model_version |
| Evidence Collection Job | evidence-planning | ✓ | Mutable with history | R-OPS | Internal | connection_id, capability, status, idempotency_key |
| Evidence Upload *(added, 1.5b)* | evidence-metadata | ✓ | One-time stage transitions | R-EVD (rejected: hash, size, type and reason only) | Confidential | assessment, pinned version, requirement ids, uploader, object_key, stage, scanner/parser/DLP versions |

### 2.6 Security testing

| Entity | Owner | T | Versioning | Retention | Class. | Key attributes |
|---|---|---|---|---|---|---|
| Security Test Definition | test-catalogue | — | Reference | R-REF | Internal | 25 P08-S40 fields |
| Security Tool | tool-registry | — | Reference | R-REF | Internal | 12 P08-S41 attributes, confirmed licence |
| Target Ownership Proof *(added, ADR-0022)* | test-planning | ✓ | Append-only | R-AUD | Confidential | target, method, evidence, verified_at, expires_at |
| Security Test Plan | test-planning | ✓ | Immutable-versioned | R-ASM | Confidential | tests, targets, profiles, windows |
| Security Test Authorization | authorization | ✓ | Append-only | R-AUD | Confidential | signatory, approvers, signed document hash, validity, intrusive approval |
| Testing Signatory *(added, V37)* | identity-access | ✓ | Append-only | R-AUD | Confidential | membership, proposed and confirmed by two administrators, ended_at |
| Security Test Block *(added, V37)* | test-planning | ✓ | Append-only | R-ASM | Confidential | test, requirements, reason; a requirement with one is never satisfied (G14) |
| Security Test Job *(built, V38)* | job-manager (package `testing`) | ✓ | Moves only forward, ends once | R-ASM | Confidential | permission, test, tool, profile, target, who started it, status, lease, tool version, requests, checksum of the result, evidence, reason |
| Security Test Result *(V38: no table of its own)* | result intake | ✓ | Immutable | R-ASM | Restricted | an evidence version with `evidence_upload.test_job_id`; its findings are in `scan_report` and `scan_finding` |
| Security Finding | findings-remediation | ✓ | Mutable with history | R-ASM | Confidential | severity, target, normalised data, mapping |

### 2.6a Several standards *(added, V39, ADR-0035)*

| Entity | Owner | T | Versioning | Retention | Class. | Key attributes |
|---|---|---|---|---|---|---|
| Control Library Version | commoncontrols | — | Immutable, one in use | R-REF | Internal | version, SHA-256, author, at least two approvers, sample |
| Control Mapping | commoncontrols | — | Immutable | R-REF | Internal | control, pack, range of pack versions, requirement |
| Assessment Link | commoncontrols | ✓ | Created and removed | R-ASM | Confidential | two assessments of different packs, same product and environment |
| Evidence Request Target | evidence | ✓ | Append-only | R-ASM | Confidential | linked assessment the requested file is offered to, library version |
| Evidence Share | evidence | ✓ | Moves only forward | R-ASM | Confidential | evidence version, target version, requirements, library version and controls, four confirmations, decided and withdrawn by, reason |
| Look Again | evidence | ✓ | Append-only | R-ASM | Confidential | cause, subject, requirements, found at; one for each cause and subject of a version |
| Assessment Watch | evidence | ✓ | Mutable | R-OPS | Internal | when the assessment was last looked through |

### 2.6b Outside assessors and plans *(added, V40, ADR-0009 rev 5, ADR-0025 amendment 6, ADR-0026 amendment 2)*

| Entity | Owner | T | Versioning | Retention | Class. | Key attributes |
|---|---|---|---|---|---|---|
| Assessor Qualification | assessors | — | Only the withdrawal is added | R-AUD | Confidential | person, pack, text, sample, last day, note about the check, two operators; a company sees only its own members' |
| Independence Declaration | assessors | ✓ | Append-only | R-ASM | Confidential | person, assessment version, version of the wording |
| Assessor Note | assessors | ✓ | Append-only | R-ASM | Confidential | requirement, kind (comment, evidence needed, observation), text after DLP |
| Assessor Sign-off | reporting | ✓ | Append-only | R-RPT | Confidential | report and its checksum, qualification, declaration, person |
| Plan Version | commercial | — | Immutable | R-REF | Internal | limits, price and price per standard in cents, days of trial, sample |
| Subscription | commercial | ✓ | Append-only, the newest counts | R-COM | Internal | plan version, trial, start, last day, request of the operators |
| Standard Booking | commercial | ✓ | Only the end is added | R-COM | Internal | pack, booked and ended at; written with the entitlement |
| Billing Statement | commercial | ✓ | Append-only, one for each month | R-COM | Internal | period, lines and total in cents, usage, SHA-256 |

### 2.7 Findings, remediation, reports

| Entity | Owner | T | Versioning | Retention | Class. | Key attributes |
|---|---|---|---|---|---|---|
| Compliance Finding | findings-remediation | ✓ | Mutable with history | R-ASM | Confidential | 15 P11-S57 fields |
| Remediation | findings-remediation | ✓ | Mutable with history | R-ASM | Confidential | 9 P05-S25 fields, closure evidence, retest |
| Report | reporting | ✓ | Immutable except label and approval (V29) | R-RPT | Confidential | type, label, content (JSON, at most 4 MiB) with SHA-256, fingerprint of the results, created and approved by. No files: they are made on each download (ADR-0023 amendment 1) |

### 2.8 Platform, audit, operations

| Entity | Owner | T | Versioning | Retention | Class. | Key attributes |
|---|---|---|---|---|---|---|
| Audit Event | audit | ✓ / platform | Append-only | R-AUD | Confidential | actor, action, subject, outcome, correlation_id, merkle batch |
| Outbox Event *(added, ADR-0002)* | each module | ✓ | Append-only, purged after relay | R-OPS | Internal | common-event payload |
| Event Message *(added, V21)* | shared events | ✓ | Local queue (SQS semantics): leased, deleted on consumption, dead-lettered after 5 receives | R-OPS (dead messages) | Internal | queue, message id, tenant (from the outbox row), envelope copy, receipt, receive count |
| Consumed Event *(added, V21)* | shared events | ✓ | Idempotency ledger per consumer | R-OPS | Internal | consumer, event id, tenant, time |
| LLM Trace *(added, ADR-0013)* | ai (stored in Core) | ✓ | Append-only | R-LLM | Restricted | prompt/response (**E**), model, tokens, cost |

Total: the 52 entities of P12-S59 plus 11 supporting entities (10 marked *added*, 1 *projection*).

### 2.9 Physical notes (increment 1.2)

Implemented in `backend/src/main/resources/db/migration/` (Flyway, schema `psc`):

| Aspect | Implementation |
|---|---|
| Roles | `psc_owner` owns objects and runs migrations; `psc_app` is the runtime role (NOSUPERUSER, NOBYPASSRLS, not owner). `psc_events` (V22) executes only the outbox relay and queue definers, through Core's own events pool, and holds no table privilege. On AWS `DatabaseSetupMain` creates the users from its list `DatabaseRoles`, with their limits, and each logs in with its AWS role (ADR-0024 rev 6); `backend/src/test/resources/db/init/00-roles.sql` creates the same for local use and tests, and a test compares the two |
| Platform tables (no tenant RLS) | `tenant`, `identity_provider` (`issuer`, `idp_key` → tenant), `platform_audit_event`, `oauth_login_request`, `SPRING_SESSION*` |
| `app_user` (FORCE RLS, policy `tenant_scoped_users`) | Unique `(identity_provider_id, subject)`; email is never a join key. Visible only as self (`app.user_id`), as a member of the active tenant, or as a user of the active tenant's IdPs; inserts only for an IdP of the active tenant |
| Tenant tables (ENABLE + FORCE RLS, policy `tenant_isolation` on `app.tenant_id` for USING and WITH CHECK) | `membership`, `invitation`, `organization`, `product`, `environment`, `idempotency_key`, `audit_event`; children reference parents by composite `(tenant_id, id)` keys |
| Tenant and user settings | Set only by `TenantAwareTransactionManager` with `set_config('app.tenant_id' / 'app.user_id', ?, true)` at transaction start; empty when no context (policies then match no rows). `TenantJdbc` refuses statements if the bound tenant changed inside the transaction |
| Cross-tenant read | `user_memberships()` SECURITY DEFINER (owner), no parameter: reads `app.user_id`; minimal columns; active tenants and validity windows only (an immediate grant, `valid_from = created_at`, counts as started; ADR-0028 amendment 1); `is_home` recomputed from the user's IdP tenant |
| Home membership | At most one per user (partial unique index) and only in the tenant of the user's IdP (trigger `membership_home_check`); entering any other tenant needs step-up |
| Housekeeping | `purge_login_requests(batch)`, `purge_idempotency_keys(batch)` (SECURITY DEFINER, bounded) run by a scheduled job; idempotency keys kept 24 h |
| Audit | `audit_event` / `platform_audit_event` insert-only: triggers reject UPDATE, DELETE and TRUNCATE for every role; `psc_app` has INSERT/SELECT only |
| Membership scope | `membership.scope` is explicit and CHECK-constrained: `{"type":"tenant"}` (default) or `{"type":"products","productIds":[1..500 ids]}`, or, for outside assessors only, `{"type":"assessments","assessmentIds":[…]}` (V40); anything else is rejected, and unparseable values grant no products (fail closed). Tenant-wide lists (audit events, members) and creates of organizations/products need a tenant-wide membership |

### 2.10 Physical notes (increment 1.2b, ADR-0032)

| Aspect | Implementation (Flyway V3) |
|---|---|
| `webauthn_credential` | Per user (no tenant); FORCE RLS `own_credentials` on `app.user_id`; public key material only (attested credential data, counter, AAGUID, transports); status active/suspended/revoked |
| `step_up_challenge` | Per user and tenant (RLS on both); bound to session hash, membership, purpose, action, resource and digest; single-use (`used_at`), TTL 120 s, purged an hour after expiry |
| `stepup_recovery_request` | Tenant RLS (home tenant of the requester); one open request per user; requester cannot decide (CHECK); 24 h cool-down via `eligible_at` |
| `outbox_event` | Tenant RLS; app role INSERT only; envelopes follow `common-event.schema.json` (ids only). V21: `relay_claimed_until` lease; read, marked and purged only by the relay definers (`relay_outbox_claim`, `relay_outbox_mark`, `purge_event_tables`; `psc_events` only, V22) |
| `event_message` | Tenant RLS; no app-role privilege; reached only through the definers, executable by `psc_events` only (V22): `enqueue_event_messages` (copies from the outbox row), `receive_event_messages`, `delete_event_message`, `release_event_message`, `return_event_messages`, `dead_letter_event_message` (receipt-fenced) and `event_message_tenant` (the system binding's tenant lookup). V23: `event_backlog()` (psc_events only) returns aggregates of the outbox and queue backlog (counts and oldest ages, no identifiers) for the backlog gauges |
| `consumed_event` | Tenant RLS; key (consumer, tenant, event); app role SELECT in its own tenant only; written only by `record_consumed_event` (bound tenant, a held message of that tenant on the consumer's queue); purged after 90 days by `purge_event_tables` |
| Invitations | `guest`, `approved_by`, `scope`, `valid_to`, `cancelled_at`; ASCII emails; members bound to the tenant IdP, guests to the email + platform-verified domain of the guest's IdP |
| `identity_provider.verified_domains` | Email domains the platform verified for the IdP; required for guest acceptance (TM-59) |
| Definer functions | `my_guest_invitations()`, `accept_guest_invitation(id, correlation)` (writes membership, audit and outbox in the inviting tenant atomically; re-activates an expired guest membership), `approve_step_up_recovery(...)` (checks the approver is an active tenant-wide org_admin and the requester's home membership), `tenant_member_credential_status()`, `purge_step_up_challenges(batch)`; owner-only write policies exist solely for these functions |

### 2.11 Physical notes (increment 1.4, ADR-0033)

| Aspect | Implementation (Flyway V4) |
|---|---|
| Platform pack tables (no tenant column) | `standard_source` (machine-readable register), `compliance_pack`, `pack_version` (state, bundle SHA-256, signing key id, signature, manifest, ranges, installer), `pack_artefact` (every pack file verbatim, generic — no pack-specific columns), `requirement` (enumeration source with ordinal, critical, assessable), `testing_procedure`, `rule_version` (definition, runtime range), `rules_runtime_version` (version, library digest, fact-schema digest), `pack_advisory` (append-only) |
| Privileges | `psc_app`: SELECT only on platform pack tables; writes only by the `psc_pack_admin` operator role (insert, plus state changes on `pack_version`) |
| Immutability | Triggers reject changes to pack content, requirements, rule versions and advisories; only `pack_version.state` changes; one published version per pack (partial unique index) |
| Tenant tables (FORCE RLS) | `pack_entitlement` (operator role has its own policy to grant/revoke for any tenant); `rule_evaluation` (rule version, runtime version, SHA-256 of canonical inputs, status, outcome, reason; insert-only) |
| Not stored | Pack signing private keys (never in the database or repository); evidence content in rule evaluations (only an input digest) |

### 2.12 Physical notes (increment 1.3, ADR-0025 amendment 1)

| Aspect | Implementation (Flyway V5) |
|---|---|
| Tenant tables (FORCE RLS) | `assessment`, `assessment_version` (lifecycle state, exact pins, row version for the ETag, `immutable_at` + `closed_reason`), `assessment_pack` (one pinned pack version per version in Phase 1), `requirement_status` (seven dimensions + approval + acceptance + verification id, row version), `status_proposal`, `requirement_status_history`, `lifecycle_history`, `scope_decision`, `review_task` |
| Write path | `psc_app` has SELECT only on `requirement_status` and its history. Rows are created by `enumerate_requirement_status()` (assessable catalogue requirements, initial values) and changed only by `apply_requirement_transition()` / `record_requirement_acceptance()`, which append history in the same statement and refuse stale row versions. These definer functions stay inside the caller's tenant (no owner policy on `requirement_status`) |
| Database backstops | CHECKs mirror the schema's `allOf` rules (Satisfied needs resolved applicability, sufficient validation, a verification for critical requirements, no blocked test; not_applicable finding needs not_applicable applicability); decided reviews never change; decider ≠ requester |
| Immutability (gate 20) | A closed version (completed, superseded, cancelled) refuses inserts and updates of its statuses, proposals, history, scope decisions and review tasks (except the request for its next version); the version row only moves approved_readiness → monitoring |
| Cross-tenant functions | `create_advisory_review_tasks()` (pack operator, FR-PACK-10) and `requeue_expired_review_tasks()` (housekeeping, FR-REV-03a) use narrow owner policies |

### 2.13 Physical notes (increment 1.3b, ADR-0017 amendment 1)

| Aspect | Implementation (Flyway V6) |
|---|---|
| Commitment columns | `salt uuid` and `txid xid8` on `audit_event`, `platform_audit_event`, `requirement_status_history`, `lifecycle_history`, always set by a BEFORE INSERT trigger (callers cannot choose them) |
| `audit_batch` | Chain (`platform` or `tenant:<uuid>`), batch number, xid range `[from, to)`, leaf count, Merkle root, previous and chained root, algorithm `psc-audit-v1`, anchor key, `anchored_at` (set once); insert-only otherwise; FORCE RLS (tenants see only their chain) |
| Roles | `psc_audit` (batcher): read-only on the four audited tables, insert on `audit_batch`, `anchored_at` once, insert on `platform_audit_event` for anchor conflicts. `psc_audit_verifier`: read-only. No owner policy or definer function added. V24 (gate 7) adds two roles and leaves these two unchanged (ADR-0017). `psc_provenance_reader` (NOLOGIN) owns `evidence_provenance_facts` and holds column-level SELECT on the evidence metadata it reads (no object key or file name), under SELECT-only RLS policies of its own; `psc_owner` is its only member, without inheritance; on AWS `psc_master`, which creates the roles, may hand it out as well. `psc_provenance_verifier` (LOGIN) may only execute that function, which returns identifiers, metadata columns, the upload's pipeline columns, a mapping count and an allow-listed copy of the provenance object (wrong-typed values replaced by a type marker) |
| Anchors | Write-once files `chains/<chain>/<batch_no>.json` (canonical JSON) in a local directory in Phase 1; S3 Object Lock in the log-archive account from 1.7 |

### 2.14 Physical notes (increment 1.3c, ADR-0034 and amendments 1–2)

| Aspect | Implementation (Flyway V7, V8) |
|---|---|
| Platform tables (no tenant column) | `platform_operator` (workforce issuer + subject, email, first/last seen, `status` pending/active/disabled, `approved_roles` set at activation, `status_generation` maintained by trigger on every status or role change; effective roles = IdP groups at sign-in ∩ approved roles); `operator_bootstrap` (single row ever: the one-time bootstrap); `operator_webauthn_credential`, `operator_step_up_challenge` (same shape as the tenant-user tables, bound to the admin session); `admin_request` (kind incl. `operator_activation`, payload + SHA-256, requester, idempotency key, status, decider, result, 24 h expiry); `admin_idempotency` (operator-scoped, key reserved before the action with a per-request token); `ADMIN_SPRING_SESSION*` (admin sessions); `pack_write_grant` (owner-only: one write grant per admin pack action, bound to its transaction, kind, pack, version and digest; amendment 2) |
| Database backstops | `admin_request`: CHECK decider ≠ requester; CHECK decided status ⇔ decider and time set; insert trigger sets creation time, expiry and `pending`; update/delete trigger refuses any change once decided and any change to the request's content. `identity_provider`: a verified domain belongs to one IdP (trigger for admin sessions, advisory lock). `oauth_login_request.listener` (customer/admin) |
| Roles | `psc_admin` (admin listener only, own pool): operator tables and admin sessions (column-level UPDATE grants); SELECT on the pack tables and `pack_entitlement` (read policy); pack writes only through the gated `admin_pack_*` functions under a write grant from `admin_begin_pack_write` (two-person install/withdrawal) or `admin_begin_pack_action` (single-operator step-up actions) (amendment 2); SELECT on `tenant` and `identity_provider`; EXECUTE on `admin_provision_tenant` and `admin_change_idp_domains`, the only tenant-side write path (each needs a pending request of its kind whose requester and decider are different active operators with the approved role and a key; validates the payload and closes the request); insert on `platform_audit_event`. No direct write to tenant tables. `psc_app` has no privilege on the operator, admin or admin-session tables |
| Attribution | `pack_version.installed_by` holds the requester and approver operator ids; platform audit details hold every acting identity; admin audit rows commit with the admin action |

### 2.15 Physical notes (increment 1.5b, ADR-0010 amendment 2)

| Table | Notes |
|---|---|
| `evidence_request` (V26) | One member (`owner_user_id`) is asked for one evidence definition of the pinned pack version: requirement ids, due date, status (requested, partially_collected, collected, blocked with a reason), `row_version` for If-Match. At most one request per version and definition that is not collected (unique index). Triggers: requirements belong to the version; what was asked never changes; no change on a closed version; no delete. `evidence_upload.evidence_request_id` names the request an upload answers: same version, its requirements, not collected, never changed. FORCE RLS |
| `evidence_plan` (V44) | That an assessment version was planned. Without its row the plan was never made (an assessment from before V44, which gets one with its next step); with it, a missing entry is an error that blocks the collection and the completion. Insert only. FORCE RLS |
| `evidence_plan_entry` (V44) | What is needed per requirement, testing procedure and evidence definition of the pinned pack version (unique, `NULLS NOT DISTINCT`): the attributes of FR-EVP-01, `NULL` or an empty list meaning unknown; `methods` are the seven ways of FR-EVP-02. Made by fixed rules, never by the AI. Only owner, component and state (planned, cancelled) change, with `row_version` for If-Match. Triggers: the requirement belongs to the version and the procedure to the requirement; cancelled exactly while the requirement is approved as not applicable; no change on a closed version; no delete. FORCE RLS |
| `fieldwork_record` (V48) | An interview that was held or something that was watched: method, day, role or thing (never a name), summary. Changes no status; only the coverage counts it. A correction is a new row that names the one it replaces (`replaces`, once, same version and method, only by its author). Triggers: the day is not in the future (one day for time zones) nor more than two years ago; recorded in the name of the person who acts; 1 to 50 procedures at commit; no change on a closed version; append-only. FORCE RLS |
| `fieldwork_procedure` (V48) | The testing procedures of a `fieldwork_record`, written in the same transaction and never later; each has a planned entry in the evidence plan. Append-only. FORCE RLS |
| `fieldwork_withdrawal` (V48) | A `fieldwork_record` that should not have been made, with the reason. Once per record, only by its author, not for a replaced one and not in a closed version; the record stays and no longer counts. Append-only. FORCE RLS |
| `draft_document` (V48) | Text that a person prepares: policy, procedure, diagram, control description or questionnaire. **Never evidence** (FR-EVP-05): only its own store names the table, and no counter, guard or rule reads it. `file_sha256` is the checksum of the downloadable file; an upload of the same file is refused, and the pipeline rejects every file whose text holds the label. Requirements belong to the version; replaced once by a draft of the same version and kind; append-only; nothing on a closed version. FORCE RLS |
| `evidence_reading` (V27) | What a person read in one evidence version: definition, fact key, requirement ids, `answers` (yes/no or whole numbers, never text), how it was checked, the day the evidence is from, who. Insert only; the latest per evidence version and definition counts (`seq`). Triggers: the evidence is mapped to these requirements on this version; not by its contributor; not on a closed version. FORCE RLS |
| `ai_suggestion` (V30) | What the AI said about a requirement: suggested answers or a measure (open, then taken over, rejected or replaced; decided once by a person) and its judgements and second opinions (records). Content with quotes, never changed. Names the record a person made from it. FORCE RLS |
| `ai_call` (V30) | One model call: run, requirement, task, model, prompt version and digest, tokens, cost, outcome. No prompt or answer. Insert only. FORCE RLS |
| `chat_message` (V31) | The chat of an assessment version: who (a person or the AI's run), the text encrypted after DLP, and for a question of the assistant which fact it asks for (each asked once). Insert only. FORCE RLS |
| `customer_fact` (V31) | One value for a question of the pack, about the environment or a named component. Label by who recorded it: declaration (person), inference (AI, with run, source and encrypted quote), unknown (no value). Insert only: the state (missing, to confirm, confirmed, unknown, contradiction) is derived from the rows. Belongs to one assessment version. FORCE RLS |
| `architecture_version` (V43) | One version of the model of an environment: number, the version before it, who saved it or which run of the AI proposed it (V47). Numbers follow each other without a gap. Insert only. FORCE RLS |
| `architecture_component`, `architecture_relationship`, `architecture_flow`, `architecture_boundary` (V43) | The parts of a version, each with facts and their sources (`facts`, at least one). Written in the transaction that creates the version, never later (trigger); connections, flows and boundaries only name components of the same version. Flows hold kinds of data, never data. Insert only. FORCE RLS |
| `architecture_decision` (V43) | What a person of the customer decided about a version, once: confirmed, or rejected with what has to be corrected. Insert only. FORCE RLS |
| `assessment_profile` (V46) | The confirmed architecture version and the confirmed facts about the environment that an assessment version was last compared with. The newest row counts. Trigger: only the newest confirmed version of the assessment's own environment, in the name of the person who acts. Insert only. FORCE RLS |
| `scope_decision_evidence` (V46) | The accepted evidence an exclusion rests on, and who attached it. Trigger: only for an exclusion that is pending or approved, and only evidence that counts for this assessment version. `decide_scope_decision` refuses an approval without any, and one by whoever attached or contributed to it. Insert only. FORCE RLS |
| `notification` (V32) | One notice for one person: kind, subject, assessment, product, requirement; no text. Written once per event and person. FORCE RLS on company **and** person; only `read_at` can change. Deleted after 180 days |
| `notification_preference` (V32) | Emails a person switched off, per kind. Security kinds are not accepted |
| `email_outbox` (V32) | One email to a member or to an open invitation: kind and state, neither address nor text. The address is read when it is sent, and only if it is verified, its domain is verified for the person's sign-in and the access or invitation is still open. Written and read only without a signed-in person. Deleted 30 days after it is settled |
| `due_reminder` (V32) | That an item was announced as due soon or overdue for a date and an owner, so that it happens once |
| `usage_record` (V33) | What was used, for metering: AI cost and tokens, evidence bytes, assessments created. Filled by triggers, existing data carried over once. Insert only. FORCE RLS |
| `quota_counter` (V33) | Per company and limit the level last announced (80%, 100%), and requests per minute. Its row is the lock under which a limit is checked (ADR-0026 amendment 1). FORCE RLS |
| `evidence_chunk`, `evidence_index` (V34) | Cleaned text of current evidence in pieces of at most 1,200 characters with page, for searching; what was indexed, with checksum. 16 hash partitions by company, FORCE RLS on each. Replaced evidence is removed. Can be built again from the stored evidence |
| `evidence_index_due` (V34) | Evidence whose current text is not indexed yet: identifiers and time, written by a trigger and deleted by the index. The only one of these tables the job's owner function reads. FORCE RLS |
| `knowledge_chunk` (V34) | Sections of a pack's guidance documents, written by a trigger when the pack is installed and only if its licence permits the full text. No company's data; read only for `psc_app` |
| `remediation` (V28) | The measure that fixes one requirement's gap: gap class when it was planned, recommendation, impact, priority, components, responsible person, due date, retest, status, the proof named last, everybody involved, `carried_from`, `row_version` for If-Match. At most one open per version and requirement (unique index). Triggers: proof is evidence of the requirement received after `opened_at`; nobody involved closes it; no change on a closed version. FORCE RLS |
| `remediation_event` (V28) | What happened to a measure: created, carried over, changed, submitted, accepted, rejected, with the proof, a comment and who. Insert only. FORCE RLS |
| `review_comment` (V27) | Comment of each request for changes of a `review_task`, with its author. Insert only, while the task is open; the comment of the decision stays on the task. FORCE RLS |
| `evidence_upload` | Created by `createUpload` with the assessment, its current version (pinned) and 1–50 requirement ids; object key `<tenant>/<upload>/<uuid>` generated by Core. `stage` moves once along created → received → scanned → parsed → accepted, or from any non-terminal stage to rejected or failed (trigger); terminal rows and identity columns never change. Rejected uploads keep only hash, size, type and reason; the file name is cleared |
| `evidence_record` | One per piece of evidence; a replacement or a new collection is its next version. `current_version_no` may only increase |
| `evidence_version` | Immutable (trigger); integrity hash, classification, trust level (`T2_manual_upload` for files of people, T3 and T4 only from a collection job), collection method, uploader, provenance (the `evidence-record.schema.json` fields Core derives) |
| `evidence_mapping` | Append-only; version → requirement on the pinned assessment version (foreign key to the requirement's status row) |
| `evidence_upload_tenant(upload)` | Definer function: the upload's tenant only, for the pipeline intake (ADR-0010 rev 3: the tenant comes from the upload record) |
| `connection` (V35) | A connected system of one environment: provider, address, repository or folder, whether it is a practice server, state, failures in a row, paused. The credential is encrypted and bound to the row; deleting the connection empties it. Address and owner never change (trigger). FORCE RLS |
| `evidence_collection_plan` (V35) | What is read through a connection for which requirements of an assessment, how often, who answers for it, and the evidence it keeps up to date. One per connection, assessment and capability. FORCE RLS |
| `evidence_collection_job` (V35) | One run or check: who asked, lease, state, trust level (set by Core), checksum, parts not read, reason of a failure. At most one open per connection (unique index). `evidence_upload.collection_job_id` names it as the origin. FORCE RLS |
| `verification_record` (V36) | The confirmation of a critical result by a second person: review, proposal, evidence versions and answers it was made on. Insert only; a trigger checks the decider, the state of the evidence and that the person had no part in it. `requirement_status.verification` refers to it. FORCE RLS |
| `scan_report`, `scan_finding` (V36) | What a scanner report says: tool, version, what was looked at, when, and at most 500 findings (severity, rule, component, place) per report. No code excerpts. Written only together with their evidence version, then unchangeable. FORCE RLS |
| `evidence_reading.collected_answers`, `status_proposal.readings` (V36) | What the product itself read when a person answered; the answers a conclusion was made on |
| V35 functions | Definer functions for `psc_app`: hand out one job with a lease, queue what is due, end what got stuck. They return identifiers only. Triggers refuse T3/T4 without a matching job and end a job with its upload |
| `evidence_upload_cleanup` (V25) | The deletion each upload owes (ADR-0010 amendment 10): one row per upload, written by a trigger with the upload; attempts, last attempt, `cleaned_at`. Identifiers and times only. FORCE RLS; `psc_app` has no privilege on it |
| V25 functions | Definer functions across tenants, suspended ones included, for `psc_app` only: `fail_overdue_uploads` (12 h), `claim_upload_cleanups` (13 h, again after 10 min), `complete_upload_cleanup`, `evidence_cleanup_backlog` (count and age). Failures and deletions are audited in the upload's tenant |

All these tables are tenant tables (FORCE RLS, `tenant_isolation`). "Evidence Requirement" in §2.5 is the `EvidenceRequest` of the API; it is built with evidence planning, not in 1.5b.

### 2.16 Physical notes (increment 1.6a, ADR-0018 amendment 1)

| Table | Notes |
|---|---|
| `agent_run` | One AI run (thread) per assessment version, graph and subject while active: graph and version, initiator, membership, status (running, interrupted, completed, cancelled, failed), segment number and times (database clock), counters |
| `agent_tool_call` | Append-only record of every tool call: tool, idempotency key and body hash (per tenant, run, tool and key), outcome, response metadata; re-run reads are recorded without a key so their bytes count against the segment budget |
| `scope_decision` | Adds `source` and `agent_run_id` (AI proposals) and `citations`. Since V41 `category` is an identifier of the pinned pack (`scopeCategories`), or null if the pack has none for the decision; `category_of_pack` tells it from the five values of before; it never changes, also not from or to null (ADR-0033 amendment 6) |
| `verification_result` | AI verification results; recorded only, they do not satisfy G5 |
| `review_task.kind` | Adds `ai_review_request`; deciding it changes no status |

All are tenant tables (FORCE RLS, `tenant_isolation`).

## 3. Assessment status model (P06-S33)

Seven independent dimensions per requirement, plus the assessment lifecycle. Each dimension changes only through Core's transition service (ADR-0025).

| Dimension | Values |
|---|---|
| Applicability | undetermined · applicable · conditionally_applicable · not_applicable_pending_approval · not_applicable |
| Evidence collection | not_requested · requested · partially_collected · collected · blocked |
| Evidence validation | not_validated · sufficient · insufficient · missing · outdated · conflicting · invalid · specialist_review_required |
| Security testing | not_required · planned · awaiting_authorization · authorized · running · pending_results · completed · blocked · cancelled |
| Finding | not_assessed · assessment_in_progress · satisfied · not_satisfied · insufficient_evidence · missing_evidence · conflicting_evidence · not_applicable · undetermined · blocked · specialist_review_required · assessor_review_required |
| Remediation | none · open · in_progress · closure_submitted · closed · accepted_risk_not_permitted |
| Approval | not_required · pending · accepted · rejected · superseded |

### 3.1 Finding transitions (guarded)

```mermaid
stateDiagram-v2
    [*] --> not_assessed
    not_assessed --> assessment_in_progress
    assessment_in_progress --> missing_evidence: no mapped evidence
    assessment_in_progress --> insufficient_evidence: below trust level or procedure types
    assessment_in_progress --> conflicting_evidence: contradiction detected
    assessment_in_progress --> not_satisfied: rule fail confirmed
    assessment_in_progress --> specialist_review_required
    assessment_in_progress --> assessor_review_required: declaration or AI only
    assessment_in_progress --> satisfied: guardrail pass + sufficient evidence
    assessment_in_progress --> blocked: access or authorization missing
    missing_evidence --> assessment_in_progress: evidence added
    insufficient_evidence --> assessment_in_progress: evidence added
    conflicting_evidence --> assessment_in_progress: resolved
    specialist_review_required --> assessment_in_progress
    assessor_review_required --> assessment_in_progress
    blocked --> assessment_in_progress: access granted
    not_satisfied --> assessment_in_progress: remediation closure accepted
    satisfied --> assessment_in_progress: new evidence invalidates
```

Guard rules (enforced in the transition service and mirrored in `assessment.schema.json`):

1. `satisfied` requires applicability `applicable` or `conditionally_applicable` (resolved before reporting), validation `sufficient` per the pack sufficiency rule, and — for critical requirements — a verification record. It is shown in issued reports only after per-requirement human acceptance.
2. `not_applicable` requires applicability `not_applicable` with a granted approval. Missing evidence can never produce it.
3. No transition from `missing_evidence` directly to `not_satisfied`: missing evidence is not a confirmed failure.
4. `blocked` is never treated as passed for coverage.
5. Any change after an assessment version is approved creates a **new assessment version**.

### 3.2 Assessment lifecycle

created → discovery → profile_confirmation → scoping → scope_review → applicability → planning → collection → testing_authorization → pending_test_results → validation → verification → gap_analysis → reporting → remediation → final_review → approved_readiness → monitoring (and cancelled). Back-edges follow D06. In Phase 1 a person moves the lifecycle through a guarded transition operation; Core computes each exit predicate and records it in `lifecycle_history` (ADR-0025 amendment 1). Completion (`approved_readiness`) is blocked while coverage gaps, unresolved conditional applicability or pending approvals remain (FR-ASM-07, FR-COV-03).

## 4. Domain ERDs

Summary of all entities: **D22**. Detailed relationships by domain:

### 4.1 Tenancy and architecture

```mermaid
erDiagram
    TENANT ||--o{ ORGANIZATION : has
    TENANT ||--o{ MEMBERSHIP : grants
    USER ||--o{ MEMBERSHIP : holds
    MEMBERSHIP }o--o{ ROLE : assigns
    ORGANIZATION ||--o{ PRODUCT : owns
    PRODUCT ||--o{ ENVIRONMENT : deploys
    ENVIRONMENT ||--o{ ARCHITECTURE_VERSION : versions
    ENVIRONMENT ||--o{ CONNECTION : integrates
    ARCHITECTURE_VERSION ||--o{ COMPONENT : contains
    ARCHITECTURE_VERSION ||--o{ COMPONENT_RELATIONSHIP : contains
    ARCHITECTURE_VERSION ||--o{ PAYMENT_DATA_FLOW : contains
    ARCHITECTURE_VERSION ||--o{ TRUST_BOUNDARY : contains
    ENVIRONMENT ||--o{ CUSTOMER_FACT : describes
    TENANT ||--o{ SUBSCRIPTION : buys
    SUBSCRIPTION ||--o{ ENTITLEMENT : grants
    TENANT ||--o{ USAGE_RECORD : meters
```

### 4.2 Packs, assessments and decisions

```mermaid
erDiagram
    COMPLIANCE_STANDARD ||--o{ COMPLIANCE_PACK : implemented_by
    COMPLIANCE_PACK ||--o{ PACK_VERSION : versions
    PACK_VERSION ||--o{ PACK_ADVISORY : flagged_by
    PACK_VERSION ||--o{ REQUIREMENT : defines
    REQUIREMENT ||--o{ TESTING_PROCEDURE : has
    PACK_VERSION ||--o{ RULE_VERSION : contains
    RULE ||--o{ RULE_VERSION : versions
    ENVIRONMENT ||--o{ ASSESSMENT : assessed
    ASSESSMENT ||--o{ ASSESSMENT_VERSION : versions
    ASSESSMENT_VERSION }o--o{ PACK_VERSION : pins
    ASSESSMENT_VERSION }o--|| RULES_RUNTIME_VERSION : pins
    ASSESSMENT_VERSION }o--|| WORKFLOW_VERSION : pins
    ASSESSMENT_VERSION ||--o{ SCOPE_DECISION : records
    ASSESSMENT_VERSION ||--o{ APPLICABILITY_DECISION : records
    ASSESSMENT_VERSION ||--o{ REQUIREMENT_STATUS : projects
    REQUIREMENT ||--o{ REQUIREMENT_STATUS : about
    ASSESSMENT_VERSION ||--o{ HUMAN_REVIEW : reviewed_in
    HUMAN_REVIEW ||--o{ APPROVAL : results_in
    REQUIREMENT_STATUS ||--o{ VERIFICATION_RESULT : verified_by
```

### 4.3 Evidence, testing and findings

```mermaid
erDiagram
    ASSESSMENT_VERSION ||--o{ EVIDENCE_REQUIREMENT : needs
    EVIDENCE_RECORD ||--o{ EVIDENCE_VERSION : versions
    EVIDENCE_VERSION ||--|| EVIDENCE_PROVENANCE : has
    EVIDENCE_VERSION ||--o{ EVIDENCE_CHUNK : indexed_as
    EVIDENCE_REQUIREMENT ||--o{ EVIDENCE_MAPPING : satisfied_by
    EVIDENCE_VERSION ||--o{ EVIDENCE_MAPPING : supports
    CONNECTION ||--o{ EVIDENCE_COLLECTION_JOB : runs
    ASSESSMENT_VERSION ||--o{ SECURITY_TEST_PLAN : has
    SECURITY_TEST_DEFINITION ||--o{ SECURITY_TEST_PLAN : planned_in
    SECURITY_TEST_PLAN ||--o{ TARGET_OWNERSHIP_PROOF : requires
    SECURITY_TEST_PLAN ||--o{ SECURITY_TEST_AUTHORIZATION : authorized_by
    SECURITY_TEST_PLAN ||--o{ SECURITY_TEST_JOB : executes
    SECURITY_TOOL ||--o{ SECURITY_TEST_JOB : used_by
    SECURITY_TEST_JOB ||--o{ SECURITY_TEST_RESULT : produces
    SECURITY_TEST_RESULT ||--|| EVIDENCE_VERSION : stored_as
    SECURITY_TEST_RESULT ||--o{ SECURITY_FINDING : yields
    ASSESSMENT_VERSION ||--o{ COMPLIANCE_FINDING : produces
    COMPLIANCE_FINDING ||--o{ REMEDIATION : tracked_by
    ASSESSMENT_VERSION ||--o{ REPORT : publishes
```

## 5. Retention model (M-06, NFR-PRV-03 — proposals)

| Class | Applies to | Default | Tenant-configurable | After tenant deletion |
|---|---|---|---|---|
| R-TEN | Tenant, organization, user | Life of tenant | No | Logical delete; metadata in audit |
| R-ASM | Assessments, decisions, architecture, plans, findings, chat | Assessment cycle + 3 years | Yes (min cycle + 1 y) | Logical delete + crypto-shred (ADR-0024) |
| R-EVD | Evidence records, versions, chunks | Assessment cycle + 3 years | Yes | Logical delete + crypto-shred |
| R-RPT | Reports | 7 years | Yes (min 3 y) | Exported, then deleted |
| R-AUD | Audit events, memberships, authorizations, ownership proofs | 7 years | No | Reduced to non-content metadata, kept 7 years (ADR-0017) |
| R-LLM | LLM traces | 30 days | No (shorter allowed) | Crypto-shred |
| R-OPS | Jobs, outbox | 90 days | No | Deleted |
| R-COM | Subscription, usage | 7 years (financial records) | No | Retained for accounting, no evidence content |
| R-REF | Packs, rules, knowledge, prompts | Indefinite (history preserved) | — | Not tenant data |
| Checkpoints | LangGraph state | ≤ 30 days after workflow closure | No | Crypto-shred |
| Quarantine | Untrusted uploads | ≤ 24 h (pipeline and sweep; the S3 rule is a slower safety net, ADR-0010 amendments 5 and 10), unversioned, no backup | No | — |

Backups and snapshots expire within 35 days, which bounds every "deleted" claim (ADR-0024). Values need legal confirmation (NFR-OP-02).

## 6. Classification model

| Class | Meaning | Examples | Controls |
|---|---|---|---|
| Public | Published material | Marketing, public docs | None beyond integrity |
| Internal | Platform operational data | Pack metadata, usage, quotas | Authenticated access |
| Confidential | Customer business data | Assessments, findings, evidence metadata, reports | Tenant RLS + ABAC, tenant key for objects |
| Restricted | Customer technical detail and content | Architecture models (CDE maps), evidence content and chunks, chat, LLM traces, test results | Confidential controls + DLP before storage, column encryption where non-searchable, no export to logs, need-to-know |
| Prohibited (never stored) | PCI-prohibited and secret data | Full PAN (by default), SAD, PINs, PIN blocks, private/secret keys, passwords, tokens, production transaction payloads | Rejected or redacted by DLP before persistence (ADR-0010) |
| Licensed | Third-party copyrighted standards | Normative text, testing procedures | Licence-bound access; never returned beyond licence terms |

## 7. Integrity constraints (highlights)

- `tenant_id` of every child equals its parent's (composite foreign keys include `tenant_id`).
- `assessment_version.pins` reference existing published or superseded pack versions and rules-runtime versions; withdrawn versions cannot be newly pinned.
- `approval` rows with kind `granted` cannot be updated (trigger); supersession creates a new row in a new assessment version.
- `requirement_status` updates only through the transition-service role (DB grant), with a history row per change.
- `evidence_version` with trust level `T0_ai_generated_draft` cannot appear in a sufficiency rule's evidence set.
- `audit_event`: INSERT only for application roles.

## 8. Open items

| ID | Item |
|---|---|
| DM-O1 | Physical partitioning of `evidence_chunk` beyond ~1,000 tenants (ADR-0005) |
| DM-O2 | Retention values need legal confirmation (NFR-OP-02) |
| DM-O3 | Common Control Library structure depends on B-06 |
| DM-O4 | **Closed** (D-28): RDS. The choice affects storage and backup mechanics, not the logical model |
