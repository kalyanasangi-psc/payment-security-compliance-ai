# Product Requirements Document (PRD)

| Field | Value |
|---|---|
| Product | Payment Security & Compliance AI Platform |
| Status | **DRAFT — pending approval at Checkpoint B.** Not an approved baseline. |
| Version | 0.1 · 2026-11-30 |
| Requirements baseline | `MASTER_PRODUCT_REQUIREMENTS_V1.2.md` (IDs in `REQUIREMENT_INVENTORY.csv`) |
| Decisions applied | SD-01, SD-02 (TSP and 3DS Core out of scope); Checkpoint A (all review proposals accepted, see `review/REQUIREMENTS_REVIEW.md` §7) |
| Companion documents | `FRS.md` (functional requirements), `NFRS.md` (non-functional requirements) |
| Source sections | §1–§4, §8, §48, §54–§56, §68–§71, §74 |

References in the form `P04-S15` point to a part and section of the master requirements. Statement-level traceability (`P04-S15-007`) is produced in the RTM at Step 7.

---

## 1. Product summary

An enterprise, multi-tenant Central SaaS platform on AWS that helps payment organisations prepare for PCI assessments. It combines:

- AI-led discovery of the customer's architecture and payment data flows.
- Deterministic enumeration of every applicable requirement and testing procedure from versioned **Compliance Standard Packs**.
- Automated and manual evidence collection with provenance.
- Authorized, isolated security testing using established tools.
- Evidence validation, gap analysis, remediation tracking and readiness reporting.
- Qualified human review at every decision that matters.

**Positioning (mandatory, P01-S02, P17-S74).** The platform supports **readiness**. It does not grant certification, does not replace QSAs, QPAs, ASVs, recognized laboratories or qualified penetration testers, and its readiness scores are not official compliance scores.

## 2. Problem statement

Payment organisations preparing for PCI DSS, MPoC, PIN, Secure SLC and Secure Software assessments face:

1. **Scoping errors.** Systems are wrongly excluded (for example "it's encrypted" or "it's segmented") and found late by the assessor.
2. **Incomplete coverage.** Requirements or testing procedures are missed because preparation relies on spreadsheets and memory.
3. **Evidence churn.** Evidence is requested, collected and re-collected per standard and per cycle, with weak provenance.
4. **Testing gaps.** It is unclear which tests each standard requires for a given architecture, and existing reports are not checked for fitness.
5. **Generic tools.** Conventional GRC tools are questionnaire-driven and lack payment-specific technical depth (PIN, HSM, key management, mobile acceptance).

## 3. Goals and non-goals

### Goals

| ID | Goal | Source |
|---|---|---|
| G-1 | One platform for multiple PCI standards, built on a common pack framework, not separate products | P01-S02, P02-S07 |
| G-2 | Every normative requirement and applicable testing procedure is accounted for deterministically | P04-S15, P06-S29 |
| G-3 | Discovery from chat, documents and authorized integrations instead of a fixed questionnaire | P05-S25 |
| G-4 | Evidence collected once and independently assessed for each standard | P06-S32 |
| G-5 | Authorized, isolated, non-destructive-by-default security testing with full provenance | P08-S43…S46 |
| G-6 | Transparent separation of verified facts, declarations, AI inferences, unknowns and contradictions | P04-S13 |
| G-7 | Secure multi-tenancy and payment-data protection from Phase 1 | P09-S47…S49 |
| G-8 | Commercially sellable per-pack and bundled subscriptions | P10-S56 |

### Non-goals

| ID | Non-goal | Source |
|---|---|---|
| NG-1 | Issuing certifications, AOCs or official reports on the platform's own authority | P01-S02, P11-S57 |
| NG-2 | Replacing ASV scans, qualified penetration tests or laboratory evaluations | P08-S46 |
| NG-3 | PCI TSP and PCI 3DS Core packs | SD-01 |
| NG-4 | Permanent customer-side software in the initial product | P03-S08, C-03 |
| NG-5 | Automatically changing customer environments (remediation stays advisory) | P05-S25, P04-S24 |
| NG-6 | Building general-purpose vulnerability scanners | P04-S19 |
| NG-7 | Training an LLM from scratch | P06-S29 |
| NG-8 | Physical security testing (assessor observation evidence only) | A-10 |

## 4. Scope

