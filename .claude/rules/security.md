---
paths:
  - "**"
---

- Tenant from authenticated context only; 404 outside scope.
- Never store PAN, SAD, PINs, PIN blocks, keys, passwords or tokens; DLP before persistence.
- Runtime agents never get unrestricted shell, SQL, filesystem or cloud access.
- Security-sensitive changes require the security-reviewer subagent.
