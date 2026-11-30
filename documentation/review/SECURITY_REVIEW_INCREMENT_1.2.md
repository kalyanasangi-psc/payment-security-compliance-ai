# Security Review — Increment 1.2 (tenancy, identity, sessions, RLS, audit)

| Field | Value |
|---|---|
| Date | 2026-11-30 |
| Reviewer | `security-reviewer` subagent (independent, read-only; CLAUDE.md §8) |
| Scope | Working tree of branch `phase1/1.2-tenancy-identity`: migrations V1–V2, `shared/**`, `identityaccess/**`, `tenancy/**`, `audit/**`, configuration, tests |
| Baseline | SECURITY_ARCHITECTURE, THREAT_MODEL, ADR-0008, 0009, 0017, 0021, 0028 |
| Result | 0 critical, 0 high, 7 medium, 7 low, test gaps — **all resolved below** (except items explicitly deferred) |

The reviewer had no shell access; findings were reasoned from code. Fixes were verified by tests that were run (see IMPLEMENTATION_STATUS, increment 1.2).

## Findings and resolution

| ID | Finding | Resolution | Verified by |
|---|---|---|---|
| M1 | `user_memberships(user_id)` let `psc_app` read any user's cross-tenant memberships; `app_user` readable without RLS | Function takes no parameter and reads `app.user_id` (set by the transaction manager from the session); `app_user` has FORCE RLS (`tenant_scoped_users`): self, active-tenant members, or users of the active tenant's IdPs; inserts only for the active tenant's IdPs | `IdentityDatabaseTest` (4 tests) |
| M2 | `is_home` (the step-up control for tenant switch) unconstrained | Partial unique index (one home per user); trigger allows home only in the user's IdP tenant; `user_memberships()` recomputes home from the IdP tenant | `IdentityDatabaseTest.homeMembershipOnlyInTheUsersIdpTenantAndOnlyOnce` |
| M3 | Product scope failed open (`[]`, unknown keys → tenant-wide) | Explicit scope `{"type":"tenant"}` / `{"type":"products","productIds":[…]}` enforced by CHECK (with `coalesce`, since CHECK passes on NULL — found by the new test); `TenantContext.tenantWide` explicit; unparseable → no products | `IdentityDatabaseTest.membershipScopeMustBeExplicit`, `ApiIsolationTest` |
| M4 | Audit and member lists ignored membership scope | Both require a tenant-wide membership (`SCOPE_TOO_NARROW`) | `ApiIsolationTest.productScopedAuditorCannotListTenantWideAuditOrMembers` |
| M5 | Anonymous callbacks wrote unbounded insert-only platform audit rows with attacker-chosen reason strings | Callbacks with no matching login request are logged, not audited; audited reasons from a fixed allowlist (`other` otherwise) | `SessionFlowTest.callbackWithoutBindingCookieFailsAndIsNotAudited` |
| M6 | `oauth_login_request` floodable; purge on request path | Global cap of pending sign-ins (429 `LOGIN_THROTTLED`, default 10 000); purge moved to a scheduled bounded job. Per-IP rate limit on `/api/v1/auth/*` is an edge control (WAF, LLD §30) — **deferred to 1.7** | `LoginThrottleTest` |
| M7 | Issuer-claim IdP resolver had no production guard | Resolver and `LocalDevEncryptor` start only with the `local` or `test` profile (allowlist) | `GuardrailUnitTest`, `LocalDevEncryptorTest` |
| L1 | Failed sign-in could leave an OIDC token in the session | Database errors during admission end the session (`LOGIN_FAILED`); `TenantContextFilter` ends any session whose principal is not `PscAuthentication` | Code review; existing denial tests |
| L2 | Tenant switched inside an open transaction would use the old DB tenant | `TenantJdbc` refuses statements when the bound tenant differs from the transaction's tenant | `TenantJdbcGuardTest` |
| L3 | Java deserialization of session attributes | `springSessionConversionService` with an `ObjectInputFilter` allowlist (security context, `PscAuthentication`, CSRF token, bytes, basic JDK types) | `GuardrailUnitTest` |
| L4 | Concurrent idempotency → 500; no retention | Duplicate key → 409 `IDEMPOTENCY_KEY_IN_PROGRESS` (action rolled back); 24 h retention via scheduled purge. `switchActiveMembership` keeps the contract's header; the operation is naturally idempotent | Code review (concurrency test not added — timing-dependent) |
| L5 | Refresh transport errors → 500 | `RestClientException` also revokes the session (401) | Code review (IdP outage not simulated) |
| L6 | Redirect URI / HSTS / logout cookie behind TLS termination | `PSC_OIDC_REDIRECT_URI` per environment; `server.forward-headers-strategy: native`; logout clears the cookie with `Secure; HttpOnly; SameSite=Strict`. HSTS at the edge — **1.7** | Code review |
| L7 | Tenant switch audited only in the source tenant | Also audited in the target tenant | Code review |
| Tests | Gaps listed by the reviewer | Added: login binding (missing/foreign cookie, replay, expiry), PKCE/nonce, real session replacement on re-login, home switch, suspended tenant, scoped audit/member lists, stricter schema guard (no extra policies for `psc_app`/PUBLIC, definer function hygiene, privileges), FR-IAM-02 role × operation matrix | 75 backend tests pass |

## Not covered / deferred

- Concurrent idempotency race and IdP refresh failure are not exercised by tests (timing/outage simulation).
- Refresh-token reuse detection and `jti` denylist (ADR-0028 §2), KMS envelope encryption, Cognito IdP resolver, WAF per-IP limits and HSTS: increment 1.7.
- WebAuthn step-up: increment 1.2b (operations fail closed with `STEP_UP_REQUIRED`).
