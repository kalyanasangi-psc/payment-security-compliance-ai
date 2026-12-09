---
name: security-review
description: Run an independent security review of a change.
---

1. Collect the diff.
2. Invoke the security-reviewer subagent with the diff, SECURITY_ARCHITECTURE.md and THREAT_MODEL.md.
3. Verify each finding against the code before reporting; record in documentation/review/.
