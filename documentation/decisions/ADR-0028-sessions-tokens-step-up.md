# ADR-0028 — Browser sessions, token types and transaction-bound step-up

| Status | Proposed · 2026-11-30 (resolves SR-06, SR-09; supports SR-07) |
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
