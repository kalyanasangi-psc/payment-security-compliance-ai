# Payment Security & Compliance AI Platform
## Reference Architecture — Version 1.0

**Status:** Proposed baseline; subject to architecture approval.  
**Companion documents:** `CLAUDE.md`, `documentation/requirements/MASTER_PRODUCT_REQUIREMENTS_V1.2.md`.  
**Revision:** 2026-11-30: PCI TSP and PCI 3DS Core removed (SD-01/SD-02, `documentation/review/SCOPE_DECISIONS.md`).  
**Picture:** `TARGET_ARCHITECTURE.svg`, with later approved decisions; differences and state of implementation in `documentation/review/ARCHITECTURE_CONFORMANCE_MATRIX.md`.  
**Purpose:** Define the logical architecture and constraints for detailed design, not a finalized physical deployment or certification claim.

## 1. Architectural decisions

- Enterprise multi-tenant Central SaaS on AWS; no mandatory permanent customer-side installation.
- React/TypeScript portal, Java Spring Boot domain backend, Python LangGraph runtime orchestration; Claude Code is development tooling only.
- Claude via Bedrock initially, behind a model-independent gateway. Evaluate regional availability, retention, licensing and model accuracy.
- PostgreSQL/RDS authoritative business state; pgvector for retrieval; encrypted S3 evidence; SQS asynchronous jobs; KMS and Secrets Manager.
- API Gateway, Cognito/OIDC, WAF, EKS and NGINX Ingress for core workloads; isolated ECS/EC2 testing workers; Terraform, Jenkins, OpenTelemetry and CloudWatch.
- Prefer modular deployment over microservice proliferation. Deterministic rules, independent authorization and human approvals constrain AI.
- Design for all five packs (PCI TSP and PCI 3DS Core are out of scope per SD-01); implement PCI DSS first. Future hybrid evidence gateways and private deployments are extension points, not initial dependencies.

## 2. System context

```mermaid
flowchart LR
    U[Customer users] --> P[Central SaaS]
    A[Qualified assessors and laboratories] --> P
    O[Platform administrators] --> P
    P --> M[Approved model providers]
    S[Authorized standards sources] --> P
    P --> C[Customer cloud and document APIs]
    P --> G[Git and CI/CD APIs]
    P --> T[Authorized public and private test targets]
    P --> B[Billing provider]
```

## 3. Mandatory logical reference architecture

```mermaid
flowchart TB
    subgraph UI[Presentation]
        CP[Customer portal]
        AP[Assessor and laboratory portal]
        AD[Administration portal]
    end
    subgraph CORE[SaaS control plane]
        GW[API Gateway and WAF]
        ID[OIDC and Cognito]
        BE[Spring Boot domain backend]
        LG[LangGraph orchestration]
        EN[13 reusable product engines]
        PF[Pack framework and SDK]
        RC[Authoritative requirement catalogue]
        DR[Deterministic rules and common controls]
        GA[AI and compliance guardrails]
        AU[Independent authorization and approvals]
    end
    subgraph PACK[Pluggable standard packs]
        P1[PCI DSS]
        P2[PCI MPoC]
        P3[PCI PIN]
        P4[PCI Secure SLC]
        P5[PCI Secure Software]
        P6[Future packs]
    end
    subgraph KNOW[Knowledge and model services]
        KR[Authoritative standards RAG]
        ER[Tenant evidence RAG]
        TK[Testing knowledge and tool registry]
        MG[Model-independent gateway]
        ML[Claude Bedrock and approved alternatives]
    end
    subgraph STORE[Protected data services]
        DB[PostgreSQL and pgvector]
        S3[Encrypted evidence S3]
        KS[KMS and Secrets Manager]
        LOG[Protected audit and observability]
    end
    subgraph COL[Evidence collection plane]
        EC[Scoped connectors and ingestion]
        DLP[Parser isolation and DLP]
    end
    subgraph TEST[Isolated security testing plane]
        JM[Job manager]
        Q[SQS authorized jobs]
        W[Isolated ECS or EC2 workers]
        TA[Approved tool adapters and scanners]
        RN[Result normalization and DLP]
    end
    CP --> GW
    AP --> GW
    AD --> GW
    ID --> GW
    GW --> BE
    BE <--> LG
    BE <--> EN
    LG <--> EN
    PACK --> PF
    PF --> RC
    PF --> DR
    EN <--> PF
    LG <--> KNOW
    MG --> ML
    GA -.-> LG
    GA -.-> EN
    AU -.-> EC
    AU --> JM
    EN --> EC
    EC --> DLP --> S3
    EN --> JM --> Q --> W --> TA --> RN --> S3
    BE --> DB
    KNOW --> DB
    EN --> S3
    CORE --> LOG
    COL --> LOG
    TEST --> LOG
    EC --> CA[Authorized customer APIs and documents]
    TA --> CT[Authorized customer test targets]
```

