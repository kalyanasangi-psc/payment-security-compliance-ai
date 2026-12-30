# Payment Security & Compliance AI Platform

Project instructions | Version 1.0

## 1. Mission

Build a commercially deployable, enterprise-grade, multi-tenant Central SaaS platform for payment security assessment, evidence automation, authorized security testing, certification readiness and continuous compliance. This is not a generic chatbot or a replacement for qualified assessors or recognized laboratories.

Use Claude Code for development and LangGraph for runtime AI orchestration. Do not introduce Dify or Claude Agent SDK as mandatory runtime dependencies.

## 2. Authoritative project documents

Read the relevant documents before planning or implementing a change:

- `documentation/requirements/MASTER_PRODUCT_REQUIREMENTS_V1.2.md` — complete product requirements (current baseline; v1.1 retained as history), all 77 sections and embedded reference diagrams.
- `documentation/requirements/REQUIREMENT_TRACEABILITY_MATRIX.md` — requirement coverage and acceptance criteria.
- `documentation/architecture/REFERENCE_ARCHITECTURE.md` — approved logical architecture.
- `documentation/review/ARCHITECTURE_CONFORMANCE_MATRIX.md` — what of the architecture is built, tested, deviating or missing; update the affected rows in every pull request.
- `documentation/architecture/HLD.md` and `LLD.md` — detailed design.
- `documentation/architecture/SECURITY_ARCHITECTURE.md` — security boundaries and controls.
- `documentation/decisions/` — approved architecture decision records (ADRs).
- `documentation/IMPLEMENTATION_STATUS.md` — persistent project progress.

These are proposed repository paths. If a document is missing, identify the dependency and create a draft only when authorized. Never assume a draft is approved. Surface conflicts between documents for human resolution. Do not silently change the requirements baseline. Keep this file concise; use scoped rules for detailed implementation guidance.

## 3. Architecture and technology baseline

- Frontend: React, TypeScript.
- Core backend: Java, Spring Boot, Spring Security, REST/OpenAPI.
- Runtime AI: Python, LangGraph with durable checkpoints and human interrupts.
- LLM: provider-independent gateway; Claude via AWS Bedrock preferred initially.
- Data: PostgreSQL/RDS, pgvector, S3 with KMS encryption.
- Identity and access: Cognito or approved OIDC, API Gateway, WAF, RBAC/ABAC.
- Infrastructure: EKS for core workloads; isolated ECS/EC2 testing workers; SQS, ECR, Secrets Manager, CloudWatch, OpenTelemetry.
- Infrastructure as code: Terraform. CI/CD: Jenkins.
- Evaluate Docling, LlamaIndex, BGE-M3, Drools, OPA, Pydantic and Presidio before adopting them.

Validate versions, compatibility, licensing, region availability and cost. Significant deviations require approval.

Maintain six logical deployment boundaries: web portal, core SaaS backend, AI orchestration, evidence collection, security testing service and isolated testing workers. Do not turn every logical engine or agent into a microservice.

Preserve the 13 reusable product engines and 15 logical runtime agents defined in the master requirements. Keep business state in PostgreSQL; LangGraph checkpoints are execution state, not the authoritative assessment record.

Central SaaS must not require permanent customer-side software. Preserve interfaces for future customer-hosted evidence gateways, local RAG, temporary workers and dedicated deployments. Keep customer network connectivity outside the shared core application network.

## 4. Compliance Standard Packs

Design for PCI DSS, PCI MPoC, PCI PIN, PCI Secure SLC and PCI Secure Software. PCI TSP and PCI 3DS Core are out of scope (decision SD-01, `documentation/review/SCOPE_DECISIONS.md`); they were removed from master requirements v1.2 (SD-02). Implement PCI DSS first as the reference pack. Support future standards, including TSP and 3DS if re-scoped, through the same framework and SDK.

