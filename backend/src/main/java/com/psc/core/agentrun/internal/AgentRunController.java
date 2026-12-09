package com.psc.core.agentrun.internal;

import com.psc.core.shared.persistence.Idempotency;
import com.psc.core.shared.security.Authz;
import com.psc.core.shared.web.Bodies;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/** Agent runs of an assessment (customer listener; increment 1.6a). */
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

  AgentRunController(AgentRunService runs, Idempotency idempotency, Bodies bodies) {
    this.runs = runs;
    this.idempotency = idempotency;
    this.bodies = bodies;
  }

  @PostMapping
  @Authz("startAgentRun")
  @Transactional
  public ResponseEntity<Object> startAgentRun(
      @PathVariable UUID assessmentId,
      @RequestHeader("Idempotency-Key") UUID key,
      @RequestBody JsonNode raw) {
    NewRun body = bodies.bind(raw, NewRun.class);
    // A replay answers with the run's current state (503 if the runtime call failed).
    return runs.current(
        assessmentId,
        idempotency.execute(
            "startAgentRun:" + assessmentId,
            key,
            raw,
            HttpStatus.CREATED,
            () -> runs.start(assessmentId, body.graph(), body.requirementId())));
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
  @Transactional
  public ResponseEntity<Object> resumeAgentRun(
      @PathVariable UUID assessmentId,
      @PathVariable UUID runId,
      @RequestHeader("Idempotency-Key") UUID key,
      @RequestBody JsonNode raw) {
    bodies.bind(raw, NoFields.class);
    return runs.current(
        assessmentId,
        idempotency.execute(
            "resumeAgentRun:" + runId,
            key,
            raw,
            HttpStatus.OK,
            () -> runs.resume(assessmentId, runId)));
  }

  @PostMapping("/{runId}/cancel")
  @Authz("cancelAgentRun")
  @Transactional
  public ResponseEntity<Object> cancelAgentRun(
      @PathVariable UUID assessmentId,
      @PathVariable UUID runId,
      @RequestHeader("Idempotency-Key") UUID key,
      @RequestBody JsonNode raw) {
    bodies.bind(raw, NoFields.class);
    return idempotency.execute(
        "cancelAgentRun:" + runId, key, raw, HttpStatus.OK, () -> runs.cancel(assessmentId, runId));
  }
}
