---
name: pack-validate
description: Validate a compliance pack (schemas, cross-references, rule regression).
---

1. Validate every pack file against documentation/architecture/schemas (JSON Schema 2020-12).
2. Check cross-references per COMPLIANCE_PACK_SDK.md §4.
3. Run rule regression cases.
(Use `psc-pack validate/lint/test` once the CLI exists in Phase 1.)
