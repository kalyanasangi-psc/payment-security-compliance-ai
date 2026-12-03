# ADR-0034 — Admin listener implementation (Phase 1): workforce sessions, operators, two-person admin requests

| Status | **Approved** 2026-12-02, amended the same day (amendment 1, below), by the product owner (approval of the increment 1.3c plan; chat choices: packs and tenants, second port in the same process, two-person install and withdraw, pack command dev/test only) |
|---|---|
| Refines | ADR-0009 §5 (workforce IdP), ADR-0011 rev 2 (admin listener), ADR-0028 (sessions, token types, step-up), ADR-0032 (WebAuthn), ADR-0033 §4 (interim operator command) |
| Sources | FR-IAM-09, FR-PACK-03/04/09/10, FR-TEN-01/06, TM-23, TM-26, TM-51, TM-58, review 1.4 M6 |

**Context.** Pack installation runs through an operator command with a self-asserted identity (review 1.4 M6), and tenants with their identity providers and platform-verified email domains exist only as fixtures. ADR-0009 and ADR-0011 require operators to authenticate through a workforce IdP and admin APIs to be reachable only on an admin listener.

**Decision.**
1. **Listener.** Core opens a second HTTP connector (`psc.admin.port`). A filter that runs before security answers 404 for admin paths (`/api/v1/admin/**`, `/api/v1/admin-auth/**`) on the customer port and for every other path on the admin port. Two security filter chains are selected by local port. In 1.7 the ALB maps the admin hostname (with stricter WAF and IP rules) to this port only.
2. **Workforce sessions.** A second OIDC registration (`workforce`, PKCE, BFF) with login and callback under `/api/v1/admin-auth/`. The session cookie is `__Host-psc-admin` on the admin port and `__Host-psc-session` on the customer port, chosen per request by port. The session principal is an `OperatorAuthentication`. The customer chain ends any session whose principal is not a tenant user, and the admin chain ends any session whose principal is not an operator, so one listener's session never works on the other. Operator sessions: idle 30 minutes, absolute 8 hours. Only the configured workforce issuer is accepted; the customer IdPs are never consulted on the admin port.
3. **Operators and roles.** Roles (`platform_admin`, `pack_operator`, `tenant_operator`) come from a configured group claim of the workforce IdP (group value → role mapping in configuration). No mapped group means no sign-in. A `platform_operator` row (issuer, subject, email, first and last seen) is created at first sign-in for attribution and credentials. Operators have no tenant memberships and no tenant context: an operator context holder carries operator id, roles and session, and the permission matrix gets an `OPERATOR` access kind. Customer roles never apply on the admin listener and operator roles never apply on the customer listener.
4. **Operator step-up.** The WebAuthn verification of ADR-0032 is shared through a credential-source abstraction. Operators have their own credentials and challenges (bound to the admin session). First-key enrolment needs a fresh workforce sign-in (`auth_time`), later keys need step-up, and recovery needs a second operator's step-up approval. Every admin write requires step-up (ADR-0028 §5); for operations with If-Match the binding body is `{ifMatch, request}` (ADR-0025 amendment 1).
5. **Two-person admin requests.** Pack install, pack withdrawal, tenant provisioning and changes to an IdP's verified domains are requests. One operator requests and a different operator with the needed role approves (with step-up). Requests expire after 24 hours, and decided requests never change (database trigger). The requester can never decide (database CHECK and service). For packs, neither the requester nor the approver may be the pack's author or one of its approvers. An approval re-runs every check (digest, signature, schemas, source register) before acting. Single-operator actions with step-up: raising an advisory (it only restricts), entitling and revoking a tenant's pack, source-register sync.
6. **Database access.** Everything the admin side touches uses a dedicated role `psc_admin` through its own connection pool and transaction manager. That covers operators, operator credentials and challenges, admin requests and admin idempotency, plus writes to platform pack tables, `tenant`, `identity_provider` and `invitation` (insert only, through policies scoped `TO psc_admin`). `psc_app` has no access to the operator and admin tables, so the customer-facing code path cannot read or plant operator credentials or requests. Admin actions are recorded in `platform_audit_event`. Tenant-affecting actions also write the tenant's `audit_event` and outbox event, and all of it is covered by the Merkle chains (ADR-0017 amendment 1).
7. **Tenant provisioning.** A provisioning request names the tenant (name, geography), its IdP (issuer, IdP key), the platform-verified email domains with an evidence note (the domain-verification procedure), and the first administrator's email. On approval, Core creates the tenant, the IdP and a pending `org_admin` invitation bound to that IdP in one transaction. Cells, tenant keys and quotas are recorded as not yet available (1.7).
8. **Pack command.** The ADR-0033 operator command remains for local bootstrap and tests only. It refuses to run unless the profile is `local` or `test`.

