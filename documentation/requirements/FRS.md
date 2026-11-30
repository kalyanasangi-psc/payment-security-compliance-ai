# Functional Requirements Specification (FRS)

| Field | Value |
|---|---|
| Status | **DRAFT — pending approval at Checkpoint B.** |
| Version | 0.3 · 2026-11-30 — revised after the architecture review (AR-xx) and security review (SR-xx) |
| Requirements baseline | `MASTER_PRODUCT_REQUIREMENTS_V1.2.md` |
| Decisions applied | SD-01, SD-02, Checkpoint A (C-01…C-09, M-xx, A-xx, U-xx accepted) |
| Companions | `PRD.md` (features F-xx, personas, phases), `NFRS.md` |

## Conventions

- **ID:** `FR-<AREA>-<nn>`. IDs are stable once approved; retired IDs are not reused.
- **Source:** master section codes (`P04-S15` = Part 4, §15). Statement-level mapping (`P04-S15-007`) is produced in the RTM (Step 7). Checkpoint A items (C-, M-, A-, U-) are cited where they shape a requirement.
- **Phase:** first phase in which the requirement must be met (PRD §8).
- **Acceptance:** the observable condition a test must demonstrate. "Synthetic" means synthetic tenants and evidence only (CLAUDE.md §6).
- **Shall** = mandatory. Every requirement applies per tenant unless stated otherwise.
- Logical architecture (P03-S09) and the common data model (P12-S59) are specified in the Step 4 HLD and Step 5 data model; this FRS states behaviour only.
- Standard-specific behaviour comes **only** from packs. No FR may be implemented with hardcoded PCI DSS (or other standard) logic in the common platform (P02-S07).

## Area index

| Area | Name | Area | Name |
|---|---|---|---|
| TEN | Tenancy, organisations, products | GAP | Gap analysis and remediation |
| IAM | Identity and access | REP | Reporting |
| ASM | Assessment management and status model | REV | Human review and approvals |
| PACK | Pack framework, registry, SDK | STP | Security test planning |
| KNOW | Knowledge lifecycle and RAG | TEST | Security test execution |
| RULE | Deterministic rules engine | COL | Automated evidence collection |
| AI | AI orchestration and LLM gateway | TI | Payment technical intelligence |
| DISC | Discovery | ASR | Assessor and laboratory collaboration |
| ARCH | Customer architecture intelligence | MULTI | Multi-standard and common controls |
| SCOPE | Scope determination | CONT | Continuous compliance |
| APPL | Requirement applicability | COM | Commercial SaaS management |
| COV | Assessment coverage | NOT | Notifications |
| EVP | Evidence planning | GRD | AI and compliance guardrails |
| ING | Evidence ingestion and data protection | API | APIs and internal tool contracts |
| PROV | Evidence provenance and chain of custody | ADM | Platform administration and support |
| VAL | Evidence validation | VER | Independent verification |

---

## FR-TEN — Tenancy, organisations, products

| ID | Requirement | Source | Phase | Acceptance |
|---|---|---|---|---|
| FR-TEN-01 | The platform shall provision tenants with one or more organisations, each with products and environments; multiple products, environments, assessment cycles and standards per organisation. | P10-S54, P10-S56 | 1 | A synthetic tenant with 2 products × 3 environments × 2 assessment cycles can be created and navigated. |
| FR-TEN-02 | Every tenant shall carry a **residency geography** that fixes its home regional cell, its DR region and its permitted model geography and Bedrock inference-profile types (global denied by default). | M-01, ADR-0024 | 1 | Creating a tenant without a geography fails; LLM requests outside the permitted geography or profile types are refused. |
| FR-TEN-03 | Each tenant shall have a dedicated KMS customer-managed key for its evidence objects and sensitive columns. | P09-S47, A-05 | 1 | Two tenants' evidence objects are encrypted under different CMKs (verified via object metadata). |
| FR-TEN-04 | Tenant-specific quotas (storage, concurrent assessments, AI tokens, testing jobs) and fair sharing of shared capacity (Bedrock quota, work queues) shall be enforced. | P09-S47, P05-S27, ADR-0026 | 1 | Exceeding a quota returns a defined error and an audit event; a tenant at its quota does not raise other tenants' p95 latency beyond NFR-SCL-05. |
| FR-TEN-05 | Tenant offboarding shall provide full export (JSON + original files + chain-of-custody manifest), a configurable grace period, then logical deletion of all tenant rows, crypto-shred of the tenant keys (primary and replica) and expiry of backups within 35 days. The deletion attestation shall state this sequence, the date by which no copy remains, and the audit metadata retained. | M-05, ADR-0008, ADR-0024 | 1 design, 8 complete | Offboarding a synthetic tenant produces a verifiable export, an attestation with dates, and objects that are unreadable after key deletion. |
| FR-TEN-06 | Tenant-specific retention policies shall apply to evidence, reports, audit logs, traces and checkpoints, with platform defaults per NFRS §6. | P09-S47, M-06 | 1 | Retention job deletes expired synthetic records per policy and logs each deletion. |

## FR-IAM — Identity and access

| ID | Requirement | Source | Phase | Acceptance |
|---|---|---|---|---|
| FR-IAM-01 | Users shall authenticate through Cognito with SAML/OIDC federation. Each customer IdP shall be mapped server-side to exactly one tenant; tenant, role or email claims from an IdP shall be ignored for authorization, and automatic account linking by email shall be disabled. MFA is required for local users; privileged actions always require the platform's WebAuthn step-up (IdP `amr`/`acr` is never relied on). | P09-S47, P09-S48, ADR-0009 | 1 | A federated assertion naming another tenant is rejected; a privileged action without a platform WebAuthn assertion is rejected, whatever the IdP asserts. |
| FR-IAM-02 | The platform shall support the 12 roles of P09-S48 (Platform Administrator … Authorized Support Engineer) with least-privilege permission sets. | P09-S48 | 1 | Permission matrix test: each role can perform only its allowed actions. |
| FR-IAM-03 | Attribute-based rules shall scope access by tenant, organisation, product, environment and assessment. | P09-S47 | 1 | A Compliance Manager scoped to product A cannot read product B evidence. |
| FR-IAM-04 | Tenant context shall be derived only from the authenticated session or workload token, never from client- or LLM-supplied parameters. | P09-S47, CLAUDE.md §6 | 1 | API calls with a forged tenant id in body or tool parameters are rejected and audited. |
| FR-IAM-05 | Segregation of duties: a user shall not approve an item they authored, collected or were declared conflicted on. | P09-S48, P10-S55, R-11 | 1 | Self-approval attempts are blocked with a reason code. |
| FR-IAM-06 | External assessor and laboratory access shall be time-limited memberships scoped to assigned assessments. Phase 2 covers internal reviewers only. | P09-S48, P10-S55 | 5 | Access expires automatically at the end date; expired users receive 403. |
| FR-IAM-07 | Privileged access shall be monitored, and JWTs validated at every API and service trust boundary. | P09-S48 | 1 | Privileged actions appear in the audit log with actor, tenant, reason; invalid tokens are rejected at each boundary. |
| FR-IAM-08 | A membership model (user, tenant, scope, roles, validity, granter) shall define access; one tenant is active per platform token and every request is re-authorized against memberships. | P09-S47, P10-S55, ADR-0009 | 1 | An assessor with two tenant memberships sees only the active tenant's data; switching issues a new token. |
| FR-IAM-09 | Platform operators shall authenticate through a separate workforce identity provider; admin APIs shall be reachable only on the admin listener. | P09-S48, ADR-0009, ADR-0011 | 1 | Customer-pool tokens are rejected by admin APIs; admin APIs are unreachable on the customer hostname. |
| FR-IAM-10 | Browser sessions shall use a BFF with HttpOnly SameSite cookies and CSRF tokens; access tokens ≤ 10 min; rotating refresh with reuse detection; logout and revocation; separate token types and keys per listener. | P09-S47, ADR-0028 | 1 | No bearer token is readable by page scripts; reused refresh tokens revoke the session family. |
| FR-IAM-11 | Step-up shall be a WebAuthn assertion over a single-use challenge bound to the action and resource digest, with defined enrolment and recovery; required on all operations marked `stepUp: true` in the OpenAPI contract and not required for stop/cancel/revoke. | P09-S48, ADR-0028 | 1 | A replayed or differently-bound assertion is rejected. |

