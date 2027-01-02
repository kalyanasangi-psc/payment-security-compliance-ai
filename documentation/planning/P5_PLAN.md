# P5: running the product for customers

| | |
|---|---|
| Status | **Proposed 2027-01-02.** Starts only after the product owner has approved this plan **and** accepted P4 |
| Basis | [PILOT_PLAN](PILOT_PLAN.md); backlog B4–B9, B11 and the rests of B10, B12, B13 and A6 in [COVERAGE_ASSESSMENT](../review/COVERAGE_ASSESSMENT.md); [RELEASE_GATES](RELEASE_GATES.md); [NFRS](../requirements/NFRS.md) |
| Stays paused | AWS and paid AI calls. P5 is built and tested on one computer, with invented data and the simulated AI |
| Does not reach | The pilot with real data (gate R2). That also needs P6 (PCI DSS content) and P7 (hosting, independent tests) |

## 1. Where we stand

| Topic | There today | Missing |
|---|---|---|
| Operators | Own sign-in, passkeys and two-person requests, as an interface only | Every screen; a list of companies; health and cost |
| Data of a company | Automatic cleaning of short-lived data | Signed export, retention periods, closing a company. 94 tables hold company data, and many refuse deletion on purpose. Locally one key serves all companies |
| Support | A role without rights | Everything |
| Operation | A few measurements; a request number inside Core | Traces across all services, alerts, any load figure, test coverage |
| Product | 6 of 20 report types; reviews can be taken but not handed over | Word, official result terms, outside test reports, conflicts of interest |

## 2. Work packages

Hours are Claude Code's working time at about 3 hours per pull request (PR), with reviews and CI; more for deletion. Your time and outside work are not included.

### Stream 1: operators and company data (Core, database, operator screens)

| # | Package | PRs | Hours | Needs |
|---|---|---|---|---|
| 1.1 | **Operator screens, part 1:** sign-in with passkey, companies, two-person requests, operators. Own address; customers never load this code | 1 | 4 | — |
| 1.2 | **Signed export:** original records, files as kept, list of checksums, signature, and a small program that checks it without our product | 1 | 4 | — |
| 1.3 | **Retention:** periods per company within fixed limits, preview of what would go, a log line for each deletion, a hold that stops deletion | 1 | 3 | D3 |
| 1.4 | **Support access:** request, approval by the company, at most 4 hours, read only, every access visible to the company; list of sub-processors with notice of changes | 1 | 4 | 1.1, D1 |
| 1.5 | **Closing a company:** export, waiting period, deletion of rows, files, AI checkpoints and the company's own key, statement with dates | 2 | 8–10 | 1.1, 1.2, 1.3, D2 |
| 1.6 | **Operator screens, part 2:** standards, plans, qualifications, register of test tools, health, usage and cost | 1 | 3–4 | 1.1, 2.2 |
| | **Stream 1** | **7** | **26–29** | |

### Stream 2: operation, quality and product (services, CI, portal)

| # | Package | PRs | Hours | Needs |
|---|---|---|---|---|
| 2.1 | **Checks in CI:** test coverage, breaking changes of the interface, browser walk, contrast, scan of all images, harmless scan of our own product | 1 | 3–4 | D6 |
| 2.2 | **Measurements and traces** through Core and the three Python services with one request number; no content in logs | 1–2 | 4–6 | D6 |
| 2.3 | **Alerts** for security events, stuck queues, failed jobs and AI errors, each with a short instruction | 1 | 3 | 2.2 |
| 2.4 | **Load and fairness:** load test, two Core instances side by side, fair share between companies, size limit for requests | 1–2 | 4–6 | 2.2 |
| 2.5 | **Reviews:** assign, delegate, escalate; a declared conflict of interest stops an approval; other languages go to a person | 1 | 3 | — |
| 2.6 | **Outside test reports first:** age, target, method and coverage are checked before a new test is proposed; the two invented standards need different tests | 1 | 3 | — |
| 2.7 | **Reports:** Word, official result terms, 13 more types (19 of 20; the last needs continuous compliance) | 2 | 6 | 2.6 for the test reports |
| 2.8 | **AI and standards register:** record of approved models and prompts with their measurement; invented standards marked `testOnly` | 1 | 3 | D5 |
| | **Stream 2** | **9–11** | **29–34** | |

### Together

| # | Package | PRs | Hours | Needs |
|---|---|---|---|---|
| 3.1 | Corrections from your P4 acceptance test. High findings come before everything else | 1–2 | 3–6 | Your findings |
| 3.2 | Final check: complete operator run, load figures, Codex review | 1 | 3 | all |

**Total: 18–21 PRs, 61–72 hours of work.** The pilot plan said 13–19 PRs and 39–57 hours. The difference is the `testOnly` mark, the model register, fairness, corrections from acceptance, and a higher figure for deletion.
With two streams about **35–45 hours elapsed**, plus waiting for your decisions. For comparison: P1–P4 were planned with 19–23 PRs and merged as 14, within about 30 hours by the clock.

## 3. Order and parallel work

| Step | Stream 1 | Stream 2 |
|---|---|---|
| 1 | 1.1 operator screens | 2.1 checks in CI, so that they protect all later work |
| 2 | 1.2 export | 2.2 measurements and traces |
| 3 | 1.3 retention | 2.3 alerts, 2.5 reviews |
| 4 | 1.4 support access | 2.6 outside test reports, 2.8 register |
| 5 | 1.5 closing a company | 2.7 reports |
| 6 | 1.6 operator screens, part 2 | 2.4 load and fairness, on the almost finished product |
| 7 | 3.2 final check | |

