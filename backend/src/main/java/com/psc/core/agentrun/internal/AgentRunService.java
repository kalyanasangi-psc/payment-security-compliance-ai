package com.psc.core.agentrun.internal;

import com.psc.core.agentrun.AgentRuntime;
import com.psc.core.agentrun.AgentRuntime.AgentRuntimeUnavailable;
import com.psc.core.agentrun.internal.persistence.AgentRunStore;
import com.psc.core.agentrun.internal.persistence.AgentRunStore.OwedCancel;
import com.psc.core.agentrun.internal.persistence.AgentRunStore.Run;
import com.psc.core.agentrun.internal.persistence.AiRecordStore;
import com.psc.core.agentrun.internal.persistence.AiRecordStore.Usage;
import com.psc.core.agentrun.internal.persistence.RunBatchStore;
import com.psc.core.audit.AuditLog;
import com.psc.core.audit.AuditOutcome;
import com.psc.core.commercial.Quota;
import com.psc.core.commercial.Quotas;
import com.psc.core.identityaccess.OboIssuer;
import com.psc.core.identityaccess.OboToken;
import com.psc.core.packregistry.PackCatalogue;
import com.psc.core.shared.security.TenantContext;
import com.psc.core.shared.security.TenantContextHolder;
import com.psc.core.shared.web.ApiException;
import com.psc.core.transition.AiProposals;
import com.psc.core.transition.VersionLookup;
import com.psc.core.transition.VersionLookup.VersionContext;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

/**
 * Starts, reads, resumes and cancels agent runs for the customer API (ADR-0003 rev 3: only Core
 * starts or resumes runs). Each start and resume mints a fresh OBO token for the run's initiating
 * principal, bound to tenant, product, assessment version, thread, graph, the graph's tools and the
 * AI service certificate. The runtime call itself is returned as a pending {@link Dispatch}: the
 * caller commits the run and then makes the call outside any transaction, so no database connection
 * is held while Core waits for the AI service (1.6b debt, fixed in 1.5c-2). The token is never
 * stored.
 */
@Service
class AgentRunService {

  private static final Logger LOG = LoggerFactory.getLogger(AgentRunService.class);

  // ADR-0003 amendment 2: lost segments are resumable only with this on (R2 provides the stop).
  private final boolean resumeLostSegments;

  private final AgentRunStore store;
  private final VersionLookup versions;
  private final PackCatalogue catalogue;
  private final AiProposals statuses;
  private final ToolCatalog tools;
  private final OboIssuer issuer;
  private final AgentRuntime runtime;
  private final AuditLog audit;
  private final TransactionTemplate independent;
  private final RunInput inputs;
  private final RunBatches batches;
  private final RunBatchStore batchStore;
  private final AiRecordStore records;
  private final Quotas quotas;
  private final AiCostMeter cost;

  /** Runs in the list. */
  private static final int LISTED = 20;

  AgentRunService(
      AgentRunStore store,
      VersionLookup versions,
      PackCatalogue catalogue,
      AiProposals statuses,
      ToolCatalog tools,
      OboIssuer issuer,
      AgentRuntime runtime,
      AuditLog audit,
      PlatformTransactionManager transactionManager,
      RunInput inputs,
      RunBatches batches,
      RunBatchStore batchStore,
      AiRecordStore records,
      Quotas quotas,
      AiCostMeter cost,
      @org.springframework.beans.factory.annotation.Value(
              "${psc.agent-run.resume-lost-segments:false}")
          boolean resumeLostSegments) {
    this.resumeLostSegments = resumeLostSegments;
    this.store = store;
    this.versions = versions;
    this.catalogue = catalogue;
    this.statuses = statuses;
    this.tools = tools;
    this.issuer = issuer;
    this.runtime = runtime;
    this.audit = audit;
    this.inputs = inputs;
    this.batches = batches;
    this.batchStore = batchStore;
    this.records = records;
    this.quotas = quotas;
    this.cost = cost;
    this.independent = new TransactionTemplate(transactionManager);
    this.independent.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
  }

  /**
   * A runtime call prepared inside a run's transaction, made by {@link #dispatch} after that
   * transaction commits. It holds the OBO token in memory only and is dispatched at most once; one
   * that is never dispatched leaves its run "running" until the segment deadline.
   */
  static final class Dispatch {

    private final Runnable call;
    private final UUID runId;
    private final UUID threadId;
    private final String action;
    private final boolean failRun;
    // The segment a start or resume opens (acknowledged after a 202, V20); 0 for a cancel.
    private final int segment;
    // The cancel queued with a customer's cancel, settled once the AI service confirms it.
    private final OwedCancel queued;
    private final AtomicBoolean used = new AtomicBoolean();

