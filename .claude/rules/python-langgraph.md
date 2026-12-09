---
paths:
  - "ai-orchestrator/**"
  - "evidence-collection/**"
  - "llm-gateway/**"
---

- Tools only propose; no direct status writes.
- No tokens, evidence or user text in LangGraph configurable, state, metadata or checkpoints.
- DLP before any model call; evidence never in the system role.
- Python run with -I for any script that reads untrusted files.
