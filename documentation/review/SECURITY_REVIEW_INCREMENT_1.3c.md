# Security Review — Increment 1.3c (admin listener, workforce identity, two-person admin requests)

| Field | Value |
|---|---|
| Date | 2026-12-02 |
| Reviewer | `security-reviewer` subagent (independent, read-only; CLAUDE.md §8) |
| Scope | Branch `phase1/1.3c-admin-listener` on `1f7c1ac` (uncommitted): V7 migration, `identityaccess` listener/operator/step-up changes, `admin` module, `packregistry` administration, `tenancy` provisioning, configuration, tests |
| Result | 0 critical, 1 high, 8 medium, 10 low, 4 info. H1, M1, M3 fixed after product-owner approval (ADR-0034 amendment 1); M5 fixed after approval (ADR-0033 amendment 1); M6 interim control in Core, then the durable fix after approval (ADR-0034 and ADR-0033 amendment 2: gated pack writes, signature re-check before use, migrations as a job), IaC part in 1.7; the rest fixed |

The reviewer ran no code. It found no way to reach admin operations on the customer port or customer operations on the admin port, and no way to use one listener's session on the other. Fixes were verified by the tests named below.

## Findings and resolution

| ID | Finding | Resolution | Verified by |
|---|---|---|---|
| H1 | A compromised workforce IdP can create two operators who each self-enrol a key and then satisfy the two-person rule; a suspended key lets its owner self-enrol again (TM-51 residual understated) | Approved fix (ADR-0034 amendment 1): operator status checked per request; new operators and any first-key re-enrolment are pending until a different active platform_admin approves `operator_activation`; one-time IaC-configured bootstrap (`operator_bootstrap` singleton); reset returns the operator to pending | `aNewOperatorActsOnlyAfterAnotherPlatformAdminActivatesIt`, `theFirstPlatformAdminIsBootstrappedOnceOnly`, `anOperatorsKeysAreResetOnlyByTwoOtherPlatformAdmins` |
| M1 | Operator sessions are stored in the session tables `psc_app` can read and write; operator roles are trusted from the session | Approved fix: `ADMIN_SPRING_SESSION*` store via the admin pool (psc_admin only), own filter and allowlist (operator principal only; customer allowlist no longer admits it); operator status read per request | `aSessionOfOneListenerNeverWorksOnTheOther`, `theAdminRoleReachesOnlyItsTables` |
| M2 | An approval and the pack action it performs commit separately; a killed connection or pool exhaustion leaves request and pack state inconsistent | Approvals run the pack install/withdraw inside the deciding transaction (`PackOperator.joining`, savepoints; refusals audited in the same transaction) | `AdminOperationsTest` (install, withdraw) |
| M3 | `psc_admin` may insert IdPs, invitations, tenant audit and outbox rows for any tenant | Approved fix: direct grants removed; `admin_provision_tenant` / `admin_change_idp_domains` act only for a pending two-person request of their kind, decided by another operator, with values from its payload | `tenantProvisioningCreatesTheTenantIdpAndFirstAdministrator` (direct writes denied; forged and self-decided requests refused) |
| M4 | A verified domain can be claimed by several IdPs | Refused at request and approval (`DOMAIN_IN_USE`); database trigger for `psc_admin` with an advisory lock | `tenantProvisioningCreatesTheTenantIdpAndFirstAdministrator` |
| M5 | Pack author/approver SoD is a free-form string match and can fail open | Fixed after product-owner approval (ADR-0033 amendment 1): principals `email:<address>` / `workforce:<subject>` (schema v0.3 and SDK `PRINCIPAL_FORMAT`); operators carry namespaced identities; SoD per acting operator at request and approval for install and withdrawal; `SOD_UNVERIFIABLE` when the pack names e-mail principals and the operator has no verified e-mail | `packAuthorsAndApproversCanNeitherRequestNorApprove`, `PackRegistryTest.invalidContentBlockedSourcesAndApproverInstallersAreRefused`, `PackValidatorTest.principalsAreNamespacedAndComparedCanonically` |
| M6 | The dev-only pack command is gated by an environment variable only | Interim control (see the M6 section): Core refuses to start, and re-checks every 5 min, outside local/test unless `psc_pack_admin` is NOLOGIN without usable members and no other non-superuser login role writes pack tables; the command always connects as `psc_pack_admin` and is excluded from the production jar. IaC (1.7) creates the role NOLOGIN | `PackAdminRoleGuardTest`, `PackOperatorMainTest` |
| M7 | Admin audit rows are written after the admin transaction, through `psc_app` | `AuditLog.recordAdmin` writes as `psc_admin` inside the admin transaction (requests, decisions, key registration, suspension) | Admin suites |
| M8 | Login throttle never applied on the admin port; one pending-login cap for both listeners | Throttle takes the login path and listener; login requests tagged with their listener (own cap, usable only on that listener) | `AdminListenerTest` |
| L1 | Path isolation matched the undecoded URI | Canonical matching (path parameters removed, decoded, slashes collapsed, lower-case) | `encodedAndCaseVariantsOfAdminPathsStayOnTheAdminListener` |
| L2 | Operator roles are frozen for up to 8 hours; a reset does not end the target's sessions | Status read per request (disabled ends the session at once); an approved reset ends the target's admin sessions. Roles still from the session (≤ 8 h): residual | `aNewOperatorActsOnlyAfterAnotherPlatformAdminActivatesIt`, reset test |
| L3 | A session presented on the wrong listener was destroyed; the test accepted either outcome | Foreign principal is anonymous on that listener; session kept; test asserts 200 for both genuine sessions | `aSessionOfOneListenerNeverWorksOnTheOther` |
| L4 | Weak workforce-issuer refusal | Normalised comparison at request and approval; issuer must be absolute https (loopback http for development); startup fails if the workforce and customer issuers are equal | `tenantProvisioningCreatesTheTenantIdpAndFirstAdministrator` |
| L5 | Broad UPDATE grants on operator tables | Column grants only for the columns written | Full suite |
| L6 | One WebAuthn origin allowlist for both portals | `psc.admin.webauthn.{rp-id,origins}`; operator keys from the customer origin are refused | `adminWritesNeedStepUpAndTheRightRole` |
| L7 | No purge of operator challenges or admin idempotency rows; idempotency race | Key reserved before the action (409 while in progress, released on failure); per-operator purge of rows older than a day and challenges expired over an hour | Admin suites |
| L8 | Withdrawal skipped the pack author/approver check | Same check on withdrawal, from the stored pack files | `advisoryAndWithdrawalOfAnInstalledVersion` |
| L9 | First administrator outside the verified domains; vanished IdP gave 500 | `FIRST_ADMIN_DOMAIN` refusal; vanished IdP is a refusal | `tenantProvisioningCreatesTheTenantIdpAndFirstAdministrator` |
| L10 | Customer step-up endpoint accepted admin action names | Admin actions excluded | Code review |
| I1 | Pack operator id pattern refused `\|` and `:` in IdP subjects | Pattern widened | Code review |
| I2 | `OperatorContextHolder.bind` is public | Open: architecture rule to limit callers | — |
| I3 | ERROR dispatches on the admin port return 404 | Recorded (intended: no information on the admin port) | — |
| I4 | Test gaps | `psc_app` denial on all operator tables added; concurrency/timeout of approvals not tested | `theAdminRoleReachesOnlyItsTables` |

