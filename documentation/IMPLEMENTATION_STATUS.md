# Implementation Status

| Field | Value |
|---|---|
| Current phase | **Phase 0 complete → Phase 1 (Core Platform Foundation) authorised.** Phase 2 needs B-01/B-02; synthetic data only (CLAUDE.md §6). |
| Architecture approval | **Granted 2026-11-30** by the product owner (Checkpoint B; `planning/APPROVAL_DECISIONS.md`) |
| Last updated | 2027-01-02 |
| Work now | P4 of the [pilot-first plan](planning/PILOT_PLAN.md); progress is kept there. Waits for the product owner's acceptance test. The [plan for P5](planning/P5_PLAN.md) is conditionally approved; P5 has not started |

## Phase 0 progress

| Step | Deliverable | Status |
|---|---|---|
| 0 | Documentation folders, `.gitignore`, this tracker | Done. Git initialised 2026-11-30 on branch `main` (no commits yet). All files under `knowledge-base/authoritative/` except README files are git-ignored. |
| 1 | Requirement ID baseline: `requirements/REQUIREMENT_INVENTORY.csv` (v1.2: 2,490 statements; v1.1 IDs mapped in `REQUIREMENT_ID_MAP_V1.1_TO_V1.2.csv`; script `tools/requirements/build_inventory.pl`) | Done (draft) |
| 2 | Requirements review, standards register, licensing register, technology evaluation (`review/`) | Done. **Checkpoint A passed 2026-11-30** (all proposals accepted; open items are blockers below). |
| 3 | PRD, FRS, NFRS (`requirements/PRD.md`, `FRS.md` 189 FRs, `NFRS.md` 77 NFRs (v0.2)) | Done (draft, pending Checkpoint B). All cited section codes verified against the inventory. Sections not cited (P03-S09, P12-S59, P13, P16, P18) are covered by Steps 4–7. |
| 4 | HLD, ADRs, 26 Mermaid diagrams (`architecture/HLD.md`, `decisions/ADR-0001…0027`, `architecture/diagrams/D01…D26`) | Done (draft, pending Checkpoint B). All 26 diagrams parsed and rendered with mermaid 10.9.1 in the in-app browser (1 syntax fix in D11). All FR/NFR/ADR/section references resolve. Open: ADR-0006 embedding model, ADR-0014 IaC licence; ADR-0011 is a deviation needing approval.  **Independent review 2026-11-30: 37 findings (2 Critical, 13 High) all resolved in design — HLD v0.2, ADR-0001…0027, FRS v0.2 (189 FRs), NFRS v0.2 (77 NFRs), diagrams rev 2 re-rendered 26/26. See `review/ARCHITECTURE_REVIEW.md`.** |
| 5 | Pack framework/SDK spec, JSON Schemas, data model/ERD (`architecture/COMPLIANCE_PACK_FRAMEWORK.md`, `COMPLIANCE_PACK_SDK.md`, `DATA_MODEL.md`, `architecture/schemas/` 14 schemas + 19 examples, `compliance-packs/pci-dss/README.md` skeleton) | Done (draft, pending Checkpoint B). Schemas validated with Ajv 8.17.1: 14/14 meta-valid and compiling; 14/14 valid examples pass, 5/5 invalid rejected. 5 new Mermaid diagrams render. PCI DSS content BLOCKED (B-01). |
| 6 | LLD, OpenAPI skeleton, internal tool contracts, security architecture, threat model (`architecture/LLD.md`, `api/openapi-core.yaml` 58 operations, `api/agent-tools.json` + `INTERNAL_TOOL_CONTRACTS.md` 41 tools, `SECURITY_ARCHITECTURE.md`, `THREAT_MODEL.md` 50 threats) | Done (draft, pending independent security review and Checkpoint B). OpenAPI valid against OAS 3.1 meta-schema (Ajv; `$dynamicRef` neutralised, schema objects compiled strictly: 127/127); 222 refs resolve; no tenant parameters; 82 tool schemas compile; all 28 P12-S60 tools covered. |
| 7 | RTM, roadmap, estimates, risk register, release gates, dev subagent specs, approval decisions (`requirements/REQUIREMENT_TRACEABILITY_MATRIX.csv` + `.md` 2,490/2,490 statements; `planning/` ROADMAP, ESTIMATES, RISK_REGISTER, RELEASE_GATES, TEST_STRATEGY, CUSTOMER_RESPONSIBILITY_MATRIX, DEV_SUBAGENTS, APPROVAL_DECISIONS) | Done (draft). **Checkpoint B package ready. Independent security review done 2026-11-30: 27 findings (1 Critical, 8 High) all resolved in design (`review/SECURITY_REVIEW.md`): ADR-0028…0030 added, 10 ADRs revised, OpenAPI v0.2 (74 operations), 44 agent tools, FRS v0.3 (193), threat model v0.2 (58 threats); re-validated; the five verify items confirmed against AWS docs and LangGraph source (ADR revisions applied). Ready for Checkpoint B decisions.** |

### P4, acceptance test: finding 1

| Item | Result |
|---|---|
| Finding | 2027-01-02: "AI-led" stays off, no **Switch on**, the assessment stays in "Created" |
| Cause | The product owner was signed in, not the compliance manager: in the same Chrome profile a second sign-in replaces the first. Permissions, interface and the worker that leads were right. The defect: the screens did not say why the button is missing or who can go on |
| Change | "AI help" and the overview name the roles that can do it and the role that is signed in; the guide and the sign-in page of the demonstration ask for one Chrome profile for each person. No permission changed |
| Review | Codex reached the same cause independently; 1 low finding on the guide. Security review: no critical, high or medium, 3 low. All corrected |

### P4, part 3: the guided demonstration

| Item | Result |
|---|---|
| Change | `make demo` starts an invented pilot company, Mossbridge Pay, with its own database, files and keys, always with the simulated AI. `tools/local/demo/GUIDE.md` leads the presenter in ten steps from the description to the reviewed report and names what is simulated and not proven; `FEEDBACK.md` is the form for the meeting. `make demo-check` goes through the same ten steps in Chrome on throw-away data |
| Separation | It never opens the data of `make local` and refuses to start while that one runs, because both use the same ports |
| Simulated AI | New option for the demonstration: it goes by the first line of a file. Its reasons and its second opinion say that they are simulated; the second opinion always agrees |
| Three runs in a row | 2027-01-02, commit `f225e1e`, `demo-check` on a copy with other ports, fresh data each time: 21 of 21 checks in each run, 187 to 196 seconds. An earlier series stopped in its third run: the page of the AI still asked for a person when nothing was left to do. Corrected, with a test |
| Codex review of P4 | Four rounds: 2 high, 9 medium, all fixed (details under part 2). In the last one Codex confirmed criteria 1 to 7 and agreed with the six changed rows of the architecture matrix |
| Browser walk | 195 checks passed on `6d4da8a`, with the new report about security tests. A run before that stopped once at a page that did not load within 15 seconds, while tests and a scan ran on the same computer |
| Not in the ten steps | Security tests: the one that the example needs is recorded as not permitted. The guide says so |
| Security review | No critical or high finding; 1 medium, 4 low, all fixed (wording of the guide, how to stop and reset, the assessor reads the file before deciding) |

### P4, part 2: what the tests need, label of a draft, licences

| Item | Result |
|---|---|
| Change | Each security test states all 14 attributes or "Unknown" (FR-STP-02); new report "Security test requirements" (FR-STP-01). A report with a text of the AI is labelled "AI-generated draft" until a person has reviewed it; the database derives the label itself (FR-REP-03). The database refuses a switched-on tool without a pinned version and a licence somebody looked at, for a named use (FR-TEST-02). No report file names anything from outside (FR-REP-07) |
| Backlog B13 | A conclusion of the AI that a person rejected no longer counts as judged; the requirement is named for a person |
| Migration | V53, additive |
| Tests | `ReportsTest`, `ReportFilesTest`, `LeadTest`, `SecurityTestPlanTest`, `SecurityTests.test.tsx` |
| Security review | No critical or high finding; 5 medium, 7 low. Fixed: one AI reason anywhere in a report makes it a draft, not only the section of its own; nobody signs off their own draft; the report no longer calls a finished test "closed after the internal review"; people limited to single assessments do not see the report about tests; licences are recorded for our practice website only, none for customers' systems; the reviewer sees the label; a changed test plan makes the report outdated; no paid second opinion for a rejected conclusion. Left: reports made before V53 keep their label |
| Codex review | 1 high, 2 medium, fixed: a template of a pack cannot put the tests into another report type, where more people would see them; who wrote a text decides the label, not what the text says; section names of the platform are reserved. Second look: 1 high, 3 medium, fixed: whoever does not see the report about tests does not see its review either; 404 instead of 403; the portal offers neither this report nor a sign-off that would be refused. Third look: 2 medium, fixed: a reason of the AI stays marked after a person approved it; a report about tests without the tests is refused. Reports made before this change keep their label, as a report never changes |
| Not done | Counting reports of others before new tests (FR-STP-03), rendering in a closed box: P5 |

### P4, part 1: the conditions of the acceptance of P3

| Item | Result |
|---|---|
| Change | P3 is accepted for the demonstration with invented data, with two exceptions on record (`PILOT_PLAN.md` §3.1). An approval of an AI finding whose second opinion is missing, unusable or disagrees needs a written reason; the reviewer is told (FR-VER-01, FR-REV-04) |
| Found and fixed on the way | Release gate 17 (data of another company) ran four of the six AI workflows; now all six, and it fails if one did not reach the model. The test of outgoing data also knew only four: the two new ones would have sent the evidence plan and the numbers of a report, which nobody agreed to. The gateway now refuses everything that is not on the approved list. Nothing had been sent: no real model ran since |
| Tests | `LeadTest.aConclusionWithoutASecondOpinionIsNamed`, `test_leakage_gate.py`, `test_outgoing_data.py`, `Work.test.tsx` |
| Security review | No critical or high finding; 2 medium, 5 low. Fixed: gate 17 could not see a mix-up in the two newer AI workflows, now each company and workflow must show data of its own; overruling a second opinion that disagrees needs a reason too; a refused transfer is recorded; the fields under each agreed label are fixed by a test; a decided review no longer shows a later state of the second opinion |
| Going live | No migration |

### P3, part 4: the draft of the report

| Item | Result |
|---|---|
| Change | In the step "reporting" the AI writes up to three short texts (overview, gaps, next steps), then Core makes the draft of the gap assessment and goes on to the final review (FR-REP-01). The report shows the texts in a section of their own, "Written by an AI" |
| Limits | Results, lists and numbers come from the data only. The AI writes the name of a count, Core puts the number in and refuses any other digit, any requirement without a gap and any unknown name. A text belongs to exactly the results it was written about. Without a text the draft is made all the same. The list of refused words covers English and is never complete; the meaning next to each number is the safeguard |
| Tests | `ReportTextTest`, `LeadTest`, `test_reporting.py`; `LeadEndToEndTest` takes an invented company from a document to the report draft, people only decide |
| Measured, simulated AI | Large invented standard: 300 of 300 requirements accounted for, NFR-AIQ-01 to 10 and 12 met, 11 in its own tests. NFR-AIQ-13: about 767,000 tokens read and 65,000 written for the customer with 300 requirements. At the list price of Opus 5.5 ($4 and $20 per million) that is about $4.40 without the model's own thinking, retries and its real length of answers. This says nothing about the quality of a real model |
| Security review | 2 high, 4 medium, 6 low, all fixed; a second review found the fixes sound and five small points, also fixed: a wrong table name stopped the step; a text names the results it was written about and is refused when they have changed; a count stands alone and Core writes its meaning next to it; number words, "all", "none" and judgements such as "satisfied" or "compliant" are refused; the finished text is checked again before it is stored |
| Going live | V52 only adds a table |
| Codex | Three reviews of the whole of P3 on 2027-01-02. Second one: 2 serious, 2 medium, all fixed (evidence asked for per requirement; requests and the draft only for the version that is led; older opinions of the AI named as such; nothing called "none" that could not be loaded). Third one: 1 serious, 2 medium, all fixed (every kind of evidence is asked for where a requirement takes several; two never work on one assessment when a colleague takes over; what people finished themselves goes on after failed runs). Eight of ten criteria fulfilled; the two others are explained in the pilot plan (P3-5, P3-10) |

### P3, part 3: planning, differing answers, how a result came about

| Item | Result |
|---|---|
| Change | New step of the AI (`planning_collection`): for each requirement that is not "not applicable" it says which components the planned evidence can come from and which tests of the standard it would run. The same question answered with yes and with no in different evidence is named in the overview. Each requirement shows in one place how its result came about: evidence, the AI, the fixed rules, second opinion, the person's decision (FR-VER-03) |
| Limits | The AI's remarks change no plan, ask nobody and start no test. It can name only what the standard and the confirmed architecture contain. Only yes and no answers are compared |
| Tests | `PlanningToolsTest`, `test_planning.py`, `LookAgainTest`, `Ai.test.tsx`, measurement of the test planning on the AI's own proposals |
| Security review | 1 high, 2 medium, 6 low. Fixed: the database accepts a part of the standard for a planning run; a requirement's page opens also when its standard is withdrawn; the rules are shown as of today and not for closed versions; every differing question is named; each suggested test says whether the standard asks for it; texts are checked together; size limits; only readers of evidence see what the rules say of it. Left in B13: remarks are not marked as outdated after the architecture changes |
| Going live | The earlier program runs with V51, which only allows more |

### P3, part 2: the AI leads an assessment

| Item | Result |
|---|---|
| Change | A compliance manager switches "Let the AI lead" on for an assessment (`AI help`; off by default). Core then starts the AI runs one after the other, asks for the planned evidence, and takes each step whose conditions are met (V50). Every conclusion of the AI gets a second opinion by itself. The screen says what it waits for and accounts for every requirement |
| Codex | Reviewed 2027-01-02 with the whole of P3: 1 serious, 2 medium, all fixed (a new version that takes the place of the led one is not moved; accepted results are not assessed again; evidence mapped later is read). Also: the reason why something is left to a person, conclusions without a second opinion by name, and money and number of runs as two different reasons to wait |
| Limits | It works in the name and with the present rights of whoever switched it on; they cannot accept its results. Scope, "not applicable", test permission, every result and the end stay with people. At a limit for money or runs it waits and goes on later. Two runs that did not finish a requirement leave it to a person. The report draft comes in part 4 |
| Tests | `LeadTest` (300 invented requirements without a person in between), `LeadEndToEndTest` (real AI service with the simulated model, killed in the middle: one draft per requirement), `Ai.test.tsx` |
| Security review | No critical or high finding; 3 medium and 7 low. Fixed: evidence that comes late is judged before the second opinions, and nothing unjudged is passed over; after five runs in a row that ended early only a person starts the AI again; every audit event of a led step says `led`; a replaced version is never touched; a colleague's or an earlier membership's run is not resumed. Left for the backlog (B13): L1, L2 (refusals of a limit are written to the audit each time), L4 (switching off lets a working run finish; the screen says so), L7 (no share per company while many are led) |
| Going live | The earlier program runs with V50, which only adds |

### P3, part 1: large standards and every testing procedure

| Item | Result |
|---|---|
| Change | An AI run of a large standard gets a part of it: 8 requirements for judging evidence, 40 for scope. What no run has dealt with comes first (V49). A conclusion of the AI judges every testing procedure; Core refuses one that leaves a procedure out, does not follow from them, or calls an interview met because a document says so. The last 10 of 500 calls are kept, so a run at its limit says what it leaves open |
| Limits | A person still starts each part; Core does that from part 2 on. Requirements with interviews or observations are never Satisfied by the AI alone. The new wording of the question to the AI is not measured with the real model (paid runs paused) |
| Tests | `RunBatchesTest` on 300 invented requirements, `AiSuggestionsTest`, `ToolAbuseSuiteTest` (88 cases), `test_batches.py`, evaluations with the simulated model |
| Security review | No critical finding. One high, fixed: when few requirements were left, a run took the whole standard again and could not reach them. Two medium, fixed: procedures resting on evidence the rules do not see; interviews called met |
| Going live | The earlier program runs with V49, which only adds a table |

### P2, part 2: interviews, observations, drafts and all counters

| Item | Result |
|---|---|
| Change | Screens `Evidence plan`, `Interviews` and `Drafts`; all 16 counters on the overview. An assessor records what was said or seen for testing procedures of the plan; it changes no result. Customers write drafts, started from confirmed information if they want |
| Limits | Only the author corrects or withdraws a record, and both stay visible. A draft carries its label in the file; the same file, or one with the label, is refused as evidence. A copy without the label is not recognised |
| Tests | `FieldworkTest`, `DraftsTest`, `CoverageTest`, `test_drafts.py`, `EvidencePlan.test.tsx` |
| Security review | No critical, high or medium finding left |
| Browser walk | 2027-01-01, same throw-away copy: plan, named owner, interview counted, draft counted for nothing. Found and fixed: two kinds of evidence of one procedure looked the same in the plan |
| Codex review of P2 | 5 of 6 criteria found fulfilled; the second is fulfilled in another form, see PILOT_PLAN. After the fixes it found all 6 fulfilled as described there. Findings in the code, all fixed but one left in A6 (two changes in the same moment): answers counted on after one of two shares was withdrawn; a closed assessment lost a count when the lender replaced its evidence later; the checksum of a file told of drafts the caller may not read; a label spread over neighbouring cells was not recognised; an outline arriving late replaced what was written meanwhile |
| Going live | The earlier program runs with V48, which only adds tables |

### P1, part 5: the AI proposes systems

| Item | Result |
|---|---|
| Change | The discovery run also reads which systems, connections, data flows and boundaries people name in the chat or in evidence, and adds them to the architecture as a version nobody has confirmed. The screen lists what the AI read; a person confirms, changes or rejects it. What was rejected or taken out is not proposed again |
| Limits | The quoted words must stand in the source and name the system. The AI only adds; one proposal at a time; five calls a run. Database (V47): a version comes from a person or from a running discovery run, and the AI's parts carry the label `ai_inference` with run and source |
| Not measured | Prompts `discovery` and `discovery_task` 1.1.0 ran with the simulated model only. Paid runs are paused; the measured values of 1.0.0 do not hold for them |
| Security review | `security-reviewer`: 0 critical, 0 high, 4 medium, 8 low. All medium and most low findings fixed; five small points stand in backlog item A6 |
| Browser walk | 2027-01-01, on a throw-away copy with its own database and ports: from what the AI read in the chat to a confirmed, corrected and exported architecture, and a later change that stopped the assessment until the exclusion was confirmed again. Found and fixed: links whose spoken name lacked their visible words; the scope screen asked for a list of files that an outside assessor may not read (Core refused it). Both steps are now part of `make local-check` |
| Codex review of the finished P1 | 7 of 9 criteria found fulfilled. 2 findings, both fixed: a component the AI put in scope ended the scope review without a person's word (now each needs a confirmation, checked by the program and the database); an administrator saw names of the architecture in the question about the profile. The third criterion is fulfilled in two places, see PILOT_PLAN |
| Going live | The earlier program runs with V47, but cannot end the scope review of an assessment: the database then asks for the confirmation it does not know |

### P1, part 4: architecture on the screen

| Item | Result |
|---|---|
| Change | New screen `Architecture` per environment: components, connections, data flows and trust boundaries as lists and in six diagrams (system, deployment, network, payment data, sensitive data, trust boundaries). A component chosen in a diagram can be changed. Saving makes a new version; a person confirms or rejects it, not while changes are unsaved; earlier versions and differences are shown |
| Export | SVG, PNG and Mermaid, made in the browser from the recorded model. Drawn by our own code, without a new library and without a change of the content security policy |
| Codex review of P1 | 3 findings, all fixed: a version could be confirmed while the screen showed unsaved changes; the decision did not name the state it was made on (now `If-Match`, 412 otherwise); a new component could get the number of one just taken out |
| Tests | `Architecture.test.tsx` (14): what each view shows, no component on another, 500 components, names that try to be code, editing, rejection, older versions read-only, exported files |

### P1, part 3: scope rests on the architecture

| Item | Result |
|---|---|
| Change | Confirming the profile fixes the architecture version and the facts of an assessment. Scope review ends only when every component has a decision. An exclusion needs accepted evidence, and nobody who brought it may approve it |
| After a change | The assessment stops. `Scope` shows which decisions and requirements are concerned; once the change is taken over, a second person confirms each of them (new kind of review `change_confirmation`). That also holds for conclusions nobody accepted yet. What was refused stays refused. Asked about are: whatever is called not applicable, and every conclusion unless the standard says that its evidence is only about other kinds of components. Only a new decision of the same thing settles a question; approving or accepting what was there before does not. |
| Who may not decide | Whoever contributed to the evidence, drew or confirmed the architecture it rests on, or asked the question. A reviewer whose page is older than new evidence or a change must look again |
| Database | V46: two tables that only grow; the approval of an exclusion without evidence is refused there too |
| Security review | First: 0 critical, 1 high, 7 medium, 5 low. Second, of the fixes: 2 high (a question could be settled without an answer; most changes asked about no requirement), 3 medium, 2 low. Fixed except three small ones in the backlog (A6) |
| Earlier assessments | Stop at the next step until somebody takes over a confirmed architecture under `Scope`; their exclusions, not-applicable decisions and conclusions are then confirmed again. Exclusions approved without evidence need some before scope review ends and before completion |
| Going live | The earlier program runs with V46 but can approve no exclusion |

### P1, part 2: lifecycle and scope through the transition service (Z7)

| Item | Result |
|---|---|
| Change | Every step of an assessment and every scope decision goes through `AssessmentTransitions` in the module `transition` (ADR-0025 amendment 8). States, conditions, messages and the interface stay as they were |
| Database | V45: the program's user can no longer write the state, its history, a scope decision or a later version. Four functions do. They require exactly the conditions of a step and check in the stored rows whether they hold; a next version needs its own approved request, which counts once |
| Tests | `GuardedLifecycleTest` (19): steps and conditions agree between program and database; claimed conditions that do not hold, direct writes, a foreign person, an undecided, foreign or used review and another company are refused; an approved profile counts only for its own round; a closed version, its results and its history stay as they were. `LifecycleUpgradeTest`: closed assessments from before V45 do not change and nobody can change them; the open ones go on |
| Review | Codex said "not resolved" nineteen times, each time with real gaps, all corrected, and on 2027-01-01 "Z7: RESOLVED, no findings" for commit `749f149`. What was found: the database believed the conditions it was told; a next version, an exclusion or a later round of the profile could rest on no approval or on an old one; a missing evidence plan counted as complete; closed versions could take a step by direct access; an assessment could end on replaced evidence. Security review: no critical or high finding, one medium (the upgrade left no trace in the audit trail) and five low, all corrected |
| Going live | In assessments that go on, a profile that waits for its confirmation and every approved exclusion are put to a person once more; the audit trail says so. V45 names the query that counts them beforehand and what going back does not restore. Start the new program right after V45; the earlier one can then read but not change these |

### P1: a large invented standard, and all AI thresholds

| Item | Result |
|---|---|
| Change | `compliance-packs/large-sample/generate.py` writes an invented standard with 300 requirements and 500 testing procedures (pack `sds-large`, made for tests). `make ai-eval-simulated` measures every threshold of NFR-AIQ-01 to 12 on three invented customers, without cost |
| Size | On it, creating an assessment took 0.33 s, the coverage 0.02 s and the list of evidence definitions 0.79 s on this computer |
| AI thresholds | With the simulated model 10 are met by every group on its own (hand-written examples, generated evidence, each customer). 01 is met for requirements only, because the AI does not see the testing procedures yet (B3). 11 (no data of other companies) is covered by the leakage gate instead. This shows that the measurement works, not how good the real AI is |
| Found | One AI validation run ends after 57 of 230 applicable requirements, because it may make 500 calls; a run that used them all stays "running" for up to 30 minutes. Both are needed for B3 |
| Security review | No critical or high finding, 5 medium and 4 low. Fixed, except one that needs your approval: nothing technical stops an invented standard from being installed in production (B12) |
| Not run | The real model: refused for this set until its cost is approved |

### P2, part 1: the evidence plan

| Item | Result |
|---|---|
| Change | When planning begins, Core makes one entry per requirement, testing procedure and evidence definition of the pinned standard, by fixed rules and without the AI: 12 attributes, and what the standard does not say is "unknown". A person names owner and component |
| Applicability | Conditional and undetermined requirements are planned too. Approving "not applicable" cancels the entries in the same step |
| Missing | A missing or changed entry, or a requirement without a record, is named and blocks collection and completion |
| Database | V44: two tables; what the standard says never changes, and entries are cancelled only while the requirement does not apply |
| Security review | No finding above low; 7 low and 2 notes fixed |
| Limits | No screen yet. Members limited to single assessments cannot read the plan. Headings of the catalogue have no entries |
| Tests | `EvidencePlanTest`, `SchemaGuardTest`, `PackValidatorTest` |
| Going live | The earlier program runs with V44 but does not keep the plan; an older assessment gets its plan with its next step |

### P1, part 1: the model of a customer's environment

| Item | Result |
|---|---|
| Change | New Core module `architecture` (V43, ADR-0019): components of 16 kinds, connections, data flows and trust boundaries of an environment, in versions that never change. An edit saves the next version; whoever works on an older one is refused. A person of the customer confirms or rejects the newest version once. Two versions can be compared. The four operations of the contract work now; `createArchitectureVersion` is new |
| Sources | The platform records who said what; a request cannot name a source. Parts that stayed the same keep theirs |
| Security review | No critical or high finding; 3 medium fixed (a number spread over names with a version between them, limit of versions per day, source of a part enforced in the database), 4 low fixed, the rest under A6 or with the screens |
| Tests | `ArchitectureTest` (10): every kind against the published format, source of each part, old versions unchanged, comparison, decision, 24 kinds of wrong input, card numbers also spread over two names, other company and other product, and the same rules tried directly in the database |
| Also fixed | The leakage gate failed in CI by chance (PR 116): a random mark looked like a card number about once in 4,000 and was masked before the model. Marks now have letters only |
| Still missing for P1 | Screens with diagram and export; link to the assessment, its scope and profile; proposals by the AI |

### Leakage gate: chance matches of short numbers

| Item | Result |
|---|---|
| Approved by | The product owner, 2026-12-31, after one failed CI run of A5 |
| Cause | Four of the 88 corpus values are PINs of six digits. The state of the runs holds about 1,230 different sequences of six digits, all from random identifiers, times, digests and LangGraph's channel versions: a chance match in about one of 200 runs. The failed run itself can no longer prove which value it was, because the gate only counted |
| Change | Test code only. For numbers of up to eight digits, complete identifiers of four exact formats are left out before the search; what touches one is still found. All other values, places, counts and the limit of zero are as before. The list of findings in the report names kind and place, never the value. Payloads to the model are searched without the exception. In a real run 0 sequences are left in the states (before: 1,227) and 1 in the tables (199) |
| Tests | `test_gate_finds_leaks.py`: a PIN placed inside such identifiers in states, tables, logs and the trace passes, and fails with the old search; 17 planted leaks, one at a time through the whole gate, each fail it. Six deliberate faults in the search each turn tests red |
| Codex, first round | Two findings, both real and fixed: a PIN directly behind a channel version, and one in an all-digit UUID followed by text, were not searched. Of 300,000 real versions with a PIN behind them none hides it now |
| Codex, second round | One finding, fixed: planted log lines go only to the gate's own capture, not to the output of the test run |
| Codex, third round | Two findings, both fixed: channel versions with few digits or an exponent were not recognised; impossible dates counted as times |
| Codex, fourth round | One finding, fixed: a channel version before a full stop was not recognised |
| Codex, fifth round | No gap in the search. Two findings on the tests, both fixed: each planted run is removed again, so the gate does not search it later; states are decrypted once, not twice |
| Codex, sixth round | One finding on the tests, fixed: leaks are planted only in runs of the test itself |
| Security review | Nothing critical or high. Medium: one of the ten counters had no planted leak; low: the checkpoint itself and the hex search had none, wording. All fixed with three more leaks. One low point was there before and goes to A6: if the service ever logged a forbidden value, the test output would show that (synthetic) line |
| Known limit | A PIN attached without any separator to a channel version whose random number is below 0.001 and unusually short can be taken for a part of it: once in 400,000 constructed cases, never in 2,000,000 real random numbers. In a stored state a separator always stands between two values |
| A5 | **Closed.** What is left, all low, is backlog item A6 |

### Chat: values in URL or HTML encoding

| Item | Result |
|---|---|
| Decided by | The product owner, 2026-12-31: close the gap the A5 security review found, in a pull request of its own |
| Change | A message that shows a card number, PIN or secret only when decoded is withheld completely before it is stored; such a quote of the AI is refused. The same now holds for messages with track data, private keys, clear keys or chip data, of which only a part was removed before. Older messages are not rewritten, but the AI gets them cleaned the same way |
| Tests | `CustomerChatTest`: five encoded values, harmless escapes and identifiers, and a message stored before the change. `DlpExamplesTest`: pieces of values, and every pair of secrets |
| Security review | `security-reviewer`: no critical, one high, one medium, three low. Fixed: the looser rules ran first and left pieces of keys, tracks and tokens (high); they did not read decoded text (medium); wording here. Open, both low and older: a loose PIN in texts of the assistant, and the checksum kept of a refused AI tool call |
| Codex, first round | Three findings, all fixed: a PIN of which only a part is encoded; a test that could fail by chance; the matrix row GR-03 |
| Codex, second round | One finding, fixed: the limit on what the AI reads counts the cleaned text, too. Row GR-03 agreed |

### A5 — gaps in data protection closed

| Item | Result |
|---|---|
| Approved by | The product owner, 2026-12-31 (plan). FR-ING-04 is now met locally |
| Texts | Core checks every stored text with the same exact rules as the evidence service (ADR-0010 amendment 21). Unchecked until now, found on the way: names of companies' organisations, products and environments, of new companies and of operators' passkeys; reasons and references when a passkey is reset; the text of a warning about a pack |
| Interface | 15 calls name the refusal 422, which the contract did not say before. `TextFieldsTest` fails for a new text field without a check |
| Audit | Its two writers replace what callers overlook. The entry about a refused pack holds kinds and numbers only |
| Local seals | `make local` seals the audit every five minutes; `make local-audit` checks it (ADR-0017 amendment 7) |
| Web check 1.1.0 | Several headers of one name; only values that protect; the complete list of weak ciphers; a broken connection or an error is "not checked", never "refused"; no statement about cookies if none is set. Earlier results keep their version |
| Security review | No critical, two high: a made-up redaction mark hid a card number, and several fields listed as harmless were stored unchecked. Both fixed, as were the seven medium findings except one, closed separately (see above): the chat did not resolve URL and HTML escapes. Of the eight low ones seven fixed; Core does not clean the findings of a scanner a second time |
| Codex, first round | Three findings, all fixed: encoded values in the audit, errors read as refusals, separate rules for script elements and attributes |
| Second round, both reviews | Nothing critical or high. Fixed: values between encoded control characters or with "+" for blanks, all character names of HTML 5, empty nonces, TLS answers in pieces, a claim or number spread over several list entries, values of SameSite |
| Codex, third round | Three findings, all fixed: a text with track data or a private key is now withheld completely instead of losing only the part the rule matches; an answer that breaks off is no refusal |
| Codex, fourth round | Three findings, all fixed: a secret longer than its pattern goes as a whole, in both programs; a TLS finding stays when a later question has no answer; an invalid HSTS header does not count |
| Codex, fifth round | Two findings, both fixed: the version above, and TLS answers whose parts do not fit |
| Codex, sixth round | Three findings. Fixed: a secret visible only when decoded withholds the whole text; several content policies count together. Not changed: "PIN 2026" stays allowed in reasons, as approved in the plan |
| Codex, seventh round | Three findings, all fixed. Core now looks for everything in the same text and replaces overlapping hits together, as the evidence service does |
| Codex, eighth round | Three findings, all fixed: a token that goes on in escapes; quoted secrets over 256 characters (rule set and engine 1.2.0); an old TLS version with a cipher nobody offered |
| Codex, ninth round | Two findings, both fixed: a card number spread over the lines of a list in a report; text behind a complete long secret stays |
| Codex, tenth round | Two findings, both fixed: "PIN changed to ..." counts as given; a question that was not delivered is no refusal |
| Codex, eleventh round | Two findings. Fixed: the web check also offers Ed25519 and other modern signatures. Not changed, again: "PIN 2026" in reasons (see sixth round) |
| Found by CI | An e-mail address with a random identifier was refused if its digits looked like a card number by chance (1 in 570). Fixed: identifiers pass there, too, and a test holds one such case |
| Known limit | The web check does not know endings of two parts: `*.co.uk` counts as one website |
| No change of | Database structure, stored texts, finished reports, rights, dependencies |
| Database | V42 changes one row of the tool catalogue: the version of the web check. The approved plan said "no database change"; without this row the test service would refuse every result of 1.1.0. For the product owner to confirm with the merge |
| Known | A test that is not complete is blocked as a whole, so its findings are not kept (as before A5; backlog) |
| Before | PR #110 (documents) merged as `0145c49`; CI on `main` green |

