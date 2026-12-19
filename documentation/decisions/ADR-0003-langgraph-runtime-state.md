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


## Amendment 2 — Resuming a run whose AI worker was lost (FR-AI-03) (approved 2026-12-17)

| Status | **Approved** 2026-12-17 by the product owner (D-20; Q1 2 lost segments, Q2 7 days, Q3 no notification, Q4 `strategy: Recreate`). Not yet implemented. · rev 4 (three independent security reviews applied: round 1 4 high, 4 medium, 5 low; round 2 1 high, 6 medium, 7 low; round 3 1 high, 5 medium, 5 low; rounds 2 and 3 verdict "ready after the listed changes") |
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

**Decision.**

*Ending a lost segment*

1. **A lost segment ends interrupted, not failed.**
   - When an **acknowledged** `running` segment passes its deadline, `expire_agent_runs` sets the run to `interrupted` instead of `failed`.
   - Acknowledged means the AI service answered 202 to its start or resume. This needs a new `agent_run.segment_acknowledged_at` column, set after the 202 (review L2).
   - The column is written only by the definer `ack_agent_run_segment(run, segment)`, while `status = 'running' AND segment_no = segment`. A trigger resets it to NULL on resume (round 2 L1). The definer is tenant-bound, like `queue_agent_run_cancel` (round 3 L4).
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
3. **Narrow definer paths and policies** (review M1; round 2 M5; round 3 H1). The changes are limited to four cross-tenant transitions, all run by system definers:
   - the expiry's `running` → `interrupted` (`segment_lost`), together with its stop row;
   - the 7-day sweep: `interrupted` (`segment_lost`, `interrupted_at < now() - 7 days`) → `failed`, together with its cancel;
   - the closed-version sweep: `interrupted` (`segment_lost`) on an immutable version → `failed`, together with its cancel;
   - the stop abandonment in `claim_agent_run_cancels` (point 7): `interrupted` (`segment_lost`) → `failed`, together with its cancel.

   What changes:
   - The owner read policy (V15) admits `interrupted` rows with `end_reason = 'segment_lost'` at any age, identifiers only.
   - The owner update policy admits `USING (status = 'running' OR (status = 'interrupted' AND end_reason = 'segment_lost'))`, and its `WITH CHECK` allows only `interrupted` / `segment_lost` or `failed`.
   - **Tenant-bound definers and system definers are kept apart.**
     - Tenant-bound definers read `current_setting('app.tenant_id')` and are called in a customer request: `queue_agent_run_cancel`, `check_agent_run_stop`, `ack_agent_run_segment`.
     - System definers run without tenant context and never call the tenant-bound ones: `expire_agent_runs`, the 7-day and closed-version sweeps, and the abandonment inside `claim_agent_run_cancels`. They upgrade or insert queue rows directly, as owner, through the V17 trigger's owner branch.

     `SchemaGuardTest` pins which definers read `app.tenant_id` and which are system-only.
   - **Lock order.** Every definer locks `agent_run` before `agent_run_pending_cancel`, using `FOR UPDATE SKIP LOCKED` in the sweeps. A sweep that finds the run locked leaves the row for its next pass, so a customer's cancel and the abandonment never deadlock (round 3 M3).
   - The V17 trigger gains a `kind = 'stop'` branch: owner inserts only, for an `interrupted` / `segment_lost` run with `interrupted_at = now()`.
   - `kind` and `segment_no` (the stopped segment, sent in the stop body) are added to the queue, and **not** to `psc_app`'s column grant, so a tenant member cannot queue stops.

   `SchemaGuardTest` pins the functions, policies and grants.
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
   - A stop for an execution that is queued but not started (the executor has fewer workers than active runs) cancels its future and answers 202 (round 3 L1).
   - For a thread not in memory (another pod, or after a restart), the stop still sets `stopped` at segment n in `ckpt_thread`, when the row exists and its segment is ≤ n, and then answers 202 (round 2 M6). If `ckpt_thread` has no row, it answers 202 with nothing to stop (round 3 L4). It records no tombstone. A start that arrives late carries an expired token and is refused (`accept_token`).
   - **Core treats 409 `STOPPING` as pending, not as the runtime being unavailable** (round 2 M1). The stop keeps its claim, the sweep goes on with the next row, and other cancels and stops are not blocked. While a stop is pending, its retry backoff is capped at 2 minutes.
   - **A `STOPPING` answer does not count toward the 8 claims;** only the 6-hour limit applies to it (round 3 M1). A slow but live old worker is therefore not failed after about 16 minutes of capped retries. Point 8's per-call deadlines keep `STOPPING` far below 6 hours.
   - **A 202 from a process that does not hold the thread proves only that the database fence is set**, not that the old worker has returned (round 3 M2). Safety rests on the fences in points 10 and 11, not on the 202.
