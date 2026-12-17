# ADR-0003 — LangGraph OSS runtime; PostgreSQL business state is authoritative

| Status | **Approved** 2026-11-30 at Checkpoint B (D-03, `planning/APPROVAL_DECISIONS.md`); originally Proposed · rev 2 · 2026-11-30 (AR-19, AR-23, AR-38 applied) |
|---|---|
| Sources | P03-S11, P05-S25…S27, CLAUDE.md §3, U-01 |

**Context.** Workflows are long-running with human interrupts, async collection and testing. CLAUDE.md requires checkpoints to be execution state only.

**Decision.**
1. LangGraph open-source library (MIT) in a Python service on EKS. LangGraph Platform/LangSmith are not used.
2. **Core owns the assessment lifecycle state machine** (ADR-0025). Only Core starts or resumes graph runs; the AI service never consumes domain events directly. Each start/resume carries a fresh OBO token in the run configuration; tokens are **never written to graph state or checkpoints** (ADR-0018).
3. Graphs: Discovery; Scoping & Applicability; Planning & Collection; Validation & Gaps; Reporting; plus a **separate Verification graph** with its own prompt set and no shared state with the node that produced the conclusion (AR-38). Continuous Compliance runs are started by Core from events.
4. **Checkpoint content is minimised.** Chat messages, LLM outputs and evidence excerpts are stored in Core (chat transcript and decision stores: DLP-cleaned, tenant CMK). Checkpoints hold references (ids, versions, cursors) and small control values only.
5. Checkpoints live in a separate PostgreSQL database reachable only by the AI service role. Thread ids are minted by Core and bound to tenant + assessment in the OBO token; the AI service may open only the thread named in its token. Checkpoint payloads are serialised with an **encrypting serializer** using a per-tenant data key (KMS envelope under the tenant CMK, encryption context = tenant + thread), so crypto-shred covers them.
6. Retention ≤ 30 days after workflow closure (NFR-PRV-03).

**Residual risk.** A fully compromised AI service could still request decryption of keys for tenants whose runs it is executing. Exposure is limited to references and control state because content is held in Core.

**Alternatives.** Temporal + custom agents; LangGraph Platform (commercial, hosted, data egress).
**Security.** Content-free checkpoints; per-tenant encryption; no tokens at rest.
**Compliance.** Authoritative record in Core; lineage per decision (FR-AI-08).
**Cost.** No licence cost; KMS data-key calls cached per run.
**Scalability.** Stateless graph workers; checkpoint DB sized separately.
**Requirement impact.** FR-AI-01…05, FR-AI-10.
**Consequences.** Graph versions must stay compatible with in-flight checkpoints; migration procedure in LLD.

**Rev 3 · 2026-11-30.** Checkpoint metadata is stored as plain JSON (not encrypted by the serializer); only identifiers may enter `configurable`/run metadata (ADR-0018 rev 4).

## Amendment 1 — Implementation in increment 1.6b: runtime, graphs, encrypted checkpoints (approved 2026-12-09)

| Status | **Approved** 2026-12-09 by the product owner (increment 1.6b plan; chat choices: Starlette + Uvicorn, shared DLP library, Validation & Gaps and Verification graphs first; earlier: minimal dependencies without LGPL, fake model until B-03) |
|---|---|

