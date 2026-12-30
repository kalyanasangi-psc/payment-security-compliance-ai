# ADR-0033 — Pack registry implementation (Phase 1): bundles, signing, installation, entitlement

| Status | **Approved** 2026-12-01 by the product owner (approval of the increment 1.4 plan; chat choices: operator command, local Ed25519, second synthetic pack) |
|---|---|
| Refines | COMPLIANCE_PACK_FRAMEWORK, COMPLIANCE_PACK_SDK, ADR-0015 (signing), ADR-0023 §6 (fixed artifact source), ADR-0025 (pinning) |
| Sources | FR-PACK-01…11, FR-RULE-01…06, gates 18–19 |

**Context.** The framework and SDK describe packs, but not the bundle format, local signing before KMS, how a pack is installed before the admin listener exists, or where pack data lives.

**Decision.**
1. **SDK.** `compliance-pack-sdk/` is a Java 25 Gradle project used by Core (composite build) and by the `psc-pack` CLI, so schema validation, cross-reference checks, canonical JSON, bundle digests and the rules runtime have one implementation. Schemas stay single-sourced in `documentation/architecture/schemas/`.
2. **Bundle.** `<packId>-<packVersion>.pscpack` = canonical JSON (RFC 8785 subset) of `{"format": "psc-pack-bundle/1", "files": {<path>: <parsed JSON>}}`; the bundle digest is SHA-256 of those bytes. Approvers approve this digest.
3. **Signing.** (Algorithm changed to ES256 by amendment 4.) `PackSigner` / `PackVerifier` interfaces; Phase 1 uses Ed25519 detached signatures (`<bundle>.sig` JSON: keyId, alg, digest, signature) made by a dev-only `psc-pack-sign` tool with locally generated keys that are never committed. Core verifies against configured trusted public keys only. A KMS-backed signer and the signing service replace this in increment 1.7 (ADR-0015, ADR-0030).
4. **Installation (interim).** An audited operator command in Core (no HTTP endpoint) installs a bundle that is read only from the configured artifact directory by `packId`, `packVersion` and expected SHA-256 (no arbitrary paths). It verifies digest, signature, schemas and cross-references, source-register status, approvals (≥ 2 distinct approvers, author excluded, installer is not an approver) and that executable extensions are absent; failures are refused and recorded in the platform audit trail. The admin listener with workforce identity replaces the operator command in its own increment before production use.
5. **Data.** Pack data is platform-wide (not tenant data): standards, packs, versions, artefacts, requirements, testing procedures, rules, rule versions, rules-runtime versions and advisories, readable but not writable by the runtime role; writes use a dedicated `psc_pack_admin` role. Tenants get packs through `pack_entitlement` rows (FORCE RLS). Rule evaluations are tenant data.
6. **Registry states.** `published`, `advisory`, `superseded`, `withdrawn` (as in `PackSummary`); authoring states (draft, validated, in review, approved, signed) live in the manifest and the CLI. Installing a newer version supersedes the published one; advisory applies to published or superseded versions; withdrawal follows an advisory; withdrawn versions cannot be pinned.
7. **Source register.** `compliance-packs/source-register.json` is the machine-readable mirror of STANDARDS_DEPENDENCY_REGISTER (synthetic sources available, every PCI source blocked) used by `psc-pack validate` and by installation (FR-PACK-09).
8. **Synthetic content only.** SDS-1 and SDS-2 are fictional standards for tests (B-01, B-02 open). Pack approvers are named, qualified people in the manifest, not platform RBAC roles. The test-definition tool registry check arrives with security testing.

**Alternatives.** Admin listener now (deferred: larger increment); digest-only until KMS (rejected: FR-PACK-03 needs forgery resistance); per-tenant installation (rejected: pack data is not tenant data); ZIP bundles (rejected: canonical JSON gives one deterministic digest without archive ambiguities).
**Security.** Signature + digest + fixed source directory + SoD close the bundle-substitution path **once the trusted keys, the artifact location and the operator identity are outside the operator's control**. In Phase 1 they are not (review 1.4 M6): one operator holding the operator database credential can generate a key, sign, list themselves under another name, sync the register and install. This is recorded as a **pre-production blocker**, closed by the admin listener (authenticated workforce identity), IaC-managed trusted keys and artifact location, and the KMS signing service (1.7). Keys are never in the repository (`.gitignore`, Gitleaks rule).
**Cost.** None. **Requirement impact.** FR-PACK-01…09, -11; FR-RULE-01…06; gates 18 (static part) and 19 (with 1.3).
**Consequences.** Admin listener increment required before production; KMS signer in 1.7.