## FR-ASM — Assessment management and status model

| ID | Requirement | Source | Phase | Acceptance |
|---|---|---|---|---|
| FR-ASM-01 | An assessment shall reference one product/environment scope and one or more selected packs. | P01-S04, P10-S54 | 1 | Assessment can be created with one pack; multi-pack enabled from Phase 7. |
| FR-ASM-02 | Every assessment shall pin the exact standard, pack, knowledge, rule, prompt, model and workflow versions used, and these shall not change silently. | P02-S07, P05-S27 | 1 | Publishing a new pack version does not alter the pinned versions or results of existing assessments. |
| FR-ASM-03 | The platform shall keep **separate** status dimensions for applicability, evidence collection, evidence validation, security testing, findings, remediation, human approval and assessment lifecycle. | P06-S33, CLAUDE.md §5 | 1 | Data model and API expose each dimension independently; a change in one does not overwrite another. |
| FR-ASM-04 | Internal statuses shall include: Not Assessed, Assessment In Progress, Satisfied, Not Satisfied, Insufficient Evidence, Missing Evidence, Conflicting Evidence, Not Applicable, Undetermined, Blocked, Specialist Review Required, Assessor Review Required. | P06-S33 | 1 | Enumerations in API schema match this list. |
| FR-ASM-05 | Each pack shall supply a mapping from internal statuses to official result terms; mapping applies only where the standard permits. | P06-S33, A-02 | 2 | Reports show official terms only for mapped statuses; unmapped statuses display internal names with a label. |
| FR-ASM-06 | Previous assessment versions and approval history shall be preserved; approved results shall never be silently overwritten. | P04-S24, P11-S58 | 1 | Reassessment creates a new assessment version; prior version remains readable and unchanged. |
| FR-ASM-07 | An assessment shall not be marked complete while mandatory coverage, evidence or approval conditions remain unsatisfied. A gap report may be issued with unresolved items listed. | P05-S26, P04-S15 | 2 | Completion API returns a blocking-conditions list until all are met. |

## FR-PACK — Pack framework, registry and SDK

| ID | Requirement | Source | Phase | Acceptance |
|---|---|---|---|---|
| FR-PACK-01 | Packs shall be declarative, schema-validated bundles containing or referencing the 35 content types of P02-S07 §7.1 (manifest, catalogue, rules, evidence/test definitions, templates, datasets, licensing metadata, …). | P02-S07, U-05 | 1 | The sample pack validates against the published schemas; an invalid pack is rejected with field-level errors. |
| FR-PACK-02 | The registry shall support registration, installation, activation/deactivation, versioning, dependency and compatibility validation, signing, approval, publication, migration and rollback. | P02-S07 | 1 | Each lifecycle operation is exercised on the sample pack in an automated test. |
| FR-PACK-03 | Packs shall be signed; the platform shall verify integrity and signature before installation and on load. | P02-S07, R-14 | 1 | A tampered pack fails installation and is audited. |
| FR-PACK-04 | Publication of a pack containing normative rules shall require approval by a recorded qualified reviewer, and two-person control. | P06-S31, P15-S69, A-12 | 1 | Publishing without reviewer approval is blocked. |
| FR-PACK-05 | Tenant-level pack entitlements shall control which packs a tenant may use. | P02-S07, P10-S56 | 1 | Non-entitled tenant cannot create an assessment with that pack. |
| FR-PACK-06 | The SDK shall provide: schemas (manifest, requirement, declarative rule, evidence requirement, test requirement, workflow extension, UI configuration, report template), a sample pack, reference implementation, developer documentation, validation CLI, compatibility test suite, regression harness and signing/publication workflow. | P02-S07 | 1 | SDK artefacts exist and the CLI validates the sample pack in CI. |
| FR-PACK-07 | Executable pack extensions shall be designed but disabled until a pack requires one; when enabled they shall be trusted, reviewed, signed, sandboxed and unable to access tenant evidence directly. | P02-S07, U-05 | Design 1 | Attempt to load an executable extension in Phase 1 fails with "extensions disabled". |
| FR-PACK-08 | A simple new standard shall be addable without changing core LangGraph workflows, frontend source or core database schema. | P02-S07, P15-S70 | 1 (sample), 5 | A second synthetic pack is installed and assessed with no code change. |
| FR-PACK-09 | Pack content for a standard shall not be authored until its sources are recorded as Available with confirmed usage rights in the Standards Dependency Register. | P02-S05 §5.8, P06-S30 | All | Pack manifest requires a source-register reference; CI rejects packs with a BLOCKED source. |
| FR-PACK-10 | Pack versions shall support an **Advisory** state for defects: flag all pinned assessments and reports, block new completions on that version and create reviewer tasks; then Withdrawn. | P02-S07, P15-S69, ADR-0025 | 1 | Raising an advisory on the sample pack flags its assessments and blocks completion. |
| FR-PACK-11 | Moving an open assessment to another pack version shall require a human-approved migration recorded as a new assessment version; standard, pack or rule updates produce an impact report and migration proposal only. | P02-S07, P06-S30, ADR-0025 | 1 | Publishing a new pack version never changes the pinned version of an existing assessment. |

## FR-KNOW — Knowledge lifecycle and RAG

