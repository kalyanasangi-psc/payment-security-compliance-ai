# ADR-0016 — One React application with role-scoped areas

| Status | Proposed · 2026-11-30 |
|---|---|
| Sources | P03-S11, P10-S54…S56, U-07, M-02 |

**Decision.** React + TypeScript + Vite single-page application with three role-scoped areas (Customer, Assessor/Lab, Administration). The Administration area is served on a separate hostname behind stricter WAF/IP rules. UI component library chosen for WCAG 2.2 AA support and a permissive licence (candidates to evaluate: MUI core, Mantine, Ant Design; avoid paid tiers unless approved). Diagrams rendered from the architecture model (Mermaid/ELK).
**Alternatives.** Three separate apps (more code and release overhead).
**Security.** No authorization in the frontend beyond UX; all checks server-side. CSP, no inline scripts.
**Compliance.** Report labels and readiness disclaimers rendered consistently.
**Cost.** One codebase.
**Requirement impact.** NFR-UX-01, FR-ADM-01.
**Note 2026-12-28 (approved with the plan for the local start).** The first screens use native HTML elements and one style sheet, without a component library; the choice is made when tables and review screens need more. Page addresses: `react-router` (MIT). Types come from `openapi-core.yaml` through `openapi-typescript` (MIT, development only, in `tools/api-types` because it needs an older TypeScript); `make lint` fails when they are out of date. Accessibility checks: `axe-core` (MPL-2.0, tests only).
**Consequences.** Code-splitting so assessor/admin code is not loaded for customer users.