## Related fix (same increment)

`make ci` failed at the Trivy SCA gate on 16 HIGH CVEs in `tar` 7.5.24, a transitive dependency of the dev-only licence-gate tool. These CVEs were published after the 1.3b run. With product-owner approval, `tools/licence-gate/package.json` pins `tar` to 8.0.2 through npm `overrides`. The licence is unchanged (BlueOak-1.0.0, allowed). After the change the licence gate runs and SCA is clean. No gate was weakened.

## Re-review (independent, read-only, 2026-12-02)

The re-review confirmed M1, M2, M4, M7, M8, L1–L6, L8–L10 and I1 as fixed. It found H1, M3 and L7 only partly fixed, and the record and ADR claimed more than the code did. No new critical or high items. The follow-up fixes are below; they were verified by the tests named (`make ci`).

| ID | Finding | Resolution | Verified by |
|---|---|---|---|
| N-M1 | Two-person rule still fell to one key-holding operator plus a compromised IdP: roles came only from IdP groups (role escalation), stale activation requests could activate a later key, concurrent first-key enrolments could both skip step-up | `platform_operator.approved_roles` set at activation; effective roles = IdP groups ∩ approved roles, so raising a role is another activation approved by a different platform_admin. Activation requests bind the requested roles, the active key ids and `status_generation` (incremented on every status change); a stale request fails (`ACTIVATION_STALE`). Enrolment locks the operator row and recounts active keys in the insert transaction (`ENROLMENT_CONFLICT`) | `identityProviderGroupsAloneNeverRaiseAnOperatorsRoles`, `aNewOperatorActsOnlyAfterAnotherPlatformAdminActivatesIt` |
| N-M2 | Definer functions accepted forged requests and any caller-supplied decider; no payload validation in SQL; a request could be executed more than once | Functions require requester and decider to be different active operators with the approved `tenant_operator` role and an active key (`admin_operator_may_act`). They validate the payload: domains 1–20 distinct lower-case DNS names; name, geography, IdP key and issuer form; first administrator in a verified domain. They close the request themselves (approved, decider, rationale, result), so it runs once. Record and ADR corrected: these bound the shape of any write, but cannot prove a human two-person decision against a compromised `psc_admin` credential, which can insert requests and change operator status | `tenantProvisioningCreatesTheTenantIdpAndFirstAdministrator` (forged request with a non-operator decider refused; self-decided refused) |
| N-L1 | Idempotency race: a failed concurrent attempt could release another request's reservation | Reservation is an atomic insert carrying a per-request token; only the inserting request runs; release and completion use the token | Admin suites (no concurrency test) |
| N-L2 | Domain trigger keyed on the literal login name; a domain race surfaced as a 500 | Trigger fires for any login that is a member of `psc_admin` (`pg_has_role`). The race still rolls back the whole decision as a 500 (request stays pending, nothing written): recorded | `tenantProvisioningCreatesTheTenantIdpAndFirstAdministrator` |
| N-L3 | Decider's status and roles not re-checked inside the decision transaction | `mayAct` re-reads status, approved role and an active key with `FOR SHARE` inside the decision; the requester is checked the same way | Admin suites |
| N-L4 | Admin-store isolation relied on Spring Session's internal "already filtered" marker | Fail-closed filter after both session filters: on each port the request must be served by that port's store, or it is refused | `aSessionOfOneListenerNeverWorksOnTheOther` |
| N-L5 | Transient SQL errors permanently failed a two-person request | Database failures in pack operations (`DATABASE_ERROR`) roll back the decision; only business refusals mark a request failed | Code review |
| N-L6 | Admin WebAuthn origins could overlap the customer's | Startup fails if any admin origin is also a customer origin | Startup in every integration test |
| I-a | Two issuer normalisations | One helper (`shared.security.Issuers`: case, default port, trailing slash) for comparisons between configured and requested issuers; token `iss` checks stay exact, as OIDC requires | Admin suites |
| I-b | Bootstrap matched subject only | Issuer + subject | `theFirstPlatformAdminIsBootstrappedOnceOnly` |
| I-c | `psc_admin` still writes `pack_entitlement` and advisory review tasks into existing tenants | By design: single-operator step-up actions (ADR-0034 §5); listed in amendment 1 as the exceptions | — |
| I-d | Admin pool of 4 can be exhausted by long approvals | Availability only; pool sizing and role limits with IaC (1.7) | — |
| I-e | Admin login requests in `oauth_login_request` (writable by `psc_app`) | Encrypted, listener-tagged, single-use: recorded | — |
| I-f | Operator id pattern lacked `_` | Added | Code review |