    private Dispatch(
        Runnable call,
        UUID runId,
        UUID threadId,
        String action,
        boolean failRun,
        int segment,
        OwedCancel queued) {
      this.call = call;
      this.runId = runId;
      this.threadId = threadId;
      this.action = action;
      this.failRun = failRun;
      this.segment = segment;
      this.queued = queued;
    }

    @Override
    public String toString() {
      // Never renders the call, which captures the token.
      return "Dispatch[" + action + ", run " + runId + "]";
    }
  }

  /** The run's view as of the transaction, and the runtime call to make once it has committed. */
  record Accepted(Map<String, Object> view, Dispatch dispatch) {}

  @Transactional(propagation = Propagation.MANDATORY)
  Accepted start(UUID assessmentId, String graphCode, String requirementId) {
    return start(assessmentId, graphCode, requirementId, null);
  }

  /**
   * As above with the part of the standard Core chose in an assessment it leads; null: a person
   * starts the run, and it takes in what is next.
   */
  @Transactional(propagation = Propagation.MANDATORY)
  Accepted start(
      UUID assessmentId, String graphCode, String requirementId, List<String> chosen) {
    TenantContext context = TenantContextHolder.require();
    UUID me = context.userId().orElseThrow(ApiException::unauthorized);
    UUID membership = context.membershipId().orElseThrow(ApiException::unauthorized);
    VersionContext version = visible(assessmentId);
    if (version.immutable()) {
      throw ApiException.conflict("VERSION_IMMUTABLE", "The assessment version is closed");
    }
    // The pinned pack version must still verify (ADR-0033 amendment 2).
    catalogue.version(version.packVersionId());
    Graph graph =
        Graph.byCode(graphCode)
            .orElseThrow(() -> ApiException.badRequest("INVALID_REQUEST", "Unknown graph"));
    if ((graph == Graph.VERIFICATION) != (requirementId != null)) {
      throw ApiException.badRequest(
          "INVALID_REQUEST", "A verification run, and only it, names the requirement it verifies");
    }
    if (requirementId != null && !statuses.tracks(version.versionId(), requirementId)) {
      throw ApiException.notFound();
    }
    requireRoom();
    UUID runId = UUID.randomUUID();
    UUID threadId = UUID.randomUUID();
    store.insert(
        new AgentRunStore.NewRun(
            runId,
            assessmentId,
            version.versionId(),
            version.productId(),
            threadId,
            graph.code(),
            graph.version(),
            Graph.SCOPE_TABLE_VERSION,
            requirementId,
            me,
            membership));
    List<String> batch = chosen == null ? batches.next(graph, version.versionId()) : chosen;
    if (!batch.isEmpty()) {
      batchStore.insert(runId, version.versionId(), batch);
    }
    Run created = store.byId(runId).orElseThrow();
    OboToken token =
        mint(
            context,
            me,
            membership,
            version,
            threadId,
            1,
            graph,
            created.segmentEndsAt().toInstant());
    // Identifiers only (INTERNAL_TOOL_CONTRACTS.md §5); evidence ids for Validation & Gaps.
    // Truncation is audited: a run that was not given all current evidence is visible (1.6b M1).
    RunInput.Prepared prepared = inputs.forStart(graph, version, requirementId, batch);
    Map<String, String> input = prepared.input();
    Map<String, String> started = new LinkedHashMap<>(prepared.audit());
    started.put("graph", graph.code());
    if (chosen != null) {
      started.put("led", "true");
    }
    started.put("threadId", threadId.toString());
    started.put("jti", token.jti());
    audit.record("startAgentRun", AuditOutcome.SUCCESS, "agent_run", runId.toString(), started);
    AgentRuntime.Start start =
        new AgentRuntime.Start(
            threadId, graph.code(), graph.version(), version.versionId(), input, token);
    // The runtime is called only after the run is committed (security review 1.6a M2).
    return new Accepted(
        view(store.byId(runId).orElseThrow()),
        new Dispatch(() -> runtime.start(start), runId, threadId, "startAgentRun", true, 1, null));
  }

  /** A place among the running ones, and enough money for the most this one may use. */
  private void requireRoom() {
    quotas.require(Quota.AI_RUNS, 1);
    quotas.require(Quota.AI_COST, cost.perRun());
  }

