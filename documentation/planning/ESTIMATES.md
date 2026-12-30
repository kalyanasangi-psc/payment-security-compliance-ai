# Effort, Infrastructure and LLM Cost Estimates

| Field | Value |
|---|---|
| Status | **DRAFT — assumption-based ranges for planning, not quotes or commitments.** Every figure must be re-checked against current price lists and the approved scope. |
| Version | 0.1 · 2026-11-30 |
| Sources | P16-S71 (estimates), NFRS §1 (capacity assumptions CAP-01…08), ROADMAP |
| Excluded | Taxes, enterprise discounts, Savings Plans, commercial tool licences (Burp, Nessus etc.), PCI SSC document licences, qualified-reviewer fees, legal fees, independent assessments |

## 1. Team assumption

| Role (from P13-S63 development roles, consolidated) | FTE |
|---|---|
| Principal / solution architect | 1 |
| Product manager / requirements analyst | 1 |
| Java backend engineers | 4 |
| Python / LangGraph AI engineers | 2 |
| RAG / data engineer | 1 |
| React frontend engineers | 2 |
| AWS / DevOps / SRE | 1.5 |
| Application + cloud security engineer | 1 |
| AI security / evaluation engineer | 1 |
| QA automation | 1.5 |
| Compliance pack developer | 1 |
| Technical writer | 0.5 |
| **Core team** | **≈ 17.5 FTE** |
| Qualified domain reviewers (QSA / QPA / SSA / MPoC lab expertise) — external, part-time | 0.5–1.5 per active pack |

Claude Code is used as the AI-assisted development environment; no productivity gain is assumed in these figures.

## 2. Effort by phase (person-months, core team)

| Phase | Duration (months) | Effort (person-months) |
|---|---|---|
| 1 Foundation | 5–7 | 80–120 |
| 2 PCI DSS reference | 5–7 | 75–115 (+ reviewer effort 4–8) |
| 3 Automated evidence | 3–4 | 25–40 (parallel subset) |
| 4a / 4b Testing | 5–7 | 35–55 |
| 5 MPoC / Secure Software / Secure SLC | 6–8 | 60–90 (+ reviewer effort 8–15) |
| 6 PCI PIN | 3–4 | 20–35 (+ reviewer effort 3–6) |
| 7 Multi-standard & continuous | 4–5 | 40–60 |
| 8 Commercial readiness | 3–5 | 40–65 |
| **Total to GA** | **22–30 calendar months** (with overlap) | **≈ 375–580 person-months** + reviewer effort |

Confidence is low before Phase 1 prototypes (CEL sufficiency, pipeline throughput, Bedrock behaviour); re-estimate at the Phase 1 exit.

## 3. AWS infrastructure (indicative monthly, list prices, per environment)

Order-of-magnitude only; re-price with the AWS Pricing Calculator once the launch geography (B-03) is fixed.

| Component | Pilot (CAP Phase 2–4) | GA (CAP Phase 8) | Notes |
|---|---|---|---|
| EKS (control plane + node groups per unit) | $2,000–4,500 | $6,000–14,000 | Node group per unit (ADR-0021) |
| RDS PostgreSQL Multi-AZ (business + checkpoint) | $1,200–3,000 | $4,000–10,000 | Replicated backups in the DR region cost extra (storage and transfer; ADR-0024 rev 5) |
| Network Firewall (core + testing accounts) | $1,800–2,500 | $2,000–4,000 | Fixed per-AZ endpoint cost dominates (NFR-COST-02) |
| NAT, static IPs, VPC endpoints | $500–1,200 | $1,000–3,000 | |
| Fargate parser and testing tasks | $300–1,500 | $2,000–6,000 | Scales with documents and jobs |
| S3, replication, backups | $200–800 | $1,500–5,000 | CAP-07 evidence volume |
| KMS (multi-region tenant keys + requests) | $100–300 | $300–1,000 | ≈ 2 keys per tenant |
| CloudWatch, X-Ray, log archive | $500–2,000 | $2,000–6,000 | Sampling policy matters |
| Cognito, SES, Private CA, Secrets Manager, WAF | $300–1,000 | $1,000–3,000 | Private CA general-purpose mode (ADR-0018 amendment 2), pricing to verify |
| **Production cell total** | **≈ $7k–17k / month** | **≈ $20k–52k / month** | |
| Non-production (dev + staging) | ≈ 50–70% of pilot production | ≈ 40–60% of GA production | Single-AZ testing network in non-prod |
| Shared (CI, ECR, pack signing, log archive) | $1k–3k / month | $2k–5k / month | |

