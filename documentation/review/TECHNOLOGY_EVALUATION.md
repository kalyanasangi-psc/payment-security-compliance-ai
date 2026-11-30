# Technology Stack Evaluation

| Field | Value |
|---|---|
| Status | **DRAFT — pending human review (Checkpoint A)** |
| Version | 0.1 · 2026-11-30 |
| Source requirements | §11 (P03-S11), §12, §29, §31, §51, §66; CLAUDE.md §3 |
| Scope | Validate the mandated stack, flag decisions that need an ADR, and propose defaults. Versions and region availability must be re-checked at HLD time. |

Legend: **Keep** = mandated and sound · **Decide** = ADR needed between options · **Simplify** = see REQUIREMENTS_REVIEW U-xx · **Verify** = depends on external confirmation.

## 1. Summary

| Layer | Mandated | Assessment | Proposed default | ADR |
|---|---|---|---|---|
| Frontend | React + TypeScript + enterprise UI library | Keep | React + TS + Vite. UI library chosen for accessibility (WCAG 2.2 AA) and licence (avoid paid tiers unless approved). | ADR-UI-01 |
| Backend | Java, Spring Boot, Spring Security, REST/OpenAPI | Keep | Java 21 LTS, Spring Boot 3.x, **modular monolith** (Spring Modulith-style module boundaries), OpenAPI-first | ADR-ARCH-01 |
| AI orchestration | Python + LangGraph, durable checkpoints, HITL | Keep | LangGraph OSS library with the PostgreSQL checkpointer in a **separate schema/DB with per-tenant key**, interrupts for approvals. LangGraph Platform not used. | ADR-AI-01 |
| LLM | Provider-independent gateway; Claude via Bedrock | Keep / Verify | In-house gateway module inside the AI service (not a separate service at first), Bedrock Converse API, region-pinned model IDs | ADR-AI-02 |
| RAG | LlamaIndex, Docling, BGE-M3, pgvector, hybrid | Simplify (U-03) / Decide | Docling parsing in a sandbox; pgvector + PostgreSQL FTS hybrid; embedding model decided by evaluation (self-hosted BGE-M3 vs Bedrock embeddings) | ADR-RAG-01, ADR-RAG-02 |
| Rules | Java rules engine; evaluate Drools, OPA, Pydantic | Decide (C-02) | See §4 | ADR-RULES-01 |
| DLP | Presidio + custom rules | Keep | Presidio + custom recognisers (Luhn/PAN, track data, PIN block, PEM/JWK keys, cloud keys) in the ingestion pipeline, *before persistence* | ADR-SEC-03 |
| Data | PostgreSQL/RDS, pgvector, S3+KMS | Keep / Decide | RDS PostgreSQL (or Aurora PostgreSQL; decide on cost/DR). Pool model with tenant_id + RLS. S3 prefix per tenant + per-tenant CMK. | ADR-DATA-01, ADR-SEC-01 |
| Identity | Cognito or approved OIDC; RBAC/ABAC | Keep / Decide | Cognito user pools with enterprise SAML/OIDC federation; app-level authorization in Spring (ABAC via policy module) | ADR-SEC-02 |
| Edge | API Gateway, WAF, NGINX Ingress | Simplify (U-06) | Decide API Gateway vs ALB + WAF. AWS Load Balancer Controller rather than NGINX if API Gateway is dropped. | ADR-NET-01 |
| Compute | EKS core; ECS/EC2 isolated workers | Keep | EKS for portal, backend and AI. **ECS Fargate in a separate AWS account** for testing workers; EC2 only where a tool needs it. | ADR-NET-02 |
| Messaging | SQS | Keep | SQS + DLQ; FIFO where ordering or dedup matters; transactional outbox in the Core backend | ADR-ARCH-02 |
| Secrets/keys | Secrets Manager, KMS | Keep | Per-tenant CMK; connector credentials are never stored long-term when STS is possible | — |
| Observability | CloudWatch, OpenTelemetry | Keep | OTel SDKs → ADOT collector → CloudWatch/X-Ray; scrubbing processor for sensitive attributes | ADR-OPS-01 |
| IaC | Terraform | Verify licence | Terraform (BUSL) vs OpenTofu (MPL-2.0); see LICENSING_REGISTER | ADR-OPS-02 |
| CI/CD | Jenkins | Keep | Jenkins with ephemeral agents on EKS; gates per §66; Sigstore/cosign or KMS signing for images and packs | ADR-OPS-03 |

## 2. Architecture shape (validates §9, §10)

The six deployment units are sound. Recommendations:

1. **Core SaaS Backend = modular monolith** holding tenancy, assessments, architecture model, pack registry, rules, coverage, evidence metadata, findings, reporting and commercial. A single transactional store makes the authoritative-state rule (§27) and coverage completeness much easier to guarantee.
2. **AI Orchestration Service** holds no authoritative state. It calls the Core backend through typed internal tools (§60) using a **workload identity + on-behalf-of tenant token** minted by the Core backend, never a tenant id from the model.
3. **Evidence Collection Service** includes a sandboxed parser pool (REQUIREMENTS_REVIEW C-07).
4. **Security Testing Service** (control plane) runs in the core account. **Workers** run in a separate AWS account/VPC per environment, with per-tenant task networking for private connectivity in Phase 4b.
5. A seventh unit is only justified for the **parser sandbox** if it cannot be isolated within Evidence Collection. Decide in the HLD.

## 3. Multi-tenancy model

| Option | Isolation | Cost / ops | Recommendation |
|---|---|---|---|
| Pool (shared tables, tenant_id, RLS) | Logical | Lowest | **Default** for standard tenants |
| Bridge (schema per tenant) | Stronger logical | Medium; migrations scale with tenants | Not proposed |
| Silo (DB/account per tenant) | Physical | Highest | Future "dedicated tenant deployment" (P03-S08-017) via the same IaC |

Pool + RLS + per-tenant KMS keys for S3 and sensitive columns + tenant-keyed vector filters + per-tenant workers is the proposed baseline. Isolation tests are a release gate (§69 #1).

## 4. Rules engine options (C-02)

| Option | Pros | Cons |
|---|---|---|
| Drools (DRL/DMN) | Mature, Java-native, DMN decision tables readable by experts | Heavy; DRL learning curve; pack-authored DRL is effectively code (conflicts with "declarative packs", §7.3) |
| Declarative expression rules (CEL or JSON-logic) evaluated in Java | Data-only rules fit signed declarative packs; sandboxed; easy to unit-test from pack fixtures | Less expressive. Complex logic needs approved extension functions. |
| OPA/Rego | Excellent for authorization policy | A second language for compliance experts; Go runtime/sidecar |

**Proposal:** normative pack rules use a **sandboxed declarative expression language (CEL) plus decision tables**, evaluated by a Java rules module. Use OPA only if a policy-as-code need for authorization emerges, otherwise Spring authorization. Drools stays the fallback if CEL proves insufficient in the PCI DSS pilot. Validate on 20–30 sample rules once licensed sources exist.

## 5. LLM gateway and model use

- Bedrock Converse API with tool use and structured output. Model IDs pinned per release, and evaluated before promotion (§12, §67).
- Before enabling a region, verify which Claude models are available in it and whether cross-region inference profiles are used (data leaves region). A tenant residency policy may forbid cross-region inference.
- Per-assessment token budget and per-tenant cost limit live in the gateway (§27).
- Verification (§22) uses a separate prompt or graph and may use a different model tier on the same provider (REQUIREMENTS_REVIEW A-04).

## 6. Items to verify before HLD sign-off

1. Bedrock model availability and data-handling terms in the chosen launch region(s).
2. Aurora vs RDS PostgreSQL: pgvector version, cost, cross-region DR.
3. API Gateway private integration with EKS versus ALB-only design (U-06).
4. Fargate suitability for each candidate tool (raw sockets for Nmap SYN scans are not available on Fargate, so connect-scan only or EC2).
5. Terraform licence position.
6. Embedding model: self-hosted BGE-M3 (GPU cost, no egress) versus Bedrock-hosted embeddings (egress to provider).

## 7. ADR candidate → ADR number (added 2026-11-30, Step 4)

| Candidate | ADR | Candidate | ADR |
|---|---|---|---|
| ADR-ARCH-01 | ADR-0001 | ADR-SEC-03 | ADR-0010 |
| ADR-ARCH-02 | ADR-0002 | ADR-NET-01 | ADR-0011 |
| ADR-AI-01 | ADR-0003 | ADR-NET-02 | ADR-0012 |
| ADR-AI-02 | ADR-0004 | ADR-OPS-01 | ADR-0013 |
| ADR-RAG-01 | ADR-0005 | ADR-OPS-02 | ADR-0014 |
| ADR-RAG-02 | ADR-0006 | ADR-OPS-03 | ADR-0015 |
| ADR-RULES-01 | ADR-0007 | ADR-UI-01 | ADR-0016 |
| ADR-DATA-01, ADR-SEC-01 | ADR-0008 | — | ADR-0017…0020 (new at Step 4) |
| ADR-SEC-02 | ADR-0009 | | |