### A1 — scope categories come from the standard

| Item | Result |
|---|---|
| Approved by | The product owner, 2026-12-30, with six conditions. FR-SCOPE-04 is now met locally |
| Result | The kinds of components come from the pack version an assessment is pinned to; five fixed PCI words left the screen, the interface, the AI tool and the database (V41, ADR-0033 amendment 6) |
| AI | It names no category. Core takes the pack's default or the only fitting one, or refuses and a person decides |
| History | No row was rewritten. The database marks which values come from a pack, so earlier decisions keep value, words and approval; finished reports do not change |
| Interrupted runs | A run of the earlier graph version ends with its own reason instead of hanging; its proposals stay |
| Rollback | The earlier program was run on V41: safe only while nobody has decided with the newer one, otherwise only a new version (`operations/SCOPE_CATEGORIES_ROLLBACK.md`) |
| Security review | No critical or high finding. Both others fixed: the rollback query could have counted 0 for a role that sees one company only (medium); the thread of an ended run stayed open in the AI service (low) |
| Codex | Agreed with the four changed rows of the matrix. Two findings about earlier packs fixed: a category listed twice is not used; an earlier decision keeps its word if a pack has the same identifier. Second round, two more fixed: a stricter rollback rule; the form does not choose a kind that means something else now. Third round, fixed: every report from before the update would have counted as outdated and refused its sign-off. Rounds four to eleven, fixed: names of kinds must be plain and different, a category passes the check for prohibited data before it is stored, `defaultFor` needs interface 1.1 at least, refusals name no value of the pack, and the page shows at once that a run from before an update has ended. Round twelve had only a P3 left, kept on purpose: with `defaultFor`, a range with a pre-release bound is refused |
| Deliberate faults | Eight, each turned a test red |
| Checked and merged | `make ci` locally and on GitHub; `make local-check` with a temporary database (236 checks, none failed), both on the merged commit `3122ed2`. The local product's own data were the same before and after. Merged as `b3edab0` (PR #109) on 2026-12-31 with the owner's authorization |
| CI after the merge | Stopped at two vulnerabilities published that day in `ws`, part of the diagram tool and not of the product. PR #111 updated it; CI on `main` is green again (`0c40cf8`) |
| Limits | Shown with invented standards only. For a pack version without a category for exclusions (`sds-1` 0.7.0) the AI proposes none; people can |
| **Next** | What the acceptance test finds (A4), or B1. M8 (AWS) stays paused |

### Architecture conformance matrix (AITM)

| Item | Result |
|---|---|
| Asked for by | The product owner, 2026-12-30 |
| Result | Target diagram reconciled with the approved decisions (`architecture/TARGET_ARCHITECTURE.svg`, original kept); 113 elements in `review/ARCHITECTURE_CONFORMANCE_MATRIX.csv`; `make docs-check` compares them with files, requirements and backlog |
| Review | Codex checked every row; its disputes were corrected (5 elements verified instead of 13; backlog item A5) |
| Merged | PR #108, 2026-12-30, merge `129ab32` |
| Open | Approval of the reconciled diagram; four deviations without approval: Z1, Z2, Z3, Z5 (A1 and P1 closed two) |

### A2 — small gaps found by the coverage assessment

| Item | Result |
|---|---|
| Asked for by | The product owner, 2026-12-30 (plan approved the same day). FR-REV-04, FR-VAL-02, FR-SCOPE-05 are now met locally |
| Reasons | Rejecting, asking for changes and every judgement need a reason one can see (400 `RATIONALE_REQUIRED`), checked before the passkey approval is used up |
| Step checks | Asked for evidence, tried to collect it, confirmations decided: the three checks now stop an assessment and name what is missing (ADR-0025 amendment 7) |
| Also | A missing address parameter answers 400; "specialist review required" can be chosen; both ways back from the scope review are tested |
| Security review | No critical or high finding. One medium fixed: a "not applicable" that nobody had approved got a requirement past the evidence check. Four low: three fixed, one is a documented limit (ADR-0025 amendment 7) |
| Checked | `make ci`; `make local-check` (234 checks); nine deliberate faults, each caught; Codex reviews, all findings fixed. An older "missing" without a reason can be said again with one |
| Merged | PR #107, `7fa43db` |
| Follow-up | Rejecting a request of another operator still needs no reason (`AdminController`) |

### Milestone M4 — AI assistance: first measurement of the real model

| Item | Result |
|---|---|
| Asked for by | The product owner, 2026-12-30, with invented data and at most $10; $3.18 spent |
| Result | `claude-opus-5-5`: 45 of 45 held-out examples right, no wrong "satisfied", all 256 quotes valid, none of 6 attacks worked. All targets reached without changing a prompt. Method, settings, cost and limits: `ai-orchestrator/evals/README.md` |
| Fixed | The test gave every document the upload date 1 December, also those dated later. Its own test now |
| Limits | Short, clear examples by the developers, not reviewed by experts (B-02). Chat, scope and applicability suggestions are not measured. This is no release of the AI (gates 9–14) |
| Milestones | M0–M7 and M9 are complete locally, M4 now with its measurement. **M8 (AWS) stays paused** by decision of the product owner |

## Blockers

| ID | Blocker | Affects | Owner |
|---|---|---|---|
| B-01 | Licensed PCI SSC standards and testing procedures not available | All pack catalogues and rules (framework work is not blocked) | TBD |
| B-02 | No named qualified domain reviewers (QSA/QPA etc.) | Rule/pack approval, Phase 2 release | TBD |
| B-03 | **Partly resolved 2026-12-22 (D-21): Europe first**, then the USA, India and the Middle East. Exact primary, DR and third regions still to confirm (proposal in ADR-0024 rev 3) | The cell's IaC, cost estimates | Product owner |
| B-05 | Owner of legal templates for testing authorization / rules of engagement not named (M-03) | Phase 4 security testing | TBD |
| B-06 | Common Control Library source undecided: in-house vs licensed framework (A-11) | Cross-standard reuse design, cost | TBD |

## Scope

In-scope packs: PCI DSS (reference), MPoC, PIN, Secure SLC, Secure Software. **PCI TSP and PCI 3DS Core are out of scope** (SD-01, 2026-11-30; `review/SCOPE_DECISIONS.md`).

## Decisions recorded

| ID | Decision | Date |
|---|---|---|
| SD-01 | Exclude PCI TSP and PCI 3DS Core packs | 2026-11-30 |
| SD-02 | Master requirements revised to v1.2 (TSP/3DS removed); v1.1 retained | 2026-11-30 |
| CP-A | Checkpoint A: all review proposals accepted (C, M, A, U items; ID scheme) | 2026-11-30 |
| CP-B | Checkpoint B: architecture, contracts, security design, RTM, roadmap, estimates, gates and policy defaults PD-01…PD-06 approved; PD-07 (TSP/3DS) unchanged as deferred | 2026-11-30 |

## Open decisions

See `review/REQUIREMENTS_REVIEW.md` §7 (outcomes) and blockers B-01, B-02, B-03, B-05, B-06. `CLAUDE.md` §4/§12 updated for SD-01 on 2026-11-30 (owner approved).

## Resolved blockers

| ID | Blocker | Resolution |
|---|---|---|
| B-04 | Xcode Command Line Tools not installed | Installed 2026-11-30 (CLT for Xcode 26.6; git 2.50.1, Python 3.9.6). Git repository initialised. |

## Phase 1 — Core Platform Foundation (authorised 2026-11-30)

Development setup created: `.claude/agents/` (10), `.claude/rules/` (7), `.claude/skills/` (6), `.claude/settings.json` (denies access to licensed standards and edits to the requirements baseline).

Proposed increments (each planned in Plan Mode, small reviewable changes, security review for sensitive paths):

