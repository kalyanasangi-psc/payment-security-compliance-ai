# Coverage of the requirements and commercial backlog

| Field | Value |
|---|---|
| Status | For the product owner. An assessment only: no requirement, decision or program was changed |
| Date and version | 2026-12-30, `main` at `0490835` (after M9) |
| Updated | 2026-12-30 with the first measurement of the real AI model ([method and results](../../ai-orchestrator/evals/README.md)): NFR-AIQ-02, 06, 09 and 13 went from "not measured" to "partly". Updated the same day with A2: FR-REV-04, FR-VAL-02 and FR-SCOPE-05 went from "partly" to "met locally". The [architecture matrix](ARCHITECTURE_CONFORMANCE_MATRIX.md) and its check by Codex moved FR-IAM-05, FR-ING-04 and FR-GRD-06 back to "partly" and added A5 and Z7. Updated 2026-12-31 with A1: FR-SCOPE-04 is "met locally"; and with A5: so is FR-ING-04 |
| Compared with | Master requirements v1.2 through the 193 functional requirements (FRS), 73 non-functional requirements (NFRS), the 28 release gates and the 29 product acceptance criteria |
| Every requirement | [`COVERAGE_MATRIX.csv`](COVERAGE_MATRIX.csv): state, what exists with file or test, what is missing, backlog item |

## 1. Result in short

- **The product works from start to end on one computer, with invented standards.** `make local-check` passed on this version with 233 checks.
- **It cannot be sold yet.** Three things are missing: real standards, a hosted installation, and several functions a pilot customer needs.
- **Of the 193 functional requirements, 90 are met locally, 83 partly, 18 not at all.** One needs AWS and one is blocked by usage rights.
- **The real AI judged 45 of 45 invented examples correctly** and followed none of 6 hidden instructions. The examples are short and our own. Qualified reviewers have not checked them, so this does not release the AI.
- **What is left is about 92–146 pull requests.** That is about 270–440 hours at the pace so far, without waiting times. Licences, reviewers, AWS and independent tests set the calendar, not the programming.

| | Met locally | Partly | Not built | Not measured | Needs AWS | Blocked outside | Total |
|---|---|---|---|---|---|---|---|
| Functional requirements | 93 | 81 | 17 | — | 1 | 1 | 193 |
| Non-functional requirements | 9 | 34 | 6 | 17 | 3 | 4 | 73 |
| Release gates | 5 | 11 | 1 | 1 | 1 | 9 | 28 |

"Met locally" means that the code exists and an automated test or a screen shows it on invented data. "Partly" is meant strictly: often most of it works and one part is missing. Do not turn these counts into one percentage, because the requirements differ widely in size.

**By part of the master requirements** (a requirement can count in several parts; 13 come only from later decisions):

| Part | Met locally | Partly | Not built or blocked |
|---|---|---|---|
| 1 Vision, 2 Standard packs, 3 Architecture | 13 | 8 | 0 |
| 4 Core engines | 23 | 14 | 4 |
| 5 AI workflow | 13 | 13 | 0 |
| 6 Knowledge and rules | 14 | 8 | 0 |
| 7 Evidence collection | 3 | 6 | 5 |
| 8 Security testing | 5 | 12 | 2 |
| 9 Security and guardrails | 21 | 17 | 1 |
| 10 Portals and commerce | 7 | 9 | 1 |
| 11 Reports and continuous compliance | 4 | 5 | 1 |
| 12 Data and APIs, 15 Release gates | 4 | 2 | 0 |

Parts 13, 14 and 16–18 describe how the product is developed and have no functional requirements of their own.

## 2. Acceptance criteria of the product

Fifteen of the 29 are met locally, 12 partly, one not, one is blocked.