  /**
   * The answer to a start or resume, also on an idempotent replay (security review 1.6a): the run's
   * current view rather than the stored one, and 503 when the runtime call failed after commit and
   * the run was marked failed.
   */
  @Transactional(propagation = Propagation.MANDATORY)
  ResponseEntity<Object> current(UUID assessmentId, ResponseEntity<Object> answer) {
    Object body = answer.getBody();
    String runId =
        body instanceof Map<?, ?> map
            ? String.valueOf(map.get("runId"))
            : body instanceof JsonNode node ? node.path("runId").asString() : null;
    if (runId == null) {
      return answer;
    }
    Run run = runOf(assessmentId, UUID.fromString(runId));
    if ("failed".equals(run.status())) {
      throw unconfirmed();
    }
    return ResponseEntity.status(answer.getStatusCode()).body(view(run));
  }

  @Transactional(propagation = Propagation.MANDATORY)
  Map<String, Object> get(UUID assessmentId, UUID runId) {
    visible(assessmentId);
    return view(runOf(assessmentId, runId));
  }

  /** The latest runs of the current version, with what they used and what still waits. */
  @Transactional(propagation = Propagation.MANDATORY)
  List<Map<String, Object>> list(UUID assessmentId) {
    VersionContext version = visible(assessmentId);
    UUID me = TenantContextHolder.require().userId().orElse(null);
    Map<UUID, Usage> usage = records.usage(version.versionId());
    return store.latest(version.versionId(), LISTED).stream()
        .map(run -> {
          Usage used = usage.getOrDefault(run.id(), Usage.NONE);
          Map<String, Object> item = new LinkedHashMap<>();
          item.put("run", view(run));
          item.put("startedByMe", run.initiatedBy().equals(me));
          item.put("modelCalls", used.calls());
          item.put("tokensIn", used.tokensIn());
          item.put("tokensOut", used.tokensOut());
          item.put("costMicros", used.costMicros());
          item.put("openSuggestions", used.open());
          return item;
        })
        .toList();
  }

  @Transactional(propagation = Propagation.MANDATORY)
  Accepted resume(UUID assessmentId, UUID runId) {
    TenantContext context = TenantContextHolder.require();
    UUID me = context.userId().orElseThrow(ApiException::unauthorized);
    UUID membership = context.membershipId().orElseThrow(ApiException::unauthorized);
    VersionContext version = visible(assessmentId);
    Run run = store.lock(runOf(assessmentId, runId).id()).orElseThrow(ApiException::notFound);
    if (!me.equals(run.initiatedBy()) || !membership.equals(run.membershipId())) {
      // The token is minted for the initiating principal: only they resume (attribution, G15).
      throw ApiException.forbidden("RUN_NOT_INITIATOR", "Only the run's initiator may resume it");
    }
    if (!"interrupted".equals(run.status())) {
      throw ApiException.conflict("RUN_NOT_INTERRUPTED", "Only an interrupted run is resumed");
    }
    VersionContext pinned = versions.byId(run.versionId()).orElseThrow(ApiException::notFound);
    if (pinned.immutable() || !pinned.versionId().equals(version.versionId())) {
      throw ApiException.conflict("VERSION_IMMUTABLE", "The assessment version is closed");
    }
    if (outdated(run)) {
      return endOutdated(run);
    }
    // The previous segment's stop is not confirmed yet: its worker may still be running
    // (ADR-0003 amendment 2, review H1).
    if (store.stopPending(run.id())) {
      throw ApiException.conflict(
          "STOP_PENDING", "The run's previous segment is still being stopped; try again later");
    }
    Graph graph = Graph.byCode(run.graph()).orElseThrow();
    requireRoom();
    if (!store.resume(run.id())) {
      throw ApiException.conflict("RUN_NOT_INTERRUPTED", "Only an interrupted run is resumed");
    }
    Run resumed = store.byId(run.id()).orElseThrow();
    OboToken token =
        mint(
            context,
            me,
            membership,
            pinned,
            run.threadId(),
            resumed.segmentNo(),
            graph,
            resumed.segmentEndsAt().toInstant());
    audit.record(
        "resumeAgentRun",
        AuditOutcome.SUCCESS,
        "agent_run",
        run.id().toString(),
        Map.of("threadId", run.threadId().toString(), "jti", token.jti()));
    AgentRuntime.Resume resume = new AgentRuntime.Resume(run.threadId(), Map.of(), token);
    return new Accepted(
        view(store.byId(run.id()).orElseThrow()),
        new Dispatch(
            () -> runtime.resume(resume),
            run.id(),
            run.threadId(),
            "resumeAgentRun",
            true,
            resumed.segmentNo(),
            null));
  }

