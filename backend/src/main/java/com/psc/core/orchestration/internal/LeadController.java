package com.psc.core.orchestration.internal;

import com.psc.core.orchestration.internal.LeadService.LeadView;
import com.psc.core.shared.persistence.Idempotency;
import com.psc.core.shared.security.Authz;
import com.psc.core.shared.web.Bodies;
import jakarta.validation.constraints.NotNull;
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

/** Whether Core leads an assessment (ADR-0025 amendment 9). */
@RestController
@RequestMapping("/api/v1/assessments/{assessmentId}/ai-lead")
class LeadController {

  /** Body of setAiLead. */
  record Setting(@NotNull Boolean led) {}

  private final LeadService leads;
  private final Idempotency idempotency;
  private final Bodies bodies;

  LeadController(LeadService leads, Idempotency idempotency, Bodies bodies) {
    this.leads = leads;
    this.idempotency = idempotency;
    this.bodies = bodies;
  }

  @GetMapping
  @Authz("getAiLead")
  @Transactional(readOnly = true)
  public LeadView getAiLead(@PathVariable UUID assessmentId) {
    return leads.get(assessmentId);
  }

  @PostMapping
  @Authz("setAiLead")
  @Transactional
  public ResponseEntity<Object> setAiLead(
      @PathVariable UUID assessmentId,
      @RequestHeader("Idempotency-Key") UUID key,
      @RequestBody JsonNode raw) {
    Setting body = bodies.bind(raw, Setting.class);
    return idempotency.execute(
        "setAiLead:" + assessmentId,
        key,
        raw,
        HttpStatus.OK,
        () -> leads.set(assessmentId, body.led()));
  }
}