| State | Criteria |
|---|---|
| **Met locally** | 02 choose standards · 05 editable architecture and data flow diagrams · 06 scope: decided per component with its data flows, exclusions with evidence and approval · 07 applicability · 08 every requirement and testing procedure is planned and counted · 09 evidence requirements with owner and component · 16 test coverage · 18 missing evidence is not a failure · 20 repairs · 21 traceable reports (5 of 20 types) · 22 assessors review · 23 evidence for several standards · 25 old assessments keep their versions · 27 no unauthorized tools · 28 unsupported conclusions are stopped |
| **Partly** | 01 onboarding: products yes, a new company only through an interface without screens · 03 the AI reads chat and documents and proposes the architecture, not yet measured with the real model · 04 environment profile: fixed per assessment, with the facts the standard asks for only · 10 test planning lacks fields and ignores existing reports · 11 GitHub and Jenkins only, tried on our imitations · 13 import of SARIF, Trivy and CycloneDX, and ZAP · 14, 15 tests run isolated, but only against our practice website · 17 contradictions only within one question · 19 second opinion is started by hand · 24 a new pack works, shown with invented standards only · 26 isolation is tested by us, not independently |
| **Not met** | 12 analysis of cloud settings |
| **Blocked** | 29 expert-reviewed regression tests (B-01, B-02) |

## 3. What is incomplete

**Largest gaps in functions**
- **Architecture.** No model reads pictures of diagrams, and a change finds only the requirements whose link the pack names.
- **AI.** 7 of the 15 planned agents have an AI step: discovery, scope, applicability, validation, verification, gaps and repairs. The last two share one step with validation. Planning, collection, cross-checking, documents, reporting and continuous compliance have none. A person starts each AI step.
- **Payment analyzers.** None of the 16 exist.
- **Evidence planning.** The AI does not suggest anything for the plan and writes no drafts.
- **Data lifecycle.** There is no signed export, no closing of a company account and no deletion of evidence after its retention period.
- **Operators.** All operator functions work only through the interface, without screens. Support access and the list of sub-processors do not exist.
- **Reports.** 5 of 20 types. No Word. Official result terms are in the packs but are not used.
- **Contract.** 8 of 190 described operations have no program behind them: support access (3), signed export (2), chat stream (2), intrusive tests (1).

**Defects found on the way**
- ~~Scope categories of PCI DSS are fixed in the screen, the interface and the database.~~ Closed with A1: they come from the standard.
- ~~Three step checks never stop anything: plans saved, collection attempted, verifications recorded.~~ Closed with A2.
- ~~A rejection without a reason is accepted by the server.~~ Closed with A2, also for judgements whose reason was only blanks.

## 4. Simulated or local only

| Part | Today | Needed for customers |
|---|---|---|
| AI model | Simulated by default; Claude through Anthropic's API allowed locally with invented data | Bedrock: adapter written, switched off, no prices, library missing |
| Sign-in | Sample people on a mock server | Cognito and company sign-in |
| Encryption and signing keys | Files on this computer | KMS, one key per company |
| Files | Folder | S3. The evidence service has an adapter, Core has none |
| Events | Queue in the database | SQS |
| Email | Written to a folder | SES |
| Connected systems | Our imitations of GitHub and Jenkins. The real connectors have never met a real system | A trial with real test accounts |
| Security tests | Our own practice website, containers on this computer | Separate testing account, proof of ownership, legal template |
| Standards, control library, qualifications, plans, prices | Invented | Licences, reviewers, real prices |

The virus scanner, text recognition, the PDF and Office reader, the search, PostgreSQL and OWASP ZAP are real.

**Core and the AI service refuse to start outside `local` and `test`.** That is deliberate: the hosted versions of these parts are not written yet.

## 5. Dependencies of production

| Dependency | State | Who |
|---|---|---|
| B-01 rights to the PCI standards | Open. The files are there, the right to use them is not confirmed | Owner, legal |
| B-02 two qualified reviewers per standard | Open | Owner |
| B-03 AWS regions | Europe first; exact regions open | Owner |
| AWS account, budget, person in charge | Open, AWS paused | Owner |
| Infrastructure code | 17 modules, tested without AWS, never applied. Missing: cluster, edge, sign-in, certificates, outgoing proxy, monitoring, email, company keys, testing account, the files that join the modules | Development |
| Images | Parser and test containers only. None for Core, the AI service, the evidence workers and the testing service | Development |
| B-05 legal template for security tests | Open | Owner, legal |
| B-06 source of the control library | Open | Owner |
| Licences of ZAP's image and Nmap, clearance of the open-source list | Open | Legal |
| Independent penetration test, isolation test, the platform's own PCI scope | Not started. Required before any real customer data (ADR-0027) | Outside firms |

