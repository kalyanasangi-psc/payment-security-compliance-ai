package com.psc.core.agentrun.internal;

import com.psc.core.agentrun.AgentRuntime;
import com.psc.core.agentrun.AgentRuntime.AgentRuntimeUnavailable;
import com.psc.core.agentrun.internal.persistence.AgentRunStore;
import com.psc.core.agentrun.internal.persistence.AgentRunStore.Run;
import com.psc.core.audit.AuditLog;
import com.psc.core.audit.AuditOutcome;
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
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

/**
 * Starts, reads, resumes and cancels agent runs for the customer API (ADR-0003 rev 3: only Core
 * starts or resumes runs). Each start and resume mints a fresh OBO token for the run's initiating
 * principal, bound to tenant, product, assessment version, thread, graph, the graph's tools and the
 * AI service certificate, and hands it to the runtime port after the run is committed; the token is
 * never stored.
 */
@Service
class AgentRunService {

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
      RunInput inputs) {
    this.store = store;
    this.versions = versions;
    this.catalogue = catalogue;
    this.statuses = statuses;
    this.tools = tools;
    this.issuer = issuer;
    this.runtime = runtime;
    this.audit = audit;
    this.inputs = inputs;
    this.independent = new TransactionTemplate(transactionManager);
    this.independent.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
  }

  @Transactional(propagation = Propagation.MANDATORY)
  Map<String, Object> start(UUID assessmentId, String graphCode, String requirementId) {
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
            Graph.GRAPH_VERSION,
            Graph.SCOPE_TABLE_VERSION,
            requirementId,
            me,
            membership));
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
    RunInput.Prepared prepared = inputs.forStart(graph, version, requirementId);
    Map<String, String> input = prepared.input();
    Map<String, String> started = new LinkedHashMap<>(prepared.audit());
    started.put("graph", graph.code());
    started.put("threadId", threadId.toString());
    started.put("jti", token.jti());
    audit.record("startAgentRun", AuditOutcome.SUCCESS, "agent_run", runId.toString(), started);
    AgentRuntime.Start start =
        new AgentRuntime.Start(
            threadId, graph.code(), Graph.GRAPH_VERSION, version.versionId(), input, token);
    // The runtime is called only after the run is committed (security review 1.6a M2).
    afterCommit(() -> runtime.start(start), runId, threadId, "startAgentRun", true);
    return view(store.byId(runId).orElseThrow());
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
      throw unavailable();
    }
    return ResponseEntity.status(answer.getStatusCode()).body(view(run));
  }

  @Transactional(propagation = Propagation.MANDATORY)
  Map<String, Object> get(UUID assessmentId, UUID runId) {
    visible(assessmentId);
    return view(runOf(assessmentId, runId));
  }

  @Transactional(propagation = Propagation.MANDATORY)
  Map<String, Object> resume(UUID assessmentId, UUID runId) {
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
    Graph graph = Graph.byCode(run.graph()).orElseThrow();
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
    afterCommit(() -> runtime.resume(resume), run.id(), run.threadId(), "resumeAgentRun", true);
    return view(store.byId(run.id()).orElseThrow());
  }

  @Transactional(propagation = Propagation.MANDATORY)
  Map<String, Object> cancel(UUID assessmentId, UUID runId) {
    visible(assessmentId);
    Run run = store.lock(runOf(assessmentId, runId).id()).orElseThrow(ApiException::notFound);
    if (!run.active()) {
      throw ApiException.conflict("RUN_ENDED", "The run has already ended");
    }
    store.setStatus(run.id(), Set.of("running", "interrupted"), "cancelled");
    audit.record(
        "cancelAgentRun",
        AuditOutcome.SUCCESS,
        "agent_run",
        run.id().toString(),
        Map.of("threadId", run.threadId().toString()));
    // Best effort, after commit: tool calls of a cancelled run are refused by Core whatever the
    // runtime does, so a runtime failure never undoes the cancellation; it is audited.
    UUID thread = run.threadId();
    afterCommit(() -> runtime.cancel(thread), run.id(), thread, "cancelAgentRun", false);
    return view(store.byId(run.id()).orElseThrow());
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
   * Runs {@code call} after the current transaction commits. When the runtime is unavailable, a
   * start or resume marks the run failed and audits it (no orphan running row; 503), while a failed
   * cancel is only audited (the cancellation stands). After a failed start or resume the runtime is
   * also asked, best effort, to cancel the thread: the request may have reached the AI service even
   * though its answer did not reach Core, and a run Core marked failed must not keep running there
   * with a live token (security review 1.6b M1). This is a cancel, never a retry.
   */
  private void afterCommit(
      Runnable call, UUID runId, UUID threadId, String action, boolean failRun) {
    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
          @Override
          public void afterCommit() {
            try {
              call.run();
            } catch (AgentRuntimeUnavailable e) {
              independent.executeWithoutResult(s -> {
                if (failRun) {
                  store.setStatus(runId, Set.of("running"), "failed");
                }
                audit.record(
                    action,
                    AuditOutcome.FAILURE,
                    "agent_run",
                    runId.toString(),
                    Map.of("reason", "runtime_unavailable"));
              });
              if (failRun) {
                try {
                  runtime.cancel(threadId);
                } catch (AgentRuntimeUnavailable ignored) {
                  // Best effort: Core refuses the thread's tool calls (run failed) either way.
                }
                throw unavailable();
              }
            }
          }
        });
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
    return view;
  }
}