  /** Started with a graph version that no longer exists: it can never go on. */
  private static boolean outdated(Run run) {
    return !Graph.byCode(run.graph()).orElseThrow().version().equals(run.graphVersion());
  }

  /**
   * Ends an interrupted run of an earlier graph version instead of resuming it, and has the AI
   * service forget its thread. Its proposals and their reviews stay; a new run skips what is
   * decided. The caller learns the reason from {@link #refuseOutdated} once this has committed.
   */
  private Accepted endOutdated(Run run) {
    if (!store.setStatus(run.id(), Set.of("interrupted"), "failed")) {
      throw ApiException.conflict("RUN_NOT_INTERRUPTED", "Only an interrupted run is resumed");
    }
    OwedCancel queued = store.queueCancel(run.id(), run.threadId());
    audit.record(
        "resumeAgentRun",
        AuditOutcome.FAILURE,
        "agent_run",
        run.id().toString(),
        Map.of("reason", "graph_version_changed", "runFailed", "true"));
    UUID thread = run.threadId();
    return new Accepted(
        view(store.byId(run.id()).orElseThrow()),
        new Dispatch(
            () -> runtime.cancel(thread), run.id(), thread, "cancelAgentRun", false, 0, queued));
  }

  /** The answer to a resume, also on a replay; an outdated run is answered with its own state. */
  @Transactional(propagation = Propagation.MANDATORY)
  ResponseEntity<Object> resumed(UUID assessmentId, UUID runId, ResponseEntity<Object> answer) {
    Run run = runOf(assessmentId, runId);
    return "failed".equals(run.status()) && outdated(run)
        ? ResponseEntity.status(HttpStatus.CONFLICT).body(view(run))
        : current(assessmentId, answer);
  }

  /** Outside the transaction that ended the run, so that its end stays. */
  static ResponseEntity<Object> refuseOutdated(ResponseEntity<Object> answer) {
    if (answer.getStatusCode() == HttpStatus.CONFLICT) {
      throw ApiException.conflict(
          "GRAPH_VERSION_CHANGED",
          "The platform was updated since the run started; it has ended, start a new one");
    }
    return answer;
  }

  @Transactional(propagation = Propagation.MANDATORY)
  Accepted cancel(UUID assessmentId, UUID runId) {
    visible(assessmentId);
    Run run = store.lock(runOf(assessmentId, runId).id()).orElseThrow(ApiException::notFound);
    if (!run.active()) {
      throw ApiException.conflict("RUN_ENDED", "The run has already ended");
    }
    store.setStatus(run.id(), Set.of("running", "interrupted"), "cancelled");
    // Queued with the cancellation, before the dispatch (V20): it supersedes a pending stop, and
    // the dispatch clears it once the AI service confirms; otherwise the sweep retries it.
    OwedCancel queued = store.queueCancel(run.id(), run.threadId());
    audit.record(
        "cancelAgentRun",
        AuditOutcome.SUCCESS,
        "agent_run",
        run.id().toString(),
        Map.of("threadId", run.threadId().toString()));
    // Best effort, after commit: tool calls of a cancelled run are refused by Core whatever the
    // runtime does, so a runtime failure never undoes the cancellation; it is audited.
    UUID thread = run.threadId();
    return new Accepted(
        view(store.byId(run.id()).orElseThrow()),
        new Dispatch(
            () -> runtime.cancel(thread), run.id(), thread, "cancelAgentRun", false, 0, queued));
  }

  private OboToken mint(
      TenantContext context,
      UUID me,
      UUID membership,
      VersionContext version,
      UUID threadId,
      int segment,
      Graph graph,
      Instant endsAt) {
    List<String> granted = tools.toolsFor(graph);
    String thumbprint;
    try {
      thumbprint = runtime.certificateThumbprint();
    } catch (AgentRuntimeUnavailable e) {
      // Nothing is committed: the transaction rolls back.
      throw unavailable();
    }
    return issuer.mint(
        new OboIssuer.Grant(
            context.tenantId(),
            me,
            membership,
            Set.of(version.productId()),
            version.versionId(),
            threadId,
            segment,
            graph.code(),
            granted,
            thumbprint,
            endsAt));
  }