## 6. Integrations

| Group | Works | Only as a file | Missing |
|---|---|---|---|
| Source code and CI | GitHub, Jenkins (practice only so far) | — | GitLab, Bitbucket, GitHub Actions in detail, GitLab CI, SonarQube, artifact stores |
| Cloud | — | — | All 22 AWS services |
| Scanners | OWASP ZAP, own TLS and header check (practice website only) | SARIF, Trivy, CycloneDX, and any tool that writes SARIF | Nessus and Burp formats, Nmap (licence), Greenbone, MobSF, Prowler |
| Documents | — | Upload | SharePoint, Confluence, Jira, Google Drive, ServiceNow |
| Business | — | — | Payment provider, webhooks |

## 7. Backlog

**How the effort is estimated.** M1 to M9 took 17 pull requests in 47 hours, so about 3 hours each, including planning, reviews and waiting for checks. Hours below are pull requests × 3 and mean Claude Code's working time. Groups A, B and E are similar to past work. C, D and F are less certain: nothing has ever run on AWS or been checked by a qualified assessor. Your time, reviewers, licences and outside firms are not included. The older figure of 375–580 person-months in `ESTIMATES.md` describes a human team and stays as it is.

### A. Now: acceptance test, AI measurement, findings of Codex — 6–7 pull requests, about 18–21 h

| ID | Work | Pull requests | Needs | Requirements |
|---|---|---|---|---|
| **A1** | **Done.** Scope categories come from the standard, not from the code | 1 | — | SCOPE-04 |
| **A2** | **Done.** Close small gaps: a rejection needs a reason on the server too; three placeholder step checks; missing address parameter answers 400; all outcomes selectable; test for both "revise scope" loops | 1 | — | REV-04, VAL-02, SCOPE-05 |
| **A3** | Real AI model: judgement and second opinion are **measured, targets reached**. Left: chat, scope and applicability suggestions, long documents, answer times, cost of a whole assessment | 1 | Your OK for the cost; one run of the present examples costs about $2.50 | NFR-AIQ-02, NFR-AIQ-04, NFR-AIQ-06, NFR-AIQ-09, NFR-AIQ-13, NFR-PERF-04 |
| **A4** | Fix what the acceptance test finds | 1–2 | Your acceptance test | — |
| **A5** | **Done.** Full data protection rules for file names, AI texts and reasons in Core; regular anchoring of the audit in the local product; the web check must look at the values of the script and frame headers, and at broken connections; the older messages about a refused pack repeat values of the pack in the operator audit (those of the scope categories no longer do) | 1 | — | ING-04 |
| **A6** | Left from A5, none of it blocking (all low): a loosely worded PIN in the assistant's own messages; no checksum of an AI tool call refused for prohibited data; findings of a scanner cleaned a second time in Core; a security test that ends incomplete keeps the findings it already has; the web check knows endings of two parts such as `co.uk`; the output of a failed leakage gate shows log lines (synthetic values only); a port clash in the Core tests (62 tests of four classes met another program on the port of our pipeline listener in one overloaded local run on 2026-12-31, green on repeat; `CollectionTest` failed that way once before); no limit on the size of a JSON request on the customer listener, and architecture versions are in no storage quota (at most 100 a day per environment); a part that a person entered has the source `customer_confirmation`, because the published format has no kind for "entered" (a change of the format needs approval); the database believes the program that a requirement is "not applicable", also without its approved review (ADR-0025 amendment 8); no unique index on the name of a component without regard to capitals; a reviewer of an exclusion sees the names of the files, not their trust level, date and validity; the number of a component that was taken out in an earlier saved version can be given to a new one, which a comparison then shows as changed instead of removed and added (its decisions are asked about again either way); `test_an_outage_of_core_loses_no_upload` waits with a lease of 2 seconds and failed once on a busy computer; from the AI's proposals of systems: a run does not say why it proposed nothing, and a rejected part is not proposed again from a newer source; a proposal saved meanwhile costs a person the unsaved draft; the limits of an AI tool call are checked in Core only, not again in the database; names of components are not encrypted for deletion; the cost of earlier proposals is not shown beside them; whoever confirms what the AI put in scope sends the decision without its version, so a newer "in scope" or a rejected exclusion of the same component is replaced (a waiting or approved exclusion is not: the database refuses); when an assessment that lent evidence replaces it in the same moment in which the borrowing one closes, the closed one may count one piece less (shown counters only, no result) | 1 | — | ING-04, TEST-12 |

