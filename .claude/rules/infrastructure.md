---
paths:
  - "infrastructure/**"
  - "ci-cd/**"
---

- Least-privilege IAM; tag everything; no wildcard principals.
- No route between testing accounts and core; testing SGs created and verified before RunTask.
- VPC CNI in POD_SECURITY_GROUP_ENFORCING_MODE=standard.
- SCPs: key-destruction guard, log-deletion guard, Bedrock invocation logging off.
