# Development Subagents, Rules, Skills and Hooks (specification)

| Field | Value |
|---|---|
| Status | **APPROVED (Checkpoint B, 2026-11-30) and created:** 10 agents in `.claude/agents/`, 7 rules in `.claude/rules/`, 6 skills in `.claude/skills/`, permission denies in `.claude/settings.json`. Increment 1.1 activated the git pre-commit hook (`.githooks/pre-commit`: Gitleaks + licensed-path block) and the Claude PostToolUse hook (Mermaid render on architecture edits). The pack-validate hook follows `psc-pack` in increment 1.4. |
| Version | 0.1 · 2026-11-30 |
| Sources | P13-S63 (22 development roles), CLAUDE.md §8, TEST_STRATEGY |
| Note | These are **development** helpers for Claude Code. They are not the platform's runtime agents (P05-S25), which run in LangGraph. |

## 1. Role consolidation

The 22 logical development roles of P13-S63 are responsibilities, not headcount (P13-S63). They map to 10 subagents:

| Subagent | Covers P13-S63 roles | Scope (directories) | Must not |
|---|---|---|---|
| `architect` | Principal Architect, Product Requirements Analyst | `documentation/` | Approve its own ADRs; change requirements baseline |
| `backend-java` | Java Backend Developer, Database Architect | `backend/`, `database/`, `api-contracts/` | Write status directly bypassing the transition service; add tenant parameters to APIs |
| `frontend-react` | React Frontend Developer | `frontend/` | Put authorization logic in the client |
| `langgraph-ai` | LangGraph AI Engineer, RAG Engineer | `ai-orchestrator/`, `llm-gateway/` | Give the AI service DB credentials; persist tokens or content in checkpoints |
| `pack-developer` | Compliance Pack Framework Developer; PCI DSS / MPoC / PIN / Secure SLC / Secure Software Pack Developers | `compliance-pack-sdk/`, `compliance-packs/` | Author pack content whose source is BLOCKED; invent normative text; publish without approvals |
| `evidence-collection` | Evidence Collection Engineer | `evidence-collection/` | Retrieve secret values; bypass the egress proxy; parse outside the sandbox |
| `security-testing` | Security Testing Integration Engineer | `security-test-execution/`, `security-tool-adapters/`, `infrastructure/security-workers/` | Add free-form command execution; create network paths to the core account |
| `security-reviewer` | Application Security Architect, AI Security Engineer, Independent Code Reviewer | Read-only across the repository | Edit code (review only); approve its own findings' fixes |
| `devops-infra` | AWS and DevOps Engineer | `infrastructure/`, `ci-cd/` | Weaken gates; widen IAM beyond least privilege; deploy to production |
| `qa-eval` | QA Automation Engineer, AI Evaluation Engineer, Technical Documentation Engineer | `tests/`, `evaluation-datasets/`, `documentation/` (test sections) | Weaken tests to pass builds; use real customer data |

## 2. Scoped rules (`.claude/rules/`)

| Rule file | Applies to | Key content |
|---|---|---|
| `java.md` | `backend/**` | Java 21 / Spring Boot 3 conventions; module boundaries; transition service for all status writes; problem+json; idempotency |
| `python-langgraph.md` | `ai-orchestrator/**`, `evidence-collection/**` | Graph structure; propose-only tools; no tokens in state; DLP before model calls |
| `react.md` | `frontend/**` | TypeScript strict; WCAG 2.2 AA; no secrets; labels for readiness outputs |
| `compliance-packs.md` | `compliance-packs/**`, `compliance-pack-sdk/**` | Source-register check; licensing mode; schema validation; two approvers |
| `testing.md` | `tests/**`, `evaluation-datasets/**` | Synthetic data only; never weaken tests; report commands and results |
| `infrastructure.md` | `infrastructure/**`, `ci-cd/**` | Least privilege; no shared routing to testing; signing; tagging |
| `security.md` | everywhere | Tenant from tokens; no prohibited data; no unrestricted shell/SQL/filesystem/cloud for runtime agents |

## 3. Skills (`.claude/skills/`)

| Skill | Purpose |
|---|---|
| `adr` | Create an ADR with the §72 deviation fields and update the ADR index |
| `pack-validate` | Run `psc-pack validate / lint / test` and report results |
| `rtm-update` | Regenerate the RTM with `tools/requirements/build_rtm.py` and check coverage |
| `diagram-check` | Render all Mermaid diagrams and report failures |
| `security-review` | Run the security-reviewer subagent against a diff with the threat-model checklist |
| `status-update` | Update `IMPLEMENTATION_STATUS.md` with completed work, tests, blockers |

## 4. Settings and hooks (`.claude/settings.json`)

| Control | Purpose |
|---|---|
| Deny reads of `knowledge-base/authoritative/**` except through approved tooling | Protect licensed documents (B-01) |
| Deny writes to `documentation/requirements/MASTER_PRODUCT_REQUIREMENTS_*.md` | Baseline changes only through approved decisions |
| Pre-commit hook: Gitleaks + check no files under `knowledge-base/authoritative/` are staged | Secrets and licensed content never committed |
| Post-edit hook on `compliance-packs/**`: run `psc-pack validate` | Schema errors caught early |
| Post-edit hook on `documentation/architecture/**/*.md`: Mermaid render check | Diagram validity |
| Require `security-reviewer` on changes under identity, tenancy, guardrails, testing, keys | Independent review (CLAUDE.md §8) |

These controls support but do not replace enforcement in CI/CD and the application (CLAUDE.md §10).