Per-tenant private connectivity (Phase 4b: VPN endpoints, per-tenant VPCs) is priced per tenant as a separate offering.

## 4. LLM usage cost

### 4.1 Prices used

Anthropic first-party list prices per million tokens (cached 2026-11-03). **Claude on Amazon Bedrock is billed by AWS with its own price list; verify Bedrock prices for the launch region before use.**

| Model | Input | Output | Cache read |
|---|---|---|---|
| Claude Opus 5.5 | $4.00 | $20.00 | $0.20 |
| Claude Sonnet 5.5 | $2.00 | $10.00 | $0.10 |

Batch processing is billed at 50% where the Batch API is available on the platform (verify for Bedrock); it suits non-interactive steps such as overnight revalidation.

### 4.2 Token model per assessment pass (assumptions)

| Activity | Count | Input tokens each | Output tokens each |
|---|---|---|---|
| Discovery and architecture | 1 | 600k | 60k |
| Scoping | 1 | 150k | 20k |
| Applicability | per requirement | 6k | 0.8k |
| Evidence and test planning | per requirement | 4k | 0.6k |
| Evidence validation | per requirement | 15k | 1.5k |
| Cross-evidence | 1 | 300k | 30k |
| Verification (critical / high-risk, 20% of requirements) | per item | 10k | 1k |
| Gap and remediation (30% of requirements) | per item | 5k | 1k |
| Reporting | 1 | 250k | 60k |
| Chat Q&A | 100 | 8k | 0.8k |

### 4.3 Results (one pass, computed from the model above)

| Requirements in scope | Tokens (in / out) | Opus 5.5, no caching | Opus 5.5, 60% cache reads | Sonnet 5.5, no caching | Sonnet 5.5, 60% cache reads |
|---|---|---|---|---|---|
| 300 | 10.7M / 1.27M | ≈ $68 | ≈ $44 | ≈ $34 | ≈ $22 |
| 1,000 | 30.6M / 3.65M | ≈ $195 | ≈ $126 | ≈ $98 | ≈ $63 |

**Planning range per assessment cycle:** adaptive thinking adds billed output tokens (assume up to ×2 output) and reassessment adds passes (assume up to 2 passes), giving roughly **$40–$540 per assessment cycle on Opus 5.5** and about half that on Sonnet 5.5. These are not measured values; NFR-AIQ-13 sets the real budget from Phase 2 measurements.

### 4.4 Cost controls in the design

Per-assessment token budgets and per-tenant cost limits (ADR-0004, ADR-0026); prompt caching of stable system prompts and catalogue context; deterministic rules before LLM calls; DLP-cleaned, task-scoped context (minimisation also reduces tokens); model choice per task is an evaluated decision, recorded in the model configuration, never a silent downgrade.

**Local product (M4).** At most $50 a month for all model calls of this machine (ADR-0004 amendment 2). Measured 2026-12-30 on 45 invented examples with one or two short documents each: about **$0.03** per requirement for the judgement alone and **$0.05** with the second opinion. Long or many documents cost more; how much is not measured.

## 5. Open estimate inputs

| Item | Needed from |
|---|---|
| Launch geography and Bedrock regional pricing | B-03 |
| ~~Aurora Global vs RDS~~ RDS (D-28) | HLD-O7, closed |
| Commercial tool licences (if platform-operated) | LICENSING_REGISTER, legal |
| PCI SSC licence cost | B-01 |
| Qualified reviewer rates | B-02 |