  /**
   * Makes a runtime call whose run has been committed. It must run outside any transaction, so that
   * no database connection is held while Core waits for the AI service; it refuses otherwise. When
   * the runtime is unavailable, a start or resume marks the run failed and audits it in a fresh
   * transaction (no orphan running row; 503), while a failed cancel is only audited (the
   * cancellation stands). After a failed start or resume the runtime is also asked, best effort, to
   * cancel the thread, again outside any transaction: the request may have reached the AI service
   * even though its answer did not reach Core, and a run Core marked failed must not keep running
   * there with a live token (security review 1.6b M1). This is a cancel, never a retry. That
   * cancel, and a customer's cancel the runtime did not confirm, is also queued durably (V17) in a
   * short transaction of its own, so the expiry sweep retries it until the AI service confirms it.
   */
  void dispatch(Dispatch dispatch) {
    if (TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException("The AI runtime is called only outside a transaction");
    }
    if (!dispatch.used.compareAndSet(false, true)) {
      // Core never retries a start or resume, nor sends a token twice.
      throw new IllegalStateException("A runtime call is dispatched once");
    }
    try {
      dispatch.call.run();
    } catch (AgentRuntimeUnavailable e) {
      if (resumeLostSegments
          && "resumeAgentRun".equals(dispatch.action)
          && e.conflict()
          && PREVIOUS_SEGMENT_ACTIVE.equals(e.code())
          && previousSegmentActive(dispatch)) {
        throw ApiException.conflict(
            PREVIOUS_SEGMENT_ACTIVE,
            "The run's previous segment is still running in the AI service; try again later");
      }
      // The cancel owed for the run, once it is ended (failed here, or cancelled by the call that
      // just failed); a customer's cancel was queued with the cancellation.
      AtomicReference<OwedCancel> owed = new AtomicReference<>(dispatch.queued);
      AtomicBoolean ended = new AtomicBoolean(!dispatch.failRun);
      boolean recorded = false;
      try {
        independent.executeWithoutResult(s -> {
          Map<String, String> details = new LinkedHashMap<>();
          // A 409 means the AI service refused the thread (already known, or cancelled before the
          // start arrived): recorded as such, handled like any other failure, never retried.
          details.put("reason", e.conflict() ? "runtime_conflict" : "runtime_unavailable");
          if (dispatch.failRun) {
            // False when the run already left "running" (completed, interrupted or cancelled).
            boolean failed = store.setStatus(dispatch.runId, Set.of("running"), "failed");
            details.put("runFailed", String.valueOf(failed));
            ended.set(failed);
            if (failed) {
              // Queued in the same transaction that failed the run (V20: only a run ended in this
              // transaction may be queued), so the expiry sweep retries it if not confirmed.
              owed.set(store.queueCancel(dispatch.runId, dispatch.threadId));
            }
          }
          audit.record(
              dispatch.action,
              AuditOutcome.FAILURE,
              "agent_run",
              dispatch.runId.toString(),
              details);
        });
        recorded = true;
      } finally {
        // Also when the failure could not be recorded (state unknown): the AI service must not
        // keep the thread (security review 1.5c-2 L1). Not when the run left "running" by itself
        // (completed, interrupted or cancelled): an interrupted thread stays resumable. The
        // recording failure itself still propagates.
        if (dispatch.failRun
            && (!recorded || ended.get())
            && compensate(dispatch.threadId)
            && recorded
            && owed.get() != null) {
          settleConfirmed(owed.get());
        }
      }
      if (dispatch.failRun) {
        throw unconfirmed();
      }
      return;
    }
    if (dispatch.failRun) {
      acknowledge(dispatch);
    } else if (dispatch.queued != null) {
      settleConfirmed(dispatch.queued);
    }
  }

  static final String PREVIOUS_SEGMENT_ACTIVE = "PREVIOUS_SEGMENT_ACTIVE";

  /**
   * A resume reached an AI service process still running an earlier segment of the thread (possible
   * without sticky routing): the run goes back to interrupted as lost, without counting a loss and
   * without a cancel, so the initiator can resume again once that worker has returned (ADR-0003
   * amendment 2, round 3 M2).
   */
  private boolean previousSegmentActive(Dispatch dispatch) {
    try {
      return Boolean.TRUE.equals(
          independent.execute(s -> {
            // Only a resume of a lost segment, not yet acknowledged (V20 checks it); anything else
            // takes the ordinary failure path below (review R1 M1).
            if (!store.returnToLost(dispatch.runId, dispatch.segment)) {
              return false;
            }
            audit.record(
                dispatch.action,
                AuditOutcome.FAILURE,
                "agent_run",
                dispatch.runId.toString(),
                Map.of("reason", "previous_segment_active", "runReturnedToLost", "true"));
            return true;
          }));
    } catch (DataAccessException | TransactionException e) {
      // Not returned: the ordinary failure path fails the run and compensates (review R1 L4).
      LOG.warn(
          "Could not return thread {} to lost ({})",
          dispatch.threadId,
          e.getClass().getSimpleName());
      return false;
    }
  }

