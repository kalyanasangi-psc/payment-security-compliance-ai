# ADR-0009 — Identity: customer Cognito pool, IdP-bound tenants, membership model, separate workforce identity

| Status | Proposed · rev 2 · 2026-11-30 (AR-08 applied) |
|---|---|
| Sources | P03-S11, P09-S47, P09-S48, P10-S55, M-14 |

**Decision.**
1. **Customer identity:** one Cognito user pool for customer and assessor users, with SAML/OIDC federation. Each customer IdP is registered by the platform and mapped **server-side in Core to exactly one tenant**. Tenant, role or email claims asserted by an IdP are ignored for authorization. Automatic account linking by email is **disabled**.
2. **Platform session token:** after Cognito sign-in, Core exchanges the Cognito token for its own short-lived access token that carries user id and the **active tenant** chosen from the user's memberships. Every request is re-authorized against the membership table; switching tenant issues a new token.
3. **Membership model:** `membership(user, tenant, scope: org/product/environment/assessment, roles, valid_from, valid_to, granted_by)`. External assessors, laboratory reviewers and partner users hold several time-limited memberships; one tenant is active per token.
4. **MFA:** local (non-federated) users must enrol TOTP or passkey in Cognito (verify passkey support in the launch region). For federated users, Core requires an `amr`/`acr` claim showing MFA where the IdP provides one; otherwise privileged actions require a **platform WebAuthn step-up** implemented in Core. Step-up is required for approvals, test authorization, pack publication and support-access grants.
5. **Platform operators** (Platform Administrator, Authorized Support Engineer) authenticate through a **separate workforce IdP** (AWS IAM Identity Center or the company IdP). Admin APIs are exposed only on the admin ALB listener and hostname, not the customer listener.
6. **Support access** (M-14) is a time-boxed membership created only after tenant approval.

**Alternatives.** Trusting IdP tenant claims (rejected: cross-tenant assertion risk); Keycloak (self-operated); OPA for authorization (not needed).
**Security.** Closes IdP-assertion and email-linking takeover paths; operators isolated from the customer identity plane.
**Compliance.** SoD and approvals evaluated in one Core policy module with step-up evidence.
**Cost.** Cognito MAU (verify federation tier), IAM Identity Center (no charge — verify), WebAuthn library.
**DR.** Federated users are unaffected by a pool rebuild; local users re-enrol MFA and reset passwords after a regional failover (ADR-0024).
**Requirement impact.** FR-IAM-01…08.