### B. Before a pilot, no AWS needed — 26–38 pull requests, about 78–114 h

| ID | Work | Pull requests | Needs | Requirements |
|---|---|---|---|---|
| **B1** | Architecture model: components, data flows, boundaries; confirmed profile as a fixed version; diagrams with export; comparison; input for scope | 4–6 | — | 11 (see matrix) |
| **B2** | Evidence plan per requirement and testing procedure; interviews, observations, declarations; drafts that never count; all 16 coverage counters | 2–3 | — | 8 (see matrix) |
| **B3** | Whole assessment led by the AI: planning and report steps, cross-checking of evidence, automatic second opinion, one view of how a result came about; a large standard: one run stops after 57 of 230 requirements (500 calls), and then stays "running" for up to 30 minutes; the testing procedures of a requirement become part of the AI's judgement (today they reach the AI service, but not the model) | 4–6 | A3 first | 12 (see matrix) |
| **B4** | Operator portal: companies, standards, plans, qualifications, two-person requests, health and cost | 2–3 | — | ADM-01, ADM-04, NFR-COST-01, IAM-02 |
| **B5** | Signed export, retention rules, closing a company account with proof of deletion | 3–4 | Retention periods confirmed by legal | 7 (see matrix) |
| **B6** | Support access only with the company's approval and for a limited time; list of sub-processors with notice of changes | 1–2 | — | ADM-02, ADM-03, NFR-SEC-08 |
| **B7** | Test planning: requirement report, all fields, existing reports counted first; tool register with licence check | 2 | — | STP-01, STP-02, STP-03, STP-04, TEST-02, TEST-03 |
| **B8** | Reports: further types a pilot needs, Word, official result terms, rendering in a closed box, label for AI drafts | 2–3 | Official templates stay off (B-01) | REP-01, REP-03, REP-07, ASM-05 |
| **B9** | Review queue: assign, delegate, escalate; a declared conflict of interest stops an approval; mark other languages for a person | 1 | — | REV-01, IAM-05, DISC-04, NFR-UX-03 |
| **B10** | AI gateway: record of approved models, pinned prompts and settings, comparison with the last measurement, answers shown while written | 1–2 | A3 first | AI-06, GRD-07, NFR-AIQ-12, NFR-PERF-03 |
| **B11** | Quality and operations: metrics and traces, correlation ids, alerts, load tests, coverage figure, browser test and contrast in CI, API compatibility check | 3–5 | — | 28 (see matrix) |
| **B12** | Keep invented standards out of production. Today nothing technical stops one: it passes every check if it is signed with a trusted key, its source is in the register and two people install it. Proposal: a field `testOnly` in the pack manifest, which a production installation refuses | 1 | Your approval: it changes the shared pack format | PACK-04 |
| **B13** | Small gaps of AI-led assessments, from the security review: a rejected conclusion of the AI counts as judged in the progress; each refusal at a limit is written to the audit trail; no fair share between companies while many assessments are led; a catalogue with more than 50 procedures for one requirement is not refused early; remarks of the AI on evidence and tests are not marked as outdated after the architecture or the plan changes | 1 | P3 | FR-AI-03 |

### C. Hosting on AWS (paused) — 20–29 pull requests, about 60–87 h