Guardrails apply at every trust boundary, not only the illustrated edges. The arrows denote logical dependencies, not permission to access arbitrary databases or networks.

## 4. Reusable product engines

| Engine | Responsibility |
|---|---|
| Customer Architecture Intelligence | Versioned components, relationships, trust boundaries, payment data flows and editable diagrams |
| Compliance Intelligence | Discovery, scope, applicability and standard-specific assessment planning |
| Assessment Coverage | Enumerate all requirements and testing procedures; detect omissions and unresolved approvals |
| Payment Security Technical Intelligence | Reusable technical analyzers for payment, crypto, HSM, mobile, attestation, API, tokenization, cloud, network, SDLC and monitoring |
| Evidence Planning and Collection | Evidence requirements, manual uploads, connectors and draft document preparation |
| Security Test Planning | Required tests, methodology, existing coverage, tool selection and qualifications |
| Security Test Execution | Authorization, jobs, isolated workers, adapters and normalized results |
| Evidence Validation | Relevance, sufficiency, freshness, technical checks and contradictions |
| Evidence Trust and Provenance | Source, hash, timestamps, transformations, chain of custody and trust characteristics |
| Independent Assessment Verification | Deterministic verification, independent AI review and qualified escalation |
| Compliance Reporting | Traceable readiness reports, findings, remediation and authorized formal report preparation |
| Continuous Compliance | Drift, expiry, events and targeted reassessment |
| Commercial SaaS Management | Tenant provisioning, subscriptions, entitlements, metering, partners and billing |

The AI Security Guardrail Engine and Compliance Guardrail Engine are additional cross-cutting enforcement capabilities, not included in the count of 13 domain engines.

## 5. Initial deployment units

| Unit | Deployment and boundary |
|---|---|
| Web portal | React/TypeScript; customer, assessor/lab and administration roles |
| Core SaaS backend | Spring Boot on EKS; domain modules, rules, authorization, reporting and commercial state |
| AI orchestration service | Python/LangGraph on EKS; scoped tools, RAG and model gateway |
| Evidence collection service | Isolated ingestion and scoped connectors; no arbitrary LLM access |
| Security testing service | Planning catalogue, authorization, job manager, adapters and results |
| Security testing workers | Short-lived ECS/Fargate or EC2 as appropriate; tenant/job network and credential isolation |

Logical modules do not automatically become separately deployed services. Validate API Gateway type, WAF association, private integration, ingress and workload identity during HLD. Keep testing networks separate from shared application networks.

## 6. LangGraph runtime agents and workflow

The 15 logical agents are Customer Discovery, Architecture Intelligence, Scope Determination, Requirement Applicability, Evidence Planning, Security Test Planning, Evidence Collection, Evidence Document Preparation, Evidence Validation, Cross-Evidence Validation, Assessment Verification, Gap Analysis, Remediation, Compliance Reporting and Continuous Compliance.

```mermaid
flowchart TD
    A[Onboard and select standards] --> B[Discovery chat, documents and integrations]
    B --> C[Architecture and environment profile]
    C --> D{Customer confirms facts?}
    D -->|No| B
    D -->|Yes| E[Scope determination]
    E --> F{Scope approved?}
    F -->|No| B
    F -->|Yes| G[Requirement applicability and review]
    G --> H[Evidence and security test planning]
    H --> I[Evaluate existing evidence and collect missing evidence]
    I --> J{Additional tests needed?}
    J -->|Yes| K{Independent authorization?}
    K -->|Yes| L[Execute approved tests]
    K -->|No| M[Record blocked tests]
    J -->|No| N[Evidence validation]
    L --> N
    M --> N
    N --> O[Cross-evidence validation]
    O --> P{Scope or applicability changed?}
    P -->|Yes| E
    P -->|No| R[Independent verification and coverage]
    R --> S[Gap analysis and draft report]
    S --> T[Remediation and qualified review]
    T -->|More evidence or retesting| I
    T -->|Approved readiness report| U[Versioned report]
    U --> V[Continuous monitoring]
    V -->|Material change| B
```

