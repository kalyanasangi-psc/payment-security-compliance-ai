# Pilot-first plan

| Field | Value |
|---|---|
| Status | **Approved 2027-01-01** by the product owner with five conditions (§2). P1 and P2 are finished (2027-01-02). P3 is released since 2027-01-02, with simulated AI only |
| Backlog items | [`COVERAGE_ASSESSMENT.md`](../review/COVERAGE_ASSESSMENT.md) §7 |
| Paused | AWS; paid AI calls |

## 1. Stages and milestones

**Stage 1** is a demonstration with invented data on one computer. It contains no PCI DSS content: that is blocked until usage rights (B-01) and reviewers (B-02) exist, and nothing invented is called "PCI DSS". **Stage 2** is a PCI DSS pilot with real data.

| # | Milestone | Backlog | Pull requests |
|---|---|---|---|
| P1 | Architecture, data flows, profile, scope | B1, Z7 | 6–7 |
| P2 | Evidence plan and coverage | B2 | 3–4 |
| P3 | AI-led assessment | B3, A3, part of B10 | 7–9 |
| P4 | Guided demonstration ready | A4, A6, parts of B7, B8 | 4–5 |
| P5 | Running it for customers | B4–B6, B9, B11, rest of B7, B8 | 13–19 |
| P6 | PCI DSS pack | F1 | 5–9 |
| P7 | Hosting, independent tests | C, G | 21–32 |

About 3 hours of Claude Code's time per pull request. At most two streams at a time: Core and portal; AI and measurement. Database changes, contract changes and full test runs happen one after another.

## 2. Conditions of the approval

| Condition | Where |
|---|---|
| An exclusion from scope rests on evidence, not only on a reason (FR-SCOPE-02) | P1 |
| A new architecture version shows what it affects, and the affected decisions are validated again (FR-ARCH-06, FR-CONT-03) | P1 |
| Z7 is resolved before any step starts by itself: changes of lifecycle and scope go through the transition service (ADR-0025 §2) | P1, before P3 |
| The evidence plan follows applicability: applicable, conditional, undetermined and pending requirements are planned; an approved "not applicable" cancels its entries, a later change brings them back (ADR-0025 §7) | P2 |
| All AI thresholds of NFR-AIQ-01 to 12 apply, and NFR-AIQ-13 is measured | P3; paid runs only after a separate approval |

## 3. Exit criteria

| # | P1 is finished when | State |
|---|---|---|
| 1 | All element types, relations, data flows and boundaries can be recorded, each with its source | Done |
| 2 | A confirmed version and its profile never change; an edit makes a new version | Done |
| 3 | Two versions can be compared; the comparison names the affected scope decisions and requirements | Done. Any two versions are compared by their parts. Decisions and requirements belong to an assessment, so its scope screen names them, for the version it rests on against the newest |
| 4 | After a change, affected decisions must be confirmed again before the assessment goes on | Done |
| 5 | The diagram is drawn from the model, can be edited, and exports as SVG, PNG and Mermaid | Done |
| 6 | Scope review cannot end while a component has no decision | Done |
| 7 | An exclusion without evidence or approval cannot become final | Done |
| 8 | Lifecycle and scope changes go only through the transition service (Z7) | Done |
| 9 | What the AI proposes counts only after a person confirmed it | Done. Whether a requirement applies is calculated by the rules of the standard from confirmed facts, and is not asked again; "not applicable" needs an approval |

| # | P2 is finished when | State |
|---|---|---|
| 1 | Every requirement and testing procedure that is not finally excluded has plan entries with all 12 attributes, or "unknown" | Done |
| 2 | Approving or reopening "not applicable" cancels or restores the entries | Approving cancels. An approved decision is never changed (FR-REV-03), so it is reopened by a new assessment version, which plans anew. Done in this form; the owner is told of the difference |
| 3 | Interviews and observations can be recorded; the seven ways of collecting are told apart | Done |
| 4 | Drafts are marked and never count as evidence | Done |
| 5 | All 16 counters are shown and agree with the catalogue | Done |
| 6 | A missing requirement or procedure is an error and blocks completion | Done |

| # | P3 is finished when | State |
|---|---|---|
| 1 | A person switches "AI-led" on for an assessment (off by default) and off again. Core then starts the steps in order; scope, "not applicable", test permission, critical results, acceptance and completion stay with people | Done |
| 2 | Every requirement and every testing procedure is accounted for: judged, left to a person with its reason, or not applicable. The numbers add up to the catalogue, also for the large invented standard (230 assessable requirements) | Done. 300 of 300 requirements of the large invented standard. A procedure without a usable answer of the AI is named as not judged |
| 3 | After a crash of the AI service or of Core the assessment goes on by itself, without a second proposal for the same requirement | Done. Tested by ending the AI service in the middle of a run |
| 4 | No run stops at its limit of 500 tool calls because of the size of the standard | Done. Parts of 8 requirements for judging, 40 for applicability |
| 5 | Every conclusive result of the AI gets a second opinion by itself. It never replaces the confirmation by a person | Done, with a limit: after two runs that gave none the requirement is named for the person who decides. Codex counts this as not fulfilled |
| 6 | The AI proposes evidence and tests from the plan and the catalogue; it starts no test | Done |
| 7 | Contradictions between answers are found across requirements, and one view shows how a result came about | Done |
| 8 | A report draft exists: results only from the data, text of the AI marked as such and checked | Done. The check of the words refuses known claims; it cannot know every one. The text is marked as written by an AI |
| 9 | The assessment pauses at the cost limit and says why it waits | Done. Money and the number of runs are told apart |
| 10 | The invented company goes from documents to the report draft with simulated AI, where people only decide. The thresholds of NFR-AIQ-01 to 12 are measured on it, NFR-AIQ-13 is reported. The quality of a real model stays unproven until a paid run is approved | Done with simulated AI. NFR-AIQ-11 (data of another company) is measured by its own tests with several companies, not on this one; Codex counts this as not fulfilled. NFR-AIQ-13 is reported |

Each milestone also needs: CI green, no open critical or high finding, an independent Codex review, and a walk through the new screens.

## 4. Release gates

| Gate | Allows | Needs |
|---|---|---|
| R1 | Demonstration with invented data | P1–P4; automated parts of gates 1, 2, 3, 7, 15–21 and 28 |
| R2 | PCI DSS pilot with real data | R1, P5–P7; all gates that apply (ADR-0027); the platform's own PCI scope; approval per pilot |
| R3 | General sale | R2; prices and payment provider; all gates of the released scope |

**Only the product owner can start:** B-01, B-02, the firms for the penetration test and the platform's PCI scope, the local acceptance test, lifting the AWS pause.
