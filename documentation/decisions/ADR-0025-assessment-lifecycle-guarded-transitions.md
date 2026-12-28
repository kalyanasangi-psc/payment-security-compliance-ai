# ADR-0025 — Assessment lifecycle state machine and guarded state transitions

| Status | Proposed · 2026-11-30 (resolves AR-09, AR-14, AR-15, AR-16, AR-17, AR-18) |
|---|---|
| Sources | P02-S07, P05-S26, P05-S27, P06-S30, P06-S31, P06-S33, P09-S50, P09-S52, R-05 |

**1. Core owns the lifecycle.** A Core state machine implements the P05-S26 workflow (plus D-2 Revise-scope and an explicit **Pending test results** state). Graph runs are started and resumed only by Core.

**2. Guarded writes.** Every write to applicability, scope, evidence-validation, finding, remediation, approval or assessment-lifecycle status goes through Core's **transition service**, which runs the Compliance Guardrail Engine **in the same database transaction**. The AI service can only *propose*. No API can set `Satisfied`, `Not Applicable`, a final scope exclusion, remediation closure or assessment completion without passing the guardrail, whoever the caller is.

**3. Bar for `Satisfied`.**
- Each pack sufficiency rule states the **minimum evidence trust level** and the **required procedure types** (document review, configuration evidence, interview, observation, test).
- Declaration-only or AI-interpretation-only support resolves to `Insufficient Evidence` or `Assessor Review Required`, never `Satisfied`.
- Requirements may be tagged **critical** in the pack (expert-approved). Critical requirements always get independent verification.
- A `Satisfied` result appears in an issued report only after **per-requirement human acceptance** by a reviewer (the UI may batch, but each acceptance is recorded individually).

**4. Approvals — three kinds** (replaces the old FR-REV-03 wording):
- *Pending approval requests* expire if unanswered and return to the queue.
- *Forward-looking authorizations* (test windows, assessor access, support access) have validity windows.
- *Granted approvals* are immutable. They can only be superseded in a **new assessment version**; history is never changed.

**5. Pack-version defects.** Pack versions have states `Published → Advisory → Withdrawn`. An advisory flags every assessment and report pinned to the version, blocks new completions on it and creates reviewer tasks. Moving an open assessment to a new pack version requires **human-approved migration**, recorded as a new assessment version. Standard or rule update events produce an **impact report and migration proposal**, never automatic re-pinning.

**6. Rule determinism.** The CEL extension-function library and the fact-resolver schema form a versioned **rules runtime**. Its version is pinned per assessment and logged in every rule evaluation; changes run the pack regression suites and count as rule-affecting releases.

**7. Applicability before planning.** Evidence and test planning covers Applicable, Conditionally Applicable, Undetermined and *pending* Not Applicable requirements; if a pending N/A is approved its planned items are cancelled, if rejected they remain. Nothing is skipped while an N/A awaits approval.

**Security / Compliance.** Prompt injection or a buggy node cannot write a compliant conclusion; history is immutable; defects are visible.
**Requirement impact.** FR-ASM-02/06/07, FR-GRD-03/06, FR-VAL-06, FR-REV-03, FR-PACK-10/11, FR-RULE-06, NFR-AIQ-02.

**Amendment 1 · 2026-12-01 (increment 1.3, approved with the 1.3 plan).** Implementation decisions; they resolve the conflicts found while planning 1.3.
- **States.** The 19 lifecycle states of `assessment.schema.json` are authoritative (LLD §4 table plus `created`, `remediation`, `cancelled`). Lifecycle changes are **guarded human transitions** (`POST /assessments/{id}/lifecycle-transitions`). Core computes each exit predicate; an unmet predicate is refused with a blocking list and never escalated. Phase 1 has no graph runs, so a person advances the state. Predicates whose data arrives later (evidence plans, test plans, reports, verification graphs) are evaluated over the data that exists. Where that data cannot exist yet, the predicate is recorded in the history as `not_yet_available`; such a predicate never makes a requirement more favourable. `approved_readiness` is reachable only through `requestCompletion`.
- **Owner.** The `transition` module owns `requirement_status`, its append-only history and `status_proposal`. No other code writes those tables: an architecture test and the database grants (the table is written only through one definer function) enforce it.
- **Initial values.** Applicability `undetermined`, collection `not_requested`, validation `not_validated`, testing `not_required` (meaning "no Core-recorded test plan"; Phase 4 planning moves it to `planned`), finding `not_assessed`, remediation `none`, approval `not_required`. Only assessable catalogue requirements are enumerated; group headings are not.
- **Proposable dimensions.** Humans and rules propose `applicability`, `evidenceValidation`, `finding` and `remediation`. `testing` and `evidenceCollection` are **Core-only** (G14): Core writes them from test-job and collection records.
- **ESCALATE targets.**
  - Applicability → `not_applicable_pending_approval`, with a `not_applicable_approval` task.
  - Finding → `assessor_review_required` (G5 `verification_escalation`, or a `finding_acceptance` task).
  - Remediation → `closure_submitted`, with a `remediation_closure` task.
  - A decided task applies its outcome through the transition service again.
