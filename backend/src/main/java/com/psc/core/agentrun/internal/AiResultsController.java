package com.psc.core.agentrun.internal;

import com.psc.core.agentrun.internal.AiResultsService.Results;
import com.psc.core.shared.persistence.Idempotency;
import com.psc.core.shared.security.Authz;
import com.psc.core.shared.web.Bodies;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.CacheControl;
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

/** What the AI said about a requirement, and which AI runs here (ADR-0004 amendment 2). */
@RestController
@RequestMapping("/api/v1")
class AiResultsController {

  /** Empty body of rejectAiSuggestion. */
  record NoFields() {}

  /** {@code off}, {@code simulated} (no provider is called) or {@code real}. */
  record Status(String mode) {}

  private static final Set<String> MODES = Set.of("off", "simulated", "real");

  private final AiResultsService results;
  private final Idempotency idempotency;
  private final Bodies bodies;
  private final String mode;

  AiResultsController(
      AiResultsService results,
      Idempotency idempotency,
      Bodies bodies,
      @Value("${psc.agent-runtime.url:}") String url,
      @Value("${psc.agent-runtime.mode:}") String mode) {
    this.results = results;
    this.idempotency = idempotency;
    this.bodies = bodies;
    // Unless the start says otherwise, a connected AI service counts as one with a real model.
    this.mode = mode.isBlank() ? (url.isBlank() ? "off" : "real") : mode;
    if (!MODES.contains(this.mode)) {
      throw new IllegalStateException("psc.agent-runtime.mode must be off, simulated or real");
    }
  }

  @GetMapping("/ai-status")
  @Authz("getAiStatus")
  public Status getAiStatus() {
    return new Status(mode);
  }

  @GetMapping("/assessments/{assessmentId}/requirements/{requirementId}/ai-results")
  @Authz("listAiResults")
  @Transactional(readOnly = true)
  public ResponseEntity<Results> listAiResults(
      @PathVariable UUID assessmentId, @PathVariable String requirementId) {
    // Holds passages of evidence.
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(results.ofRequirement(assessmentId, requirementId));
  }

  @PostMapping("/ai-suggestions/{suggestionId}/reject")
  @Authz("rejectAiSuggestion")
  @Transactional
  public ResponseEntity<Object> rejectAiSuggestion(
      @PathVariable UUID suggestionId,
      @RequestHeader("Idempotency-Key") UUID key,
      @RequestBody JsonNode raw) {
    bodies.bind(raw, NoFields.class);
    return idempotency.execute(
        "rejectAiSuggestion:" + suggestionId,
        key,
        raw,
        HttpStatus.OK,
        () -> results.reject(suggestionId));
  }
}
