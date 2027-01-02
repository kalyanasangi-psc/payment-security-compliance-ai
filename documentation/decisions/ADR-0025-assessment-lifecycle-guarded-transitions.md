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

**Amendment 3 · 2026-12-28 (milestone M3, approved with the M3 plan). When a fix counts.** G11 closes a remediation only with validated evidence and a reviewer. Until now nothing could supply either.

- **Gaps are computed** from the status of each requirement, in the seven classes of FR-GAP-01, and never stored a second time. Missing evidence is a class of its own, not a failure. A failure is "confirmed" only after a second person accepted it.
- **One open measure per requirement and version** plans the fix: recommendation, impact, priority, components, responsible person, due date, whether to test again. While it is open it alone moves the remediation status; proposals beside it are refused (`REMEDIATION_TRACKED`).
- **Proof** must be accepted evidence for that requirement, received after the measure opened. The answers recorded about it must meet every sufficiency rule of the requirement, and its date may not be before the day the measure opened (one day of tolerance for time zones). Only answers about such evidence are looked at, and every file the report names must have been read.
- **A rejected attempt** is over: when an uninvolved reviewer rejects a report, answers about the evidence it named no longer count, unless a later report names that evidence again. Otherwise one failed attempt would block the measure, and people would be tempted to alter a true answer. Contradicting evidence that was not named keeps counting, and the reviewer sees it, also when nobody has read it.
- **Who accepts.** Nobody who created or changed the measure, was ever responsible for it, reported it, supplied the proof or recorded what it shows (G15). The database refuses the first four as well. Whoever rejected an earlier attempt may decide about the next. For every approval, also of other reviews, this is checked once more under the lock of the requirement, so that nobody can record an answer and approve at the same moment.
- **After the acceptance** the finding goes to "assessment in progress": the requirement is judged again and never becomes Satisfied by itself. From then on only answers about evidence from after the opening of the measure count for this requirement on this version. Otherwise the old "no" would contradict the proof (amendment 2) until it is a year old. Later evidence that says the opposite counts again. The requirement page marks what no longer counts.
- **New version.** Open measures are taken over with their opening time and everybody involved, and refer to the earlier one.
- **Completion** names the accepted files that nobody has recorded an answer about, and needs an explicit confirmation if there are any (`UNREAD_EVIDENCE`).

**Residual.** "Test again" is shown to the reviewer but not enforced before security testing exists (M7). The fix of a critical requirement can be reported but not accepted while its rule asks for evidence straight from a system (M6).

**Amendment 4 · 2026-12-29 (milestone M4, approved with the M4 plan). AI suggestions.** A suggested answer is not an answer: guards and rules read only what a person recorded (amendment 2). Taking a suggestion over records the assessor's own answers under the same checks, and the record names the suggestion. AI conclusions still go to an assessor (G16), and whoever started the run cannot accept them (G15). The second opinion of the AI is not an independent check in the sense of G5. The preview of the rules now uses the same facts as the decision, including age and contradiction.

**Amendment 5 · 2026-12-29 (milestone M6, approved with the M6 plan). Confirmation of critical results.** G5 asks for an independent check before a critical requirement is Satisfied. This check is made by a person, not by a separate AI graph as FR-VER-01 describes it:

- An assessor who had no part in the evidence, the connection it came through, the answers or the conclusion confirms it with a passkey, as the review `verification_escalation`.
- At that moment the rules of the pack run again, and Core compares: exactly the same evidence versions, answers and conclusion. Otherwise it is refused.
- `verification_record` stores what was confirmed. The database refuses a record without the approved review, by another person than its decider, by somebody with a part in the evidence, or on changed evidence or answers. That nobody confirms the result of an AI run they started is checked in Java only.
- If evidence or an answer is added or changed later, the confirmation no longer counts: the finding opens again or the completion is blocked (`GUARDRAIL_G12_CONFIRMATION_OUTDATED`).
- A confirmation belongs to the one decision it was made with. Whatever reopens the result, the next conclusion needs a new one; the database refuses "Satisfied" with an earlier one.
- The confirmer sees when the evidence was read, which date it was given, and whether the product read something else or could not read the answer. Collected evidence cannot be dated later than it was read.
- The second opinion of the AI is shown to the confirmer and counts for nothing.
- The confirmer took part from then on, so the final acceptance (G15) needs a third person.

Answers that the product read itself are suggestions as well. The pack says which value answers which question. If anything was not read, or a job of the build has no such check, nothing is suggested. An approval counts only for the state that was merged, and a rule only if nobody is exempt from it. An assessor saves the answers; a differing value stays visible, also to the confirmer. The findings of a scanner report never set a result.

