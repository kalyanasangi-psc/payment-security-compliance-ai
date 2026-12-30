package com.psc.core.evidence.internal;

import com.psc.core.evidence.internal.SharedEvidenceService.SharedView;
import com.psc.core.evidence.internal.persistence.SharedEvidenceStore.Decision;
import com.psc.core.shared.persistence.Idempotency;
import com.psc.core.shared.security.Authz;
import com.psc.core.shared.web.Bodies;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.List;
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

/** Evidence offered to an assessment of another standard (FR-MULTI-02/03, ADR-0035). */
@RestController
@RequestMapping("/api/v1")
class SharedEvidenceController {

  /** Body of offerEvidence. */
  record NewOffer(
      @NotNull @Min(1) Integer evidenceVersion,
      @NotNull UUID assessmentId,
      @NotNull @Pattern(regexp = "^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$") String definitionId) {}

  /** Body of decideSharedEvidence. */
  record NewDecision(
      @NotNull Boolean accept,
      @NotNull Boolean scopeFits,
      @NotNull Boolean ageFits,
      @NotNull Boolean methodFits,
      @NotNull Boolean coverageFits,
      @Size(min = 1, max = 2000) @Pattern(regexp = "(?s).*\\S.*") String comment) {}

  /** Body of withdrawSharedEvidence. */
  record Withdrawal(@NotBlank @Size(max = 2000) String reason) {}

  record Offers(List<SharedView> items) {

    Offers {
      items = List.copyOf(items);
    }
  }

  private final SharedEvidenceService shared;
  private final Idempotency idempotency;
  private final Bodies bodies;

  SharedEvidenceController(SharedEvidenceService shared, Idempotency idempotency, Bodies bodies) {
    this.shared = shared;
    this.idempotency = idempotency;
    this.bodies = bodies;
  }

  @GetMapping("/assessments/{assessmentId}/shared-evidence")
  @Authz("listSharedEvidence")
  @Transactional(readOnly = true)
  public Offers listSharedEvidence(@PathVariable UUID assessmentId) {
    return new Offers(shared.list(assessmentId));
  }

  @PostMapping("/evidence/records/{evidenceId}/offers")
  @Authz("offerEvidence")
  @Transactional
  public ResponseEntity<Object> offerEvidence(
      @PathVariable UUID evidenceId,
      @RequestHeader("Idempotency-Key") UUID key,
      @RequestBody JsonNode raw) {
    NewOffer body = bodies.bind(raw, NewOffer.class);
    return idempotency.execute(
        "offerEvidence:" + evidenceId,
        key,
        raw,
        HttpStatus.CREATED,
        () ->
            shared.offer(
                evidenceId, body.evidenceVersion(), body.assessmentId(), body.definitionId()));
  }

  @PostMapping("/shared-evidence/{sharedEvidenceId}/decision")
  @Authz("decideSharedEvidence")
  @Transactional
  public SharedView decideSharedEvidence(
      @PathVariable UUID sharedEvidenceId,
      @RequestHeader("If-Match") String ifMatch,
      @RequestBody JsonNode raw) {
    NewDecision body = bodies.bind(raw, NewDecision.class);
    return shared.decide(
        sharedEvidenceId,
        ifMatch,
        new Decision(
            body.accept(),
            body.scopeFits(),
            body.ageFits(),
            body.methodFits(),
            body.coverageFits(),
            body.comment()));
  }

  @PostMapping("/shared-evidence/{sharedEvidenceId}/withdrawal")
  @Authz("withdrawSharedEvidence")
  @Transactional
  public SharedView withdrawSharedEvidence(
      @PathVariable UUID sharedEvidenceId,
      @RequestHeader("If-Match") String ifMatch,
      @RequestBody JsonNode raw) {
    return shared.withdraw(sharedEvidenceId, ifMatch, bodies.bind(raw, Withdrawal.class).reason());
  }
}