Use durable tenant-scoped checkpoints, asynchronous jobs, idempotency, bounded retries and loops, cancellation, human interrupts and cost limits. PostgreSQL is authoritative for business decisions; checkpoints are execution state. Missing evidence or blocked tests must remain visible. Draft readiness reports may contain gaps; formal completion must obey applicable program requirements.

## 7. Compliance Standard Pack framework

```mermaid
flowchart TB
    A[Signed versioned pack manifest] --> B[Registry and compatibility validation]
    B --> C[Approved pack version]
    C --> D[Requirement catalogue and official testing procedures]
    C --> E[Discovery, scope and applicability rules]
    C --> F[Evidence and test definitions]
    C --> G[Validation rules and common control mappings]
    C --> H[Workflow, UI, approvals and report templates]
    C --> I[Regression and AI evaluation datasets]
    D --> J[Shared assessment runtime]
    E --> J
    F --> J
    G --> J
    H --> J
    I --> K[Release gates]
```

Each pack contains metadata, standard and pack versions, effective/transition dates, assessment types, source references, requirements and testing hierarchy, required customer facts, evidence definitions, tool mappings, deterministic rules, remediation, assessor/lab requirements, dependencies and licensing. Registry supports signing, approval, activation, entitlement, compatibility, migration, rollback and assessment-level version pinning. Prefer declarative schema-validated packs; executable extensions require trusted review and restricted access.

SDK interfaces: metadata, requirements, discovery, scope, applicability, evidence requirements and collectors, test planning, technical validation, rules, workflow/UI/report extensions, approvals, cross-standard mappings and migrations. Provide schemas, sample pack, validation CLI, compatibility tests and developer documentation. A simple new pack must not require core schema or workflow redesign.

| Pack | Indicative domain coverage |
|---|---|
| PCI DSS | CDE, connected/security-impacting systems, data protection, network, access, SDLC, scans, penetration tests, governance |
| PCI MPoC | COTS payment acceptance, SDK/app, A&M, device integrity, software protection, crypto, lab evaluation |
| PCI PIN | PIN processing architecture, HSM, key lifecycle, ceremonies, dual control, split knowledge |
| PCI Secure SLC | Security governance, design, coding, supply chain, CI/CD, release and maintenance |
| PCI Secure Software | Payment software attack surface, sensitive data, authentication, crypto, integrity and evaluation |

These are not normative requirement lists. Obtain authorized official standards, testing procedures, program guides, FAQs, templates and applicable versions before publishing packs. PCI DSS v4.0.1 is the planning baseline only. Future packs include P2PE, KMO, PTS, Card Production, ISO 27001, SOC 2, RBI, SAMA and other standards; functional payment certification is a separate methodology extension.

## 8. Knowledge, rules and model architecture

```mermaid
flowchart LR
    A[Approved standards] --> B[Versioned authoritative catalogue]
    A --> C[Standards RAG]
    D[Customer evidence] --> E[Secure parsing and DLP]
    E --> F[Tenant-isolated evidence RAG]
    G[Approved testing methodologies] --> H[Testing knowledge and tool capabilities]
    B --> I[Deterministic coverage and rules]
    C --> J[LangGraph]
    F --> J
    H --> J
    J --> K[Model gateway and egress policy]
    K --> L[Approved LLM]
    L --> M[Schema and citation validation]
    I --> M
    M --> N[Compliance guardrails and human review]
```

Evaluate Docling, LlamaIndex, BGE-M3, hybrid retrieval, Drools, Pydantic, OPA and Presidio. Maintain separate authoritative standards, testing methodologies, tool capabilities, tenant evidence and expert examples. RAG is contextual retrieval, not exhaustive requirement enumeration. Each rule records standard/version, requirement/test reference, conditions, inputs, logic, evidence, approval and regression cases. Never publish AI-generated normative rules without expert review. Model gateway enforces provider/region policy, minimal egress, version tracking, structured outputs, approved fallback, timeouts and cost limits. Bedrock private connectivity is not proof of inference inside the SaaS VPC. Embeddings are not presumed anonymous.

