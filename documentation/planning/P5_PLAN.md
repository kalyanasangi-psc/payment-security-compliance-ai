# P5: running the product for customers

| | |
|---|---|
| Status | **Conditionally approved by the product owner on 2027-01-02, with D1–D8 as recommended** (revision 4; revision 5 adds the three corrections of the final Codex review, §9). **P5 has not started** |
| Conditions | P5 starts only after P4 is accepted and the findings of that test are resolved. Two streams. Effort is estimated anew at the mid-point. AWS, paid AI calls and real customer data stay paused |
| Basis | [PILOT_PLAN](PILOT_PLAN.md): B4, B5, B6, B9, B11, rest of B7 and B8 in [COVERAGE_ASSESSMENT](../review/COVERAGE_ASSESSMENT.md). Added from other items: `testOnly` (B12), register of approved models (part of B10), fair share (part of B13), size limit for requests (part of A6). The rest of B10, B13 and A6 stays in the backlog |
| Stays paused | AWS and paid AI calls. P5 is built and tested on one computer, with invented data and the simulated AI |
| Does not reach | The pilot with real data (gate R2). That also needs P6 (PCI DSS content) and P7 (hosting, independent tests) |

## 1. Where we stand

| Topic | There today | Missing |
|---|---|---|
| Operators | Own sign-in, passkeys and two-person requests, as an interface only | Every screen; a list of companies; health and cost |
| Data of a company | Automatic cleaning of short-lived data | Signed export, retention periods, closing a company. 94 tables hold company data, and many refuse deletion on purpose |
| Keys | One local key in Core for all companies | A key per company, without which its data cannot be made unreadable |
| Audit chain | The format allows content to be removed later (ADR-0017) | The storage for it. Today the checker reads the full rows, so any deletion would look like tampering |
| Support | A role without rights | Everything |
| Operation | A few measurements; a request number inside Core | Traces across all services, alerts, any load figure, test coverage |
| Product | 6 of 20 report types; reviews can be taken but not handed over | Word, official result terms, outside test reports, conflicts of interest |

## 2. Work packages

Hours are Claude Code's working time, with reviews and CI. Your time and outside work are not included. These are planning ranges.

