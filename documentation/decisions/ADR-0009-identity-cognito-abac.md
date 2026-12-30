# ADR-0009 — Identity: customer Cognito pool, IdP-bound tenants, membership model, separate workforce identity

| Status | Proposed · rev 2 · 2026-11-30 (AR-08 applied) |
|---|---|
| Sources | P03-S11, P09-S47, P09-S48, P10-S55, M-14 |

**Decision.**
1. **Customer identity:** one Cognito user pool for customer and assessor users, with SAML/OIDC federation. Each customer IdP is registered by the platform and mapped **server-side in Core to exactly one tenant**. Tenant, role or email claims asserted by an IdP are ignored for authorization. Automatic account linking by email is **disabled**.
2. **Platform session token:** after Cognito sign-in, Core exchanges the Cognito token for its own short-lived access token that carries user id and the **active tenant** chosen from the user's memberships. Every request is re-authorized against the membership table; switching tenant issues a new token.
3. **Membership model:** `membership(user, tenant, scope: org/product/environment/assessment, roles, valid_from, valid_to, granted_by)`. External assessors, laboratory reviewers and partner users hold several time-limited memberships; one tenant is active per token.
4. **MFA:** local (non-federated) users must enrol TOTP or passkey in Cognito (verify passkey support in the launch region). Federated users rely on their IdP for sign-in MFA. For federated users, Core requires an `amr`/`acr` claim showing MFA where the IdP provides one; otherwise privileged actions require a **platform WebAuthn step-up** implemented in Core. Step-up is required for approvals, test authorization, pack publication and support-access grants.
5. **Platform operators** (Platform Administrator, Authorized Support Engineer) authenticate through a **separate workforce IdP** (AWS IAM Identity Center or the company IdP). Admin APIs are exposed only on the admin ALB listener and hostname, not the customer listener.
6. **Support access** (M-14) is a time-boxed membership created only after tenant approval.

**Alternatives.** Trusting IdP tenant claims (rejected: cross-tenant assertion risk); Keycloak (self-operated); OPA for authorization (not needed).
**Security.** Closes IdP-assertion and email-linking takeover paths; operators isolated from the customer identity plane.
**Compliance.** SoD and approvals evaluated in one Core policy module with step-up evidence.
**Cost.** Cognito MAU (verify federation tier), IAM Identity Center (no charge — verify), WebAuthn library.
**DR.** Federated users are unaffected by a pool rebuild; local users re-enrol MFA and reset passwords after a regional failover (ADR-0024).
**Requirement impact.** FR-IAM-01…08.

**Rev 3 · 2026-11-30 (SR-06, SR-07, SR-09).** Sessions, token types and step-up are specified in **ADR-0028** (BFF cookies, separate token types, transaction-bound WebAuthn; the IdP `amr` shortcut no longer replaces platform step-up for cross-tenant principals or testing, pack, export and admin actions). **Multi-tenant principals** (external assessors, lab reviewers, partners): entering any tenant other than the user's home tenant requires platform WebAuthn; each external membership must be approved by an admin of the target tenant and re-attested every 90 days; memberships lapse automatically. Customer users join only by invitation: an invite is bound to the invited email **and** the tenant's mapped IdP (or a local account created through the invite link); Cognito user attributes are read-only for the app client except non-security profile fields, and email changes require re-verification and do not transfer pending invitations.

**Rev 4 · 2026-11-30 (verified behaviour).** Cognito passes recognised `amr` values through only for OIDC providers; for SAML providers it issues `amr: ["fed"]`, and no Lambda trigger can change these claims (the claims are also still rolling out to user pools). Therefore the platform **never** uses IdP `amr`/`acr` to satisfy step-up: every operation marked `stepUp: true` requires the platform's own WebAuthn assertion (ADR-0028). IdP `amr` may be recorded for audit only.

**Rev 5 · 2026-12-30 (milestone M9, approved with the M9 plan). Access to named assessments.** Beside `{"type":"tenant"}` and `{"type":"products"}` a membership can have the scope `{"type":"assessments","assessmentIds":[…]}`.

- Only an outside assessor (`external_assessor` with no other role) can have it, and always with an end date of at most 90 days.
- **It fails closed.** Such a person has no product. A call accepts the scope only if it is on a fixed list in `Action`; every other call answers 403 and is audited. A test goes through all calls of the contract and fails if one accepts the scope without being on the list.
- What lies outside the named assessments is not found (404), also in lists, search, reviews, notices and reports.
- Evidence that another assessment shares with one of theirs is shown with its content only: not its record, history, or the assessment it comes from.
- A limit that names nothing is refused and never means the whole company.
- The access of assessors invited for products or for the whole company does not change.