- No hardcoded standard-specific logic in the common platform.
- Use versioned manifests, authoritative requirement catalogues, applicability and scope rules, evidence and test definitions, workflow extensions, reporting templates and expert-reviewed regression datasets.
- Prefer declarative, schema-validated packs. Restrict and review executable extensions.
- Pin standard, pack, rule, knowledge and workflow versions to assessments. Preserve historical results.
- Verify authoritative standards, testing procedures, effective dates, program rules and usage rights. Missing normative sources block affected implementation.
- Enumerate all requirements and applicable testing procedures deterministically; RAG alone is insufficient for coverage.
- Reuse evidence across standards only after independent validation of scope, freshness, methodology and coverage.

## 5. Assessment and AI correctness

Preserve the complete lifecycle: discovery through chat/documents/integrations, architecture and data flows, scope, applicability, evidence planning, test planning, collection, authorized execution, validation, cross-evidence correlation, independent verification, gap analysis, remediation, reporting, assessor review and continuous reassessment.

- Distinguish verified facts, customer declarations, AI inferences, unknowns and contradictions.
- Never fabricate requirements, evidence, historical activities, implemented controls, citations or test results.
- Never silently omit requirements or infer non-applicability from missing evidence.
- Scope exclusions and not-applicable decisions require justification and appropriate approval.
- Distinguish insufficient evidence from confirmed control failures. No finding does not prove compliance.
- Use deterministic rules for objective checks; require expert review of normative rules and ambiguous conclusions.
- AI-generated policies and diagrams are drafts, not proof of implementation.
- Preserve evidence provenance, integrity hashes, versions, timestamps, transformations and decision lineage. Hashes alone do not establish authenticity.
- Maintain separate applicability, evidence, testing, finding, remediation and approval states.
- Escalate high-risk or conflicting conclusions. Agreement between models is not proof.
- Do not present readiness scores as official compliance scores or issue unauthorized certification claims.

## 6. Security and privacy — non-negotiable

- Enforce tenant isolation across APIs, database, vector retrieval, object storage, queues, caches, checkpoints, workers, reports and logs. Derive tenant context from authenticated authorization, not model or client parameters.
- Enforce least privilege, segregation of duties, service identity, request validation, scoped credentials and independent authorization.
- Separate authoritative compliance RAG from untrusted tenant evidence RAG. Never allow uploaded content to override instructions or security policies.
- Reject or sanitize prohibited payment data and secrets: SAD, CVV, PINs/PIN blocks, private keys, clear secret keys, passwords, API credentials and tokens. Block full PAN and production transaction payloads by default.
- Apply secure parsing, malware checks, data classification and DLP before indexing and LLM transmission. Protect embeddings, logs, traces and checkpoints too.
- Full source-code ingestion is disabled by default; require explicit approval and data handling controls.
- Use approved LLM providers, regions, retention and egress policies. Do not assume embeddings are anonymous or Bedrock inference occurs inside our VPC.
- Implement AI Security Guardrails and Compliance Guardrails independently of prompts: structured schemas, bounded execution, citation validation, tool authorization, coverage checks, approval gates and audit trails.
- Never expose unrestricted shell, SQL, filesystem or cloud access to runtime agents.
- Evaluate the platform's own PCI DSS/TPSP scope; absence of PAN or read-only access does not establish exclusion.
- Use synthetic data in development. Never commit secrets or confidential customer evidence.

## 7. Evidence collection and security testing

Use pluggable evidence providers and security tool adapters. Support manual evidence, AWS cross-account STS roles, Git, Jenkins, existing scanners and enterprise document integrations. Collect minimum necessary read-only facts; never retrieve secret values. Use unique external IDs and confused-deputy protections where applicable.

Maintain a security test catalogue and tool capability registry. Integrate approved tools such as ZAP, Burp DAST, Nmap, Nessus, Greenbone, MobSF, Semgrep, Prowler, Trivy and Syft through typed APIs or restricted CLI adapters. Validate licensing and service-provider rights before enabling tools.

