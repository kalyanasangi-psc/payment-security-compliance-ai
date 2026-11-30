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