## Re-review 2 (independent, read-only, 2026-12-02, on commit `9df5935`)

The reviewer found nothing critical or high. It confirmed N-M2, N-L1–N-L4, I-b and I-f as fixed. N-M1, N-L5, N-L6 and I-a were fixed with the caveats below. Its answers on pending-operator reach, activation binding, the definer functions, idempotency, the session-store check and database-error rollback found no further issue. The fixes below were made after commit `9df5935`; the Flyway V8 migration holds the database part.

| # | Finding | Resolution | Verified by |
|---|---|---|---|
| 1 (medium) | Activation compared key ids as lists sorted differently by PostgreSQL (unsigned) and Java (signed): many operators with two keys could never be activated | Compared as sets | `anOperatorWithSeveralKeysCanBeActivated` (fixed ids on both sides of 0x80; fails with the old comparison) |
| 2 | A key enrolled with step-up could survive a reset approved during the request | Under the operator lock the enrolment re-checks the key count, that the step-up key is still active, and that the status generation is unchanged (`ENROLMENT_CONFLICT`) | `concurrentFirstKeyEnrolmentsRegisterOneKeyWithoutStepUp` |
| 3 | Status generation was maintained by application code only | Trigger (V8) increments it on every change of status or approved roles and ignores written values; `psc_admin` lost its grant on the column | Admin suites (fixture status changes now also invalidate requests) |
| 4 | A decision rolled back by a database failure left no audit; deterministic SQL errors gave 500 until expiry | Rolled-back decisions are recorded in their own transaction (`not_completed`); constraint (23xxx) and `psc:` (P0001) errors in pack operations are refusals (`DATABASE_REFUSED`), other database errors roll back | Admin suites |
| 5 | Idempotency reservation stuck at 409 if the process dies after the action commits; token lookup unindexed | Index on the token (V8). Recorded: after such a crash the key answers 409 for up to a day; the client uses a new key (decisions and requests are protected by their own state) | `oneIdempotencyKeyRunsTheActionOnce` (6 concurrent requests, one action; fails without the reservation) |
| 6 | Pending operator's context carried its unapproved IdP roles | Pending operators have no effective role; bootstrap checks the IdP roles | Admin suites |
| 7 | `admin_valid_domains` executable by PUBLIC; regex relies on `standard_conforming_strings`; SQL email check weaker than Java's | Revoked from PUBLIC (V8). Recorded: `standard_conforming_strings` is on (PostgreSQL default, and Flyway runs with it); the SQL email check only matters for forged requests, which are bounded by the other function checks | — |
| 8 | Origin disjointness used exact strings | Compared normalised | Startup in every integration test |
| 9 | Cross-approvals of each other's role raises can deadlock | Recorded: PostgreSQL aborts one (500); a retry succeeds; availability only | — |
| 10 | "One helper" overstated | Record corrected (I-a row) | — |
| 11 | Test gaps | Added `AdminConcurrencyTest` (idempotency race, enrolment race, racing approvers) and the multi-key activation test; N-L3 locking and N-L5 rollback remain covered by code review only | `AdminConcurrencyTest` (3) |

