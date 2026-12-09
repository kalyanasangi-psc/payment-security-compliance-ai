# ADR-0028 — Browser sessions, token types and transaction-bound step-up

| Status | **Approved** 2026-11-30 at Checkpoint B (D-03, `planning/APPROVAL_DECISIONS.md`); originally Proposed · 2026-11-30 (resolves SR-06, SR-09; supports SR-07) |
|---|---|
| Sources | P09-S47, P09-S48, P09-S53, ADR-0009, SECURITY_REVIEW |

**1. Backend-for-frontend (BFF) sessions.** The SPA holds **no bearer tokens**. Core exposes `/auth/login` (authorization code + PKCE to Cognito or the workforce IdP), `/auth/callback`, `/auth/refresh`, `/auth/logout`. Core keeps tokens server-side and sets an `__Host-` session cookie (`HttpOnly; Secure; SameSite=Strict; Path=/`). State-changing requests also require a CSRF token header (double-submit, bound to the session). Cognito ID tokens are never accepted as API credentials.

**2. Lifetimes and revocation.** Session idle timeout 30 min, absolute 12 h (8 h for operators). Internal access tokens ≤ 10 min; refresh tokens rotate on every use with reuse detection (reuse → revoke the session family). `POST /auth/logout` revokes the session; a `jti` denylist is checked on privileged operations. Membership changes revoke affected sessions.

**3. Token types are separated.** Three signing keys (KMS asymmetric) and distinct `iss`/`aud`/`typ`: platform session tokens (`aud=psc-api`), workforce tokens (`aud=psc-admin`, admin listener only), OBO tokens (`aud=psc-internal-tools`, `typ=obo+jwt`, accepted only on the internal tool listener over mTLS, bound to the AI service certificate via `cnf.x5t#S256`, RFC 8705). Each listener validates exactly one token type.

**4. Chat streaming.** The SPA obtains a single-use **stream ticket** (`POST /assessments/{id}/chat/stream-tickets`, TTL 60 s, bound to session, assessment and client IP) and opens the SSE stream with the ticket; tickets never appear in logs (query-string redaction at ALB/WAF logging). Per-user concurrent stream cap (3) and idle timeout.

**5. Transaction-bound step-up (WebAuthn).**
- `POST /step-up/challenges {action, resourceType, resourceId, resourceDigest}` returns a single-use nonce (TTL ≤ 120 s).
- The WebAuthn `clientDataJSON.challenge` must equal `SHA-256(nonce ‖ action ‖ resourceDigest)`; user verification (UV) required; the server marks the nonce used. The UI shows the action and resource summary being approved.
- `X-Step-Up-Assertion` carries only this assertion; no "reference" values.
- **Required for:** acceptance of conclusions, assessment completion, signed exports, connection create/delete, test authorization signing and plan approval, review decisions, signatory designation, membership grants and support-access approvals; all admin write operations (tenant provisioning, pack install/advisory, intrusive approval, assessor verification, support access requests).
- **Not required for stopping things:** cancel job, revoke authorization, emergency stop, logout.
- Platform WebAuthn is required for **every** step-up operation; IdP `amr`/`acr` never substitutes for it (Cognito issues `amr: ["fed"]` for SAML users and passes only recognised values for OIDC — ADR-0009 rev 4).

**6. Credential enrolment and recovery.** Adding or removing a WebAuthn credential requires an existing credential, or a recovery flow: tenant-admin approval + out-of-band verification + 24 h cool-down + notification to all tenant admins. Support staff cannot reset a customer's step-up credentials.

**Security.** Removes token theft via XSS, ID-token misuse, replayable step-up and token confusion.
**Requirement impact.** FR-IAM-01, FR-IAM-10, FR-IAM-11.

