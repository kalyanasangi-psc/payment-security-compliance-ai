# Architecture and implementation: conformance matrix (AITM)

| Field | Value |
|---|---|
| Status | 2026-12-31, `main` at `0145c49` with A5; first version 2026-12-30. The reconciled diagram is a proposal until the product owner approves it |
| Every element | [`ARCHITECTURE_CONFORMANCE_MATRIX.csv`](ARCHITECTURE_CONFORMANCE_MATRIX.csv): references, code, interfaces, tests, state, gap, next step, Codex review |
| Target diagram | [`TARGET_ARCHITECTURE.svg`](../architecture/TARGET_ARCHITECTURE.svg), reconciled from the owner's [original](<../architecture/Consolidated target architecture.svg>), which stays as it was |
| What stands elsewhere | Each requirement: [`COVERAGE_MATRIX.csv`](COVERAGE_MATRIX.csv). Backlog, effort and the questions Z1 to Z7: [`COVERAGE_ASSESSMENT.md`](COVERAGE_ASSESSMENT.md). Each statement of the master requirements: [traceability matrix](../requirements/REQUIREMENT_TRACEABILITY_MATRIX.md). Order of work: [roadmap](../planning/ROADMAP.md) |

## 1. Result in short

- **The structure follows the approved architecture.** The deployment units, the central rules and the separation of companies are built as designed.
- **The product is not complete.** Of 13 engines, 11 work in part, one works against our practice website only, and one does not exist. Of 15 agents, 7 have an AI step of their own; an eighth works in part inside validation. No real standard and nothing on AWS exists.
- **Four deviations have no approval yet** (section 4).

| Group | verified | partial | simulated | scaffold | missing | blocked | Total |
|---|---|---|---|---|---|---|---|
| Presentation | 0 | 3 | 0 | 0 | 0 | 0 | 3 |
| Edge and core | 0 | 3 | 3 | 0 | 1 | 0 | 7 |
| Deployment units | 0 | 5 | 1 | 0 | 0 | 0 | 6 |
| Product engines | 0 | 11 | 1 | 0 | 1 | 0 | 13 |
| Runtime agents | 0 | 12 | 0 | 0 | 3 | 0 | 15 |
| Compliance packs | 0 | 0 | 1 | 0 | 0 | 5 | 6 |
| Pack framework | 0 | 4 | 1 | 0 | 0 | 0 | 5 |
| Knowledge and models | 1 | 3 | 0 | 0 | 0 | 0 | 4 |
| Guardrails | 0 | 4 | 0 | 0 | 0 | 0 | 4 |
| Interfaces | 1 | 4 | 1 | 0 | 0 | 0 | 6 |
| Integrations | 0 | 3 | 4 | 0 | 3 | 0 | 10 |
| Data flows | 0 | 5 | 1 | 0 | 0 | 0 | 6 |
| Trust boundaries | 1 | 4 | 2 | 0 | 0 | 0 | 7 |
| Security controls | 2 | 9 | 1 | 2 | 0 | 0 | 14 |
| AWS infrastructure (paused) | 0 | 0 | 0 | 7 | 0 | 0 | 7 |
| **All** | 5 | 70 | 16 | 9 | 8 | 5 | 113 |

| State | Meaning |
|---|---|
| verified | Built, tested automatically and run for real, on invented data. All requirements in its row are "met locally" in the coverage matrix |
| partial | Works, but a part is missing |
| simulated | Works only with a stand-in for something real: a mock, a local file, our practice website, an invented standard |
| scaffold | Written, never run where it belongs |
| missing | Nothing that runs |
| blocked | Waits for somebody outside: rights, reviewers |

"verified" is our own check. It is neither an independent review nor a release.

## 2. The diagram compared with the approved documents

These changes only carry over what was already decided.