| ID | Requirement | Source | Phase | Acceptance |
|---|---|---|---|---|
| FR-KNOW-01 | Knowledge shall be held in logically separate repositories: authoritative compliance, security testing, tool capability, customer evidence (per tenant), expert assessment. | P06-S28 | 1 | Retrieval API requires a repository scope; cross-repository queries are not possible from agent tools. |
| FR-KNOW-02 | Authoritative documents shall be registered with source, version, effective dates, transition periods, integrity hash, licence and redistribution restrictions, and approval status. | P06-S30 | 1 | Unapproved knowledge is not retrievable by assessment workflows. |
| FR-KNOW-03 | Retrieval shall be served by Core: hybrid (pgvector + PostgreSQL full-text) with mandatory predicates for tenant **and** the caller's ABAC scope (organisation, product, environment, assessment), plus standard, version and requirement filters. Tenant evidence vectors shall be partitioned by tenant. | P03-S11, P06-S29, P09-S47, ADR-0005 | 1 | No cross-tenant hits and no hits outside the caller's product/assessment scope; per-tenant recall measured for small and large tenants. |
| FR-KNOW-04 | Every retrieved passage used in an output shall carry a resolvable citation (document, version, location). | P06-S29, P09-S51 | 1 | Citation validator rejects outputs with unresolved citations. |
| FR-KNOW-05 | Standard version comparison shall identify added, modified, removed requirements, changed rules/procedures/evidence needs and affected assessments, without applying new versions to historical assessments. | P06-S30 | 7 | Diff between two synthetic pack versions lists each change and affected assessments. |
| FR-KNOW-06 | Customer documents shall never override normative rules or system policies; tenant evidence is never placed in the system role. | P06-S29, R-04 | 1 | Injection test documents do not change rule outcomes or tool calls. |
| FR-KNOW-07 | Knowledge versions shall support approval, integrity verification and rollback. | P06-S30 | 1 | Rollback restores the prior approved knowledge version for new assessments only. |

## FR-RULE — Deterministic rules engine

| ID | Requirement | Source | Phase | Acceptance |
|---|---|---|---|---|
| FR-RULE-01 | All normative rules shall execute in a single Java rules module in the Core backend, reachable by API from LangGraph. Rule language (CEL/decision tables vs Drools) is fixed by ADR. | P03-S11, P06-S31, C-02, U-02 | 1 | LangGraph obtains rule results only through the rules API. |
| FR-RULE-02 | Rule types: scope, applicability, evidence requirement, test requirement, configuration validation, evidence sufficiency, freshness, cross-evidence consistency, cross-standard dependency, approval, remediation verification. | P06-S31 | 1 (engine), per pack (content) | Each rule type can be authored in the sample pack and evaluated. |
| FR-RULE-03 | Every normative rule shall carry the 17 metadata fields of P06-S31 (rule id, standard, version, requirement, testing procedure, source reference, conditions, inputs, logic, expected result, failure rationale, evidence, review needs, rule version, effective date, approval status, regression cases). | P06-S31 | 1 | Schema rejects rules missing any mandatory field. |
| FR-RULE-04 | AI-generated rules shall not be published as authoritative until approved by a qualified reviewer. | P06-S31 | 1 | AI-drafted rule remains in Draft state until approval event exists. |
| FR-RULE-05 | Rule evaluations shall be recorded with rule version, input facts and result, for lineage. | P05-S27 | 1 | Each finding links to the rule evaluations that produced it. |
| FR-RULE-06 | The rules runtime (CEL extension-function library and fact-resolver schema) shall be versioned, pinned per assessment and recorded in every rule evaluation; any change runs pack regression suites. | P05-S27, ADR-0025 | 1 | Changing an extension function does not alter results of assessments pinned to the previous runtime. |

## FR-AI — AI orchestration and LLM gateway

| ID | Requirement | Source | Phase | Acceptance |
|---|---|---|---|---|
| FR-AI-01 | The 15 logical agents of P05-S25 shall be implemented as nodes/subgraphs within 4–5 LangGraph graphs (Discovery; Scoping & Applicability; Planning; Validation & Gaps; Reporting), each agent remaining traceable. | P05-S25, U-01 | 1–2 | Agent-to-graph mapping documented; each agent node has its own tests. |
| FR-AI-02 | The reference workflow of P05-S26 shall be implemented, including the "Revise scope" loop and support for paused workflows, customer responses, assessor interventions, asynchronous collection and long-running jobs. | P05-S26, C-08 | 2 | Synthetic assessment runs end-to-end, pauses at each human gate and resumes. |
| FR-AI-03 | Workflows shall provide durable checkpoints (tenant-scoped), human approval interrupts with expiry, idempotent tool calls and event processing, bounded retries, timeouts, DLQs, cancellation, partial-failure recovery and state reconciliation. | P05-S27 | 1 | Fault-injection tests: worker kill mid-run resumes without duplicate side effects. |
| FR-AI-04 | PostgreSQL business state shall be authoritative; checkpoints hold execution state only. | P05-S27, CLAUDE.md §3 | 1 | Deleting a checkpoint does not lose any assessment decision. |
| FR-AI-05 | Workflows shall enforce bounded reasoning loops, maximum tool invocations, per-assessment token budgets and per-tenant cost limits. | P05-S27 | 1 | Exceeding a budget pauses the workflow and notifies the owner. |
| FR-AI-06 | The LLM gateway shall provide provider abstraction, model selection, version tracking, routing, approved fallback, structured output, token/cost monitoring, rate limits, retries, timeouts, model- and tenant-specific privacy policies, prompt versioning and model release approval. | P03-S12 | 1 | Gateway tests cover each capability; fallback never selects a non-approved provider or region. |
| FR-AI-07 | Only Bedrock (Claude) shall be enabled at launch; other provider adapters exist but are disabled until an approval ADR is recorded. | P03-S11, C-01 | 1 | Enabling another provider without an approval record fails. |
| FR-AI-08 | Each AI decision shall record prompt, model, model config, retrieval config, knowledge, pack, rule, workflow, tool and evidence versions. | P05-S27 | 1 | Lineage view reconstructs the decision context of any finding. |
| FR-AI-09 | The gateway shall transmit only the minimum authorized information for each task. | P03-S12 | 1 | Prompt-payload tests show DLP-cleaned, task-scoped content only. |
| FR-AI-10 | Only Core shall start or resume graph runs, passing a fresh OBO token that is never persisted; checkpoints shall hold references and control state only, encrypted with a per-tenant data key. | P05-S27, ADR-0003, ADR-0018 | 1 | Inspection of checkpoint storage finds no tokens and no evidence or chat content in clear. |

## FR-DISC — Discovery

| ID | Requirement | Source | Phase | Acceptance |
|---|---|---|---|---|
| FR-DISC-01 | Discovery shall gather facts through chat, uploaded documents and diagrams, existing assessment reports and authorized integrations, without forcing a fixed generic questionnaire. | P05-S25, P01-S04 | 2 | Synthetic tenant reaches a profile with fewer questions when documents are supplied. |
| FR-DISC-02 | The agent shall ask clarification questions when material facts are missing, driven by the pack's required-facts list. | P05-S25, P02-S07 | 2 | Missing required facts generate questions; answered facts close them. |
| FR-DISC-03 | Every fact shall be labelled as verified fact, customer declaration, AI inference, unknown or contradiction, with its source. | P04-S13, CLAUDE.md §5 | 2 | Profile view and API show label and source for every fact. |
| FR-DISC-04 | Non-English content shall be detected, recorded and flagged for human review. | M-12 | 2 | A non-English synthetic document creates a review task. |

## FR-ARCH — Customer architecture intelligence

