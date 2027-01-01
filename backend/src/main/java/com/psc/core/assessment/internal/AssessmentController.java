package com.psc.core.assessment.internal;

import com.psc.core.assessment.internal.persistence.AssessmentStore.VersionRow;
import com.psc.core.shared.persistence.Idempotency;
import com.psc.core.shared.security.Authz;
import com.psc.core.shared.web.ApiException;
import com.psc.core.shared.web.Bodies;
import com.psc.core.shared.web.Cursors;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.http.HttpHeaders;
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

/** Assessments, versions, lifecycle, completion, coverage and scope decisions. */
@RestController
@RequestMapping("/api/v1/assessments")
class AssessmentController {

  /** Body of createAssessment. */
  record NewAssessment(
      @NotNull UUID environmentId,
      @NotNull @Size(min = 1, max = 10) List<@NotBlank @Size(max = 64) String> packIds,
      @NotBlank @Size(max = 200) String name) {}

  /** Body of transitionAssessmentLifecycle. */
  record LifecycleTransition(
      @NotNull @Pattern(regexp = "[a-z_]{1,32}") String to, @Size(max = 4000) String rationale) {}

  /** One migrateTo entry. */
  record MigrationTarget(
      @NotBlank @Size(max = 64) String packId, @NotBlank @Size(max = 32) String packVersion) {}

  /** Body of requestCompletion. */
  record CompletionRequest(
      @Pattern(regexp = "[0-9a-f]{64}") String resultsFingerprint, Boolean despiteUnreadEvidence) {}

  /** Body of requestNewAssessmentVersion. */
  record NewVersion(
      @NotBlank @Size(max = 2000) String reason,
      @Size(max = 1) List<@Valid @NotNull MigrationTarget> migrateTo) {}

  /** Body of proposeScopeDecision. */
  record ScopeProposal(
      // No invisible or direction-changing characters: they make one name look like another.
      @NotBlank @Size(max = 200) @Pattern(regexp = "[^\\p{Cc}\\p{Cf}]*") String componentRef,
      // One of the pinned pack's; needed when the pack has one for the decision.
      @Pattern(regexp = "[A-Za-z0-9][A-Za-z0-9._:-]{0,127}") String category,
      @NotNull @Pattern(regexp = "in|out") String decision,
      @NotBlank @Size(max = 4000) String justification,
      @Size(max = 20) List<@NotNull UUID> evidenceIds) {}

  /** Body of addScopeEvidence. */
  record ScopeEvidence(@NotNull @Size(min = 1, max = 20) List<@NotNull UUID> evidenceIds) {}

  /** Body of updateAssessmentProfile. */
  record ProfileUpdate(@NotNull UUID architectureVersionId) {}

  /** Page of assessments. */
  record AssessmentPage(List<AssessmentService.Summary> items, String nextCursor) {}

  private final AssessmentService assessments;
  private final Idempotency idempotency;
  private final Bodies bodies;

  AssessmentController(AssessmentService assessments, Idempotency idempotency, Bodies bodies) {
    this.assessments = assessments;
    this.idempotency = idempotency;
    this.bodies = bodies;
  }

  @GetMapping
  @Authz("listAssessments")
  @Transactional(readOnly = true)
  public AssessmentPage listAssessments(
      @RequestParam(required = false) UUID organizationId,
      @RequestParam(required = false) Integer limit,
      @RequestParam(required = false) String cursor) {
    int size = Cursors.limit(limit);
    UUID after = Cursors.decodeUuid(cursor).orElse(null);
    List<VersionRow> rows =
        organizationId == null
            ? assessments.list(after, size + 1)
            : assessments.listOfOrganization(organizationId, after, size + 1);
    String next = null;
    if (rows.size() > size) {
      next = Cursors.encode(rows.get(size - 1).assessmentId().toString());
      rows = rows.subList(0, size);
    }
    return new AssessmentPage(rows.stream().map(assessments::summary).toList(), next);
  }

