# ADR-0027 — Platform PCI/TPSP scope and gates before real customer data

| Status | Proposed · 2026-11-30 (resolves AR-29) |
|---|---|
| Sources | P09-S49, P09-S53, P15-S69, R-01, CLAUDE.md §10 |

**Decision.**
1. Release gates covering tenant isolation, evidence confidentiality, authentication/authorization, DLP, injection resistance and (for testing) authorization and worker isolation apply **before any release that processes real customer data**, including pilots — not only before GA.
2. A formal **PCI DSS / TPSP scope assessment of the platform** is completed before the first pilot. Collectors and testing services are treated as potentially **security-impacting** to customer CDEs until the assessment concludes otherwise.
3. A **customer responsibility matrix** (which controls the platform performs for customers and which remain the customer's) is a Step 7 deliverable and is published to customers.
4. Platform security-log retention follows ADR-0013 (12 months, 3 months searchable; confirm against the licensed standard).
5. Accessing real customer environments or evidence requires explicit approval (CLAUDE.md §10) and is recorded per pilot.
**Requirement impact.** NFR-SEC-01, NFR-SEC-09, NFR-SEC-12; Step 7 release gates.