**Rev 1 · 2026-12-01 (increment 1.4 security review).** Approvals carry `authoredBy`, required when approved, and the author may not approve or install (case-insensitive). Installation refuses versions that are not newer than every installed version. The database enforces the state lifecycle (nothing leaves `withdrawn`), and the operator role reaches tenants and the audit trail only through narrow functions. Rule evaluation requires a non-withdrawn version of an entitled pack and a runtime whose registered digests match the running code.

**Note · 2026-12-02 (increment 1.3c, ADR-0034).** The operator-identity part of review 1.4 M6 is closed: pack install and withdrawal are two-person requests on the admin listener, made and approved by authenticated workforce operators with step-up. The operator command is restricted to the `local` and `test` profiles. IaC-managed trusted keys, the artifact bucket and the KMS signer remain in 1.7.

## Amendment 1 — Namespaced approval principals (approved 2026-12-02)

| Status | **Approved** 2026-12-02 by the product owner (plan for review 1.3c M5; chat choice: namespaced e-mail and workforce subject) |
|---|---|

Packs named their authors and approvers with free-form identifiers, and Core compared them with the installing operators' identities as lower-cased strings. A mismatch in form (`a.smith` against `a.smith@corp.com`), or an operator without a verified e-mail, let the separation of duties of §4 and ADR-0034 §5 fail open (review 1.3c M5).

1. **Principal format (pack format change; `common.schema.json` v0.3).** `approval.authoredBy` and `approval.approvers[].principalId` are principals:
   - `email:<lower-case address>`, for any qualified person, including external reviewers;
   - `workforce:<workforce IdP subject>`, for platform operators.

   Un-namespaced values fail schema validation and the SDK check (`PRINCIPAL_FORMAT`). Distinct approvers and author-not-approver are compared in canonical form (e-mail lower case, subject exact).
2. **Operator identities.** At workforce sign-in an operator carries `workforce:<subject>`, plus `email:<address>` only when the IdP verified the e-mail. The dev/test pack command takes the same namespaced form.
3. **Separation of duties, per acting operator.** It applies to the requester and the approver of an install or withdrawal, each on its own identity set, at request time and again at approval. It is refused in two cases:
   - `SOD_VIOLATION`: one of the operator's identities equals one of the pack's principals;
   - `SOD_UNVERIFIABLE` (fail closed):
     - the pack names a kind of principal the operator has no identity of (`email:` without a verified e-mail; `workforce:` without a workforce subject);
     - the pack's stored principals cannot be compared, for example a version installed before this amendment.

   Identities are ASCII only and are never case-folded from non-ASCII. A verified IdP e-mail outside the principal format counts as no verified e-mail.
4. **Synthetic content.** SDS-1, SDS-2 and the schema examples use `email:…@packs.example.test` principals.

**Residuals.**
- Versions installed before this amendment cannot be withdrawn through the admin listener until they are reinstalled in the new format (they fail closed). Only synthetic content exists today.
- `workforce:` principals are not bound to an issuer. They match the configured workforce IdP's subjects, so they must be rewritten after a workforce IdP change.
- Plus-addressing and provider-specific e-mail aliases are not normalised.
- Platform audit details of pack actions hold every acting identity (including verified e-mails), and audit rows are immutable. Whether to record operator ids only is open for the privacy and security owner.
- A person listed under two different principals (an e-mail in one place, a workforce subject in another), or an operator whose verified workforce e-mail differs from the e-mail a pack names for them, cannot be matched automatically. Pack reviewers must name each person by one principal, preferably the e-mail their workforce IdP verifies.

## Amendment 2 — Signature re-check before use (approved 2026-12-02)

| Status | **Approved** 2026-12-02 by the product owner (plan for the review 1.3c M6 follow-up; chat choice: database gate plus signature re-check) |
|---|---|

Signatures were verified only at installation. A database credential that could write the pack tables could change installed content, and Core would use it.

1. **Re-check before use.** Core re-verifies a pack version (`PackIntegrity`) as `psc_app` before the catalogue serves the version, its rules or its requirements. This covers pinning a version to an assessment, rule evaluation, every status and lifecycle transition and scope proposal on an assessment pinned to it, and assessment completion and export. Core checks that:
   - the stored files rebuild the canonical bundle (§2) with the recorded `bundle_sha256`;
   - the recorded signature verifies for that digest with a key in the currently configured trust store (`psc.packs.trusted-keys`);
   - the version row (pack, version, standard version, compatibility ranges, manifest) and every artefact kind, requirement, testing-procedure and rule row are exactly what the files derive. Installation and the check share one derivation (`PackRows`).
