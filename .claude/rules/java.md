---
paths:
  - "backend/**"
---

- Java 21, Spring Boot 3, module boundaries enforced by architecture tests.
- All status writes via the transition service; guards G1–G15 (LLD §3).
- Errors as RFC 9457 problem+json; idempotency keys on state-changing POSTs; If-Match on decisions.
- Tenant context only from the session/OBO token; `SET LOCAL app.tenant_id` inside transactions; FORCE RLS.