### 4.1 Compliance Standard Packs

| Pack | Phase | Status |
|---|---|---|
| PCI DSS (reference pack; v4.0.1 planning baseline, to verify) | 2 | Framework in scope; content **BLOCKED** until licensed sources (B-01) |
| PCI MPoC | 5 | Same |
| PCI Secure Software | 5 | Same |
| PCI Secure SLC | 5 | Same |
| PCI PIN | 6 | Same |
| PCI TSP, PCI 3DS Core | — | Out of scope (SD-01) |
| Future standards (P02-S06: P2PE, KMO, PTS, ISO, SOC 2, RBI, SAMA, DORA, …; functional certification such as EMVCo kept separate) | Post-roadmap | Extensibility only |

### 4.2 Deployment boundaries

Six deployment units (A-01): Web Portal, Core SaaS Backend (modular monolith), AI Orchestration Service, Evidence Collection Service (with sandboxed parser pool, C-07), Security Testing Service, Security Testing Workers (separate AWS account).

## 5. User personas

Target customer segments come from P01-S03 (payment gateways, processors, acquirers, banks, fintechs, SoftPOS, payment app and SDK vendors, wallet and HCE providers, SE and HSM vendors, assessor organisations, laboratories, penetration testers and internal audit teams), sold directly or through partners. Roles come from P09-S48. Each persona lists the roles that implement it.

| Persona | Organisation | Roles | Primary goals | Key journeys |
|---|---|---|---|---|
| **Priya — Compliance Manager** | Payment gateway / processor | Organization Administrator, Compliance Manager | Get the organisation assessment-ready on time with no surprises | Onboarding, standard selection, scope approval, gap and remediation management, reports |
| **Arjun — Security Manager** | Same | Security Manager, Security Tester | Prove technical controls, run and authorize tests, fix findings | Integrations, test planning and authorization, findings, remediation |
| **Meera — Product Owner** | SoftPOS / payment app / SDK vendor | Product Owner | Get the product through MPoC / Secure Software evaluation | Product and environment registration, architecture confirmation, lab coordination |
| **Ravi — Evidence Contributor** | Any customer (IT, DevOps, HR) | Evidence Contributor | Provide exactly the evidence asked for, once | Evidence requests, uploads, resubmission |
| **Sara — Internal Assessor** | Customer or consultancy | Internal Assessor | Review AI conclusions before anyone relies on them | Review queue, applicability and scope review, finding acceptance/rejection |
| **David — External Assessor (QSA/QPA)** | Assessor company | External Assessor | Independently review evidence and decisions with time-limited access | Requirement-level review, evidence requests, sign-off, authorized export |
| **Lab Reviewer** | Recognized laboratory | Laboratory Reviewer | Track evaluation status and lab findings | Lab evaluation status, document exchange |
| **Auditor** | Internal audit | Read-only Auditor | See what was decided, by whom, with what evidence | Audit history, reports |
| **Platform Administrator / Support Engineer** | Platform operator | Platform Administrator, Authorized Support Engineer | Operate the SaaS without touching customer evidence unless approved | Tenant provisioning, pack publication, JIT support access (M-14) |
| **Partner / Reseller Manager** | Partner | (commercial role, Phase 8) | Run assessments for many customers | Partner management, branding |

**Segregation of duties (P09-S48, R-11):** no user may approve their own work; assessor independence is recorded and conflicted users are blocked from approval.

## 6. Customer journey

The 38-step lifecycle of P01-S04 is grouped into nine stages. Every stage can loop: new evidence may invalidate facts, scope, applicability or conclusions (P01-S04).