| # | Original diagram | Approved | In the reconciled diagram |
|---|---|---|---|
| 1 | Packs PCI TSP and PCI 3DS Core | Out of scope (SD-01, SD-02) | Removed; "Future Standards" stays |
| 2 | API Gateway | Load balancer and web firewall (ADR-0011, D-05) | Changed |
| 3 | 14 agents | 15 (Reference Architecture §6) | Evidence Document Preparation added |
| 4 | 12 engines | 13 (Reference Architecture §4) | Independent Verification added; the evidence engine has its full name |
| 5 | Model gateway "Claude / Others" | Claude through Bedrock; others stay possible but switched off (ADR-0004, D-7) | "Claude first, others later" |
| 6 | Uploads and results have no checking step | Quarantine, virus scan, isolated parser, DLP (ADR-0010) | "Evidence Intake" added |
| 7 | Connectors and workers both lead to all customer systems | Collectors do not enter a data center; evidence from there comes as exports (D-10). Tests by VPN later (D-5) | Lines separated; "Customer Tools" added for Git, CI and documents |
| 8 | Workers "ECS, EC2, Scanner APIs" | Separate account, signed jobs (ADR-0012); scanner results as files first | Changed |
| 9 | Three portals | One application with three areas (ADR-0016) | Boxes stay, since the three groups of users stay |

## 3. The approved documents compared with each other

| Place | Does not fit | Proposal |
|---|---|---|
| Reference Architecture §1, §3, §5, §12 | Still names API Gateway, NGINX and Terraform | Leave the text, since it is the approved baseline; ADR-0020, ADR-0011 and ADR-0014 take precedence |
| HLD §5 | Testing service in Java | Z5 |
| LLD §2 | "Spring Boot 3 / Java 21" | ADR-0031 has Java 25 and Spring Boot 4.2; correct with Z6 |
| HLD, FRS, NFRS, PRD, ADR index and several ADR headers | Say "draft" or "proposed", although approved on 2026-11-30 (D-01 to D-08) | Z6 |
| FR-PROV-03 and ADR-0010 | Keep the original file, or delete it after cleaning | Z1 |

## 4. Deviations without approval

| Element | Deviation | Decision |
|---|---|---|
| SC-06 | Archives may unpack to 100 MiB, NFR-SCL-03 says 1 GB | Z3 |
| DU-05 | The testing service is written in Python, not in Java | Z5 |
| EN-09 | The original of an upload is deleted, but FR-PROV-03 wants it kept | Z1 |
| SC-02, KM-02 | No access or search by organisation or environment, which FR-IAM-03 and ADR-0005 name | Z2 |

## 5. Keeping it current

- **A pull request that changes an element changes its row**, and the coverage matrix where a requirement changes.
- `make docs-check` finds missing files, unknown ids, a "verified" whose requirement is not met, boxes without a row, and old numbers. It cannot tell whether a statement is true.
- A new deviation needs the owner's approval and an ADR, then `approved_deviation`. Until then it is `open_deviation`.
- **`codex_review` is filled only from a real Codex run on that row:** `agreed` or `disputed`, with the date. When the row's code or state changes, it goes back to `not reviewed`. Claude Code does not judge its own rows.
- Codex checks the matrix at the end of every milestone.

## 6. How this was made

- From the coverage assessment of the same day, whose findings were checked in the code, and from a comparison of the diagram with the Reference Architecture, HLD, LLD, security architecture and ADRs.
- **Codex checked all 113 rows against the code on 2026-12-30.** In the first round it agreed with 65 and disputed 48. Most disputes were right: "verified" fell from 13 to 5 elements, three requirements went back to "partly", and backlog item A5 was added. In the second round it agreed with 42 of these 48 and disputed 6, which were corrected too; in the third it agreed with those, so that it now agrees with every row. The column `codex_review` holds its last word on each row; "not reviewed" there means changed since.
- **A1 changed four rows** (EN-02, AG-03, PK-06, PF-02): the deviation about scope categories is closed. Codex checked these rows again on 2026-12-31 and agreed.
- **A5 changed three rows** (GR-02, GR-03, SC-12). Codex checked them against the code of `3d6a044` on 2026-12-31 and agreed. The change to the chat afterwards touched GR-03 again; Codex agreed on the same day.
- **P1 and P2 changed eight rows** (UI-01, CO-04, EN-01, EN-02, EN-05, AG-02, GR-01, FL-01). Codex checked them on 2027-01-01: it disputed the gap text of EN-01, which was corrected, and then agreed with all eight.
- One dispute was not taken over: that the AI looks at applicability before scope (FL-01). LLD §5.3 describes this order.
- No tests were run for the first version. The last full run, with the browser check, was the one for A1 (PR #109).
- Rows describe elements, not every class. Finer rows are added when somebody works on them.
