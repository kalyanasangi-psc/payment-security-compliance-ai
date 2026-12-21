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

## Running Core locally (increment 1.2)

Synthetic data and local-only credentials only.

```bash
colima start && docker compose up -d
```

```bash
cd backend && PSC_DB_URL=jdbc:postgresql://127.0.0.1:5432/psc PSC_DB_APP_PASSWORD=psc_app_local_only PSC_DB_OWNER_PASSWORD=psc_owner_local_only PSC_DB_EVENTS_PASSWORD=psc_events_local_only PSC_OIDC_CLIENT_ID=psc-core-local PSC_OIDC_CLIENT_SECRET=local-only PSC_OIDC_ISSUER_URI=http://localhost:8090/local PSC_CRYPTO_MODE=local-dev PSC_IDENTITY_IDP_RESOLUTION=issuer-claim ./gradlew bootRun
```

Tenants, identity providers and invitations are inserted as fixtures until the admin APIs exist (see `backend/src/test/java/com/psc/core/support/Fixtures.java`). The mock IdP login page accepts any subject; put `{"idp":"<idp_key>","email":"…","email_verified":true}` in the claims box. The session cookie is `Secure`, so browsers send it only over HTTPS or to `localhost`.
