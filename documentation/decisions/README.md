# Architecture Decision Records

| Field | Value |
|---|---|
| Status | All ADRs below are **Proposed**. None is approved until recorded at Checkpoint B (CLAUDE.md §10). |
| Template | Context · Decision · Alternatives · Security · Compliance · Cost · Scalability · Requirement impact · Consequences (covers the deviation fields required by master §72) |

| ADR | Title | Status | Depends on |
|---|---|---|---|
| [ADR-0001](ADR-0001-modular-monolith-six-units.md) | Core backend as modular monolith; six deployment units | Proposed | — |
| [ADR-0002](ADR-0002-messaging-sqs-outbox.md) | SQS messaging with transactional outbox | Proposed | 0001 |
| [ADR-0003](ADR-0003-langgraph-runtime-state.md) | LangGraph OSS runtime; PostgreSQL business state is authoritative (amendment 1, approved 2026-12-09: runtime and encrypted checkpoints; amendment 2, approved 2026-12-17 (D-20): resuming a run whose AI worker was lost, FR-AI-03) | Approved (Checkpoint B, D-03) | — |
| [ADR-0004](ADR-0004-llm-gateway-bedrock.md) | In-process LLM gateway; Bedrock-only at launch | Approved (Checkpoint B, D-03) | B-03 region |
| [ADR-0005](ADR-0005-rag-pgvector-hybrid.md) | Hybrid retrieval served by Core, tenant-partitioned vectors (amendment 1: words first, hash partitions; approved) |  Proposed | — |
| [ADR-0006](ADR-0006-embedding-model.md) | Embedding model chosen by evaluation | Proposed — **decision open** | B-03 |
| [ADR-0007](ADR-0007-rules-engine-cel.md) | Normative rules in Java with CEL + decision tables | Proposed | — |
| [ADR-0008](ADR-0008-tenancy-pool-rls-cmk.md) | Pool tenancy with RLS and per-tenant KMS keys | Proposed | — |
| [ADR-0009](ADR-0009-identity-cognito-abac.md) | Identity: IdP-bound tenants, memberships, workforce IdP for operators |  Proposed | — |
| [ADR-0010](ADR-0010-dlp-parser-sandbox.md) | Untrusted content pipeline: quarantine, microVM parser (incl. OCR), independent DLP (amendment 1, approved 2026-12-07: own DLP engine and rule set; amendment 5: the 24-hour limit is met by the pipeline and a sweep, not by S3 lifecycle; amendment 6: the DLP stage never reads the original; amendment 7: the parser reports which original it read; amendment 8: standard queues, restricted by queue policies; amendment 9: repeated messages change nothing; amendment 10: the sweep fails uploads after 12 hours and deletes their files after 13; amendment 11: S3 and SQS in the evidence service, without the parse stage; amendment 12: the parser launcher, one task per file; amendment 13: the parser tasks' own network; amendment 14: the parser image; amendment 18: who reads cleaned evidence, and how; amendment 19: origin and versions of evidence) | Approved (Checkpoint B, D-03) | — |
| [ADR-0011](ADR-0011-edge-alb-waf.md) | Edge: ALB + WAF instead of API Gateway + NGINX | Proposed | — |
| [ADR-0012](ADR-0012-testing-workers-isolation.md) | Testing workers: signed jobs, out-of-task egress proxy, stateless kill switch |  Proposed | — |
| [ADR-0013](ADR-0013-observability-otel.md) | OpenTelemetry → ADOT → CloudWatch with scrubbing (amendment 1, approved 2026-12-26: Bedrock data retention `none`; amendment 2, approved 2026-12-27: CloudTrail and its alarms; amendment 3, approved 2026-12-27: GuardDuty; amendment 4, approved 2026-12-27: Security Hub) | Proposed | — |
| [ADR-0014](ADR-0014-iac-terraform-opentofu.md) | IaC tool: OpenTofu | Approved 2026-12-22 (D-22); amendment 1 (the platform's organisation rules) approved 2026-12-26; amendment 2 (who may change Security Hub's findings) approved 2026-12-27; amendment 3 (who may log in to a database through AWS) and amendment 4 (who may read a database's emergency password) approved 2026-12-28 | — |
| [ADR-0015](ADR-0015-cicd-jenkins-signing.md) | Jenkins with ephemeral agents; signed artefacts and packs (amendment 1, approved 2026-12-05: interim GitHub Actions CI until Jenkins exists; amendment 2, approved 2026-12-25: it also builds and scans the parser image; amendment 3, approved 2026-12-26: the container registry; amendment 4, approved 2026-12-26: an organisation rule for the CI account) | Proposed | — |
| [ADR-0016](ADR-0016-frontend-single-app.md) | One React application with role-scoped areas | Proposed | — |
| [ADR-0017](ADR-0017-audit-tamper-evidence.md) | Tamper-evident audit: Merkle batches anchored to Object Lock | Approved (Checkpoint B, D-03); amendment 1 approved 2026-12-01; amendment 2 (audit chains across a database restore) approved 2026-12-16 (D-19); increment A1 implemented, A2 and B not; amendment 3 (rules for backups and the log archive) and amendment 4 (its buckets) approved 2026-12-26; amendment 5 (anchors go to S3, the batcher as its own program) approved 2026-12-26; amendment 6 (the batcher recognises its database by address and AWS login) approved 2026-12-28 | — |
| [ADR-0018](ADR-0018-ai-to-core-authorization.md) | Service identity (Private CA mTLS) and on-behalf-of tokens | Approved (Checkpoint B, D-03); amendment 1 (2026-12-08), amendment 2 CRL-capable CA (2026-12-16, D-18), amendment 3 ES256 tokens (2026-12-24, D-23), amendments 4 and 5 evidence text, chat and facts for the AI (2026-12-29) | 0003 |
| [ADR-0019](ADR-0019-architecture-model-postgresql.md) | Customer architecture model in PostgreSQL, no graph DB | Proposed | — |
| [ADR-0020](ADR-0020-reference-architecture-deviations.md) | Recorded deviations from the master reference architecture | Proposed | Checkpoint A |
| [ADR-0021](ADR-0021-data-access-and-cluster-segmentation.md) | Data-access boundaries and core cluster segmentation | Proposed; how programs log in (rev 4, D-30) approved 2026-12-28 | 0003, 0005, 0008 |
| [ADR-0022](ADR-0022-target-ownership-and-test-authorization.md) | Target authority model (hostname vs IP) and two-person authorization | Proposed | 0012, B-05 |
| [ADR-0023](ADR-0023-connectors-credentials-egress.md) | Outbound connectors: credentials, SSRF-safe egress, sandboxed rendering | Proposed; amendment 1 (reports written directly from the data) approved 2026-12-28; amendment 2 (GitHub and Jenkins, stored tokens and no proxy until M8) approved 2026-12-29 | 0021 |
| [ADR-0024](ADR-0024-regional-cells-keys-dr-deletion.md) | Regional cells, tenant keys, DR and honest deletion | Proposed; Europe first (rev 3, D-21); evidence copy to the DR region open (rev 4); databases on RDS with replicated backups approved 2026-12-27 (rev 5, D-28); users of the business database approved 2026-12-28 (rev 6, D-30) | Exact regions |
| [ADR-0025](ADR-0025-assessment-lifecycle-guarded-transitions.md) | Assessment lifecycle state machine and guarded transitions (amendment 1: implementation; amendment 2, approved 2026-12-28: a person records what evidence shows, the pack's rule decides; amendment 3, approved 2026-12-28: when a fix counts) | Proposed | 0003, 0007 |
| [ADR-0026](ADR-0026-tenant-quotas-fairness.md) | Per-tenant quotas, rate limits and fair sharing (amendment 1: live use counted under a lock; approved) | Proposed | 0004 |
| [ADR-0027](ADR-0027-platform-pci-scope-and-real-data-gates.md) | Platform PCI/TPSP scope and gates before real customer data | Proposed | — |
| [ADR-0028](ADR-0028-sessions-tokens-step-up.md) | Browser sessions (BFF), token types and transaction-bound step-up (amendment 1, approved 2026-12-07: membership validity and database clock steps) | Approved (Checkpoint B, D-03) | 0009 |
| [ADR-0029](ADR-0029-ai-output-sinks-safe-rendering.md) | AI output sinks and safe rendering | Approved (Checkpoint B, D-03) | 0025 |
| [ADR-0030](ADR-0030-kms-key-policies-lifecycle.md) | KMS key policies, lifecycle and destruction guard (amendment 1, approved 2026-12-26: the guard's attachment and its protected roles) | Proposed | 0008 |
| [ADR-0031](ADR-0031-toolchain-version-baseline.md) | Toolchain and runtime version baseline | Approved | — |
| [ADR-0032](ADR-0032-webauthn-step-up-implementation.md) | WebAuthn step-up implementation: library, challenge binding, enrolment, recovery | Approved | — |
| [ADR-0033](ADR-0033-pack-registry-implementation.md) | Pack registry implementation: bundles, signing, installation, entitlement (amendment 1: namespaced approval principals; amendment 2: signature re-check before use; amendment 3: read and cancel an assessment whose pack fails verification; amendment 4: P-256 signatures; amendment 5: guidance documents) | Approved | — |
| [ADR-0034](ADR-0034-admin-listener-implementation.md) | Admin listener implementation: workforce sessions, operators, two-person admin requests (amendment 2: gated pack writes, migrations as a job) | Approved | 0009, 0011, 0028, 0032, 0033 |
