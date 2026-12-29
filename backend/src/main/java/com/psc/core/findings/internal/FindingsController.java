package com.psc.core.findings.internal;

import com.psc.core.findings.internal.RemediationService.Changes;
import com.psc.core.findings.internal.RemediationService.Findings;
import com.psc.core.findings.internal.RemediationService.OwnerView;
import com.psc.core.findings.internal.RemediationService.RemediationDetail;
import com.psc.core.findings.internal.RemediationService.RemediationView;
import com.psc.core.findings.internal.persistence.RemediationStore.Plan;
import com.psc.core.shared.persistence.Idempotency;
import com.psc.core.shared.security.Authz;
import com.psc.core.shared.web.Bodies;
import com.psc.core.shared.web.Page;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/** Gaps of an assessment and the measures that fix them (FR-GAP-01/02/03). */
@RestController
@RequestMapping("/api/v1")
class FindingsController {

  /** Text with line breaks, without other control or invisible characters. */
  private static final String TEXT = "^(?=[\\s\\S]*\\S)[\\n\\r[^\\p{Cc}\\p{Cf}]]+$";

  /** One line that is not blank. */
  private static final String LINE = "^(?=.*\\S)[^\\p{Cc}\\p{Cf}]+$";

  private static final String PRIORITY = "^(critical|high|medium|low)$";

  /** Body of createRemediation. */
  record NewRemediation(
      @NotNull @Size(max = 4000) @Pattern(regexp = TEXT) String recommendation,
      @NotNull @Size(max = 2000) @Pattern(regexp = TEXT) String securityImpact,
      @NotNull @Pattern(regexp = PRIORITY) String priority,
      @NotNull @Size(min = 1, max = 20)
          List<@NotNull @Size(max = 200) @Pattern(regexp = LINE) String> affectedComponents,
      @NotNull UUID ownerUserId,
      @NotNull LocalDate dueDate,
      @NotNull Boolean retestRequired,
      UUID suggestionId) {}

  /** Body of updateRemediation. */
  record Update(
      @Size(max = 4000) @Pattern(regexp = TEXT) String recommendation,
      @Size(max = 2000) @Pattern(regexp = TEXT) String securityImpact,
      @Pattern(regexp = PRIORITY) String priority,
      @Size(min = 1, max = 20)
          List<@NotNull @Size(max = 200) @Pattern(regexp = LINE) String> affectedComponents,
      UUID ownerUserId,
      LocalDate dueDate,
      Boolean retestRequired,
      @Pattern(regexp = "^(open|in_progress)$") String status) {}

  /** Body of submitRemediationClosure. */
  record Closure(
      @NotNull @Size(min = 1, max = 50) List<@NotNull UUID> closureEvidenceIds,
      @Size(max = 4000) @Pattern(regexp = TEXT) String comment) {}

  record Owners(List<OwnerView> items) {

    Owners {
      items = List.copyOf(items);
    }
  }

  private final RemediationService remediations;
  private final Idempotency idempotency;
  private final Bodies bodies;

  FindingsController(RemediationService remediations, Idempotency idempotency, Bodies bodies) {
    this.remediations = remediations;
    this.idempotency = idempotency;
    this.bodies = bodies;
  }

  @GetMapping("/assessments/{assessmentId}/findings")
  @Authz("listFindings")
  @Transactional(readOnly = true)
  public Findings listFindings(
      @PathVariable UUID assessmentId,
      @RequestParam(required = false) Integer limit,
      @RequestParam(required = false) String cursor) {
    return remediations.findings(assessmentId, limit, cursor);
  }

  @GetMapping("/assessments/{assessmentId}/remediations")
  @Authz("listRemediations")
  @Transactional(readOnly = true)
  public Page<RemediationView> listRemediations(
      @PathVariable UUID assessmentId,
      @RequestParam(required = false) Integer limit,
      @RequestParam(required = false) String cursor) {
    return remediations.list(assessmentId, limit, cursor);
  }

  @GetMapping("/assessments/{assessmentId}/remediation-owners")
  @Authz("listRemediationOwners")
  @Transactional(readOnly = true)
  public Owners listRemediationOwners(@PathVariable UUID assessmentId) {
    return new Owners(remediations.owners(assessmentId));
  }

  @PostMapping("/findings/{findingId}/remediations")
  @Authz("createRemediation")
  @Transactional
  public ResponseEntity<Object> createRemediation(
      @PathVariable String findingId,
      @RequestHeader("Idempotency-Key") UUID key,
      @RequestBody JsonNode raw) {
    NewRemediation body = bodies.bind(raw, NewRemediation.class);
    return idempotency.execute(
        "createRemediation:" + findingId,
        key,
        raw,
        HttpStatus.CREATED,
        () ->
            remediations.create(
                findingId,
                new Plan(
                    body.recommendation(),
                    body.securityImpact(),
                    body.priority(),
                    body.affectedComponents(),
                    body.ownerUserId(),
                    body.dueDate(),
                    body.retestRequired()),
                body.suggestionId()));
  }

  @GetMapping("/remediations/{remediationId}")
  @Authz("getRemediation")
  @Transactional(readOnly = true)
  public RemediationDetail getRemediation(@PathVariable UUID remediationId) {
    return remediations.get(remediationId);
  }

  @PatchMapping("/remediations/{remediationId}")
  @Authz("updateRemediation")
  @Transactional
  public RemediationView updateRemediation(
      @PathVariable UUID remediationId,
      @RequestHeader("If-Match") String ifMatch,
      @RequestBody JsonNode raw) {
    Update body = bodies.bind(raw, Update.class);
    return remediations.update(
        remediationId,
        ifMatch,
        new Changes(
            body.recommendation(),
            body.securityImpact(),
            body.priority(),
            body.affectedComponents(),
            body.ownerUserId(),
            body.dueDate(),
            body.retestRequired(),
            body.status()));
  }

  @PostMapping("/remediations/{remediationId}/closure")
  @Authz("submitRemediationClosure")
  @Transactional
  public ResponseEntity<Object> submitRemediationClosure(
      @PathVariable UUID remediationId,
      @RequestHeader("Idempotency-Key") UUID key,
      @RequestHeader("If-Match") String ifMatch,
      @RequestBody JsonNode raw) {
    Closure body = bodies.bind(raw, Closure.class);
    return idempotency.execute(
        "submitRemediationClosure:" + remediationId,
        key,
        Map.of("ifMatch", ifMatch, "request", raw),
        HttpStatus.ACCEPTED,
        () ->
            remediations.report(remediationId, ifMatch, body.closureEvidenceIds(), body.comment()));
  }
}
