# Security Review — Increment 1.3 (assessments, guarded transitions G1–G15, lifecycle, review queue)

| Field | Value |
|---|---|
| Date | 2026-12-01 |
| Reviewer | `security-reviewer` subagent (independent, read-only; CLAUDE.md §8) |
| Scope | Branch `phase1/1.3-lifecycle` on `de80dc9`: V5 migration, `transition/**`, `assessment/**`, `review/**`, new public APIs (`identityaccess.Members`/`StepUp`, `packregistry.PackCatalogue`, `tenancy.ProductDirectory.productOfEnvironment`), problem violations, operator advisory path, guardrail vocabulary, contract changes |
| Result | 0 critical, 0 high, 4 medium, 11 low, 4 info. All addressed or recorded below. Independent re-review: see the last section |

The reviewer ran no code and spot-checked the contract and schemas only (they had no shell). Fixes were verified by the tests named below, which were run (`make ci`, 243 tests).

## Findings and resolution

| ID | Finding | Resolution | Verified by |
|---|---|---|---|
| M1 | Database CHECK backstops turned a legitimate change to the basis of a Satisfied finding (validation, applicability, blocked test) into HTTP 500 with no refusal audit | The transition service first reopens the Satisfied finding (→ `assessment_in_progress`, source core, reason `DEPENDENT_FINDING_REOPENED`, acceptance cleared, finding-review tasks cancelled), then writes the change. Any remaining CHECK refusal maps to 409 `CONSTRAINT_REFUSED` and is audited as denied | `SecurityReviewFixesTest.m1ChangingTheBasisOfASatisfiedFindingReopensItInsteadOfFailing` |
| M2 | A review decision was applied to the requirement's current state, even if it changed after the task was raised | The task payload records the escalated value; applying a decision refuses with 409 `REVIEW_SUBJECT_CHANGED` if the value differs. A newer non-review proposal on finding or remediation cancels the live escalation task | `SecurityReviewFixesTest.m2ANewerProposalCancelsTheStaleEscalation` |
| M3 | Advisory review tasks raised by the pack operator left no tenant audit or outbox event | `create_advisory_review_tasks` writes an `audit_event` (`raiseReviewTask`, raised by the pack operator) and a `review.created` outbox event per task, in the same transaction | `SecurityReviewFixesTest.m3AndL9AdvisoryTasksAreAuditedAnnouncedAndNeverRecreated` |
| M4 | The new owner policies reach every `psc_owner` definer, not only the two cross-tenant functions | Recorded in the migration; a schema-guard test requires every other definer that touches assessment or review tables to filter on `app.tenant_id`. The added `owner_lock_versions` policy only allows locking (`WITH CHECK (false)`). A dedicated owner role for cross-tenant functions is a follow-up with the IaC roles | `SchemaGuardTest.definersTouchingAssessmentTablesStayInTheCallersTenant` |
| L1 | ETags restarted per version, so an ETag from version 1 could match version 2 | ETags carry the version number (`"av-<no>-<rv>"`, `"rs-<no>-<rv>"`) | `SecurityReviewFixesTest.l1AnEtagOfAnotherVersionNeverMatches` |
| L2 | Step-up did not bind the state being decided | For acceptance, completion and review decisions the step-up body is `{"ifMatch", "request"}` (contract text updated) | Existing step-up flows in `AssessmentLifecycleTest` and `ReviewMigrationIsolationTest` (now sign the bound body) |
| L3 | A `request_changes` comment was not recorded | Decision rationale (≤ 1000 characters, G13-checked) is kept in the decision's audit details | Code review |
| L4 | Any eligible reviewer could take over an assigned task; assignment had no Idempotency-Key | Self-claim only when unassigned or already self; reassignment needs a tenant-wide org_admin or compliance_manager; previous assignee audited; assignment is idempotent (contract updated) | `SecurityReviewFixesTest.l4OnlyAnAdministratorTakesOverAnAssignedTask` |
| L5 | An accepted scope exclusion could be superseded inside its version (conflict with ADR-0025 §4) | Resolved in line with the ADR: a trigger refuses superseding an accepted decision (409 `SCOPE_DECISION_GRANTED`); it changes only in a new version | `SecurityReviewFixesTest.l5AnApprovedExclusionIsNotSupersededInTheSameVersion` |
| L6 | A concurrent scope proposal could slip past the `scope_review` exit check; closed-version triggers read without a lock | Scope proposals and decisions share-lock the version; the closed-version triggers use `FOR SHARE` | Code review; existing suites |
| L7 | Acceptance SoD ignored the author of the evidence-validation judgement | G15 authors include `evidence_validation` proposals for acceptance and finding reviews | Code review; DB check in L8 |
| L8 | Database write functions trusted their arguments | `apply_requirement_transition` requires `p_actor = app.user_id` for human and review sources; `record_requirement_acceptance` requires the signed-in actor, a concluded finding, and an actor who authored no finding or evidence-validation proposal | `SecurityReviewFixesTest.l8TheAcceptanceFunctionChecksActorAndConclusion` |
| L9 | Advisory tasks could be recreated; concurrent completion could fail the advisory | One task per version and advisory ever; versions share-locked | `SecurityReviewFixesTest.m3AndL9…` |
| L10 | Migration and reassessment did not re-check entitlement | Checked when requesting and when applying a new version | `SecurityReviewFixesTest.l10AndL11EntitlementIsRecheckedAndNamesAreScreened` |
| L11 | G13 did not cover assessment names and review rationales | Applied to both | same test |
| I1 | Rows locked before the product-scope check | Product scope read first, then the lock | Code review |
| I2 | G8/G9/G13 heuristics are easy to get around | Accepted: N/A and exclusions always need human approval; term lists need the expert review ADR-0025 amendment 1 already calls for (open item) | — |
| I3 | G12 does not require per-requirement acceptance of Satisfied | By design (ADR-0025 §3): acceptance gates report issuance; enforce when reports arrive | Open item for reports |
| I4 | `TransitionService.approval` skipped silently on a row-version mismatch | Throws 412 | Code review |