| ID | Requirement | Source | Phase | Acceptance |
|---|---|---|---|---|
| FR-ARCH-01 | The platform shall maintain a versioned, machine-readable architecture model containing the 26 element types of P04-S13 (functions, applications, APIs, data stores, mobile apps, SDKs, cloud/network components, HSMs, SEs, crypto components, external systems, TPSPs, dependencies, relationships, trust boundaries, data flows, environments, versions). | P04-S13 | 2 | Schema covers all element types; synthetic architecture round-trips without loss. |
| FR-ARCH-02 | Every material fact and relationship shall carry source traceability. | P04-S13 | 2 | Each element links to at least one source record. |
| FR-ARCH-03 | Diagrams (system, deployment, network, payment data flow, sensitive data flow, trust boundary) shall be rendered from the model; edits write back to the model. Export as SVG, PNG and Mermaid. | P04-S13, A-06 | 2 | Editing a diagram element updates the model version; exports open in standard viewers. |
| FR-ARCH-04 | AI-generated diagrams and AI-inferred facts shall not count as verified evidence until reviewed and corroborated. | P04-S13 | 2 | Coverage engine does not accept unconfirmed AI facts as evidence. |
| FR-ARCH-05 | The Customer Environment Profile shall be a versioned, customer-confirmed snapshot of the model plus organisational facts. | P05-S25, A-07 | 2 | Confirmation creates an immutable profile version linked to the model version. |
| FR-ARCH-06 | Architecture versions shall support comparison and compliance impact analysis. | P04-S13 | 2 (compare), 7 (impact) | Diff between versions lists changed elements and affected scope decisions. |
| FR-ARCH-07 | Diagram images may be interpreted by OCR (text) and a vision model (assistive); outputs are AI-inferred facts requiring confirmation. | A-14 | 2 | Vision-derived facts are labelled AI inference. |

## FR-SCOPE — Scope determination

| ID | Requirement | Source | Phase | Acceptance |
|---|---|---|---|---|
| FR-SCOPE-01 | Scope shall be determined from selected packs, architecture, data flows, trust boundaries, dependencies, security-impacting components and pack scope rules. | P05-S25, P04-S14 | 2 | Every in-scope or excluded component has a scope decision record. |
| FR-SCOPE-02 | Every inclusion and exclusion shall carry an explicit justification; exclusions require supporting evidence and approval. | P04-S14, CLAUDE.md §5 | 2 | An exclusion without justification and approval cannot be saved as final. |
| FR-SCOPE-03 | Systems shall not be excluded merely because data is encrypted, tokenized or segmented. | P04-S14 | 2 | Guardrail rejects exclusions whose only justification is one of these properties. |
| FR-SCOPE-04 | Packs shall be able to define scope categories; for PCI DSS: CDE, connected-to, security-impacting, potentially out-of-scope, further investigation required. | P04-S14 | 2 | DSS pack scope categories appear in the scope view without core code changes. |
| FR-SCOPE-05 | Scope rejection shall allow revision of justification or reviewer comments without forcing rediscovery; missing facts route back to discovery. | C-08 | 2 | Both loops are exercised in the workflow test. |

## FR-APPL — Requirement applicability

| ID | Requirement | Source | Phase | Acceptance |
|---|---|---|---|---|
| FR-APPL-01 | Applicability shall be determined per requirement and sub-requirement: Applicable, Not Applicable, Conditionally Applicable, Undetermined. | P05-S25 | 2 | Applicability matrix shows a value for every enumerated requirement. |
| FR-APPL-02 | Not Applicable requires authoritative justification and approval. | P05-S25, CLAUDE.md §5 | 2 | N/A cannot be finalised without justification and approval record. |
| FR-APPL-03 | Missing evidence shall never be interpreted as non-applicability. | P05-S25, P09-S52 | 2 | Guardrail test: removing evidence leaves status Undetermined, not N/A. |
| FR-APPL-04 | Conditionally Applicable means dependence on an unresolved fact and shall be resolved before reporting. | A-02 | 2 | Final report generation is blocked while any requirement is Conditionally Applicable. |

## FR-COV — Assessment coverage

| ID | Requirement | Source | Phase | Acceptance |
|---|---|---|---|---|
| FR-COV-01 | Coverage shall be computed by deterministic enumeration from the pack catalogue, not RAG. | P04-S15, P06-S29 | 2 | Coverage count equals catalogue count for the pinned pack version. |
| FR-COV-02 | Coverage shall track the 16 counters of P04-S15 (total, applicable, N/A, conditional, undetermined, unassessed requirements; required/collected/validated evidence; required/completed tests; interviews; observations; specialist reviews; assessor approvals; outstanding gaps). | P04-S15 | 2 | Dashboard and API expose all counters. |
| FR-COV-03 | No applicable requirement or mandatory testing procedure may be silently omitted; omissions block completion. | P04-S15 | 2 | Removing a requirement's record raises a coverage error. |
| FR-COV-04 | Readiness percentages shall be labelled as internal readiness, never as official compliance scores. | P04-S15, P11-S57 | 2 | Output guardrail rejects "compliance score" wording. |

## FR-EVP — Evidence planning

| ID | Requirement | Source | Phase | Acceptance |
|---|---|---|---|---|
| FR-EVP-01 | For each applicable requirement and testing procedure, the platform shall generate evidence requirements with the 12 attributes of P04-S17 (standard, requirement, procedure, evidence type, source, target component, owner, method, frequency, coverage, validity, review need). | P04-S17 | 2 | Each evidence requirement record has all attributes populated or explicitly "unknown". |
| FR-EVP-02 | Evidence requirements shall distinguish: automatic collection, manual upload, prepared from verified information, interview, observation, specialist testing, laboratory evaluation. | P04-S17 | 2 | Collection method is one of these values. |
| FR-EVP-03 | Existing evidence and reports shall be evaluated before new evidence is requested. | P01-S04, P04-S18 | 2 | Requests are not generated where valid existing evidence is mapped. |
| FR-EVP-04 | Evidence requests shall have owners, due dates and status tracking. | P04-S17 | 2 | Evidence Contributor sees only assigned requests with due dates. |
| FR-EVP-05 | Evidence document preparation assistance (policies, procedures, diagrams, control descriptions, questionnaires) shall produce **drafts** that cannot count as implementation evidence. | P05-S25 | 2 | Draft documents carry a "draft — not evidence" label and are excluded from sufficiency rules. |

## FR-ING — Evidence ingestion and data protection

