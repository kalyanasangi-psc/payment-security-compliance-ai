---
paths:
  - "frontend/**"
---

- TypeScript strict; WCAG 2.2 AA.
- No tokens in browser storage; cookies are HttpOnly (BFF).
- AI/evidence text rendered as plain text or allowlisted markdown; no images or auto-fetched links; strict CSP and Trusted Types.
- Readiness outputs always carry their label; never 'certified' or 'PCI compliant'.