**Amendment 6 · 2026-12-30 (milestone M9, approved with the M9 plan). Sign-off by an outside assessor.** It is a decision about one report, beside the results and never instead of them.

- **Who.** An active outside assessor with a recorded qualification for this standard that is valid today, and a declaration of independence for this version. Nobody signs off an assessment in which they supplied evidence, whichever of their accounts they used.
- **Decided** means that a person decided. “Satisfied” and “not satisfied” need the acceptance. “Insufficient” and “missing evidence” cannot be accepted, so they count once a person said exactly that, on the evidence and answers of today. What the AI, Core or a rule made of something else waits until a person says the same. Results that completion refuses as outdated are not signed off either.
- **Qualification.** Two different people, both platform operators and neither of them the assessor, record it after a check by hand, with an end date of at most three years. One operator can withdraw it. A qualification that ends later leaves the earlier sign-off visible, with its date and the qualification as it was that day.
- **No `If-Match`.** The content of a report never changes; the checksum in the request and in the passkey takes its place.
- **What.** Exactly the results the report shows: the passkey confirms the checksum of the report, and the results must be the current ones and all decided. When a result changes, the sign-off no longer applies, and the report says so.
- **Label.** Only then does the report carry `qualified_assessor_reviewed`. It still says that it is no certification. For the invented standards it also says that standard and qualification are invented. "Formally approved" is not built (B-02).
- **Notes** of assessors and compliance managers on a requirement change no result and are never altered. An observation is not a finding.
- The database checks these conditions once more when the sign-off is written, except whether accepted results are outdated.
- Two people means two operators with verified e-mail addresses that differ. Without an address to compare it is refused.

**Residual.** The platform cannot check a qualification by itself; it rests on two operators. Whether a standard is invented is what they state; all qualifications for one standard must say the same, and one that was invented once stays invented, also after a withdrawal. A mark in the standard itself comes before real standards. Independence is what the assessor declares: only own evidence is checked, from every account with the same e-mail address. An account with another address is not recognised, and neither is it checked whether another account judged a result. An assessor can say that evidence is missing and then sign off alone; that never makes a requirement look met.

**Amendment 7 · 2026-12-30 (A2, approved with the A2 plan). Step checks on real data, and reasons.** Three exit conditions of amendment 1 were recorded as `not_yet_available` and never stopped anything. They now do:

| Condition | Met when | Otherwise |
|---|---|---|
| `plans_saved` (planning → collection) | evidence was requested or received for at least one requirement that applies, or none is left without a request or a record that it is missing | `LIFECYCLE_NO_EVIDENCE_REQUESTED` |
| `collection_attempted` (into validation, from collection, the security tests or the repairs) | every requirement, except those approved as not applicable, has requested or received evidence, or a person said last, with a reason, that it is missing | `LIFECYCLE_EVIDENCE_NOT_REQUESTED`, with the number and the first ten ids |
| `verifications_recorded` (verification → gap analysis) | no confirmation of a critical result is open; a rejected one is decided too | `LIFECYCLE_CONFIRMATIONS_OPEN` |

- "Received" and "missing" say nothing about the result: the guards still decide that. Assessments past a step and older history entries do not change.
- Rejecting a review, asking for changes, rejecting a conclusion and proposing a status need a reason with visible characters (400 `RATIONALE_REQUIRED`). For decisions with a passkey this is checked before the approval is used up.
- A "missing" recorded before reasons were enforced counts only if its reason shows something. A person may say "missing" again to add or replace the reason; each time is kept in the history. Repeating any other evidence judgement is refused as before (409 `NO_CHANGE`).

**Residual.** Since V44 a plan per requirement and testing procedure exists as well, and a missing entry stops the same step (P2, §7). Asking for evidence is enough to go on; whether it arrives is judged in validation. `verifications_recorded` looks only at confirmations of critical results: an AI finding that waits for acceptance, or a result its author opened again, is caught at completion (G12). The passkey order for rejecting a conclusion is: reason, passkey, then segregation of duties, as before.

**Amendment 8 · 2027-01-01 (milestone P1, question Z7, approved with the pilot plan). Lifecycle and scope through the transition service.** Section 2 and FR-GRD-06 name one service for every guarded change. Until now the assessment module checked and wrote the lifecycle and scope decisions itself.

