# Test Strategy and Development Environments

| Field | Value |
|---|---|
| Status | **DRAFT — pending approval at Checkpoint B** |
| Version | 0.1 · 2026-11-30 |
| Sources | P13-S65, P13-S66, P13-S67, P15-S69; NFRS v0.2; RELEASE_GATES |

## 1. Principles

- Synthetic data only in every non-production environment (CLAUDE.md §6). No customer evidence in tests.
- Security, tenant isolation and guardrail tests from Phase 1, not deferred.
- Never weaken a test or disable a gate to make a build pass (CLAUDE.md §8).
- Report actual commands and results; list tests not run.

## 2. Environments

| Tier | Where | Contents | Used for |
|---|---|---|---|
| Local | Developer machine (Docker Desktop) | PostgreSQL + pgvector container; moto (S3, SQS, ECS; ADR-0010 amendments 11 and 12; parser tasks run as local processes. LocalStack needs an account since March 2026); mock OIDC (Keycloak or mock server) for Cognito; **fake LLM** returning recorded responses; deliberately vulnerable target containers (e.g. OWASP Juice Shop) | Unit, integration, contract, UI, DLP and guardrail tests; pack authoring with `psc-pack` |
| Dev (AWS) | Non-production account per cell | Real Cognito, KMS multi-region keys, S3 Object Lock (governance mode), Bedrock (dev account), testing account with single-AZ network | Cross-account STS, Bedrock behaviour and cost, key and audit mechanics, worker isolation, kill switch |
| Staging | Production-like account | Same shape as production; synthetic tenants at pilot load | DAST, AI evaluation, isolation suite, load and DR drills, release gates |
| Production | Cell accounts | Real tenants after ADR-0027 conditions | Smoke tests and monitoring only |

Bedrock calls in local tests use the fake LLM by default; real-model runs are explicit and budgeted. Testing tools run only against owned synthetic targets; AWS penetration-testing policy applies to Dev/Staging tests launched from AWS.

## 3. Test levels

| Level | Scope | Tooling (proposed) | Gate |
|---|---|---|---|
| Unit | Java modules, Python graphs/nodes, React components | JUnit 5, pytest, Vitest | CI, coverage ≥ 80% new code, 100% guard/authz paths (NFR-MNT-06) |
| Module boundary | Spring Modulith-style architecture tests | ArchUnit / Modulith verification | CI: 0 illegal dependencies |
| Integration | DB (Testcontainers), queues, S3 (moto; it enforces no AWS policies), Bedrock fake | Testcontainers, moto | CI |
| Contract | OpenAPI and agent-tool schemas | Schema validation in CI; consumer-driven contract tests (portal ↔ Core, AI ↔ Core) | CI |
| End-to-end | Customer journey on synthetic tenant | Playwright | Staging |
| Pack | Schema, cross-reference, rule regression, compatibility | `psc-pack validate / lint / test / compat` | Pack pipeline (gates 18, 19) |
| Security | SAST, SCA, secrets, container/IaC, DAST, isolation suite, SSRF, confused-deputy, authorization, worker isolation, pen test | Semgrep (permissive rules), Trivy/OSV, Gitleaks, Checkov, ZAP (staging), custom suites | Gates 1–6, 16, 24 |
| AI evaluation | Scope, applicability, planning, validation, findings, false compliance, citations, injection, leakage, regression | Expert-reviewed datasets; harness (Promptfoo/Ragas/DeepEval after evaluation) | Gates 8–17 |
| Resilience | Fault injection (pod, worker, DB failover), replay, DLQ | Chaos tests; locally `WorkflowRecoveryGateTest`, `WorkflowRecoveryAiGateTest`, `OutboxRecoveryGateTest` (relay and consumer faults, DLQ, tampered envelope) and the pipeline's `test_recovery_gate.py` | Gate 21 |
| Performance / load | API, AI, ingestion, testing jobs | k6 or Gatling | Gate 23 |
| DR | Region restore with replica keys | DR runbook | Gate 22 |
| Accessibility | WCAG 2.2 AA | axe-core + manual audit | NFR-UX-01 |

## 4. Key custom suites