## 9. Evidence collection and provenance

```mermaid
flowchart LR
    A[Manual uploads and interviews] --> D[Quarantine and secure parsing]
    B[AWS read-only STS collectors] --> E[Structured normalization]
    C[Git, Jenkins and scanner APIs] --> E
    D --> F[DLP and classification]
    E --> F
    F --> G[Protected evidence repository]
    G --> H[Evidence metadata and provenance]
    G --> I[Tenant evidence index]
    H --> J[Validation and requirement mapping]
    I --> J
```

Support PDF, Office, CSV, JSON, XML, images, diagrams, observations and reports. AWS collectors cover API Gateway, IAM, VPC, SG/NACL, EC2/ECS/EKS, RDS, S3, KMS/CloudHSM metadata, CloudTrail, CloudWatch, WAF, Config, Security Hub, Inspector, GuardDuty, load balancers and Route 53. Use least-privilege STS roles, unique external IDs where appropriate, read-only access and no secret values. GitHub/GitLab/Bitbucket, Jenkins, Sonar, SAST/DAST/SCA/SBOM and artifact APIs; future SharePoint, Confluence, Jira, Drive and ServiceNow. Full source ingestion disabled by default.

Provider interfaces support capability discovery, authorization, collection, retrieval, validation, status and normalization. Preserve source, resource, collector/version, timestamps, hash, scope, product/environment version, redaction and approval history. Hashes establish integrity, not authenticity. Separate verified facts, declarations, inferences, conflicts and unknowns. Generated documents are drafts, not historical evidence. Evidence reuse requires independent scope, freshness, methodology, coverage and qualification checks per standard.

## 10. Security testing architecture

```mermaid
flowchart TB
    subgraph CP[Control plane]
        P[Security test planning agent] --> T[Typed test plan]
        T --> A[Independent authorization service]
        A --> J[Job manager]
    end
    J --> Q[SQS approved job]
    subgraph DP[Isolated execution plane]
        Q --> W[Worker manager and isolated worker]
        W --> V[Revalidate authorization and target]
        V --> S[Approved adapter or dedicated scanner API]
        S --> R[Normalize results and DLP]
    end
    S --> PUB[Authorized public targets]
    S --> AWS[Private customer AWS via approved connectivity]
    S --> DC[Customer data center via approved VPN]
    R --> E[Encrypted evidence]
    E --> F[Evidence validation and coverage]
```

Test catalogue defines requirement, objective, methodology, target, network perspective, frequency, credentials, coverage, qualifications, safety and approval. Tool registry tracks capabilities, versions, limitations and licensing. Adapter contract: discover capabilities, validate target/profile, submit approved job, status, results, cancel, normalize and evidence. Candidate tools: ZAP, Burp DAST, Nmap, Nessus, Greenbone, MobSF, Semgrep, Checkmarx, Veracode, Trivy, OSV-Scanner, Syft, Prowler, Steampipe, Checkov, Gitleaks, testssl.sh, JADX and Ghidra; specialist crypto/HSM/payment harnesses. Verify SaaS and commercial licensing before enabling.

Written authority, verified ownership, target allowlists, windows, rate/concurrency limits, non-destructive defaults, human approval for intrusive tests, kill switch, audit and credential expiry are mandatory. Enforce redirect/DNS/egress restrictions, metadata protection, tenant routing and overlapping CIDR handling. No arbitrary shell or LLM-generated scanner commands. Workers cannot access shared core databases or unrelated networks. Private connectivity via approved VPN, peering or Transit Gateway as appropriate; IAM access alone is not network connectivity. Optional temporary customer workers are future extensions. Scans do not replace qualified penetration testing, ASV or recognized laboratory evaluation. Block tests if required access or perspective is unavailable.

## 11. Security, privacy and guardrails

```mermaid
flowchart TD
    A[Untrusted chat, documents and tool outputs] --> B[Input validation, parser isolation and DLP]
    B --> C[Tenant-scoped retrieval and orchestration]
    C --> D[Approved model gateway]
    D --> E[Structured output and citation checks]
    E --> F[Deterministic rules and compliance guardrails]
    F --> G{Tool required?}
    G -->|Yes| H[Independent authorization]
    H --> I[Scoped collector or testing service]
    I --> B
    G -->|No| J[Human review when required]
    J --> K[Output DLP and report consistency]
    K --> L[Versioned findings and reports]
```