6. **A cancel supersedes a stop** (review M2). `queue_agent_run_cancel` is an upsert: it upgrades a pending stop to a cancel, or inserts a cancel, and returns (claim, generation) (round 3 M4).
   - It is tenant-bound and granted to `psc_app` only. It is used by the customer's cancel and the dispatch compensation, inside the cancel's transaction and before the dispatch. The dispatch settles with the returned (claim, kind, generation), replacing today's fixed claim 1. A cancel confirmed at once therefore also clears any stop, and no stop row outlives a cancelled run.
   - The system sweeps do the same upgrade directly, as owner (point 3).
   - The upgrade sets `kind = 'cancel'`, `attempts = 1`, `created_at = now()` and a fresh `generation`. Claim and settle are fenced by (`attempts`, `kind`, `generation`), so the settle of a stop already in flight never deletes the cancel that replaced it (round 2 M3).
   - The function filters on `tenant_id = current_setting('app.tenant_id')` and requires the run to be cancelled or failed in that tenant. A caller cannot upgrade another tenant's stop (round 2 M4).
   - If the abandonment deleted the stop meanwhile, the upsert inserts a cancel.
   - Core's cancel closes the thread whatever its segment or stopped flag. The fence applies only to writes by executions (round 2 L4).
   - Any member allowed to cancel can end a lost run and free the requirement, as for any interrupted run. A lost run otherwise holds the requirement (`agent_run_one_active`) for up to 7 days, and the portal says so.

*Resuming*

7. **Only the initiator resumes** (existing endpoint and rules). The rules are:
   - same membership (G15);
   - the version must still be current and mutable;
   - a new segment and a new OBO token.

   Two refusals are added:
   - Core refuses the resume with 409 `STOP_PENDING` while any stop row for the run exists (review H1). A confirmed stop is deleted by its settle (V16), so only stops still pending or in flight remain.
   - One definer, `check_agent_run_stop`, is called with the run locked. It is **read-only**: it refuses with `STOP_PENDING` if a stop row exists and deletes nothing. It filters on `tenant_id = current_setting('app.tenant_id')` (round 2 M4; round 3 M5).
   - **An abandoned stop fails the run** (round 2 M2). When a stop reaches 8 claims that were not answered `STOPPING`, or 6 hours, the abandonment inside `claim_agent_run_cancels`:
     - locks the run first (point 3);
     - if the run is still `interrupted` / `segment_lost`, fails it and upgrades the row to a cancel, as owner (point 3);
     - otherwise only deletes the stop;
     - audits it as `agentRunStopAbandoned`.
   - **A resume that reaches a process still running an earlier segment of the thread** (possible without sticky routing, since another process may have confirmed the stop) sets that execution's stop flag and answers 409 `PREVIOUS_SEGMENT_ACTIVE` (round 3 M2). Core then returns the run to `interrupted` / `segment_lost` without counting a loss (V13 allows `running` → `interrupted`), so the initiator can resume again once that worker has returned. It is not failed, and no compensating cancel is sent.
   - Any other failed resume fails the run and compensates, as today.

   Core never resumes on its own: decision 2, and the token belongs to the initiator. The run view shows `endReason`, so the portal can offer resume or cancel.
