package com.psc.core.agentrun.internal;

import com.psc.core.shared.persistence.Idempotency;
import com.psc.core.shared.security.Authz;
import com.psc.core.shared.web.Bodies;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/**
 * Agent runs of an assessment (customer listener; increment 1.6a). Start, resume and cancel commit
 * the run, its audit and the idempotency record in one transaction, and only then call the AI
 * runtime, outside any transaction: the request holds no database connection while it waits for the
 * AI service (1.5c-2).
 */
@RestController
@RequestMapping("/api/v1/assessments/{assessmentId}/agent-runs")
class AgentRunController {

  /** Body of startAgentRun. */
  record NewRun(
      @NotNull
          @Pattern(
              regexp =
                  "discovery|scoping_applicability|planning_collection|validation_gaps"
                      + "|verification|reporting")
          String graph,
      @Pattern(regexp = "[A-Za-z0-9][A-Za-z0-9._:-]{0,127}") String requirementId) {}

  /** Empty body of resume and cancel. */
  record NoFields() {}

  private final AgentRunService runs;
  private final Idempotency idempotency;
  private final Bodies bodies;
  private final TransactionTemplate transactions;

  AgentRunController(
      AgentRunService runs,
      Idempotency idempotency,
      Bodies bodies,
      PlatformTransactionManager transactionManager) {
    this.runs = runs;
    this.idempotency = idempotency;
    this.bodies = bodies;
    this.transactions = new TransactionTemplate(transactionManager);
  }

  @PostMapping
  @Authz("startAgentRun")
  public ResponseEntity<Object> startAgentRun(
      @PathVariable UUID assessmentId,
      @RequestHeader("Idempotency-Key") UUID key,
      @RequestBody JsonNode raw) {
    NewRun body = bodies.bind(raw, NewRun.class);
    // A replay answers with the run's current state (503 if the runtime call failed).
    return commitThenDispatch(pending ->
        runs.current(
            assessmentId,
            idempotency.execute(
                "startAgentRun:" + assessmentId,
                key,
                raw,
                HttpStatus.CREATED,
                () ->
                    pending(
                        pending, runs.start(assessmentId, body.graph(), body.requirementId())))));
  }

  @GetMapping
  @Authz("listAgentRuns")
  @Transactional(readOnly = true)
  public Map<String, Object> listAgentRuns(@PathVariable UUID assessmentId) {
    return Map.of("items", runs.list(assessmentId));
  }

  @GetMapping("/{runId}")
  @Authz("getAgentRun")
  @Transactional(readOnly = true)
  public Map<String, Object> getAgentRun(
      @PathVariable UUID assessmentId, @PathVariable UUID runId) {
    return runs.get(assessmentId, runId);
  }

  @PostMapping("/{runId}/resume")
  @Authz("resumeAgentRun")
  public ResponseEntity<Object> resumeAgentRun(
      @PathVariable UUID assessmentId,
      @PathVariable UUID runId,
      @RequestHeader("Idempotency-Key") UUID key,
      @RequestBody JsonNode raw) {
    bodies.bind(raw, NoFields.class);
    return AgentRunService.refuseOutdated(
        commitThenDispatch(pending ->
            runs.resumed(
                assessmentId,
                runId,
                idempotency.execute(
                    "resumeAgentRun:" + runId,
                    key,
                    raw,
                    HttpStatus.OK,
                    () -> pending(pending, runs.resume(assessmentId, runId))))));
  }

  @PostMapping("/{runId}/cancel")
  @Authz("cancelAgentRun")
  public ResponseEntity<Object> cancelAgentRun(
      @PathVariable UUID assessmentId,
      @PathVariable UUID runId,
      @RequestHeader("Idempotency-Key") UUID key,
      @RequestBody JsonNode raw) {
    bodies.bind(raw, NoFields.class);
    return commitThenDispatch(pending ->
        idempotency.execute(
            "cancelAgentRun:" + runId,
            key,
            raw,
            HttpStatus.OK,
            () -> pending(pending, runs.cancel(assessmentId, runId))));
  }

  /**
   * Runs {@code work} in one transaction and, once it has committed, the runtime call it left
   * pending, outside any transaction. An idempotent replay leaves none: the runtime is called once
   * per accepted request. If the transaction rolls back nothing is dispatched.
   */
  private ResponseEntity<Object> commitThenDispatch(
      Function<AtomicReference<AgentRunService.Dispatch>, ResponseEntity<Object>> work) {
    AtomicReference<AgentRunService.Dispatch> pending = new AtomicReference<>();
    ResponseEntity<Object> answer = transactions.execute(status -> work.apply(pending));
    AgentRunService.Dispatch dispatch = pending.get();
    if (dispatch != null) {
      runs.dispatch(dispatch);
    }
    return answer;
  }

  private static Object pending(
      AtomicReference<AgentRunService.Dispatch> pending, AgentRunService.Accepted accepted) {
    pending.set(accepted.dispatch());
    return accepted.view();
  }
}