  @PostMapping
  @Authz("createAssessment")
  @Transactional
  public ResponseEntity<Object> createAssessment(
      @RequestHeader("Idempotency-Key") UUID key, @RequestBody JsonNode raw) {
    NewAssessment body = bodies.bind(raw, NewAssessment.class);
    return idempotency.execute(
        "createAssessment",
        key,
        raw,
        HttpStatus.CREATED,
        () -> assessments.create(body.environmentId(), body.packIds(), body.name()));
  }

  @GetMapping("/{assessmentId}")
  @Authz("getAssessment")
  @Transactional(readOnly = true)
  public ResponseEntity<AssessmentService.Summary> getAssessment(@PathVariable UUID assessmentId) {
    AssessmentService.Summary summary = assessments.summary(assessments.visible(assessmentId));
    return ResponseEntity.ok().header(HttpHeaders.ETAG, summary.etag()).body(summary);
  }

  @GetMapping("/{assessmentId}/versions/{versionNo}")
  @Authz("getAssessmentVersion")
  @Transactional(readOnly = true)
  public Map<String, Object> getAssessmentVersion(
      @PathVariable UUID assessmentId, @PathVariable int versionNo) {
    if (versionNo < 1) {
      throw ApiException.notFound();
    }
    return assessments.exportVersion(assessmentId, versionNo);
  }

  @PostMapping("/{assessmentId}/versions")
  @Authz("requestNewAssessmentVersion")
  @Transactional
  public ResponseEntity<Object> requestNewAssessmentVersion(
      @PathVariable UUID assessmentId,
      @RequestHeader("Idempotency-Key") UUID key,
      @RequestBody JsonNode raw) {
    NewVersion body = bodies.bind(raw, NewVersion.class);
    Optional<String[]> target =
        body.migrateTo() == null || body.migrateTo().isEmpty()
            ? Optional.empty()
            : Optional.of(
                new String[] {
                  body.migrateTo().get(0).packId(), body.migrateTo().get(0).packVersion()
                });
    return idempotency.execute(
        "requestNewAssessmentVersion:" + assessmentId,
        key,
        raw,
        HttpStatus.ACCEPTED,
        () -> Map.of("reviewId", assessments.requestVersion(assessmentId, body.reason(), target)));
  }

  @GetMapping("/{assessmentId}/coverage")
  @Authz("getCoverage")
  @Transactional(readOnly = true)
  public Map<String, Object> getCoverage(@PathVariable UUID assessmentId) {
    return assessments.coverage(assessmentId);
  }

  @GetMapping("/{assessmentId}/progress")
  @Authz("getAssessmentProgress")
  @Transactional(readOnly = true)
  public AssessmentService.Progress getAssessmentProgress(@PathVariable UUID assessmentId) {
    return assessments.progress(assessmentId);
  }

  @PostMapping("/{assessmentId}/lifecycle-transitions")
  @Authz("transitionAssessmentLifecycle")
  @Transactional
  public ResponseEntity<Object> transitionAssessmentLifecycle(
      @PathVariable UUID assessmentId,
      @RequestHeader("Idempotency-Key") UUID key,
      @RequestHeader("If-Match") String ifMatch,
      @RequestBody JsonNode raw) {
    LifecycleTransition body = bodies.bind(raw, LifecycleTransition.class);
    return idempotency.execute(
        "transitionAssessmentLifecycle:" + assessmentId,
        key,
        raw,
        HttpStatus.OK,
        () -> assessments.transition(assessmentId, body.to(), body.rationale(), ifMatch));
  }