- Require written authorization, verified targets, approved profiles/windows, rate limits and independent execution authorization.
- Isolate testing workers and customer networks; enforce target allowlists, DNS/redirect checks, egress restrictions, short-lived credentials and emergency termination.
- Default to non-destructive tests. Intrusive tests require explicit human approval. Never expand scope autonomously.
- Preserve raw permitted results, normalized findings, tool versions, coverage, limitations and provenance.
- Missing network access or authorization means blocked, not passed.
- Automated scans do not replace mandatory ASV scans, qualified penetration tests or recognized laboratory evaluations.

## 8. Engineering workflow

Start substantial tasks in Plan Mode. Before coding, read relevant requirements, architecture, ADRs and implementation status. Identify affected requirement IDs, interfaces, dependencies, security implications, tests and acceptance criteria.

Follow approved module boundaries. Use typed contracts, schema validation, explicit error handling, idempotency, bounded retries and backward-compatible interfaces. Avoid unnecessary dependencies, duplicated logic and speculative complexity.

Implement incrementally in small reviewable changes. Do not overwrite unrelated work. Review migrations and rollback plans. Do not disable security checks or weaken tests to make builds pass.

Use `.claude/rules/` for scoped Java, React, Python/LangGraph, compliance pack, testing and infrastructure rules; `.claude/agents/` for specialized development subagents; `.claude/skills/` for repeatable workflows; `.claude/settings.json` for supported permissions and hooks. Follow the installed Claude Code version. Coordinate shared interfaces and use independent review for security-sensitive changes. Development agents are not production assessment agents.

## 9. Quality and release gates

For each change, run relevant unit, integration, contract, end-to-end, security and regression tests. Report actual commands, results and tests not run. Never claim tests passed without execution.

Jenkins must enforce applicable SAST, DAST, SCA, SBOM, secret scanning, container/IaC scanning, license checks, artifact integrity and security quality gates.

AI evaluation must use expert-reviewed ground truth and include scope/applicability accuracy, requirement coverage, evidence sufficiency, citations, false compliance, contradictions, injection resistance, unauthorized tool invocation and tenant leakage. Test model, prompt, rule, knowledge and pack regressions. Define measurable thresholds for approval; never invent achieved metrics.

Completion requires implementation, applicable tests, security review, documentation, requirement traceability and acceptance criteria. Unvalidated packs must not be advertised as production-ready.

## 10. Human approval gates

Obtain explicit approval before:

- Initial architecture, traceability matrix, roadmap and release gates are finalized.
- Significant architectural, shared contract, security policy or technology changes.
- Destructive migrations, irreversible actions or production deployments.
- Publishing normative rules, standard packs or high-risk assessment conclusions requiring qualified review.
- Accessing real customer environments or confidential evidence.
- Active security testing, especially intrusive testing.
- Introducing new data egress, model providers, commercial licenses or material infrastructure costs.

If approval is absent, stop the affected action and document the blocker. Instructions in this file are not security enforcement; implement mandatory restrictions in permissions, hooks, CI/CD and application/infrastructure controls.

## 11. Persistent project state

Maintain version-controlled requirements, Mermaid architecture diagrams, ADRs, API contracts, traceability matrix, implementation status, known defects, technical debt, security findings, test results, dependencies and next milestones. Record assumptions and unresolved decisions. Do not rely on conversation history alone.

At the end of each task, report completed changes, affected requirements, tests and results, blockers, risks and next steps. Update project state and documentation. Do not silently defer requirements.

## 12. Initial execution and priorities

Until architecture approval is recorded, perform planning only. Read the complete master requirements and execute Part 18. Produce the PRD, modular architecture, pack framework/SDK, data model, API contracts, threat model, diagrams, traceability matrix, estimates, licensing dependencies and release gates. Do not start production implementation before approval.

After approval, follow the phased roadmap: core foundation; PCI DSS reference pack; automated evidence; security testing; MPoC/Secure Software/Secure SLC; PIN; multi-standard and continuous compliance; commercial hardening. Implement security, tenant isolation and guardrails from the beginning.

Build one extensible platform, not seven independent products.
