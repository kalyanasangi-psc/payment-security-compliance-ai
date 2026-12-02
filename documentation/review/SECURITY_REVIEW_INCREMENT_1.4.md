# Security Review — Increment 1.4 (pack registry, SDK and CLI, CEL rules runtime, signing)

| Field | Value |
|---|---|
| Date | 2026-12-01 |
| Reviewer | `security-reviewer` subagent (independent, read-only; CLAUDE.md §8) |
| Scope | Branch `phase1/1.4-packs` on `a0b9ee9`: `compliance-pack-sdk/**`, V4 migration, `packregistry/**`, `rulesruntime/**`, synthetic packs, CI wiring |
| Result | 0 critical, 0 high, 6 medium, 12 low, test gaps. All addressed; M6 is partly a recorded pre-production blocker |

The reviewer ran no code. Fixes were verified by tests that were run; the bundle pipeline order (path, digest, signature, canonical parse) was assessed as sound.

## Findings and resolution

| ID | Finding | Resolution | Verified by |
|---|---|---|---|
| M1 | An older, never-installed version replaced a newer published one | Install refuses versions not newer than every installed version (`VERSION_NOT_NEWER`) | `PackRegistryTest.olderVersionsCannotBeInstalledAfterNewerOnes` |
| M2 | Decision-table `inputs` were put into CEL unvalidated | Fact-path pattern in `rule.schema.json` and in `cellExpression` | `RulesRuntimeTest.decisionTableInputsMustBeFactPaths` |
| M3 | Text-based lint let rules test for missing facts (`has (`, `'k' in facts.ns`, `facts['ns']`, `exists`/`size` over namespaces) | Lint on the compiled syntax tree: every `facts` access must be a dotted path equal to or extending a declared fact; `has()` in any form rejected; `facts` cannot be rebound; namespace-only input facts rejected (schema + validator) | `RulesRuntimeTest.lintRejectsEveryWayToTestForMissingFacts` (8 forms), `PackValidatorTest.namespaceOnlyInputFactsAreRejected` |
| M4 | The database did not enforce the pack lifecycle | Trigger allows only published→superseded/advisory, superseded→advisory, advisory→withdrawn | `PackRegistryTest.theDatabaseEnforcesTheLifecycleAndTheOperatorAuditScope` (rogue updates as the operator role) |
| M5 | "Author excluded" from approvers not implemented | `approval.authoredBy` (common schema, required when approved); author may not approve or install. Note 2026-12-02: principals are namespaced since ADR-0033 amendment 1 (review 1.3c M5) | `PackValidatorTest.authorsCannotApproveTheirOwnWork`, `PackRegistryTest` (author as installer) |
| M6 | Phase 1 supply-chain trust rests on one self-asserted operator | Duplicate/empty trusted key ids rejected; SoD case-insensitive; ADR-0033 Security text corrected; **pre-production blocker**: admin listener (authenticated identity), IaC-managed trusted keys and artifact location, KMS signing service | `BundleTest.trustedKeyFilesRejectMissingOrDuplicateKeyIds`; blocker in IMPLEMENTATION_STATUS |
| L1 | Runtime digest could drift under the same version | Install and evaluation refuse when registered digests differ from the running code | Code review |
| L2 | Decimal facts broke digests after evaluation | Facts and table literals are integer-only, checked before evaluation | `RulesRuntimeTest.factsAreIntegerOnlyBoundedAndOrdered`, `PackRegistryTest` (decimal facts) |
| L3 | Same digest, different evaluation order | Fact maps ordered by code point (as canonical JSON) | `RulesRuntimeTest.factsAreIntegerOnlyBoundedAndOrdered` |
| L4 | Evaluation resource limits unverified | Iteration cap confirmed cumulative across nesting; facts capped (depth 16, 10 000 elements, 10 000-char strings) | `RulesRuntimeTest.nestedComprehensionsHitTheIterationCap` |
| L5 | Unexpected runtime errors were not audited; exit code 1 | Refusal audit in `finally` (`UNEXPECTED_ERROR`); operator CLI exits 2 on unexpected failures | Code review |
| L6 | Register sync never removed entries | Entries missing from the file become `blocked` | `PackRegistryTest.syncingTheRegisterBlocksRemovedEntries` |
| L7 | Signing-key handling | Key files created owner-only at creation and never overwritten; key ids validated; signer in a dev-only source set (not in the SDK jar on Core's classpath); `*.private` ignored; Gitleaks rule for Ed25519 PKCS#8 | `PscPackTest.bundleSignAndDiff` |
| L8 | Loader followed symlinks; lenient UTF-8 | Symlinks and special files refused; strict UTF-8 | `PackValidatorTest.loaderRefusesDuplicateKeysSymlinksAndInvalidUtf8` |
| L9 | `make packs` bundle loop error masking | Explicit failure on any bundle error | `make packs` |
| L10 | Evaluation of withdrawn / non-entitled packs | Refused (entitlement via RLS; state ≠ withdrawn) | `PackRegistryTest.rulesAreEvaluatedWithThePinnedRuntimeAndRecorded` |
| L11 | DB least privilege | `testing_procedure` immutable; operator role reads tenants and writes audit only through narrow definer functions; artefact path length checked | `PackRegistryTest.theDatabaseEnforcesTheLifecycleAndTheOperatorAuditScope` |
| L12 | Operator id/version patterns stricter than the schema | Aligned with the schema identifier and semver | Code review |
| Tests | Gaps listed | Specific refusal codes (`NOT_CANONICAL`, `EXTENSIONS_DISABLED`); immutability exercised as the owner; column-level privilege check; app role has no role memberships; cross-tenant evaluation RLS; duplicate keys; symlinks; trusted-key ids | 43 SDK + 137 Core tests |

## Also found while verifying

- The SCA gate flagged AssertJ 3.27.6 (CVE-2026-24400) pinned in the SDK; upgraded to 3.27.7.
- The licence gate flagged re2j ("Go License", runtime); approved by the product owner as a per-package exception.
- One full Core run showed two intermittent failures in 1.2 tests (403 instead of the expected status on a CSRF-protected POST); not reproduced in the following runs; assertions now print the response body if it recurs.

## Not covered / deferred

- M6 pre-production blocker (above). Assessment pinning and advisory blocking of completions: 1.3. KMS signer: 1.7.
