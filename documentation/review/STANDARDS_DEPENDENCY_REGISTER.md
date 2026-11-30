# Standards Documentation and Licensing Dependency Register

| Field | Value |
|---|---|
| Status | **DRAFT — pending human review (Checkpoint A)** |
| Version | 0.1 · 2026-11-30 |
| Source requirements | §5.8 (P02-S05), §7.1, §30, §74 #32, §69 gate 26; CLAUDE.md §4 |

## Rule

No pack content (requirement catalogue, testing procedures, applicability rules, report templates) may be authored until the row for that pack reaches **Status = Available** with a confirmed usage right. Until then, implementation of the pack is **BLOCKED — source material required**. Pack *framework* work (schemas, registry, SDK) is not blocked.

Version numbers below are **unverified planning candidates** drawn from general knowledge. They must be confirmed against the official PCI SSC Document Library before use. Do not cite them as authoritative.

## 1. Required document set per pack (§5.8)

For every pack, obtain: official standard, testing procedures, program guide, FAQs, applicability criteria, reporting templates (ROC/ROV/AOC/SAQ etc. as applicable), assessor qualification requirements, laboratory requirements, effective dates and transition periods, and the licence or terms of use.

## 2. Register

| Pack | Candidate baseline (verify) | Documents needed | Usage-rights question | Owner | Status |
|---|---|---|---|---|---|
| PCI DSS | v4.0.1 (per P02-S05-029). Verify that v4.0 is retired and future-dated requirements are now effective. | Standard + testing procedures, ROC template, AOCs, SAQs, ROC Reporting Template guidance, FAQs, scoping & segmentation guidance, ASV Program Guide, penetration testing guidance | Storing full requirement text in a catalogue and RAG for a **commercial SaaS**. Reproducing template structure in generated drafts. | TBD | BLOCKED |
| PCI MPoC | Verify current MPoC Standard version and program guide | MPoC Standard (Security & Test Requirements), Program Guide, laboratory requirements, product types / evaluation paths, FAQs | Same as above. Also whether lab evaluation materials are available to non-labs. | TBD | BLOCKED |
| PCI PIN | Verify current PIN Security Requirements & Testing Procedures | PIN Security Requirements and Testing Procedures, ROC template, QPA program guide, FAQs | Same. | TBD | BLOCKED |
| PCI Secure SLC | Verify current Secure SLC Standard and program guide | Secure SLC Standard (requirements + test requirements), Program Guide, ROV template, FAQs | Same. | TBD | BLOCKED |
| PCI Secure Software | Verify current Secure Software Standard and modules | Secure Software Standard incl. modules (e.g. account data protection, terminal), Program Guide, ROV template, FAQs | Same. | TBD | BLOCKED |
| PCI TSP | — | Not required | — | — | **OUT OF SCOPE (SD-01)** |
| PCI 3DS Core | — | Not required | — | — | **OUT OF SCOPE (SD-01)** |

TSP and 3DS Core were excluded on 2026-11-30. See `SCOPE_DECISIONS.md` SD-01.

## 3. Supporting (non-PCI) knowledge sources

| Source | Use | Licence note (verify) | Status |
|---|---|---|---|
| OWASP WSTG, ASVS, MASVS, MASTG | Security testing knowledge (§28) | Generally CC BY-SA. Attribution and share-alike apply to derived content. | To verify |
| OWASP Top 10 for LLM / Agentic AI guidance | Platform security (§53) | CC BY-SA (verify) | To verify |
| NIST AI RMF, NIST SP 800-series | Platform governance | US Gov public domain (generally) | To verify |
| ISO 42001 / 23894 / 27001 | Platform governance (§53) | Paid, copyrighted. Reference only. | Purchase needed if used |
| CVE/NVD, OSV, GitHub Advisory DB | Vulnerability data | Respective terms | To verify |

## 4. Decisions needed

1. Who in the organisation owns the PCI SSC relationship, and is there an existing licence, participation or QSA-company agreement that covers commercial software use?
2. Preferred approach if full-text rights are unavailable: store requirement IDs, short titles and the platform's own paraphrased guidance, with customers or assessors bringing their own licensed copy. **This affects RAG design.**
3. Which assessor or partner organisation reviews and approves catalogue transcription accuracy (gate 27)?

## 5. Documents received (2026-11-30)

Files placed in `knowledge-base/authoritative/pci-ssc/` by the product owner (git-ignored). Versions below are read **from file names only**; contents, effective dates and usage rights are **not yet verified**. Status remains **BLOCKED** until usage rights are confirmed (decision 5 / B-01).

| Pack | Files received | Version per file name | Gaps against §1 document set (to confirm) |
|---|---|---|---|
| PCI DSS | PCI-DSS-v4_0_1.pdf; Prioritized-Approach-For-PCI-DSS-v4_0_1.pdf; PCI_DSS_V4.x_TRA_Guidance.pdf; PCI_DSS_v4.x Guidance-for-Comp-Controls-Cust-Approach.pdf; Understanding-PCI-DSS-Service-Providers-v1_0.pdf; Vulnerability Management Infographic.pdf | 4.0.1 | ROC template and reporting guidance, AOCs, SAQs, FAQs, scoping/segmentation guidance, ASV program guide, penetration testing guidance |
| PCI MPoC | Mobile_Payments_on_COTS-v1_1.pdf; MPoC_Program_Guide_v1.2.1.pdf; MPoC-Technical-FAQs-v1_9_r2.pdf | Standard 1.1; Program Guide 1.2.1; FAQ 1.9 r2 | Test requirements (confirm whether included in the standard), laboratory requirements, reporting templates |
| PCI PIN | PCI_PIN_Security_Requirements_Testing_v3_1.pdf; PCI_PIN_Technical_FAQs_v3_August_2025.pdf; PIN_Security_Rqmt_18-3_Key_Blocks_2022_v1.1.pdf; Implementing_ISO_Format_4_PIN_Blocks_Information_Supplement.pdf | 3.1 | QPA program guide, ROC template |
| PCI Secure SLC | PCI-Secure_Software-Lifecycle-Standard-v2.0.pdf; PCI-Secure-Software-Lifecycle-Program-Guide-v2r0.pdf | 2.0 | ROV template, FAQs |
| PCI Secure Software | PCI-Secure-Software-Standard-v2.0.pdf; PCI-Secure-Software-Program-Guide-v2.0.pdf; PCI-SecSW_v2.x_TechFAQs_June2026.pdf; PCI-Secure-Software-Standard-Sensitive-Asset-Identification_v1.0.pdf | 2.0 | ROV template, other modules if applicable |

Still required for every pack: the licence or terms of use under which the documents were obtained, and who owns the PCI SSC relationship (§4 decisions 1–2).