8. **In the AI service, a resume waits for the old worker** (review H2). A resume is accepted only once the previous execution in that process has returned. Otherwise it gets 409 `PREVIOUS_SEGMENT_ACTIVE`, as in point 7.
   - The per-execution stop flag is checked before every Core call and every gateway call, not only at node boundaries. Each gateway call has a deadline (round 3 L2).
   - The token, the segment number and the stop and cancel flags are captured per execution, bound to its segment. They are never read from the shared handle. So a slow old execution can neither use the new segment's token nor end or close the new segment.
   - **Service shutdown** (SIGTERM: a deploy, a node drain, an eviction) ends each execution through its per-execution stop flag, never through the cancel event: `awaiting_resume`, `close=False`, no `complete_run` (round 2 H1). Today `RunManager.shutdown` sets the cancel event, which closes every running thread and would make the most common lost worker impossible to resume.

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
      - a resume sets `segment = :n, stopped = false WHERE segment < :n`. If no row is updated, the resume is refused with 409 `RUN_STOPPED` and nothing executes (round 3 M5).

      So a zombie can write no checkpoint once the stop has arrived (in any process) and none after the resume, and it cannot close the thread. Between the expiry and the stop's arrival it can still write, and the resume continues from those checkpoints. Point 11 keeps them free of state derived from refusals: the zombie ends at its first refused Core call without checkpointing a partial result (round 2 L5).
    - In local and test, where token signatures are not checked, a resume may advance the segment by exactly 1 (review L4).
11. **Run-level refusals end the segment without writing state** (review H3). Core answers `run_not_running`, `token_from_earlier_segment` and `run_segment_ended` with a distinct code, `RUN_NOT_ACTIVE`, instead of generic `FORBIDDEN`.
    - Every Core call site treats that code as the end of the segment, and a partial result is never checkpointed. This includes `plan` and `index_evidence` (which today swallow non-401 refusals), `_escalate` (which today records a refusal as unescalated), calls the model forwards (`graphs/common.py`) and the Verification graph (which today fails and closes).
    - `RUN_NOT_ACTIVE` (403) replaces today's 403 `FORBIDDEN` and the 429 `QUOTA_EXCEEDED` answered for `run_segment_ended` (round 2 L3).
12. **Deployment.** Until routing is sticky by thread, the AI service deploys with `strategy: Recreate`, so old pods end before new ones start (review H4; round 2 M6). A rolling update with `maxSurge=0` does not count terminating pods, and a partitioned node keeps its pod. The guarantee therefore rests on the fences in points 5, 8, 10 and 11, not on the deployment.

*Replay after resume*