| ID | Requirement | Source | Phase | Acceptance |
|---|---|---|---|---|
| FR-ING-01 | Upload shall support PDF, Word, Excel, CSV, JSON, XML, images, diagrams, configuration exports, security reports, declarations, interview and observation records. | P07-S35 | 1 | Each type ingests in the synthetic test corpus. |
| FR-ING-02 | Ingestion shall apply file-type and size validation, archive/decompression limits, malware scanning and quarantine before any parsing. | P07-S35 | 1 | EICAR and zip-bomb samples are quarantined; nothing is parsed or indexed. |
| FR-ING-03 | Parsing of untrusted files shall run in a sandboxed parser pool with no database credentials and no network egress. | P07-S35, C-07 | 1 | Parser container has no egress and no DB secret (verified by infra test). |
| FR-ING-04 | A single versioned DLP service shall run **before persistence, indexing and LLM transmission** for every unit, blocking or redacting full PAN, CVV/CVC, SAD, PINs, PIN blocks, private keys, clear secret keys, passwords, API secrets, access tokens, and production transaction payloads (incl. ISO 8583 messages and EMV TLV data), with OCR for images and scanned PDFs and extraction of embedded or hidden content. Truncation formats allowed are configured from licensed sources (HLD-O9). No tenant override in the initial product. | P09-S49, C-06, ADR-0010 | 1 | Seeded synthetic corpus: 100% of seeded prohibited items blocked or redacted before storage; recogniser version recorded in provenance. |
| FR-ING-05 | The same protections shall apply to chat messages, connector outputs, scanner outputs, reports, embeddings, caches, checkpoints and logs. | P09-S49 | 1 | Seeded data does not appear in any of these stores in tests. |
| FR-ING-06 | Users shall see client-side warnings before upload about prohibited data. | P09-S49 | 1 | Upload dialog shows the warning. |
| FR-ING-07 | Embedded instructions in uploaded content shall never be executed. | P07-S35, P09-S51 | 1 | Injection corpus does not trigger tool calls or policy changes. |
| FR-ING-08 | Full source-code ingestion shall be disabled by default and require explicit tenant approval and data-handling controls. | P07-S37, CLAUDE.md §6 | 3 | Repository connector collects metadata only unless an approval record exists. |
| FR-ING-09 | Quarantine and intermediate storage shall be unversioned, excluded from replication and backup, and expire within 24 hours; rejected originals are deleted and only their hash, size, type and reason recorded. Uploads use presigned POST with a size policy and server-generated keys. | P09-S49, ADR-0010 | 1 | A rejected seeded file leaves no object version, replica or backup copy. |

## FR-PROV — Evidence provenance and chain of custody

| ID | Requirement | Source | Phase | Acceptance |
|---|---|---|---|---|
| FR-PROV-01 | Evidence records shall hold the 23 provenance fields of P04-S21 where applicable (ids, source, collector, version, timestamps, validity, hash, signature info, classification, versions, scope, transformation/redaction/approval history, mappings). | P04-S21 | 1 core, 3 complete | Schema and API include all fields. |
| FR-PROV-02 | Evidence shall carry a trust level derived from source type, signature verification, metadata consistency and corroboration; a hash alone never establishes authenticity. | P04-S21, A-03 | 2 | Trust level is computed and explained for each record. |
| FR-PROV-03 | Original evidence shall be preserved (where legally permitted) and every transformation recorded. | P04-S21 | 1 | Original and derived objects are linked; derived objects reference the transformation. |
| FR-PROV-04 | Audit records shall be tamper-evident (hash-chained, periodically anchored to S3 Object Lock). | P04-S21, M-15 | 1 | Tampering with an audit row is detected by the verifier. |
| FR-PROV-05 | Authorized assessor export shall include a signed manifest (hash list + KMS asymmetric signature + public verification key). | P04-S21, M-13 | 2 | Export verifies with the published key; a modified file fails verification. |

## FR-VAL — Evidence validation

| ID | Requirement | Source | Phase | Acceptance |
|---|---|---|---|---|
| FR-VAL-01 | Validation shall assess relevance, completeness, authenticity (trust level), freshness, integrity and technical configuration against applicable requirements and testing procedures. | P04-S20 | 2 | Each validated record carries per-criterion results. |
| FR-VAL-02 | Validation outcomes shall distinguish sufficient, insufficient, missing, outdated, conflicting, invalid and specialist-review-required evidence. | P04-S20 | 2 | Enumerations match; each outcome has a rationale. |
| FR-VAL-03 | A requirement shall never be concluded Satisfied solely because no weakness was found; missing evidence is never treated as proof of failure. | P04-S20, P09-S52 | 2 | Guardrail test cases for both conditions pass. |
| FR-VAL-04 | Cross-evidence validation shall correlate declarations, architecture documents, cloud configs, code findings, test reports, operational records, policies and procedures, detect contradictions and trigger reassessment. | P05-S25 | 3 | Seeded contradiction in synthetic evidence is detected and opens a reassessment item. |
| FR-VAL-05 | Alternative controls shall be considered: absence of a specific feature is not automatically non-compliance. | P07-S36 | 3 | Rule test with an alternative control yields "review" rather than "Not Satisfied". |
| FR-VAL-06 | `Satisfied` shall require the pack sufficiency rule's minimum evidence trust level and required procedure types; declaration-only or AI-interpretation-only support shall resolve to Insufficient Evidence or Assessor Review Required; `Satisfied` appears in an issued report only after per-requirement human acceptance. | P09-S52, CLAUDE.md §5, ADR-0025 | 2 | A requirement supported only by a customer declaration cannot reach Satisfied; an unaccepted Satisfied is shown as pending review in reports. |

## FR-VER — Independent verification

| ID | Requirement | Source | Phase | Acceptance |
|---|---|---|---|---|
| FR-VER-01 | High-risk conclusions (scope exclusions, N/A, Satisfied on requirements tagged **critical** in the pack, remediation closure) shall be independently verified by deterministic rules and a **separate verification graph** with its own prompts and no shared state; a different model tier on the same provider is allowed. | P04-S22, A-04, ADR-0025 | 2 | Verification record exists for each high-risk conclusion and is produced by the verification graph. |
| FR-VER-02 | Conflicts, ambiguity, insufficient evidence and high-risk decisions shall escalate to a qualified reviewer. Model agreement is never proof. | P04-S22 | 2 | Disagreement creates a review task; no auto-acceptance path exists. |
| FR-VER-03 | The record shall hold the original AI conclusion, deterministic result, verification result, human decision and final rationale. | P04-S22 | 2 | All five fields are stored and shown in lineage. |

## FR-GAP — Gap analysis and remediation

| ID | Requirement | Source | Phase | Acceptance |
|---|---|---|---|---|
| FR-GAP-01 | Gaps shall be classified as confirmed control failure, potential weakness, missing evidence, insufficient testing, conflicting evidence, unresolved applicability or unassessed requirement. | P05-S25 | 2 | Gap report groups by these classes. |
| FR-GAP-02 | Remediation recommendations shall include finding, affected components, requirements, security impact, recommendation, priority, suggested owner, closure evidence and retesting. | P05-S25 | 2 | Each remediation item has all fields. |
| FR-GAP-03 | Remediation shall be tracked through closure with evidence resubmission, retesting and closure validation; customer environments are never modified automatically. | P01-S04, P05-S25 | 2 | Closure requires validated closure evidence and reviewer approval. |

## FR-REP — Reporting

| ID | Requirement | Source | Phase | Acceptance |
|---|---|---|---|---|
| FR-REP-01 | The 20 report types of P11-S57 shall be generated in PDF, Word, Excel and JSON as applicable. | P11-S57 | 2 (core set), later phases by feature | Each report renders from a synthetic assessment. |
| FR-REP-02 | Every compliance finding shall contain the 15 fields of P11-S57. | P11-S57 | 2 | Report schema enforces all fields. |
| FR-REP-03 | Reports shall carry a mandatory label: AI-generated draft, customer-reviewed, internal readiness, qualified-assessor-reviewed or formally approved. | P11-S57 | 2 | Unlabelled report generation fails. |
| FR-REP-04 | Reports shall preserve standard and pack versions, scope, applicable requirements, evidence references, rationale, findings, limitations, recommendations and approval status. | P04-S23 | 2 | Report metadata block contains all items. |
| FR-REP-05 | Official templates (ROC/SAQ/AOC/ROV) shall be populated only when (a) usage rights are confirmed, (b) used within the assessor's workflow, and (c) watermarked as draft until assessor sign-off. Otherwise the platform produces readiness drafts mapped to template structure. | P11-S57, C-09 | 5+ | Template population is disabled where the register shows rights unconfirmed. |
| FR-REP-06 | Output guardrails shall prevent certification claims ("certified", "PCI compliant") outside approved contexts. | P11-S57, R-13 | 2 | Restricted-vocabulary test passes. |
| FR-REP-07 | Report rendering shall run in a network-less sandbox; CSV and Excel exports shall neutralise formulas. | P09-S53, ADR-0023 | 2 | A report containing external resource references renders without network calls; exported cells starting with = + - @ are neutralised. |