## M5 change review (independent, read-only, 2026-12-02)

The reviewer found the install path sound: canonicalisation, the per-operator fail-closed rule, identical regexes in the schema and in Java, no ReDoS, and requester identities set server-side. Its findings were fixed as follows (`make ci`).

| # | Finding | Resolution | Verified by |
|---|---|---|---|
| M-1 | Withdrawal of a version with stored un-namespaced principals (installed before the change) matched nothing and passed | Stored principals that are not valid are marked unverifiable; no principals or any unverifiable → `SOD_UNVERIFIABLE` | `PackSeparationTest.principalsThatCannotBeComparedFailClosed` |
| L-1 | Unicode case folding (KELVIN SIGN → "k") could turn a non-ASCII e-mail into another person's identity | Principals and IdP e-mails must be ASCII before any folding; a non-ASCII e-mail counts as no verified e-mail | `PackValidatorTest.principalsAreNamespacedAndComparedCanonically` |
| L-2 | An out-of-format IdP value blocked every pack action for that operator | The e-mail identity is added only when it is a valid principal; an invalid workforce subject refuses sign-in (audited) | Admin suites |
| L-3 | Withdrawal requests had no request-time SoD check | `PackAdministration.checkWithdrawal` at request time (approval still re-checks) | `advisoryAndWithdrawalOfAnInstalledVersion` (author refused at request) |
| L-4 | Workforce principals unbound to an issuer; fail-closed covered e-mail only | Fail closed for every principal kind the pack names; issuer binding recorded as a residual (ADR-0033 amendment 1) | `PackSeparationTest.eachPrincipalKindNeedsAnIdentityOfThatKind` |
| L-5 | Dev command attribution pattern stricter than the principal format | `%` allowed; the 128-character limit of `installed_by` remains (dev/test only, fails closed) | — |
| I-1 | Stale Javadoc on `OperatorContext.identities` | Updated | — |
| I-2, I-3 | Attribution format and personal data (verified e-mails) in immutable audit details and request payloads | Recorded for the privacy and security owner (ADR-0033 amendment 1 residuals) | — |
| I-4 | Sessions and pending requests from before the change fail closed | Recorded: operators sign in again; old pending requests expire (24 h) | — |