  /**
   * Records that the AI service accepted the segment (V20): only an acknowledged segment becomes
   * resumable when its worker is lost. Best effort: without it the segment fails at its deadline,
   * as before.
   */
  private void acknowledge(Dispatch dispatch) {
    try {
      independent.executeWithoutResult(s -> store.acknowledge(dispatch.runId, dispatch.segment));
    } catch (DataAccessException | TransactionException acknowledging) {
      LOG.warn(
          "Could not record the acknowledgement of thread {} ({})",
          dispatch.threadId,
          acknowledging.getClass().getSimpleName());
    }
  }

  /** Clears a queued cancel the AI service has just confirmed (fenced by claim and generation). */
  private void settleConfirmed(OwedCancel queued) {
    try {
      independent.executeWithoutResult(s -> store.settleCancels(List.of(queued), List.of()));
    } catch (DataAccessException | TransactionException settling) {
      // The cancel stays queued and is sent again after its lease (idempotent at the AI service).
      LOG.warn(
          "Could not clear the confirmed cancel of thread {} ({})",
          queued.threadId(),
          settling.getClass().getSimpleName());
    }
  }

  /**
   * Asks the AI service, best effort, to cancel a thread whose run Core has ended; outside any
   * transaction (refuses otherwise). False when the runtime did not confirm it: Core refuses the
   * thread's tool calls (run ended) either way.
   */
  boolean compensate(UUID threadId) {
    if (TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException("The AI runtime is called only outside a transaction");
    }
    try {
      runtime.cancel(threadId);
      return true;
    } catch (AgentRuntimeUnavailable ignored) {
      return false;
    }
  }

  private VersionContext visible(UUID assessmentId) {
    VersionContext version = versions.current(assessmentId).orElseThrow(ApiException::notFound);
    if (!TenantContextHolder.require().canAccessProduct(version.productId())) {
      throw ApiException.notFound();
    }
    return version;
  }

  private Run runOf(UUID assessmentId, UUID runId) {
    Run run = store.byId(runId).orElseThrow(ApiException::notFound);
    if (!run.assessmentId().equals(assessmentId)) {
      throw ApiException.notFound();
    }
    return run;
  }

  private static ApiException unavailable() {
    return new ApiException(
        HttpStatus.SERVICE_UNAVAILABLE,
        "AI_RUNTIME_UNAVAILABLE",
        "The AI runtime is not available; no run was started");
  }

  /** The runtime did not confirm a committed start or resume; the run was marked failed. */
  private static ApiException unconfirmed() {
    return new ApiException(
        HttpStatus.SERVICE_UNAVAILABLE,
        "AI_RUNTIME_UNAVAILABLE",
        "The AI runtime did not confirm the request; the run was stopped");
  }

  static Map<String, Object> view(Run run) {
    Map<String, Object> view = new LinkedHashMap<>();
    view.put("runId", run.id().toString());
    view.put("assessmentId", run.assessmentId().toString());
    view.put("assessmentVersionId", run.versionId().toString());
    view.put("graph", run.graph());
    view.put("graphVersion", run.graphVersion());
    view.put("requirementId", run.subjectRequirementId());
    view.put("status", run.status());
    view.put("initiatedBy", run.initiatedBy().toString());
    view.put("toolCalls", run.toolCalls());
    view.put("segmentNo", run.segmentNo());
    view.put("segmentEndsAt", run.segmentEndsAt().toInstant().toString());
    view.put("createdAt", run.createdAt().toInstant().toString());
    view.put("endedAt", run.endedAt() == null ? null : run.endedAt().toInstant().toString());
    // Requirements the last ended segment left without human review, as the AI service reported
    // them (identifiers only, V14); null while the current segment has not reported.
    view.put("unreviewedRequirements", run.unreviewedRequirements());
    // Why the current segment ended interrupted (V20): segment_lost means its AI worker was lost
    // and the initiator may resume it; pre-V20 interruptions read as reported.
    view.put(
        "endReason",
        "interrupted".equals(run.status()) && run.endReason() == null
            ? "reported"
            : run.endReason());
    view.put("segmentsLost", run.segmentsLost());
    return view;
  }
}