1. **Service.** `ai-orchestrator` (LangGraph 1.3, langchain-core, pydantic, cryptography, pg8000, Starlette and Uvicorn; versions pinned, licences in the register). Core alone starts, resumes and cancels runs over mTLS (TLS 1.3, Core's certificate issued by the internal CA, client-authentication usage required). Runs execute in the background within the LLD limits per segment; concurrent runs are capped. Outside local and test the service refuses to start with the fake model or without a configured key-encryption key, so it cannot run in production until a real model is approved (B-03).
2. **Tokens.** OBO tokens are held only in memory per thread, are refreshed before expiry (the refreshed token must keep the graph and assessment version), and never reach `configurable`, state, metadata, checkpoints, logs or traces (redacting formatter; tokens cannot be serialised).
3. **Graphs.** Validation & Gaps (per requirement: evidence references from Core's run input, `get_evidence`, `validate_compliance_rule`, a model-drafted finding with citations, `save_draft_finding`; human review on disagreement, low confidence or any refusal) and Verification (independent review, `propose_verification_result`). No requirement is dropped: the cursor carries across batches and segments, every refusal escalates, and `complete_run` reports processed and total counts. Review requests are built by the graph with fixed reason codes, never from model text. Graph state holds ids, cursor and counters only.
4. **Checkpoints.** A custom saver on PostgreSQL (pg8000) in a separate database and role. Every blob is encrypted with AES-256-GCM under a per-tenant data key wrapped by a key-encryption key (local in development; KMS in 1.7), with tenant, thread, checkpoint and channel as additional authenticated data. Metadata is an identifiers-only allowlist. Rows older than 30 days are purged. An in-memory saver exists for local and test only.

**Residuals.** KMS for the key-encryption key (1.7); the Scoping, Discovery, Planning and Reporting graphs follow their Core tools; the Core-owned LLM trace store (ADR-0013) is deferred — until then the gateway's trace sink is local and holds no prompt text outside tests.


## Amendment 2 — Resuming a run whose AI worker was lost (FR-AI-03) (proposed 2026-12-17)

| Status | **Proposed** 2026-12-17 · rev 2 (one independent security review applied: 4 high, 4 medium, 5 low) · draft for product-owner approval. Not implemented. |
|---|---|
| Sources | FR-AI-03 acceptance ("worker kill mid-run resumes without duplicate side effects"), FR-AI-04, NFR-AVL-06/07, release gate 21 (`IMPLEMENTATION_STATUS.md`, gate 21 entry: open gap), `INTERNAL_TOOL_CONTRACTS.md` §5 |

**Context.**
- Gate 21's AI case (`WorkflowRecoveryAiGateTest`) shows the following when the AI service dies mid-segment:
  - Core keeps the run `running` until its segment deadline (at most 30 minutes).
  - `expire_agent_runs` (V15/V16) then fails it and queues a cancel.
  - Only `interrupted` runs can be resumed, so the initiator must start a new run on a new thread. That repeats the work and its model calls.
  - Nothing is lost or duplicated, but FR-AI-03 asks for a resume.
- Checkpoints are already durable in production (PostgreSQL saver, `durability="sync"`, amendment 1), and a restarted service can reload a thread on resume. What is missing:
  - Core fails the run.
  - Core's cancel closes the thread.
  - Nothing stops an old copy of the graph that is still alive (a "zombie": the deadline cannot tell a dead worker from a slow one) from acting on the thread.

**Decision (proposed).**

*Ending a lost segment*

1. **A lost segment ends interrupted, not failed.**
   - When an **acknowledged** `running` segment passes its deadline, `expire_agent_runs` sets the run to `interrupted` instead of `failed`.
   - Acknowledged means the AI service answered 202 to its start or resume. This needs a new `agent_run.segment_acknowledged_at` column, set after the 202 (review L2).
   - A segment that was never acknowledged is failed as today. That covers a start lost when Core stopped after its commit: resuming it would only get 404.
   - `unreviewedRequirements` stays null ("not reported").
2. **New columns on `agent_run`, all written only by triggers or definer functions** (review M1):
   - `end_reason`:
     - NULL while running;
     - `segment_lost` when the expiry ends the segment;
     - `reported` when `complete_run` ends it;
     - reset to NULL on resume.
   - `segments_lost`: monotonic, at most **2**. A third loss fails the run as today. This bounds a graph that always crashes, and a compromised AI service that goes silent to turn failures into resumable interrupts.
   - `interrupted_at`: set with every transition to `interrupted`. The 7-day clock (point 9) is this database timestamp.
3. **Narrow definer paths and policies** (review M1). The owner policies and V17's queue trigger are widened only for two transitions:
   - the expiry's `running` → `interrupted` (`segment_lost`), together with its stop row;
   - the sweep's `interrupted` (`segment_lost`, `interrupted_at < now() - 7 days`) → `failed`, together with its cancel.

   `SchemaGuardTest` pins the functions and policies.
4. **Audit** (review L3):
   - `agentRunExpired` records `endReason`, `runInterrupted` or `runFailed`, and `segmentsLost`.
   - The 7-day failure is audited as `agentRunLostExpired`.
   - Stops that are superseded or stale are audited as `agentRunStopSuperseded`.

*Stopping the old segment*

5. **Core stops the old segment instead of cancelling the thread.** The pending queue gains `kind` (`cancel` | `stop`) and keeps its leases, attempts and abandonment rules.
   - The stop is `POST /internal/runs/{thread}/stop`, with body `{"segment": n}`. It names the segment it stops (review H1).
   - The AI service applies it only while the thread's current segment is ≤ n. Otherwise it answers 202 and does nothing.
   - The stop uses its own flag, not the cancel event (review H2). It ends the old execution as `awaiting_resume`, with `close=False` and no `complete_run`.
   - The AI service confirms with 202 only after the old worker has returned. Before that it answers 409 `STOPPING`, and Core keeps retrying.
   - For a thread it does not know, the AI service answers 202 and records no tombstone. A start that arrives late carries an expired token and is refused (`accept_token`).
6. **A cancel supersedes a stop** (review M2). A definer function, `queue_agent_run_cancel`, upgrades a pending stop to a cancel and resets its attempts. The customer's cancel and the 7-day failure both use it.
   - Any member allowed to cancel can end a lost run and free the requirement, as for any interrupted run.

*Resuming*

7. **Only the initiator resumes** (existing endpoint and rules). The rules are:
   - same membership (G15);
   - the version must still be current and mutable;
   - a new segment and a new OBO token.

   Two refusals are added:
   - Core refuses the resume with 409 `STOP_PENDING` while a stop for the run is unconfirmed and less than 6 hours old (review H1).
   - The resume transaction deletes any confirmed or superseded stop row through a definer function.

   Core never resumes on its own: decision 2, and the token belongs to the initiator. The run view shows `endReason`, so the portal can offer resume or cancel.
8. **In the AI service, a resume waits for the old worker** (review H2). A resume is accepted only once the previous execution has returned.
   - The token, the segment number and the stop and cancel flags are captured per execution, bound to its segment. They are never read from the shared handle. So a slow old execution can neither use the new segment's token nor end or close the new segment.

*Fencing zombies*

9. **Lost runs end after 7 days** (Q2). A `segment_lost` run that is not resumed within 7 days of `interrupted_at` is failed by the sweep. Its cancel is then sent, and the checkpoint is closed and purged under amendment 1's retention.
   - A `segment_lost` run whose assessment version has closed is failed at the next sweep, because it can no longer be resumed (review L5).
   - Runs interrupted for review (`reported`) keep today's behaviour.
10. **Checkpoint fence** (reviews H3, H4, M4). `ckpt_thread` gains `segment` (NOT NULL; existing threads are set to 1) and `stopped` (boolean).
    - Every `put`, `put_writes`, `close_thread` and `delete_thread` carries the execution's segment.
    - The segment travels in `configurable`, as a snapshot per invocation, and the metadata allowlist is updated for it.
    - The check is the write's own transaction: `UPDATE ckpt_thread SET last_activity_at = now() WHERE thread_id = :t AND segment = :s AND NOT stopped AND closed_at IS NULL`. If no row is updated, the write rolls back. Writes to a closed thread are refused.
    - The fence moves at both ends:
      - when the stop arrives, the thread is marked `stopped` at segment n;
      - a resume sets `segment = :n, stopped = false WHERE segment < :n`.

      So a zombie can write no checkpoint between the expiry and the resume, and none afterwards. It also cannot close the thread.
    - In local and test, where token signatures are not checked, a resume may advance the segment by exactly 1 (review L4).
11. **Run-level refusals end the segment without writing state** (review H3). Core answers `run_not_running`, `token_from_earlier_segment` and `run_segment_ended` with a distinct code, `RUN_NOT_ACTIVE`, instead of generic `FORBIDDEN`.
    - Every graph node, including `plan` and `index_evidence` (which today swallow non-401 refusals), treats that code as the end of the segment. A partial result is never checkpointed.
12. **Deployment.** Until routing is sticky by thread, the AI service deploys with `maxSurge=0`, so two pods never run the same thread at once (review H4).

*Replay after resume*

13. **What a resume replays, and its limits** (review M3).
    - The graph continues from its last checkpoint. A node that was running when the worker died runs again, and its state-changing calls reuse their keys (`uuid5(thread|step|tool)`). Core answers a call it has already committed from the stored result and does not run the tool again.
    - **Segment-ending calls** (`complete_run`) put the segment into their step key. Core never replays a `complete_run` stored under an earlier segment: an ended segment is never taken as the end of the new one.
    - A 409 `IDEMPOTENCY_KEY_REUSED` on a state-changing tool returns the stored result's ids. The graph records the call as committed, not refused, so a re-executed draft whose model text changed is not escalated twice or failed as unescalated.
    - If the reads change between segments (evidence can change during the 7-day gap), a re-executed node may take a different branch with a new key. Duplicates are then prevented by Core's per-requirement refusals (one live review per subject, `review_task_live`; AI proposals are refused while a review is open), not by idempotency.
    - The 500-call cap is per run, not per segment, and replays and re-executed reads count against it. A resumed run that reaches it ends as `limit`, as today. The contract's wording is corrected (review L1).

*Tests*

14. **Gate 21** replaces its AI case with the following:
    - Kill the worker, pass the deadline, and check that the run is `interrupted` / `segment_lost` with a stop queued.
    - Restart the service with PostgreSQL checkpoints (a `psc_checkpoints` database in the test container). The initiator's resume is refused with `STOP_PENDING` until the stop is confirmed.
    - Resume, then check:
      - the run continues from its checkpoint and finishes;
      - the committed `save_draft_finding` is replayed, not repeated;
      - a zombie's checkpoint write, close and tool call are all refused;
      - a zombie in `index_evidence` after the expiry leaves no checkpoint that the resume uses.
    - A divergent re-execution, where the evidence changed before the resume, creates no duplicate proposal or review.
    - Further cases: the third loss fails the run; a cancel supersedes a stop; the 7-day failure; a closed version.

**Alternatives.**
- *Keep today's behaviour* (fail, then start a new run). It is safe, but it repeats work and model spend, and does not meet FR-AI-03. Rejected.
- *Core resumes automatically.* The resume would act for the initiator without their action (G15), with a token minted without a request, and could loop. Rejected for now.
- *The AI service recovers threads at start-up.* This breaks decision 2, and the service holds no tokens after a restart. Rejected.
- *Liveness heartbeats.* Detection would be faster, at the cost of a write per run every few seconds and a second clock. Deferred: the deadline (≤ 30 min) is the detector.

**Security.**
- Zombies are fenced in Core (by token segment, and the run is not active while interrupted) and in checkpoints (by segment, the stopped flag and the closed check, all inside the write's own transaction).
- Stops name their segment and cannot stop a later one.
- In-process executions never share a token or a flag.
- Only the initiator resumes, and only on a current, mutable version, after the stop is confirmed.
- A loss count enforced by a trigger and the 7-day limit cap what a crashing graph or a silent, compromised AI service can keep open.
- Tokens stay in memory, and checkpoints stay content-free and encrypted.
- **Residuals:**
  - Until the stop is confirmed, a zombie keeps spending gateway and model budget (as today), but its writes are refused.
  - Duplicates on divergent branches rest on Core's per-requirement refusals.

**Compliance.**
- Core stays the authoritative record (FR-AI-04).
- A lost segment never claims requirements as reviewed (`unreviewedRequirements` null).
- A re-executed node never infers insufficiency from a refusal (point 11).
- Losses, stops, resumes and the 7-day failure are audited.

**Cost.** No licence or infrastructure cost. A resume saves the model calls a new run would repeat.

**Scalability.**
- Three columns on `agent_run` and two on `ckpt_thread`; the fence is one conditional `UPDATE` per checkpoint write.
- Stops share the cancel queue.
- `maxSurge=0` slows rolling updates of the AI service until sticky routing exists.

**Requirement impact.** FR-AI-03 (closes the worker-kill acceptance), FR-AI-04, NFR-AVL-06/07, gate 21. Changes to `INTERNAL_TOOL_CONTRACTS.md` §5:
- expiry ends a run interrupted;
- the stop endpoint and its 409 `STOPPING`;
- `RUN_NOT_ACTIVE`;
- `STOP_PENDING`;
- `endReason`;
- segment-scoped `complete_run`;
- the result returned with 409 `IDEMPOTENCY_KEY_REUSED`;
- the run-wide cap.

**Consequences and work if approved.** This is local work only, too large for one PR. Proposed split:
- **R1, Core:** the migration (columns, triggers, definer functions, queue `kind`, the expiry, the 7-day and closed-version sweep), `RUN_NOT_ACTIVE`, `STOP_PENDING`, segment-scoped `complete_run` replay, stop sending, and the run view.
- **R2, AI service:** the stop endpoint, per-execution capture of token, segment and flags, the wait for the old worker, the checkpoint segment fence (schema change in the checkpoint database), `RUN_NOT_ACTIVE` handling in every node, and committed handling of 409 `IDEMPOTENCY_KEY_REUSED`.
- **R3:** the gate 21 AI case with PostgreSQL checkpoints, the further cases, and the contract and LLD updates.

Each gets its own `security-reviewer` review.

**Open questions for the product owner.**
- **Q1.** Is the limit of 2 lost segments per run acceptable?
- **Q2.** Is 7 days acceptable for an unresumed lost run? Within it, checkpoints stay inside the 30-day retention.
- **Q3.** Should the portal notify the initiator of a lost run? This needs the notification service, which is not built yet.
- **Q4.** Is the deployment constraint (`maxSurge=0` for the AI service until sticky routing) acceptable?