## M6 interim control and its review (independent, read-only, 2026-12-02)

There is no IaC yet (1.7). The interim control lives in Core (`PackAdminRoleGuard`). Outside the `local` and `test` profiles, Core refuses to start unless all of the following hold:
- `psc_pack_admin` cannot log in;
- no role can SET or inherit it. An admin-only membership, which PostgreSQL 16+ gives a non-superuser creator such as an RDS master user, is accepted only for the IaC role named in `psc.db.role-admin`;
- no non-superuser login role other than `psc_owner` and `psc_admin` can write the platform pack tables;
- no non-superuser login role belongs to `pg_write_all_data` or bypasses RLS.

The checks run again every 5 minutes and log at ERROR. The pack command always connects as `psc_pack_admin` (no user override), and `PackOperatorMain` is excluded from the boot jar.

The reviewer found no fail-open in the guard logic. Its findings:

| # | Finding | Resolution |
|---|---|---|
| Medium-1 | The PostgreSQL 16+ creator membership would refuse start-up on RDS | Only SET/INHERIT memberships are refused; an admin-only membership is accepted for the configured IaC role only (`PackAdminRoleGuardTest`) |
| Medium-2 | `psc_admin` and `psc_owner` hold the same pack writes; the dev command could connect as them | The command is pinned to `psc_pack_admin`; the guard bounds the writers to `psc_owner` and `psc_admin`. **Residual:** a stolen `psc_admin` or `psc_owner` credential can still write pack tables alone. Durable fix (pack writes through definer functions that require an approved two-person request, as for tenant provisioning; migrations in a separate job so Core pods never hold `psc_owner`) is for 1.7 or an ADR amendment |
| Low-1 | Checked only at start-up | Re-check every 5 min, logged at ERROR; IaC to add pgaudit role logging and alarms (1.7) |
| Low-2 | The profile skip is caller-controlled | Recorded for 1.7: a database-side "deployed" marker written by IaC, and a CI lint that deployed manifests never activate `local`/`test` |
| Low-3 | The dev command shipped in the production jar | Excluded from the boot jar (verified by listing the jar) |
| Low-4 | Test gaps | Admin-only vs SET members, writer allowlist, `pg_write_all_data` and BYPASSRLS cases added; profile wiring by code review |
| Info | Catalog names unqualified; comment overstated | `pg_catalog.` qualified; comment corrected |

**For IaC and CI (1.7):**
- create `psc_pack_admin` NOLOGIN with no password and no SET/INHERIT members, and set `psc.db.role-admin`;
- run migrations as a separate job;
- give the RDS master user break-glass use only;
- add a post-apply catalog assertion job that runs the same checks;
- check that `PackOperatorMain` is absent from the production image.

## M6 follow-up: gated pack writes, signature re-check, migrations as a job (2026-12-02)

