package com.psc.core.commoncontrols.internal;

import com.psc.core.commoncontrols.internal.LinkService.LinkedViews;
import com.psc.core.shared.persistence.Idempotency;
import com.psc.core.shared.security.Authz;
import com.psc.core.shared.web.Bodies;
import jakarta.validation.constraints.NotNull;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/** Linked assessments (FR-MULTI-01, ADR-0035). */
@RestController
@RequestMapping("/api/v1")
class LinkController {

  /** Body of linkAssessments. */
  record NewLink(@NotNull UUID assessmentId) {}

  private final LinkService links;
  private final Idempotency idempotency;
  private final Bodies bodies;

  LinkController(LinkService links, Idempotency idempotency, Bodies bodies) {
    this.links = links;
    this.idempotency = idempotency;
    this.bodies = bodies;
  }

  @GetMapping("/assessments/{assessmentId}/links")
  @Authz("listLinkedAssessments")
  @Transactional(readOnly = true)
  public LinkedViews listLinkedAssessments(@PathVariable UUID assessmentId) {
    return links.list(assessmentId);
  }

  @PostMapping("/assessments/{assessmentId}/links")
  @Authz("linkAssessments")
  @Transactional
  public ResponseEntity<Object> linkAssessments(
      @PathVariable UUID assessmentId,
      @RequestHeader("Idempotency-Key") UUID key,
      @RequestBody JsonNode raw) {
    NewLink body = bodies.bind(raw, NewLink.class);
    return idempotency.execute(
        "linkAssessments:" + assessmentId,
        key,
        raw,
        HttpStatus.CREATED,
        () -> links.link(assessmentId, body.assessmentId()));
  }

  @DeleteMapping("/assessments/{assessmentId}/links/{linkedAssessmentId}")
  @Authz("unlinkAssessments")
  @Transactional
  public ResponseEntity<Void> unlinkAssessments(
      @PathVariable UUID assessmentId, @PathVariable UUID linkedAssessmentId) {
    links.unlink(assessmentId, linkedAssessmentId);
    return ResponseEntity.noContent().build();
  }
}