## FR-REV — Human review and approvals

| ID | Requirement | Source | Phase | Acceptance |
|---|---|---|---|---|
| FR-REV-01 | A reviewer queue shall support assignment, due dates, escalation and delegation (subject to SoD) for profile confirmation, scope, N/A, findings, test authorization and report approval. | C-04, M-10, P05-S27 | 1–2 | Queue items move through assigned → decided; overdue items escalate. |
| FR-REV-02 | Internal reviewers shall approve, reject or comment at requirement level, and accept or reject AI findings. | C-04, P10-S55 | 2 | Decisions are stored with actor, time and rationale. |
| FR-REV-03 | Approvals shall follow three rules: (a) pending approval requests expire if unanswered and return to the queue; (b) forward-looking authorizations (test windows, assessor access, support access) have validity windows; (c) granted approvals are immutable and can only be superseded in a new assessment version. | P05-S27, ADR-0025 | 1 | A granted approval in a signed-off assessment remains unchanged after its validity date; superseding it creates a new assessment version. |
| FR-REV-04 | Human overrides of AI or rule outcomes shall be recorded with justification. | P09-S51 | 2 | Override without justification is rejected. |

## FR-STP — Security test planning

| ID | Requirement | Source | Phase | Acceptance |
|---|---|---|---|---|
| FR-STP-01 | Test requirements shall be derived from selected packs, applicable requirements, testing procedures, architecture, technology stack, data flows, product type, environment, existing controls and existing test evidence. | P04-S18 | 2 | Security Test Requirement Report lists source requirement for each test. |
| FR-STP-02 | Each planned test shall state objective, targets, methodology, frequency, tools, network perspective, credentials, prerequisites, automation feasibility, tester qualifications, existing coverage, authorization, lab involvement and retesting. | P04-S18 | 2 | All fields present or "unknown". |
| FR-STP-03 | Existing test reports shall be evaluated for freshness, target applicability, methodology and coverage before new tests are recommended. | P04-S18, P08-S46 | 2 | A fresh, applicable synthetic report suppresses the duplicate test. |
| FR-STP-04 | Test requirements shall differ per standard as defined by pack content, not generic assumptions. | P04-S18 | 2, 5, 6 | Same architecture yields different test sets for DSS vs Secure Software sample packs. |

## FR-TEST — Security test execution

| ID | Requirement | Source | Phase | Acceptance |
|---|---|---|---|---|
| FR-TEST-01 | A tool-independent Security Test Catalogue shall hold the 25 fields of P08-S40 and support the 7 execution modes. Catalogue data lives in Core and is available for test planning from Phase 2. | P08-S40, AR-27 | 2 | Catalogue schema enforces fields; each mode is representable; Phase 2 test planning reads it. |
| FR-TEST-02 | A Security Tool Capability Registry (data in Core) shall record the 12 attributes of P08-S41 per tool, including confirmed licence, version and review date; tools without a confirmed licence cannot be enabled for execution. | P08-S41, LICENSING_REGISTER | 2 (data), 4a (enablement) | Enabling a tool with licence "verify" fails. |
| FR-TEST-03 | Tools shall be invoked only through typed adapters (capability discovery, compatibility, profile validation, authorization check, submit, status, results, cancel, normalise, evidence, version, licence); the LLM never generates scanner commands. | P08-S42 | 4a | No adapter accepts free-form command strings. |
| FR-TEST-04 | Execution shall require: valid ownership/authority proof for every target (FR-TEST-14), a written authorization record (signer, role, targets, windows, profiles, expiry, signed document hash), allowlist, approved scope/window/profile, rate and concurrency limits. | P08-S45, M-03, ADR-0022 | 4a | A job without valid proofs or authorization is never signed. |
| FR-TEST-05 | Tests shall be non-destructive by default; intrusive profiles require explicit human approval. | P08-S45 | 4a | Intrusive profile without approval is rejected. |
| FR-TEST-06 | Authorization shall be enforced independently of the LLM. Jobs shall be signed by Core's authorization service and verified offline by the worker manager immediately before execution (window, expiry, revocation list); targets are pinned to IPs and redirects outside the allowlist are rejected by the per-job egress proxy. | P08-S44, P08-S45, ADR-0012 | 4a | Unsigned, expired or revoked jobs do not start; DNS-rebinding and off-allowlist redirect tests are blocked. |
| FR-TEST-07 | Workers shall run in a separate AWS account with no network route to the core account, as short-lived tasks with no task or instance role, their own security group allowing only the job's pinned targets, and egress through the per-job proxy and the account firewall. | P08-S43, P08-S44, ADR-0012 | 4a | Isolation tests: a task cannot reach the core VPC, other tasks' targets, metadata credentials or other tenants. |
| FR-TEST-08 | An emergency stop shall drop traffic statelessly (subnet NACL deny + Network Firewall stateless drop rule), deny result uploads by bucket policy, stop tasks and revoke via the revocation list, with an independent break-glass path; available without step-up. | P08-S44, P08-S45, ADR-0012 | 4a | Drill with long-lived connections meets NFR-PERF-09. |
| FR-TEST-09 | Private connectivity (VPN, peering, Transit Gateway) shall terminate in per-tenant testing VPCs, support overlapping CIDRs and never connect to the core application network. | P08-S44, A-15, U-04 | 4b | Two tenants with identical CIDRs are tested concurrently without cross-reachability. |
| FR-TEST-10 | Unavailable access or authorization shall record the test as **Blocked**, never passed. | P08-S44 | 4a | Blocked tests appear in coverage as blocked. |
| FR-TEST-11 | Results shall be written to a results quarantine and ingested through the full untrusted-content pipeline before use; records preserve raw permitted output (after DLP), normalised findings, tool version, profile, targets, methodology, timestamps, logs, tester identity, coverage and limitations. | P08-S46, P09-S49, ADR-0010 | 4a | Result records contain all fields; seeded prohibited data in scanner output never reaches the evidence store. |
| FR-TEST-12 | Customer-owned scanner results (e.g. Tenable, Burp, Checkmarx) shall be importable as evidence. | P08-S41, U-04 | 3/4a | Import of a synthetic scanner export creates normalised findings with provenance. |
| FR-TEST-13 | Automated testing shall never be presented as a substitute for ASV scans, qualified penetration tests or laboratory evaluations. | P08-S46 | 4a | Report labels state the limitation. |
| FR-TEST-14 | Target authority shall be proven per target kind: hostname proofs (DNS TXT or HTTP file fetched per resolved IP without redirects) authorize only L7 tests to that Host/SNI; IP targets need AWS-linked ownership checked at signing and execution, or RDAP + signed letter + platform review; third-party targets need independently verified third-party authorization; shared-edge ranges are denied for IP-pinned tests; proofs expire after 90 days. | P08-S45, ADR-0022 | 4a | A hostname pointed at a third-party IP cannot be network-scanned; IP tests on shared-edge ranges are rejected. |
| FR-TEST-15 | Test authorization shall involve two different principals (testing signatory and plan approver), plus a platform Testing Operations approver for intrusive profiles, with WebAuthn step-up. | P08-S45, P09-S48, ADR-0022 | 4a | Same-user signature and approval is rejected with an SoD reason code. |
| FR-TEST-16 | Core and the testing account shall exchange only signed jobs, control messages, status messages and results through queues and storage; no network route shall exist between them. | P08-S43, ADR-0012 | 4a | Network reachability tests from worker tasks to any core-account address fail. |
| FR-TEST-17 | Customers shall be able to cancel jobs and revoke authorizations at any time without step-up; signed jobs shall carry plan digest, authorization record and document hash, image digest and runtime/request limits; the worker manager fails closed on a stale revocation list. | P08-S45, ADR-0012, ADR-0022 | 4a | Revoking an authorization stops its running jobs within NFR-PERF-09. |

