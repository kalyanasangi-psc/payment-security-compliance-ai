# ADR-0032 — WebAuthn step-up implementation: library, challenge binding, enrolment, recovery

| Status | **Approved** 2026-11-30 by the product owner (approval of the increment 1.2b plan; choices made in chat: fresh sign-in window, webauthn4j, guest acceptance, in-app + outbox recovery notification) |
|---|---|
| Refines | ADR-0028 §5–6, ADR-0009 rev 3/4 |
| Sources | FR-IAM-11, TM-48, P09-S48 |

**Context.** ADR-0028 requires a transaction-bound WebAuthn step-up with defined enrolment and recovery, but leaves the library, the exact challenge encoding, the first-credential bootstrap and guest acceptance open.

**Decision.**

1. **Library.** `com.webauthn4j:webauthn4j-core` 0.32.0.RELEASE (Apache-2.0; also used by Spring Security's WebAuthn support). `webauthn4j-test` (emulated authenticators) for tests only. Spring Security's passkey-login filter is not used: step-up is per transaction, not a sign-in method.
2. **Relying party.** `rpId`, `rpName` and an explicit origin allowlist are configuration (`psc.webauthn.*`) per environment. User verification and user presence are required. Attestation `none` is accepted; the AAGUID is recorded (an enterprise attestation policy can be added later).
3. **Challenge binding.** `POST /step-up/challenges` stores a single-use challenge (TTL 120 s) bound to user, active membership, session, action, resource type, resource id and resource digest. The WebAuthn challenge is
   `SHA-256("psc-step-up-v1" ‖ L(nonce) ‖ L(action) ‖ L(resourceType) ‖ L(resourceId) ‖ resourceDigest)`
   where `L(x)` is a 4-byte big-endian length followed by the bytes of `x` (UTF-8 for strings, raw 32 bytes for the nonce), and `resourceDigest` is 32 raw bytes. The challenge is only issued if the caller would be authorized for the action apart from step-up.
4. **Resource digest.** `SHA-256(canonical JSON of {action, resourceType, resourceId, body})`, hex-encoded in the API. Canonical JSON: object keys sorted by code point, no whitespace, RFC 8785 string escaping; only strings, integers, booleans, null, arrays and objects (floats rejected). Core recomputes the digest from the actual request; a mismatch fails. For operations that also take If-Match, `body` is `{"ifMatch", "request"}` (ADR-0025 amendment 1, approved 2026-12-01).
5. **Verification.** `X-Step-Up-Assertion` carries the WebAuthn assertion as base64url-encoded JSON (W3C `PublicKeyCredential` JSON). Core verifies signature, origin, RP ID, UV/UP and the stored challenge; consumes the challenge atomically (single use) in its own committed transaction before verifying, so a challenge can never be reused even when verification or the operation fails (the operation and its audit record then run in the request transaction); requires the credential to be active and owned by the user; and suspends a credential whose non-zero signature counter does not increase (possible clone).
6. **First credential (bootstrap).** Allowed only when the user has never had a credential, has no open recovery request, and the session's sign-in is at most 5 minutes old. The registration is audited and reported to the home tenant's administrators (outbox notification). Accepted risk: an attacker holding a stolen IdP session within 5 minutes of sign-in for a never-enrolled user.
7. **Further credentials and removal.** Need step-up with an existing active credential. The last active credential cannot be removed.
8. **Recovery.** The user requests recovery in their home tenant; a home-tenant administrator (not the requester, with their own step-up) records an out-of-band verification (method + free-text reference, stored not verified) and approves or rejects. Approval suspends all of the user's credentials, revokes their sessions and starts a 24 h cool-down; afterwards one credential may be enrolled from a fresh sign-in, which completes the recovery and revokes the suspended credentials. Notifications are audit events and outbox rows only (no email/egress until a delivery service is approved). Support staff have no reset path.
9. **Guests.** `grantMembership` creates an invitation. Members are bound to the tenant's IdP; external assessors, labs and partners are bound to the invited email only and carry the granting administrator's approval. A guest accepts explicitly while signed in through their home IdP, with a verified email equal to the invitation email, using step-up; this creates a non-home membership. There is no automatic linking by email. Entering a non-home tenant requires step-up. Guest validity is at most 90 days per grant (re-attestation = a new grant).

**Binding conventions (implementation, increment 1.2b).** `body` is the JSON request body exactly as sent, or `{}` when the operation has no body.

| Operation | action | resourceType | resourceId | body |
|---|---|---|---|---|
| grantMembership | grantMembership | memberships | `new` | request body |
| revokeMembership | revokeMembership | membership | membership id | `{}` |
| switchActiveMembership (non-home) | switchActiveMembership | membership | membership id | request body |
| acceptInvitation | acceptInvitation | invitation | invitation id | `{}` |
| registerWebAuthnCredential (user already has a key) | registerWebAuthnCredential | webauthn_credential | registration id | request body |
| revokeWebAuthnCredential | revokeWebAuthnCredential | webauthn_credential | credential id | `{}` |
| decideStepUpRecovery | decideStepUpRecovery | recovery_request | request id | request body |

Roles a grant may carry depend on the kind (least privilege): members — any customer role except external assessor and laboratory reviewer; external assessors — external_assessor, readonly_auditor; labs — lab_reviewer, readonly_auditor; partners — evidence_contributor, readonly_auditor. Assessment-scoped grants are refused until assessments exist (increment 1.3).

**Alternatives.** Yubico java-webauthn-server (BSD-2-Clause, stable 2.x; rejected: no bundled test authenticator). First credential through admin approval or one-time codes (rejected for onboarding friction; may be offered per tenant later). Email notifications now (rejected: new egress requires approval, CLAUDE.md §10).

**Security.** Replayed, expired, cross-session and differently-bound assertions fail; enrolment takeover limited to the bootstrap window; recovery needs another person, an out-of-band check and a cool-down (TM-48).
**Compliance.** Step-up evidence (credential id, challenge id, action, resource digest) is recorded in the audit trail for approvals.
**Cost.** None (open source).
**Requirement impact.** FR-IAM-06, FR-IAM-08, FR-IAM-11; THREAT_MODEL TM-01, TM-48.
**Consequences.** OpenAPI gains credential, invitation and recovery operations; `common-event.schema.json` gains identity event types and subject kinds.

**Rev 1 · 2026-12-01 (increment 1.2b security review; product-owner decisions in chat).**
- **Guest binding (review H2, decision: "verified domains per IdP").** Any customer IdP can assert any verified email, so §9's email-only binding contradicted ADR-0009 ("email claims are ignored for authorization"). A guest invitation is now usable only when the invited address's domain is in `identity_provider.verified_domains` for the guest's own IdP. Domains are verified by the platform out of band when an IdP is onboarded; an IdP with no verified domains cannot receive guest invitations. The granting administrator must still hold an active tenant-wide `org_admin` membership. New threat TM-59.
- **Fresh sign-in (review M1).** "Fresh" means the IdP's `auth_time` (kept in the session) is within the window, not the platform session's creation time; silent SSO does not qualify. `GET /auth/login?reauth=true` asks the IdP for `max_age=0` and `prompt=login`. A session without `auth_time` cannot register a first key or complete a recovery.
- **Administration needs a tenant-wide membership (review H1).** Grant, revoke, recovery list/decision and invitation cancellation (and their step-up challenges) are refused to product-scoped memberships; `org_admin` cannot be granted with a product scope; the last-admin check counts tenant-wide admins only.
- **Credentials are managed from the home tenant only (review L3)**, so their audit and outbox records stay with the home tenant's administrators.
- **Other hardening:** audit records keep the full binding (action, resource, digest) next to credential and challenge ids (M2); the recovery-approval database function checks the approver and the requester's home membership itself (M3); per-user and per-tenant advisory locks serialise enrolment, key removal and administrator revocation (L1, L2); the signature counter never decreases and a counter-regression suspension is audited and sent to the outbox (L2); unpaired surrogates and floats are rejected in step-up bodies with 400 (L4); cross-origin assertions and registrations are rejected (L5); invitations can be cancelled (`DELETE /invitations/{id}`, no step-up: withdrawing access) and an expired guest membership is re-activated by a new grant (L6); at most 20 open challenges per user and tenant (429), invitation emails ASCII-only, key labels without control characters (L7).
