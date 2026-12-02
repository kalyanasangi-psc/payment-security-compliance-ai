# Security Review — Increment 1.3c (admin listener, workforce identity, two-person admin requests)

| Field | Value |
|---|---|
| Date | 2026-12-02 |
| Reviewer | `security-reviewer` subagent (independent, read-only; CLAUDE.md §8) |
| Scope | Branch `phase1/1.3c-admin-listener` on `1f7c1ac` (uncommitted): V7 migration, `identityaccess` listener/operator/step-up changes, `admin` module, `packregistry` administration, `tenancy` provisioning, configuration, tests |
| Result | 0 critical, 1 high, 8 medium, 10 low, 4 info. H1, M1, M3 fixed after product-owner approval (ADR-0034 amendment 1); M5 open, M6 for 1.7; the rest fixed |

The reviewer ran no code. It found no way to reach admin operations on the customer port or customer operations on the admin port, and no way to use one listener's session on the other. Fixes were verified by the tests named below.

## Findings and resolution

| ID | Finding | Resolution | Verified by |
|---|---|---|---|
| H1 | A compromised workforce IdP can create two operators who each self-enrol a key and then satisfy the two-person rule; a suspended key lets its owner self-enrol again (TM-51 residual understated) | Approved fix (ADR-0034 amendment 1): operator status checked per request; new operators and any first-key re-enrolment are pending until a different active platform_admin approves `operator_activation`; one-time IaC-configured bootstrap (`operator_bootstrap` singleton); reset returns the operator to pending | `aNewOperatorActsOnlyAfterAnotherPlatformAdminActivatesIt`, `theFirstPlatformAdminIsBootstrappedOnceOnly`, `anOperatorsKeysAreResetOnlyByTwoOtherPlatformAdmins` |
| M1 | Operator sessions are stored in the session tables `psc_app` can read and write; operator roles are trusted from the session | Approved fix: `ADMIN_SPRING_SESSION*` store via the admin pool (psc_admin only), own filter and allowlist (operator principal only; customer allowlist no longer admits it); operator status read per request | `aSessionOfOneListenerNeverWorksOnTheOther`, `theAdminRoleReachesOnlyItsTables` |
| M2 | An approval and the pack action it performs commit separately; a killed connection or pool exhaustion leaves request and pack state inconsistent | Approvals run the pack install/withdraw inside the deciding transaction (`PackOperator.joining`, savepoints; refusals audited in the same transaction) | `AdminOperationsTest` (install, withdraw) |
| M3 | `psc_admin` may insert IdPs, invitations, tenant audit and outbox rows for any tenant | Approved fix: direct grants removed; `admin_provision_tenant` / `admin_change_idp_domains` act only for a pending two-person request of their kind, decided by another operator, with values from its payload | `tenantProvisioningCreatesTheTenantIdpAndFirstAdministrator` (direct writes denied; forged and self-decided requests refused) |
| M4 | A verified domain can be claimed by several IdPs | Refused at request and approval (`DOMAIN_IN_USE`); database trigger for `psc_admin` with an advisory lock | `tenantProvisioningCreatesTheTenantIdpAndFirstAdministrator` |
| M5 | Pack author/approver SoD is a free-form string match and can fail open | Open (pack-format change, later increment): namespaced pack principals tied to the workforce issuer, fail closed when unresolved | — |
| M6 | The dev-only pack command is gated by an environment variable only | Recorded for 1.7: `psc_pack_admin` NOLOGIN outside local/test (IaC) plus a CI check; the profile check is a guard against mistakes only | `PackOperatorMainTest` |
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
| I-a | Two issuer normalisations | One helper (`shared.security.Issuers`): case, default port, trailing slash | Admin suites |
| I-b | Bootstrap matched subject only | Issuer + subject | `theFirstPlatformAdminIsBootstrappedOnceOnly` |
| I-c | `psc_admin` still writes `pack_entitlement` and advisory review tasks into existing tenants | By design: single-operator step-up actions (ADR-0034 §5); listed in amendment 1 as the exceptions | — |
| I-d | Admin pool of 4 can be exhausted by long approvals | Availability only; pool sizing and role limits with IaC (1.7) | — |
| I-e | Admin login requests in `oauth_login_request` (writable by `psc_app`) | Encrypted, listener-tagged, single-use: recorded | — |
| I-f | Operator id pattern lacked `_` | Added | Code review |

No second independent re-review of these follow-up fixes has been run.
