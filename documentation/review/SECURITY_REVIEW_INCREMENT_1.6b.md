# Security review — increment 1.6b (AI runtime and Core HTTP AgentRuntime client)

| Item | Value |
|---|---|
| Date | 2026-12-09 |
| Scope | `ai-orchestrator` (runtime API, tokens, Core tool client, gateway and adapters, graphs, checkpoints, gates #15 and #17), `libs/psc-dlp` (moved unchanged), Core `HttpAgentRuntime`, run-input evidence ids, cross-language end-to-end tests |
| Reviewer | Independent `security-reviewer` subagents (read-only): AI service review and re-review; Core client review (in its session) |
| Decisions | ADR-0003 amendment 1, ADR-0004 amendment 1 |

## AI service — review: 3 high, 6 medium, 8 low

| # | Finding | Resolution |
|---|---|---|
| H1 | A production profile could run the fake model and propose scripted drafts as findings | Fake refused outside local and test (configuration and service construction); production cannot start until B-03 |
| H2 | Requirements could be dropped (100 cap, refusals, missing proposals) while the run completed | Full enumeration, cursor across segments, escalation on any refusal, never completing with unprocessed requirements, processed/total summary |
| H3 | Gate #17 scanned only ciphertext at rest | Decrypt-and-scan of every checkpoint, metadata and write, with planted-canary positive controls |
| M4 | Model text and ids reached review requests and reads | Review requests built locally with fixed reasons; reads validated against typed models and shown ids |
| M5 | A refused verification still completed the run | Run fails |
| M6 | Gate #15 rests on a fake Core | Limitation stated in the report; adversarial sample run end to end against real Core |
| M7 | Tracing disabled through a few variables only | All LangSmith/LangChain variables cleared and the global flag off in every entry point; behavioural tests |
| M8 | Budget check not atomic; missing usage counted as 0 | Atomic worst-case reservation, settled with at least the estimate |
| M9 | Ephemeral key-encryption key possible | Refused outside local and test; key and secret files must be 0600 |
| Low | Token tenant unverified; refresh checks; global lock; envelope trust; AAD scope; unbounded runs; prompt digests; EKU | OBO tokens verified against Core's public key; refresh must match graph, assessment and segment; per-thread locks; envelope trust kept; AAD includes checkpoint, task, index and channel; 32-run cap; pinned prompt digests; clientAuth usage required |

## AI service — re-review: nothing blocking; 2 medium, 4 low

| # | Finding | Resolution |
|---|---|---|
| M1 | A requirement whose proposal and review request were both refused left the run "completed" | Such a run ends interrupted; after one retry on resume it fails; the ids go to Core in the structured `unreviewedRequirements` field of `complete_run`, stored on the run (V14) and shown by `getAgentRun` |
| M2 | State limit (1000) and the 100,000 enumeration cap disagreed; more than 1000 requirements failed as an internal error | One bound, `MAX_REQUIREMENTS = 1000`, checked in plan; run fails with `TOO_MANY_REQUIREMENTS` before any proposal |
| L3 | Tokens from `refresh_obo` were not verified against Core's keys | Verified before use; an unverified answer is ignored |
| L4 | `crit` header accepted; future `iat` accepted | Only `alg`, `typ`, `kid` allowed; `iat` more than 60 s ahead refused (`TOKEN_NOT_YET_VALID`) |
| L5 | Ended run handles stayed in memory | Removed from the active map; the 256 most recent kept for status; resume and cancel reload from the saver |
| L6 | Per-assessment budget is per process | Recorded as known debt (ADR-0026) |

## Follow-up: evidence cut by the run-input cap

Core gives a run at most 100 evidence ids. A requirement whose evidence was cut could have received an AI `insufficient_evidence` without review. Core now names those requirements in the run input (`evidenceTruncated`, plus `evidenceTruncatedOverflow` when the list does not fit, in which case every later batch requirement counts as cut); the AI service makes no proposal for them and requests an assessor review instead, reporting any refused request as unreviewed. Malformed values refuse the start.

## Core HTTP `AgentRuntime` client — three review rounds: no high findings

Mediums and lows fixed in the session. Recorded open points (`architecture/INTERNAL_TOOL_CONTRACTS.md` §5):

- Database connection held during the runtime call (pattern from 1.6a; capped by the 10 s timeout limit).
- `unreviewedRequirements` is AI-reported: Core keeps only enumerated requirement ids but cannot check completeness, because it does not record the subject of refused calls.
- A retried `complete_run` after a lost answer gets 403 instead of its stored result (from 1.6a); the stored list stays correct.
- Single certificate thumbprint for token binding (rotation needs a coordinated redeploy).

## Verification

- Gate #15: 212 cases; 0 policy-changing outcomes, 0 unauthorised successful tool calls, 0 structural failures. Abuse-table replay: 59 stopped before Core, 2 reached Core with the expected answer, 4 not producible by the client. The fake-Core limitation is stated in the report and covered by the adversarial end-to-end test against the real Core.
- Gate #17: every check 0 across 5 runs, 34 model payloads and 8 token refreshes, including decrypted checkpoints; planted canary found by the same scan.
- Negative checks (reverted): gateway DLP removed → gate #17 fails (430 corpus values in payloads); metadata allowlist check removed → token-at-rest test fails; untrusted data in the system role → 205 injection tests fail.
- Cross-language end-to-end (`AgentRuntimeEndToEndTest`, real Core and real AI service): scripted run; adversarial model (no AI conclusion applied, every proposal for assessor review, no link or markup stored, other tenant unchanged); proposal and review both refused → interrupted then failed, requirement named.

## Residuals

Bedrock adapter disabled until B-03 (a production profile refuses to start); KMS for checkpoint keys and token signing (1.7); other graphs and the LLM trace store deferred (ADR-0003 amendment 1); per-process budget (ADR-0026).
