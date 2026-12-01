# Security Review — Increment 1.2b (WebAuthn step-up, enrolment, recovery, grants, guests)

| Field | Value |
|---|---|
| Date | 2026-12-01 |
| Reviewer | `security-reviewer` subagent (independent, read-only; CLAUDE.md §8). A first attempt ended on a network error and was re-run. |
| Scope | Working tree of branch `phase1/1.2b-step-up` on `dfdf9cf`: V3 migration, `identityaccess/internal/{stepup,credentials}/**`, membership grants, session switch, outbox, tests |
| Baseline | ADR-0032, ADR-0028 §5–6, ADR-0009 rev 3/4, THREAT_MODEL (TM-01, TM-48), OpenAPI |
| Result | 0 critical, 2 high, 3 medium, 7 low, test gaps. No step-up bypass or replay/session-binding flaw found. **All resolved** (H2 by a product-owner design decision); deferred items listed below |

The reviewer had no shell access. Fixes were verified by tests that were run, and the high-severity fixes by negative checks (fix removed → test fails → fix restored).

## Findings and resolution

| ID | Finding | Resolution | Verified by |
|---|---|---|---|
| H1 | A product-scoped `org_admin` could grant, revoke and decide recoveries | Grant, revoke, recovery list/decision, invitation cancellation and their challenges require a tenant-wide membership; `org_admin` cannot be granted with a product scope; last-admin counts tenant-wide admins | `ScopedAdministratorTest` (3); negative check |
| H2 | Guest invitations bound to an email any IdP can assert → cross-tenant takeover | **Decision (product owner): verified email domains per IdP.** `identity_provider.verified_domains`; invitations usable only for a verified domain of the guest's own IdP and while the granting admin is still an active tenant-wide admin. ADR-0032 rev 1; new TM-59 | `MembershipGuestTest.anotherIdpAssertingTheSameEmailCannotClaimTheInvitation`; negative check |
| M1 | "Fresh sign-in" was session creation, not IdP re-authentication | Freshness uses the IdP `auth_time` kept in the session; `GET /auth/login?reauth=true` sends `max_age=0`, `prompt=login`; no `auth_time` → no first key / recovery enrolment | `EnrolmentTest` (2), `EnrolmentWindowTest` |
| M2 | Step-up audit evidence incomplete; challenge rows purged | Audit details carry credential, challenge, action, resource type/id and digest | `StepUpVerificationTest.validAssertionApprovesTheOperation` |
| M3 | Recovery-approval function trusted Core only | Function checks an active tenant-wide `org_admin` approver and the requester's active home membership | `IdentityDatabaseTest.recoveryApprovalFunctionRequiresAnActiveTenantWideAdministrator` |
| L1 | Concurrent first/recovery enrolments | Per-user advisory lock before the path check | `EnrolmentTest.concurrentFirstRegistrationsAdmitOnlyOneKey` |
| L2 | Last-admin / last-key races; counter could decrease; silent suspension | Per-tenant and per-user advisory locks; `GREATEST` counter update; suspension audited + outbox `webauthn_credential.suspended` | `StepUpVerificationTest.counterRegressionSuspendsTheCredential` (concurrency of last-admin not exercised) |
| L3 | Credential events recorded in a guest tenant | Keys and recovery managed from the home tenant only (`SWITCH_TO_HOME`) | `MembershipGuestTest.securityKeysAreManagedFromTheHomeTenantOnly` |
| L4 | Canonical JSON: lone surrogates; floats → 500 | Unpaired surrogates rejected; canonicalisation errors → 400 | `CanonicalJsonTest` (5, independent vectors) |
| L5 | Cross-origin not checked | Cross-origin assertions and registrations rejected | `StepUpVerificationTest.crossOriginAssertionIsRejected` |
| L6 | No invitation cancellation; orphaned invitations; re-attestation impossible | `DELETE /invitations/{id}` (`cancelInvitation`); approver must still be active; expired guest membership re-activated by a new grant | `MembershipGuestTest` (2) |
| L7 | Email case folding, no challenge rate limit, idempotent replay, label control chars, OOB reference PII | ASCII-only invitation emails; ≤ 20 open challenges (429); labels without control characters. Idempotent replay of a grant returns the stored response without a new change (accepted: no state change). The OOB reference is stored, not audited; covered by the recovery retention rule | `StepUpVerificationTest.openChallengesAreThrottled`, `EnrolmentTest.labelsWithControlCharactersAreRefused` |
| Tests | Gaps listed by the reviewer | Added: product-scoped admin, other-IdP email claim, cross-origin, suspended key with a valid challenge, throttle, concurrency, guest-tenant key management, independent canonical-JSON vectors; the reachability test now also covers the conditional step-up handlers | 128 backend tests pass |

## Also found during implementation

- The webauthn4j emulator always sets the UV flag, so a UV-less authenticator could not be emulated; the test now clears the UV bit in the (unsigned, attestation `none`) authenticator data. webauthn4j rejected it on its own; an explicit UV/UP check is kept as a second line.
- With challenge single-use removed, a replay was still rejected by the signature counter; a counter-less authenticator test now proves single-use alone.

## Not covered / deferred

- UV-less **assertions** cannot be produced with the emulator (the UV bit is signature-covered); enforced by webauthn4j and the explicit check, not tested end to end.
- Concurrent last-admin revocation and counter updates are not exercised by tests.
- Per-IP rate limits (WAF), HSTS, KMS, Cognito resolver and refresh-token reuse detection: increment 1.7. Notification delivery (outbox relay, email): later, needs approval of new egress.
- Platform process for verifying IdP email domains at onboarding: to be defined with tenant provisioning (admin APIs).