**Alternatives.** A separate admin application (rejected: a seventh deployment unit and duplicated configuration; ADR-0001). An operator directory managed in Core (rejected for Phase 1: IdP groups are the workforce source of truth; the row is only for attribution). Single-operator installs (rejected: TM-51).

**Security.** Closes the operator-identity part of review 1.4 M6: installs and withdrawals are attributable to two authenticated operators with hardware-backed step-up. The trusted pack keys, the artifact location and KMS-signed tokens stay with 1.7 IaC. Residuals: the listeners share one process and database (a Core compromise reaches both). Network separation of the admin hostname arrives with the ALB/WAF in 1.7.

**Requirement impact.** FR-IAM-09, FR-PACK-03/04/09/10, FR-TEN-01 (provisioning, partial), FR-TEN-06 (partial).

**Consequences.** Local runs and tests configure a second issuer on the mock IdP. Operators enrol a passkey on first sign-in. The OpenAPI admin operations change to request/approve pairs.

## Amendment 1 — Security review 1.3c (approved 2026-12-02)

| Status | **Approved** 2026-12-02 by the product owner (chat choices on review 1.3c: H1 fix now, M1 separate admin store, M3 definer functions, tar override) |
|---|---|

The independent review (`review/SECURITY_REVIEW_INCREMENT_1.3c.md`) showed that, as approved, a compromised workforce IdP could bootstrap two operators and satisfy the two-person rule by itself (H1). These changes replace the affected parts of §2, §4 and §6.

1. **Operator activation (replaces the enrolment part of §4).** `platform_operator.status` is `pending`, `active` or `disabled`, and is read from the database on every admin request. New operators are pending. So is an operator that enrols a first key again, after an approved credential reset or after losing every active key. A pending operator may only:
   - use its session (CSRF, who-am-I, logout);
   - enrol keys;
   - request its own activation (`adminRequestActivation`, step-up with the new key).

   A different, active `platform_admin` approves the activation. A disabled operator cannot sign in, and its sessions end on the next request.

   **Bootstrap.** The one exception is a one-time bootstrap. The workforce subject in `psc.admin.bootstrap-subject` (set by IaC) becomes active on its first key, under three conditions:
   - it holds `platform_admin`;
   - no operator is active;
   - no bootstrap has ever happened. A single-row `operator_bootstrap` table enforces this.

   **Credential reset.** An approved reset revokes the operator's keys, returns it to pending and ends its admin sessions.
2. **Admin sessions (replaces "one store" in §2).** The admin listener has its own Spring Session store, `ADMIN_SPRING_SESSION*`, reachable only by `psc_admin` through the admin pool. It also has its own deserialization allowlist, which admits the operator principal only. The customer store's allowlist no longer admits the operator principal.
3. **Provisioning writes (replaces the insert grants in §6).** `psc_admin` has no INSERT or UPDATE on `tenant`, `identity_provider`, `invitation`, `audit_event` or `outbox_event`. Two definer functions, `admin_provision_tenant` and `admin_change_idp_domains`, are the only write path, and they act only for a request that is:
   - pending and unexpired;
   - of their kind;
   - decided by an operator other than the requester.

   They take every value from the request's payload. A verified domain belongs to one IdP; a trigger enforces this for admin sessions.