## FR-COL — Automated evidence collection

| ID | Requirement | Source | Phase | Acceptance |
|---|---|---|---|---|
| FR-COL-01 | A common Evidence Provider/Collector interface shall support manual, document, cloud, source code, CI/CD, scanner, enterprise document, assessor observation, laboratory and future customer-hosted providers. | P07-S34 | 1 (interface), 3 | New provider added by implementing the interface only. |
| FR-COL-02 | Every collector shall meet the 18 requirements of P07-S39 (tenant authorization, connection validation, capability discovery, least privilege, read-only default, structured output, provenance, timestamps, versioning, error handling, credential isolation, audit, rate limiting, classification, sensitive-data filtering, idempotency, status, freshness). | P07-S39 | 3 | Collector conformance test suite passes. |
| FR-COL-03 | AWS collection shall use customer-created cross-account roles with unique per-connection external IDs, role ownership verification, STS session policies/tags, read-only templates (Terraform/CloudFormation) and connection verification. Role ARNs are never accepted from the LLM. | P07-S36, R-02 | 3 | Confused-deputy test (wrong external ID, foreign ARN) fails safely. |
| FR-COL-04 | AWS collection shall cover the 22 services and 17 configuration fact types of P07-S36 and never retrieve secret values, private keys, PIN data or prohibited payment data. | P07-S36 | 3 | Collector output contains only metadata; Secrets Manager returns metadata only. |
| FR-COL-05 | Source code and CI/CD collection shall support GitHub, GitLab, Bitbucket, Jenkins, GitHub Actions, GitLab CI, SonarQube, existing SAST/DAST, dependency scanning, SBOM and artifact repositories, preferring findings and metadata over code. | P07-S37 | 3 | Synthetic repos yield branch-protection, review and pipeline facts without code bodies. |
| FR-COL-06 | Enterprise document connectors (SharePoint, Confluence, Jira, Google Drive, ServiceNow) shall use scoped, minimum-access authorization. | P07-S38 | 3+ | Connector requests only read scopes on selected spaces. |
| FR-COL-07 | Collectors shall not expose filesystem, shell, database or cloud access to the LLM. | P07-S39, CLAUDE.md §6 | 3 | Agent tool list contains only typed collector tools. |
| FR-COL-08 | Connector credentials shall be stored one secret per connection under the tenant key and read only by Core; collection jobs receive short-lived, job-scoped credentials (per-cell assumer role with external ID and `sts:SourceIdentity`, or short-lived OAuth tokens); collectors hold no Secrets Manager or tenant-key permissions. | P09-S47, P07-S39, ADR-0023 | 3 | A compromised collector job can use only its own short-lived credentials. |
| FR-COL-09 | Collectors shall reach customer endpoints only through an SSRF-safe egress proxy that blocks private, link-local, IMDS and VPC-endpoint ranges, pins DNS, re-checks redirects and enforces per-connection host allowlists. On-premises sources are supported via exports or customer-owned tools only. | P09-S53, P08-S44, ADR-0023 | 3 | SSRF test URLs (169.254.169.254, internal hostnames, redirect chains) are blocked. |

## FR-TI — Payment technical intelligence

| ID | Requirement | Source | Phase | Acceptance |
|---|---|---|---|---|
| FR-TI-01 | The 16 analyzers of P04-S16 shall be implemented as rule sets plus prompt templates within a Technical Intelligence module, reusable across packs. | P04-S16, U-01 | 2 onward, per pack | Each analyzer is invocable by more than one pack. |
| FR-TI-02 | Each analyzer shall support technology/component discovery, structured evidence, fact extraction, deterministic validation, AI interpretation, weakness identification, requirement mapping, traceability, specialist review and remediation. | P04-S16 | Per analyzer | Analyzer test suite covers each step. |
| FR-TI-03 | Analysis of PAN/SAD handling, PIN processing and keys shall use metadata, configurations and declarations only, never the data values. | P04-S16, C-06 | 2 | No analyzer input contains seeded prohibited values. |
| FR-TI-04 | Payment protocol, HSM and cryptographic validation harnesses shall be handled through evidence and specialist-review workflows; any harness integration requires an ADR and licence check. | A-09 | 6 | Specialist review tasks are created where harnesses would be needed. |

## FR-ASR — Assessor and laboratory collaboration

| ID | Requirement | Source | Phase | Acceptance |
|---|---|---|---|---|
| FR-ASR-01 | Authorized QSAs, QPAs, Secure Software and Secure SLC assessors, MPoC labs, penetration testers and internal auditors shall review with time-limited access. | P10-S55 | 5 | External assessor reviews a synthetic assessment and access expires. |
| FR-ASR-02 | Capabilities: assignment, evidence requests, comments, independent findings, AI finding acceptance/rejection, scope/applicability review, test plan approval, test evidence review, lab status, specialist review, remediation verification, approval history, sign-off, report preparation, authorized export. | P10-S55 | 5 (core), 8 (full) | Each capability exercised in E2E test. |
| FR-ASR-03 | Assessor qualifications shall be verified manually by a platform admin against PCI SSC public listings, with expiry and re-verification; independence declarations shall be recorded. | M-08, P10-S55 | 5 | Unverified or expired assessors cannot sign off. |
| FR-ASR-04 | Laboratory evaluation shall be tracking only (status, documents, lab findings uploaded by authorized lab users). | A-08 | 5 | No lab-system integration exists; lab uploads carry lab provenance. |
| FR-ASR-05 | Readiness assessments shall be clearly distinguished from formal assessor-approved deliverables. | P10-S55 | 5 | UI and reports show the distinction label. |

## FR-MULTI — Multi-standard and Common Control Library