- **Critical path:** 1.1 → 1.4 and 1.1/1.2/1.3 → 1.5 → 3.2. Any delay in stream 1 moves the end.
- **One at a time across both streams:** database migrations, changes of the interface contract, full test runs, browser walks and load tests. More than two streams would collide there.
- **If you need it shorter:** 11 of the 13 report types in 2.7 and the register screens in 1.6 can follow later. That saves about 5 hours. Nothing in 1.2–1.5 or 2.2–2.4 should be dropped before real customers.

## 4. Done when

| # | Criterion | Measured by |
|---|---|---|
| P5-1 | Two operators create a company, book a standard and a plan and invite its administrator, using screens only. No operator page or interface answers on the customer address | Browser walk, address test |
| P5-2 | An export passes the separate check program; changing one byte in any file makes it fail | Test for each kind of file |
| P5-3 | Retention deletes exactly the expired records, logs each, and keeps everything on hold | Test with a moved clock |
| P5-4 | After closing a test company: 0 rows and 0 files with its content (only the audit record without content stays, as ADR-0017 says); its key is gone; the audit chain still verifies; a second company is unchanged, compared row by row | Test over **all** tables with company data. A new table without a deletion rule fails the build |
| P5-5 | Without approval support sees nothing (404). Approved access ends by itself after at most 4 hours and at once when the company withdraws it; 100 % of accesses appear in the company's activity log | Access tests for every operation |
| P5-6 | One request number leads from the browser through Core, AI, evidence and test service. 0 seeded secrets or card numbers in logs and traces | End-to-end test, log scan |
| P5-7 | Each alert is raised once deliberately and arrives within 5 minutes; stuck messages within 15 | Fault test |
| P5-8 | Pilot size: 10 companies, 50 people at once, 1,000 requirements and 2,000 evidence items in one assessment. 95 % of reads under 500 ms, recalculation under 10 s. One company at its limit slows the others by less than 20 % | Load test, report in the repository |
| P5-9 | Two Core instances on one database: no job runs twice, no decision is lost when one is killed | Fault test |
| P5-10 | A suitable fresh outside report replaces a planned test, an old or unsuitable one does not. A person with a declared conflict cannot approve. An overdue review reaches someone else | Tests and browser walk |
| P5-11 | 19 report types in PDF, Word, Excel and JSON as applicable; official terms only where the standard maps them | Each type and format generated |
| P5-12 | New code at least 80 % covered, guards and access decisions 100 %; a breaking interface change stops CI | CI |
| P5-13 | CI green, no open critical or high finding, independent Codex review, tenant isolation tested for every new table and operation | As in P1–P4 |

**Load figures from this computer are a first indication, not proof of gate 23.** They are measured again in the hosted installation (P7).

## 5. Fit with the target architecture

- Six deployment units, module borders, two separate addresses and the two-person rule stay. No new service, no change of an old migration, no PCI rule in common code.
- **Closes or narrows gaps of the conformance matrix:** administration portal (UI-03), operator interface (IF-02), signed export (UI-02, EN-09, FL-06), reporting (EN-11), model register (KM-03), supply chain scans (SC-09).
- **Built now, proven in P7:** signatures and company keys use local keys behind the same interface that AWS KMS will use. Alerts arrive locally; CloudWatch takes over later (ADR-0013).
- **Maintainability:** every table with company data must name its retention and deletion rule, otherwise the build fails. Word files come from our own small writer, like PDF and Excel.

## 6. Decisions with your approval

Approving the plan approves the recommendations, unless you say otherwise.

| # | Question | Recommendation | Why you |
|---|---|---|---|
| D1 | May support staff see company data at all? ADR-0034 gives operators no access to companies | Yes, read only, per approved request. Contents of evidence only if the company allows that separately | Changes an approved security rule |
| D2 | How may protected records be deleted? | One separate database role that can only delete a company whose closing two operators approved and whose waiting period (30 days) is over. Nobody else, operators included | Changes a security rule; deletion is final |
| D3 | Which retention periods? | The proposals in DATA_MODEL §5: evidence until the end of the assessment cycle plus 3 years, reports and audit 7 years. **Until legal confirms them, the product only shows what it would delete** | Legal question |
| D4 | Write reports in a closed-off process (FR-REP-07)? | Not now: our writers load nothing from outside, and that is tested. Needed once a foreign library or official template is used. Recorded as an exception | Deviation from a requirement |
| D5 | Mark invented standards `testOnly`, so that a production installation refuses them? | Yes | Changes the shared pack format |
| D6 | New free tools: OpenTelemetry (already in ADR-0013), JaCoCo and coverage.py, an interface comparison tool, language detection. And ZAP's harmless scan against a throw-away copy of our **own** product | Yes. Licence and version are confirmed before each one is added; no cost, nothing leaves the computer | New dependencies; security test outside the practice website |

## 7. Risks

| Risk | Answer |
|---|---|
| Deletion removes too much or leaves something | Last in stream 1, two PRs, own security review each, second company compared row by row, only on throw-away data |
| Your acceptance test finds something large | Corrected first; P5 dates move |
| Load test shows weak spots late | Measurements exist from step 2; the large invented standard is already in use |
| Legal is late on retention | Deletion by age stays in preview; closing a company does not depend on it |
| Two streams collide | Separate folders; one owner at a time for database and contract |

## 8. Needed from you and others

| What | Blocks |
|---|---|
| P4 acceptance and approval of this plan | Start of P5 |
| Legal: retention periods (D3) | Deletion by age, R2 |
| Names and terms of the real sub-processors | Final text of that list, R2 |
| Unchanged: PCI rights (B-01), two reviewers (B-02), firms for penetration test and our own PCI scope, AWS | P6, P7, R2. Worth starting now, because they take longest |

Governance as before: one security review per PR, a Codex review at mid-point (after step 4) and at the end, status and conformance matrix in the same PR. I stop at the end of P5, and before any cost or change beyond this plan.