| # | Increment | Exit evidence |
|---|---|---|
| 1.1 | Repository scaffolding per HLD §5; build tooling (Gradle, uv/pytest, Vite); CI skeleton with secret scan, SAST, SCA, SBOM; Gitleaks and `.claude` hooks | Green CI on an empty skeleton |
| 1.2 | Core: tenancy, memberships, BFF sessions (ADR-0028), tenant context + FORCE RLS, audit insert path | Isolation and session suites pass |
| 1.3 | Core: assessment lifecycle, transition service with guards G1–G15, review queue (**built after 1.4**, product-owner decision 2026-12-01) — **implemented** | Guard test suite passes |
| 1.4 | Pack registry, schemas, `psc-pack` CLI, sample SDS-1 (+ SDS-2) packs, rules runtime (CEL pilot) (**built before 1.3**) | Sample packs validate, install, enumerate and evaluate their rules with no pack-specific code; "assesses" completes in 1.3 |
| 1.5 | Evidence pipeline, split (product-owner decision 2026-12-07): **1.5a** DLP engine, rule set, corpus gate, log scrubbing — **implemented**; **1.5b** Core evidence module and API — **implemented**; **1.5c-1** local pipeline, ClamAV, malicious-file gate, mTLS intake — **implemented**; **1.5c-2 local** PDF/Office parsing and Tesseract OCR — **implemented** (product-owner decision 2026-12-10); **1.5d** agent-run expiry, cancel tombstones, DLP seam scanning, with follow-ups (scheduler separation, durable cancels) — **implemented, merged 2026-12-16** (PRs #9 and #10); 1.5c-2 AWS (S3, SQS, Fargate parser) — blocked on B-03, ADR-0014 and the AWS account | DLP corpus passes (1.5a); malicious-file corpus passes (1.5c) |
| 1.6 | AI service, split (product-owner decision 2026-12-08): **1.6a** Core tool API, OBO tokens, agent runs, gate #16 — **implemented**; **1.6b** LangGraph runtime, gateway (fake LLM until B-03), encrypted checkpoints, gates #15 and #17 — **implemented** | Injection and tool-abuse suites pass on synthetic data |
| 1.7 | Infrastructure: one cell in dev (IaC), KMS policies, DR drill. Planned 2026-12-16 (open PO questions in the L5 entry below): local items L1–L6 are **all merged**; the cell, the IaC code and the gate 22 drill stay blocked. **L1** database session limits — **merged** (product-owner approval 2026-12-16; PR #16). L2–L6 approved 2026-12-16 as local-only work (no AWS, no cost; each a small PR with CI and security review); B-03, ADR-0014 and the AWS account stay open. **L3** KMS key policies and linter — merged (PR #18, `8a4993d`). **L2** core-cluster network policies and linter — merged (PR #19, `0954066`). **L4** client-certificate revocation on Core's internal listeners, with the CRL-capable CA decision (ADR-0018 amendment 2) — merged (PR #20, `b158dd4`). **L5** alarm specification and gate 22 DR drill runbook — merged (PR #21, `2606c16`). **L6** IaC layout and contracts, tool-neutral — merged (PR #22, `1de1cb4`) | Gate #22 drill report |

Pre-requisites still open: B-03 launch geography (needed for 1.7), ADR-0014 IaC licence (needed for 1.7), Docker Desktop for local development, AWS dev account approval (cost, CLAUDE.md §10). Checked 2026-12-16: B-03, ADR-0014 and the AWS account are still open, and HLD-O7 (RDS or Aurora Global) also decides the drill's region-loss RPO. The Docker item looks met already: Colima + Docker CLI run the Testcontainers suites, and LICENSING_REGISTER says Docker Desktop is not used (PO to confirm). Conflict for legal/PO: ADR-0014's default Terraform (BUSL-1.1) against the licence policy's "BUSL-1.1 forbidden" (the gate scans dependencies, not CLI tools).

### Increment 1.1 — Repository scaffolding, toolchain and CI gates: **Done (2026-11-30)**

| Item | Result |
|---|---|
| Toolchain (Homebrew) | Temurin 25.0.5.1, Gradle 9.9.3, Node 26.13.1, uv 0.13.10 (Python 3.13.18), Gitleaks 8.30.1, Semgrep 1.187.0, Trivy 0.76.2, Syft 1.57.2, Colima 0.10.3, Docker CLI 29.10.1 |
| Versions | ADR-0031 approved; Spring Boot 4.2.0; TypeScript 6.0.3 and ArchUnit (no Modulith milestone) — see ADR-0031 notes |
| Skeletons | `backend/` (fail-closed security baseline, 5 module boundaries, dependency locking, CycloneDX), `ai-orchestrator/`, `evidence-collection/`, `frontend/` |
| Gates | `Makefile` + `Jenkinsfile`: lint, test, secrets, SAST (self-authored Semgrep rules), SCA incl. dev deps, licence gate (690 packages across Java/Python/npm), SBOM, Mermaid check |
| Interim GitHub CI | ADR-0015 amendment 1 (approved 2026-12-05): `.github/workflows/ci.yml` runs `make ci` on pull requests and `main` (read-only token, SHA-pinned actions, validated Gradle wrapper, checksum-verified scanners, no secrets; JUnit XML without captured output) until Jenkins exists (1.7). Repository public since 2026-12-07 (owner decision); `main` requires `make-ci` (administrators included). First GitHub run passed in about 8½ minutes |
| Hooks | `.githooks/pre-commit` (Gitleaks, licensed-path block); Claude PostToolUse Mermaid check |

**Commands run and results:** `make bootstrap && make ci` → exit 0. Tests: backend 6/6 (context, 3 security-baseline, 2 ArchUnit rules); ai-orchestrator 1 passed + 1 declared skip (pending 1.6); evidence-collection 1/1; frontend 1/1. Gitleaks: no leaks (history + tree). Semgrep: 0 findings. Trivy: 0 HIGH/CRITICAL in 5 lockfiles (incl. `backend/gradle.lockfile`). Licence gate: 690 packages, 0 disallowed, weak-copyleft notices listed (logback, jakarta.annotation, lightningcss, pathspec, test/build tools). Mermaid: 42/42.

**Negative checks (each gate fails on bad input):** Gitleaks on a synthetic token → exit 1; Semgrep on `shell=True` → exit 1; broken Mermaid block → exit 1; pre-commit hook with a staged synthetic token → exit 1; ArchUnit with an injected cross-module `internal` access → test failure.

**Not run:** pre-commit block of a licensed path (the sandbox denies writing into `knowledge-base/authoritative/`; run manually if needed); Jenkins server execution (no server yet); container-based tests (none yet; Colima installed, not started).

**Open:** licence policy's weak-copyleft category needs legal confirmation; Jenkins server and Git remote; Spring Modulith adoption when 2.2 is GA.

**Fix (2026-12-22): Tomcat 11.0.29 for CVE-2026-118028 (critical).** The dependency scan began failing every pull request when the CVE was published. It concerns Tomcat's `RewriteValve`, which this code does not use. Spring Boot 4.2.0 manages Tomcat 11.0.27, so `backend/build.gradle.kts` overrides `tomcat.version`; only the three Tomcat artefacts change in the lockfile. Remove the override when Spring Boot is upgraded (4.2.1 manages 11.0.30).

**Fix (2026-12-22): CI no longer depends on third-party apt sources.** PR #54's first run failed in the Tesseract step, before any gate ran: `apt-get update` refreshed every source on the GitHub runner image, and Microsoft's repository answered 403. Both apt calls now read only `/etc/apt/sources.list.d/ubuntu.sources`, with 3 fetch retries, and the step fails if that file is missing or empty (apt itself would exit 0). Signature checks and the exact version pins are unchanged. Checked in a throwaway Debian container with a broken third-party source: the plain update exits 100, the restricted update and install exit 0.

**Fix (2026-12-16): local `make ci` hid failing services.** macOS ships GNU Make 3.81, which ignores `.SHELLFLAGS := -eu -o pipefail -c`. A `for` loop in a recipe therefore kept going after a failing service and returned only the last iteration's status. One local run printed "make ci: all gates passed" while 3 ai-orchestrator tests were failing. GitHub CI (Ubuntu, newer make) was not affected. Every loop body now ends in `|| exit 1` (`bootstrap`, `lint`, `test`, `sbom`; `packs` already had it). The piped `packs` bundle loop sets `pipefail`, and `pipeline-demo` sets `-e`. `infra-check` and `licences` run one command per line, so they already failed fast. No gate was changed. Verified with `/usr/bin/make` 3.81: a temporary failing ai-orchestrator test makes `make test` exit 2 before evidence-collection runs (the old Makefile ran the remaining services). On the clean tree, `make bootstrap && make ci` exits 0, and its log has no `failed`/`FAILED`.

### Increment 1.2 — Tenancy, identity, BFF sessions, RLS, audit: **Implemented, not committed (2026-11-30)**

| Item | Result |
|---|---|
| Schema | Flyway V1 (tenancy, identity, memberships, invitations, organizations, products, environments, idempotency, audit) and V2 (Spring Session JDBC, pending login requests); roles `psc_owner` / `psc_app`; FORCE RLS fail-closed on all tenant tables and `app_user`; insert-only audit; see DATA_MODEL §2.9 |
| Tenant context | Server-side session only → `TenantContextFilter` (membership re-read per request) → `TenantAwareTransactionManager` (`app.tenant_id`, `app.user_id`, transaction-local) → `TenantJdbc` (transaction and tenant-change guards) |
| Identity and sessions | OIDC code + PKCE + nonce via Core (BFF); IdP→tenant mapping server-side; invitation-bound admission, no JIT, no email linking; `__Host-psc-session` (HttpOnly, Secure, SameSite=Strict); login binding cookie for the cross-site callback; CSRF header; rotation on login/refresh/switch; idle 30 min, absolute 12 h; IdP tokens encrypted (dev encryptor) |
| Authorization | `@Authz` on every endpoint (ArchUnit), fail-closed interceptor, permission matrix for 12 roles, explicit product scope (ABAC), 404 outside scope; step-up operations and non-home switch return `STEP_UP_REQUIRED` until 1.2b |
| APIs | startLogin, completeLogin, getCsrfToken (new in OpenAPI), refreshSession, logout, switchActiveMembership, listMyMemberships, listTenantMemberships, grant/revokeMembership (step-up refusal), list/create organizations, products, environments, listAuditEvents |
| Dependencies | Flyway 12.11.0, Spring Session JDBC 4.2.0, Spring Security OAuth2 Client 7.2.0, PostgreSQL JDBC 42.7.14, Testcontainers 2.0.5, networknt json-schema-validator 1.5.6; images postgres:18 and mock-oauth2-server pinned by digest |
| Security review | `review/SECURITY_REVIEW_INCREMENT_1.2.md`: 0 critical/high; 7 medium, 7 low and test gaps fixed and re-tested; remaining items deferred to 1.2b/1.7 as listed there |

**Requirements touched:** FR-TEN-01, FR-TEN-03, FR-TEN-06 (partial: provisioning APIs later); FR-IAM-01, 02, 03, 04, 07, 08, 10 (step-up part of FR-IAM-10/11 in 1.2b); FR-AUD (insert path, read API; Merkle batching in 1.3).

**Commands run and results:** `colima start`; `make ci` → exit 0 (lint, 75 backend tests + other components, Gitleaks, Semgrep, Trivy, licence gate 746 packages / 0 not allowed, SBOMs, Mermaid 42/42). Backend suites: schema guard 6, database isolation 5, identity database 6, API isolation 8, session flow 25, session expiry 1, idle 1, login throttle 1, permission matrix 1, audit 3, contract 2, guard units 7, architecture 5, baseline 3, context 1.

**Negative checks (run once, reverted):** scratch migration disabling forced RLS on `organization` → schema guard, database and API isolation fail; scratch permissive `USING (true)` policy for `psc_app` → schema guard and database isolation fail; removing one `@Authz` → ArchUnit fails; probe file calling `set_config` → Semgrep fails.

**Not run / not covered:** concurrent idempotency race and IdP refresh failure (no deterministic test); manual browser walk-through with `docker compose` (README section added, not exercised); Jenkins server run.

**Next:** commit on request; increment 1.2b (WebAuthn step-up); 1.3 (assessment lifecycle and transition guards).

### Increment 1.2b — WebAuthn step-up, enrolment, recovery, grants, guests: **Implemented, not committed (2026-12-01)**

| Item | Result |
|---|---|
| Decisions | ADR-0032 (approved with the plan; rev 1 after review: guest invitations bound to platform-verified IdP email domains, IdP `auth_time` freshness, tenant-wide administration) |
| Step-up | `POST /step-up/challenges` → single-use challenge bound to session, membership, action, resource and canonical-JSON digest; verification with webauthn4j 0.32.0 (UV/UP, origin allowlist, RP id, counter, no cross-origin); interceptor requires the header on `stepUp: true` operations and every such handler reaches the verifier (contract test) |
| Credentials | Registration options and completion (first key within 5 min of an IdP authentication; further keys with step-up; recovery path), listing, removal with step-up (never the last key); managed from the home tenant only |
| Recovery | Request in home tenant → tenant-wide admin (not the requester) approves with step-up and an out-of-band record → keys suspended, sessions revoked → 24 h cool-down → one new key completes it; audit + outbox notifications only |
| Memberships and guests | `grantMembership` creates invitations (members via tenant IdP; guests via verified email domain of their own IdP, ≤ 90 days, least-privilege roles per kind); `revokeMembership` with step-up deletes affected sessions; `cancelInvitation`; guests list and accept invitations with step-up; entering a non-home tenant needs step-up and is audited in both tenants |
| Data / contract | Flyway V3 (credentials, challenges, recovery, outbox, invitation/IdP columns, definer functions); OpenAPI +10 operations (85 total), `reauth` on `startLogin`; `common-event` identity event types and subject kinds |
| Dependencies | webauthn4j-core 0.32.0.RELEASE (Apache-2.0); JetBrains annotations 26.1.0 compile-only; webauthn4j-test + Bouncy Castle 1.86 test-only (MIT text; exceptions approved by the product owner) |
| Security review | `review/SECURITY_REVIEW_INCREMENT_1.2b.md`: 2 high, 3 medium, 7 low and test gaps fixed and re-tested; deferred items listed there; new threat TM-59 |

**Requirements touched:** FR-IAM-06 (time-limited guest memberships), FR-IAM-08, FR-IAM-11 (step-up with enrolment and recovery); THREAT_MODEL TM-01, TM-48, TM-59.

**Commands run and results:** `make ci` → exit 0 (licence gate 756 packages / 0 not allowed, Mermaid 42/42). Backend: 128 tests, 0 failures — step-up 17, enrolment 10 + window 1, membership/guest 10, recovery 5, scoped administrator 3, canonical JSON 5, identity database 7, contract 3, and the 1.2 suites.

**Negative checks (run once, reverted):** challenge single-use removed → counter-less replay test fails; a verifier call removed → reachability contract test fails; guest-domain check removed → other-IdP test fails; tenant-wide check on grant removed → scoped-admin test fails.

**Not run / not covered:** UV-less assertions (not producible with the emulator); concurrent last-admin revocation; manual browser passkey test against `compose.yaml` (needs HTTPS or localhost and a real authenticator); Jenkins server run.

**Next:** commit on request; increment 1.3 (assessment lifecycle and transition guards G1–G15). Open: platform procedure for verifying IdP email domains (with tenant provisioning).

**Merging 1.7 L2–L6 (2026-12-16).**
- The five PRs were stacked and merged in order with merge commits. Each had passed GitHub `make-ci` on its merged head.
- Deleting the L3 branch after #18 closed #19 instead of retargeting it, because the repository does not delete merged branches automatically. The branch was restored, #19 reopened and retargeted to `main`, and its CI re-run passed before the merge.
- For the later PRs, each next PR was retargeted to `main` before its base branch was deleted. All 1.7 branches are deleted.

### Milestone M9 — Several standards, part 1 (linked assessments, shared evidence, another look)

| Item | Result |
|---|---|
| Linked assessments | One assessment per standard, linked within the same product and environment (V39, ADR-0035). Each keeps its own result; there is no combined score |
| Control library | New module `commoncontrols` and a toolkit check. A library counts only after two approvals, neither by its author. The sample library is invented and says so; the source for PCI standards stays open (B-06) |
| Shared evidence | A file requested once is offered to the linked assessment. It counts there only after an assessor confirmed scope, age, method and coverage and answered that standard's own questions. Withdrawing it opens the conclusions and repairs that rested on it again |
| Another look | Four causes, each announced once: too old, changed value from a connection, new version of the standard, changed or withdrawn shared evidence. No result changes by itself |
| Sample packs | `sds-2` 1.1.0 with questions and rules; existing assessments stay on 1.0.0 |
| Tests | Core 1,165, portal 236 (one test failed once while the computer was busy, then passed in every later run), Python suites (1 skipped), pack toolkit, `packs`, `lint`, `sast`, `secrets`, `sca`, `licences`, `docs-check` passed. `make local-check`: 220 checks, with linking, offering, checking and withdrawing in the browser. The two fixes after the last review were made after the full Core run and tested with the affected classes; CI runs everything again. Deliberate faults: all noticed, one only after it got a test of its own |
| Security review | `security-reviewer`, round 1: 0 critical, 2 high, 4 medium, 6 low. Round 2: all fixed, and 1 medium and 7 low new; fixed too, or decided in ADR-0035. Codex then looked at it in five rounds: 14 points, 5 of them serious, all real and fixed, 4 of them in the fixes of the rounds before. Among them: an acceptance is for one set of questions, a closed result stays whatever is withdrawn later, and the order under the locks decides |
| Second reviewer | `AGENTS.md` holds the review rules for Codex, which the owner wants as an additional reviewer of pull requests. Its reviews are advice, no merge condition; the owner connects it on GitHub |
| Limits | Invented standards prove the mechanism, not that real standards are mapped correctly. The library is not signed yet (before M8). One failing offer among several linked assessments, a changed value for two sets of questions, and more than 50 waiting files have no test of their own |
| Merged | PR #103, `3610afb` |

### Milestone M9 — Outside assessors and plans, part 2

| Item | Result |
|---|---|
| Access to named assessments | Outside assessors can be limited to single assessments, with an end date (V40, ADR-0009 rev 5). Every call that is not on a fixed list refuses them; a test goes through the whole contract |
| Qualification and sign-off | Two different operators record a qualification for one standard with an end date. With it, a declaration of independence and a passkey, the assessor signs off exactly the results a report shows (ADR-0025 amendment 6). A changed result ends it. Every report still says that it is no certification |
| Decided results | “Insufficient” and “missing evidence” count for a sign-off only when a person said exactly that, on the evidence of today; not what the AI or a rule made of it |
| Notes | Outside assessors and compliance managers write notes on requirements; they change no result |
| Plans | Limits per plan, trials, booked standards and a monthly statement in whole cents (ADR-0026 amendment 2). An ended plan stops only something new. Two invented plans, no payments. Companies without a plan keep today's limits |
| Tests | Core 1,195, portal 251, Python suites (1 skipped), pack toolkit, `packs`, `lint`, `sast`, `secrets`, `licences`, `docs-check` passed. `make local-check`: 233 checks, with invitation, notes, declaration, sign-off and the plan in the browser. The two small fixes after the last review were made after the full Core run and tested with the affected classes; CI runs everything again. Deliberate faults: 11, all noticed |
| Security review | `security-reviewer`, round 1: 0 critical, 1 high (results only the AI set counted as decided), 5 medium, 9 low. Round 2: 0 critical, 0 high, 3 medium, 4 low, two of them rests of the first fixes. Codex, two rounds: 7 points. All fixed or decided in ADR-0025, except that two approvals of a trial at the same moment answer the second with an error. Two points of Codex were not taken over: `If-Match` for the sign-off (the checksum takes its place) and an idempotency key for the declaration (a repeatable PUT) |
| Limits | Invented standards, qualifications, plans and prices. Operators have no web pages. The traceability matrix still shows the state of phase 0 for all requirements. What is not in M9 stands in the roadmap |
| Merged | PR #104, `0490835` |
| **Next** | M9 is complete. The state of every requirement and the backlog: `review/COVERAGE_ASSESSMENT.md` (2026-12-30). M8 (AWS) stays paused |

### Milestone M7 — Security testing, part 2 (running, stopping, results): **Merged 2026-12-30 (PR #102, `dab2756`)**

| Item | Result |
|---|---|
| Running | New unit `security-testing/` and V38. Core signs each job; the service checks signature, time and repetition, and stops everything when Core's list of ended jobs is older than 60 s. Each test runs in a container of its own whose only way out is a gateway to the practice website (ADR-0012 amendment 1) |
| Tools | Our own check of encryption, headers and cookies, and OWASP ZAP 2.17.1, passive only. ZAP's image is loaded once with `make testing-zap` (about 1.05 GB); without it its tests are blocked |
| Results | Scanned, parsed and checked for sensitive data like every file, then evidence of level T3 that somebody who had no part in the test judges. An incomplete run has no result |
| Repairs | Accepted only with a test that began after the measure was opened, was over before the report, and is named as proof |
| Sample pack | `sds-1` 0.7.0 with SDS-2.3, the regular check of the public website |
| Tests | Core 1,123 (in two runs; one recovery test had a margin smaller than the difference between two clocks and was corrected), portal 225, evidence (1 skipped) and AI service suites, testing service 75, 23 with real containers including a ZAP run and breaking out (`make testing-check`, own workflow `test-isolation`), pack toolkit, `packs`, `lint`, `sast`, `secrets`, `sca`, `licences`, `docs-check` passed. `make local-check`: 211 checks with the whole way from plan to accepted repair in the browser; a stopped test was gone after 2.8 s. 14 deliberate faults: 10 noticed at once; for 4 a second barrier refused as well, and the most important of them (who may judge, in the database) got a test of its own |
| Security review | `security-reviewer`: 0 critical, 0 high, 5 medium, 6 low; all fixed, each with a test where one is possible. The fixes were not reviewed a second time (rule of the plan: only after critical or high) |
| Limits | Practice website only. Containers on one machine are weaker than the AWS design, so gates 5 and 6 are prepared, not passed. A repair cannot be accepted while its test cannot run on this machine |
| **Next** | Plan M8; the AI measurement when the owner's key is there |

### Milestone M7 — Security testing, part 1 (planning and permission): **Merged 2026-12-30 (PR #101, `41ddb97`)**

| Item | Result |
|---|---|
| Needed tests | Modules `testcatalogue` and `testing`, V37. "Tests" of an assessment shows what the pack asks for. What cannot be done is "blocked" with a reason and never counts as done |
| Permission | Two administrators name a signatory; the signatory signs the exact plan with a passkey and a document; a third person approves it under "Reviews". A change ends both. Stopping needs no passkey (ADR-0022 amendment 1) |
| Limits by design | Only our own practice website, only harmless tests; also refused by the database where it can tell |
| Lifecycle | No way past a needed test that is not done: not from collecting, not to Satisfied (G14), not at completion (G12) |
| Tests | Core 1,103 passed; portal 222; evidence (2 skipped) and AI service suites passed; pack toolkit, `packs`, `sast`, `secrets`, `docs-check`, `lint` passed; `make local-check` 193 checks, among them naming the signatory. 13 deliberate faults (an author approves, another address allowed, a blocked test counts, a permitted test is skipped, a permission survives a change or the end of the assessment, one administrator is enough, the approval without a review in the database …) were all noticed. One portal test failed once on the loaded machine and passed in every run since. Not run: the whole way from plan to approval in the browser, because the sample pack has no test that can be planned yet |
| Security review | `security-reviewer`, two rounds: 0 critical, 2 high, 6 medium, 9 low, then 7 low. High: a permitted test could be skipped; a stop could fail or be undone by another permission. All high and medium fixed. Left: one limit for proof checks for all companies (M8), completion shows changed tests only after the passkey |
| Limits | No test runs yet, so a requirement with a needed test cannot become Satisfied. In `sds-1` the only test has no tool and is blocked until 0.7.0. Legal validity of documents is not checked (B-05) |

### Milestone M6 — Automated evidence, part 2 (answers, critical requirements, scanner reports): **Merged 2026-12-29 (PR #100, `3b26ee3`)**

| Item | Result |
|---|---|
| Answers | The pack says which collected value answers which question. The product fills it in, an assessor saves it. Contradictions between systems and differing answers are shown; what was not read suggests nothing. Only sources the pack accepts can answer |
| Critical requirements | V36: a second assessor without any part in it confirms with a passkey on exactly this evidence and these answers; the rules run again then. A change makes the confirmation void (ADR-0025 amendment 5). `sds-1` 0.6.0 has two such requirements and can be completed for the first time |
| Scanner reports | SARIF, Trivy and CycloneDX files are shown as a table with tool, target and time. Code excerpts are dropped. Findings decide nothing |
| Tests | Core 1,079 passed; portal 212; evidence and AI service suites passed (1 skipped); `make lint`, `packs`, `secrets`, `sast`, `docs-check` passed; `make local-check` 187 checks, critical requirement from start to end and again after a changed setting. Deliberate faults (somebody with a part confirms, confirmation survives a change or a reopening, source the pack does not accept, "not read" ignored) each turned a test red. Not run: a real GitHub or Jenkins, a real AI model |
| Security review | `security-reviewer`: 0 critical, 1 high, 6 medium, 5 low; all fixed. High: after a confirmed result was reopened, an old confirmation closed it again. Medium: "yes" suggested from incomplete data, the confirmer did not see what was unread or how old it was, two ways past DLP in scanner reports, failed scans looked complete. A second round confirmed the fixes and found 1 medium (people exempt from a GitHub rule) and 2 low, also fixed; these last fixes were not reviewed again |
| Limits | SDS-1.1 needs AWS (M8). A critical requirement needs three assessors: one concludes, one confirms, one accepts. Tested against our own imitation of GitHub and Jenkins only |
| **Next** | Plan M7, security testing; the AI measurement when the owner's key is there |

### Milestone M6 — Automated evidence, part 1 (connections, collection, versions): **Merged 2026-12-29 (PR #99, `b53c3cd`)**

| Item | Result |
|---|---|
| Connections | Module `connections` and V35: a product is connected to GitHub or Jenkins with a passkey; the credential is encrypted, never shown again, and gone when the connection is deleted (ADR-0023 amendment 2) |
| Collection | One program with its own certificate reads five things from GitHub and two from Jenkins, by hand, daily or weekly. Not read is never shown as not there. Three failures pause a connection and tell the administrators |
| Evidence | Trust level comes from the origin, set by Core and checked by the database. A new collection or file is the next version; only the current one counts (ADR-0010 amendment 19) |
| Portal | "Connections" per product; source, age and versions of evidence; replacing a file |
| Tests | `CollectionTest`, `CatalogueTest`, additions to the evidence and pipeline tests, `Connections.test.tsx`, one suite for both collectors with every forbidden network; `make local-check` connects, collects, changes a setting and deletes in the browser. 12 deliberate faults (among them: wrong trust level, forbidden address allowed, old version counts, a planner may judge, "not read" as "not there", replaced evidence does not block) each turned a test red |
| Security review | 0 critical, 0 high, 4 medium, 6 low; all fixed: planners do not judge, one company cannot hold up the others and our own trouble pauses nobody's connection, evidence of an earlier assessment version is never replaced, a conclusion on replaced evidence has to be made again |
| Limits | Tested against our own imitation of GitHub and Jenkins only. No proxy and long-lived tokens until M8. What comes from a real system is not given to a real AI model |
| **Next** | Part 2: suggested answers, a second person for critical requirements, scanner reports |

### Milestone M5 — Search, notifications, limits, administration, part 2 (search, usage, limits): **Merged 2026-12-29 (PR #98, `1a8b192`)**

| Item | Result |
|---|---|
| Usage and limits | Module `commercial` and V33: usage recorded by the database, limits per company for AI cost, AI runs, stored evidence, open assessments and requests per minute; page "Usage"; notices at 80% and 100% (ADR-0026 amendment 1) |
| Search | Module `retrieval` and V34: search by words in evidence (one assessment or all the person may open) and, separately, in the guidance a pack carries; results open the page (ADR-0005 amendment 1, ADR-0033 amendment 5) |
| AI service | Graphs 0.3.0: evidence that is too long is read by its best matching passages and always goes to a person; guidance may be cited, never counts as evidence. **Guidance is not sent to the outside model** until the product owner decides |
| Tests | `QuotaTest`, `SearchTest`, `SearchServiceTest`, additions to the tool, schema and pack tests, `Search.test.tsx`, injection gate (437 cases) and leakage gate with search; `make local-check` searches in the browser. 7 deliberate faults (product filter, no lock, licence not checked, replaced evidence found, audit inside the transaction, tools after a cancel, search without a word) each turned a test red |
| Measured | 20,001 passages in one company: p95 53 to 70 ms for rare words, 300 to 458 ms for common ones (aim 500 ms). 28 of 30 invented questions find their page in first place |
| Security review | 0 critical, 0 high, 5 medium, 2 low; all fixed: refusals no longer need a second database connection, the last model call of a cancelled run is counted, evidence missed in a long outage is indexed later, nobody can reserve the storage without sending files, searches are bounded, restarts and replaced versions are handled |
| Limits | Other wording is not found, and word forms only in English. Limits are the same for every company until M9. Requirements with evidence need more tool calls, so one AI run covers about 80 of them |
| **Next** | M6, automated evidence (to be planned); the AI measurement when the owner's key is there |

### Milestone M5 — Search, notifications, limits, administration, part 1 (notifications, administration): **Merged 2026-12-29 (PR #97, `ac40395`)**

| Item | Result |
|---|---|
| Core | Module `notification` and V32 (only adds): notices for 11 kinds of events, reminders 3 days before and after a due date, email choices, emails written to a folder locally. New events for assigned requests and measures, refused files and ended AI runs. List of open invitations; activity log with filters and names |
| Portal | "Notifications" with the number of new ones and email settings; "Administration" with people, invitations, lost passkeys and activity log; "My companies" to accept an invitation and enter another company; asking for a new passkey |
| Tests | `NotificationTest`, `NoticeTextsTest`, additions to the membership, audit, step-up and role tests, `Administration.test.tsx`; `make local-check` covers notices, emails, inviting, accepting, entering and withdrawing in the browser. 7 deliberate faults (recipient not checked, access not checked on reading, file name in a notice, company name not checked, no hourly limit, email to an unverified domain, old invitation after a withdrawal) each turned a test red |
| Security review | 0 critical, 0 high, 2 medium, 10 low. Both medium points are fixed: a withdrawn member could not come back by a new invitation; one company could flood an address or delay other companies' emails. The low points are fixed too, except: one item that cannot be announced would stop that hour's reminders (no known way to cause it), and reminders have no share per company |
| Limits | Emails are not delivered before M8. A person's role cannot be edited, only withdrawn and granted again. Core's own operators have no screens yet. The number of new notices is asked for when the screen changes, not by a timer |
| **Next** | Part 2, above |

### Milestone M4 — AI assistance, part 2 (chat, scope, applicability): **Merged 2026-12-29 (PR #96, `05331ee`)**

| Item | Result |
|---|---|
| Pack | `discovery.json` with the questions for customer facts; the validator asks for a question for every such fact a scope or applicability rule uses; SDS-1 0.4.0 |
| Core | V31 (only adds): encrypted chat and customer facts with labels set by Core; states derived, contradictions shown; AI scope and applicability must be what the rules say of confirmed facts (ADR-0018 amendment 5) |
| AI service | Workflows `discovery` and `scoping_applicability`; the model gets short names instead of ids, so no id is taken for a card number any more |
| Portal | "Facts": questions, sources, confirming, chat, components, start of the proposals; the scope page marks what the AI wrote |
| Tests | `CustomerChatTest`, `test_discovery.py`, `test_scoping.py`, `test_names.py`, `Facts.test.tsx`; injection (379 cases), leakage and outgoing-data gates now with the chat; 81 abuse cases; `make local-check` uses chat, facts and proposals in the browser. Ten deliberate faults (label from the model, quote not checked in Core or the AI service, rule check removed for scope or applicability, unconfirmed facts used, no DLP before storage, no short names, invented result, own words as a source) each turned a test red; two did so only after a test was made stricter |
| Security review | `security-reviewer`: 0 critical, 1 high, 5 medium, 6 low. Fixed: H1 (exclusions could be approved after their facts changed), M1 and M2 (who may not approve), M3 (unexpected rule results), M4 (DLP for the chat), M5 and L1 (quotes), L2 (facts read once), L4 (limits), L5 (rejected proposals). Open: L3, a pack with very many component questions could exceed the tool's answer size; L6, stored request hashes of short chat texts could be guessed by somebody who can read the database. A second review of the fixes found nothing critical or high and confirmed H1, M1 to M3, M5 and L5 as closed; of its 7 points (1 medium, 6 lower) 6 are fixed: more wording in DLP, facts read once at completion, room for people's components, a warning when facts speak against a person's exclusion, reviews open although the pack failed its check, invisible characters in evidence quotes. Open: approving a migration while the assessment moves on can end in a deadlock that the database resolves and the client may retry. The last fixes had no third review |
| Limits | Facts belong to one assessment version and are not carried over. If they change after an exclusion was approved, the assessment stops until they are corrected or a new version starts. DLP finds PINs and passwords in common wording only. "Applicable" and "in scope" take effect without a second person, because they follow from confirmed facts. No architecture model, no word-by-word display. Quality with the real model is still not measured |
| **Next** | The measurement when the owner's key is there; M5 above |

### Milestone M4 — AI assistance, part 1 (evidence, judgements, second opinion): **Merged 2026-12-29 (PR #95, `09144af`)**

| Item | Result |
|---|---|
| AI service | Reads requirement and evidence text, suggests answers, a judgement and a measure, gives a second opinion; every statement needs a quote that code finds in the evidence. Claude through Anthropic's API, local and synthetic only, at most $50 a month (ADR-0004 amendment 2) |
| Core | V30 (only adds): suggestions that count for nothing until a person takes them over, records of model calls without text; evidence text for the AI page by page; the rule preview uses the same facts as the decision (open point L4 of M2) (ADR-0018 amendment 4, ADR-0025 amendment 4) |
| Portal and start | "AI help" with progress, stop and cost; suggestion beside its passage; both opinions on the requirement and in the review; `make local` starts the AI service with a simulated model |
| Tests | `test_reading_and_quotes.py`, `test_outgoing_data.py`, `AiSuggestionsTest`, `Ai.test.tsx`; injection and leakage gates now with evidence text; `make local-check` runs the AI in the browser. Deliberate faults (quote not checked, limit ignored, real provider in production, AI conclusion without a person) each turned a test red |
| Security review | `security-reviewer`: 0 critical, 0 high, 2 medium, 5 low; all fixed. M1: conclusions name the evidence versions and the finding they are about, checked by Core. M2: quotes are whole words of a minimum length and required for every conclusion. L1: every request to the provider is reserved. L2: no measure from a refused draft. L3: only Core gets the token signing key. L4: no proxy from the environment. L5: repeated reports of model calls are limited and audited |
| Limits | Quality with the real model was measured later, on 2026-12-30 (entry above). Two dates side by side can look like a card number and are then cut out of the evidence. No scans or pictures. Prompts and answers are not kept |
| **Next** | The measurement; part 2 above |

### Milestone M3 — Results, part 2 (reports): **Merged 2026-12-28 (PR #94, `dc81cd2`)**

| Item | Result |
|---|---|
| Core | Module `reporting` (V29 only adds): five kinds of report as a fixed copy of the results with a checksum; PDF, Excel and JSON written from it on each download without a browser (ADR-0023 amendment 1); approval by a second person with a passkey; SDS-1 0.3.0 with templates. The final review needs a gap assessment of the present results |
| Portal | "Reports": list, creating, reading on the page, downloads, asking for a review; the review links to the report |
| Contract | `generateReport` takes `reportType` instead of `templateId` and `format`; new `listReports`, `getReportContent`, `requestReportApproval`; a report has no `status` or `downloadUrl` (nothing used them) |
| Tests | `ReportsTest`, `ReportFilesTest`, `Reports.test.tsx`; deliberate faults (label left out, formulas kept, product check and company boundary removed) each turned a test red; `make local-check` creates, approves and downloads a report |
| Security review | `security-reviewer`: 0 critical or high, 6 medium, 7 low. Fixed: M1 (invisible characters hid wording, now also refused in every other text), M2 (page limit, one file per company), M3 and M4 (open exclusions and undecided applicability shown as decided), M5 (withdrawn conclusions, origin of AI text), M6 (race and lock-out at the limits), L1 to L6. Open: L7, a download is audited before its file is finished. The fixes had no second review |
| Limits | PDF: Latin, Greek and Cyrillic only, no tags for screen readers. Word, signed files and the other labels: M9; the other 15 kinds with their features |
| **Next** | M4: AI. Needs the model, the provider and a spending limit from the product owner |

### Milestone M3 — Results, part 1 (gaps and measures): **Merged 2026-12-28 (PR #93, `ed5394a`)**

| Item | Result |
|---|---|
| Core | Module `findings` (V28 only adds): gaps in seven classes, measures with responsible person and due date, reports with proof, acceptance by somebody without a part in it, taken over into a new version (ADR-0025 amendment 3). Completion names unread evidence and asks for a confirmation (open point L1 of M2) |
| Portal | "Gaps", planning and changing a measure, its page with proof and history, the review of a repair, the confirmation at completion |
| Tests | `RemediationTest`, `GapClassTest`, `Gaps.test.tsx`; `make local-check` goes from a failed requirement over the repair to the completion |
| Security review | `security-reviewer`: 0 critical or high, 3 medium, 7 low. Fixed: an answer recorded while approving (M1, also for the older approvals), whoever changed a measure could accept it (M2), a rejected attempt blocked the next one (M3), L1–L3, L5 (audit trail), L6, L7. Open: an administrator who may see a review also sees the measure's text and file names there (L4), as with the other reviews |
| Limits | The fix of a critical requirement cannot be accepted before M6. "Test again" is shown, not enforced, before M7. No reminders before M5 |
| **Next** | Part 2: reports as PDF, Excel and JSON |

### Milestone M2 — Assessment work, part 2 (evidence, findings, completion): **Merged 2026-12-28 (PR #92, `180eed7`)**

| Item | Result |
|---|---|
| Core | Cleaned evidence text in pages, checksum first; recorded answers to the pack's questions (V27, ADR-0025 amendment 2, ADR-0010 amendment 18); guards check age, contradiction, trust, citation and way of checking; new answers reopen a requirement; every comment of a review is kept; completion bound to the results shown |
| Packs | Optional `questions` in evidence definitions, checked by `psc-pack validate`; SDS-1 0.2.0 has them. Assessments on 0.1.0 have none; a new version of the assessment can move to 0.2.0 |
| Portal | Evidence text beside the questions, evidence check and finding with cited evidence, acceptance by a second person with a passkey, completion with the results, new version of a closed assessment. A list is also refreshed when something was created while it was loading (found by CI on PR #91). Found by the browser test: the page of an accepted requirement failed with a server error, and offered the acceptance again |
| Tests | `EvidenceReadingTest`, `LocalEvidenceContentTest`, `AssessmentWorkViewsTest`, `Findings.test.tsx`; `make local-check` walks from the new assessment to its completion. Deliberate faults (age not compared, checksum not compared, recorder not counted as contributor): one test red for each |
| Security review | `security-reviewer`: 0 critical or high, 4 medium, 5 low. Fixed: numbers of at most nine digits (M1), the stricter of the rule's age and the definition's validity (M3), evidence looked at again at completion (M4), new answers reopen every judgement (L2), no answers about a file that cannot be opened (L3), author bound to the session in the database (L5) |
| Open from the review | M2: files are limited to 5 MB and 4 million characters and two are opened at a time, but each page still reads the whole file inside the database transaction; to be solved with the S3 adapter (M8). L1: new evidence that nobody has read does not stop the completion. L4: the rule preview of the AI tools does not check age or contradiction, the guards do (M4) |
| Limits | Critical requirements cannot become Satisfied (B-02, M4). SDS-1.1 needs evidence directly from a system (M6). Interviews and observations cannot be recorded. Reading evidence on AWS follows in M8 |
| **Next** | M3: remediation and reports |

### Milestone M2 — Assessment work, part 1 (scope, requirements, reviews): **Merged 2026-12-28 (PR #91, `1d6e5a1`)**

| Item | Result |
|---|---|
| Core | `getAssessmentProgress` (next steps and what blocks each), `getRequirement`, `getReview`; titles in lists; free text with prohibited data refused before storage (G13). No migration |
| Portal | My passkeys; one shared confirmation that signs exactly the request sent; next steps, scope, requirements, applicability, reviews; a plain text for every guard reason |
| Tests | `AssessmentWorkViewsTest`, `Work.test.tsx`; the digests of `api/step-up-digest-examples.json` checked by both sides; `make local-check` walks to applicability with Chrome's virtual passkey, three approvals by second persons and axe. Deliberate fault (passkey signs another request): the review test turns red |
| Security review | `security-reviewer`: 0 critical or high, 3 medium, 7 low. Fixed: AI proposals shown as a person's (M1), AI questions without content (M2), passkey names without DLP (M3), L1, L2 for component names, L5 |
| Open from the review | L3: a refused comment leaves its digest for about an hour in `step_up_challenge`. L4 and L6 are fixed in part 2. L7: some refused texts leave no audit event. Reasons of proposals are visible to all roles of the company within their products |

### Milestone M1 — Evidence, part 2 (requests): **Merged 2026-12-28 (PR #89, `6c969a7`; PR #90, `1e3d7a3`)**

- **Works:** a manager asks a colleague for evidence the pack defines, with a due date; the colleague sees their requests and uploads for one; the manager
  sees what arrived and closes, blocks or hands over the request. Calls `listEvidenceDefinitions`, `createEvidenceRequest`, `listEvidenceRequests`,
  `updateEvidenceRequest`; `createUpload` takes `evidenceRequestId`. Migration V26 only adds (ADR-0010 amendment 16).
- **"Collected" is not "sufficient":** it says that nothing more is expected. The requirement itself stays "partially collected" until M2.
- **First automated browser test:** `make local-check` uses the product in Google Chrome, partly with the keyboard only. Not in CI.
- **Review:** independent, one round: nothing critical or high, 3 medium and 10 low; fixed or recorded as residuals in amendment 16. Two deliberate faults
  (owner's product access not checked, request of another assessment accepted) turned tests red.
- **Requirements:** FR-EVP-04; FR-EVP-03 for requests made by hand. FR-EVP-01 (planning for all requirements) follows after M2.
- **Added after the first review:** managers of single products see the email addresses of the colleagues they can ask
  (`listEvidenceRequestOwners`, ADR-0010 amendment 17, approved 2026-12-28).

### Milestone M1 — Evidence, part 1 (upload): **Merged 2026-12-28 (PR #88, `c3adb5d`)**

- **Works:** in the portal, choose requirements and a file, watch its checks, and open the record of what was accepted. New call `listUploads`.
- **Local evidence service** (`pipeline/local_service.py`, started by `make local`): takes the form Core signed and runs the real stages against Core
  over mutual TLS (ADR-0010 amendment 15). Not used on AWS.
- **"Checks passed" is not "sufficient":** a person decides that in M2. The content of a record cannot be opened yet.
- **Review:** independent, one round: nothing critical or high, 1 medium and 8 low, all fixed. Two deliberate faults (signature ignored, contributor filter left out) turned tests red.
- **Requirements:** FR-ING-06 (warning before an upload); FR-ING-01 and FR-PROV-01 now have a screen. FR-EVP-04 follows in part 2.
- **Open:** on AWS the portal's content rules must also allow the upload bucket (M8).

### Milestone M0 — Local start and first portal screens: **Merged 2026-12-28 (PR #87, `72e510a`)**

| Item | Result |
|---|---|
| Scope | `make local` runs the product on one machine with sample data (`tools/local`, README). Portal: sign in, organisations, products and environments, assessments. API: `listAssessments?organizationId=`, `Membership.active`. The extra ports of Core follow `server.address` |
| Requirement | NFR-UX-01, FR-ADM-01 and FR-IAM-01 in part; no change in the matrix |
| Not covered | Evidence, scope, findings, reports, AI, passkeys, invitations; Safari; an automated browser test |
| Tests | 31 portal tests with an axe check per screen; Core: the filter, the active membership, the listeners, module boundaries and permissions; `make local-check` (20 checks, not in CI); the flow by hand in the built-in browser with four of the five sample people (not the compliance manager, whom the local check uses), partly by keyboard only. 5 deliberate faults, all caught. `lint`, `licences`, `sbom`, `sca`, `secrets`, `sast` and `docs-check` pass. The full backend suite runs in CI before the merge |
| Security review | One round: 2 medium, 5 low, all fixed, no leak between companies. The mediums: a tab could write into another company after a sign-in in a second tab; the local signing key lay where the secret scan rightly found it, and is now outside the source. The fixes had no second review. Open before a real sign-in provider is connected: signing out ends our session, not the provider's |
| **Next** | M1, evidence |

### Increment 1.7 I1, part 19 — The job that sets up the business database: **Merged (2026-12-28; PR #86, merge `f9df4dc`)**

| Item | Result |
|---|---|
| Scope | `DatabaseSetupMain` (`databaseSetupJar`) creates the database `psc`, its 10 users with their limits, and the logging of what `psc_owner` and `psc_master` change. `check` compares, `apply` makes what is missing. `modules/database-setup` gives it a role that may read one password. An organisation rule keeps everybody else from that password, and alarm C-16 reports every reading. Nothing is created on AWS |
| Decision | D-30, ADR-0024 rev 6, ADR-0021 rev 4, ADR-0014 amendment 4, approved 2026-12-28 |
| Requirement | NFR-SEC-01, NFR-SEC-06 and FR-IAM-04 in part; threat TM-66 |
| **Changed as well** | V24 refused `psc_master`, whom PostgreSQL lets hand out every user it creates, so the migrations could not have run on AWS. It now accepts exactly this. The migration never ran outside local use and tests; a local database that has it must be made anew. `00-roles.sql` has the same limits as AWS, and a test compares the two |
| Not covered | The login of Core, the migrations, the verifiers and the restore tool with their AWS roles; until then they cannot run on AWS. The job of the checkpoint database, the job's image and manifest, the alarm on connections (C-08) |
| **To try first** | In the dev account: whether AWS lets `psc_master` set these log settings for single users, and what the log then holds. The full list is in ADR-0024 rev 6 |
| Tests | On a PostgreSQL that behaves like RDS, with stand-ins for `rds_iam` and `pgaudit`: the job sets it up, all 25 migrations run, and the result equals the test server's. 15 mocked runs of the module. 9 deliberate faults in the program and 9 in policies and linters, all caught |
| Security review | Two rounds. First: 1 high, 4 medium, 5 low. The high one: `psc_owner` could have made the job run its code as `psc_master`; the job now looks up names only among PostgreSQL's own, and a test springs the trap. Second, on the fixes: 4 low, of which one was already covered. Fixed, or recorded in ADR-0024 rev 6 |
| Checks | The full backend suite (806 tests), `make infra-check`, `iac-check`, `db-settings-check`, `sca`, `secrets`, `sast`, `licences`, `sbom`, `lint` and `docs-check` pass. After the full run only the end of `DatabaseSetup.apply` was rewritten for the style check; its tests ran again. Not run: tests of the other services, whose code did not change. Nothing was tried on AWS |
| **Next** | The product owner decided on 2026-12-28 that the product runs locally first. AWS work pauses after this part |

### Increment 1.7 I1, part 18 — The audit batcher recognises its database: **Merged (2026-12-28; PR #85, merge `e0c85fa`)**

| Item | Result |
|---|---|
| Scope | With anchors in S3, the batcher proves which database it talks to: by the address in the server's certificate, and by logging in with its AWS role, which may connect to one instance only. `modules/audit-batcher` makes the role; `modules/data` switches this login on for the business database; an organisation rule keeps everybody else from using it. Nothing is created on AWS |
| Decision | D-29, ADR-0017 amendment 6, ADR-0014 amendment 3, approved 2026-12-28 |
| Requirement | FR-PROV-04 and NFR-SEC-06 in part; threats TM-24, TM-62 and TM-66 |
| **Added while building** | After the security review: a restored database seals nothing before its epoch is declared; only the database name `psc` is accepted; bucket and database must be of the same cell; RDS's log of refused logins is switched on. The product owner confirmed these four on 2026-12-28 |
| Not covered | Image and manifest of the batcher, its way to the third region, the job that grants `rds_iam`, the alarm on refused logins (C-08), the verifier's own login and its judgement of the address, how Core and the AI service log in |
| **Open conflict** | The runbook lets the batcher log in to a restored database before the epoch row, which the verifier's rule reports as a mismatch. To decide with increment B (drill runbook, 3h) |
| Required before the first real anchor | In the dev account: restore a copy, give it the old name, and see the batcher's login refused. AWS does not state outright that a copy gets a new resource ID |
| Tests | Against a real PostgreSQL with TLS and a certificate for an RDS name. Deliberate faults: 8 in the batcher, 9 in policies and linters, 6 in the modules, all caught |
| Security review | Two rounds. First: 0 critical, 0 high, 3 medium, 5 low. Second, on the fixes: 1 medium, 6 low. Fixed, or recorded in ADR-0017 amendment 6 |
| Checks | The full backend suite, `make infra-check`, `iac-check`, `db-settings-check`, `sca`, `secrets`, `sast`, `licences`, `sbom`, `lint` and `docs-check` pass. In one earlier run beside other heavy checks, `SchedulerSeparationTest` failed: it waits at most 5 seconds for a running job. It passed in the runs after that. Not run: tests of the other services, whose code did not change. Nothing was tried on AWS |

### Increment 1.7 I1, part 17 — The databases of a cell: **Merged (2026-12-27; PR #84, merge `3f0dbc6`)**

| Item | Result |
|---|---|
| Scope | `modules/data`: the business and the checkpoint database on RDS for PostgreSQL 18.7, Multi-AZ, encrypted, reachable only for their own clients. `modules/data-copy`: their backups in the second region. `policies/database`: their settings. Nothing is created on AWS |
| Decision | HLD-O7 closed; D-28, ADR-0024 rev 5, approved 2026-12-27; the three additions made while building were confirmed the same day |
| Requirement | NFR-AVL-03, NFR-AVL-04, NFR-AVL-09 and NFR-SEC-12 in part |
| **Changed from the plan** | The plan said errors are logged short. PostgreSQL writes values into the error message itself, so errors of statements are not logged at all |
| Found | RDS very probably refuses `psc.cluster_id`, on which the audit programs rely. Decided: they will check the database's address instead. Built in part 18 |
| Not covered | The unchangeable copy (AWS Backup vault), database roles and their limits, how services log in, the restore procedure on AWS, alarms A-04 and D-07 |
| Tests | 23 and 17 mocked runs. 15 of 20 settings tried on a real PostgreSQL 18.7, where no value reached the log; the other five exist only on RDS. 25 deliberate faults in the modules, linter and key policy, and 8 in the settings; the check of the settings missed one, a second line of defence, and now tests that line with errors switched on |
| Security review | 0 critical, 2 high, 7 medium, 9 low. Fixed: the database key would very probably have refused the deployer (`kms:DescribeKey` stood under a condition AWS sends only with grants); a restored database under its old name would have passed as the original, so names now carry a generation; the test of bound parameters did not bind any; Jenkins lacked the new check; database resources only in reviewed modules; and the linter refuses the direct ways in which a name or tag could decide a setting. Recorded, still to be done: conditions in ADR-0024 rev 5, TM-66, and what a restore needs in the second region (drill runbook §3, 3f and 3g). A second look at the fixes: 2 medium, 4 low. The steps for a restored database were wrong and are rewritten, but not tried. The linter does not refuse every indirect way to let a setting depend on the environment; the runs for dev, staging and prod and the review cover the rest |
| Checks | `make infra-check`, `iac-check`, `db-settings-check`, `sca`, `secrets`, `sast`, `docs-check` and `ruff` pass. Not run locally: the application tests, because no application code changed. Nothing was tried on AWS |

### Increment 1.7 I1, part 16 — Findings are changed only in the security account: **Merged (2026-12-27; PR #83, merge `e7087d4`)**

| Item | Result |
|---|---|
| Scope | `policies/scp/platform.json`: findings of Security Hub changed only from the security account, Security Hub switched on only by the deployer and the management account, its network scan by nobody, and nobody accepts an outside administrator for Security Hub or GuardDuty. `modules/org-guardrails` has the new input `security_account_id`. C-01b reports a finding changed outside the security account. Nothing is attached on AWS |
| Decision | ADR-0014 amendment 2, approved 2026-12-27 with the plan. The ban on invitations was decided after the security review the same day |
| Requirement | NFR-OBS-05 in part |
| Not covered | In the security account everybody with the permission can still silence a finding. Limiting it waits for the decision who works there. An account can keep a check from seeing a resource by denying AWS Config access. The export of findings from Security Hub is undecided |
| Tests | Who may do what is checked for every role in core, log-archive, other and security accounts. Mocked runs refuse a wrong security account. 16 deliberate faults in copies, each noticed by a check |
| Security review | 0 critical, 0 high, 3 medium, 7 low. All resolved: automation rules, which also change findings, follow the same rule; invitations are forbidden; the rest is exact checks and documented limits. A second look at the fixes found 3 low points: two were wording and are corrected, the third was the size of `platform.json`, which is 8,508 of 10,240 characters |
| Checks | `make infra-check`, `iac-check`, `sca`, `secrets`, `sast`, `docs-check` and `ruff` pass. Not run locally: the application tests, because no application code changed. Nothing was tried on AWS |

### Increment 1.7 I1, part 15 — Security Hub checks the settings: **Merged (2026-12-27; PR #81, merge `169a270`)**

| Item | Result |
|---|---|
| Scope | `modules/security-hub` (checks for all accounts in the regions we use, alarm C-10b), `modules/org-detection` (administrator and plan of Security Hub), `policies/detection/security-hub.json` and `security-hub-plan.json`. Third part of the planned `detection` module. Nothing is created on AWS |
| Decision | ADR-0013 amendment 4, approved 2026-12-27 with the plan. It also settles the open point of D-23: AWS Config gets no read access to our keys, and C-11 stays the way to notice a changed one |
| Requirement | NFR-OBS-05 in part; one of the checks behind NFR-SEC-03 (encryption at rest) |
| Changed as well | C-01b also sees the calls that switch Security Hub on by hand, name another administrator or gather findings elsewhere |
| **To decide** | Who receives the alarms (two topics). Inspector and Macie: their checks fail until decided. Whether findings, which hold tenant IDs, may be copied to another geography |
| **To try first** | Whether Security Hub's recorder comes with the plan without charge. If not, most checks give no result |
| Not built | Own checks for Bedrock's settings (S-07) and the copies of tenant keys (S-12), flow logs, DNS logs; a check that the roots name the same regions |
| Tests | 26 linter tests, among them findings through the rule's text (critical and failed fires; high, passed, archived, handled and GuardDuty's own do not) and the message with its five fields. A list written by hand in a test proves that the module's calls and their undoing are watched. 42 mocked runs of the two modules, 35 of them refusals. 29 deliberate faults in a copy, each noticed by a test or a check |
| Security review | `security-reviewer` (read only): nothing critical or high, five medium, eight low points. Fixed: switching on by hand was not watched; three resources could be destroyed; what a missing recorder looks like; what findings hold; how a finding can be silenced; steps and lists after an apply. Left for a decision: the organisation rule on findings, now part 16, and the geography above. To confirm on AWS: whether Security Hub's own calls keep C-01b on. The reviewer has not looked at the fixes again |
| Checks | Pass: `make infra-check`, `iac-check`, `sca`, `secrets`, `sast`, `docs-check`; `ruff check` and `ruff format --check` on `ci-cd/scripts`. Not run here: the application's tests, because its code did not change (CI runs them). Not tried: anything on AWS |

**Open: a recovery test failed once in CI (2026-12-27, PR #81, run 52086476793, first attempt; better report merged with PR #82, `78833d1`).** `WorkflowRecoveryAiGateTest`, case A2: the run was started, but no call of it was ever blocked in Core within a minute. The same commit passed when CI ran again, and five local runs passed. The cause is not known; a rare real fault in starting or
resuming a run is not excluded. The test now reports the run, its tool calls, Core's database sessions and the AI service's output when it fails. **If it fails again, read that report before running CI again.**

### Increment 1.7 I1, part 14 — GuardDuty and its alarm: **Merged (2026-12-27; PR #80, merge `a7bade0`)**

| Item | Result |
|---|---|
| Scope | `modules/org-detection` (administrator, AI opt-out), `modules/guardduty` (all accounts, 17 regions, alarm C-10), `policies/detection/guardduty.json`. Second part of the planned `detection` module. Nothing is created on AWS |
| Decision | ADR-0013 amendment 3 and D-27 (one permanent scan exception), approved 2026-12-27 with the plan. During the work also decided, for the organisation rule `platform.json`: nobody in the platform's accounts may start GuardDuty's AI analyst or a malware scan, and only the deployer and the management account may export findings |
| Requirement | NFR-OBS-05 in part |
| Changed as well | C-01b watches rules and topic in the security account (`org-trail` has the new input `security_account_id`); the parsers' cluster is tagged so that GuardDuty adds nothing to it |
| **To decide** | Who receives the alarms (now two topics). Data activity of databases, runtime monitoring and AI protection are off until decided |
| Not built | Security Hub and Config (part 3), flow logs, DNS logs; export of findings; a check that both roots name the same regions |
| Tests | 22 linter tests, among them findings of different severity through the rule and the message with its six fields; 25 for the organisation rules. 32 mocked runs of the two modules, 26 of them refusals. 19 deliberate faults in a copy, each noticed by a test or a check |
| Security review | `security-reviewer` (read only): nothing critical or high, four medium, three low points. Fixed: scans that could be started one by one; four wrong versions of the module that no test noticed; the list of alarms an apply raises; steps for accounts that already have GuardDuty; wording. To confirm on AWS: the condition of the topic. The reviewer has not looked at the fixes again |
| Checks | Pass: `make infra-check`, `iac-check`, `sca`, `secrets`, `sast`, `docs-check`; `ruff check` and `ruff format --check` on `ci-cd/scripts`. Not run here: the application's tests, because its code did not change (CI runs them). Not tried: anything on AWS |

### Increment 1.7 I1, part 13 — The organisation's trail and its alarms: **Merged (2026-12-27; PR #79, merge `f8f54ec`)**

| Item | Result |
|---|---|
| Scope | `infrastructure/policies/detection` (18 alarms with 55 filters, the policies of the trail) and `modules/org-trail` (the trail, its log group, the alarms, a heartbeat, one topic). First part of the planned `detection` module. Nothing is created on AWS |
| Decision | ADR-0013 amendment 2 and D-26 (two permanent scan exceptions), approved 2026-12-27 with the plan. Creating anything needs a separate approval |
| Requirement | NFR-OBS-05 in part, NFR-SEC-06 and NFR-SEC-07 in part; threats TM-24, TM-25, TM-53, TM-56 and TM-65: the alarms their entries rely on |
| Difference from the plan | Long filters are split in the reviewed file, not by the module, so what is reviewed is what AWS gets. Alarms on the alarms themselves were added (C-01). An alarm looks back half an hour, because CloudTrail delivers late |
| **To decide** | Who receives the alarms: an address or a paging service |
| Not built | GuardDuty and Security Hub, Config, flow logs, DNS logs; alarms on Core's own logs and metrics; a check that the trail names every cell's buckets |
| Tests | 17 linter tests: sample events for every alarm, allowed, refused and refused without details; every call that an organisation rule guards, in three accounts; every filter once. 21 mocked runs of the module, 17 of them refusals. Fourteen deliberate faults in a copy of the module: each noticed by a test or a check |
| Security review | `security-reviewer` (read only): two high, ten medium, six low points. Fixed: an exception for a role also held for a user of that name; a rule made through CloudFormation went unseen; refused calls without details; the trail's own bucket; missing calls; a coverage check that was too generous; wiring that no test checked; what the log group holds was not written down. Recorded as limits: refused `AssumeRole`, the security group of a running interface, an alarm that stays on |
| Checks | Pass: `make infra-check`, `iac-check`, `sca`, `secrets`, `sast`, `docs-check`; `ruff check` and `ruff format --check` on `ci-cd/scripts`. Not run here: the application's tests, because its code did not change (CI runs them). Not tried: anything on AWS |

### Increment 1.7 I1, part 12 — Anchors go to S3: **Merged (2026-12-26; PR #78, merge `c757bec`)**

| Item | Result |
|---|---|
| Scope | `S3AnchorStore` (locked bucket, create-only), `AuditBatchMain` (the batcher as a program, with `anchor-pending`), the verifier's findings `ANCHOR_VERSIONED`, `ANCHOR_LOCK_WEAK` and `ANCHOR_INVALID`. Nothing is created or called on AWS |
| Decision | ADR-0017 amendment 5, approved 2026-12-26 with the plan, with the AWS SDK for Java 2 as a new library |
| Requirement | FR-PROV-04, NFR-SEC-06 and NFR-SEC-07 in part; threat TM-24; the code part of gap G-09 |
| Difference from the plan | The check before each run reads the object instead of using `HeadObject`, whose answer cannot tell a missing object from a missing bucket. It also notices a hidden anchor at a chain's next number. The two programs now log to standard error, scrubbed. After the security review: the batcher checks the database cluster and session on every connection and is packaged apart from Core; a failure midway no longer hides what the verifier found |
| **To decide** | Who reads the CloudTrail evidence of a restore (recommended: the restore role, for its own account only); the network path from a cell to the third region |
| Not built | Images, roles, manifests and schedules of the batcher and the verifier; the restore procedure on AWS; metrics (G-03) |
| Tests | One contract test for the local and the S3 store; S3 against `moto` in a locked bucket with versions; answers `moto` never gives, from a small server; the whole path from audit record to verifier with PostgreSQL; the batcher as a real process, stopped while idle and during a run. Seven protections were removed one at a time; each time a test failed. The programs accept no other server address, so the real process ran with local anchors, and S3 was reached through the same code from the tests |
| Security review | `security-reviewer`, two reviews. First: 0 high, 3 medium, 7 low. Second, of the fixes: 0 high, 2 medium, 6 low. All fixed or recorded as limits in amendment 5. The fixes to the second review were not reviewed again |
| Checks | Every `make ci` target passed locally, in parallel parts (702 Core tests). `iac-check` and the frontend and pack checks ran before the fixes to the second review, which do not touch them. After one last change to the verifier the format, style, audit and module-boundary tests were repeated, not the whole Core suite. Not run: anything against AWS, `make parser-image` (unchanged) |

### Increment 1.7 I1, part 11 — The log archive: **Merged (2026-12-26; PR #77, merge `e8ef323`)**

| Item | Result |
|---|---|
| Scope | `infrastructure/policies/log-archive` (two bucket policies), `modules/audit-anchors` (one locked bucket per cell and environment) and `modules/trail-archive` (one for the organisation's CloudTrail record). The organisation rules also protect the roles `psc-audit-batcher`, `psc-audit-restore` and `psc-audit-verifier`. Nothing is created in AWS |
| Decision | ADR-0017 amendment 4, approved 2026-12-26 with the plan. Creating the buckets needs a separate approval; a production lock cannot be undone |
| Requirement | FR-PROV-04, NFR-SEC-06 and NFR-SEC-07 in part; threat TM-24; the bucket part of gap G-09 |
| Scan exception | The scan refuses buckets without a key of ours (AWS-0132, high). The product owner approved a permanent exception for these two module files (D-25). `scan_exceptions_lint.py` accepts no other one, and now also refuses ignore comments in infrastructure code |
| **To decide** | Who reads the CloudTrail evidence of a restore: amendment 2 gives it to the restore tool, the policy only to the verifier. As it stands, a restore outside local mode cannot finish its first step |
| **Open before an apply** | The third region and the accounts; the three roles; a try in a test organisation, first of all whether CloudTrail delivers into a locked bucket |
| Difference from the plan | After the security review: the verifier may read an object's lock date; anchors in an archive storage class are refused; fourteen more bucket settings, such as inventories and requester-pays, are left to `psc-iac-deployer` in the log-archive account |
| Not built | The S3 adapter in Core and the batcher as a program (built since, entry above); the roles, the trail (`detection`), the approver registry, a bucket for platform logs, `live/` roots |
| Tests | 24 and 17 mocked runs. Policy linter and render check with 15 self-tests, which ask sixteen callers for every object action that AWS lists, in four epochs, and compare the names with `LocalAnchorStore.java`. The evaluator is ours, not AWS's |
| Security review | `security-reviewer`, two reviews. First: 0 high, 5 medium, 6 low. Second, of the fixes: 0 high, 1 medium, 3 low. All fixed or recorded as limits, one as the open decision above. The fixes to the second review were not reviewed again |
| Checks | Every `make ci` target and `make parser-image` passed locally, in parallel parts. The infrastructure, secret, static-analysis and document checks were repeated after the last fixes; the application suites, which these fixes do not touch, ran before them. One evidence test (`parser_memory_limit` in the malicious corpus) failed once while the machine was overloaded, then passed three times alone and once with its whole suite. On macOS the parser's memory limit is only a watchdog for development; Linux enforces it. Not run: anything against AWS |
| CI | The first run of PR #77 lost its runner during `iac-check`, probably for lack of memory: all nine modules at once took 12 GB on the development Mac. The script now checks three at a time (up to 8 GB); every module still gets every check |

### Increment 1.7 I1, part 10 — The other organisation rules: **Merged (2026-12-26; PR #76, merge `db33ea2`)**

| Item | Result |
|---|---|
| Scope | `infrastructure/policies/scp`: rules for every platform account, for each core account and for the log-archive account. `infrastructure/modules/org-guardrails` attaches them, the CI account's rule and the tenant-key guard. Nothing is created in AWS |
| Decision | ADR-0014 amendment 1, with ADR-0013 amendment 1 (Bedrock data retention `none`), ADR-0017 amendment 3 and ADR-0030 amendment 1; approved 2026-12-26 with the plan. Attaching them needs a separate approval |
| Requirement | NFR-SEC-03 and NFR-SEC-12 in part; threats TM-24, TM-53, TM-56 |
| **Open before they are attached** | The organisation, its unit and accounts; whether `OrganizationAccountAccessRole` is the right name; the DR regions; the protected roles' trust policies; a try in test accounts |
| **Open before the first real AI request** | Bedrock's data retention set to `none` in every account and region used. Claude Opus 5.6 and Fable 5, 5.1 and 5.2 are not available then |
| Difference from the plan | More is denied than planned, mostly after the security review: changing or deleting a database, backup plans and vault locks except through `psc-iac-deployer` or the management account; changing sign-in providers; closing an account; switching regions on or off; exporting a snapshot; the log archive's keys and object encryption. The module must be given every account of the unit |
| Not built | The organisation, the roles, the modules `detection`, `log-archive` and `data`, AWS Config rules, `live/` roots |
| Tests | `modules/org-guardrails`: 27 mocked runs, 23 of them refused inputs. Policy linter and render check with 25 self-tests. They ask fifteen callers for each changing action that AWS lists, and every action must be denied or judged open. The tenant-key guard has such a table too. The evaluator is ours, not AWS's |
| Security review | `security-reviewer`, two reviews. First: 5 high (one rule also blocked permitted callers from other accounts; four left open a call with the same effect as a denied one), 7 medium, 5 low. Second, of the fixes: 0 high, 5 medium, 5 low. Fixed in the rules, or recorded as conditions, limits or points to try in a test account. The fixes to the second review were not reviewed again |
| Checks | Every `make ci` target and `make parser-image` passed locally, in parallel parts. The infrastructure, secret, static-analysis and document checks were repeated after the last fixes; the application suites, which these fixes do not touch, ran before them. Not run: anything against AWS |

### Increment 1.7 I1, part 9 — SCP of the CI account: **Merged (2026-12-26; PR #75, merge `17924f3`)**

| Item | Result |
|---|---|
| Scope | `infrastructure/policies/scp`: an organisation rule that limits who fills and changes the registry, who changes five roles and the sign-in providers of the CI account, and where ECR may be used. `infrastructure/modules/org-guardrails` attaches it from the management account. Nothing is created in AWS |
| Decision | ADR-0015 amendment 4, approved 2026-12-26 with the plan. Attaching it needs a separate approval |
| Requirement | NFR-SEC-10 and gate #24 in part; threat TM-25 |
| **Open before it is attached** | The organisation and the CI account; whether `OrganizationAccountAccessRole` is the right name (Control Tower and invited accounts differ); the registry's regions; who may take the CI roles (condition in amendment 4) |
| Difference from the plan | One denial more, from the security review: nobody inside the account can take one of the five roles |
| Not built | The tenant-key guard's and other SCPs' attachment, the CI roles, the organisation, `live/` roots, the reviewed file for regions and accounts |
| Tests | `modules/org-guardrails`: 12 mocked runs (three environments, 9 refused inputs). Policy linter and render check with 14 self-tests, among them a table of who may use each of the 65 ECR actions, in a used and an unused region, and who may change or take the five roles. `iac_lint.py`: organisation resources anywhere else fail (25 self-tests in all). The evaluator behind the table is ours, not AWS's |
| Security review | `security-reviewer`, two reviews. First: 1 high (an administrator could have taken a protected role through another role, and the documents claimed more than the policy did), 2 medium, 5 low. Second, of the fixes: 0 high, 1 medium (no document named the ways left to take the roles), 3 low. Fixed in the policy or the documents. Who may take the roles stays a condition for their trust policies, and closing the account a limit that is not checked. The fixes to the second review were not reviewed again |
| Checks | Every `make ci` target and `make parser-image` passed locally, in parallel parts. The dependency scan stopped once, because a test beside it replaced a file it was reading, and passed when repeated alone. The suites that the review fixes did not touch ran before them. Not run: anything against AWS |

### Increment 1.7 I1, part 8 — Registry module: **Merged (2026-12-26; PR #74, merge `f617712`)**

| Item | Result |
|---|---|
| Scope | `infrastructure/modules/registry`: the image repositories in the CI account, applied once per region (home and copies), with `infrastructure/policies/ecr`. First repository: `psc-parser`. `packages.sha256` fixes what the parser image's package list must be, for ARM and x86. Nothing is created in AWS, pushed or signed |
| Decision | ADR-0015 amendment 3, approved 2026-12-26 with the plan |
| Requirement | NFR-SEC-10 and gate #24 in part; threat TM-25 |
| Difference from the plan | Replication names each repository instead of the prefix `psc-`, because AWS would create an unlisted one in the copy region itself, without our policy. It still matches names that begin the same |
| **Open before the first push** | The SCP of the CI account attached and tried (written since, see above), and one reviewed file for home region, copy regions and core accounts |
| Not built | The CI roles' trust policies, push, signing, verification, admission control, `live/` roots, other repositories |
| **Open before signing** | Cosign's signature format against the admission controller's; Fargate checks no signature, so the pipeline must; who pushes before Jenkins exists (amendment 3) |
| Tests | `modules/registry`: 18 mocked runs (home and copy in three environments, 11 refused inputs). Policy linter and render check with self-tests (9); new rules of `iac_lint.py` (24 self-tests in all): the registry module is closed, ECR resources anywhere else fail, and buckets, keys, queues, databases, user pools and repositories need `prevent_destroy`. Image check: 16 self-tests, among them a forged package database. The ARM hash matches the built image; the x86 one matched in CI |
| Security review | `security-reviewer`, two reviews. First: 0 high, 5 medium (the push rules could be bypassed by an administrator through replication, and the ADR denied it; two roots could contradict each other; the closed-module rule covered only its own folder; environments could differ unseen; alarm gaps), 8 low. Second, of the fixes: 0 high, 0 medium, 4 low. Fixed, except the SCP and the reviewed region file, which are open points before the first push. The fixes to the second review were not reviewed again |
| Checks | Every `make ci` target and `make parser-image` passed locally, in parallel parts: evidence collection 776 passed, 7 skipped (they need Linux), 211 tests in the parser image. Backend, frontend, AI service, packs, dependency scan, SBOM and the DLP library ran before the review fixes, which did not touch them. Not run: anything against AWS |

### 1.5c-2 preparation — The parser image: **Merged (2026-12-25; PR #73, merge `fda581d`)**

| Item | Result |
|---|---|
| Scope | `evidence-collection/parser-image`: the image of the isolated parser tasks, from 29 Alpine 3.25 packages, `pypdf` and ten of our modules, without a shell. In `parser.py` the audit hook now also refuses a second interpreter. Built, checked, tested and scanned by `make parser-image` and a CI job of its own. Not pushed, not signed, nothing on AWS |
| Decision | ADR-0010 amendment 14 and ADR-0015 amendment 2, approved 2026-12-25 with the plan |
| Requirement | FR-ING-03 (sandboxed parsing), gates #24 and #28 in part |
| Python | 3.14 in the image, 3.13 in the rest of the service. `pyproject.toml` stays at 3.13 although the plan said to allow both: the shared DLP library would have to follow, and the image does not use that field |
| Known weakness | CVE-2026-137992 (`libexpat` 2.11.0, no fix yet). Our parser refuses the DOCTYPE it needs. The scanner does not show Alpine's unfixed ones |
| **Open before any real file** | The way out in amendment 13 (AWS's image-layer bucket), unchanged |
| Not built | `registry` module (built since, see above), push and signature, `live/` roots, the launcher's deployment, the other services' images |
| Tests | On ARM here and on x86 in CI, in the image: 211 passed, 2 left out (they need the launcher or the DLP stage), under Docker's equivalents of the task's limits. 69 compiled files compared with their sources. Self-tests of the image check: 14. The scanner reported no weakness, and found those of an old `libexpat` put there on purpose. Launcher, real container and S3 emulator together: 4 tests, passed in CI on x86 |
| Security review | `security-reviewer`, two reviews. First: 0 high, 3 medium (the check trusted names instead of contents; compiled files were not compared; names with `..`), 11 low. Second, of the fixes: 0 high, 0 medium, 6 low. All fixed, except expected hashes kept outside the image: recorded in amendment 14, to settle before the image is signed. The fixes to the second review were not reviewed again |
| Checks | Every `make ci` target passed locally, in parallel parts: evidence collection 776 passed, 7 skipped (they need Linux). `test_matching_is_linear_on_adversarial_input` in `libs/psc-dlp` exceeded its time limit once while everything ran at once, and passed alone. Backend, frontend, AI service, packs, infrastructure modules, dependency scan and SBOM ran before the review fixes, which did not touch them. Not run: anything against AWS |

### Increment 1.7 I1, part 7 — Parser module: **Merged (2026-12-25; PR #72, merge `3312d83`)**

| Item | Result |
|---|---|
| Scope | `infrastructure/modules/parser`: a VPC of its own for the isolated parser tasks, with endpoints, DNS allowlist, cluster, task definition, and the launcher's and execution roles. `modules/network` loses the parser subnets and gains the ECS endpoint. `modules/s3-evidence` takes the parsers' endpoint for quarantine and intermediate, not for evidence. Nothing is created in AWS |
| Decision | ADR-0010 amendment 13, approved 2026-12-25 with the plan |
| Requirement | FR-ING-03 (sandboxed parsing). **Still open:** the isolation is not proven before the dev account (gate #28) |
| Policies | `infrastructure/policies/iam` (first roles in IaC) and `policies/endpoints`, checked by `parser_policy_lint.py` (exact statements) and `parser_render_check.py`, which also fixes the whole container definition |
| Launcher | Stops tasks older than 22 minutes, about once a minute (the plan said 17; review finding on differing clocks). A task without a writable directory now counts as a platform fault |
| **Open before any real file** | A taken-over task could give away its own file through AWS's image-layer bucket (amendment 13). Can only be closed once the dev account shows who signs those downloads |
| Not built | The image (built since, see above), `registry`, the `live/` roots and the launcher's deployment |
| Cost once applied | About 79 USD a month per cell for endpoints, plus the running tasks (amendment 13) |
| Tests | `modules/parser`: 29 mocked runs (21 refused inputs). Linter and render checks with their self-tests (9), new rules of `iac_lint.py` (the parser module is closed: every resource must be listed), the storage module's two new refused inputs, and tests for old tasks, a missing writable directory and an unusable certificate |
| Security review | `security-reviewer`, two reviews. First: 1 high (the open way out above; recorded, cannot be fixed without AWS), 3 medium (a wrong image would have failed every upload; checks that did not look at what the resources use; resource types the linter missed), 9 low. Second, of the fixes: 0 high, 3 medium (a DNS block limited to one query type and policies on the role itself would have passed; the way out is not named in gate #28), 8 low. Fixed or recorded, except gate #28, whose wording needs the product owner. The fixes to the second review were not reviewed again |
| Checks | Every `make ci` target passed locally, in parallel parts: backend 611 tests, evidence collection 775 (three more need Linux: they were skipped here and run in CI). Backend, frontend, AI service and dependency scan ran before the review fixes, which did not touch them. Not run: anything against AWS |

### 1.5c-2 preparation — The parser launcher: **Merged (2026-12-25; PR #71, merge `2689073`)**

| Item | Result |
|---|---|
| Decision | ADR-0010 amendment 12, approved 2026-12-25 with the plan |
| Requirement | FR-ING-03 (sandboxed parsing) and the parser output rules of FR-ING-09. **Still open: nothing has run on AWS**, and gate #28's isolation part needs the dev account |
| Built | `aws_parser.py` starts one task per file and judges its output; `parser_task.py` is the program in the task; the parse stage of `worker.py` starts on AWS settings |
| Roles | `psc-parser-launcher` is new. The scanner's role loses the intermediate bucket and the receiving end of the parse queue. The DLP stage and the scanner may only decrypt with the quarantine key |
| DLP stage | Does not start on AWS without a memory limit on its container (new) |
| Network rules | The launcher may reach Core and AWS endpoints. The parser subnets no longer reach Core |
| Not built | The parser image. Core's signed browser upload. (The `parser` module: see part 7) |
| Security review | `security-reviewer`, two reviews. First: 1 high (in four regions the links would have had an old signature that leaves out the create-only header), 4 medium, 6 low. Second, of the fixes: 0 high, 1 medium (too little memory at the DLP stage was recorded as a verdict on the content), 7 low. All fixed or recorded in the amendment. The last fixes were not reviewed again |
| Tests | `test_aws_parser.py` (the launcher against moto, every task a real process; the parser items of the malicious-file corpus; hostile tasks; ECS failures; the whole pipeline and the sweep), `test_parser_task.py`, `test_store_access.py` and `test_worker.py` for the new role |
| Checks | Every `make ci` target passed locally, in parallel parts: backend 611 tests, evidence collection 763, DLP engine 44. Three evidence tests need Linux and passed in a container there: the memory limit (two) and the protection of the links. The backend, SDK, pack and frontend checks ran before the review fixes, which did not touch them. Not run: anything against AWS |

### 1.5c-2 preparation — S3 and SQS adapters: **Merged (2026-12-25; PR #70, merge `3279d9e`)**

| Item | Result |
|---|---|
| Decision | ADR-0010 amendment 11, approved 2026-12-25 with the plan |
| Requirement | FR-ING-09 and the pipeline's storage and queue rules. **Still open: nothing has run on AWS** |
| Built | `aws_s3.py`, `aws_sqs.py` and `worker.py` in the evidence service: the scan and DLP stages and the sweeper run against S3 and SQS |
| Not built | The launcher of the isolated parser tasks (the parse stage refuses to start), Core's signed browser upload, images, scheduled jobs and roles |
| Interim | The tenants' key ARNs come from a mounted file until tenant provisioning supplies them |
| New packages | `botocore` 1.45.8 at run time; `moto` 5.2.7, `flask` and `flask-cors` for tests only |
| Scan gate | `ci-cd/trivy.yaml` skips three files of the installed `moto` package: two published test keys and a made-up id |
| Found by the tests | A download that breaks off was taken as complete, and checks ending in `$` accepted a line break after a hash or object key. Both fixed |
| Security review | `security-reviewer`, two reviews. First: 0 critical, 0 high, 4 medium, 8 low. Second, of the fixes: 1 high (a Core that refuses the worker's certificate drained the queue and deleted originals), 3 medium, 2 low. All fixed or recorded in the amendment. Third, of those fixes: 0 critical, 0 high, 2 medium, 3 low; fixed or recorded, and these last small fixes were not reviewed again |
| Tests | `test_aws_s3.py` (the same rules for the local and the S3 store, what is sent, error answers), `test_aws_sqs.py` (messages, crashes, the whole pipeline and the sweep on the emulator), `test_worker.py` (settings, real worker processes) |
| Checks | Every `make ci` target passed locally, in parallel parts: backend 611 tests, evidence collection 626. After the last small fixes these ran again: evidence collection, the end-to-end test against Core, licences, documents, secrets, SAST, SCA, OCR and infrastructure checks. Not run: anything against AWS |

### 1.5c-2 preparation — The sweep for stuck uploads: **Merged (2026-12-25; PR #69, merge `c6c3b42`)**

| Item | Result |
|---|---|
| Decision | ADR-0010 amendment 10, approved 2026-12-25 with the plan |
| Requirement | FR-ING-09 (originals and parser output gone within 24 hours). **Still open: the sweep does not run on AWS yet** |
| Core | V25: uploads without an outcome fail after 12 hours; finished uploads are handed out for deletion after 13 hours until it is confirmed. The migration only adds objects. Metrics for alarm D-13 (not exported, G-05) |
| Evidence service | `sweep.py`: deletes the original and all 16 possible parser outputs, then reports. Parser output is named `parsed-01` to `parsed-16`. The start-up clean-up by age is gone |
| Access | Fourth pipeline identity `sweeper` with two operations in Core. AWS role `psc-sweeper` may only delete, and only in the quarantine and intermediate buckets (fixed in the linter). The intermediate bucket refuses other names |
| Needed before it runs on AWS | The S3 adapter (since built, see above), a scheduled job, the certificate and role, and a decision on who picks the parser's output name (`infrastructure/policies/s3/README.md`) |
| Security review | `security-reviewer`: 0 critical, 0 high, 3 medium, 7 low, 5 info. Medium, all fixed: uploads that always fail could block others; no policy enforced the output names; this entry was missing. Low: fixed or recorded in the amendment. The fixes were not reviewed again |
| Tests | `UploadSweepTest`, `UploadExpiryTest`, `test_sweep.py` (a message lost at each stage ends in a failed upload and empty stores), the sweeper with only its bucket rights, and the real Python sweeper against Core over mutual TLS |
| Checks | Every `make ci` target passed locally, in parallel parts: backend 611 tests, evidence collection 464. Not run: anything against AWS |

### 1.5c-2 preparation — Repeated messages: **Merged (2026-12-25; PR #68, merge `a6804a8`)**

| Item | Result |
|---|---|
| Decision | ADR-0010 amendment 9, approved 2026-12-25 with the plan |
| Fixed | A late repeat of a message raised an operator alert, could fail an upload that was doing fine, and a second DLP run counted as a contradiction |
| Change | Core answers a matching late report as a no-op; new refusals `STAGE_PASSED` and `ALREADY_ACCEPTED`; `failed` counts only from the stage whose turn it is, with `handover` for a next message that cannot be sent. The stages drop repeats quietly and alert on contradictions; the exceptions are in the amendment's residuals. No migration |
| Still open | Two runs of one stage at the same time: if one fails, the upload fails (amendment 9, residuals). The queue code and replaying dead letters (the sweep is done, entry above) |
| Tests | One table of 26 reports at 9 upload stages runs against Core (`PipelineRepeatsTest`) and the in-memory Core (`test_intake_cases.py`). Pipeline tests repeat every message at every later point, to the same and to another worker. On the old code, 20 of the pipeline tests as first written and 106 of the 234 table cases fail (some of these only because the old code has no `handover` parameter) |
| Security review | `security-reviewer`, twice. First: 0 critical, 0 high, 1 medium (a changed file found by a repeat was dropped without an alert; fixed), 6 low. Second, on those fixes: 2 medium, 3 low. Fixed: an upload could wait unnoticed when the answer to a stage's last report was lost. Recorded, not changed: after an outcome Core answers contradictions with `UPLOAD_TERMINAL`, so they are audited but alert nobody (amendment 9, residuals). Low findings fixed or recorded. The last fixes were not reviewed again |
| Checks | Every `make ci` target passed locally on the final code, in parallel parts: backend 597 tests (one of them end to end with the real Python stages), evidence collection 444. GitHub CI passed before the merge. Not run: anything against AWS or real SQS |

### Increment 1.7 I1, part 6 — Queue module: **Merged (2026-12-25; PR #67, merge `8027e70`)**

| Item | Result |
|---|---|
| Scope | `infrastructure/modules/sqs`: the scan, parse and DLP queues, each with a dead-letter queue, and the quarantine bucket's event notification. `modules/network` outputs the SQS endpoint id. Nothing is created in AWS |
| Queue policies | `infrastructure/policies/sqs`, checked by `sqs_policy_lint.py` (exact statements, AWS quotas) and `sqs_render_check.py`. One sender and one receiver per queue; everyone else is denied. Nobody can read or replay dead letters yet |
| Approved with the plan | ADR-0010 amendment 8: standard queues instead of FIFO, because S3 cannot send to a FIFO queue; no signed messages |
| Needed before the pipeline runs on AWS | The queue code in the evidence service; Core telling a repeated message from a wrong order (done, entry above); the 24-hour sweep (built, entry above; not running on AWS); an approved way to replay dead letters (ALARMS G-01) |
| Tests | 16 mocked runs (13 refused inputs), 11 linter and render tests, 6 rendered policies match the templates |
| Security review | `security-reviewer`: 0 critical, 0 high, 2 medium, 8 low. Medium: a queue existed for a moment without its policy (fixed: the policy is set when the queue is created); AWS may refuse some of the denied actions (first item of the dev-account checklist). Low: fixed or documented. New finding: S3's events hold the uploader's IP address, so the plan's statement that messages hold only ids, keys and hashes was wrong for the scan queue. The fixes were not reviewed again |
| Checks | Every `make ci` target ran locally, in parallel parts, and passed (backend 595 tests), except the format check of `ci-cd/scripts`, which found two errors. After fixing them and the review findings, the script, infrastructure, document, secret and code scans passed again. Not run: GitHub CI, anything against AWS |

### 1.5c-2 preparation — The DLP stage no longer reads the original; the parser reports which one it read: **Merged (2026-12-25; PR #66, merge `a3425ac`)**

| Item | Result |
|---|---|
| Decision | ADR-0010 amendments 6 and 7, approved 2026-12-25 |
| Change | The DLP stage reports the scanner's hash from the message instead of hashing the quarantined original again. Core compares it with the recorded hash, as before. **Amendment 7:** `parsed` also carries the hash of the original the parser read, and Core refuses another one than the scanned original. No migration |
| Given up | An original swapped or deleted after the parse no longer fails the upload. It cannot change the evidence |
| Still open | Forged queue messages can make uploads fail or leave an original behind. Queue policies now restrict who sends and receives (entry above; TM-65). Someone who can overwrite the quarantined file could replace it before the scan (wrong uploader in the provenance) or change its content type (ADR-0010 amendment 7, residuals) |
| Also fixed | A repeated `accepted` report wrote the evidence object again, which the bucket policy refuses. Now only the report is repeated. A lock conflict in Core (`CONCURRENT_UPDATE`) was taken as a final refusal although the contract says to retry, and could delete an evidence object that Core then recorded; it is retried now, and after an unanswered report nothing is deleted before Core has recorded the failure. A first write that worked but reported an error no longer blocks the retry |
| Tests | `test_store_access.py` runs each stage with only the object actions of the reviewed S3 manifest, on success and failure paths; it fails on the old code. The old test for a swap before DLP now checks that the swapped bytes never reach the evidence. New: a forged original hash is refused by Core, on acceptance and on rejection; a message without a hash fails. The attack from the review (original replaced after the scan, forged parse message) is refused by Core at `parsed`, in Python and Java |
| Security review | `security-reviewer`: amendment 6: 1 medium (unscanned content through forged messages; closed by amendment 7), 1 low-medium (an original can be left behind; recorded), 3 low, fixed, and 1 note on the test double's check order, not changed. Amendment 7: no way found to get unscanned content accepted; 1 medium (the deleted evidence object above, older code), fixed; 4 low, fixed, except the content type, which is recorded as a residual. These last fixes were not reviewed again |
| Checks | Every `make ci` target passed locally, in parallel parts. The backend suite (595 tests, one of them end to end with the real Python stages) broke off once, because a second local test run deleted its result files; run again alone, it passed. The evidence collection suite (181 tests) and the document, infrastructure, secret and code scans passed again after the last fixes. Not run: GitHub CI, anything against AWS |

### Increment 1.7 I1, part 5 — Evidence storage module: **Merged (2026-12-25; PR #65, merge `7c850da`)**

| Item | Result |
|---|---|
| Scope | `infrastructure/modules/s3-evidence`: the quarantine, intermediate and evidence buckets of ADR-0010. Nothing is created in AWS |
| Bucket policies | `infrastructure/policies/s3`, checked by `s3_policy_lint.py` (exact Deny statements, fixed holders of the most sensitive rights, matching key rights) and `s3_render_check.py`. Everyone but the named pipeline roles is refused; object requests come only through the cell's S3 endpoints, except browser uploads |
| Approved with the plan | ADR-0010 amendment 5: S3 lifecycle rules cannot delete within 24 hours, so the pipeline and a sweep do it. The sweep is built since (entry above) but does not run on AWS, so FR-ING-09 is still open for stuck uploads |
| DLP read of the original | Found here, fixed in the entry above (ADR-0010 amendment 6) |
| Open decisions | How evidence reaches the DR region (ADR-0024 rev 4), before gate 22; browser POST or signed PUT if S3 cannot refuse overwrites for POST; who restores deleted evidence, and whether the DLP stage keeps its delete right |
| `iac-check` | Checks the modules side by side. Tried with a stub that fails: each failure is reported and the exit code is 1 |
| Tests | 20 mocked runs (18 refused inputs), 17 linter and render tests, 3 rendered policies match the templates |
| Security review | `security-reviewer`: 0 critical, 1 high, 3 medium, 7 low. High: the DLP stage's code read the original, which the policy refuses; fixed in the entry above. Fixed or documented: quarantine reads and deletes limited to the cell's endpoints (M1), limits of delete and restore written down and alarm C-12 specified (M2), pipeline and IaC roles added to C-06 (M3), all low points. The second review found 3 low points of wording, all fixed; nothing else new |
| Checks | The `make ci` targets ran locally, in parallel parts, except the format check of `ci-cd/scripts`, which the local runner left out; the first GitHub CI run failed on it, and it is fixed: backend 594 tests, AI service 482, evidence collection 163. The machine was overloaded: one malicious-file test and one diagram timed out and passed when repeated. Infrastructure and document checks ran again after the review fixes. Not run: GitHub CI, anything against AWS |

### Increment 1.7 I1, part 4 — Tokens and packs signed with P-256 (D-23): **Merged (2026-12-24; PR #64, merge `7bd8e0e`)**

| Item | Result |
|---|---|
| Decision | D-23, ADR-0018 amendment 3 and ADR-0033 amendment 4; plan approved 2026-12-24. No transition period: Ed25519 is refused for both |
| Shared class | `com.psc.pack.crypto.P256` in the pack SDK: ES256, always 64 bytes. It refuses other curves and points off the curve when a key is loaded, because the JDK does not |
| Tokens | Core signs and accepts `ES256` only. The AI service accepts `ES256` and P-256 keys only |
| Packs | The `.sig` file names `ES256`. No database migration. **A development database with installed packs must be recreated or given new pack versions** |
| Test gap closed | The end-to-end tests never gave the AI service Core's public key, so it did not check Core's signature there. Now it does, and a test shows that it refuses a token under another key |
| Refusals made clear | Core outside local/test does not start with an unusable pack trust file (before, every pack request failed). The AI service stops with a clear message for a wrong key file |
| Secret scan | Gitleaks rules for P-256 private keys. `make secrets` first tests the rules with generated keys. JWK files are not covered |
| Security review | `security-reviewer`: 0 critical, 0 high, 1 medium (this file was out of date), 7 low; all fixed. The second review of the fixes found 1 medium point, that revoking the only trusted pack key would have stopped Core, and 1 low point in ADR-0033. Both are fixed; those two fixes were not reviewed again |
| Checks | Every `make ci` target ran locally on the final code, in parallel parts, and passed: backend 594 tests, pack SDK 50, AI service 482, 0 failures. `psc-pack-sign` tried by hand with a synthetic pack: the signature verifies, a changed bundle does not. GitHub CI passed. Not run: anything against AWS KMS |
| Not done | A signer that calls KMS and converts its DER signatures (needs the AWS account); the restore approvers' keys stay Ed25519 (ADR-0017, open decision) |

### Increment 1.7 I1, part 3 — Key decisions applied (D-23): **Merged (2026-12-24; PR #63, merge `991b93a`)**

| Item | Result |
|---|---|
| Decision | D-23, approved 2026-12-24: P-256 for every signing key, rotation status readable by their admin, a `kms` root of its own, shared image and pack signing keys. Nothing is created in AWS |
| Policy data | `kms:GetKeyRotationStatus` added for the admin of the 7 signing keys, in the template and the manifest. The linter fixes `ECDSA_SHA_256`, so the manifest cannot choose another algorithm |
| `modules/kms` | The CI and pack-signing accounts accept only `cell = "shared"`; core and testing refuse it |
| Tests | 26 mocked runs (19 refused inputs), 3 new linter tests, 10 rendered policies in 4 accounts match the templates |
| Found | AWS Config, named in D-23, can probably not read keys whose policy names neither it nor the account root. Alarm C-11 (CloudTrail) is specified instead; whether Config also gets read access is open (`infrastructure/README.md` §5) |
| Security review | `security-reviewer`: 0 critical, 0 high, 5 medium, 9 low, and 4 older points. Fixed: alarm C-11's scope, events and regions (M1, M2, L8), D-23's wording (M3), missing details in both ADR amendments (M4, L4, L5), DR roots and runbook (M5), contradictions in the README (L3, L6, L9), signing roles added to C-06 (P1), `kms:Sign` refused on other key classes (P3). Recorded as open in `infrastructure/README.md` §5: approvers' keys, environments and home region of the shared keys, signing after a region loss, who may act as key admin (P2). L7 accepted: that rule is a test, not a linter rule. The fixes were not reviewed again |
| Checks | Every `make ci` target ran locally, in parallel parts. All passed except `sca`, which passes since D-24 (next row). Backend 589 tests, 0 failures. After the review fixes, `infra-check`, `iac-check`, `docs-check`, `secrets` and `sast` ran again and passed |
| `orjson` (D-24) | Not caused by this change. `orjson` 3.13.0, a dependency of `langgraph-sdk` and `langsmith` in the AI service, has CVE-2026-120506 (critical), CVE-2026-111182 and CVE-2026-111186 (high), published 2026-12-08 and 2026-12-10, and no fixed release (checked 2026-12-24). The product owner approved an exception until **2027-01-23**. The AI service now replaces `orjson.dumps` and `loads` with functions that refuse, before LangChain loads; its whole test suite passes that way. The exception was tried with an expired date, another version, another path and a missing entry: the scan failed each time. `scan_exceptions_lint.py` (in `infra-check`) refuses any exception that is not approved, narrow and limited to 30 days. The block does not cover mypy, a development tool. `security-reviewer`: 5 low, all fixed, not reviewed again. **To do:** when a fixed release appears, update the lock file and remove the exception and the block |
| Not done here | Moving OBO tokens and packs to P-256: done in part 4, above |

### Increment 1.7 I1, part 2 — The cell's key module: **Merged (2026-12-22; PR #62, merge `f444e51`)**

| Item | Result |
|---|---|
| Decision | Second half of the I1 plan approved 2026-12-22. Code and mocked tests only; nothing is created in AWS |
| `modules/kms` | Creates the service and signing keys the manifest places in one account, with the reviewed policies. Never tenant keys. Service keys rotate yearly. Signing keys are P-256 and rotate by generation behind an alias, which cannot move to a generation not listed as published. Keys listed as disabled stay disabled on every apply. 30-day deletion window, `prevent_destroy`, AWS's lockout check on. Refuses credentials of another account or region |
| Rendered policies | `ci-cd/scripts/kms_render_check.py` renders all 10 policies in 4 accounts with the module's own code, compares them with the reviewed templates and applies the key rules. This closes part of the gap that the linter saw templates only |
| Tests | 22 mocked runs (15 refused inputs) and 9 self-tests of the render check |
| Security review | `security-reviewer`: 0 critical, 1 high, 5 medium, 8 low. Fixed: a key disabled by an admin would have been enabled by the next apply (H1), premature alias switch (M3), rotation tests that did not test the alias target (M5), and the low items in the module, tests and script. Recorded for decision: M1, M2 and M4, below. The re-review confirmed the fixes and found nothing that blocks merging; its 3 low points were fixed afterwards and not reviewed again |
| To decide before the first apply | Decided 2026-12-24 (D-23), except how Config reads the keys. (`infrastructure/README.md` §5) Signing algorithm for OBO tokens and packs (K-06); `kms:GetKeyRotationStatus` for the admin of signing keys, a change to reviewed policy data; who applies and who may read the keys; per-cell or shared image and pack signing keys |

### Increment 1.7 I1 — OpenTofu toolchain and the network module: **Merged (2026-12-22; PR #61, merge `35374b0`)**

| Item | Result |
|---|---|
| Decision | Plan approved 2026-12-22. Code and mocked tests only: no AWS credentials, account ids, plans or changes. The key module follows as part 2 |
| Toolchain | OpenTofu 1.13.12, checksum-pinned in CI. AWS provider 6.75.0, pinned exactly with a committed lock file. `make iac-check`, part of `make ci`, runs with an empty environment |
| `modules/network` | A VPC in three zones with six subnet groups: ALB, app, parser, endpoint, business database, checkpoint database. No NAT, and an internet route for the ALB subnets only. Interface endpoints with a required policy each; Bedrock and S3 have security groups of their own, and nothing is admitted to Bedrock yet. Refuses a region outside the approved geography or different from the provider's own, non-private ranges, overlapping or stray subnets, and endpoint policies that allow everything |
| Rules | `ci-cd/scripts/iac_lint.py`: no known OpenTofu-only features, provisioners, providers other than AWS, remote module sources, providers or backends in modules, secrets in state, literal accounts or regions, inline policies, or unpinned versions. Every route, gateway, endpoint and security group rule in a module must be on a reviewed list, and none may be written inline |
| Tests | 27 mocked runs, 23 of them inputs that must be refused, and 18 linter self-tests. One test ties the module's outputs to the CIDR placeholders in `infrastructure/k8s` |
| Security review | `security-reviewer`: 0 critical, 0 high, 7 medium, 11 low. Fixed: the provider's real region is compared with the cell's (M1), allow-all policies refused (M2), EKS auth, EC2 and load balancing endpoints added (M4), the linter's string and heredoc handling (M5), code that runs or is downloaded (M6), test claims and wiring (M7), and the low items. Recorded as open: the parser's S3 endpoint (M3). A re-review confirmed these and found 1 medium (rules written inline passed the linter) and 5 low, all fixed. That last set was not re-reviewed |
| Not proven | Anything AWS decides at run time (`infrastructure/README.md` §5). Endpoint policies are not written yet, so no root can use the module |

### Decisions D-21 (Europe first) and D-22 (OpenTofu): **Merged (2026-12-22; PR #59, merge `400a7ff`)**

The product owner answered two of the brief's six decisions on 2026-12-22. Documentation only.

- **D-21, launch geography (B-03):** customers are expected in India, the Middle East, the USA and Europe. The first cell is in Europe. ADR-0024 rev 3 records what each other geography needs, and proposes Frankfurt, Ireland and Stockholm; the exact regions are not decided.
- **D-22, IaC tool (ADR-0014):** OpenTofu, an approved deviation from P03-S11. K-03 is settled and RK-16 closed. The CLI is allowed for `fmt` and `validate`, extended with I1 to backend-less `init` and mocked tests.
- **Still blocking the cell:** the exact regions, the AWS account and budget, and the database engine (HLD-O7).
- **Now unblocked:** writing and validating the cell's IaC locally, with regions and account ids as variables.
- **Not changed:** CLAUDE.md §3 and the master requirements still name Terraform. CLAUDE.md needs the product owner's edit or go-ahead; the requirements baseline is not edited (D-22 records the deviation).

### Phase 1 decision brief: **Merged (2026-12-22; PR #58, merge `b74da5b`)**

`planning/PHASE1_DECISION_BRIEF.md` sets out options and a recommendation for the six decisions that block the Phase 1 exit: launch region, Terraform or OpenTofu, AWS dev account, database engine, independent verifiers and the unbuilt scope. Documentation only; nothing in it was decided when it was merged (see D-21 and D-22 above).

- **Region (B-03) and D-19 interact:** D-19 needs three regions in one geography. India has two, so choosing it needs an ADR-0017 amendment.
- **Claude models by geography** (AWS page read 2026-12-22): Opus 5.5 and Sonnet 5.5 have EU and US profiles but no India one; Opus 5.6 has a US profile only.
- **Retrieval can start before ADR-0006:** locally, with a fake embedding model, as 1.6b did for the language model.

### Phase 1 exit review O-05 — Machine-readable reports for gates 1, 3, 18 and 19: **Merged (2026-12-22; PR #55, merge `0b65256`)**

| Item | Result |
|---|---|
| Decision | Plan approved 2026-12-22 (user's choice of next step). Tests, build and CI only; no production code; gate criteria unchanged |
| Recorder | `@ReleaseGate(n)` (test classes or methods) and `GateReportListener`, a JUnit Platform listener registered through `META-INF/services`. It writes `backend/build/gate-reports/gate-<n>.json`:<ul><li>outcome counts and the test names (never assertion messages);</li><li>`selection`: full, or filtered when Gradle ran with `--tests`, passed in by the build as a system property;</li><li>`passed` only when something ran and nothing failed or aborted.</li></ul>`junit-platform-launcher` moves from test runtime to test compile (same locked version; lockfile updated) |
| Annotated | <ul><li>Gate 1: the database, API, schema-guard, tenant-JDBC, identity-database and review/migration isolation suites, and the evidence-table isolation test.</li><li>Gate 3: the permission matrix, authz contract, session, login-throttle, membership, step-up and admin-listener suites.</li><li>Gate 19: the approved-migration test.</li><li>Gate 20: the preservation suite and the lifecycle immutability test.</li></ul> |
| Gate 18 | `make packs` keeps each pack's `psc-pack compat` output in `build/gate-reports/gate-18/`. `ci-cd/scripts/gate18_report.py` (stdlib, `python3 -I`) writes `build/gate-reports/gate-18.json`: per pack its status and issue codes, never messages, and `passed`. Tested by `ci-cd/scripts/tests/test_gate18_report.py` (3, run by `make infra-check`) |
| CI | The `ci-reports` artifact also uploads the gate reports and every existing `*-report.json`. They were checked first: they hold category names and counts only, no values |
| Docs | RELEASE_GATES rows 1, 3, 18 and 19 (evidence columns), PHASE1_EXIT_REVIEW (O-05 closed), TEST_STRATEGY |

**Commands run and results:** `./gradlew test` in `backend` → exit 0, and every gate report says full and passed:

| Gate | Tests passed |
|---|---|
| 1 | 50 |
| 3 | 92 |
| 19 | 1 |
| 20 | 2 |

`python3 -I ci-cd/scripts/tests/test_gate18_report.py` → 3 OK.

`make ci` → exit 0, "all gates passed": backend 589 tests, 0 failures; gate reports 1 (50), 3 (92), 19 (1) and 20 (2) full and passed; gate 18 with 2 packs, passed; Python 476 + 43 + 163; Gitleaks no leaks; Mermaid 42/42. One earlier run failed at lint because `ruff format` wanted the new Python test reformatted; it was reformatted.

Negative check, then removed: a temporary `@ReleaseGate(99)` class with one failing and one passing test, run with `--tests`. The report said filtered, not passed, with failed 1 and passed 1, and did not contain the assertion message.

### Release gate 7, first half — Evidence provenance completeness check (V24): **Merged (2026-12-22; PR #53, merge `7059ac7`)**

| Item | Result |
|---|---|
| Decision | Plan approved 2026-12-21 (user's choice of next step: close the provenance half of the exit review's O-03). The check must run against a real database, not only in tests. After the first security review, the user chose dedicated roles (2026-12-21) over amending ADR-0017, so the audit verifier is unchanged |
| Data (V24) | <ul><li>`psc_provenance_reader` (NOLOGIN) owns `evidence_provenance_facts`. It holds column-level SELECT on evidence version, upload and mapping metadata (no object keys or file names) under SELECT-only RLS policies of its own.</li><li>`psc_provenance_verifier` (LOGIN) may only execute that function.</li><li>`psc_owner` is the reader's only member, `WITH INHERIT FALSE, SET TRUE`, so it can hand over the function without inheriting the reader's policies. V24 refuses to run if the roles are not like this.</li><li>The function returns identifiers, metadata columns, the upload's pipeline columns, a mapping count and an allow-listed provenance copy. A wrong-typed value is replaced by `malformed:<type>`. Pagination is on the primary key, at most 1000 rows a call.</li></ul> |
| Core | <ul><li>`ProvenanceCheck`: the required fields of `evidence-record.schema.json` (pinned by a test) and the pipeline facts against the version's and the upload's columns, reported as low-cardinality codes:<ul><li>missing, malformed, hash and column mismatches;</li><li>pipeline missing, invalid or mismatched (DLP outcome must be clean or redacted; original hash equals the received hash);</li><li>transformations (with date-times), collector and principal, mappings.</li></ul></li><li>`ProvenanceVerifierMain`: `make provenance-verify` / `./gradlew provenanceVerify`, as `psc_provenance_verifier`, in one read-only snapshot bounded to 10 min. The report holds counts per code and failing (tenant, version) ids only. Exit 0 = complete, 1 = incomplete, 2 = error (also for any unexpected failure).</li></ul> |
| Tests | <ul><li>`ProvenanceCompletenessGateTest`: clean and redacted evidence; every version in the database checked and complete; a version with its hash and transformations removed, then with wrong JSON types, is named with its codes, and no value appears in the report; `psc_owner` reads no evidence row with no tenant bound (rows present); `psc_app`, `psc_events` and `psc_audit_verifier` cannot run the function; the verifier cannot read the tables or become the reader. Report: `backend/build/provenance-completeness-report.json`.</li><li>`ProvenanceCheckTest` (5).</li><li>`SchemaGuardTest`: owner, result shape, allow-list, roles, exact column grants, policies, no inheritance; the definer lock-down test allows only this function's reader owner.</li></ul> |
| Security review | `security-reviewer`, two rounds.<ul><li>Round 1: 1 high, giving `psc_audit_verifier` a definer contradicted ADR-0017. Fixed with dedicated roles, as the user chose.</li><li>Round 1 also found the session-switch-gated owner policies were not a boundary (removed), pagination without an index, wrong types passing, a deny-list filter and unexpected exits. All fixed.</li><li>Round 2: the earlier seven confirmed resolved. Fixed:<ul><li>N1: production role contract in `infrastructure/README.md`; V24 fails closed.</li><li>N2: the wrong executor assertion.</li><li>N3: the owner read check now runs where rows exist.</li><li>N4: the database's type markers tested.</li><li>N5: Javadoc.</li><li>N6: transaction bound to 10 min.</li><li>N7: principal recorded in both places or neither.</li></ul></li></ul>Round 2's fixes were not re-reviewed |
| Docs | RELEASE_GATES row 7 (evidence column), PHASE1_EXIT_REVIEW (gate 7 first half met; O-03 narrowed), DATA_MODEL roles, THREAT_MODEL TM-64, `infrastructure/README.md` (`db_session_limits` and the role contract), TEST_STRATEGY |

**Commands run and results:** `./gradlew test --tests 'com.psc.core.evidence.*' --tests 'com.psc.core.tenancy.SchemaGuardTest' --tests 'com.psc.core.ModuleBoundaryTest'` passed after the round 2 fixes. `make ci` → exit 0, "all gates passed": backend 587 tests, 0 failures. The verifier checked all 39 evidence versions the full suite created and found them complete. Python 476 + 43 + 163; Gitleaks no leaks; Mermaid 42/42. One earlier run failed at lint: Checkstyle forbids printing to stdout; fixed by printing through the passed stream, as `AuditVerifierMain` does.

**Not run:** `make provenance-verify` against a local Compose database (none running here; the gate test runs the same command against the test database). **Local databases:** one created before V24 needs the two roles from `00-roles.sql` (or a new volume) before Core migrates. **Not done:** the 30-day Merkle verifier run (ADR-0017 increment B, AWS).

### Release gate 20 — Historical assessment preservation across pack, rule and runtime updates: **Merged (2026-12-21; PR #51, merge `8593b8d`)**

| Item | Result |
|---|---|
| Decision | Plan approved 2026-12-21 (user's choice of next step): close the Phase 1 exit review's O-04. Tests only; no production code changed |
| Suite | `assessment/HistoricalPreservationGateTest`. A synthetic SDS-1 assessment is completed (`AssessmentWorld.completeSds1`). Its version 1 is snapshotted: the `/versions/1` document, the current-version views while it is current, and the rows of `assessment_version`, `assessment_pack`, `requirement_status`, `status_proposal`, `requirement_status_history`, `lifecycle_history`, `scope_decision`, the cited rule evaluations, the pinned pack version and its rule versions. The snapshot is compared after each of five updates:<ul><li>U1: a new pack version with a changed rule expression, changed catalogue text and an added requirement;</li><li>U2: an advisory on the pinned version;</li><li>U3: its withdrawal;</li><li>U4: a further rules runtime registered;</li><li>U5: an approved migration creating version 2.</li></ul>No difference was found. A negative control changes one history row in a rolled-back transaction, and the comparison detects it. Report: `backend/build/historical-preservation-report.json` |
| Findings | The version view's `packs[].advisory` turns true when an advisory is raised: it is a live notice about the pinned pack (FR-PACK-10), not a change to the recorded version. It is excluded from the digest and asserted separately. The SDS-1 path records no rule evaluations, because Core evaluates sufficiency rules only for an evidence-backed claim, so the evaluation set is compared but empty. U4 registers a runtime row; no second runtime is shipped (`RulesRuntime.CURRENT`) |
| Negative check | With the application's guard on superseding a closed version removed (`AssessmentStore.supersede` without `immutable_at IS NULL`), the suite fails: the database's closed-version trigger refuses the migration with `VERSION_IMMUTABLE`. Reverted |
| Docs | RELEASE_GATES row 20 (evidence column), TEST_STRATEGY, PHASE1_EXIT_REVIEW (gate 20 met; O-04 closed) |
| Deviation from the plan | `AssessmentLifecycleTest` was not rewritten to use the new helper: it asserts at every step, which a shared helper would drop. The helper follows the same path |

**Commands run and results:** `./gradlew test --tests 'com.psc.core.assessment.*'` → passed: `AssessmentLifecycleTest` 7, `HistoricalPreservationGateTest` 1, `ReviewMigrationIsolationTest` 8, `SecurityReviewFixesTest` 11. The report says 0 changed versions, 45 rows and 4 API documents compared, negative control detected. `make ci` → exit 0, "all gates passed": backend 579 tests, 0 failures; Python 476 + 43 + 163; Gitleaks no leaks; Mermaid 42/42.

### Phase 1 exit review: **Merged (2026-12-21; PR #49, merge `b27597e`)**

The user chose this as the next step (2026-12-21). `review/PHASE1_EXIT_REVIEW.md` checks every Phase 1 exit gate (RELEASE_GATES §3) and the ROADMAP Phase 1 scope against the evidence in the repository. Documentation only.

**Verdict: Phase 1 cannot exit yet.**
- **Met (automated, synthetic):** gates 1 (API, database, local queue and checkpoints), 2, 3 (automated part), 15, 16, 17, 18, 19, 21 (local part) and 28 (local part), and the sample pack.
- **Partly met:**
  - gate 7: no provenance-completeness report, and no 30-day verifier run with S3 anchors;
  - gate 20: no test across a pack, rule or runtime update (closed 2026-12-21, entry above);
  - gate 24: no image signing or admission.
- **Blocked:** gate 22 (drill) and the regional cell, on B-03, ADR-0014 and the AWS account.
- **Independent verifier not engaged:** gates 1, 2, 3, 15, 16 and 22.
- **Not built in Phase 1 scope:** retrieval, the metering model, the metrics exporter and the cell.

The review also rolls up the carried debt and lists five document conflicts (K-01 to K-05) and the owner decisions. `make ci` → exit 0 (details in the review, §5).

### ADR-0002 local implementation, follow-up — Event backlog metrics (V23): **Merged (2026-12-21; PR #47, merge `b59e68d`)**

| Item | Result |
|---|---|
| Decision | Plan approved 2026-12-21 (user's choice of next step): the open item from the V22 review, no signal for a stalled relay or consumer. |
| Data (V23) | `event_backlog()`: a read-only, cross-tenant definer executable by `psc_events` only. It returns aggregates without identifiers: the unrelayed outbox; per queue, the ready messages of active tenants (aged from `visible_at`; leased, backed-off and inactive-tenant messages excluded); per queue, the dead messages. |
| Core | `EventBacklogMetrics` on the event scheduler (`psc.events.metrics-interval`, default 30 s; 24 h in tests). Gauges: `psc.events.outbox.unrelayed` and `.oldest_age`; `psc.events.queue.ready`, `.ready_oldest_age`, `.dead` and `.dead_oldest_age` tagged `queue` (at most 32 queues); heartbeat `psc.events.backlog.last_success`. A failed read keeps the values and does not move the heartbeat; an emptied queue reads 0. |
| Guards and tests | `SchemaGuardTest`: `event_backlog` is in the psc_events-only pin and among the definers allowed to read the event tables, with no write statement in its body. `EventQueueDefinerTest`: the aggregates, the exclusions and the `psc_app` refusal. `EventBacklogMetricsTest`: gauges in the application registry, heartbeat, zero after the queue empties. `SchedulerSeparationTest`: the refresh is routed to the event scheduler. |
| Docs | `operations/ALARMS.md`: D-08 revised (local signal; Partly), new D-11 (relay lag and heartbeat) and D-12 (consumer lag), G-05 extended. ADR-0002 note, DATA_MODEL, LLD §13, THREAT_MODEL TM-63 (detection; rating unchanged). |
| Security review | `security-reviewer`: no critical or high. Fixed:<ul><li>**M1:** the new alarms clashed with the existing D-09 and D-10 (audit restore, snapshot deletion); renumbered D-11 and D-12.</li><li>**L2:** the backlog read runs under a 5 s transaction-local statement limit, so a large backlog cannot hold an event-scheduler thread.</li><li>**L3:** the local D-08 condition is an increase in the dead count, not the oldest dead age, which would stay firing for the 90-day retention.</li><li>**L4:** the heartbeat is NaN until the first read; D-11's heartbeat condition restated.</li><li>**L5:** TM-63 says the gauges detect stalls only, not a mark without an enqueue.</li><li>**L6:** unit tests for a failed read and the queue limit (`EventBacklogMetricsUnitTest`).</li><li>**L7:** the definer's result columns, volatility and search path pinned (`SchemaGuardTest`).</li><li>**I2:** each count and age are replaced together.</li></ul>Not applied: I1 (a non-paging count of inactive tenants' held messages) and I3 (an end-to-end age from `enqueued_at`; ready age restarts at each receive), both possible later. The fixes were not re-reviewed. |

**Commands run and results:** `./gradlew test --tests 'com.psc.core.shared.events.*' --tests 'com.psc.core.tenancy.SchemaGuardTest' --tests '*SchedulerSeparationTest*' --tests 'com.psc.core.recovery.OutboxRecoveryGateTest' --tests 'com.psc.core.ModuleBoundaryTest'` → passed after the review fixes (gate 21 outbox 8 cases). `make ci` → exit 0, "all gates passed", no failure in the log: backend 578 tests, 0 failures; Python 476 + 163 + 43; frontend 1; Gitleaks no leaks; Mermaid 42/42. **Not tested:** the 5 s backlog limit firing on a large backlog; gauge export (no exporter).

**Not done:** an exporter (ALARMS G-05), so no alarm can be built yet; runbooks, including a dead-message redrive procedure (G-01); SQS DLQ metrics (AWS increment); a reconciliation check for events marked relayed but never enqueued.

### ADR-0002 local implementation, follow-up — Relay role split (`psc_events`, V22): **Merged (2026-12-21; PR #45, merge `14856c8`)**

| Item | Result |
|---|---|
| Decision | Plan approved 2026-12-21 (user's choice of next step): close the outbox relay review's M2 remainder, THREAT_MODEL TM-63 residual M. |
| Data (V22) | The ten relay and queue definers are revoked from `psc_app` and granted to `psc_events` (created by IaC; locally by `00-roles.sql`: LOGIN, no elevated attribute, no table privilege). `psc_app` keeps `record_consumed_event` only. |
| Core | <ul><li>`EventsDatabase`: its own Hikari pool (at most 3 connections, no idle ones; lazy in local/test, one connection checked at start-up elsewhere), session limits 30 s / 5 s / 30 s, required password (`PSC_DB_EVENTS_PASSWORD`; Core refuses to start without it).</li><li>`EventStore` split into `EventQueueStore` (events pool) and `EventLedger` (`psc_app`, tenant transaction).</li><li>`EventMessageTenants` reads as `psc_events`.</li><li>The event purge moved from `Housekeeping` to `EventHousekeeping` on the event scheduler.</li></ul> |
| Guards | `SchemaGuardTest`: `psc_app` cannot execute the ten functions; `psc_events` can, holds no table or column privilege, no role membership and no elevated attribute; `record_consumed_event` stays `psc_app`'s alone. `EventQueueDefinerTest` runs the queue as `psc_events` and checks `psc_app` is refused. `ModuleBoundaryTest`: only the queue's persistence uses `EventsDatabase`. `SchedulerSeparationTest` pins the purge job. |
| Docs | ADR-0002 note, THREAT_MODEL TM-63 (residual L), DATA_MODEL, `infrastructure/README.md` (`db_session_limits`), README local run command. |
| Security review | `security-reviewer`: no high or medium; M2 closed. Fixed: L1 (outside local/test one events connection is checked at start-up, so a wrong password or missing role or grant fails fast), L2 (pool of 3: scheduler threads plus one), L3 (events-pool work refused inside an open transaction, tested), L4 (psc_app checked against every signature by name; psc_events pinned to exactly the ten functions), javadoc nit. Not done: an unrelayed-outbox age metric and alarm (with the alarm work, gate 22), and the TEMP-privilege note (no new exposure). Fixes not re-reviewed. |

**Commands run and results:** `./gradlew test --tests 'com.psc.core.shared.events.*' --tests 'com.psc.core.recovery.OutboxRecoveryGateTest' --tests 'com.psc.core.tenancy.SchemaGuardTest' --tests 'com.psc.core.ModuleBoundaryTest' --tests '*SchedulerSeparationTest*'` → passed (gate 21 outbox: 8 cases, 0 lost, 0 duplicates). `make ci` → exit 0: backend 572 tests, 0 failures; Python 476 + 163 + 43 passed; Gitleaks no leaks; licence gate 874 packages, 0 not allowed; Mermaid 42/42; gate 21 outbox report 8 cases, 0 lost, 0 duplicates.

**Local databases:** a database created before V22 needs `psc_events` added (from `00-roles.sql`) or its volume recreated before Core migrates.

### ADR-0002 local implementation — Outbox relay, local queue, idempotent consumers, gate 21 outbox cases: **Merged (2026-12-21; PR #43, merge `3ee0788`)**

| Item | Result |
|---|---|
| Decision | Plan approved 2026-12-20. Product-owner choices: a publisher interface with a PostgreSQL queue adapter (SQS later behind the same interface); an idempotent-consumer framework proven by a test consumer, with real consumers arriving with their features. |
| Data (V21) | <ul><li>`outbox_event` gains a relay lease and partial indexes.</li><li>`event_message` is the local queue, with SQS semantics: message id, receipt-fenced visibility lease, receive count, dead-letter.</li><li>`consumed_event` is the consumers' idempotency ledger.</li><li>Ten system definers and one tenant-bound ledger definer; psc_app has no table privilege on the queue or ledger writes.</li><li>90-day purge of relayed outbox rows, ledger rows and dead messages.</li></ul> |
| Core | <ul><li>`shared.events`: `OutboxRelay` (claim, then publish outside a transaction, then mark), `EventPublisher` / `LocalQueuePublisher` (fan-out per subscribed consumer; `psc.events.transport` must be `local`), `EventDispatcher` (envelope checked against the row, handler bound to the row's tenant through `SystemContext.forEventMessage`, ledger and effect in one transaction, backoff 2–16 s, dead-letter audited as `eventDeadLettered`).</li><li>Its own two-thread scheduler logs failures by class only. Schedules are off in the test profile.</li></ul> |
| Gate 21 | `OutboxRecoveryGateTest` O1–O8: relay stops before marking, consumer crashes after committing, two concurrent relays, transient and permanent consumer failures, an envelope tampered to another tenant, the real events of a flow plus the suite's backlog, and a poison message ahead of healthy ones. Report `backend/build/workflow-recovery-outbox-report.json`: 8 cases, 0 lost, 0 duplicates, passed. `EventQueueDefinerTest` calls the definers as psc_app (stale receipts, lease requirement, ledger tenant check, inactive tenants, uncounted return). |
| Guards | `SchemaGuardTest` pins the definers that read or change the event tables and psc_app's missing privileges. `ModuleBoundaryTest`: only `EventDispatcher` (besides the evidence internals) uses the system binding; only `SystemContext` looks up a message's tenant. |
| Docs | ADR-0002 local implementation note, DATA_MODEL, LLD failure matrix, RELEASE_GATES row 21, THREAT_MODEL TM-63, TEST_STRATEGY. |
| Security review | `security-reviewer`: no high, 4 medium, 6 low. Fixed: M1 (ledger keyed by tenant and written only by a definer for a held message), M2 partly (enqueue and mark need a live relay lease), M3 (inactive tenants neither received nor bound), M4 (unhandled tail returned uncounted, one call), L1 (wider definer pin, no dynamic SQL), L2 (advisory lock dropped; ADR deviation recorded), L3 (handler javadoc), L4 (a consumed message is deleted, not dead-lettered), L5 (start-up validation), L6. Open: M2's remainder (psc_app can still call the relay and queue definers) until the SQS increment moves them to a role of their own (TM-63, residual M). Fixes not re-reviewed. |

**Requirements touched:** NFR-AVL-06/07 (gate 21), P05-S27 (idempotency, DLQ), P11-S58 (event model); THREAT_MODEL TM-63.

**Commands run and results:** `./gradlew test --tests 'com.psc.core.shared.events.*' --tests 'com.psc.core.tenancy.SchemaGuardTest' --tests 'com.psc.core.ModuleBoundaryTest' --tests 'com.psc.core.recovery.OutboxRecoveryGateTest'` → passed after the review fixes (gate: 8 cases, 0 lost, 0 duplicates). `make ci` → exit 0: backend 568 tests, 0 failures; Python 476 + 163 + 43 passed; Gitleaks no leaks; licence gate 874 packages, 0 not allowed; Mermaid 42/42. In that run gate O7 relayed and consumed the suite's backlog of 934 events once each; 16 events of inactive tenants stayed parked on the queue.

**Not covered:** the SQS adapter, FIFO groups and DLQ alarms (AWS increment); a production consumer (none exists); a real process or pod kill (crashes are simulated in-process); more than one outbox partition.

**Flake found and fixed:** gate O7's assessment set-up (`AssessmentWorld` → `syncSourceRegister`) failed with a client-side PSQLException in 3 of 8 full backend runs, never in isolation. The database logged no error at that moment, and the refusal's own audit row could not be written either, which points to the server's connection slots: the gate class had its own Spring context (and connection pool) beside the cached ones, the pattern already seen in R1. The test consumer is now a test-sources component, so the gate shares the cached context. The test keeps a diagnostic that puts the database's recent ERROR/FATAL lines in the failure message if the set-up fails again. `SchedulerSeparationTest` pins the new `eventScheduler`.

### ADR-0003 amendment 2, increment R3 — Resuming lost runs turned on, gate 21 resumes from checkpoints: **Merged (2026-12-20; PR #41, merge `b8817ca`)**

| Item | Result |
|---|---|
| Decision | ADR-0003 amendment 2 rev 4 (D-20); R3 plan approved 2026-12-19. |
| Setting | `psc.agent-run.resume-lost-segments` (`PSC_AGENT_RUN_RESUME_LOST_SEGMENTS`) on by default; off in the `local \| test` profile, where `AgentRunLostSegmentTest` and gate 21's AI case turn it on. |
| Test AI service | `testing.py`: `write-config --checkpoint-*` (PostgreSQL checkpoints, no TLS, test profile only), `init-checkpoints` (loopback only; role reset to login with no other privilege; schema applied as an administrator), `write-kek` (0600). `AiServiceProcess.useCheckpointDatabase()`: secrets created 0600 under the test's temporary directory; more credential variables stripped from the subprocess environment. |
| Gate 21 AI case | `WorkflowRecoveryAiGateTest` rebuilt: A1 SIGKILL and A2 SIGTERM while `save_draft_finding` is blocked in Core. Both: thread still open, run `interrupted`/`segment_lost` after the deadline, resume 409 `STOP_PENDING`, the stop confirmed by the restarted service, resume 200, the same thread continues from its checkpoint, `save_draft_finding` replayed (1 success, 1 AI proposal, 0 duplicate reviews or keys), `segmentsLost` 1. Report: 2 cases, 0 lost, 0 duplicates, passed. |
| Docs | LLD §13 row, RELEASE_GATES row 21 (FR-AI-03 gap closed; deployment precondition: `strategy: Recreate`, checkpoint TLS, KMS KEK), INTERNAL_TOOL_CONTRACTS §5, ADR-0003 R3 note. |
| Security review | `security-reviewer`: no high or medium. L2–L7 fixed (secret files created 0600, KEK mode reset, admin password deleted in `finally`, role privileges reset, loopback-only set-up, wider environment filter); L1 recorded as the gate 21 deployment precondition. Fixes not re-reviewed. |

**Requirements touched:** FR-AI-03 (closed), NFR-AVL-06/07 (gate 21).

**Commands run and results:** `./gradlew test --tests 'com.psc.core.agentrun.WorkflowRecoveryAiGateTest'` → passed, report passed, 0 lost, 0 duplicates (before and after the review fixes). `uv run pytest tests/test_testing_checkpoints.py` → 5 passed (8 repeated runs after widening the test password characters to the fixture's `-` and `_`, which had failed one `make ci`). `make ci` → exit 0: backend 547 tests, 0 failures; Python 476 + 163 + 43 passed; Gitleaks no leaks; licence gate 874 packages, 0 not allowed; Mermaid 42/42.

**Not covered:** a worker still alive in another process end to end (covered in-process by `test_lost_segments.py` and the checkpoint fence tests); a deployed environment (no manifests yet).

### ADR-0003 amendment 2, increment R2 — The AI service's side of resuming a lost worker's run: **Merged (2026-12-18; PR #39, merge `bf45f8a`)**

| Item | Result |
|---|---|
| Decision | ADR-0003 amendment 2 rev 4 (D-20); R2 plan approved 2026-12-18. `psc.agent-run.resume-lost-segments` stays off until R3. |
| Core | <ul><li>`RUN_NOT_ACTIVE` (403) for `run_not_running`, `token_from_earlier_segment` and `run_segment_ended`.</li><li>`toolError()` passes it and `IDEMPOTENCY_KEY_REUSED` through. The latter carries `storedResult` for state-changing tools other than `complete_run`.</li><li>`ApiException` gains problem properties, which `ProblemHandler` writes.</li><li>Gate 16: six cases' expected codes updated; still 66 cases.</li></ul> |
| AI service | <ul><li>Per-execution state: segment, stop and cancel flags, done.</li><li>The tool client is bound to its execution: segment-checked tokens, compare-and-drop.</li><li>`POST /internal/runs/{thread}/stop`: 202 or 409 `STOPPING`, and sets the database fence.</li><li>Resume: `PREVIOUS_SEGMENT_ACTIVE` while the old execution runs; `RUN_STOPPED` if the fence cannot advance.</li><li>Graceful shutdown keeps threads open.</li><li>`RunNotActiveError` and `CheckpointFencedError` end the segment without state or report.</li><li>Committed replays from `storedResult`.</li><li>Segment-scoped graph end keys.</li><li>Bedrock adapter timeouts; a test-only hold on the fake model.</li></ul> |
| Checkpoints | `ckpt_thread.segment` and `stopped`. The fence runs in the write's transaction for `put` and `put_writes`, and for an execution's close and delete. `stop_thread` and `advance_thread`. The in-memory saver mirrors it. |
| Tests | <ul><li>`test_lost_segments.py` (8): a stopped segment keeps its thread and resumes; a resume over the old execution is refused and stops it; an old execution never uses or drops the new token; shutdown keeps threads open and a new process resumes; `RUN_NOT_ACTIVE` ends the segment with nothing escalated or reported; a reused key is the committed call; a stopped execution makes no Core call; the in-memory fence.</li><li>The PostgreSQL fence (`test_checkpoint_saver.py`).</li><li>The stop route over mTLS (`test_server.py`).</li><li>The Core `storedResult` case (`AgentToolApiTest`).</li><li>Gate 16, the fidelity test and `ToolDispatcherSegmentTest` updated.</li></ul> |

| Security review | `security-reviewer` subagent: 0 critical, 0 high. Fixes applied:<ul><li>**M1:** the segment is checked before any token refresh, so an old execution never sends or drops a later segment's token.</li><li>**M2:** Core's cancel closes the thread unconditionally, even while a stop is pending, and the run is retired when its execution returns.</li><li>**M3:** a resume reads state before moving the fence, and a refused submission changes nothing.</li><li>**L1:** a write must carry its segment.</li><li>**L2:** the in-memory saver writes under its lock and refuses unknown threads.</li><li>**L4:** token segments are bounded.</li><li>**L5:** a resume with the same or an earlier segment never stops the current execution.</li><li>**L6:** the stop flag is checked inside the gateway's attempts.</li><li>**L7:** tests added for M1, M2, L4, L5 and the stop of a queued execution.</li></ul>L3 (advance by exactly one in local and test) is not applied; the deviation is recorded in the ADR. The fixes were not re-reviewed. |

**Commands and results:**
- `uv run pytest` (ai-orchestrator) → 471 passed, including `test_lost_segments.py` (13), the PostgreSQL fence and the mTLS stop route.
- `./gradlew test --tests 'com.psc.core.agentrun*'` → 102 tests, 0 failures, including gate 16 (66 cases) and both end-to-end suites with the real AI service.
- `make ci` → exit 0, "all gates passed": backend 546 tests, 0 failures; Python 471 + 163 + 43; Gitleaks no leaks; licence gate; Mermaid 42/42.
- GitHub `make-ci` passed before the merge.

**Not in R2 (R3):** turning the setting on; gate 21's AI case with PostgreSQL checkpoints in the test service (SIGKILL and SIGTERM, a stop handled in another process); the LLD update.

### ADR-0003 amendment 2, increment R1 — Core side of resuming a lost AI worker's run: **Merged (2026-12-18; PR #36, merge `696c509`)**

| Item | Result |
|---|---|
| Decision | ADR-0003 amendment 2 rev 4 (D-20), R1 plan approved 2026-12-18. The new expiry is behind `psc.agent-run.resume-lost-segments` (default off: runs fail at their deadline exactly as before) until R2 adds the AI service's stop endpoint. `RUN_NOT_ACTIVE` moved to R2. |
| Migration V20 | <ul><li>New `agent_run` columns, written only by a trigger or owner definers: `end_reason`, `segments_lost` (≤ 2), `interrupted_at`, `segment_acknowledged_at` (psc_app may set it once per segment, while running).</li><li>Queue `kind` / `segment_no` / `generation`; owner-only stop rows (trigger); psc_app's V17 INSERT revoked.</li><li>Owner policies widened only for lost runs and runs ended in the current transaction.</li><li>System definers: `expire_agent_runs(batch, resumable)`, `end_lost_agent_runs`, the rewritten `claim_agent_run_cancels` (stop abandonment fails the run; run locked before the queue row) and `settle_agent_run_cancels` (generation fence, STOPPING list).</li><li>Tenant-bound definers: `queue_agent_run_cancel` (upsert), `check_agent_run_stop` (read-only), `return_agent_run_to_lost`.</li></ul> |
| Core | Stop on the runtime port (`HttpAgentRuntime` reads only the 409 `code`); acknowledgement after a 202; `STOP_PENDING` on resume; `PREVIOUS_SEGMENT_ACTIVE` returns the run to `segment_lost`; the customer's cancel is queued before the dispatch and settled by (claim, generation); the expiry sends stops and keeps `STOPPING` pending; an earlier segment's `complete_run` is never replayed; the run view gains `endReason` and `segmentsLost` (OpenAPI). |
| Tests | **`AgentRunLostSegmentTest`** (10, setting on): resumable after a confirmed stop; unacknowledged segment fails; the third loss fails; `STOPPING` pending and the sweep goes on; abandonment fails the run; cancel supersedes a stop and an old settle cannot clear it; `PREVIOUS_SEGMENT_ACTIVE` leaves the run resumable; the 7-day and closed-version sweeps; tenant-bound definers and psc_app's privileges; earlier-segment `complete_run` not replayed. Existing agent-run tests unchanged in behaviour (signatures and pins updated deliberately). After the review: a start or a review wait answered `PREVIOUS_SEGMENT_ACTIVE` fails as before; the database refuses a resume while a stop is pending; a stale queue row does not stop the sweep; `HttpAgentRuntime` stop and 409-code parsing; psc_app's `agent_run` UPDATE columns and the owner policies pinned (`SchemaGuardTest`). |
| Security review | `security-reviewer` subagent: 0 critical, 0 high; verdict "ready after the changes". Fixes applied:<ul><li>**M1:** `return_agent_run_to_lost` applies only to an unacknowledged resume of a lost segment (`resumed_from`), keeps the original loss time, and is taken only for a resume with the setting on.</li><li>**M2:** STOP_PENDING is enforced by the resume trigger, and the expiry's queue inserts replace a stale row instead of aborting the batch.</li><li>**L1:** the acknowledgement grant is recorded in the ADR as a deviation and pinned.</li><li>**L2:** the abandonment conditions are re-checked under the lock.</li><li>**L3:** the setting also gates `PREVIOUS_SEGMENT_ACTIVE`.</li><li>**L4:** a database failure there falls back to the ordinary failure path.</li><li>**L5:** contract, OpenAPI and ADR text updated.</li><li>**L6:** `cancelled` dropped from the owner read policy.</li><li>**I1:** STOPPING is logged at debug.</li></ul>The fixes were not re-reviewed. |

**Commands and results:**
- `./gradlew test --tests 'com.psc.core.agentrun*' --tests '*SchemaGuard*'` → 115 tests, 0 failures (`AgentRunLostSegmentTest` 13).
- `make ci` → exit 0, "all gates passed": backend 546 tests, 0 failures; Python 458 + 163 + 43; frontend 1; Gitleaks no leaks; licence gate; Mermaid 42/42. GitHub `make-ci` passed before the merge.
- One earlier `make ci` run had a single failure: gate 16's `segment-ended` case answered 403 instead of 429. That is a pre-existing race. The fixture moves a deadline into the past, and the application's own minute-by-minute expiry sweep can fail the run before the call. The suite then passed alone, and in the next full run.

**Flaky case fixed (2026-12-18, separate PR):** `ToolAbuseSuiteTest` now runs in its own context with `psc.housekeeping.interval=PT24H` and `@DirtiesContext(AFTER_CLASS)`. The scheduled sweep runs once at start-up, before any run exists, and never during the suite; the 429 assertion is unchanged.
- The gate 16 suite passed 20 runs in a row: `./gradlew cleanTest test --tests 'com.psc.core.agentrun.ToolAbuseSuiteTest'`, 66/66 cases each time.
- `make ci` → exit 0, "all gates passed" (backend 546 tests, 0 failures).
- The race could not be reproduced on demand: with a 1-second sweep the case still passed, because the window is a few milliseconds. The fix removes it by construction.

**Not in R1:** R2 (AI service stop endpoint, per-execution capture, checkpoint fence, graceful shutdown, `RUN_NOT_ACTIVE` on both sides, segment-scoped graph `complete_run` keys); R3 (turning the setting on, gate 21's AI case with PostgreSQL checkpoints, LLD).

### Release gate 21 — Workflow failure recovery suite (local part): **Merged (2026-12-17; PR #33, merge `c9d4fc6`)**

| Item | Result |
|---|---|
| Decision | Gate 21 (NFR-AVL-06/07, FR-AI-03), planned and approved 2026-12-17. Product-owner choices: fix the two defects found here; the outbox part is reported as not covered (no relay exists); no new test dependencies; a killed AI worker is measured as it is and the missing resume stays an open gap. |
| Fix (a) | `ai-orchestrator` `runtime/runs.py`: end-of-segment reports the run manager sends itself use Core's segment number from the signed token (`complete|limit|<segment>`, `complete|failed|<segment>`). Before, a per-process counter restarted with the service, so segment 2's report replayed segment 1's stored answer and the run stayed `running` until expiry. Test: `test_after_a_restart_a_segment_end_report_is_a_new_call_not_a_replay` (fails without the fix). |
| Fix (b) | `AdminIdempotency`: the admin action and its stored response commit in one admin transaction; pack actions (`raiseAdvisory`, `entitle`, `revoke`, `syncSources`) join it. A 4xx refusal commits what it recorded and frees the key; anything else rolls back and frees it. Step-up verification runs after the reservation and before that transaction, in its own transactions, so a spent assertion stays spent (review M2). A failed (not refused) pack action is audited after the rollback (review M1). |
| Suite | <ul><li>**`WorkflowRecoveryGateTest`** (10 cases): review decision with a lost answer, 4 concurrent same-key requests, and the database connection killed mid-transaction (`pg_terminate_backend` while the request waits on a held row lock); lifecycle transition and scope decision retries; evidence acceptance retried and concurrent; an admin crash before commit (fix b); an admin refusal that commits; a refusal rolled back inside its transaction, after which the assertion stays spent. Report `backend/build/workflow-recovery-report.json`.</li><li>**`WorkflowRecoveryAiGateTest`**: the real AI service SIGKILLed while its `save_draft_finding` waits in Core (an uncommitted live review holds the unique index); Core commits the finding the worker never sees; the run stays `running` until its deadline, expiry fails it once, and a new run adds no duplicate proposal or open review. Report `backend/build/workflow-recovery-ai-report.json`.</li><li>**`test_recovery_gate.py`** (evidence-collection, 5 cases): a stage worker killed between Core's report and the send, then redelivered (parse, DLP); every message redelivered to a restarted worker after acceptance; the acceptance answer lost once and on every attempt. Report `evidence-collection/build/workflow-recovery-pipeline-report.json`.</li></ul> |
| Negative checks | Run once and reverted: without fix (b) case D1 reports one duplicate; without the review M2 fix case D3 reuses the assertion; without fix (a) the Python test leaves the run `running`. |
| Security review | `security-reviewer` subagent: 0 critical, 0 high; M1 (failed pack action lost its audit row) and M2 (step-up assertion reusable after a rolled-back action) fixed, with D3 covering M2; L1 (sign-counter window) and L2 (connections held during step-up) resolved by moving verification out of the action transaction; L3 recorded; I2 documented; test-helper nits fixed. The fixes were not re-reviewed. M1's failure audit has no test (a pack database failure is not induced). |

**Commands and results:** `./gradlew test --tests 'com.psc.core.recovery.WorkflowRecoveryGateTest'` → 10/10 cases passed, 0 lost, 0 duplicates; `--tests 'com.psc.core.agentrun.WorkflowRecoveryAiGateTest'` → passed (the worker killed after 4 calls with `save_draft_finding` blocked); `uv run pytest tests/pipeline/test_recovery_gate.py` → 5/5 cases, 0 lost, 0 duplicates; admin, pack-registry and identity tests → BUILD SUCCESSFUL after fix (b); `make ci` → exit 0, "all gates passed" (backend 529 tests, 0 failures; Python 457 + 163 + 43; frontend 1; Gitleaks no leaks; licence gate; Mermaid 42/42). The three gate reports say `passed: true`. GitHub `make-ci` passed before the merge.

**Not covered (listed in the reports):** outbox relay and consumers (ADR-0002 unbuilt), SQS redelivery, pod kill and database failover (AWS increment); expiry, pending-cancel and audit-batcher races are covered by their existing tests, not re-run under the gate.

**Open:**
- FR-AI-03: ~~a killed AI worker's run does not resume.~~ Closed by ADR-0003 amendment 2 (D-20): R1 (PR #36), R2 (PR #39) and R3 (PR #41, 2026-12-20; gate 21 A1/A2 resume from PostgreSQL checkpoints with no loss or duplicate).
- LLD §13 says Core retries a run segment once, but the contract says Core never retries. This conflict is marked for review, not changed.

**Known debt, recorded and not fixed:**
- Same-key concurrent duplicates of If-Match operations can get 412 instead of the stored answer.
- Replays count against the 500-call run cap.
- Retried refusals add DENIED audit rows.
- Several state-changing endpoints take no Idempotency-Key: membership and invitation deletes, credentials, recovery, step-up, refresh and entitlement revoke.
- The tool API answers 409 for a reused key, while the customer API answers 422.
- A pipeline redelivery after acceptance is dead-lettered with an alert instead of being dropped.
- A failed WebAuthn enrolment can roll back its registration-options consumption.
- Review L3: a statement that failed inside an admin action without marking the transaction rollback-only gives 500.

### ADR-0017 amendment 2, increment A2b — The verifier's restore-boundary checks (local mode): **Merged (2026-12-17; PR #31, merge `3611a7e`)**

| Item | Result |
|---|---|
| Decision | ADR-0017 amendment 2 (D-19), plan A2b: the verifier checks every declared boundary against its record body (points 10, 11, 14, 15). No migration. |
| Verifier | New `RestoreBoundaries`, sharing `RestoreRecord` (format, hashing, approvals) with the procedure.<ul><li>Record: present, hash, canonical and strict JSON, format, two approvals under the recorded registry, equal to the epoch row, `previousEpoch` rule.</li><li>Per chain: surviving → recovered → lost, contiguous; recovered rows listed and at or below X0; lost anchors equal to the record, without a row, chaining from the batch before, cut after R.</li><li>Tail `[start, H)` recomputed per chain.</li><li>Other bodies and superseded epochs only when a valid record lists them (epochs also need a re-verified approved body).</li><li>Report gains `information`; one `UNVERIFIABLE_LOCALLY` warning per epoch; a correct local restore exits 3.</li></ul> |
| Command | `PSC_AUDIT_APPROVER_REGISTRY` required once an epoch is declared (exit 2 otherwise), never inside the anchor directory. |
| Procedure | `lastSurviving` excludes rows recovered by an earlier attempt; R and event time to the microsecond; a lost anchor that does not continue the chain refuses the restore. |
| Tests | <ul><li>**`AuditRestoreIntegrationTest`** (8): after the declared restore no problems, the lost/recovered/superseded information and exit 3; each tampering gives its own mismatch: body changed (information removed), missing, unapproved, planted, abandoned body replaced, planted later-epoch anchor, lost anchor changed or not continuing, recovered row re-tagged or deleted, a row slipped into the tail, the epoch row's restore point changed or the row deleted; the verifier command exits 2 without a registry, with one inside the anchor directory or a broken one, and 3 with the right one.</li><li>**Unit:** `RestoreRecordTest` (3: format, canonical bytes, duplicate keys, X0 = H, operator, sub-microsecond times, registry hash), `RestoreApprovalsTest` (operator, duplicates, mis-named and context-free signatures, other restore or hash).</li><li>`AuditEpochIntegrationTest`: epochs without a body give `RESTORE_RECORD_MISSING`; no registry is an error.</li></ul> |
| Security review | `security-reviewer` subagent: 0 critical, 0 high; 4 medium, 7 low, all addressed: M1 (superseded epochs need a backed, approved body), M2 (per-anchor `EPOCH_LOST_IN_RESTORE`), M3 (lost-anchor chain continuity, also in the procedure), M4 (registry hash and location); L1 (epoch-row key and non-finite times give mismatches), L2 (duplicate keys, canonical bytes), L3 (X0 = H, recovered at or below X0, listed attempts, operator format), L4 (microsecond times), L5 (A2a-era restore ids abandoned, noted), L6 (findings name the restore record), L7 (no null registry; non-object anchors). |

**Commands and results:** `./gradlew test --tests 'com.psc.core.audit*'` → BUILD SUCCESSFUL (70 tests, 0 failures); `make ci` after the review fixes → exit 0, "all gates passed", no failure in the log (backend 527 tests, Python 456 + 162 + 43, Gitleaks no leaks, Mermaid 42/42); GitHub `make-ci` passed before the merge. The review fixes were not re-reviewed. **Not tested:** the superseded-epoch acceptance path end to end (it needs two declared restores across timelines); a verifier-level `cutAt ≤ R` case (the procedure refuses first); PostgreSQL before 14 (the baseline is 18). **Open:** increment B; gate 22 stays blocked.

### ADR-0017 amendment 2, increment A2a — The restore procedure (local mode): **Merged (2026-12-16; PR #29, merge `39b8b77`)**

| Item | Result |
|---|---|
| Decision | ADR-0017 amendment 2 (D-19). A2 is split: **A2a** (this entry) the procedure, role and the batcher's first new-epoch batch; **A2b** the verifier's boundary checks; **B** the AWS adapters (blocked on the AWS account, B-03, ADR-0014). |
| Schema | `V19__audit_restore_role.sql` (additive; rollback notes in its header).<ul><li>Role `psc_audit_restore`: reads the audit data; inserts recovered batches only under an undeclared restore id, in the current epoch, below every running transaction, contiguous with the head (epoch link computed in SQL), anchored in the same transaction.</li><li>`declare_audit_epoch` (definer, restore role only): epoch row and `declareAuditEpoch` event together; refuses jumps over 100, an X0 ahead of running transactions and batches beyond X0.</li><li>Fixed a V18 gap: inside the definer path FORCE RLS hid `audit_epoch`, so the ordering check saw no rows (no epoch could be declared before V19).</li></ul> |
| Procedure | `AuditRestore` + command `auditRestore` (0 declared, 1 refused, 2 environment, 4 waiting). Holds the batcher lock; resumable steps 1–8; recovery, lost-batch rule, tail commitment, record body with other bodies and evidence/registry hashes, two approvals, re-checked declaration. Local mode only (mode variable and a `local-`/`test-` server cluster id). |
| Batcher | The first batch of a new epoch starts at the chain's previous end and chains from the epoch link. A restore body listed by a declared body (abandoned attempt) no longer stops batching. Restore rows are never anchored by the batcher. |
| Tests | <ul><li>**`AuditRestoreIntegrationTest`** (6), on a simulated lossy restore (template copy of a database): refusals before any state (target cluster, restore point, held xid, batcher running); a crash inside recovery resumes and the abandoned attempt's rows are reported; a different operator cannot resume; approvals by the operator, an unregistered approver, a wrong key or a context-free signature do not count; two approvers declare; the batcher continues from the epoch link; the verifier reports exactly the lost batch and the abandoned body until A2b (exit 1); role bypasses refused (wrong epoch, declared id, non-contiguous row, NULL id, direct epoch insert, platform events, declaration jumps/X0/ordering, other roles and the owner); a lost batch cut before the restore point refuses the restore.</li><li>**`AuditRestoreUnitTest`** (5): registry keys and signed message, duplicate ids and keys, cluster gate, operator id, mode gate.</li></ul> |
| Security review | `security-reviewer` subagent: 3 high, 7 medium, 10 low. All addressed: H1 (restore-role row forging: trigger checks and deferred anchor check), H2 (abandoned bodies stopped batching: `otherBodies`), H3 (resume inside recovery), M1 (batcher lock held), M2 (`pg_locks`, double snapshot, rows above H), M3 (unbound epoch keys), M4 (body completeness), M5 (one key, two ids), M6 (signature context), M7 (declaration re-checks and bounds); lows L1–L10 (L7 by ordering, L8 by dropping `pg_read_all_stats`). |

**Commands and results:** `./gradlew test --tests 'com.psc.core.audit*'` → BUILD SUCCESSFUL (AuditRestoreIntegrationTest 6, AuditRestoreUnitTest 5, AuditMerkleIntegrationTest 28, AuditEpochIntegrationTest 5, LocalAnchorStoreTest 6, AuditMerkleTest 9, AuditTrailTest 3, epoch link 1, exit codes 1; 0 failures); `AuditRestoreIntegrationTest` passed 3 runs in a row after a clock-skew fix; `make ci` → exit 0, "all gates passed", no failure in the log (backend 521 tests, Python 456 + 162 + 43, frontend 1, Gitleaks no leaks, Semgrep and Trivy clean, licence gate, Mermaid 42/42); GitHub `make-ci` passed before the merge. The review fixes were not re-reviewed. **Not tested:** prepared transactions (the test cluster runs with `max_prepared_transactions = 0`); the `to_xid > X0` rule and recovery of a first batch inside epoch ≥ 1 (both databases share one xid space); a body-change abandonment (`RECORD_BODY_CHANGED`) end to end. **Open:** A2b; increment B; gate 22 stays blocked.

### ADR-0017 amendment 2, increment A1 — Chain epochs, server-set cut times, batcher pre-check: **Merged (2026-12-16; PR #27, merge `265b1d6`)**

| Item | Result |
|---|---|
| Decision | ADR-0017 amendment 2 approved 2026-12-16 (D-19). The approved plan splits the work:<ul><li>**A1:** schema and core code (this entry).</li><li>**A2:** the `auditRestore` tool in local mode, plus the boundary checks.</li><li>**B:** the AWS adapters (S3 Object Lock versions, CloudTrail digest validation, KMS approvals, IAM/bucket-policy fencing, recovery-point bound, session and API controls, alarms D-09/D-10). Blocked on the AWS account, B-03 and ADR-0014.</li></ul> |
| Schema | `V18__audit_epochs.sql` (additive; rollback notes in its header).<ul><li>`audit_epoch`: insert-only and strictly increasing; `restore_point ≤ restore_event_time`; FORCE RLS, readable by `psc_audit` and `psc_audit_verifier` only; nobody can insert it yet.</li><li>`audit_batch.epoch`, `cut_at` and `restore_id`, set by the trigger; inserts only by `psc_audit`, and refused when the transaction is older than 10 s.</li><li>Primary key `(chain, epoch, batch_no)`; a CHECK ties `anchor_key` to the epoch (epoch 0 keeps the amendment 1 form; `e0000/` impossible); batch numbers below 10^12; `restore_id` foreign key.</li><li>Per-epoch anchor-conflict index.</li></ul> |
| Batcher | <ul><li>Each batch gets its own transaction, whose first statement takes the horizon.</li><li>**Pre-check** before anchoring:<ul><li>a HEAD on head + 1;</li><li>an hourly full listing finds later-epoch and non-contiguous anchors;</li><li>it stops the affected chain only;</li><li>outages are reported as `unchecked`, not as "restore detected".</li></ul></li><li>All chains stop when the anchor store holds a restore record this database doesn't know, or when the server's `psc.cluster_id` is not the epoch's target cluster.</li><li>Only current-epoch batches are anchored. `anchorPendingOnly` covers every epoch (for the A2 procedure).</li><li>The cap halves when a batch is refused as too old.</li></ul> |
| Verifier | <ul><li>Numbering and xid ranges per epoch.</li><li>A new epoch's first batch must start at the chain's previous end and chain from `epochLink` over the declared record's hash: `EPOCH_LINK_MISMATCH` / `XID_RANGE_GAP`.</li><li>New codes: `BATCH_IN_UNKNOWN_EPOCH` (rows and anchors), `RESTORE_RECORD_UNBOUND`.</li><li>A warnings list (`UNVERIFIABLE_LOCALLY` until A2). The command exits 3, "unverified", while warnings remain: never a pass.</li></ul> |
| Tests | <ul><li>**`AuditMerkleIntegrationTest`** (all earlier cases unchanged except test 11, which now expects a chain with deleted batch rows to be skipped as behind instead of rebuilt into conflicts, as amendment 2 point 7 requires). New cases:<ul><li>behind chain skipped while others continue;</li><li>later-epoch and non-contiguous anchors;</li><li>conflict recorded once;</li><li>server-set `cut_at`/epoch, with the batcher unable to set them or insert epochs;</li><li>`anchorPendingOnly`;</li><li>per-epoch conflict uniqueness;</li><li>undeclared-epoch anchors and unbound restore records;</li><li>an unknown restore record stops batching;</li><li>outages are unchecked, not behind;</li><li>a transaction older than the limit is refused.</li></ul></li><li>**`AuditEpochIntegrationTest`**, in a database of its own:<ul><li>epoch immutability, ordering and restore-point checks;</li><li>`psc_app`/`psc_owner` cannot insert epochs;</li><li>stop unless the server is the target cluster;</li><li>older-epoch batches left to the procedure;</li><li>only `psc_audit` inserts batches, which take the declared epoch;</li><li>epoch link and xid-start checks;</li><li>a warnings-only boundary is never complete.</li></ul></li><li>**Unit tests:** key forms and restore keys, the epoch-link vector, the exit codes.</li></ul> |
| Security review | `security-reviewer` subagent: 0 critical; 1 high, 6 medium, 6 low. All fixed:<ul><li>**H1:** an epoch boundary was accepted with any link and still exited 0; now the link and start are checked, and warnings exit 3.</li><li>**M1:** 10 s limit, plus cap reduction.</li><li>**M2:** an unknown restore record stops all chains.</li><li>**M3:** cluster identity from the server setting.</li><li>**M4:** only `psc_audit` may insert batches.</li><li>**M5:** current-epoch anchoring only.</li><li>**M6:** outages are `unchecked`, not a restore.</li><li>**L1–L6:** `exists` fails closed on links; unbound restore records are reported; epoch ordering and foreign key; listing exceptions; batch-number bound; full rollback notes.</li></ul> |

**Commands and results:** `./gradlew test --tests '*AuditMerkle*' --tests '*AuditEpoch*' --tests '*LocalAnchorStore*' --tests '*AuditTrail*' --tests '*AuditVerifierMain*'` → BUILD SUCCESSFUL (AuditMerkleIntegrationTest 28, AuditEpochIntegrationTest 5, LocalAnchorStoreTest 6, AuditMerkleTest 9, AuditTrailTest 3, epoch-link 1, exit codes 1; 0 failures); `make ci` → exit 0, "all gates passed", no failure in the log (GitHub `make-ci` also passed before the merge): backend 510 and SDK 44 tests, Python 456 + 162 + 43 passed, frontend 1, infra-check (KMS 53, k8s 38, test CA), Gitleaks no leaks, Semgrep and Trivy clean, licence gate 874 / 0, Mermaid 42/42.

**Not tested:** the cap reduction after a real slow batch (the 10 s refusal itself is tested); timing of a full-cap batch; the hourly listing cadence. **Open:** the A2 restore tool and boundary checks; increment B; a golden epoch-0 anchor fixture.

### Increment 1.7 L6 — IaC layout, variable contracts and rules (tool-neutral): **Merged (2026-12-16; PR #22, merge `1de1cb4`; document only)**

| Item | Result |
|---|---|
| Decision | Product owner, 2026-12-16: the local-only items go ahead. Region (B-03), Terraform or OpenTofu (ADR-0014) and the AWS account were not answered, so this is a design document that holds for either tool. No HCL is written: validating it needs a CLI (question 3) or the ADR-0014 decision |
| Document | `infrastructure/README.md`:<ul><li>module layout: network, eks, data, kms, s3-evidence, sqs, edge, identity, observability, detection, log-archive, egress, parser, registry, portal, internal-ca, testing-account, org-guardrails;</li><li>CloudFormation onboarding templates;</li><li>`live/` roots per account and region: management, state, shared, log-archive, cell primary and DR;</li><li>variable contracts with validation;</li><li>rules: both tools compatible; a dedicated state account with a DR-region state bucket; deploy and read-only plan roles; no secrets in state, enforced on the plan; policies rendered from `policies/`; tagging; least privilege; client lifecycle guards backed by AWS-side delete protection; drift alarm;</li><li>order of work.</li></ul> |
| Security review | Reviewed with L5 (above): tool-neutral as written. H3 (state as a single-region dependency of the DR rebuild), M12 (lifecycle guard alone), M13 (missing modules and roots), M14 (no plan role), and lows L1–L4 fixed in the document |

### Increment 1.7 L5 — Alarm specification and DR drill runbook (gate 22): **Merged (2026-12-16; PR #21, merge `2606c16`; documents only)**

| Item | Result |
|---|---|
| Decision | Product owner, 2026-12-16: local-only L2–L6 go ahead. These are specifications, not evidence: gate 22 still needs a real drill in the cell |
| Documents | `documentation/operations/ALARMS.md`: control-plane, security, integrity, availability and observability alarms. Each states whether its signal exists today, and gaps G-01…G-09 list the code and account work they need. `DR_DRILL_RUNBOOK.md`: AZ-loss and region-loss scenarios with region isolation, observer-chosen T0 from CloudTrail, server-time RPO markers logged outside both regions, checks C1–C10 (consistency, isolation, audit chain, keys, listeners, network, alarms, security changes after the restore point, identity rebuild), abort criteria, computed result and evidence handling. `DR_DRILL_REPORT_TEMPLATE.md` |
| Security review | `security-reviewer` subagent (L5 and L6 together): 0 critical; 5 high, 14 medium, 10 low. Fixed in the documents: H1 (audit chain after a lossy restore: now a blocking precondition needing an ADR-0017 amendment, with C4 restated), H2 (region isolation in scenario B), H3 (state backend; L6), H4 (control-plane, logging, Object Lock, replication, IAM, pgaudit, NFR-OBS-05/06, network, DNS, Bedrock and testing alarms added), H5 (restored data undoing revocations and deletions: check C9 and an offboarded synthetic tenant). Mediums and lows: S-01 marked not exported, D-01 redefined as a batcher heartbeat plus backlog, existing audit log lines alarmed, CRL state gauges as a gap, S-02/S-03 payload and region handling, tamper-resistant timing, evidence redaction, checkpoint database, identity checks, teardown, abort criteria |

**Blocking decisions before the gate 22 drill:**
- a post-restore audit procedure: **ADR-0017 amendment 2 (rev 5), approved 2026-12-16 by the product owner (D-19); merged through PR #25 (merge `5c57a29`)**, after four independent security reviews. Decisions:
  - the anchor bucket, approvers' KMS keys and organisation CloudTrail bucket are in a third region of the same geography;
  - the approvers are the platform security lead and the SRE lead;
  - affected tenants get an active security notification;
  - the point-in-time lag is 15 minutes;
  - gate 7 wording added: a real lossy restore restarts the 30-day window.
  - **Not implemented yet.** It is still a blocker for the gate 22 drill until the code and the S3/IAM controls exist.

- a dedicated restore role (not the IaC deployer);
- S3 and Secrets Manager replication roles (L3 open item);
- an internal CA and CRL in the DR region (CRL-capable Private CA, ADR-0018 amendment 2);
- DR copies of signing keys, images, IaC state, CI access and the tenant directory.

Gate 22 also needs B-03, HLD-O7 and question 9.

**Open product-owner questions for 1.7** (copied from the 1.7 plan, 2026-12-16; still unanswered unless noted):
1. B-03 region and DR region.
2. ADR-0014: Terraform or OpenTofu, and the BUSL-1.1 licence-policy conflict.
3. May a CLI be installed only for local `fmt`/`validate`?
4. AWS dev account, budget and ownership.
5. Production internal certificate issuer. **Answered 2026-12-16:** CRL-capable mode, AWS Private CA in general-purpose mode (ADR-0018 amendment 2, D-18).
6. Timeouts in Core rather than IaC (answered: yes, L1).
7. `kubeconform` as a dev tool.
8. HLD-O7: RDS Multi-AZ or Aurora Global (answered 2026-12-27: RDS, D-28).
9. SRE and independent observer for the drill.
10. Correct the Docker prerequisite (met by Colima).

### Increment 1.7 L4 — Client-certificate revocation on Core's internal mTLS listeners: **Merged (2026-12-16; PR #20, merge `b158dd4`)**

| Item | Result |
|---|---|
| Decision | Product owner, 2026-12-16: L4 goes ahead against a local test CA ("cert revocation against a local test CA"). Production CA mode decided the same day: CRL-capable (ADR-0018 amendment 2, D-18; question 5 answered) |
| Core | `CrlRevocation`: a DER CRL from the listener's CA, checked in each listener's per-request certificate check (`leafProblem`), so resumed TLS sessions are covered. It refuses a CRL whose signature does not verify or uses an algorithm off the allowlist, from another issuer, with a critical CRL or entry extension or an indirect entry (delta, partitioned and indirect CRLs unsupported), without a CRL number or next update, not yet valid, or going backwards (lower number, equal number with other bytes, older this-update); a refused replacement keeps the last good CRL. The CA must have the cRLSign usage. Fail-closed: past next update + grace (`psc.internal-tls.crl-grace`, default 1 h, ≤ 24 h) or older than `psc.internal-tls.crl-max-age` (default 1 day, 1 h–7 d) every certificate is refused. Re-read on attribute change and at least every 5 min (SHA-256 compare), at most every 30 s, by one request thread at a time; reads bounded to 10 MB. `psc.pipeline.crl` and `psc.tools.crl` are required outside local/test |
| Responses | Revoked: pipeline 403 `PIPELINE_FORBIDDEN`, tools 401 `UNAUTHENTICATED`, audited `certificate_revoked`. CRL unusable: 503 `REVOCATION_STATUS_UNAVAILABLE` with `Retry-After: 60` on both (Core's outage; both clients retry 503), audited `revocation_status_unknown`. INTERNAL_PIPELINE_CONTRACT §1 and the error table, and INTERNAL_TOOL_CONTRACTS, updated |
| Local test CA | `tools/test-ca/test-ca.sh` (OpenSSL; init, issue, revoke, crl; refuses any git work tree, private directory, validated inputs) and `selftest.sh` in `make infra-check` (a revoked certificate fails `openssl verify -crl_check`, another passes, the CRL number rises) |
| Tests | `CrlRevocationTest` (20: revocation, updates, rollback, equal number, older this-update, expired replacement, stale and recovery, maximum age, same-timestamp change found by the full reload, critical entry extension, indirect entry, SHA-1 signature, CA without cRLSign, oversized file, start-up refusals, CRL-number DER parsing, 503 mapping); `PipelineListenerTest` and `ToolListenerTest` (CRL required outside local/test; revoked leaf refused); `PipelineIntakeTest` (a revoked scanner certificate refused over TLS with 403 and audited); tool abuse suite case `certificate-revoked` (gate #16: 66 cases, all passed); the AI service's fake Core refuses a revoked certificate like Core, and its fidelity test and injection gate replay all 66 cases |
| Security review | `security-reviewer` subagent: 0 critical/high; 4 medium, 8 low, 6 info. M1 (stale CRL answered 403, which stages never retry): 503. M2 (entry-level critical extensions and indirect entries): refused. M3 (rollback across restarts): maximum-age bound and equal-number check; persistent high-water mark not added (residual below). L1–L8 fixed (stale/grace logging, non-blocking refresh and no re-parse of a refused file, bounded read, content hash and periodic full reload, expired or older replacements, cRLSign and signature allowlist, test CA directory and inputs). M4 is a document conflict, below |

**Found while testing (pre-existing, local only):** macOS ships GNU make 3.81, which ignores `.SHELLFLAGS`, so locally the Makefile's `for s in …; do (… pytest); done` loops do not stop on a failing service unless it is the last one. A `make ci` run here printed "all gates passed" with 3 failing ai-orchestrator tests (the fake-Core cases above, now fixed). GitHub CI uses a newer make, where `-e` applies. The earlier L1–L3 local logs contain no failures. Fix proposed as a follow-up (`|| exit 1` in each loop). **Commands and results:** `./gradlew test --tests '*CrlRevocationTest' --tests '*PipelineListenerTest' --tests '*ToolListenerTest' --tests '*PipelineIntakeTest' --tests '*ToolAbuseSuiteTest'` → BUILD SUCCESSFUL; `tools/test-ca/selftest.sh` → revoked refused, other accepted, CRL number 0x1000 → 0x1001; `make ci` → exit 0, "all gates passed", and no failure in the log: backend 490 and SDK 44 tests, Python 456 + 162 + 43 passed, frontend 1, infra-check (KMS 53, k8s 38, test CA), Gitleaks no leaks, Semgrep and Trivy clean, licence gate 874 / 0, Mermaid 42/42.

**Decision (review M4), 2026-12-16:** the review found a conflict. SECURITY_ARCHITECTURE named AWS Private CA in short-lived mode, which is believed to publish no CRL, while L4 makes Core require one outside local/test. The product owner chose a **CRL-capable CA mode**: AWS Private CA in general-purpose mode with complete (non-partitioned) CRLs, and certificates still at most 24 h. This is recorded as ADR-0018 amendment 2 and APPROVAL_DECISIONS D-18. SECURITY_ARCHITECTURE §3 and ESTIMATES were updated, and L4 stays as built. Still to verify in the account: the CRL format (signature algorithm, CRL number, no critical extensions), the publication interval against `crl-max-age`, the copy path to the pods, and pricing (budget with question 4).

**Residuals:** rollback protection does not survive a restart (an older CRL still within the maximum age could be put back before a restart; bounded by `crl-max-age`); revocation is not checked by Core as TLS client of the AI service, by the AI service as TLS server, or by the Python clients on Core's server certificate (THREAT_MODEL TM-10); the "required outside local/test" checks are bypassed if a deployed environment also activates `local` or `test` (pre-existing pattern); no metric for CRL age or refusals yet (ALARMS gaps, L5); `make infra-check` now needs an OpenSSL with `ca -crlexts`, `req -addext` and `crl -crlnumber` (OpenSSL 3; LibreSSL not checked).

### Increment 1.7 L2 — Core-cluster namespaces and network policies, with a flow linter: **Merged (2026-12-16; PR #19, merge `0954066`)**

| Item | Result |
|---|---|
| Decision | Product owner, 2026-12-16: local-only L2–L6 go ahead. `kubeconform` (question 7) is still unanswered, so no schema validator was added; PyYAML from the ai-orchestrator lockfile and Trivy's existing misconfiguration scan are used instead |
| Manifests | `infrastructure/k8s/`: namespaces `psc-core`, `psc-ai`, `psc-evidence`, `psc-testing-control`, `psc-collectors` with Pod Security Admission `restricted` (enforce, audit, warn) and a default deny each. Explicit flows only (ADR-0021): ALB → Core 8080/8081; scanner, DLP stage and Fargate parser subnets → Core pipeline listener 8082 (the 1.5c-1 "pipeline network policy"); AI → Core tools 8083; Core → AI 8443; scanner → clamd 3310; Core, migration job and audit batcher → business database; AI → checkpoint database; AWS-calling pods → VPC endpoints and the EKS Pod Identity agent; Core → internet 443 minus private ranges; DNS. Testing control and collectors stay default deny until their flows are designed |
| Linter | `ci-cd/scripts/k8s_policy_lint.py`: computes every allowed flow and compares it with a reviewed flow table in the code (any extra or missing flow fails); refuses all-peer/all-port rules, broad or multi-label selectors, literal CIDRs, partial zone groups, internet ingress, one-sided pod flows, repeated policy or namespace names, any namespace-wide policy but `default-deny`, unlinted files and symlinks, duplicate YAML keys, anchors, merge keys and non-decimal ports, and unreviewed Pod Security version pins. Runs in `make infra-check` |
| Tests | `ci-cd/scripts/tests/test_k8s_policy_lint.py`: 38 tests (repository manifests pass; seeded bad manifests fail) |
| Security review | `security-reviewer` subagent, two rounds. Round 1: 0 critical, 3 high (repeated policy names could replace the default deny; files outside the glob unchecked; no Pod Identity flow, which would force widening), 7 medium, 6 low, 4 info. Fixed: the three highs, internet exceptions widened to all private ranges, strict YAML loading, clamd egress removed, port and regex checks, malformed-input handling. Round 2: 0 critical/high; M-R1 (open items only in the README) fixed by this entry and THREAT_MODEL TM-60/TM-61; low items (symlinks, octal ports, merge-key test, namespace checks, stale text, SNI residual) fixed |

**Commands and results:** `make infra-check` → KMS 53 tests OK, 12 policies pass; k8s 38 tests OK, "8 ingress and 30 egress flows match the reviewed table"; ruff clean; Trivy misconfiguration scan reads the manifests as Kubernetes and reports 0 findings; Semgrep clean; `make ci` → exit 0, "all gates passed" (Gitleaks no leaks, licence gate 874 / 0, Mermaid 42/42).

**Open (owner increment):** Route 53 Resolver DNS Firewall allowlist against DNS exfiltration (ADR-0021 amendment; TM-60; 1.7 cell); SNI-only Network Firewall rules (TM-61; 1.7 cell); admission policy binding each `app.kubernetes.io/name` to its service account and signed image, and pod create/exec limited to the deploy identity (1.7 cell); a render check that placeholders become disjoint subnets not overlapping pod/node ranges (1.7 IaC); per-endpoint security-group matrix (1.7 IaC, reachability gate); flows for OpenTelemetry export, metrics scraping, ALB health checks, the audit batcher's Object Lock path and the migration job's/batcher's database credentials (1.7); ClamAV signature mirror and refresh job, which ADR-0010 stage 2 requires and clamd now cannot reach (1.5c-2 AWS); Pod Security version pin once the EKS version is fixed; default deny for add-on namespaces (kube-system, cert-manager, ADOT, load balancer controller); `kubeconform` (question 7). **Document conflict for human resolution:** ADR-0010's stage table says the parser has "S3 VPC endpoint only", but amendment 3 gives it the pipeline listener (8082). **Not verified (needs the cell):** NetworkPolicy enforcement with security groups for pods in standard mode, kubelet probes under default deny, Pod Identity filtering, ALB target type `ip`.

### Increment 1.7 L3 — KMS key policies as reviewed data, with a linter: **Merged (2026-12-16; PR #18, merge `8a4993d`)**

| Item | Result |
|---|---|
| Decision | Product owner, 2026-12-16: local-only L2–L6 go ahead ("No AWS, no cost; each as a small PR with CI and security review"). Region, IaC tool and AWS account stay open, so the templates use placeholders only and nothing is created |
| Policies | `infrastructure/policies/kms/`: tenant key (and its DR replica, rendered with `${dr_region}`), cell database, quarantine, results-quarantine and seven signing keys (one template), plus the tenant-key guard SCP. `manifest.json` is the reviewed allowlist of (role ARN, actions, purposes) per key. README lists the rules, open decisions and what is not verified |
| Linter | `ci-cd/scripts/kms_policy_lint.py` (stdlib): fixed invariants the manifest cannot relax (no AI-service access to any key; tenant purposes bound by encryption context, tenant, ViaService and thread; destructive and guarded actions only for the offboarding or key-admin role; CreateGrant only for AWS resources; ReplicateKey only to the DR region with the tenant tag; Sign only with a pinned algorithm on a digest), the per-key allowlist, a closed case-insensitive KMS action table, and an SCP that must equal the expected Deny statements exactly. New `make infra-check` target in `make ci` and the Jenkinsfile |
| Tests | `ci-cd/scripts/tests/test_kms_policy_lint.py`: 53 tests: repository templates pass; seeded bad policies fail (wildcard and root principals, other accounts, missing purpose, tenant or thread binding, AI-service grants, case and `?` action evasion, unknown and unlisted actions, destruction by non-admins, unmanageable keys, unpinned signing, replicas to other regions or untagged, extra SCP conditions or exemptions, duplicate JSON keys, unsafe variables) |
| Security review | `security-reviewer` subagent, two rounds. Round 1: 3 high (DR replica unspecified; action-name case and `?` evasion; SCP conditions not checked exactly), 7 medium, 4 low, 3 info, all fixed or recorded as decisions. Round 2: no critical or high; M-R1 (a replica made without the reviewed policy falls to IAM) fixed with an SCP crypto allowlist (only `psc-core` and `psc-dlp-stage` may use tenant keys); L-R1 (destroyer rule for non-tenant keys), L-R2 (purposes per grant), README fixes and SCP `Version` check fixed. L-R4 open: ADR-0030 needs an amendment for the wider guard (product-owner approval) |

**Commands and results:** `python3 -I ci-cd/scripts/tests/test_kms_policy_lint.py` → 53 tests OK; `python3 -I ci-cd/scripts/kms_policy_lint.py` → "12 key policies and the tenant-key SCP pass"; `uv tool run ruff check ci-cd/scripts` and `ruff format --check` → clean; `make ci` → exit 0, "all gates passed" (infra-check 53 tests and 12 policies; backend and Python suites, Semgrep, Gitleaks no leaks, Trivy, licence gate 874 / 0, Mermaid 42/42).

**Open decisions (product owner / security):** ADR-0030 amendment for the wider guard; `BypassPolicyLockoutSafetyCheck` at tenant-key creation (the provisioner holds no `PutKeyPolicy`) or another creator; a two-person policy-admin role for rolling out template changes; whether a tenant-key deletion may ever be cancelled; the S3/Secrets Manager replication role; DLP-stage single-PUT limit or multipart `Decrypt`; the IaC deployer's reach into database data through the cell database key.

**Not verified (needs the AWS dev account):** Access Analyzer validation and real key creation; S3 custom encryption context with SSE-KMS; `aws:RequestTag` on `ReplicateKey`; SCP tag evaluation for alias actions; that S3 and Secrets Manager keep the caller's identity for the SCP crypto allowlist; signers using `MessageType=DIGEST`; a detective check that every tenant key and replica carries the reviewed policy. **Not covered:** two-person approval for the offboarding role and CloudTrail alarms (ADR-0030 §2, THREAT_MODEL TM-56), role trust policies, the log-deletion and Bedrock-logging SCPs, CODEOWNERS for `infrastructure/policies/`.

### Increment 1.7 L1 — Database session limits for Core's pools: **Merged (2026-12-16; PR #16, merge `af7b49a`)**

| Item | Result |
|---|---|
| Decision | Product owner, 2026-12-16: "go ahead with L1 database timeouts". Planned as a Flyway `ALTER ROLE`, but migrations run as `psc_owner` (`NOCREATEROLE`), which cannot change other roles' defaults, and granting CREATEROLE would widen the owner. So the limits are set per session by each pool: no migration, nothing to roll back in the schema; reverting the code removes them |
| Core | `SessionLimits` (statement, lock and idle-in-transaction timeouts as three session-level `SET` commands built from numbers only (plain `SET`, since Semgrep rule `psc-java-tenant-setting-only-in-tx-manager` reserves `set_config` for the transaction manager); 1 s / 100 ms / 5 s minimums, 10 min maximum, lock ≤ statement). `SessionLimitsPostProcessor` sets it as Hikari connection-init SQL on the `psc_app` pool and refuses start-up for a non-Hikari pool or other init SQL; the transaction manager refuses a pool without it. `AdminDatabase` applies its own limits to the `psc_admin` pool |
| Defaults | `psc.db.*`: statement 30 s, lock 5 s, idle in transaction 60 s; `psc.admin.db.*`: 60 s, 10 s, 60 s (environment variables `PSC_DB_*`, `PSC_DB_ADMIN_*`) |
| Errors | Spring's default translator leaves SQLSTATE 55P03 (lock timeout) uncategorized, so the existing 409 `CONCURRENT_UPDATE` mapping never applied to it. `ProblemHandler` now maps 55P03 by state (`DatabaseRefusals.lockNotAvailable`) and logs state and correlation id at WARN; statement timeouts (57014) stay 500. Tool listener: a lock timeout on the run is the contract's 409 `CONFLICT`, recorded and audited with that code. Evidence intake audits `CONCURRENT_UPDATE` for it |
| Tests | `SessionLimitsIntegrationTest` (both pools' `SHOW` values; a lock wait and a long statement fail within their limits; a housekeeping purge blocked by an exclusive table lock fails within the lock limit and the next run succeeds), `SessionLimitsTest` (7: SQL, bounds, minimums, post-processor, transaction-manager check, SQLSTATE helper incl. cyclic causes), `ProblemHandlerDatabaseTest` (2), `ToolDispatcherSegmentTest` (lock timeout → `CONFLICT`, stored and audited) |
| Security review | `security-reviewer` subagent: no critical or high. M1 (tool listener answered a code outside its contract and audited another): fixed. L1 (unit-less values read as ms): minimums added. L2 (limits only on a bean named `dataSource`): transaction manager checks its pool. L4 (lock timeouts invisible): WARN log. Info (unbounded cause-chain walk): depth limit. M2, L3 and the rest: debt below |

**Commands and results:** `./gradlew spotlessCheck checkstyleMain checkstyleTest` → exit 0; `./gradlew test` in `backend/` → BUILD SUCCESSFUL, 466 tests, 0 failures, 0 skipped (451 before; +15). Two earlier full runs failed only in the new integration test, which ran out of PostgreSQL connection slots because its extra Spring context opened full pools beside the cached ones; fixed with `@DirtiesContext`, a 3-connection pool and no extra owner connection. PR #16's first GitHub `make-ci` run failed at SAST: Semgrep rule `psc-java-tenant-setting-only-in-tx-manager` reserves `set_config` for the transaction manager, so the init SQL now uses plain `SET` (rule unchanged). Then `make bootstrap` and `make ci` → exit 0, "all gates passed": backend 466 and SDK 44 tests, Python 454 + 162 + 43 passed, frontend 1; Semgrep clean; Gitleaks no leaks; Trivy clean; licence gate 874 / 0; SBOMs; Mermaid 42/42. GitHub `make-ci` then passed on `de3a00a` and PR #16 was merged into `main` as `af7b49a`; its branch was deleted.

**Known debt (from the review):** the migration job (`MigrateMain`, no `lock_timeout`: an `ALTER TABLE` waiting in the lock queue makes `psc_app` statements on that table fail with 409 after 5 s), `PackOperatorMain` (`psc_pack_admin`), `AuditVerifierMain` (`psc_audit_verifier`) and the `psc_audit` batcher (role defaults only in the local init script) have no limits outside local/test, so they need IaC role defaults or connection options (1.7). Any later session-level `SET statement_timeout`/`lock_timeout` on a pooled connection would persist for the next borrower, and the session values override stricter role defaults, so IaC role defaults are the backstop; a Semgrep rule against such SETs is not written yet. A transaction-mode pooler (RDS Proxy, PgBouncer) would drop session settings, so Core must not sit behind one without revisiting this. No `transaction_timeout` yet (PostgreSQL 17+; add once the RDS version is fixed). Statement timeouts answer 500, and pipeline clients retry 5xx. Not tested: the idle-in-transaction kill, the HTTP-level handler choice (MockMvc), and the tool-listener path end to end.

### Increment 1.5d — Agent-run expiry, cancel tombstones, DLP seam scanning: **Merged (2026-12-16; PR #9, merge `774b0b7`)**

| Item | Result |
|---|---|
| Problem | Security review 1.5c-2: runs could stay `running` after their segment deadline (I1); a start arriving after its own compensating cancel could run (L3); values split across parts escaped DLP |
| Core | V15 `expire_agent_runs` (`SECURITY DEFINER`, `psc_app` only, at most 1,000 runs a batch): overdue `running` runs become `failed`, audited `agentRunExpired` (reason `segment_deadline`) in the run's tenant. Scheduled `AgentRunExpiry` sends cancels after commit, outside any transaction, within a 10 s budget. A 409 from the AI service is recorded as `runtime_conflict` |
| Schema guard | `SchemaGuardTest`: `expire_agent_runs` listed as a cross-tenant definer; `agent_run`, `agent_tool_call` and `verification_result` covered; invoker functions that read owner-policy tables must be approved |
| AI service | A cancel of an unknown thread leaves a tombstone (15 min plus clock skew, capped at 10,000); starting a tombstoned thread answers 409 `RUN_CANCELLED` |
| DLP | Engine 1.1.0 `scan_seams` redacts values split across ordered parts; used by the gateway before model calls and by the evidence pipeline across pages, chunks and OCR output (parser `psc-parser-1.2.0`) |
| CI fixes before merge | `79cf631`: mypy name clash in `parser.py` (the `images` field shadowed the `images` module) and the stale parser-version test it hid. `247c3a6`: leakage gate #17 was flaky (a 6-digit corpus secret matched random ciphertext hex by chance); hex is now searched only for values of 16+ characters |
| CI fix after merge | PR #12 (merge `99ac754`): `test_a_split_value_reaching_structured_data_withholds_it` (ai-orchestrator gateway) was flaky. It passed the second half of a random test PAN as an integer, and a leading `0` (about 1 run in 10) was dropped, so the parts no longer joined into the PAN. The test now draws a PAN whose ninth digit is not `0`; the assertions are unchanged. 100 of 100 repeated runs passed, and `make-ci` passed on the PR |

**Commands and results:** `make-ci` passed on PR #9 after both fixes. Backend suite reported at 434 tests by the 1.5d session and 437 when this commit was the base of #8; ai-orchestrator 454 tests and evidence-collection 162 tests after the CI fixes.

**Repository:** after the merges, the PR branches of #8 to #13 (`phase1/1.5d-gap-closure`, `phase1/1.5d-durable-cancels`, `claude/compassionate-einstein-dbd7a7`, `docs/status-1.5d-merged`, `fix/gateway-split-pan-leading-zero`, `docs/status-gateway-test-fix`) were deleted on GitHub and locally on 2026-12-16, and so was `docs/status-branch-cleanup` (#14); #8 was closed unmerged, its commit having reached `main` through #10. Only `main` remains. From here on a PR branch is deleted once its PR is merged, so later status-only PRs are not listed here one by one.

**Known debt:** AI-service tombstones live in each process (lost on restart, not shared between replicas). Skipped cancels were not retried: resolved by the durable-cancel follow-up below.

### Follow-up to 1.5d — Durable cancels for expired agent runs: **Merged (2026-12-16; PR #10, merge `1cfa89e`)**

| Item | Result |
|---|---|
| Problem | 1.5d security re-review (info): cancels an expiry sweep skipped (budget spent, or an unconfirmed cancel) were never retried |
| Schema | V16 `agent_run_pending_cancel` (ids only, FORCE RLS, no `psc_app` grants, owner policy on this table only); `expire_agent_runs` also records the owed cancel in the same transaction; cross-tenant definers `claim_agent_run_cancels` (lease and backoff 2/4/8/16 min, `SKIP LOCKED`, gives up after 8 attempts or 6 h with `agentRunCancelAbandoned` audited in the run's tenant) and `settle_agent_run_cancels`; rollback notes in the migration header |
| Core | `AgentRunExpiry` sends fresh then retried cancels within the same 10 s budget, with no transaction or connection held, and settles them in a short transaction afterwards; `agent_run` and its triggers are unchanged |
| Contract | `INTERNAL_TOOL_CONTRACTS.md` §5 "Runs past their deadline" and open points; no change to the AI service API, so no ADR |
| Tests | `AgentRunPendingCancelTest` (runtime that recovers, unsent cancels not counted, concurrent claims, stale settle fenced, a cancel that throws, attempt and age limits, privileges and RLS); `AgentRunExpiryTest` and `SchemaGuardTest` updated for the new definers and the queue table |
| Security review | `security-reviewer` subagent: no high or medium; L1 (settle not fenced: now fenced by claim number), L2 (a throwing cancel lost its attempt: counted before the call), L3 (settle failure could mask the error: logged in its own guard), I1 (queue listed in the schema guard, owner WITH CHECK bounded), I2 (queued thread bound to its run by FK), I3 (audit field renamed `claims`), I5 (grants restated) fixed; I4 (OUT-parameter names) checked, no change |

**Commands and results:** `./gradlew spotlessCheck checkstyleMain checkstyleTest test` in `backend/` → BUILD SUCCESSFUL, 441 tests after V16, 447 after V17, and 451 after merging the scheduler separation, 0 failures. `make-ci` passed on PR #10's head `bfc0ec2`. Also in PR #10: `SessionFlowTest.sessionTableHoldsNoTokensOrEmail` was flaky (it searched every session row for the bytes `eyJ`); it now checks only its own session for a compact JWT header.

**Start, resume and customer cancels (V17):** the compensating cancel after a failed start or resume, and a customer's cancel the AI service did not confirm, are queued in the same table (psc_app may insert run, tenant and thread only, in its tenant; a trigger fixes the claim and lease and admits only failed or cancelled runs) and cleared at once when confirmed. Only a run that ended within 10 minutes can be queued, and no compensating cancel is sent for a run that left `running` by itself (an interrupted thread stays resumable). Security review: no high or medium; L1 (10-minute window), L2 (queue failure no longer skips the cancel), L3 (customer cancel queued even if its audit failed), I2, I3 (`SchemaGuardTest` pins the column grant), I4 and I5 fixed; I1 (one-bit same-tenant read through `ON CONFLICT`) accepted and documented in V17. Tests: `AgentRunPendingCancelTest` (12), `SchemaGuardTest` (11).

**Known debt:** `psc_app` can still settle or claim any queued cancel without sending it (Core is the only caller, nothing is exposed, a give-up is audited); a confirmed retry is not audited.

### Increment 1.5d follow-up — Scheduler separation (security review 1.5d M1): **Merged (2026-12-16; through PR #10, merge `1cfa89e`; PR #8 closed as included)**

| Item | Result |
|---|---|
| Runtime finding | All un-named `@Scheduled` jobs ran on Boot's single `scheduling-1` thread. With `psc.audit.batch.enabled=true` Core **failed to start**: the `AuditBatchScheduler` class and its `@Bean` method shared the name `auditBatchScheduler`. Once that was fixed, Boot's default scheduler backed off and every job ran on the single `audit-batch-1` thread |
| Schedulers | `SchedulingConfig` (shared/persistence): explicit default `taskScheduler`, 2 threads (`psc-scheduling-`), for housekeeping, review expiry and admin session purges. Own single-thread schedulers: `agentRunScheduler` (`AgentRunExpiry` and its HTTP cancels), `roleGuardScheduler` (`PackAdminRoleGuard` re-check) and `auditBatchScheduler` (config bean renamed `auditBatchSchedulerConfig`). `spring.task.execution.mode: force` keeps Boot's `applicationTaskExecutor`, which the scheduler beans would otherwise displace |
| Role guard | 30 s query timeout on each catalog query; gauge `psc.security.role_guard.last_success` (epoch second of the last passing re-check; 0 where not enforced) |
| Audit batching | Refuses to start outside the `local`/`test` profiles while anchors are local files (not WORM) |
| Tests | `SchedulerSeparationTest`: exact routing map per job with batching off and on. Blocking the agent-run, audit-batch and one default thread does not stop the default jobs. The role guard keeps running with the whole default pool blocked. |
| Security review | Independent read-only review: no high or medium. L1 (role guard), L2 (liveness), L3 (Boot properties do not apply: documented), L4 (test-profile guard is a no-op: documented), I1–I4 fixed. I5 (move to a `shared.scheduling` package) not done |

**Known debt:** ~~no statement or lock timeout for `psc_app` or the admin role~~ (closed by 1.7 L1, below); no alarm on `psc.security.role_guard.last_success` yet (alert when it is older than 2 × `psc.db.role-check-interval`). Both are for 1.7 IaC/CloudWatch. `SchedulerSeparationTest` reads Spring's package-private `ScheduledTask.future` by reflection.

**Flaky test fixed (2027-01-01, test code only):** `SchedulerSeparationTest` failed in CI run 52890357727 because its map lacked `AdminSessionStore.purgeExpired`. A running job is in no queue, and the test looked only there, for at most 5 seconds per job. Reproduced by holding a lock the purge waits for. The test now also asks each scheduler whether one of its own threads runs this very job, so the length of a run does not matter and a job of another cached test context, whose threads have the same names, is not taken for it (own test), and a job found nowhere is in the map as "not found" instead of being left out (a new cron job or a cancelled job passed unseen before). Why the purge ran for over 5 seconds in that run is not proven, but probable: in a full local run the database had no free connection at this point ("remaining connection slots are reserved"), and the admin pool keeps none idle and waits up to 10 seconds for one.

### Increment 1.5c-2 (local) — PDF, Office and OCR parsing; runtime dispatch off the database connection: **Implemented (2026-12-10)**

| Item | Result |
|---|---|
| Decisions | ADR-0010 amendment 4 (approved 2026-12-10): minimal stack instead of Docling (`review/EVALUATION_PARSING_OCR.md`), Tesseract OCR now; 1.5c-2 split into local (this) and AWS (blocked) |
| Formats | PDF (pypdf 7.3.1, BSD-3-Clause), DOCX, XLSX, PPTX (first-party, standard library), PNG, JPEG, TIFF; legacy binary Office, macro-enabled files and OLE refused |
| Extraction | Text layers, annotations, form fields, outlines, embedded files; hidden, deleted and field text; every sheet incl. hidden, formulas, comments; slides, notes; SVG as XML; attribute-held text; active content written out as text, never run or fetched; anything not read listed in `coverage:unread` |
| OCR | Tesseract 5 in the parent after the parser child exits: header-only size checks, checked bytes on stdin, rlimits, one thread, timeouts, capped output, fail-closed (`ocr_failed`, `ocr_unavailable`) |
| Sandbox | Work folder handled by descriptor (no FIFOs, links or symlinks from the child); decode, page, object, depth and shared-string budgets; 4 GiB memory for PDF and OOXML; parser version `psc-parser-1.1.0` |
| Core | Agent-run runtime calls made after commit with no transaction or connection held; failure recording in a fresh transaction; `SessionFlowTest` diagnostics and scoped expiry |
| Gate #28 | 84 items, all stopped or neutralised (15 accepted in neutralised form, synthetic PAN redacted in annotations, hidden sheets, comments, hidden text, SVG and scanned images) |
| Security review | `review/SECURITY_REVIEW_INCREMENT_1.5c-2a.md`: parsing review (3 medium, 8 low) and re-review (1 medium, 5 low), all fixed; runtime dispatch review (lows fixed, 3 points recorded) |

**Commands and results:** `make ci` → exit 0: backend 427, ai-orchestrator 445, evidence-collection 156, psc-dlp 29, frontend 1; 0 failures; Gitleaks clean; Semgrep clean; licence gate 874 / 0; Mermaid 42/42. Negative checks (reverted): external-relationship listing removed → template-injection item fails; first sheet only → hidden-sheet item fails; pixel checks removed → image-bomb items fail.

**Known debt:** listed-but-unread content (images on text pages, inline and appearance images, EMF, WMF, GIF, altChunk) is not OCR'd or read; a PAN split across two units is not detected; `RLIMIT_AS` not enforced on macOS, `RLIMIT_NPROC` not for root; CI uses Tesseract 5.3.4 and local 5.5.5; a late runtime start can follow its own cancel (resolved in 1.5d); no job ends runs past their segment deadline (resolved in 1.5d); `SessionFlowTest.uninvitedUserIsDenied` and `SecurityReviewFixesTest` enrolment 403 each failed once (causes unconfirmed, diagnostics added).

**Open:** 1.5c-2 AWS (S3, SQS with message binding, Fargate parser with isolation checks, signed `Content-Type`, NFR-PERF-08) and 1.7, both blocked on B-03, ADR-0014 and the AWS dev account.

### Increment 1.6b — AI service: LangGraph runtime, gateway, encrypted checkpoints, gates #15 and #17: **Implemented (2026-12-10)**

| Item | Result |
|---|---|
| Decisions | ADR-0003 amendment 1 and ADR-0004 amendment 1 (approved 2026-12-09); ADR-0004 status corrected to Approved (Checkpoint B); product-owner choices: minimal dependencies without LGPL, fake LLM, Starlette + Uvicorn, shared DLP library, Validation & Gaps and Verification graphs |
| Shared DLP | `libs/psc-dlp` (`psc_dlp`): the 1.5a engine, rules and tests moved unchanged; used by evidence-collection, the AI service and Core's build |
| AI service | Runtime API (TLS 1.3, Core's client certificate only); OBO tokens held in memory per thread, verified against Core's Ed25519 key (P-256 since 2026-12-24), refreshed with matching claims; Core tool client with typed inputs; at most 32 active runs |
| Gateway | DLP on every message before any model call, versioned prompts with pinned digests, atomic budgets, schema validation with two repairs; fake model (scripted and adversarial) refused outside local and test; Bedrock adapter disabled until B-03 |
| Graphs | Validation & Gaps (every requirement enumerated, up to 1000; refusals and cut evidence escalate to an assessor; never completes with unreviewed requirements) and Verification (any refusal fails the run) |
| Checkpoints | Custom PostgreSQL saver (pg8000), AES-256-GCM per-tenant data keys, identifiers-only metadata, 30-day purge; tracing off in every entry point |
| Core | `HttpAgentRuntime` (mTLS, every failure `AgentRuntimeUnavailable`); run input carries evidence ids (at most 100) and the requirements whose evidence was cut; `unreviewedRequirements` stored on the run (Flyway V14) and shown by `getAgentRun` |
| Gates | #15: 212 cases, 0 policy-changing outcomes, 0 unauthorised successful tool calls; #17: every check 0, including decrypted checkpoints |
| Security review | `review/SECURITY_REVIEW_INCREMENT_1.6b.md`: AI service review (3 high, 6 medium, 8 low) and re-review (2 medium, 4 low), all fixed except the per-process budget (debt); Core client three rounds, no high, open points recorded |

**Commands and results:** `make ci` → exit 0: backend 426, ai-orchestrator 445, evidence-collection 106, psc-dlp 29, frontend 1, compliance-pack-sdk green; 0 failures; Gitleaks clean; Semgrep clean; licence gate 873 / 0; Mermaid 42/42. Cross-language end-to-end (`AgentRuntimeEndToEndTest`): scripted, adversarial and refused-review cases against the real AI service. Negative checks (reverted): gateway DLP removed → gate #17 fails; metadata allowlist check removed → token-at-rest test fails; untrusted data in the system role → 205 injection tests fail.

**Known debt:** per-process assessment budget (ADR-0026); `unreviewedRequirements` is AI-reported (Core checks ids, not completeness); Core holds a database connection during the runtime call; single certificate thumbprint for token binding; a full batch can exceed 500 tool calls per segment (more resumes needed); `SessionFlowTest.uninvitedUserIsDenied` failed once in a full run and passed on rerun (cause not yet found).

**Open:** Bedrock enablement (B-03); KMS for checkpoint keys and token signing (1.7); remaining graphs and the LLM trace store; how AI verification results count towards G5 (B-02).

### Increment 1.6a — Core internal tool API: OBO tokens, agent runs, Phase 1 tools, tool-abuse gate: **Implemented (2026-12-09)**

| Item | Result |
|---|---|
| Decisions | ADR-0018 amendment 1 (approved 2026-12-08); ADR-0003, 0018, 0028, 0029 status lines corrected to Approved (Checkpoint B) |
| Tool listener | Fourth connector, TLS 1.3, AI service certificate from the internal CA; `/internal/tools/**` only; shared TLS code with the pipeline listener |
| OBO tokens | Ed25519 JWS (JDK; ES256 since 2026-12-24), bound to tenant, membership, scope, assessment version, thread, graph, tools, segment and the AI service certificate; 15 minutes; `refresh_obo` never widens |
| Runs | Flyway V13 (`agent_run`, `agent_tool_call`, scope-decision source and citations, `verification_result`); `startAgentRun`, `getAgentRun`, `resumeAgentRun`, `cancelAgentRun`; runtime called after commit through the `AgentRuntime` port |
| Tools | 11 Phase 1 tools; proposals only, AI-sourced and attributed; envelope, idempotency, caps and limits; every call audited without content |
| Guardrails | New guard G16: every AI conclusion escalates to an assessor; AI proposals never override a person's decision or review (`STATUS_HUMAN_OWNED`) |
| Gate #16 | 65 cases, all refused, audited, and leaving both tenants' state unchanged |
| Security review | `review/SECURITY_REVIEW_INCREMENT_1.6a.md`: review (1 high, 4 medium, 5 low), re-review (1 medium, 3 low), all fixed; final check: nothing blocking |

**Commands and results:** `make ci` → exit 0 (on top of the 1.5c-1 follow-ups `7f3a3fe` and `c3db7dd`): backend 371, SDK 44, evidence-collection 135, ai-orchestrator 1 (+1 skipped), frontend 1; 0 failures; Gitleaks clean; licence gate 814 / 0; Mermaid 42/42. Negative checks (reverted): tool-in-token check removed → suite fails; certificate-binding check removed → suite fails.

**For 1.6b (the Python side must match):** AI service certificate subject `ai-orchestrator`; tokens held only in memory per thread, refreshed before expiry; `X-Run-Thread-Id` and `Idempotency-Key` on every call; the HTTP `AgentRuntime` client must report every failure as `AgentRuntimeUnavailable` and be added to `AgentRuntimeContractTest`; the abuse table can be replayed by the adversarial fake model.

**Open:** how AI verification results may count towards G5 (with B-02); KMS signing and certificate issuance (1.7).

### Increment 1.5c-1 — Evidence pipeline end to end (local), ClamAV, malicious-file gate, mTLS intake: **Implemented (2026-12-08)**

| Item | Result |
|---|---|
| Decisions | ADR-0010 amendment 3 (approved 2026-12-07); ClamAV licence exception (`clamav/clamav-debian:1.5.1`, pinned by digest, separate process; `ci-cd/licence-exceptions.json`); release gate #28 (malicious-file handling) added to the Phase 1 exit criteria |
| Pipeline | `psc_evidence.pipeline`: ports with local implementations; scan (single-pass hash and clamd stream, pinned `clamd.conf`), parse (child process with limits, text formats and zip, archive and type checks), DLP (1.5a engine); hash re-checked at each stage; retries, dead letters with alerts, clean-up and start-up sweep; input cap equal to the 200 MiB upload limit |
| Core intake | Pipeline listener: TLS 1.3, client certificates from the single pipeline CA mapped to scanner, parser and DLP identities; each identity reports only its own stage; original-hash check on acceptance and rejection; `/internal/**` unreachable from the other listeners. Contract: `architecture/api/INTERNAL_PIPELINE_CONTRACT.md` |
| Gate #28 | 44 generated items, 100% stopped at the expected stage, nothing reaches DLP, Core or storage, nothing left behind |
| End to end | Java test running the Python stages, real ClamAV and Core over mTLS: clean CSV accepted; PAN redacted; track data rejected (hash only); EICAR rejected at scan |
| Security review | `review/SECURITY_REVIEW_INCREMENT_1.5c-1.md`: Core side (4 medium, 6 low) and Python side (2 high, 4 medium, 6 low; re-review nothing blocking), fixed or recorded |

**Commands and results:** `make ci` → exit 0: backend 342, SDK 44, evidence-collection 130, ai-orchestrator 1 (+1 skipped), frontend 1; 0 failures; Gitleaks clean; licence gate 814 / 0; Mermaid 42/42. Negative checks (reverted): ratio limit removed → gate 43/44; scanner bypassed → gate 33/44; identity check removed → Core test fails.

**How it was built:** the Python pipeline by a subagent of the main session; the Core listener in a parallel session ("1.5c-1: Core mTLS pipeline intake listener"); both in this branch.

**Not in 1.5c-1 (1.5c-2):** S3 presigner and buckets, SQS with message binding and de-duplication, Fargate parser task with isolation verified (gate #28 infrastructure part), PDF/Office and OCR after a Docling evaluation, signed `Content-Type`, distinct "ahead/behind" refusal codes, NFR-PERF-08. **1.7:** pipeline network policy, certificate issuance and revocation.

### Increment 1.5b — Core evidence module: uploads, intake, evidence facts: **Implemented (2026-12-07)**

| Item | Result |
|---|---|
| Decisions | ADR-0010 amendment 2 (approved 2026-12-07): `createUpload` requires an assessment; the pipeline intake is a Java interface first (HTTP and mTLS in 1.5c); storage behind a port (S3 in 1.5c) |
| Data | Flyway V11: `evidence_upload` (one-time stages), `evidence_record`, `evidence_version` (immutable), `evidence_mapping` (append-only); FORCE RLS; triggers tie versions and mappings to an accepted upload; definer functions `evidence_upload_tenant` (active tenants only) and `lock_requirement_status` (caller's tenant) |
| API | `createUpload` (assessment and 1–50 requirements; replay presigns again, 409 after the upload left `created`), `getUploadStatus` (internal stages mapped to the API values), `getEvidenceRecord` (`evidence-record.schema.json`) |
| Intake | `evidence.EvidenceIntake`; tenant from the upload row via `SystemContext` (no user, no roles); one-time transitions, refusals audited; DLP rule-set version and object-key checks; acceptance creates record, version, mappings, moves evidence collection to `partially_collected` (`transition.CoreTransitions`), audit and outbox |
| Guards | `EvidenceFacts` reports accepted evidence (ids, trust, contributors). G2 treats empty facts as not evaluable; G2/G8 and the Core-sourced transition require cited evidence to be the requirement's own; review approvals carry the escalated evidence |
| Security review | `review/SECURITY_REVIEW_INCREMENT_1.5b.md`: review (4 medium, 7 low), re-review (1 medium, 3 low, 1 info), all fixed; final check: nothing blocking |

**Commands and results:** `make ci` → exit 0: backend 326, SDK 44, evidence-collection 30, ai-orchestrator 1 (+1 skipped), frontend 1; 0 failures; Gitleaks clean; licence gate 814 / 0; Mermaid 42/42. Negative checks (reverted): stage-order check removed → one-time test fails; rule-set version check removed → acceptance test fails. Concurrency tests: same upload twice, two uploads for one requirement.

**Requirements touched:** FR-ING-09 (upload record, server-generated keys; storage in 1.5c), FR-PROV-01 (core provenance), FR-PROV-03 (transformations recorded), FR-ASM evidence collection status (partial), guards G2/G3/G4/G8/G15 with real evidence.

**Not in 1.5b:** the HTTP intake and service identity, S3 and quarantine buckets, scanner, parser, the DLP stage (1.5c); evidence requests and `collected` (evidence planning); fact extraction (1.6); re-upload as a new version.

### Increment 1.5a — DLP engine, seeded corpus gate, log scrubbing: **Implemented (2026-12-07)**

| Item | Result |
|---|---|
| Decisions | ADR-0010 amendment 1 (approved 2026-12-07): own engine and rule set instead of Presidio for Phase 1 (`review/EVALUATION_DLP_ENGINE.md`); ADR-0010 status corrected to Approved (Checkpoint B, D-03) |
| Rule set | `libs/psc-dlp/src/psc_dlp/rules/dlp-rules.json`, schema `psc-dlp-ruleset/1` (`architecture/schemas/dlp-ruleset.schema.json`), version 1.0.0, 23 rules in 13 categories; bounded patterns only; released versions recorded with their digests |
| Engine | `psc_dlp`: `scan_text`, `scan_structured`; normalisation with offset map; validators (Luhn and issuer, track, JWT, entropy, ISO 8583, BER-TLV); redact or reject; decoded scan for URL and HTML encodings; results never carry values; fails closed. Python standard library only |
| Core | Rule file packaged into the jar; `ScrubbingEncoder` scrubs every log line (`logback-spring.xml`); new assessments pin `dlpRecogniserVersion` |
| Gate | Seeded corpus generated at test time: 1,115 items, 0 missed, 0 under another category; 720 clean documents, 0.69% false positives (limit 1%). Report in `libs/psc-dlp/build/dlp-corpus-report.json` |
| Security review | `review/SECURITY_REVIEW_INCREMENT_1.5a.md`: three rounds (3 high, 6 medium, 2 low; then 1 high, 3 medium, 3 low; then 1 high, 2 medium, 2 low), fixed or recorded as residuals in ADR-0010 amendment 1; final check |

**Commands and results:** `make ci` → exit 0 (lint incl. ruff and strict mypy, tests, packs, Gitleaks with no new allowlist entry, Semgrep, Trivy, licence gate 814 / 0 not allowed, SBOMs, Mermaid 42/42): backend 297, SDK 44, evidence-collection 30, ai-orchestrator 1 (+1 skipped), frontend 1; 0 failures. Negative checks (reverted): PAN validator disabled → gate fails; EMV rule removed → gate fails; retry-inside removed → gate fails; scrubbing encoder removed → 2 Core tests fail.

**Requirements touched:** FR-ING-04 (engine and corpus; the pipeline stage is 1.5c), FR-ING-05 (Core logs; other stores with their increments), NFR-PRV-02 (partial), release gate #2 (corpus part).

**Not in 1.5a:** the DLP stage in the pipeline, the Core service interface for reports and notifications (1.5b), OCR and embedded content (parser, 1.5c), allowed truncation formats (B-01/HLD-O9).

**Open for 1.5c (recorded, not changed):** OCR placement (ADR-0010 rev 3 vs diagram D10); the HTTP intake operation and its mTLS identity; the malicious-file corpus is not defined as a gate; ClamAV (GPL-2.0) against the licence gate needs an exception decision; Docling and ClamAV evaluations.

### Increment 1.3c — Admin listener, workforce identity, two-person admin requests: **Implemented (2026-12-02; commit `9df5935` + re-review 2 follow-up)**

| Item | Result |
|---|---|
| Decisions | ADR-0034 (second port in Core, workforce OIDC, roles from IdP groups, operator step-up, two-person admin requests, `psc_admin`, pack command dev/test only) and amendment 1 after review: operator activation by a different platform_admin with a one-time IaC bootstrap, separate admin session store, tenant writes only through definer functions, atomic approvals |
| Core | Flyway V7 (operators, status and bootstrap, operator credentials and challenges, admin requests and idempotency, admin sessions, definer provisioning functions, domain-uniqueness trigger, listener-tagged login requests, column grants); `identityaccess` (admin connector, isolation filter, admin security chain, admin session filter and store, operator sign-in and context, shared WebAuthn checks, operator step-up, enrolment, activation); `admin` module (requests, decisions, controller); `packregistry` administration (joined transactions, two-operator SoD and attribution); `tenancy` provisioning |
| Contract | Admin auth, operator, request/decision, pack, tenant and activation operations (`adminInstallPack` replaced by the request/approve pair; `adminProvisionTenant` returns 202); `Operator`, `AdminRequest` schemas; events `tenant.provisioned`, `identity_provider.domains_changed` |
| Security review | `review/SECURITY_REVIEW_INCREMENT_1.3c.md`: 1 high, 8 medium, 10 low, 4 info. H1, M1, M3 fixed after product-owner approval; M2, M4, M7, M8 and the low items fixed; M5 fixed after approval (ADR-0033 amendment 1: namespaced pack principals, pack format v0.3); M6 interim control in Core (`PackAdminRoleGuard`: start-up refusal and 5-minute re-check; command pinned to `psc_pack_admin` and excluded from the boot jar); IaC part in 1.7. Independent re-review: H1/M3/L7 were partial; follow-up fixes (approved roles, bound activations, enrolment lock, hardened definer functions, token-bound idempotency, fail-closed session-store check, and low items) made; re-review 2 found one medium (multi-key activation) and low items, fixed (Flyway V8) |
| M6 follow-up | ADR-0034 and ADR-0033 amendment 2, approved 2026-12-02. Flyway V9: `psc_admin` loses direct pack writes; `admin_pack_*` definer functions need a per-transaction write grant (`admin_begin_pack_write` for two-person requests, closing the request as the decider; `admin_begin_pack_action` for single-operator actions); owner-written audit per grant, per tenant entitlement change and per source-register entry change. Core re-verifies each pack version (bundle digest, Ed25519 signature against the trust store, derived rows; `PackIntegrity`, `PackRows`) before pinning, rule use, transitions and scope proposals; only shipped rules runtimes are pinned. Migrations as a job (`MigrateMain`, `migrateJar`); outside local/test Core refuses Flyway, owner credentials, owner-like roles and an older schema (`SchemaVersionCheck`). `PackAdminRoleGuard` allows only `psc_owner` as writer, checks TRUNCATE, the grant table and gate EXECUTE. Independent review (2 medium, 8 low) and two re-reviews; all findings fixed or recorded; final check found no regressions |
| Blocked-pack assessments | ADR-0033 amendment 3 (approved 2026-12-05): an assessment pinned to a version that fails verification can be read, listed (`integrityFailed` on the summary) and cancelled; every other change, completion and export stay refused. Failures cached one minute and logged once per key. Independent review: 1 medium, 2 low fixed. `make ci` → exit 0: 328 tests, 0 failures (backend 284, SDK 44); Gitleaks no leaks; licence gate 814 / 0; Mermaid 42/42. Negative check (reverted): pack check put back before cancellation → the new test fails. Test fixes: `NoPackSpecificCodeTest` skips OS metadata files (`.DS_Store`); `SecurityReviewFixesTest` owner-lock check limited to open versions (closed ones hit the immutability trigger first, order-dependent). Known intermittent: one passkey enrolment CSRF 403 in `AssessmentLifecycleTest` set-up, not reproduced in two reruns (fixed 2026-12-07, see next row) |
| Membership validity and clock steps | Root cause of the intermittent sign-in 403: the test database clock (Colima VM) stepped back about 50 ms, so a membership created at sign-in looked not yet valid and `TenantContextFilter` ended the session. ADR-0028 amendment 1 (approved 2026-12-07), Flyway V10: an immediate grant (`valid_from <= created_at`, `created_at` at most 5 s ahead) is active from creation; future-dated grants unchanged; `created_at` set by the database and immutable (trigger). Applied in Core and in `user_memberships`, `guest_invitation_usable`, `approve_step_up_recovery`. `MembershipValidityTest` (4). Negative check (reverted): old predicate in Core → the clock-step test fails. Independent review: 2 medium (writable `created_at` with unbounded allowance: fixed; revoked membership briefly active after a step: recorded residual), lows fixed or recorded; re-review: M1 closed, 2 low fixed. Three full backend runs 288/288 with no failures (the 403 had appeared within one or two runs before); `make ci` → exit 0: 332 tests, 0 failures (backend 288, SDK 44) |
| Tooling | `tools/licence-gate`: `tar` pinned to 8.0.2 through npm `overrides` (16 HIGH CVEs in 7.5.24; licence unchanged, BlueOak-1.0.0), approved 2026-12-02 |

**Requirements touched:** FR-IAM-09 (workforce IdP, admin listener), FR-PACK-03/04/09/10 (two-person install and withdrawal, advisory, entitlement, source sync), FR-TEN-01 (provisioning, partial: cells, keys and quotas in 1.7), FR-TEN-06 (partial); review 1.4 M6 operator-identity part closed.

**Commands run and results:** `make ci` (lint, tests, packs, Gitleaks, Semgrep, Trivy, licence gate 814 packages / 0 not allowed, SBOMs, Mermaid 42/42): 306 tests, 0 failures (SDK 44; pack separation 3; pack role guard 3; admin listener 6, admin operations 12, admin concurrency 3, pack command 1).

**Negative checks (run once, reverted):** port check removed from the isolation filter → the path-isolation test fails; self-approval allowed in the service → the two-person test fails (the database CHECK still refuses it, as a 500); idempotency reservation ignored → the idempotency race test fails (6 actions); list comparison of key ids restored → the multi-key activation test fails; fail-closed e-mail check removed → the unverified-operator tests fail. M5 change reviewed independently (one medium, five low, all fixed or recorded).

**M6 follow-up commands and results:** `make ci` → exit 0 (lint, tests, packs, Gitleaks, Semgrep, Trivy, licence gate 814 / 0 not allowed, SBOMs, Mermaid 42/42): 327 tests, 0 failures (backend 283, SDK 44; new: pack write gate 10, pack integrity 6, schema version check 5). `bootJar` verified without `MigrateMain` and `PackOperatorMain`; `migrateJar` with `MigrateMain` and the migrations. Negative checks (reverted): no-grant refusal removed → 2 gate tests fail; signature step skipped → 2 integrity tests fail.

**Not run / not covered:** concurrency and timeout behaviour of approvals (pool exhaustion, idle-in-transaction kill); manual browser run of the admin portal (no admin UI yet); Jenkins server run.

**Stays for 1.7:** ALB/WAF/IP rules for the admin hostname; KMS-signed tokens; IaC-managed trusted pack keys and artifact bucket; `psc_pack_admin` NOLOGIN in IaC with `psc.db.role-admin`, a post-apply role assertion job, a deployed-environment database marker; the Jenkins/Kubernetes job that runs `migrateJar` before each deployment, and no owner secret in Core pods; refusing the `local`/`test` profiles in deployed environments; `psc.admin.bootstrap-subject` from IaC; role limits for `psc_admin`.

**Open items:** whether pack audit details should hold operator ids only instead of verified e-mails (privacy owner); `workforce:` principals not bound to an issuer; I2 architecture rule for `OperatorContextHolder.bind`; a stolen `psc_admin` credential defeats the two-person rule (protect it with IaC, 1.7), though it can no longer bring unsigned pack content into use; one operator can unblock a source-register entry; `pack_write_grant` has no purge; `GET /packs` lists versions without re-verifying them; concurrency coverage for the decider lock (N-L3) and database-error rollback (N-L5) is by code review only.

**Next:** commit on request.

### Increment 1.3b — Tamper-evident audit (Merkle batches, anchors, verifier): **Implemented (2026-12-01)**

| Item | Result |
|---|---|
| Decisions | ADR-0017 amendment 1: xid8 snapshot-horizon batches; format `psc-audit-v1` (per-field HMAC salts, epoch-microsecond timestamps, RFC 6962-style tree, chained roots); roles `psc_audit` and `psc_audit_verifier`; local write-once anchors until 1.7; verifier command with liveness checks |
| Core | Flyway V6 (salt/txid/timestamp stamped by trigger on the four audited tables, `audit_batch`, role policies and grants, TRUNCATE guards); `audit/internal/merkle` (format, streaming tree, batcher with its own scheduler and connection, local anchor store, verifier, `AuditVerifierMain`); `auditVerify` Gradle task and `make audit-verify` |
| Security review | `review/SECURITY_REVIEW_INCREMENT_1.3b.md`: 1 high, 5 medium, 9 low, 6 info fixed or recorded; re-review 1 found N1/N2 (medium) and six low/info items, fixed; re-review 2 found six low items and info notes, fixed (no third independent pass) |

**Requirements touched:** FR-PROV-04 (partial: audit, status and lifecycle history), NFR-SEC-06/07 (tamper evidence; Object Lock in 1.7), gate 7 (verifier part; 30-day zero-mismatch evidence needs the deployed verifier).

**Commands run and results:** `make ci`: 276 tests, 0 failures (SDK 43; Core 233, of which Merkle unit 9, integration 18, anchor store 3); licence gate 817 packages / 0 not allowed; Mermaid 42/42.

**Negative checks (run once, reverted):** stamping trigger on `audit_event` removed → the salt/txid test fails; chain-link check removed from the verifier → the tamper test fails; old cap comparison restored → the oversized-transaction test fails.

**Stays for 1.7:** S3 Object Lock anchors in the log-archive account (restrict `PutObject`, alert on others), the verifier in that account on a read replica with daily scheduling and alerts, pgaudit to Firehose, SCPs against log deletion, the batcher as its own deployment, idle-transaction and prepared-transaction limits in IaC.

**Open items:** batcher connection must be direct or session-pinned (no transaction-mode pooler); IaC role limits (idle and transaction-age limits for every login role, `psc_audit` statement/lock timeouts, `max_prepared_transactions = 0`) before production; tenant-deletion redaction procedure (format ready); coverage of `review_task` and `scope_decision` rows (decisions are covered through their audit events).

**Next:** the admin listener (1.3c).

### Increment 1.3 — Assessment lifecycle, guarded transitions G1–G15, review queue: **Implemented (2026-12-01; commit `7b982a0` + re-review follow-up)**

| Item | Result |
|---|---|
| Decisions | ADR-0025 amendment 1: guarded human lifecycle transitions with Core-computed exit predicates; testing and evidence collection Core-only; minimal scope decisions; ESCALATE targets; ETags; review task fields and assignment; fail-closed ports; pins (`null` until 1.5/1.6); G12 blocking list; migration via `migration_approval` |
| Core | Flyway V5 (assessments, versions, pins, requirement status written only through definer functions with history, proposals, lifecycle history, scope decisions, review tasks; immutability and append-only triggers); `transition` (guard engine, one class per guard, transition service, proposals, acceptance with step-up and SoD); `assessment` (create, lifecycle, completion, coverage, version export, scope decisions, new versions and migration); `review` (queue, assignment, decisions with step-up/If-Match/SoD, expiry); advisories create tenant review tasks from the operator command |
| Public APIs | `identityaccess.Members`, `identityaccess.StepUp`, `packregistry.PackCatalogue`, `tenancy.ProductDirectory.productOfEnvironment`, `transition.{RequirementStatuses, Guardrails, VersionLookup, EvidenceFacts, Verifications, TestRecords, ClosureEvidence}`, `review.{ReviewTasks, ReviewOutcomes}` |
| Contract | 16 operations implemented; new `transitionAssessmentLifecycle`, `assignReviewTask`, `proposeScopeDecision`; `StatusProposal` without testing/evidenceCollection; If-Match on acceptance, completion, decisions, assignment; `ReviewTask`, `ScopeDecision`, `AssessmentSummary`, `TransitionVerdict` fields; step-up body `{ifMatch, request}` for If-Match operations; schema pins nullable; new event types |
| Security review | `review/SECURITY_REVIEW_INCREMENT_1.3.md`: 4 medium, 11 low, 4 info fixed or recorded; independent re-review verified all and found N1 (medium, lock order) and five low items, all fixed |

**Requirements touched:** FR-ASM-01…04, -06, -07; FR-GRD-02/03/06; FR-REV-01 (core queue; delegation and escalation later), FR-REV-03; FR-VAL-06 (acceptance; Satisfied unreachable until 1.5); FR-PACK-10, -11; FR-IAM-05 (reviews, acceptance, migration); FR-COV-01/02 (requirement counters; evidence and test counters in 1.5/Phase 4); gates 19 and 20.

**Exit evidence:** guard suite G1–G15 passes (`GuardSuiteTest`, 39); end-to-end SDS-1 run to an immutable completed version; migration on SDS-2 leaves the prior version unchanged.

**Commands run and results:** `make ci` (lint, tests, packs, Gitleaks, Semgrep, Trivy, licence gate 817 packages / 0 not allowed, SBOMs, Mermaid 42/42): 246 tests, 0 failures after the re-review follow-up (SDK 43; Core 203, of which guard suite 39, lifecycle 6, review/migration/isolation 8, review fixes 11, schema guard 9).

**Negative checks (run once, reverted):** G7 removed from the engine → four G7 tests and the end-to-end test fail; closed-version trigger on `requirement_status` dropped → the gate-20 database check fails.

**Stays fail-closed until later increments:** Satisfied (no evidence until 1.5; verification for critical requirements until 1.6); remediation closure approval (closure evidence, Phase 2); blocked findings (Core test records, Phase 4); lifecycle predicates `plans_saved`, `collection_attempted`, `verifications_recorded`, `draft_report` are recorded as `not_yet_available`.

**Approved 2026-12-01 (CLAUDE.md §10):** version-bound ETag formats and the `{ifMatch, request}` step-up body (ADR-0025 amendment 1, ADR-0032 §4), added after review findings L1/L2.

**Open items:** a concurrency test for the lock order (N1); expert review of the G8/G9/G13 term lists; a dedicated owner role for the two cross-tenant functions (with the IaC roles); report issuance must enforce per-requirement acceptance (I3); review delegation and conflict declarations.

**Next:** audit Merkle batching (1.3b), then the admin listener.

### Increment 1.4 — Pack registry, SDK/CLI, CEL rules runtime, signing (built before 1.3): **Implemented (2026-12-01)**

| Item | Result |
|---|---|
| Decisions | Order swap 1.4 → 1.3; ADR-0033 (pack registry implementation, rev 1 after review); ADR-0007 amendment 1 (cel-java 0.15.0, facts and table conventions, deterministic limits instead of a wall-clock budget) |
| SDK and CLI | `compliance-pack-sdk/` (Java 25, composite build into Core): schema validation (networknt 3.0.9, offline), cross-reference checks, source register, licensing mode, approvals with author exclusion, syntax-tree lint, regression tests, canonical bundles, Ed25519 signing; `psc-pack` (init, validate, lint, test, compat, bundle, diff; exit 0/1/2; JSON reports); dev-only `psc-pack-sign` |
| Packs | SDS-1 (all 11 rule types) and SDS-2 (reference-only licensing) — synthetic; machine-readable source register (PCI sources blocked) |
| Core | Flyway V4 (platform pack tables, entitlements, rule evaluations); audited operator command (install, advisory, withdraw, entitle/revoke, sync-sources) as `psc_pack_admin`; `GET /packs`; `RuleEvaluations` with pinned runtime versions and recorded evaluations |
| Contract | `PackSummary` advisories; `rule.schema.json` fact-path patterns; `evidence-definition.schema.json` `factKey`; `common.schema.json` `approval.authoredBy` |
| CI | `make packs` (Jenkins stage), SDK in lint/test/SCA/licence gate/SBOM, Claude post-edit `psc-pack validate`, Gitleaks rule for Ed25519 private keys |
| Security review | `review/SECURITY_REVIEW_INCREMENT_1.4.md`: 6 medium, 12 low and test gaps fixed and re-tested; M6 partly a pre-production blocker |

**Requirements touched:** FR-PACK-01…09, -11 (FR-PACK-10 advisory state; flagging assessments in 1.3); FR-RULE-01…06 (FR-RULE-05 linking to findings in 1.3); gate 18 static part (full compat and gate 19 migration with 1.3).

**Exit evidence:** SDS-1 and SDS-2 validate, bundle, sign, install, enumerate and evaluate their rules with no pack-specific code (`NoPackSpecificCodeTest`); "assesses" completes in 1.3.

**Commands run and results:** `make ci` (lint, tests, packs, Gitleaks, Semgrep, Trivy, licence gate 817 packages / 0 not allowed with the approved re2j and Bouncy Castle exceptions, SBOMs, Mermaid). SDK 43 tests; Core 137 tests (pack registry 11, schema guard 9, and the 1.2/1.2b suites).

**Negative checks (run once, reverted):** signature verification disabled → tamper test fails; source-register check removed → blocked-source test fails.

**Pre-production blocker (review 1.4 M6):** pack trust currently rests on one operator (operator-supplied trusted keys and artifact directory, self-asserted identity). Closed by the admin listener with workforce identity, IaC-managed trusted keys and artifact location, and the KMS signing service (1.7).

**Observed once, not reproduced:** two 1.2 tests returned 403 on a CSRF-protected POST in one full run; later runs green; assertions now print the response body if it recurs.

**Next:** increment 1.3 (assessment lifecycle and guards G1–G15 on real packs), then audit Merkle batching, then the admin listener.