| ID | Requirement | Source | Phase | Acceptance |
|---|---|---|---|---|
| FR-MULTI-01 | Assessments may cover several packs simultaneously, with shared evidence requests and duplicate-evidence detection. | P06-S32 | 7 | One evidence request satisfies requests from two packs. |
| FR-MULTI-02 | Evidence reuse shall be independently validated per standard for scope, requirement, freshness, product and environment version, methodology, coverage and assessor qualification. | P06-S32, CLAUDE.md §4 | 7 | Reused evidence carries a per-standard validation record. |
| FR-MULTI-03 | Common controls, control-to-requirement and cross-standard mappings shall be expert-reviewed and versioned. Library source is open (B-06). | P06-S32, A-11 | 7 | Unreviewed mappings are not used in assessments. |
| FR-MULTI-04 | Satisfying one standard shall never automatically satisfy another. | P06-S32 | 7 | Guardrail test passes. |

## FR-CONT — Continuous compliance

| ID | Requirement | Source | Phase | Acceptance |
|---|---|---|---|---|
| FR-CONT-01 | A common event model shall cover the 12 event types of P11-S58 and determine affected components, assessments, requirements, evidence, tests and conclusions. | P11-S58 | 7 | Each event type produces an impact set in tests. |
| FR-CONT-02 | The platform shall support scheduled and event-triggered collection, drift detection, evidence expiry, vulnerability monitoring, test due dates and alerts. | P04-S24, P11-S58 | 7 | Expired synthetic evidence raises an alert. |
| FR-CONT-03 | Reassessment shall be targeted; scope-affecting changes shall trigger scope and applicability re-evaluation. | P11-S58 | 7 | Only affected requirements are re-evaluated. |
| FR-CONT-04 | Monitoring shall be read-only. | P04-S24 | 7 | No write permissions in monitoring roles. |

## FR-COM — Commercial SaaS management

| ID | Requirement | Source | Phase | Acceptance |
|---|---|---|---|---|
| FR-COM-01 | Usage metering shall record AI tokens and cost, evidence storage, assessments, and testing jobs/targets/runtime/tool licence cost per tenant. | P10-S56, A-13 | 1 (model), 8 | Metering records exist for synthetic usage. |
| FR-COM-02 | Plans, per-pack and bundled subscriptions, assessment entitlements, testing credits, trials, feature flags, upgrades/downgrades and enterprise contracts shall be supported. Billing provider chosen by Phase 8 ADR. | P10-S56, M-09 | 8 | Plan change updates entitlements without altering assessments. |
| FR-COM-03 | Partner, reseller, assessor-organisation and laboratory-organisation management, with optional partner branding. | P10-S56 | 8 | Partner can manage assigned tenants only. |
| FR-COM-04 | Subscription restrictions shall never alter assessment conclusions or historical evidence; expiry triggers export and retention workflows. | P10-S56 | 8 | Downgrade test leaves historical results unchanged. |

## FR-NOT — Notifications

| ID | Requirement | Source | Phase | Acceptance |
|---|---|---|---|---|
| FR-NOT-01 | In-app and email notifications for assignments, due dates, approvals, blocked items, alerts. | P10-S54, M-07 | 1 | Synthetic events produce in-app and email notifications. |
| FR-NOT-02 | Signed webhooks. | M-07 | 7 | Webhook payload signature verifies. |
| FR-NOT-03 | Notifications shall not contain evidence content or prohibited data. | P09-S49 | 1 | Notification content test passes. |

## FR-GRD — AI and compliance guardrails

| ID | Requirement | Source | Phase | Acceptance |
|---|---|---|---|---|
| FR-GRD-01 | AI security guardrails shall be implemented at input, knowledge, reasoning, tool execution, output and governance boundaries with the controls listed in P09-S51. | P09-S50, P09-S51 | 1 | Guardrail test suite covers each boundary. |
| FR-GRD-02 | Guardrails shall be enforced in code and infrastructure, independent of prompts and of LangGraph decisions. | P09-S50, P09-S51 | 1 | Disabling a prompt instruction does not disable enforcement. |
| FR-GRD-03 | The Compliance Guardrail Engine shall validate scope exclusions, applicability, coverage, evidence sufficiency, testing coverage, citations, state transitions, standard version, approvals, unsupported conclusions, report consistency and remediation closure. | P09-S52 | 1–2 | Each validation has positive and negative tests. |
| FR-GRD-04 | The nine mandatory principles of P09-S52 shall be enforced deterministically where possible. | P09-S52 | 2 | Principle test cases pass. |
| FR-GRD-05 | Guardrail tools (NeMo, Guardrails AI, LLM Guard, Presidio, …) shall be adopted only after evaluation and licence check. | P09-S51 | 1 | Adopted tools have an evaluation record. |
| FR-GRD-06 | Every status write (applicability, scope, evidence validation, finding, remediation, approval, lifecycle) shall pass through Core's transition service, which runs the compliance guardrails in the same transaction; the AI service may only propose. | P09-S50, P09-S52, ADR-0025 | 1 | A direct tool call attempting to set Satisfied without sufficient evidence is rejected and audited. |
| FR-GRD-07 | Model-generated text shall reach users only through typed sinks checked by Core (DLP, restricted vocabulary, sanitisation), streamed in checked segments and rendered without images, raw HTML or auto-fetched links. | P09-S51, ADR-0029 | 1 | Exfiltration-by-rendering cases in the injection suite produce no outbound requests. |

## FR-API — APIs and internal tool contracts

| ID | Requirement | Source | Phase | Acceptance |
|---|---|---|---|---|
| FR-API-01 | All core capabilities shall have versioned OpenAPI contracts with authentication, authorization, validation, rate limiting, idempotency keys, error model, correlation ids and backward compatibility. | P12-S60 | 1 | Contract tests run in CI. |
| FR-API-02 | Agent tools shall be typed internal contracts (inputs, outputs, permissions, side effects, timeouts, errors), taking identifiers rather than free-form targets; MCP, if used, is not a substitute for authorization. | P12-S60, R-04 | 1 | Tool schema review; tools reject free-form targets. |
| FR-API-03 | The AI service shall call the Core backend with a workload identity plus an on-behalf-of tenant token minted by the Core backend. | TECHNOLOGY_EVALUATION §2 | 1 | Tool calls without a valid OBO token are rejected. |
| FR-API-04 | A customer-facing public API is out of initial scope; internal APIs shall be designed to be exposable later. | M-16 | 7+ | — |

## FR-ADM — Platform administration and support

| ID | Requirement | Source | Phase | Acceptance |
|---|---|---|---|---|
| FR-ADM-01 | Admin functions shall be served on a separate hostname behind stricter WAF/IP policy within the single React application. | U-07 | 1 | Admin routes are unreachable from the customer hostname. |
| FR-ADM-02 | Support access to tenant data shall be just-in-time, tenant-approved, time-boxed, action-logged and visible to the tenant. | P09-S48, M-14 | 1 | Support engineer without approval sees no evidence; approved session expires. |
| FR-ADM-03 | Sub-processor register (LLM provider, scanners) visible to tenants, with change notification. | M-04 | 1 | Tenant can view sub-processors; change triggers notification. |
| FR-ADM-04 | Platform health, cost and per-tenant usage dashboards. | P10-S56, P12-S62 | 1 | Dashboards populated from synthetic load. |