| # | Package | PRs | Hours | Needs |
|---|---|---|---|---|
| **0** | **Rules first:** one ADR amendment per approved decision, naming the approved revision it changes (some base decisions still carry "proposed", question Z6); contract operations and database numbers assigned to both streams (only the operators' request and the new path for support change: they wrongly expect a membership. Listing and approving by the company keep membership and administrator); the database change for all new report types. From here on every new table names its deletion rule | 1 | 3 | D1–D8 |
| | **Stream 1: operators and company data** | | | |
| 1.1 | **Operator screens, part 1:** sign-in with passkey, companies, two-person requests, operators. Own address; customers never load this code | 1–2 | 4–6 | 0 |
| 1.2 | **Two signed exports.** For an assessor: one assessment, a named recipient, passkey, notice to the administrators, link valid for 5 minutes. For a company that leaves: everything. A separate program checks them with a key published **outside** the export | 2 | 6–9 | D4 |
| 1.3 | **Base for deletion:** a key per company with change of existing data, in Core and for the AI's saved states; audit entries that can lose their content while the chain still verifies; deletion rules for all existing tables | 2 | 6–9 | 0 |
| 1.4 | **Retention:** every kind of data has a period, limits, a start date and a rule for holds; preview; a log line per deletion. An ended subscription offers the export and starts the period | 1–2 | 5–8 | D3, 1.3 |
| 1.5 | **Support access:** own kind of access, bound to one company and one approval, at most 4 hours, read only, withdrawable at once. List of sub-processors with notice of changes | 2 | 7–10 | D1, 1.1 |
| 1.6 | **Closing a company:** stop its work and sessions, export, waiting period, deletion of rows, files and the AI's saved states, then its keys; continues after a crash; statement with dates | 2 | 8–12 | D2, 1.1–1.4 |
| 1.7 | **Operator screens, part 2:** standards, plans, qualifications, all 12 attributes of each test tool, health, and cost per company (computing share, storage, AI, tests) | 1–2 | 5–7 | 1.1, 2.2 |
| | **Stream 1** | **11–14** | **41–61** | |
| | **Stream 2: operation, quality and product** | | | |
| 2.1 | **Checks in CI:** coverage, breaking changes of the interface with a six-month rule, browser walk, contrast, three clicks from finding to source, scan of all images with deadlines for fixes | 2 | 5–8 | D6 |
| 2.2 | **Measurements and traces** through Core and the three Python services, also over queues and repeats. Only listed attributes leave a service; never content | 2 | 6–9 | D6 |
| 2.3 | **Alerts** for refused access, emergency stop, blocked data, broken rules, stuck queues, failed jobs and AI errors, each with a short instruction | 1 | 3–4 | 2.2 |
| 2.4 | **Load and fairness:** invented standard with 1,000 requirements, first measurement early; two Core instances; fair share of AI capacity; size limit for requests | 2 | 8–12 | 2.2 |
| 2.5 | **Reviews:** assign, delegate, escalate for all kinds. Conflicts and earlier participation are checked again at the moment of the decision. Other languages create a task for a person | 1–2 | 4–7 | D6 |
| 2.6 | **Tests to plan:** outside reports checked for age, target, method and coverage; conditions of the pack, architecture, technology, data flows and existing controls are read; the two invented standards need different tests; tool adapters state what they can do, and refuse what does not fit or has no confirmed licence | 1–2 | 5–8 | D7, 2.8 |
| 2.7 | **Reports:** Word, official result terms, 13 more types (§4, P5-14) | 3–4 | 10–16 | D8, 2.6, 2.8 |
| 2.8 | **Registers:** `testOnly` in the pack format; approved models and prompts with their measurement | 1 | 3–5 | D5 |
| | **Stream 2** | **13–16** | **44–69** | |
| **3** | **Final check:** closing a company again on the final database, full operator run, final load figures, corrections, Codex review | 1 | 3–5 | all |

**Total: 26–32 PRs, 91–138 hours of work.** Codex finds the hours credible and, with reserve, expects 28–40 PRs and 95–145 hours. The pilot plan said 13–19 PRs and 39–57 hours, and revision 1 of this plan 61–72 hours. Both were too low: they left out the keys per company, the audit chain, the second export, a separate path for support, and the depth of operation and reports.

**Elapsed: about 60–95 hours** with two streams (calculated in §3), plus waiting for your decisions. Experience speaks for the lower half: P1–P4 were planned as 20–25 PRs of 3 hours each and merged as 13 larger ones within 30 hours by the clock. Deletion and support access are harder than anything in P1–P4, so I do not promise it. Corrections from your P4 test are not included.

## 3. Order and parallel work

| Step | Stream 1 | Stream 2 |
|---|---|---|
| 0 | Rules first (one stream only) | |
| 1 | 1.1 operator screens | 2.8 registers, because 2.6 and 2.7 need the pack format; 2.1 checks in CI |
| 2 | 1.2 exports | 2.2 measurements and traces |
| 3 | 1.3 keys and audit entries | 2.3 alerts; 2.4 first load measurement |
| 4 | 1.4 retention | 2.5 reviews |
| | **Codex review at mid-point** | |
| 5 | 1.5 support access | 2.6 tests to plan |
| 6 | 1.6 closing a company | 2.7 reports (their database change came with package 0) |
| 7 | 1.7 operator screens, part 2 | 2.4 fairness, two instances, load |
| 8 | Final check (one stream only) | |

- **Elapsed time.** In each step the longer stream counts:

  | Step | 0 | 1 | 2 | 3 | 4 | 5 | 6 | 7 | 8 | Sum |
  |---|---|---|---|---|---|---|---|---|---|---|
  | Stream 1, hours | 3 | 4–6 | 6–9 | 6–9 | 5–8 | 7–10 | 8–12 | 5–7 | 3–5 | |
  | Stream 2, hours | | 8–13 | 6–9 | 6–8 | 4–7 | 5–8 | 10–16 | 5–8 | | |
  | **Counts** | 3 | 8–13 | 6–9 | 6–9 | 5–8 | 7–10 | 10–16 | 5–8 | 3–5 | **53–81** |

  Package 2.4 is split: 3–4 hours in step 3, 5–8 in step 7. About 15 % on top for work that only one stream can do at a time gives 60–95 hours. Stream 2 decides steps 1, 6 and 7, stream 1 steps 4 and 5.
- **One at a time across both streams:** database migrations, contract changes and generated types, access rules, full test runs, browser walks, load tests. That is why two streams do not halve the time.
- **What could wait** if you need it shorter: 2.5, 2.6 and 2.7 (19–31 hours). P5-13 and P5-14 would then be open. Nothing else should be dropped before real customers.

## 4. Done when

| # | Criterion | Requirements |
|---|---|---|
| P5-1 | Two operators create a company, book a standard and a plan, invite its administrator, record a qualification and reset a colleague's key, using screens only | ADM-01, IAM-02 |
| P5-2 | Operator and customer addresses refuse each other's pages, interfaces, cookies and sign-ins, in both directions | ADM-01 |
| P5-3 | The monthly cost per company shows computing share, storage, AI and tests and equals the recorded use | ADM-04, NFR-COST-01 |
| P5-4 | The check program refuses an export with a changed, missing or extra file, a replaced list or a foreign key. The export of a company is complete, compared with its records, and shows the history of every file. An assessor's export holds nothing of another assessment; nobody but the named recipient gets it; it is marked with the recipient's name and limited in number per hour | PROV-05, ASR-02 |
| P5-5 | Retention deletes exactly the expired records of every kind of data, logs each and keeps what is on hold (clock moved, invented data). Emptying quarantine is never held back. The end of a subscription changes no result | TEN-06, NFR-PRV-03, COM-04 |
| P5-6 | After closing a test company only the records named in a fixed list remain, and whatever was encrypted with its own key (files, chat, connection secrets, the AI's saved states) cannot be read any more, also after a restart. Deletion covers every version of a file in both regions. Backups of the database stay readable with the database key until they expire, and the statement says so. Late results and repeated messages bring nothing back. An interruption at every stage is survived. With a moved clock the statement gives the right dates for the waiting period, the keys in both regions, backups (35 days) and the last copy; a restored backup is deleted again | TEN-05, NFR-PRV-04 |
| P5-7 | The same test covers **all** tables with company data; a table without a rule fails the build. The audit chain verifies before and after and still finds tampering. A second company is unchanged row by row | TEN-05, NFR-SEC-01 |
| P5-8 | Support sees nothing without approval (404), no content of evidence without a separate yes, and never chat, secrets, AI traces or exports. Access ends after at most 4 hours and with the next request after withdrawal. Withdrawal during a running read is tested. Every read stands in the company's activity log and in the operators' own record | ADM-02, NFR-SEC-08 |
| P5-9 | A company sees the list of sub-processors; a change sends a notice | ADM-03 |
| P5-10 | One request number leads through Core, AI, evidence and test service, also over queues and repeats. 0 seeded secrets, card numbers and sentences of evidence in logs and traces. Every path between services is on a list and tested. Use, cost, response time and availability of the AI visible within 5 minutes. Every alert raised once deliberately arrives within 5 minutes, stuck messages within 15 | NFR-OBS-01…06 |
| P5-11 | Pilot size: 10 companies, 50 people at once, 20 assessments worked on at the same time, each with 1,000 requirements and 2,000 evidence items, and 5 security test jobs running at the same time. 95 % of reads and writes under 500 ms; recalculation under 10 s; 20-page file searchable within 2 minutes; pages usable within 3 s; what applies determined within 30 minutes; 1 GB of files an hour per company. At least 30 minutes of mixed load, and a baseline. One company at its limit raises the others' 95 % value by less than 20 %. At least 98 % of jobs end by themselves | NFR-PERF, NFR-SCL-05, NFR-AVL-08 |
| P5-12 | Two Core instances, one killed at any point: jobs may repeat, but 0 accepted decisions and finished tool results are lost and 0 effects happen twice | NFR-SCL-01, NFR-AVL-06/07 |
| P5-13 | Reviews of every kind can be assigned, delegated and escalated; whoever has a conflict, wrote or collected the item cannot approve it, also after a handover. A German document creates a task. A suitable fresh outside report removes only the tests it covers; old or unsuitable ones remove nothing. Without permission of the pack or acceptance by an independent assessor the test stays needed, and so does the repeat test after a repair; a blocked test stays blocked. Needed tests are checked with architecture, technology, controls and conditions changed one at a time. A tool that does not fit or has no confirmed licence is refused | REV-01, IAM-05, DISC-04, STP-01/03/04, TEST-02/03 |
| P5-14 | 19 of 20 report types in PDF, Word, Excel and JSON, each with its label and compared with the data. New: environment profile, architecture, data flows, requirement coverage; evidence needed, collected, covered and validated; tests run, their findings and coverage; several standards; assessor review. Official terms only where the standard maps them. Word files contain no outside links and no active content; a writer that tries to reach the network fails the test. Missing: continuous compliance (needs D) | REP-01, REP-03, REP-07, ASM-05 |
| P5-15 | New lines at least 80 % covered, every listed guard and access decision tested; CI also stops on a breaking interface change, a failed browser walk, too little contrast, more than three clicks from a finding to its source, and a critical or high weakness in an image | NFR-MNT-04…06, part of 07 |
| P5-16 | A production installation refuses a pack that is marked `testOnly` **or has no mark**, also when signed correctly; a model without approval is refused | PACK-04, AI-06 |
| P5-17 | CI green, no open critical or high finding, independent Codex review, isolation between companies tested for every new table and operation | as P1–P4 |

**Only hosting (P7) can prove** load figures (gate 23), signing with AWS KMS, destruction of keys in both regions, expiry of backups and alerts through CloudWatch. Until then the deletion statement is marked as a test and names these points as open.

**Not in P5, with a place:** the automatic security scan of our own product in CI (NFR-MNT-07; stays open, needs your separate decision, proposed for the start of P7); signing of images and Jenkins (P7); Edge, Firefox, Safari and tablet by hand (before R3); first word of the AI within 5 s (before the first paid run); file limits above ours (question Z3).

## 5. Fit with the target architecture

- Six deployment units, module borders, two separate addresses and the two-person rule stay. No new service, no change of an old migration, no PCI rule in common code.
- **Who does what:** each module exports and deletes its own data through an interface that the company module calls. The AI service deletes its saved states itself; Core never touches that database. The check program is a stand-alone tool.
- **Rows of the conformance matrix that narrow:** UI-02, UI-03, IF-02, EN-09, EN-11, FL-06, KM-03. None becomes fully conforming: laboratory work, the real operator sign-in and AWS stay open. SC-09 does not change.
- **Security rows checked again in each PR that touches them:** SC-01 to SC-05, SC-10 to SC-13, CO-05, EN-06, EN-07, FL-03.
- **Local stand-ins:** signatures and keys use local keys behind the same interface that AWS KMS will use.

## 6. Decisions

Each becomes its own ADR amendment and can be approved or refused on its own.

| # | Question | Recommendation | Changes |
|---|---|---|---|
| D1 | May support staff see company data? | Yes: own kind of access, one company, one approval, at most 4 hours, read only. Overviews by default; evidence only with a separate yes; never chat, secrets, AI traces or exports | ADR-0034, ADR-0010 amendment 18 |
| D2 | How are protected records deleted? | A database role that can only act on a permission for **one** company, usable once: two operators approved, export offered, waiting period over, no hold. **Only for test companies until legal confirms D3.** Waiting period 30 days, adjustable from 30 to 90. The audit record stays without content | ADR-0008, 0017, 0021, 0024 |
| D3 | Which retention periods? | DATA_MODEL §5, plus from NFRS raw scanner output (1 year) and security logs (12 months); chat as in NFRS (cycle plus 1 year; the two documents differ). Accounting records stay 7 years. A hold also stops the closing of a company. **Real deletion, by age and by closing, stays off until legal confirms** | Data model, NFRS |
| D4 | What does an export contain? | The cleaned files, fingerprints of the originals and their history. Originals are deleted after cleaning (question Z1) and are named as not available. Download only through an export | ADR-0010 amendment 18, FR-PROV-03, FR-TEN-05 |
| D5 | Mark invented standards `testOnly`? | Yes, with a new version of the pack format. Production refuses marked packs and packs without a mark, at installation, activation and upgrade. Existing assessments keep their pack, but it starts no new ones in production | Shared pack format, ADR-0033 |
| D6 | New free tools | Yes: OpenTelemetry, JaCoCo, coverage.py, an interface comparison, language detection. Each only after licence and version are confirmed; no cost; nothing leaves the computer. **No security scan of our own product in P5:** it would widen the rule "practice website only" and needs its own decision later | New dependencies |
| D7 | May an outside test report replace a test that the standard needs? | Yes, per requirement, if the pack allows it and an assessor who did not bring the report accepts age, target, method and coverage for that standard. Never for the repeat test after a repair | ADR-0022, guards G12 and G14 |
| D8 | Write reports in a closed-off process? | No. ADR-0023 amendment 1 already decided this for PDF and Excel and foresees Word. New: tests that Word files refer to nothing outside, and one run of all writers with the network cut. FR-REP-07 and the pilot plan are brought in line | FR-REP-07, PILOT_PLAN |

## 7. Risks

| Risk | Answer |
|---|---|
| Deletion removes too much or leaves something | Late in stream 1, two PRs with a security review each, second company compared, only throw-away data |
| Changing keys makes existing data unreadable | Old key stays readable until everything is changed and checked; your local data only after your OK |
| Load test shows weak spots late | First measurement in step 3 |
| Legal is late | No real company can be closed and nothing is deleted by age; everything is still built and tested on invented data |
| The estimate is wrong again | New forecast at mid-point, with measured hours |

## 8. Needed from you and others

| What | Blocks |
|---|---|
| P4 acceptance, corrections from it (this plan and D1–D8 are approved) | Start of P5 |
| Legal: retention periods, holds, accounting records (D3) | Every real deletion, R2 |
| Names and terms of the real sub-processors | Final text of that list, R2 |
| Unchanged: PCI rights (B-01), two reviewers (B-02), firms for penetration test and our own PCI scope, AWS | P6, P7, R2. Worth starting now, because they take longest |

Governance as before: one security review per PR, status and conformance matrix in the same PR. I stop at the end of P5, and before any cost or change beyond this plan.

## 9. Independent review by Codex, 2027-01-02

Codex read the repository itself, without the author's reasoning: revision 1 in two parallel reviews (decisions and architecture; scope, criteria, effort and parallel work), then revisions 2, 3 and 4.

| Topic | Revision 1 | Revision 2 | Revision 3 |
|---|---|---|---|
| Deletion and the audit chain (**critical**) | Every deletion would have looked like tampering | Resolved | — |
| Decisions | D2 and the product scan (then in D6): disagree; others with conditions | All eight: agree with conditions | D1, D3, D6: agree. D2, D4, D5, D7, D8: agree with conditions, now in §4 and §6 |
| Architecture | Support path, keys per company and check of exports undefined | Conditionally sound | Conditionally sound: amendments before building |
| Scope | Incomplete | Substantially complete | Substantially complete |
| Criteria | Insufficient | Revise before approval | Revise before approval: deletion, load, test planning, CI. Done in revision 4 |
| Effort | Far too low | Sums right, 95–145 h | Credible |
| Parallel work | Replan | Two streams credible | Credible; calculate elapsed time. Done in revision 4 |

**Final review, of revision 4:** agrees with D1–D8 without further conditions; effort, sums, order and elapsed time credible; no critical or high finding. Three medium ones are corrected in revision 5: technology as an input of test planning, five test jobs at the same time, and a narrower change of the support operations. The number of PRs in stream 2 is tight; the reserve is 28–40 PRs in total.

**Where the reviews differed:** writing reports in a closed-off process (D8). In the first round one review asked for it and the other accepted the earlier decision (ADR-0023 amendment 1) with conditions. Later rounds accepted it with conditions.