| Stage | Journey steps (P01-S04) | Main outputs | Human gate |
|---|---|---|---|
| 1. Onboard | 1–4: registration, users and roles, products and environments, standard selection | Tenant, organisation, products, environments, selected packs | Org admin |
| 2. Discover | 5–8: chat, documents, integrations, clarification questions | Customer facts with source and trust level | — |
| 3. Model | 9–12: architecture analysis, payment data flows, Customer Environment Profile, customer confirmation | Versioned architecture model, editable diagrams, confirmed profile | **Customer confirms profile** |
| 4. Scope | 13–15: scope determination and approval, requirement-level applicability | Scope decisions with justification, applicability matrix | **Scope approval**; N/A approval |
| 5. Plan | 16–18: evidence requirements, security test requirements, evaluation of existing evidence and reports | Evidence plan, Security Test Requirement Report | — |
| 6. Collect and test | 19–24: automated and manual collection, document preparation help, authorized testing, specialist and lab coordination | Evidence records with provenance, test results, blocked items | **Test authorization**; intrusive test approval |
| 7. Validate | 25–28: evidence validation, cross-evidence validation, independent verification, coverage validation | Validated evidence, contradictions, verification results, coverage report | Escalations to reviewer |
| 8. Close gaps | 29–33: gap identification, remediation recommendations and tracking, resubmission, retesting | Gap report, remediation plan, closure evidence | Remediation closure review |
| 9. Report and sustain | 34–38: readiness report, assessor review, formal report preparation (where authorized), continuous monitoring, multi-standard reuse | Approved readiness report, assessor review report, alerts | **Qualified human review** before final report |

The reference LangGraph workflow (P05-S26) implements stages 2–9, with the approved "Revise scope" loop (C-08) added alongside the rediscovery path.

```mermaid
flowchart LR
    A[1 Onboard] --> B[2 Discover] --> C[3 Model] --> D[4 Scope] --> E[5 Plan] --> F[6 Collect and test] --> G[7 Validate] --> H[8 Close gaps] --> I[9 Report and sustain]
    C -. profile not confirmed .-> B
    D -. revise scope .-> D
    D -. missing facts .-> B
    G -. scope or applicability changed .-> D
    H -. more evidence .-> F
    I -. material change .-> B
```

## 7. Feature catalogue

Each feature maps to FRS sections and to the phase in which it first becomes usable. "Foundation" means the framework capability with no standard-specific content.

| # | Feature | Description | FRS | Phase |
|---|---|---|---|---|
| F-01 | Tenant and organisation management | Provisioning, organisations, products, environments | FR-TEN | 1 |
| F-02 | Identity and access | SSO/OIDC, MFA, 12 roles, ABAC, SoD, time-limited external access | FR-IAM | 1 |
| F-03 | Assessment management | Assessment cycles, version pinning, lifecycle states | FR-ASM | 1 |
| F-04 | Pack framework and registry | Pack manifest, registry, signing, approval, publication, migration, entitlements | FR-PACK | 1 (declarative only, U-05) |
| F-05 | Pack SDK and validation CLI | Schemas, sample pack, validation CLI, compatibility and regression harness | FR-PACK | 1 |
| F-06 | AI discovery chat | Interactive discovery with dynamic follow-up questions | FR-DISC | 2 |
| F-07 | Document-based discovery | Facts extracted from uploaded documents and diagrams | FR-DISC, FR-ING | 2 |
| F-08 | Customer Architecture model | Versioned model, fact trust levels, editable diagrams, change comparison | FR-ARCH | 2 |
| F-09 | Customer Environment Profile | Confirmed, versioned profile snapshot (A-07) | FR-ARCH | 2 |
| F-10 | Scope determination | Inclusion/exclusion with justification; PCI DSS system categories | FR-SCOPE | 2 |
| F-11 | Applicability matrix | Requirement/sub-requirement applicability with justification and approval | FR-APPL | 2 |
| F-12 | Assessment coverage | Deterministic enumeration, coverage dashboard, completion blocking | FR-COV | 2 |
| F-13 | Evidence planning | Evidence requirements per requirement and testing procedure | FR-EVP | 2 |
| F-14 | Manual evidence and ingestion | Secure upload, malware scan, DLP, sandboxed parsing, versioning | FR-ING | 1–2 |
| F-15 | Evidence repository and provenance | Provenance fields, trust levels, chain of custody, signed export | FR-PROV | 1–3 |
| F-16 | Evidence validation | Sufficiency, freshness, relevance, contradictions | FR-VAL | 2 |
| F-17 | Cross-evidence validation | Correlation of declarations, configs, code, reports | FR-VAL | 3 |
| F-18 | Independent verification | Deterministic + separate-prompt verification + escalation | FR-VER | 2 |
| F-19 | Gap analysis and remediation | Gap categories, remediation plans, closure evidence, retest | FR-GAP | 2 |
| F-20 | Readiness reporting | 20 report types, finding fields, report labelling | FR-REP | 2 |
| F-21 | Reviewer queue (minimal) | Internal reviewer approve/reject/comment at requirement level (C-04, M-10) | FR-REV | 1–2 |
| F-22 | Security test requirement planning | Standard- and architecture-specific test requirements | FR-STP | 2 (planning), 4 |
| F-23 | AWS evidence collection | Cross-account STS, external ID, read-only facts | FR-COL | 3 |
| F-24 | Git / CI/CD / scanner evidence | GitHub, GitLab, Bitbucket, Jenkins, scanners, SBOM | FR-COL | 3 |
| F-25 | Enterprise document connectors | SharePoint, Confluence, Jira, Google Drive, ServiceNow | FR-COL | 3+ |
| F-26 | Security test catalogue and tool registry | Tool-independent catalogue, capability registry, licensing record | FR-TEST | 2 (data in Core), 4a (execution) |
| F-27 | Security test execution | Authorization, isolated workers, adapters, kill switch | FR-TEST | 4a (public), 4b (private) |
| F-28 | Payment technical intelligence | 16 analyzers as rule sets + prompts (U-01) | FR-TI | 2 onwards, by pack |
| F-29 | Assessor and lab portal | External review, sign-off, lab tracking (A-08), export | FR-ASR | 5 / 8 |
| F-30 | Multi-standard and Common Control Library | Cross-standard mappings, evidence reuse | FR-MULTI | 7 |
| F-31 | Continuous compliance | Scheduled/event collection, drift, expiry, targeted reassessment | FR-CONT | 7 |
| F-32 | Commercial SaaS | Plans, entitlements, metering, billing, partners | FR-COM | 1 (metering model), 8 |
| F-33 | Notifications | In-app and email (M-07); webhooks Phase 7 | FR-NOT | 1, 7 |
| F-34 | Tenant offboarding | Export, grace period, crypto-shred, deletion attestation (M-05) | FR-TEN | 1 (design), 8 |
| F-35 | AI and compliance guardrails | Input/knowledge/reasoning/tool/output/governance guardrails; compliance guardrail engine | FR-GRD | 1 |
| F-36 | Knowledge lifecycle | Authoritative document registration, versioning, change impact | FR-KNOW | 1–2 |