  @PostMapping("/{assessmentId}/completion")
  @Authz("requestCompletion")
  @Transactional
  public ResponseEntity<Object> requestCompletion(
      @PathVariable UUID assessmentId,
      @RequestHeader("Idempotency-Key") UUID key,
      @RequestHeader("If-Match") String ifMatch,
      @RequestHeader(value = "X-Step-Up-Assertion", required = false) String stepUp,
      @RequestBody(required = false) JsonNode raw) {
    // The body came later and is optional: without one, or with an empty one, nothing is compared.
    CompletionRequest body =
        raw == null ? new CompletionRequest(null, null) : bodies.bind(raw, CompletionRequest.class);
    return idempotency.execute(
        "requestCompletion:" + assessmentId,
        key,
        raw == null || raw.isEmpty() ? Map.of() : raw,
        HttpStatus.OK,
        () -> assessments.complete(assessmentId, body, ifMatch, stepUp));
  }

  @GetMapping("/{assessmentId}/scope-decisions")
  @Authz("listScopeDecisions")
  @Transactional(readOnly = true)
  public List<Map<String, Object>> listScopeDecisions(@PathVariable UUID assessmentId) {
    return assessments.scopeDecisions(assessmentId);
  }

  @GetMapping("/{assessmentId}/scope-categories")
  @Authz("listScopeCategories")
  @Transactional(readOnly = true)
  public List<Map<String, Object>> listScopeCategories(@PathVariable UUID assessmentId) {
    return assessments.scopeCategories(assessmentId);
  }

  @PostMapping("/{assessmentId}/scope-decisions")
  @Authz("proposeScopeDecision")
  @Transactional
  public ResponseEntity<Object> proposeScopeDecision(
      @PathVariable UUID assessmentId,
      @RequestHeader("Idempotency-Key") UUID key,
      @RequestBody JsonNode raw) {
    ScopeProposal body = bodies.bind(raw, ScopeProposal.class);
    return idempotency.execute(
        "proposeScopeDecision:" + assessmentId,
        key,
        raw,
        HttpStatus.CREATED,
        () ->
            assessments.proposeScope(
                assessmentId,
                body.componentRef(),
                body.category(),
                body.decision(),
                body.justification(),
                distinct(body.evidenceIds())));
  }

  @PostMapping("/{assessmentId}/scope-decisions/{scopeDecisionId}/evidence")
  @Authz("addScopeEvidence")
  @Transactional
  public ResponseEntity<Object> addScopeEvidence(
      @PathVariable UUID assessmentId,
      @PathVariable UUID scopeDecisionId,
      @RequestHeader("Idempotency-Key") UUID key,
      @RequestBody JsonNode raw) {
    ScopeEvidence body = bodies.bind(raw, ScopeEvidence.class);
    assessments.visible(assessmentId);
    return idempotency.execute(
        "addScopeEvidence:" + scopeDecisionId,
        key,
        raw,
        HttpStatus.OK,
        () ->
            assessments.addScopeEvidence(
                assessmentId, scopeDecisionId, distinct(body.evidenceIds())));
  }

  @GetMapping("/{assessmentId}/profile")
  @Authz("getAssessmentProfile")
  @Transactional(readOnly = true)
  public Map<String, Object> getAssessmentProfile(@PathVariable UUID assessmentId) {
    return assessments.profile(assessmentId);
  }

  @PostMapping("/{assessmentId}/profile")
  @Authz("updateAssessmentProfile")
  @Transactional
  public ResponseEntity<Object> updateAssessmentProfile(
      @PathVariable UUID assessmentId,
      @RequestHeader("Idempotency-Key") UUID key,
      @RequestBody JsonNode raw) {
    ProfileUpdate body = bodies.bind(raw, ProfileUpdate.class);
    assessments.visible(assessmentId);
    return idempotency.execute(
        "updateAssessmentProfile:" + assessmentId,
        key,
        raw,
        HttpStatus.OK,
        () -> assessments.updateProfile(assessmentId, body.architectureVersionId()));
  }

  private static List<UUID> distinct(List<UUID> ids) {
    return ids == null ? List.of() : ids.stream().distinct().toList();
  }
}