Also found while testing the fixes: the V5 trigger functions did not pin `search_path`; all now `SET search_path = psc, pg_temp`.

## Re-review (independent, read-only, 2026-12-01)

All 22 items verified fixed from the code (M1–M4, L1–L11, I1, I4, search_path); the `owner_lock_versions` policy was confirmed not to widen owner writes. The reviewer ran no tests. New findings, fixed in the follow-up to commit `7b982a0`:

| ID | Finding | Resolution | Verified by |
|---|---|---|---|
| N1 (medium) | Review decisions locked task then version; cancellation and migration locked version then tasks: possible deadlock | One lock order everywhere (version, then its rows): `decideReview` share-locks the version through `VersionLookup.lockShared` before locking the task. Lock failures and deadlock victims map to 409 `CONCURRENT_UPDATE`, never 500 | Code review; full suite (no concurrency test yet: open item) |
| N2 | Every CHECK refusal became `CONSTRAINT_REFUSED` | Only status writes map to 409 `CONSTRAINT_REFUSED`; other CHECK refusals are 400 `INVALID_REQUEST` | Code review |
| N3 | Review rationales copied into the insert-only audit trail before DLP exists | The audit keeps the rationale's SHA-256 and length only until DLP screens free text (1.5) | Code review |
| N4 | Re-raising an escalation reused the old task and payload; stale tasks could never close | A new request on the same subject replaces the live task; a stale task can be rejected (closing it without effect) but never approved | `SecurityReviewFixesTest.n4AnotherEscalationReplacesTheLiveTask` |
| N5 | ADR text out of date for ETags and the step-up body | ADR-0025 amendment 1 and ADR-0032 §4 updated; both refinements approved by the product owner on 2026-12-01 (CLAUDE.md §10) | — |
| N6 | Schema-guard check was a substring match | Only listed definers may touch these tables; in-tenant ones must bind `v_tenant` and filter every query on it (comments ignored); new test that the owner's lock policy refuses cross-tenant updates | `SchemaGuardTest.definersTouchingAssessmentTablesAreKnownAndStayInTheCallersTenant`, `SecurityReviewFixesTest.theOwnerLockPolicyGrantsNoCrossTenantUpdate` |

Also added: M1 test for the applicability path (`m1EscalatingNotApplicableOnASatisfiedRequirementReopensTheFindingFirst`). Recorded as defence-in-depth debt: the database actor check covers human and review sources only (core, rule and AI sources arrive with their own identities in 1.6). `make ci`: 246 tests, 0 failures.