| ID | Work | Pull requests | Needs | Requirements |
|---|---|---|---|---|
| **C1** | Hosted versions of the parts that are local today: key encryption, file storage, queue, email, sign-in, signing keys, Bedrock, secrets | 5–7 | Can be written and tested without AWS; you lift the pause | 12 (see matrix) |
| **C2** | Images of all services, start files for the cluster, signing, delivery pipeline | 4–5 | You lift the pause | NFR-SEC-10, NFR-SCL-01, GATE-24 |
| **C3** | Missing infrastructure: cluster, edge and firewall, sign-in, certificates, outgoing proxy, monitoring, email, company keys, copies in the second region, the files that join the modules | 8–12 | Exact regions; AWS account, budget, owner | ING-03, NFR-AVL-05, NFR-AVL-09, NFR-SEC-06, NFR-SEC-07, NFR-SEC-12 |
| **C4** | First installation, restore drill, load test, 30 days of verification | 3–5 | AWS costs start; an independent observer | 8 (see matrix) |

### D. Evidence and tests on customers' real systems — 19–32 pull requests, about 57–96 h

| ID | Work | Pull requests | Needs | Requirements |
|---|---|---|---|---|
| **D1** | AWS evidence: read-only roles in the customer's account, 22 services, 17 kinds of facts | 4–6 | An AWS account to test with | COL-03, COL-04 |
| **D2** | Connections: short-lived credentials, separate outgoing proxy, conformance test for every connector | 2–3 | C1, C3 | COL-01, COL-02, COL-08, COL-09 |
| **D3** | GitLab, Bitbucket, SonarQube, artifact stores; import of Nessus and Burp files; approval path for source code | 3–5 | Test accounts of the products | COL-05, TEST-12, ING-08 |
| **D4** | SharePoint, Confluence, Jira, Google Drive, ServiceNow (build only those customers ask for) | 2–5 | Test accounts; first customer's choice | COL-06 |
| **D5** | Security tests against customers' public systems: proof of ownership, testing account on AWS, platform-wide stop, approval of intrusive tests | 5–8 | B-05 legal template, tool licences, C3 | 13 (see matrix) |
| **D6** | Security tests in private customer networks | 3–5 | D5 | TEST-09, GATE-04 |

### E. Selling and running it — 9–14 pull requests, about 27–42 h

| ID | Work | Pull requests | Needs | Requirements |
|---|---|---|---|---|
| **E1** | Payment provider, invoices, contracts, test credits, feature switches; metering of tests | 2–4 | Prices and provider | COM-01, COM-02, NFR-SCL-04 |
| **E2** | Partners, resellers, laboratories | 2–3 | — | COM-03, ASR-01, ASR-04 |
| **E3** | Continuous compliance: remaining events, webhooks, due tests, comparison of versions, going back to an earlier version of a standard | 3–4 | — | 9 (see matrix) |
| **E4** | Knowledge: separate stores for testing, tools and expert knowledge; search by meaning | 2–3 | Embedding model and region | KNOW-01, KNOW-02, KNOW-03 |

### F. Real standards — 13–25 pull requests, about 39–75 h

| ID | Work | Pull requests | Needs | Requirements |
|---|---|---|---|---|
| **F1** | PCI DSS as the first real standard, with the analyzers it needs and the expert test set | 5–9 | B-01 licence, B-02 reviewers (reviewers: 4–8 person-months) | 17 (see matrix) |
| **F2** | Secure Software, Secure SLC, MPoC | 6–12 | B-01, B-02 (8–15 person-months) | — |
| **F3** | PCI PIN | 2–4 | B-01, B-02 (3–6 person-months) | — |

### G. Independent tests — 1–3 pull requests, about 3–9 h

| ID | Work | Pull requests | Needs | Requirements |
|---|---|---|---|---|
| **G1** | Independent tests and assessments: penetration test, isolation, the platform's own PCI scope, SOC 2 and ISO | 1–3 | Outside firms; needed before any real customer data | 7 (see matrix) |