13. **What a resume replays, and its limits** (review M3).
    - The graph continues from its last checkpoint. A node that was running when the worker died runs again, and its state-changing calls reuse their keys (`uuid5(thread|step|tool)`). Core answers a call it has already committed from the stored result and does not run the tool again.
    - **Segment-ending calls** (`complete_run`) put the segment into their step key. That covers the run manager's own reports (already done) and the graphs' steps: `complete|interrupted`, `complete|failed|unescalated` and `complete|completed` in Validation & Gaps, and `complete|completed` in Verification.
    - Core never replays a `complete_run` stored under an earlier segment. One whose `segment_no` differs from the run's is refused with `RUN_NOT_ACTIVE`, not `IDEMPOTENCY_KEY_REUSED`, which the graph treats as committed for other tools. An ended segment is therefore never taken as the end of the new one (round 2 L2; round 3 L3).
    - A 409 `IDEMPOTENCY_KEY_REUSED` on any other state-changing tool returns the stored result's ids (identifiers and verdicts of the caller's own run only, under tenant RLS). The graph records the call as committed, not refused, so a re-executed draft whose model text changed is not escalated twice or failed as unescalated.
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
    - Round 2 additions (L7):
      - **Graceful shutdown:** SIGTERM mid-segment leaves a `segment_lost` run that resumes from its checkpoint.
      - **Stop in another process:** a stop handled by a process other than the zombie's sets the `stopped` flag in the database.
      - **Upgrade race:** a cancel upgrade racing the settle of an in-flight stop still delivers the cancel.
      - **Sweep keeps going:** a `STOPPING` answer does not block other cancels.
      - **Abandonment:** after an abandoned stop, the resume is refused and the run is failed.
      - **Escalation:** a zombie's `_escalate` refused with `RUN_NOT_ACTIVE` records nothing as unescalated.
      - **Tenant isolation:** a cross-tenant `queue_agent_run_cancel` or `check_agent_run_stop` is refused.
    - Round 3 additions:
      - **System context:** the sweeps and the abandonment, running with no tenant context, queue their cancel.
      - **Stop confirmed elsewhere:** a zombie on process A, its stop confirmed by process B, then the resume routed to A. The answer is `PREVIOUS_SEGMENT_ACTIVE`, the run goes back to `segment_lost` with no loss counted, and a later resume succeeds.
      - **No deadlock:** a customer's cancel concurrent with the abandonment ends without a deadlock.
      - **Cancel clears the stop:** a cancel confirmed at once clears the stop; an upgrade racing the abandonment still leaves a cancel.
      - **Queued execution:** stopping an execution that never started.
      - **Abandonment timing:** under repeated `STOPPING`, only the 6-hour limit applies.
      - **Unacknowledged segment:** a start never acknowledged is failed by the expiry, not interrupted.
    - A zombie is kept alive by a test hook that blocks its gateway (model) call. "Kill the worker" alone leaves no zombie to fence.

**Alternatives.**
- *Keep today's behaviour* (fail, then start a new run). It is safe, but it repeats work and model spend, and does not meet FR-AI-03. Rejected.
- *Core resumes automatically.* The resume would act for the initiator without their action (G15), with a token minted without a request, and could loop. Rejected for now.
- *The AI service recovers threads at start-up.* This breaks decision 2, and the service holds no tokens after a restart. Rejected.
- *Liveness heartbeats.* Detection would be faster, at the cost of a write per run every few seconds and a second clock. Deferred: the deadline (≤ 30 min) is the detector.