**Implementation notes (increment 1.2, 2026-11-30).**
- Sessions: Spring Session JDBC in PostgreSQL (`SPRING_SESSION*` tables); cookie `__Host-psc-session` (HttpOnly, Secure, SameSite=Strict, Path=/); idle 30 min; absolute 12 h checked on every request; session id and CSRF token rotated on login, refresh and tenant switch. Session attributes hold only user, tenant and membership ids, the CSRF token and the IdP tokens encrypted by `EnvelopeEncryptor` (`LocalDevEncryptor`, AES-256-GCM with an in-memory key, dev/test only and refused under production profiles; KMS implementation in increment 1.7). ID tokens are not kept.
- SameSite=Strict vs the IdP redirect: the session cookie is not sent on the cross-site callback, so pending authorization requests (PKCE verifier, nonce) are stored in `oauth_login_request`, found by SHA-256 of `state`, bound to the browser by a separate `__Host-psc-login` cookie (SameSite=Lax, 10 min, hash stored), encrypted, and consumed on first use.
- CSRF: session-bound token from `GET /auth/csrf` (new operation `getCsrfToken`), sent as `X-CSRF-Token`.
- Refresh: `POST /auth/refresh` performs the IdP refresh-token grant; refusal revokes the session. Refresh-token reuse detection and the `jti` denylist (§2) remain for the Cognito/KMS work in 1.7.
- Step-up (§5): WebAuthn is increment 1.2b. Until then every `stepUp: true` operation and entry into a non-home tenant returns `403 STEP_UP_REQUIRED` (fail closed).

## Amendment 1 — Membership validity and database clock steps (approved 2026-12-07)

| Status | **Approved** 2026-12-07 by the product owner (chat: "Apply the fix"). This approves only the amendment; the ADR itself stays Proposed |
|---|---|

Every request re-checks the session's membership. The check was `valid_from <= now()`. Both `valid_from` and `created_at` default to the inserting transaction's `now()`, so a membership created at sign-in is valid from that instant. When the database clock stepped back (observed on the local Colima VM: a committed membership 53 ms ahead of a later `clock_timestamp()`), the next request saw the new membership as not yet valid and ended the session. Tests then failed at random with a CSRF 403.

1. **Rule.** A membership is active when `(valid_from <= now() OR (valid_from <= created_at AND created_at <= now() + 5 s)) AND (valid_to IS NULL OR valid_to > now())`. A grant with immediate effect (`valid_from = created_at`) is active from its creation even if the clock then steps back by up to 5 seconds; a larger step falls back to the clock. A future-dated grant (`valid_from > created_at`) still waits for its start exactly as before.
2. **`created_at` is the database's.** A trigger (`membership_created_at_fixed`) sets it to `now()` on insert and refuses any change, so no runtime role (`psc_app`, `psc_admin`) can move it to start a future-dated grant early; only the owner (migration) role or a superuser could disable the trigger.
3. **Where.** Core (`IdentityRepository`: the per-request check and the member view) and, through Flyway V10, the definer functions `user_memberships`, `guest_invitation_usable` and `approve_step_up_recovery`.
4. **Tests.** `MembershipValidityTest`: an immediate grant 2 seconds ahead of the database clock stays active (request and `user_memberships`); one a minute ahead does not; a grant made effective a minute after its creation is not active and ends the session; `created_at` cannot be changed and is set by the database on insert.

**Residuals.**
- `valid_to` is unchanged: after a backward clock step, a membership revoked just before the step looks active for the length of the step (tens of milliseconds observed); this also affects the last-administrator count. A separate revocation marker would close it. Production database hosts are expected to slew rather than step their clocks; IaC in 1.7 should configure that.
- Rows written before V10 keep their recorded `created_at`; the 5-second bound limits any effect to a grant starting at most about 5 seconds early.
- `guest_invitation_usable` and `approve_step_up_recovery` use the same rule but have no test of their own for a clock step.
- A guest membership re-activated on acceptance keeps its original `created_at` and gets `valid_from = now()`, so it follows the clock-dependent branch and is not protected against a step in its first moments.