2. **Fail closed.** A version that fails is never served. It returns `PACK_INTEGRITY_FAILED` (409), with an ERROR log and a `packIntegrityFailed` platform audit event, once per version and process. An unreadable trust store also fails closed (503). Core refuses to start outside local/test without a configured trust store.
3. **Revocation.** Removing a key from the trust store makes every version it signed unusable for new pins and transitions within a minute (the store is re-read at most once a minute).
4. **Caching.** Versions are immutable (database triggers), so a success is cached per version, digest and trust-store content for the life of the process.
5. **Rules runtimes.** An assessment is pinned only to a registered rules runtime that Core ships, with matching digests. Registered rows are not signed content.

**Residuals.**
- A change made after a version was verified in a running process, which needs the owner or a superuser to bypass the immutability triggers, is detected only after a restart or a trust-store change.
- `compliance_pack` (pack name and standard id, shared by all versions), `pack_advisory`, `pack_entitlement` and `standard_source` are not signed content, so the re-check does not cover them (amendment 2 of ADR-0034 bounds their writes).
- The tenant catalogue listing (`GET /packs`) shows versions without re-verifying them. A version that fails cannot be pinned or used.
- An assessment pinned to a version that fails verification (for example after its key was removed) refused every lifecycle change, including cancellation, and could not be read or listed. Addressed by amendment 3.

## Amendment 3 — Assessments pinned to a version that fails verification

| Status | **Approved** 2026-12-05 by the product owner (chat: "Approve and commit") |
|---|---|

Under amendment 2, an assessment whose pinned version failed verification could not be cancelled. Every read of it, and the tenant's assessment list, also failed with 409, so one failing version made all of the tenant's assessments unreadable.

1. **Read and list.** The assessment summary (read, list and the response to each change) shows the pinned version's identity (pack, version, advisory) from the version row, without using its content. It adds `integrityFailed: true` when the version fails verification. The check, its log and its audit event are the ones from amendment 2.
2. **Cancellation.** Cancelling an assessment uses no pack content, so it no longer requires the pinned version to verify. It still needs a tenant-wide `org_admin` or `compliance_manager`, is refused for a closed version, closes live review tasks and is recorded in the lifecycle history and the audit log.
3. **Bounded re-checks.** A failure is cached per version, digest and trust store for the trust-refresh interval (one minute), and logged at ERROR once per key, so paging a list that shows a failing version neither repeats the full check nor floods the security log.
4. **Everything else stays refused.** Every other lifecycle change, status transition, scope proposal, completion and the version export still call the verifying catalogue and return `PACK_INTEGRITY_FAILED`.

**Residuals.**
- The identity shown for a failing version comes from the version row, which is not covered by the signature when it fails. It is written only through the gate of ADR-0034 amendment 2 and is shown only alongside `integrityFailed: true`.
- The lifecycle history of a cancellation does not record that the pinned version was failing; the `packIntegrityFailed` platform audit event does.

## Amendment 4 — Packs signed with ECDSA P-256 (approved 2026-12-24)

| Status | **Approved** 2026-12-24 by the product owner (D-23). Implemented 2026-12-24 with local keys; signing with KMS comes with the AWS account |
|---|---|