AI security guardrails: direct/indirect injection defense, untrusted content isolation, knowledge poisoning defense, schema validation, scoped tools, bounded execution, output DLP and protected audit. Compliance guardrails: scope exclusions, applicability, coverage, evidence sufficiency, test coverage, citations, version enforcement, approval and closure. Enforce independently in code and infrastructure; prompts alone are insufficient.

Tenant identity derives from authenticated context, never untrusted tool arguments. Enforce RBAC/ABAC, MFA/SSO, service identity, least privilege, segregation of duties and scoped assessor access across APIs, DB, vectors, objects, queues, checkpoints, caches, logs and workers. Evaluate PostgreSQL RLS as defense in depth. Encrypt transit and storage; support retention, export, deletion, backup and recovery. Reject or sanitize full PAN by default, SAD/CVV, PIN/PIN blocks, private/clear keys, passwords, tokens and production transaction payloads. Apply DLP before indexing/model egress and to scanner outputs and logs. Do not retain prohibited data in quarantine. Evaluate own PCI/TPSP scope; read-only access does not automatically exclude scope.

## 12. Proposed AWS physical topology

```mermaid
flowchart TB
    U[Users] --> G[API Gateway, WAF and OIDC]
    subgraph APP[Core application VPC]
        N[Private ingress] --> E[EKS application workloads]
        E --> R[RDS PostgreSQL and pgvector]
        E --> C[Evidence ingestion service]
    end
    G --> N
    E --> M[Bedrock via approved endpoint or egress]
    E --> S[Encrypted S3 and KMS]
    C --> S
    E --> Q[SQS job boundary]
    subgraph TV[Separate testing network boundary]
        Q --> W[Isolated ECS or EC2 workers]
        W --> P[Controlled public egress]
        W --> V[Tenant-specific private routing]
    end
    W --> S
    P --> T[Approved public targets]
    V --> X[Approved customer private targets]
    E --> O[CloudWatch and protected audit]
    W --> O
```

This is a candidate topology, not a finalized AWS design. Validate account/VPC isolation, private ingress compatibility, endpoint policies, S3 scoped upload paths, worker IAM, queue authorization, DNS, regional model availability, availability zones, DR and cost. No shared customer routing into the application VPC.

## 13. Domain data and API contracts

```mermaid
erDiagram
    TENANT ||--o{ PRODUCT : owns
    PRODUCT ||--o{ ENVIRONMENT : deploys
    ENVIRONMENT ||--o{ COMPONENT : contains
    ENVIRONMENT ||--o{ ASSESSMENT : assessed
    PACK_VERSION ||--o{ ASSESSMENT : pins
    PACK_VERSION ||--o{ REQUIREMENT : defines
    ASSESSMENT ||--o{ DECISION : records
    REQUIREMENT ||--o{ DECISION : evaluated
    ASSESSMENT ||--o{ EVIDENCE_REQUEST : needs
    EVIDENCE_REQUEST ||--o{ EVIDENCE_MAPPING : maps
    EVIDENCE_RECORD ||--o{ EVIDENCE_MAPPING : supports
    ASSESSMENT ||--o{ TEST_PLAN : schedules
    TEST_PLAN ||--o{ TEST_JOB : executes
    ASSESSMENT ||--o{ FINDING : produces
    FINDING ||--o{ REMEDIATION : tracks
    ASSESSMENT ||--o{ APPROVAL : receives
    ASSESSMENT ||--o{ REPORT : publishes
```

Extend with architecture versions, component relationships, data flows, customer facts, scope/applicability decisions, testing procedures, controls, evidence versions, authorization, test results, verification, knowledge/rule/model/prompt/workflow versions, audit, subscriptions and usage. Separate applicability, evidence, test, finding, remediation and approval states. Support satisfied, not satisfied, missing/insufficient/conflicting evidence, undetermined, blocked and specialist review; no official score claim.

Use versioned OpenAPI and typed internal tools. Representative contracts: get_customer_architecture, get_applicable_requirements, search_customer_documents, get_evidence, collect_configuration, get_code_findings, create_security_test_plan, request_test_approval, submit_security_test, get_security_test_status, get_security_test_results, cancel_security_test, validate_compliance_rule, save_draft_finding, generate_compliance_report. Define permissions, schemas, side effects, idempotency, errors and timeouts. MCP is optional transport, not authorization.