## 8. Phase-specific scope

Phases follow P14-S68 with the accepted changes: minimal reviewer role in Phases 1–2 (C-04), Phase 4 split into 4a/4b (U-04), Phase 6 is PIN only (SD-01).

| Phase | Scope | Exit criteria (summary; detailed in Release Gates at Step 7) |
|---|---|---|
| 0 Architecture and planning | This document set | Checkpoint B approval |
| 1 Core foundation | F-01–F-05, F-14 (core), F-15 (core), F-21, F-32 (metering model), F-33, F-35, F-36; LangGraph runtime, LLM gateway, RAG, rules engine | Tenant isolation tests pass; guardrail suite passes; a synthetic sample pack validates and installs; DR restore drill with replica tenant keys passes (ADR-0024) |
| 2 PCI DSS reference | PCI DSS pack + F-06–F-13, F-16, F-18–F-20, F-22 (planning only), F-28 (DSS-relevant analyzers) | End-to-end PCI DSS readiness assessment on synthetic tenants, with explicit limitations; expert-reviewed regression set approved (needs B-01, B-02) |
| 3 Automated evidence | F-17, F-23, F-24, F-15 (provenance complete) | AWS/Git/Jenkins/scanner evidence collected read-only with provenance; confused-deputy tests pass |
| 4a Security testing — public | F-26, F-27 for public targets; import of customer-owned scanner results | Authorization and isolation gates pass on public synthetic targets |
| 4b Security testing — private | F-27 with per-tenant private connectivity (VPN, peering, TGW), overlapping CIDRs | Private network isolation gate passes |
| 5 Mobile and software packs | MPoC, Secure Software, Secure SLC; mobile integrations; F-29 (assessor/lab workflows) | Per-pack expert regression approved |
| 6 Cryptographic pack | PCI PIN; HSM evidence; crypto and key-management assessment | Per-pack expert regression approved |
| 7 Multi-standard and continuous | F-30, F-31, webhooks, standard change impact | Reuse decisions validated independently per standard |
| 8 Commercial readiness | F-32 complete, F-29 full, F-34 complete, independent security assessment, DR validation, pilots, production | All 27 release gates (P15-S69) for the released capabilities |

