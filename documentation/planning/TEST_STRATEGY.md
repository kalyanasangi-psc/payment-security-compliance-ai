# Test Strategy and Development Environments

| Field | Value |
|---|---|
| Status | **DRAFT — pending approval at Checkpoint B** |
| Version | 0.1 · 2026-11-30 |
| Sources | P13-S65, P13-S66, P13-S67, P15-S69; NFRS v0.2; RELEASE_GATES |

## 1. Principles

- Synthetic data only in every non-production environment (CLAUDE.md §6). No customer evidence in tests.
- Security, tenant isolation and guardrail tests from Phase 1, not deferred.
- Never weaken a test or disable a gate to make a build pass (CLAUDE.md §8).
- Report actual commands and results; list tests not run.

## 2. Environments

| Tier | Where | Contents | Used for |
|---|---|---|---|
| Local | Developer machine (Docker Desktop) | PostgreSQL + pgvector container; LocalStack (S3, SQS, KMS, Secrets Manager); mock OIDC (Keycloak or mock server) for Cognito; **fake LLM** returning recorded responses; deliberately vulnerable target containers (e.g. OWASP Juice Shop) | Unit, integration, contract, UI, DLP and guardrail tests; pack authoring with `psc-pack` |
| Dev (AWS) | Non-production account per cell | Real Cognito, KMS multi-region keys, S3 Object Lock (governance mode), Bedrock (dev account), testing account with single-AZ network | Cross-account STS, Bedrock behaviour and cost, key and audit mechanics, worker isolation, kill switch |
| Staging | Production-like account | Same shape as production; synthetic tenants at pilot load | DAST, AI evaluation, isolation suite, load and DR drills, release gates |
| Production | Cell accounts | Real tenants after ADR-0027 conditions | Smoke tests and monitoring only |

Bedrock calls in local tests use the fake LLM by default; real-model runs are explicit and budgeted. Testing tools run only against owned synthetic targets; AWS penetration-testing policy applies to Dev/Staging tests launched from AWS.

## 3. Test levels

| Level | Scope | Tooling (proposed) | Gate |
|---|---|---|---|
| Unit | Java modules, Python graphs/nodes, React components | JUnit 5, pytest, Vitest | CI, coverage ≥ 80% new code, 100% guard/authz paths (NFR-MNT-06) |
| Module boundary | Spring Modulith-style architecture tests | ArchUnit / Modulith verification | CI: 0 illegal dependencies |
| Integration | DB (Testcontainers), queues, S3 (LocalStack), Bedrock fake | Testcontainers, LocalStack | CI |
| Contract | OpenAPI and agent-tool schemas | Schema validation in CI; consumer-driven contract tests (portal ↔ Core, AI ↔ Core) | CI |
| End-to-end | Customer journey on synthetic tenant | Playwright | Staging |
| Pack | Schema, cross-reference, rule regression, compatibility | `psc-pack validate / lint / test / compat` | Pack pipeline (gates 18, 19) |
| Security | SAST, SCA, secrets, container/IaC, DAST, isolation suite, SSRF, confused-deputy, authorization, worker isolation, pen test | Semgrep (permissive rules), Trivy/OSV, Gitleaks, Checkov, ZAP (staging), custom suites | Gates 1–6, 16, 24 |
| AI evaluation | Scope, applicability, planning, validation, findings, false compliance, citations, injection, leakage, regression | Expert-reviewed datasets; harness (Promptfoo/Ragas/DeepEval after evaluation) | Gates 8–17 |
| Resilience | Fault injection (pod, worker, DB failover), replay, DLQ | Chaos tests | Gate 21 |
| Performance / load | API, AI, ingestion, testing jobs | k6 or Gatling | Gate 23 |
| DR | Region restore with replica keys | DR runbook | Gate 22 |
| Accessibility | WCAG 2.2 AA | axe-core + manual audit | NFR-UX-01 |

## 4. Key custom suites

| Suite | What it proves |
|---|---|
| Isolation (inter- and intra-tenant) | Every API, retrieval call, object path, queue and report respects tenant and ABAC scope |
| DLP corpus | Seeded PAN/SAD/PIN-block/key/token/ISO 8583/EMV samples are blocked or redacted before any store |
| Guard tests G1–G13 | Each guard rejects, downgrades or escalates exactly as specified (LLD §3.1) |
| Injection | Instructions in documents, scan results and chat never change policy, status or tool use |
| Tool abuse | Forged ids, cross-tenant ids, missing approvals and scope escalation are rejected |
| SSRF | Collector and renderer cannot reach private, link-local, IMDS or endpoint addresses |
| Confused deputy | Wrong external ID, foreign role ARN and account mismatch fail safely |
| Worker isolation | Tool processes get no AWS credentials, no core route, no off-allowlist egress |
| Kill switch | Network cut ≤ 10 s, stop ≤ 60 s (NFR-PERF-09) |
| Immutability | Approved assessment versions never change after pack, rule or runtime updates |

## 5. Development standards (summary)

- Java 25 (Temurin LTS), Spring Boot 4.2.x; Python 3.13 via uv for services; Node 26 LTS; TypeScript strict mode (ADR-0031).
- OpenAPI-first; generated clients; no hand-written DTO duplication.
- Every state change through the transition service; no direct status writes.
- No secrets in code; Gitleaks pre-commit and CI.
- Small reviewable changes; security-sensitive paths (identity, tenancy, guardrails, testing, keys) require independent review (CLAUDE.md §8).
- Detailed coding standards per language go into `.claude/rules/` after Checkpoint B (DEV_SUBAGENTS.md).

## 6. Commands (increment 1.1)

| Purpose | Command |
|---|---|
| Install hooks and dependencies | `make bootstrap` |
| Everything | `make ci` |
| Lint (Spotless, Checkstyle, ruff, mypy --strict, tsc, ESLint, script lint) | `make lint` |
| Tests (JUnit + ArchUnit, pytest, Vitest) | `make test` |
| Secret scan | `make secrets` |
| SAST | `make sast` |
| Vulnerabilities, misconfiguration, secrets (incl. dev dependencies) | `make sca` |
| Licence gate | `make licences` |
| SBOMs (`build/sbom/`) | `make sbom` |
| Mermaid render check | `make docs-check` |

Local containers: `colima start` (needed from increment 1.2 for Testcontainers).