## 14. Reporting, collaboration and continuous compliance

Customer portal covers discovery, architecture, scope, applicability, evidence, tests, findings, remediation, coverage, dashboards and subscription. Assessor/lab portal supports scoped access, independent findings, comments, approvals, qualification and independence records, sign-off and authorized export. Admin portal covers tenants, packs, entitlements, billing, metering, partner management, quotas and health.

Primary deliverables: Scope Assessment Report, Requirement Applicability Matrix, Evidence Requirement Report, Security Test Requirement Report and Compliance & Gap Assessment Report. Also provide environment/architecture/data-flow, coverage, evidence validation, test execution, remediation, executive, multi-standard and continuous reports in applicable PDF/Word/Excel/JSON formats. Findings include requirement/version, test reference, component, evidence, rationale, status, impact, remediation, closure evidence and review. Distinguish draft, customer-reviewed, readiness and formally authorized deliverables.

```mermaid
flowchart LR
    A[Scheduled collectors and approved events] --> B[Change detection]
    B --> C[Component and requirement impact mapping]
    C --> D[Targeted reassessment]
    D --> E[Versioned findings and alerts]
    D --> F[Scope review when affected]
```

Monitor configuration drift, architecture changes, software versions, dependencies, evidence expiry, vulnerabilities, testing due dates and standards updates. Preserve historical decisions; no automatic customer remediation.

## 15. Implementation roadmap and quality gates

| Phase | Deliverable |
|---|---|
| 0 | Requirements, HLD/LLD, threat model, pack SDK, APIs, RTM, estimates and approval |
| 1 | Secure multi-tenant foundation, LangGraph, RAG, registry, rules and guardrails |
| 2 | PCI DSS reference pack and end-to-end readiness assessment |
| 3 | AWS, Git, Jenkins and scanner evidence collection and provenance |
| 4 | Authorized security testing, adapters and isolated execution |
| 5 | MPoC, Secure Software and Secure SLC packs |
| 6 | PIN pack |
| 7 | Multi-standard reuse and continuous compliance |
| 8 | Commercial hardening, pilots and independent validation |

Security is mandatory from phase 1. Define measurable availability, latency, capacity, RTO/RPO, cost and assessment accuracy targets before implementation. Jenkins gates: unit/integration/contract/E2E, SAST/DAST/SCA, SBOM, secrets, IaC/container scans, license checks, artifact integrity and independent review. AI evaluation uses expert-reviewed ground truth for scope, applicability, evidence, citations, testing, gaps, false compliance, contradictions, injection and tenant leakage. No pack release without approved normative sources/rules, regression tests and qualified review. Validate tenant isolation, worker authorization, recovery and evidence integrity independently.

## 16. Architecture deliverables and governance

Maintain version-controlled Mermaid diagrams for system context, logical/component/interface architecture, physical AWS topology, LangGraph workflows, pack framework/SDK, discovery/scope sequence, evidence sequence, testing sequence, validation/verification sequence, RAG, rules, guardrails, tenant isolation, testing network, AWS/data-center integrations, trust boundaries, continuous events, ERD, CI/CD, model gateway, assessor collaboration and commercial entitlements.

Maintain requirement traceability from every master requirement to module, API/workflow, data, security control, milestone, tests and acceptance criteria. Record architectural decisions, alternatives, cost, security/compliance impact and approval in ADRs. Use CLAUDE.md, scoped rules, skills, development subagents and hooks; do not confuse these with runtime agents. Maintain implementation status, blockers and test results in Git.

## 17. Open decisions and approval conditions

- Official standard versions, usage rights, testing procedures and qualified assessor/lab input remain dependencies.
- Validate scanner licenses, model terms, regional processing, data residency and SaaS PCI/TPSP scope.
- Finalize physical topology, deployment sizing, network isolation, connector access, retention and DR through threat modeling and prototypes.
- Establish expert-reviewed evaluation datasets and measurable release thresholds, especially false compliance.
- Render and validate Mermaid diagrams during architecture review; these diagrams are logical references, not verified deployment configurations.
- Obtain explicit approval of HLD/LLD, RTM, implementation priorities and release gates before production coding. Significant deviations require documented justification and approval.

**End of reference architecture.**