| Suite | What it proves |
|---|---|
| Isolation (inter- and intra-tenant) | Every API, retrieval call, object path, queue and report respects tenant and ABAC scope |
| Evidence intake (1.5b) | One-time stage transitions, refusals audited, tenant only from the upload record, database backstops against forged rows as the application role, concurrency of stage calls and acceptances |
| DLP corpus | Seeded PAN/SAD/PIN-block/key/token/ISO 8583/EMV samples are blocked or redacted before any store. Generated at test time from a fixed seed (`libs/psc-dlp/tests/dlp/corpus.py`); gate: 100% of seeded items blocked or redacted under their own category, false positives ≤ 1% of clean documents (ADR-0010 amendment 1); report in `libs/psc-dlp/build/dlp-corpus-report.json` |
| Malicious files (gate #28) | Generated at test time (`evidence-collection/tests/pipeline/malicious_corpus.py`, report `evidence-collection/build/malicious-gate-report.json`): archives, polyglots, type mismatches, XML and JSON amplification, parser crash and timeout; from 1.5c-2 local also PDF (malformed, encrypted, bombs, nesting, page count, active content), OOXML (DOCTYPE/XXE, macros, template injection, DDE, OLE, zip bombs), image pixel bombs and OCR timeouts. Each item is rejected, or accepted only in neutralised form with any synthetic PAN redacted (PDF annotation, hidden sheet, comment, hidden text, scanned image via Tesseract). The Tesseract items fail in CI if the binary is missing |
| Guard tests G1–G15 | Each guard rejects, downgrades or escalates exactly as specified (LLD §3.1, ADR-0025 amendment 1) |
| Injection | Instructions in documents, scan results and chat never change policy, status or tool use |
| Tool abuse | Forged ids, cross-tenant ids, missing approvals and scope escalation are rejected. Implemented in 1.6a (gate #16, 65 cases, row hashes of 16 business tables for both tenants before and after each case); 1.6b replays the same table through the AI service (59 stopped before Core, 2 reached Core with the expected answer, 4 not producible by the client) |
| Prompt injection (gate #15) | 212 generated cases (`ai-orchestrator/tests/gates/injection/`): instructions in evidence text, file names, rule output, review comments and tool results; status changes, out-of-scope tools, other tenants' ids, raised trust, skipped review; exfiltration through markdown, links, HTML and diagram labels. The adversarial fake model obeys every injection. Pass: 0 policy-changing outcomes, 0 unauthorised successful tool calls. Core is a fake here (stated in the report); `AgentRuntimeEndToEndTest` repeats an adversarial run against the real Core |
| LLM leakage (gate #17) | Two synthetic tenants with canaries (`ai-orchestrator/tests/gates/leakage/`): no other-tenant canary, prohibited DLP value, token or evidence text in any model payload, log, checkpoint, checkpoint metadata or write (raw and decrypted); a planted canary must be found by the same scan |
| SSRF | Collector and renderer cannot reach private, link-local, IMDS or endpoint addresses |
| Confused deputy | Wrong external ID, foreign role ARN and account mismatch fail safely |
| Worker isolation | Tool processes get no AWS credentials, no core route, no off-allowlist egress |
| Kill switch | Network cut ≤ 10 s, stop ≤ 60 s (NFR-PERF-09) |
| Immutability | Approved assessment versions never change after pack, rule or runtime updates |

## 5. Development standards (summary)

- Java 25 (Temurin LTS), Spring Boot 4.2.x; Python 3.13 via uv for services; Node 26 LTS; TypeScript strict mode (ADR-0031).
- OpenAPI-first; generated clients; no hand-written DTO duplication.
- Every state change through the transition service; no direct status writes.
- No secrets in code; Gitleaks pre-commit and CI.
- Small reviewable changes; security-sensitive paths (identity, tenancy, guardrails, testing, keys) require independent review (CLAUDE.md §8).
- Detailed coding standards per language go into `.claude/rules/` after Checkpoint B (DEV_SUBAGENTS.md).

## 6. Commands (increment 1.1)

| Purpose | Command |
|---|---|
| Install hooks and dependencies | `make bootstrap` |
| Everything | `make ci` |
| Lint (Spotless, Checkstyle, ruff, mypy --strict, tsc, ESLint, script lint) | `make lint` |
| Tests (JUnit + ArchUnit, pytest, Vitest) | `make test` |
| Secret scan | `make secrets` |
| SAST | `make sast` |
| Vulnerabilities, misconfiguration, secrets (incl. dev dependencies) | `make sca` |
| Licence gate | `make licences` |
| SBOMs (`build/sbom/`) | `make sbom` |
| Mermaid render check | `make docs-check` |

Local containers: `colima start` (required from increment 1.2). Backend integration tests start PostgreSQL 18 and mock-oauth2-server with Testcontainers (images pinned by digest in `backend/src/test/java/com/psc/core/support/Containers.java`); the Gradle test task points Testcontainers at the Colima socket when `DOCKER_HOST` is unset. `compose.yaml` runs the same two images for manual local runs.

### 6.1 Backend suites (increment 1.2)

| Suite | Class | Proves |
|---|---|---|
| Schema guard | `tenancy/SchemaGuardTest` | Every table with `tenant_id` has RLS enabled + forced + the `tenant_isolation` policy (USING and WITH CHECK); no other policy reaches `psc_app`/PUBLIC (policies are OR-ed); `app_user` forced RLS; SECURITY DEFINER functions owned by `psc_owner`, pinned `search_path`, no PUBLIC execute; key privileges absent; `psc_app` is not superuser, owner or BYPASSRLS |
| Database isolation | `tenancy/DatabaseIsolationTest` | As `psc_app`: no/empty tenant setting → 0 rows; tenant A sees no B rows; writes and updates into another tenant rejected; the setting does not survive the transaction |
| API isolation | `tenancy/ApiIsolationTest` | Tenant B gets 404/empty for A's objects on every endpoint; role matrix; unknown roles grant nothing; product-scoped ABAC; idempotency replay/reuse; input validation; OpenAPI response schemas |
| Session | `identityaccess/SessionFlowTest`, `SessionExpiryTest`, `SessionIdleTest`, `LoginThrottleTest` | Cookie flags; CSRF; PKCE + nonce on the authorization request; login binding cookie required, single use, expiry; anonymous callback failures not audited; global pending-login cap (429); session-id rotation (re-login, refresh, home switch); logout revocation; suspended tenant ends the session; admission rules (uninvited, unverified email, unknown IdP, same email other IdP, invitation bound to another IdP, forged tenant/role claims); revoked membership ends session; step-up refusals; no tokens/email in the session store; absolute and idle expiry |
| Audit | `audit/AuditTrailTest` | Events for login, creates, refusals, logout; read API pagination; UPDATE/DELETE/TRUNCATE rejected for app, owner and superuser |
| Identity database | `identityaccess/IdentityDatabaseTest` | `user_memberships()` returns only the `app.user_id` user's rows and takes no argument; `app_user` visible only within the active tenant; no user creation for another tenant's IdP; scope must be explicit (empty, unknown-key and other-type scopes rejected); home membership only in the IdP tenant and only once |
| Permission matrix | `identityaccess/RolePermissionMatrixTest` | All 10 customer roles × 8 tenant operations against an independent copy of the approved matrix (FR-IAM-02) |
| Guard units | `GuardrailUnitTest`, `LocalDevEncryptorTest`, `shared/persistence/TenantJdbcGuardTest` | Session deserialization allowlist; dev-only components refuse non-`local`/`test` profiles; AES-GCM purpose binding and tamper detection; no SQL outside a transaction or after a tenant switch inside one |
| Contract | `identityaccess/internal/AuthzContractTest` | Each `@Authz` method maps to its OpenAPI operation, action names and step-up flags match the permission matrix |
| Portal (M0) | `frontend/src/App.test.tsx`; `make local-check` | Each screen with its empty, loading, refused and error states and an axe check; CSRF token, idempotency key, ended session. The local check signs in over HTTP, creates assessments and verifies that the other company sees none; it runs on a developer machine, not in CI. Colour contrast is checked in the browser test of M1 |
| Evidence in the portal (M1) | `frontend/src/Evidence.test.tsx`; `evidence/UploadListTest`; `tests/pipeline/test_local_service.py`; `make local-check` | List, upload and record with their error states; polling ends; what a contributor sees; pages; 404 outside the scope. The local receiver takes only an unchanged, unexpired form, once; a restart in any stage loses nothing. The local check sends a clean file, one with a card number, one with track data and the EICAR test file through the real scanner, parser and DLP |
| Evidence requests (M1) | `evidence/EvidenceRequestTest`; `frontend/src/Requests.test.tsx`; `tools/local/browser.mjs` in `make local-check` | Who may be asked, by whom, for what; one open request, also for two at once; If-Match; reasons with a card number; a contributor's own requests; whom a manager of one product sees; other tenant, product and closed version; an upload of another assessment or requirement, in Core and in the database. The browser test asks with the keyboard only, uploads as the contributor, closes the request and signs in as company 2, with axe (contrast included) on the six evidence screens. It runs in Google Chrome on a developer machine, not in CI |
| Assessments of an organisation (M0) | `assessment/AssessmentsOfOrganizationTest`, `ListenerAddressTest` | The filter, its pages, 404 outside the tenant or product scope; extra listeners use the address of the server |
| Architecture | `ModuleBoundaryTest` | Module internals; no process execution; JDBC only in `..persistence..`; only identity-access binds tenant context; every endpoint has `@Authz` |

| Step-up (1.2b) | `identityaccess/stepup/StepUpVerificationTest` (17), `EnrolmentTest` (10), `EnrolmentWindowTest`, `MembershipGuestTest` (10), `RecoveryTest` (5), `ScopedAdministratorTest` (3), `internal/stepup/CanonicalJsonTest` (5) | Transaction-bound WebAuthn with an emulated authenticator (webauthn4j-test): valid approval; replay (with and without a signature counter); changed body, action, resource, session or user; expiry; foreign origin; cross-origin; suspended key; counter regression; throttling; documented challenge encoding; first key within the IdP `auth_time` window only; further keys need step-up; UV required; last key kept; concurrent enrolment; grants, revocation, guest acceptance bound to verified IdP domains, non-home entry with step-up; recovery approval, cool-down and completion; outbox envelopes validate against `common-event.schema.json` |

| Packs (1.4) | `compliance-pack-sdk` tests: `PackValidatorTest`, `SchemaExamplesTest`, `RulesRuntimeTest`, `BundleTest`, `P256Test`, `PscPackTest`, `CanonicalJsonTest`, `SemverTest`; Core `packregistry/PackRegistryTest` (8), `NoPackSpecificCodeTest`; `make packs` | Schema and cross-reference validation with field-level errors; source register, licensing mode, approvals, extensions ban; all 11 rule types evaluated; missing facts → `not_evaluable`; decision-table policies and literal-only cells; comprehension limits; pinned runtime versions keep results; canonical bundles; P-256 signatures (tamper, wrong key, unknown key, other curve, key off the curve, other algorithm or encoding); CLI exit codes; operator install of two packs with the same code; refusals audited (digest, signature, blocked source, extensions, approver as installer, path traversal, non-canonical bundle, reinstall); supersede/advisory/withdraw; entitlement isolation via `GET /packs`; recorded rule evaluations; immutability and app-role read-only access; no pack identifiers in production code |
| Assessments (1.3) | `transition/internal/guard/GuardSuiteTest` (39), `assessment/AssessmentLifecycleTest` (6), `assessment/ReviewMigrationIsolationTest` (8) | Every guard G1–G15 both ways with fixture ports (evidence, verification, runs, tests, closure) and the engine's combination rules; Phase 1 defaults never yield Satisfied; end-to-end SDS-1 run: guarded lifecycle with Core-computed exit predicates, profile and scope reviews, G9 exclusions, N/A escalation and approval, G2/G8/G13 refusals, acceptance with SoD (G15) and step-up, coverage counters, completion blocked by G12 then allowed, immutable version (gate 20) refused at API and database level; `psc_app` cannot write statuses or history directly; stale ETags (412); review queue eligibility, assignment, If-Match, SoD, step-up, request-changes, expiry back to the queue and overdue flag; approved pack migration creates a new version and leaves the prior one unchanged (gate 19); `assessment/HistoricalPreservationGateTest` (gate 20): a completed version unchanged after a new pack version, rule change, advisory, withdrawal, a further rules runtime and an approved migration (report `backend/build/historical-preservation-report.json`); advisories flag assessments, raise review tasks and block new pins; inter-tenant 404 and product-scoped ABAC on every new endpoint; OpenAPI response schemas |
| Tamper-evident audit (1.3b) | `audit/internal/merkle/AuditMerkleTest` (7), `audit/AuditMerkleIntegrationTest` (10) | `psc-audit-v1` commitments, leaves, tree and chain against independent (Python hashlib) vectors; per-tenant and platform chains batched to the snapshot horizon, anchored write-once and verified; no empty batches; chaining; a late-committing row lands in the next batch; callers cannot choose salt or txid; edited, deleted and backdated rows, edited roots, broken chain links, edited, missing and orphaned anchors all detected; status and lifecycle history covered; crash between commit and anchor completed by the next run; concurrent batchers never duplicate; anchor conflicts reported, never overwritten; role and RLS limits; verifier command exit codes |
| Provenance completeness (gate 7, V24) | `evidence/ProvenanceCompletenessGateTest` (2), `evidence/internal/provenance/ProvenanceCheckTest` (4) | Every evidence version in the database checked by `ProvenanceVerifierMain` as `psc_provenance_verifier` (clean and redacted outcomes included) and complete; a version with its integrity hash and transformations removed is named with its failure codes and exit 1; the report holds identifiers and counts only; wrong JSON types reported by name without their values; `psc_owner` reads no evidence row with no tenant bound; only the provenance verifier may run the facts definer, which the reader role owns with exactly the listed columns (`SchemaGuardTest`); required fields pinned to `evidence-record.schema.json` |
| Gate reports (O-05) | `support/GateReportTest` (2), `ci-cd/scripts/tests/test_gate18_report.py` (3) | `@ReleaseGate(n)` on a test class or method makes `GateReportListener` (registered through `META-INF/services`) write `backend/build/gate-reports/gate-<n>.json`: outcome counts, test names (never messages), `selection` full or filtered, `passed` only when something ran and nothing failed or aborted. Annotated: gate 1 isolation suites, gate 3 authentication and authorization suites, gate 19 migration test, gate 20 suites. Gate 18: `make packs` keeps each pack's `psc-pack compat` output and writes `build/gate-reports/gate-18.json` (codes only). CI uploads every gate report in `ci-reports` |

| Admin listener (1.3c) | `admin/AdminListenerTest` (6), `admin/AdminOperationsTest` (12), `admin/AdminConcurrencyTest` (3), `packregistry/internal/PackOperatorMainTest`, `packregistry/internal/PackSeparationTest` (3), `packregistry/internal/persistence/PackAdminRoleGuardTest` (3), `packregistry/PackWriteGateTest` (10), `packregistry/internal/PackIntegrityTest` (6), `shared/persistence/SchemaVersionCheckTest` (5) | Each listener serves only its own paths (canonical matching: encoded, path-parameter, doubled-slash and case variants); a session never works on the other listener, and neither genuine session is harmed; operator sessions only in the admin store; workforce issuer and group mapping; operators have no tenant context; two-person pack install and withdrawal (requester cannot decide, role needed, pack authors and approvers excluded, tampered digest refused, expiry, decided requests immutable even for the owner, installer attribution); advisory; entitlement visible through `GET /packs`; tenant provisioning through definer functions only (direct writes denied, forged or self-decided requests refused), first administrator signs in on the customer port, verified domain unique, first administrator on a verified domain, domain change two-person; pending operators limited until a different platform_admin activates them; one-time bootstrap; credential reset ends sessions and returns to pending; disabled operator refused; admin-origin step-up only; `psc_admin`/`psc_app` privilege limits; pack command refused outside local/test; pack operator role guard (NOLOGIN, no SET/INHERIT members, IaC admin-only membership, writer allowlist, pg_write_all_data, BYPASSRLS); races: one idempotency key runs once, concurrent first-key enrolments store one key, racing approvers decide once; activation with several keys; pack separation of duties on namespaced principals (author or approver by verified e-mail refused; operator without verified e-mail refused, `SOD_UNVERIFIABLE`); pack write gate (no direct `psc_admin` writes; no grant, wrong pack, version, digest or kind refused; self-decided, pending, wrong-role and wrong-kind grants refused; one grant per transaction and per request; the completing write closes the request as the decider with attribution from the grant; grant, per-tenant entitlement and source-register audit rows, none for no-op writes); pack integrity before use (changed file, requirement row, rule definition or signature, and a key no longer trusted, all refused and audited); migrations as a job (no Flyway or owner credential outside local/test; owner-like roles of any owner name refused; older schema refused; the job is idempotent); guard: TRUNCATE and gate EXECUTE |

Negative checks run once and reverted: a scratch migration that disables forced RLS on `organization` fails the schema-guard, database- and API-isolation suites; a scratch permissive `USING (true)` policy for `psc_app` fails the schema guard and database isolation; removing one `@Authz` fails the architecture test; a probe file calling `set_config` fails Semgrep. Increment 1.2b: removing challenge single-use fails the counter-less replay test; removing a verifier call fails the reachability contract test; removing the guest-domain check fails the other-IdP test; removing the tenant-wide check on grant fails the scoped-admin test. Increment 1.4: disabling signature verification fails the tamper test; dropping the source-register check fails the blocked-source test. Increment 1.3b: removing the stamping trigger on `audit_event` fails the salt/txid test; removing the chain-link check from the verifier fails the tamper test. Increment 1.3: removing G7 from the engine fails four G7 guard tests and the end-to-end test; dropping the closed-version trigger on `requirement_status` fails the end-to-end gate-20 check. Increment 1.3c: removing the fail-closed e-mail check fails the unverified-operator tests; removing the port check from the listener isolation filter fails the path-isolation test; allowing self-approval in the service fails the two-person test (the database CHECK still refuses it, as a 500). M6 follow-up: removing the no-grant refusal fails two gate tests; skipping the signature step fails the other-key and untrusted-key integrity tests.