- **One way.** `AssessmentTransitions` in the `transition` module takes every step of the lifecycle, closes a version that a new one replaces, records scope decisions and applies what the second person decided. It asks for the conditions itself (`LifecycleConditions`, implemented by the assessment module) and runs guards G9 and G13. Callers check only who may see and ask.
- **The database enforces it.** The program's user can no longer write the state, its history or a scope decision, nor make a later version or say which version is the current one (V45). Four functions do. State and history are written together. A review starts undecided, and a person decides it in their own name: whoever it is assigned to, as long as the assignment runs.
- **A step** needs its edge, the row version, the person who acts and exactly the conditions of that edge: none missing, unknown or repeated. The database then looks itself, in the stored rows, whether they hold, whatever the program says: the profile approved since the assessment came to that step, the scope and its open exclusions, applicability, a stored evidence plan without gaps, evidence asked for, tests, open confirmations, a report, and for completion every result and every open review. Since V46 also a confirmed architecture, a profile that rests on the newest one, no open or refused confirmation after a change, a decision for every component, and evidence for every exclusion.
- **The next version** comes from one approved request: of this assessment's current version, for the pack version that was approved, decided by a second person. Closing the old version and making the new one is one step, and a request counts once.
- **A scope decision** that excludes something has its open review; the person who decided that review is not its author. The approval is used in the transaction that gives it. Nothing recorded before V45 proves which approval belongs to which exclusion, so in versions that go on the upgrade puts every approved exclusion to a second person again, as a new question beside the old record, with an entry in the audit trail. An assessment already past the scope review goes on working meanwhile, but is not completed before they have approved. The same holds for a profile that waits for its confirmation. Versions that are over keep their records. Capitals make no other component.
- **A closed version** keeps its results, scope, pins and history. One step is left to a completed version as long as it is the current one: from `approved_readiness` to `monitoring`, which adds a line to the history and changes nothing else.
- **What did not change.** States, edges, conditions, messages and the interface.

**Residual.** Some conditions need the rules engine or the text of the pack, so only the program checks them: that exclusions and "not applicable" still follow from the facts, that an entry of the plan says what the pack says, that the report is of the present results, that no confirmed fact differs from the profile, that a component somebody only mentioned has its decision, and that the evidence behind a result is still sufficient. The database requires that the program recorded them as met. It also takes the results of a requirement as the program stored them: a wrong "not applicable" of the program itself, without its approved review, would count (backlog A6). Whether a scope decision comes from a person or from the AI is what the program says. It takes the acting person from the program's session, so it protects against mistakes of the program, not against somebody who runs any SQL as the program's user.

**Amendment 9 · 2027-01-02 (milestone P3, approved with the pilot plan). AI-led assessments.** Section 1 lets Core start the graphs. Until now a person started each run and took each step.

- **Switch.** Off by default. A person who may start AI runs and take lifecycle steps switches it on for one assessment version, and anybody with those rights switches it off. It ends with the version.
- **Who acts.** Core decides what comes next, by fixed rules, from stored data only; the AI never does. It acts in the name of the person who switched it on. Before each step it reads their membership, roles and products again, and stops if anything is missing. History and audit trail say "AI-led". As that person started the runs, they cannot accept the results (G15).
- **What it may do.** Start and resume AI runs, take a lifecycle step whose conditions hold, ask for planned evidence, and create the draft of a report. Every step uses the same services, guards and database checks as a person's.
- **What it never does.** Decide a review, use a passkey, confirm a profile or an architecture, exclude anything, approve "not applicable", say that evidence is missing, permit or start a test, accept or confirm a result, choose between repair and report while gaps are open, enter the final review's decision, complete or cancel.
- **Batches.** A validation run gets a fixed batch of requirements, small enough for its limits, which do not change. Which run has which requirement is stored. A requirement that two runs did not finish is left to a person. So every requirement is processed, waiting, or left to a person, and the three add up.
- **Testing procedures.** A conclusive result of the AI judges every testing procedure of the requirement in the pinned catalogue. Core refuses one that leaves a procedure out or does not follow from them.
- **Second opinion.** Each conclusive result of the AI gets a verification run by itself. It is shown to the person who decides and counts for nothing else (amendment 5). If no usable one exists, the person is told so, and their approval needs a written reason (condition of the acceptance of P3, 2027-01-02).
- **Pause.** No room under the limits for cost or runs, a failed run, or a decision of a person: the assessment waits and says for what. After five runs in a row that ended early by their own account, only a person starts the AI again, as each try may cost money.

**Residual.** Core keeps working for a person who is not signed in. That is limited to the list above, to their present rights and to one assessment, and one switch ends it.