**Security.**
- Zombies are fenced in Core (by token segment, and the run is not active while interrupted) and in checkpoints (by segment, the stopped flag and the closed check, all inside the write's own transaction).
- Stops name their segment and cannot stop a later one.
- In-process executions never share a token or a flag.
- Only the initiator resumes, and only on a current, mutable version, once no stop row remains. An abandoned stop fails the run instead.
- Without sticky routing, a stop confirmed by another process does not prove the old worker has returned. Safety rests on the fences. A resume that meets the old worker gets `PREVIOUS_SEGMENT_ACTIVE` and leaves the run resumable.
- The new definers bind the tenant, and stop rows are owner-only.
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
- `strategy: Recreate` briefly stops the AI service on every deploy until sticky routing exists. Runs that are interrupted by it resume.

**Requirement impact.** FR-AI-03 (closes the worker-kill acceptance), FR-AI-04, NFR-AVL-06/07, gate 21. Changes to `INTERNAL_TOOL_CONTRACTS.md` §5:
- expiry ends a run interrupted;
- the stop endpoint and its 409 `STOPPING`;
- `RUN_NOT_ACTIVE`;
- `STOP_PENDING`, `PREVIOUS_SEGMENT_ACTIVE` and `RUN_STOPPED`;
- the dispatch settling with (claim, kind, generation) instead of a fixed claim;
- `endReason`;
- segment-scoped `complete_run`;
- the result returned with 409 `IDEMPOTENCY_KEY_REUSED`;
- the run-wide cap.

It also changes the approved statement that the pending queue never holds an interrupted run (contract §5 and the V17 header): stop rows exist only for `segment_lost` runs.

**Consequences and work if approved.** This is local work only, too large for one PR. Proposed split:
- **R1, Core:** the migration (columns, triggers, definer functions, queue `kind`, the expiry, the 7-day and closed-version sweep), `STOP_PENDING`, segment-scoped `complete_run` replay, stop sending, and the run view. Its new expiry is behind `psc.agent-run.resume-lost-segments` (off until R2 provides the stop endpoint). `RUN_NOT_ACTIVE` moved to R2, so that Core, the AI service and its fake Core change it together (R1 plan, approved 2026-12-18). Implementation deviations recorded with R1:
  - The acknowledgement is written by psc_app through a one-column grant, which the trigger checks (running, same segment, once, value forced to `now()`), instead of an `ack_agent_run_segment` definer.
  - A fifth tenant-bound definer, `return_agent_run_to_lost`, implements point 7's `PREVIOUS_SEGMENT_ACTIVE`. It applies only to a resume of a lost segment, keeps the original loss time and counts no loss.
  - The resume trigger also enforces `STOP_PENDING` in the database.
- **R2, as implemented (2026-12-18):** Core's `toolError()` rewrote every 403 to `FORBIDDEN` and every 409 to `CONFLICT`, so R2 changes it to pass `RUN_NOT_ACTIVE` and `IDEMPOTENCY_KEY_REUSED` (with `storedResult`) through. The gate 16 and fake-Core expectations change with it.
  - `_stop_on_run_refusal` keeps treating a remaining 403 `FORBIDDEN` (`run_not_found`, `token_not_for_run`, tool-scope refusals) as the end of the segment, the conservative choice.
  - Gateway calls get a deadline through the Bedrock adapter's timeouts (disabled until B-03). The stop flag is checked before every attempt, repair and retry. The fake model gains a test-only hold.
  - **Deviation from point 10, last bullet:** local and test do not limit a resume to advancing by exactly one segment. After `PREVIOUS_SEGMENT_ACTIVE`, Core keeps the segment number it consumed (R1), so the next resume legitimately skips one. In local and test the peer is still the mTLS-pinned Core. Segments are bounded to 1–1,000,000 everywhere.
- **R2, AI service:** the stop endpoint, per-execution capture of token, segment and flags, the wait for the old worker, the checkpoint segment fence (schema change in the checkpoint database), `RUN_NOT_ACTIVE` handling in every node, and committed handling of 409 `IDEMPOTENCY_KEY_REUSED`.
- **R3:** the gate 21 AI case with PostgreSQL checkpoints, the further cases, and the contract and LLD updates.
- **R3, as implemented (2026-12-19):** `psc.agent-run.resume-lost-segments` is on by default and off in the `local | test` profile (the shared test contexts keep the deadline-fails path). The test AI service can keep its checkpoints in PostgreSQL (`testing.py init-checkpoints`, `write-kek`, `write-config --checkpoint-*`), so a restarted process reads the old threads. Gate 21's AI case covers SIGKILL (A1) and SIGTERM (A2) end to end: lost at the deadline, `STOP_PENDING` before the stop is confirmed, the stop confirmed by the restarted service, the same thread resumed from its checkpoint, the re-executed `save_draft_finding` replayed, no loss or duplicate. A worker still alive in another process (point 10's zombie) is covered by the AI service's in-process tests only, because Core reaches one AI service URL.

Each gets its own `security-reviewer` review.

**Open questions for the product owner** (decided 2026-12-17, D-20: Q1 2, Q2 7 days, Q3 no notification, Q4 `strategy: Recreate`).
- **Q1.** Is the limit of 2 lost segments per run acceptable?
- **Q2.** Is 7 days acceptable for an unresumed lost run? Within it, checkpoints stay inside the 30-day retention.
- **Q3.** Should the portal notify the initiator of a lost run? This needs the notification service, which is not built yet.
- **Q4.** Is `strategy: Recreate` for the AI service acceptable until sticky routing exists? Every deploy briefly stops the service. Runs that were running then become resumable only after their segment deadline (up to 30 minutes) and the stop round trip, because a graceful shutdown sends no `complete_run` (round 3 L5).
