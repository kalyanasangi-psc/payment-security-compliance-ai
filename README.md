# Payment Security & Compliance AI Platform

Multi-tenant SaaS for payment security assessment readiness (PCI DSS, MPoC, PIN, Secure SLC, Secure Software). Readiness support only — not a certification. Project rules: [CLAUDE.md](CLAUDE.md). Design: [documentation/](documentation/).

## Layout (HLD §5)

| Path | Unit | Stack |
|---|---|---|
| `backend/` | Core SaaS backend (modular monolith) | Java 25, Spring Boot 4.2, Gradle |
| `ai-orchestrator/` | AI orchestration (LangGraph) | Python 3.13, uv |
| `evidence-collection/` | Evidence pipeline, DLP, collectors | Python 3.13, uv |
| `frontend/` | Web portal | React 19, TypeScript, Vite |
| `ci-cd/` | Gate configuration and scripts | Gitleaks, Semgrep, Trivy, licence gate |
| `tools/` | Requirements, docs and licence tooling | Python, Node |

## Setup (macOS, Apple Silicon)

```bash
brew install node@26 uv gitleaks semgrep trivy syft colima docker gradle
brew install --cask temurin@25
make bootstrap
make ci
```

`make ci` runs lint, tests, secret scan, SAST, SCA/config scan, licence gate, SBOM generation and the Mermaid render check. The `Jenkinsfile` runs the same targets. Synthetic data only (CLAUDE.md §6).