- **Concurrency.** ETags carry the version number so that an ETag of another version never matches: requirement rows `"rs-<versionNo>-<row_version>"`, the assessment `"av-<versionNo>-<row_version>"`, review tasks `"rt-<row_version>"`. `proposeRequirementStatus`, `acceptRequirementConclusion`, `assignReviewTask` and `decideReview` require If-Match; so do `requestCompletion` and lifecycle transitions (assessment ETag). Lock order is always the version row first, then its requirement or review rows.
- **Step-up binding for If-Match operations.** For `acceptRequirementConclusion`, `requestCompletion` and `decideReview` the step-up digest (ADR-0032 §4) is computed over `{"ifMatch": <If-Match value>, "request": <request body, or {} when there is none>}`, so the user approves the exact state being decided.
- **Status of the two items above.** Both were added after the 1.3 security review (findings L1, L2) and refine a shared contract. Approved by the product owner on 2026-12-01 (CLAUDE.md §10).
- **Review tasks.** A task has a status (open, assigned, decided, expired, cancelled), assessment, assignee, creation time, due time and expiry. `POST /reviews/{id}/assignment` lets a reviewer self-assign. A tenant-wide `org_admin` or `compliance_manager` may assign another eligible reviewer. Pending requests expire and return to `open`; tasks past their due time are flagged overdue.
  - Decision vocabulary: approve → `accepted`, reject → `rejected`. `request_changes` leaves the task open with the comment recorded.
- **SoD (G15).** The proposal author, run initiator, and uploader or collector of cited evidence may not accept or approve. Authors are recorded in `status_proposal`; runs and evidence come through ports that are empty in Phase 1.
- **Fail-closed ports.** Evidence facts and trust (1.5), verification records and AI runs (1.6), and Core test records (Phase 4) are read through ports. In Phase 1 these report "none", so G2–G5, G8, G11 and G14 downgrade, escalate or reject. **No requirement can reach `satisfied` until real evidence exists.**
- **Scope decisions (minimal).** A decision is proposed per component with a justification. Every `out` decision needs a `scope_approval` review. G9 rejects exclusions justified only by encryption, tokenization or segmentation. G9 uses a deterministic keyword-and-category heuristic whose term list needs expert review.
- **Pins.**
  - `packs`: exactly one pinned pack version in Phase 1 (FR-ASM-01).
  - `rulesRuntime`: the exact registered runtime version.
  - `workflowVersion`: `1.0.0`, the Core state-machine version.
  - `knowledgeVersion`, `promptSetVersion`, `modelConfiguration`, `dlpRecogniserVersion`: `null` until 1.5/1.6. The schema allows null; nothing that depends on them can run.
  - `architectureVersionId`: nullable until Phase 2.
- **Completion (G12).** Completion is refused with a blocking list while any of these holds:
  - an assessable requirement has undetermined, conditional or pending-N/A applicability;
  - a finding is `not_assessed` or `assessment_in_progress`;
  - a review task is open or assigned on the version;
  - the pinned pack version is under advisory or withdrawn;
  - a blocked test has a Satisfied requirement.

  On success the version gets `immutable_at`. A trigger then refuses every change to that version's rows (gate 20); later changes need a new assessment version.
- **Migration (gate 19).** `requestNewAssessmentVersion` with `migrateTo` creates a `migration_approval` task (tenant-wide compliance manager or org admin; not the requester). Approving it creates version n+1 pinned to the target pack version, which must be published and newer, and re-enumerates the requirements from the target catalogue. The prior version and its history stay unchanged and readable.
- **Advisories (FR-PACK-10).** Assessments pinned to a version under advisory are flagged (`advisory: true`), cannot complete, and get one `pack_advisory_review` task per open assessment version. When the operator raises the advisory, a narrow definer function creates the tasks in the same transaction; the operator role gets no other access to tenant data.

**Amendment 2 · 2026-12-28 (milestone M2, approved with the M2 plan). A person records what evidence shows.** The sufficiency rules need facts, and until now nothing could supply them, so no requirement could become Satisfied.

- **Who and what.** An assessor opens the cleaned text of a piece of evidence and answers the questions that the pack asks about it (`questions` of the evidence definition: a fact name, yes/no or whole number of at most nine digits, and a text). They also give the date the evidence is from and how they checked it (`document_review`, `configuration_evidence`; interviews and observations follow later). Answers are never text, so nothing from the evidence is copied.
- **The rule decides, not the person.** Answers become the facts `evidence.<factKey>.<fact>` of the pack's rule. G2, G3 and G4 stay as they are. A claim of sufficiency is lowered as well when:
  - no answer is young enough for the stricter of the rule's `maxEvidenceAgeDays` and the definition's `validityDays` (`GUARDRAIL_G2_EVIDENCE_TOO_OLD`);
  - answers from young enough evidence contradict each other, whether cited or not (`GUARDRAIL_G2_ANSWERS_CONTRADICT`);
  - the answers a rule relies on come from evidence that is below its trust level, not cited, or not checked in every way the rule asks for.
- **Second person.** Whoever contributed the evidence may not record what it shows. Whoever recorded an answer, also one that was replaced since, counts as a contributor and may not accept the conclusion (G15). They may propose it.
- **History.** An answer never changes. A later one for the same evidence and definition takes its place, and a requirement whose evidence was judged already is judged again; a Satisfied finding is reopened. Recording and claiming sufficiency lock the same row, so neither misses the other.
- **What stays impossible.** A critical requirement still needs an independent verification (G5) and cannot become Satisfied yet.
- **Completion** is bound to a fingerprint of the results that the person saw; Core refuses it if any result changed since (`RESULTS_CHANGED`). It also checks the evidence of every Satisfied requirement again, because evidence grows too old without any change (`GUARDRAIL_G12_EVIDENCE_OUTDATED`). The field is optional, so earlier clients keep working.

**Residual.** Core cannot know whether an answer is true; it rests on the assessor, the second person and the audit trail. The date of the evidence is what the assessor states. Two people of the same company can agree on a wrong answer.