**Shortest way to a first pilot:** A, B, C, F1 and G. That is 57–85 pull requests, about 170–255 hours, plus the outside work. D is needed only if the pilot customer wants evidence from AWS or tests of their systems; E only when money is charged.

**Order:** [`PILOT_PLAN.md`](../planning/PILOT_PLAN.md), approved 2027-01-01. **B-01 and B-02 should start now**; they take longest and nobody can program around them.

**Not in the backlog on purpose:** a public API for customers, other clouds, software in the customer's network, TSP and 3DS. The requirements defer them or leave them out.

## 8. Decisions for the product owner

| # | Question | Suggestion |
|---|---|---|
| Z1 | FR-PROV-03 wants the original file kept. We delete it after cleaning and keep its fingerprint, because it may contain card data (ADR-0010) | Keep deleting; add this exception to the requirement |
| Z2 | FR-IAM-03 also names access by organisation and by environment. We have whole company, products and single assessments | Enough for a pilot |
| Z3 | Our limits for archives are stricter than NFR-SCL-03 (100 MB unpacked instead of 1 GB) | Keep ours until a customer needs more |
| Z4 | A1 changes the shared API and a database rule | **Approved** 2026-12-30 with six conditions; done |
| Z5 | The HLD plans the testing service in Java; it is written in Python | Correct the HLD |
| Z6 | FRS, NFRS, PRD and HLD still say "draft", although their approval was recorded on 2026-11-30 | Correct the headers |
| Z7 | Changes of the lifecycle and of the scope have their own checks and do not go through the transition service, as ADR-0025 and FR-GRD-06 say (found by Codex) | **Resolved 2027-01-01** in P1 (V45, ADR-0025 amendment 8) |

## 9. Ready for the acceptance test

**Before you start**
- [ ] **Reset the local data once: `make local-reset`.** The data on this computer are from 28 December and do not fit the present samples. It asks first and deletes only local test data.
- [ ] `make local`, then open <http://localhost:5173> in Chrome. Chrome, text recognition and the ZAP image are installed.
- [ ] One browser profile per person, because approvals need a second person with their own passkey.

**What to try** (details in the [README](../../README.md#running-it-locally))

| # | Try | As | Criteria |
|---|---|---|---|
| 1 | Create a product, an environment and an assessment for `sds-1` | Compliance manager | 01, 02 |
| 2 | Describe the environment under "Facts", confirm the answers | Compliance manager | 03 |
| 3 | Have the profile confirmed; propose the scope; have it and the applicability approved | Product owner, manager, assessor | 06, 07 |
| 4 | Ask for evidence and upload it; also upload a file with a test card number | Manager, contributor | 09, 18 |
| 5 | Read the evidence, record and accept results | Assessor, second assessor | 17, 22, 28 |
| 6 | Plan a repair, prove it, have it accepted | Manager, assessor | 20 |
| 7 | Connect the practice GitHub and collect | Administrator, compliance manager | 11 |
| 8 | Permit a security test, run it, stop it | Two administrators, security manager | 14, 27 |
| 9 | Link `sds-2` and use one file for both | Compliance manager | 23 |
| 10 | Make a report, let the outside assessor sign it off | Manager, outside assessor | 21, 22 |
| 11 | Sign in as company 2 and look for anything of company 1 | Administrator of company 2 | 26 |

**With the real AI.** `make local AI=claude` runs the product with the measured model. It costs money, within the limit of $50 a month, and is for invented data only.

## 10. How this was checked

- Four independent read-only passes over code, tests, contract and infrastructure, one line per requirement; documents did not count as proof. The most important findings were checked a second time in the code: scope categories, step checks, reasons, missing operations, and the parts that exist only locally.
- The matrix says what the code and its tests contain. The suites were last run for M9 (Core 1,195, portal 251 and the others). For this assessment only `make local-check` ran again.
- Borderline cases were judged strictly. About ten could be one step better or worse.
- Not checked: whether the invented standards resemble real ones, and how good the AI is on real or long documents.
- The traceability matrix of phase 0 (2,490 statements) maps by section and was not changed. `COVERAGE_MATRIX.csv` carries the current state.
