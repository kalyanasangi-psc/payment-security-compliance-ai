package com.psc.core.evidence.internal;

import com.psc.core.evidence.internal.EvidencePlanService.PlanPage;
import com.psc.core.shared.persistence.Idempotency;
import com.psc.core.shared.security.Authz;
import com.psc.core.shared.web.Bodies;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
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
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/** The evidence plan of an assessment (FR-EVP-01/02). */
@RestController
@RequestMapping("/api/v1")
class EvidencePlanController {

  /** Body of assignEvidencePlanEntry. */
  record Assignment(UUID ownerUserId, @Size(min = 1, max = 128) String targetComponent) {}

  private final EvidencePlanService plans;
  private final Idempotency idempotency;
  private final Bodies bodies;

  EvidencePlanController(EvidencePlanService plans, Idempotency idempotency, Bodies bodies) {
    this.plans = plans;
    this.idempotency = idempotency;
    this.bodies = bodies;
  }

  @GetMapping("/assessments/{assessmentId}/evidence-plan")
  @Authz("listEvidencePlan")
  @Transactional(readOnly = true)
  public PlanPage listEvidencePlan(
      @PathVariable UUID assessmentId,
      @RequestParam(required = false) @Size(max = 128) String requirementId,
      @RequestParam(required = false) @Pattern(regexp = "^(planned|cancelled)$") String state,
      @RequestParam(required = false) Integer limit,
      @RequestParam(required = false) String cursor) {
    return plans.list(assessmentId, requirementId, state, limit, cursor);
  }

  @PostMapping("/evidence-plan-entries/{evidencePlanEntryId}/assignment")
  @Authz("assignEvidencePlanEntry")
  @Transactional
  public ResponseEntity<Object> assignEvidencePlanEntry(
      @PathVariable UUID evidencePlanEntryId,
      @RequestHeader("Idempotency-Key") UUID key,
      @RequestHeader("If-Match") String ifMatch,
      @RequestBody JsonNode raw) {
    Assignment body = bodies.bind(raw, Assignment.class);
    plans.requireVisible(evidencePlanEntryId);
    return idempotency.execute(
        "assignEvidencePlanEntry:" + evidencePlanEntryId,
        key,
        Map.of("ifMatch", ifMatch, "request", raw),
        HttpStatus.OK,
        () ->
            plans.assign(evidencePlanEntryId, ifMatch, body.ownerUserId(), body.targetComponent()));
  }
}
