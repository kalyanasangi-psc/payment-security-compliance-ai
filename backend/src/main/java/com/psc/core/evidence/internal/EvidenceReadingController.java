package com.psc.core.evidence.internal;

import com.psc.core.evidence.internal.EvidenceReadingService.Answers;
import com.psc.core.evidence.internal.EvidenceReadingService.CollectedViews;
import com.psc.core.evidence.internal.EvidenceReadingService.ContentView;
import com.psc.core.evidence.internal.EvidenceReadingService.RequirementEvidence;
import com.psc.core.evidence.internal.EvidenceReadingService.ScanViews;
import com.psc.core.shared.persistence.Idempotency;
import com.psc.core.shared.security.Authz;
import com.psc.core.shared.web.ApiException;
import com.psc.core.shared.web.Bodies;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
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
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/** Reading evidence and recording what it shows (ADR-0025 amendment 2). */
@RestController
@RequestMapping("/api/v1")
class EvidenceReadingController {

  /** Body of recordEvidenceFacts. */
  record NewReading(
      @NotNull @Min(1) Integer evidenceVersion,
      @NotNull @Pattern(regexp = "^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$") String definitionId,
      @NotNull LocalDate evidenceDate,
      @NotNull @Size(min = 1, max = 3)
          List<@NotNull @Pattern(regexp = "document_review|configuration_evidence|test") String>
              procedureTypes,
      @NotNull @Size(min = 1, max = 50) Map<String, @NotNull JsonNode> answers,
      UUID suggestionId,
      UUID assessmentId) {}

  private final EvidenceReadingService readings;
  private final Idempotency idempotency;
  private final Bodies bodies;

  EvidenceReadingController(
      EvidenceReadingService readings, Idempotency idempotency, Bodies bodies) {
    this.readings = readings;
    this.idempotency = idempotency;
    this.bodies = bodies;
  }

  @GetMapping("/evidence/records/{evidenceId}/content")
  @Authz("getEvidenceContent")
  @Transactional
  public ResponseEntity<ContentView> getEvidenceContent(
      @PathVariable UUID evidenceId, @RequestParam(defaultValue = "1") int page) {
    if (page < 1) {
      throw ApiException.badRequest("INVALID_REQUEST", "The page is not valid");
    }
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(readings.content(evidenceId, page));
  }

  @GetMapping("/assessments/{assessmentId}/requirements/{requirementId}/evidence")
  @Authz("listRequirementEvidence")
  @Transactional(readOnly = true)
  public RequirementEvidence listRequirementEvidence(
      @PathVariable UUID assessmentId, @PathVariable String requirementId) {
    return readings.ofRequirement(assessmentId, requirementId);
  }

  @GetMapping("/assessments/{assessmentId}/requirements/{requirementId}/collected-answers")
  @Authz("listCollectedAnswers")
  @Transactional
  public CollectedViews listCollectedAnswers(
      @PathVariable UUID assessmentId, @PathVariable String requirementId) {
    return readings.collectedAnswers(assessmentId, requirementId);
  }

  @GetMapping("/evidence/records/{evidenceId}/scan-results")
  @Authz("getScanResults")
  @Transactional
  public ScanViews getScanResults(@PathVariable UUID evidenceId) {
    return readings.scans(evidenceId);
  }

  @PostMapping("/evidence/records/{evidenceId}/readings")
  @Authz("recordEvidenceFacts")
  @Transactional
  public ResponseEntity<Object> recordEvidenceFacts(
      @PathVariable UUID evidenceId,
      @RequestHeader("Idempotency-Key") UUID key,
      @RequestBody JsonNode raw) {
    NewReading body = bodies.bind(raw, NewReading.class);
    return idempotency.execute(
        "recordEvidenceFacts:" + evidenceId,
        key,
        raw,
        HttpStatus.CREATED,
        () ->
            readings.record(
                evidenceId,
                body.assessmentId(),
                new Answers(
                    body.evidenceVersion(),
                    body.definitionId(),
                    body.evidenceDate(),
                    body.procedureTypes(),
                    body.answers(),
                    body.suggestionId())));
  }
}