The product owner approved the durable fix for the Medium-2 residual above ("gate + signature re-check"):
- `V9__pack_write_gate.sql` revokes `psc_admin`'s pack writes. Every admin pack write now goes through `admin_pack_*` definer functions that need a per-transaction write grant: `admin_begin_pack_write` for two-person install and withdrawal, `admin_begin_pack_action` for single-operator step-up actions.
- Core re-verifies each pack version against its signature and trusted keys before use (`PackIntegrity`).
- Migrations run as a separate job (`MigrateMain`, `migrateJar`). Outside local/test, Core refuses to start with Flyway enabled, with an owner credential, or with an owner-like role.

Full detail is in ADR-0034 amendment 2 and ADR-0033 amendment 2.

**Independent review (read-only):** 0 critical, 0 high, 2 medium, 8 low, 6 info. **Re-review:** M1, M2 and L1 partly fixed, the rest fixed, nothing new above Low. The remaining gaps were then closed. **Second re-review:** M1, M2 and L1 fixed, no regressions; one new Low (N1: source-register standard and name changes were not audited) and three info items (N2: the audit-batch role is checked only when its password is configured; N3: the 5-minute owner check was skipped when the pack-role check failed; N4: lifecycle transitions re-verified only after writing). N1, N3 and N4 fixed; N2 recorded in the ADR wording. **Final check:** fixes confirmed, no regressions, nothing blocking. One open design point: an assessment pinned to a version that fails verification cannot be cancelled (recorded in ADR-0033 amendment 2). Addressed on 2026-12-05 by ADR-0033 amendment 3 (approved 2026-12-05): such an assessment can be read, listed and cancelled, and nothing else. Independent review of that change: 0 critical, 0 high, 1 medium (a failing version was fully re-checked and logged on every list read; fixed with a one-minute failure cache and one ERROR log per key), 2 low (audit-once not tested: test added; the non-throwing check could be misused: documented as display-only and package-private), 1 info (unchanged response order).

| # | Finding | Resolution |
|---|---|---|
| M1 | Gated writes wrote no audit row, so a stolen credential could skip the audit trail | Owner-written `packWriteGranted` row per grant. Re-review: the per-tenant and per-source effect was not recorded, so an owner-written row now also records each entitlement change (per tenant) and each source-status change |
| M2 | The owner-credential check looked only at Flyway properties, not at the roles Core connects as | Start-up refuses an application or admin role, or an audit-batch role whose password is configured, that is a superuser or owns, or is a member of the owner of, `psc` objects (any owner name). The application role is re-checked every 5 minutes (`SchemaVersionCheckTest`) |
| L1 | Revocation only on catalogue calls | Every transition, acceptance and scope proposal re-verifies the pinned version. **Residual:** `GET /packs` lists versions without re-verifying them |
| L2 | Several grants per transaction were ambiguous | One grant per transaction (unique index) |
| L3 | Grants bound to the transaction id only | Also bound to the transaction start time |
| L4 | Advisory was in two calls; attribution came from the caller | One `admin_pack_raise_advisory` unit; attribution from the grant and the request |
| L5 | The decider was not bound to the request's close | The completing write closes the request as the grant's decider, with its rationale |
| L6 | Any registered rules runtime could be pinned | Only runtimes Core ships, with matching digests |
| L7 | Canonicalisation errors escaped the alert | Caught and treated as an integrity failure, with the log and audit |
| L8 | Guard missed TRUNCATE, the grant table and gate EXECUTE | All three checked (`PackAdminRoleGuardTest`) |
| Info | Unused fields; NULL-unsafe comparison; one-operator unblock of a source; profile bypass; test gaps; misleading audit rows possible via `record_pack_operator_audit` | Fields dropped; function replaced; the unblock and profile items recorded as residuals (ADR-0034 amendment 2); tests added |

**Negative checks (run once, reverted):**
- Removing the "no grant" refusal from `pack_current_grant` makes 2 of the gate tests fail.
- Skipping the signature step in `PackIntegrity` makes the other-key and untrusted-key tests fail.