1. **Change to §3.** Pack signatures use ECDSA P-256 with SHA-256, for local development keys and for the KMS key alike. The reason is the same as in ADR-0018 amendment 3.
2. **One shared key.** The pack-signing key, like the image-signing key, exists once for all cells, in its shared account (HLD §7, ADR-0015). A pack is signed once and verified everywhere with the same public keys (after a rotation, several).
3. **Existing packs.** Only synthetic packs exist, and no Ed25519 verification is kept. Installed versions cannot be changed or replaced by an equal version. A development database therefore has to be recreated or given new pack versions; an assessment pinned to an old one shows `integrityFailed` (amendment 3).
4. **For the implementation.**
   - The signed message stays `psc-pack-bundle-v1:` + digest. KMS is sent the SHA-256 of that whole message, never the bundle digest itself, which would drop the domain separation.
   - In the `.sig` file `algorithm` is `ES256` and `signature` is base64 of exactly 64 bytes (`r` then `s`), as in tokens. Anything else is refused. KMS returns DER, which its signer must convert.
   - Trusted keys must be on P-256; another curve is refused when the key is loaded.
   - Outside local/test, Core reads the trust store at start-up and does not start if the file is unreadable, malformed or holds a key that is not P-256. An explicit empty list (`{"keys":[]}`) is valid: it is how the last key is revoked. Core then starts, logs that nothing is trusted, and every version fails its check (amendments 2 and 3).
   - Gitleaks has rules for P-256 private keys (PKCS#8 and SEC1) next to the Ed25519 one.
   - An ECDSA signature is not unique for a message, so nothing may use the signature bytes as an identifier; the bundle digest stays the identity.

## Amendment 5 — Guidance documents in packs (approved 2026-12-29)

| Status | **Approved** 2026-12-29 by the product owner with the plan for M5 |
|---|---|

1. A pack may carry guidance documents (`knowledge/*.json`) with source, version, date, licence and sections that name the requirements they explain. The pack's signature and its two approvers cover them, and an assessment keeps the version it started with. Old packs stay valid.
2. Without `licensing.fullTextPermitted` the validator refuses a pack with such documents, and so does a trigger in the database. No PCI text is included (B-01).
3. Guidance explains a requirement. It is never evidence, and it never decides which requirements are covered.
4. Guidance is shown to the simulated model only. It is kept back from an outside model provider until the product owner agrees that it may leave.

## Amendment 6 — Kinds of components come from the pack (approved 2026-12-30)

| Status | **Approved** 2026-12-30 by the product owner with six conditions (backlog item A1, FR-SCOPE-04) |
|---|---|

The common platform had five fixed kinds of components, taken from PCI DSS. Now `manifest.contents.scopeCategories` of the pinned pack version says which exist.

1. **Which decision a category allows.** `inScope: no` goes only with "out". Everything else (`yes`, `investigate`, no value) goes only with "in": what still has to be investigated stays in scope and can never be the category of an exclusion.
2. **One place decides.** `AssessmentService.proposeScope` is the only writer of scope decisions, for people and for the AI. It checks the category against the pinned, verified pack before it writes anything. A refusal is audited: `SCOPE_CATEGORY_UNKNOWN`, `SCOPE_CATEGORY_DECISION`, `SCOPE_CATEGORY_REQUIRED`, `SCOPE_CATEGORY_NO_DEFAULT`.
3. **People** choose a category of the pack that fits the decision. If the pack has none that fits, they decide without one.
4. **The AI names no category.** Core takes, in this order: none if the pack declares none; the pack's default for the decision (new optional field `defaultFor`); the only category with the exact value (`yes` for "in", `no` for "out"). Otherwise the proposal is refused, nothing is stored and a person decides. The first of several is never taken.
5. **A category justifies nothing.** The reason, the guard against exclusions by encryption alone (G9), the agreement with the pack's rules, the second person (G15) and the approval stay as they were. A *rule* may still give the result `investigate`. It then lets the AI only propose an exclusion, as before; a second person decides.
6. **History.** V41 rewrites no row. A new column, `category_of_pack`, marks the values that come from a pack; for all others the database keeps the list of five. An earlier decision keeps its earlier word (`ScopeCategoryLabels`), even if the pack uses the same identifier for something else. Finished reports are fixed copies. Their fingerprint keeps its form, so an update alone makes none outdated. An assessment keeps the categories of its pinned version.
7. **Interrupted AI runs.** The scoping graph is version 0.4.0. Resuming a run of an earlier graph version ends it as failed (409 `GRAPH_VERSION_CHANGED`), tells the AI service to forget its thread and keeps its proposals and their reviews. A new run skips what is decided. A call in the old form, with `category`, is refused by its schema before anything is written.
8. **Pack interface 1.1.** Packs without `defaultFor` stay valid. The SDK refuses a category listed twice, two with the same name, a name that is not made of plain printable characters, `defaultFor` in a pack that also claims interface 1.0, two defaults for one decision and a default that its category does not allow. In a pack from before this check, a category listed twice is neither offered nor stored, and if two names are the same or one is not plain, all kinds of that pack show their identifier.

**Consequence.** For a pack version that has no category for exclusions, such as `sds-1` 0.7.0, the AI can no longer propose an exclusion. A person can.

**Rollback.** Going back is safe only before the first decision with a category of a pack, or without one, is stored. See [`SCOPE_CATEGORIES_ROLLBACK.md`](../operations/SCOPE_CATEGORIES_ROLLBACK.md).