4. **Approvals are atomic.** An approval and the action it performs (pack install or withdrawal, provisioning, reset, activation) commit in one admin transaction, together with their audit rows (written as `psc_admin`). An approval also requires the requester to still be active.
5. **Other hardening:**
   - canonical path matching for listener isolation;
   - the admin portal has its own WebAuthn RP id and origins (`psc.admin.webauthn.*`);
   - per-listener login throttling, and login requests bound to their listener;
   - withdrawals apply the pack author/approver separation;
   - workforce issuers are compared normalised, and startup fails if they equal the customer issuer;
   - the first administrator must use a verified domain;
   - column-level grants.

**Contract.**
- New operation `adminRequestActivation`.
- `Operator.status` added.
- `AdminRequest.kind` gains `operator_activation`.

6. **Approved roles and bound activations (re-review N-M1).** Activation approves the roles too: `approved_roles` is set to the roles the request named. Effective roles are the IdP groups intersected with the approved roles, so the IdP alone cannot raise a role. An active operator asks for a further role with the same request kind. Each activation request is bound to the operator's active key ids and `status_generation`, and a stale request fails. First-key enrolment is serialised per operator.
7. **What the database guarantees (re-review N-M2).** The provisioning functions require requester and decider to be different active operators with the approved role and an active key. They validate the payload and close the request themselves. They bound what a `psc_admin` write can look like (a new tenant; one IdP's domains). They cannot prove a human two-person decision against a stolen `psc_admin` credential, which can insert requests and change operator status; protecting that credential (IaC, 1.7) remains essential. By design, `psc_admin` still writes `pack_entitlement` and advisory review tasks into existing tenants (single-operator step-up actions).

**Residuals.**
- Pack principals are still matched as strings (review M5, a pack-format change for a later increment).
- `psc_pack_admin` login must be disabled outside local/test by IaC (M6, 1.7). Until then Core refuses to start, and re-checks every 5 minutes, unless the role is NOLOGIN without usable members and no other non-superuser login role writes pack tables (`PackAdminRoleGuard`). `psc_admin`'s direct pack writes and Core's `psc_owner` credential are removed by amendment 2.
- Roles still come from the session for up to 8 hours. Status is checked on every request, and disabling is immediate.
- A compromised workforce IdP can still sign in as an existing operator, but cannot act without that operator's hardware key, and cannot raise any operator's roles or create an operator able to act without a different key-holding platform_admin approving.
- A compromised `psc_admin` database credential defeats the two-person rule (see 7).

## Amendment 2 — Gated pack writes and migrations as a job (approved 2026-12-02)

| Status | **Approved** 2026-12-02 by the product owner (plan for the review 1.3c M6 follow-up; chat choice: database gate plus signature re-check) |
|---|---|

After amendment 1, `psc_admin` and `psc_owner` could still write the pack tables directly. Core held `psc_owner` because Flyway ran at start-up. Either credential could install, alter or withdraw a pack alone, outside the two-person rule of §5 and without an audit row.

1. **No direct pack writes for `psc_admin` (`V9__pack_write_gate.sql`).**
   - **Writes go through functions.** INSERT, UPDATE and DELETE on every pack table are revoked. `psc_admin` keeps SELECT, and every write goes through a `SECURITY DEFINER` function `admin_pack_*`.
   - **Each function needs a write grant.** The grant is a row in the owner-only table `pack_write_grant`. It is bound to the current transaction (id and start time), its kind, and its pack (and version or digest) where it has one. There is one grant per transaction. Each grant writes a `packWriteGranted` platform audit row as the owner, whatever the caller does, and so does each entitlement change (per tenant) and each change to a source-register entry's standard, name or status (with before and after values).
     - `admin_begin_pack_write(request, kind, decider, rationale)` is for install and withdrawal. It acts only for a pending, unexpired request of that kind, whose requester and decider are different operators who may act as pack operators (`admin_pending_request`). It takes the pack, version and digest from the request payload. There is one grant per request.
     - `admin_begin_pack_action(operator, action, pack, version)` is for the single-operator step-up actions of §5: advisory, entitlement, revocation and source-register sync. The operator must be able to act as a pack operator.
   - **What a grant allows.**
     - An install grant allows only its pack, its version with the approved digest, and that version's rows.
     - A withdrawal grant allows only `advisory → withdrawn` on its version.
     - An advisory grant allows only its version, and the state change, advisory row and review tasks happen as one unit.
     - An entitlement grant allows only its pack.

     Attribution is taken from the grant and the request, not from the caller: `installed_by` is the requester plus the decider; `raised_by` and `granted_by` are the acting operator.
   - **The request is closed by the write.** The write that completes an install or withdrawal closes the request as approved by the grant's decider, with the grant's rationale, as the provisioning functions do.
   - **Rollback.** A refusal rolls back to the change's savepoint, so the grant goes with it and the request is closed as failed, as before.
   - **Unchanged.** `create_advisory_review_tasks` is no longer executable by `psc_admin`; only the gated advisory function calls it. The dev/test role `psc_pack_admin` is unchanged (§8, review M6).
2. **What the database still cannot prove.** As in amendment 1 item 7, a stolen `psc_admin` credential can create a request and name two active operators, so the gate cannot prove a human two-person decision. What the gate guarantees:
   - every admin pack write is tied to a grant, a request or an acting operator, and the platform audit trail;
   - every write has the shape the grant allows.

   Against stolen credentials, the protection is the signature re-check before use (ADR-0033 amendment 2). Content that no trusted key signed is never used, however it got into the tables.
3. **Migrations as a separate job.**
   - **Core no longer migrates outside local/test.** `spring.flyway.enabled` is false except in the `local` and `test` profiles. Outside them, Core refuses to start when Flyway is enabled or an owner credential is configured (`spring.flyway.password`, `PSC_DB_OWNER_PASSWORD`).
   - **Core's roles are checked.** Outside local/test, Core also refuses to start when the application role, the admin role, or the audit-batch role (when its password is configured) is a superuser, or owns (or is a member of the owner of) objects in `psc`, whatever the owner is called. The application role is checked again every 5 minutes.
   - **Schema version check.** Core also refuses to start when the schema it reads as `psc_app` from `flyway_schema_history` is older than the newest migration it was built with (`SchemaVersionCheck`).
   - **The job.** `MigrateMain`, packaged as `migrateJar` and excluded from Core's `bootJar`, runs the migrations as `psc_owner` and exits. Running it as a Jenkins/Kubernetes job before each deployment is IaC (1.7).
   - **Guard.** `PackAdminRoleGuard` now allows only the table owner `psc_owner` as a non-superuser pack writer, including TRUNCATE and `pack_write_grant`. Only `psc_owner` and `psc_admin` may execute the gate functions.

**Residuals.**
- A stolen `psc_admin` credential can still change pack lifecycle state (advisory, withdrawal), entitlements and the source register within a grant's bounds. Each such grant is audited. The credential can also add audit rows through `record_pack_operator_audit`.
- One operator with step-up can change any source-register entry, including unblocking a blocked normative source. Two-person approval for `blocked → available` is open.
- Every start-up check is skipped under the `local` or `test` profile; refusing those profiles in a deployed environment is IaC (1.7).
- `psc_owner` owns the tables and can always write them. Protecting it, and keeping it only in the migration job, is IaC (1.7).
- `pack_write_grant` rows are kept, one per admin pack action; there is no purge yet.

