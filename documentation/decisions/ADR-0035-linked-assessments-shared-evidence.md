# ADR-0035 — Several standards: linked assessments, shared evidence, hints for another look

| Status | **Approved** 2026-12-30 by the product owner (M9 plan; chat choices: linked assessments, own sample library, small part of the monitoring now) |
|---|---|
| Refines | ADR-0025 (transition service), ADR-0033 (pack registry) |
| Sources | FR-MULTI-01 to 04, FR-CONT-01 to 04, P06-S32, CLAUDE.md §4; blocker B-06 |

**Context.** FR-MULTI-01 asks for assessments that cover several packs. Every part built since Phase 1 (statuses, guards, reports, completion, pinned pack version) relies on one pack for each assessment version, and `assessment_pack` enforces it. FR-MULTI-02 and FR-MULTI-04 ask that evidence is validated for each standard and that one standard never satisfies another.

**Decision.**
1. **One assessment for each standard, linked.** Two assessments of different packs can be linked when they have the same product and the same environment. Each keeps its own result, report, reviews and sign-off. They are shown side by side, without a combined number. This deviates from the wording of FR-MULTI-01; the requirements document is unchanged.
2. **Control library.** A versioned JSON file next to the packs says which requirements of which pack versions look at the same control. `psc-pack controls` checks it against the packs. The operator command installs it only with two approvers who are neither its author nor the operator; the database checks that again. One version is in use at a time. The sample library and its approvals are invented and marked `sample`. The source for real standards is open (B-06).
3. **Requested once.** A request can name linked assessments. The accepted file is offered there. A person can also offer evidence later. When the same file is uploaded again for the product, the existing evidence is named instead.
4. **Checked for each standard.** An offer counts for nothing. An assessor who neither offered nor contributed the evidence confirms scope, age, method and coverage, all four, for this standard. Only then does the database write `evidence_mapping`; it refuses such a row without an accepted offer. The questions of that standard are answered separately and judged by its own rules. An acceptance is for one set of questions (evidence definition): answers to another one about the same file count only after their own acceptance. Trust level and dates stay those of the original. An offer keeps the library version it was made with; it is accepted only if the library in use still connects the two.
5. **Withdrawal.** Withdrawing an accepted offer removes the mapping in an open version. Its answers no longer count, neither for a result nor as proof of a repair, and every conclusion made while it belonged to the requirement is open again, also "not satisfied". A repair that was accepted on it no longer counts either; the measure stays in the record, and the report says so. A closed version keeps its result and gets a hint. If the same evidence version is accepted again later, the answers already recorded for this standard count again: they are about the same file.
6. **Hints.** Four causes: evidence older than its standard allows, a changed value read from a connection, a new version of the standard, shared evidence that was replaced or withdrawn. Each names its requirements. A daily look, and one after each collected file, tells the responsible people once. New answers that are too old as well are a new reason. A hint never writes a status. Reassessment is the existing request for a new version.

**Alternatives.** Several packs in one assessment version (rejected for now: every status, guard, report and completion rule would need a pack dimension, and one open standard would hold up the others). Mapping evidence automatically (rejected: CLAUDE.md §4). A licensed control framework (open: B-06).

**Security.** Links, offers and hints carry the tenant and are under row-level security. Reading an offer needs access to the product. The second-person rule is checked in the service and by a trigger. Whoever accepted shared evidence counts as a contributor for that requirement: they may answer and conclude, but neither accept the conclusion nor confirm a critical result. Offering or withdrawing evidence is no judgement and has no such effect. An AI run is bound to one assessment; it does not get shared evidence, and the requirement is then named as not completely read. The names of linked assessments are shown only to those who can request or offer evidence. The fingerprint sent by the browser only leads to a hint; it never replaces a check. Threats TM-77 and TM-78.

**Compliance.** Reuse has a record for each standard with the four confirmations, the person and the time. With invented standards this proves the mechanism, not that real standards have these controls in common.

**Cost and scalability.** No new service and no cost. The daily look handles each assessment on its own, through the queue.

**Requirement impact.** FR-MULTI-01 (deviation), 02 to 04; FR-CONT-01 to 04 in part. Assessor qualification as part of FR-MULTI-02 follows with the second part of M9.

**Consequences.**
- A connection reads for an assessment only while it is open. A value that changes after completion is therefore noticed only once a new version is open.
- The library is not signed yet. That comes before M8. Until then nothing can be added to an installed version, and only a newer version can take its place.
- Not built: the other event kinds of FR-CONT-01, automatic reassessment, webhooks.