Early commercial release of independently validated capabilities is allowed. Any release that processes real customer data, including pilots, must first pass the applicable release gates and the platform TPSP scope assessment (ADR-0027). Unvalidated packs must not be advertised as production-ready (P14-S68).

## 9. Product acceptance criteria

The 29 criteria of P15-S70 are adopted unchanged. Phase allocation:

| # | Criterion (P15-S70) | Phase demonstrated |
|---|---|---|
| AC-01 | Customers can onboard and register products and environments | 1 |
| AC-02 | Customers can select supported compliance standards | 1 (sample pack), 2 (DSS) |
| AC-03 | AI discovers customer architecture through chat and documents | 2 |
| AC-04 | Structured Customer Environment Profiles are generated | 2 |
| AC-05 | Editable architecture and payment data flow diagrams are generated | 2 |
| AC-06 | Assessment scope is determined and justified | 2 |
| AC-07 | Requirement applicability is determined and justified | 2 |
| AC-08 | All normative requirements and applicable testing procedures are accounted for | 2 |
| AC-09 | Customized evidence requirements are generated | 2 |
| AC-10 | Customized security testing requirements are generated | 2 |
| AC-11 | Authorized AWS and software security evidence can be collected | 3 |
| AC-12 | API Gateway and cloud configurations can be analyzed | 3 |
| AC-13 | Existing security testing tools can be integrated | 3 (results import), 4a |
| AC-14 | Explicitly approved automated tests can be executed | 4a |
| AC-15 | Testing environments remain isolated | 4a, 4b |
| AC-16 | Security testing coverage can be validated | 4a |
| AC-17 | Evidence can be analyzed and cross-validated | 2 (analysis), 3 (cross-validation) |
| AC-18 | Missing evidence is distinguished from confirmed control failures | 2 |
| AC-19 | High-risk conclusions can be independently verified | 2 |
| AC-20 | Actionable remediation recommendations are generated | 2 |
| AC-21 | Traceable assessment reports are generated | 2 |
| AC-22 | Qualified assessors can review applicable decisions | 2 (internal reviewer), 5 (external) |
| AC-23 | Evidence can be independently reused across standards | 7 |
| AC-24 | A simple new pack can be added without redesigning the core platform | 1 (sample pack), 5 (proven with second real pack) |
| AC-25 | Historical assessments retain original standard, rule, pack and workflow versions | 2 |
| AC-26 | Tenant isolation is independently validated | 1 (automated), 8 (independent) |
| AC-27 | Unauthorized tool execution is prevented by independent enforcement | 1 (tools), 4a (testing) |
| AC-28 | Unsupported compliance conclusions are blocked or escalated | 2 |
| AC-29 | Every production-enabled pack passes expert-reviewed regression tests | Per pack |

Measurable thresholds for AC-08, AC-18, AC-26, AC-27 and AC-28 are proposed in `NFRS.md` §8.

## 10. Assumptions

| ID | Assumption | Impact if wrong |
|---|---|---|
| AS-01 | Licensed PCI SSC documents will be obtained with terms that allow the fallback approach (IDs + own paraphrase) at minimum | Packs cannot be built (B-01) |
| AS-02 | At least one qualified reviewer per pack can be engaged before that pack's release | Pack releases blocked (B-02) |
| AS-03 | Claude models are available on Bedrock in the chosen launch region, or cross-region inference is acceptable to tenants | LLM gateway design and residency policy (B-03) |
| AS-04 | English-only content in the first release; other languages flagged for human review (M-12) | Discovery and validation quality for non-English tenants |
| AS-05 | Development and demos use synthetic tenants and evidence only (M-11) | — |

## 11. Dependencies and open items

| ID | Item | Owner | Blocks |
|---|---|---|---|
| B-01 | Licensed PCI SSC documents and usage rights | TBD | Pack content |
| B-02 | Named qualified reviewers | TBD | Pack release |
| B-03 | Launch region and residency stance | TBD | HLD, cost estimate |
| B-04 | Xcode CLT (git, python) on the workstation | Workstation owner | Version control, validators |
| B-05 | Legal templates for testing authorization | TBD | Phase 4 |
| B-06 | Common Control Library source (in-house vs licensed) | TBD | Phase 7, cost |
| SD-01 open point | TSP/3DS: permanent exclusion or deferral | Product owner | Roadmap wording only |
