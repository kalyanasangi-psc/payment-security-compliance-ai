package com.psc.core.assessors.internal;

import com.psc.core.assessors.internal.AssessorService.NoteView;
import com.psc.core.assessors.internal.AssessorService.StandingView;
import com.psc.core.shared.persistence.Idempotency;
import com.psc.core.shared.security.Authz;
import com.psc.core.shared.web.Bodies;
import com.psc.core.shared.web.Page;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/** What outside assessors need besides the screens everybody uses. */
@RestController
@RequestMapping("/api/v1/assessments/{assessmentId}")
class AssessorController {

  /** Body of declareIndependence. */
  record DeclarationRequest(
      @NotNull Integer declarationVersion, @NotNull Integer assessmentVersionNo) {}

  /** Body of addAssessorNote. */
  record NewNote(
      @NotNull @Pattern(regexp = "^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$") String requirementId,
      @NotNull @Pattern(regexp = "comment|evidence_needed|observation") String kind,
      @NotBlank @Size(max = 2000) String text) {}

  private final AssessorService service;
  private final Idempotency idempotency;
  private final Bodies bodies;

  AssessorController(AssessorService service, Idempotency idempotency, Bodies bodies) {
    this.service = service;
    this.idempotency = idempotency;
    this.bodies = bodies;
  }

  @GetMapping("/assessor-standing")
  @Authz("getAssessorStanding")
  @Transactional(readOnly = true)
  public StandingView getAssessorStanding(@PathVariable UUID assessmentId) {
    return service.standing(assessmentId);
  }

  @PutMapping("/independence-declaration")
  @Authz("declareIndependence")
  @Transactional
  public StandingView declareIndependence(
      @PathVariable UUID assessmentId, @RequestBody JsonNode raw) {
    DeclarationRequest body = bodies.bind(raw, DeclarationRequest.class);
    service.declare(assessmentId, body.declarationVersion(), body.assessmentVersionNo());
    return service.standing(assessmentId);
  }

  @GetMapping("/assessor-notes")
  @Authz("listAssessorNotes")
  @Transactional(readOnly = true)
  public Page<NoteView> listAssessorNotes(
      @PathVariable UUID assessmentId,
      @RequestParam(required = false) @Size(max = 128) String requirementId,
      @RequestParam(required = false) Integer limit,
      @RequestParam(required = false) String cursor) {
    return service.notes(assessmentId, requirementId, limit, cursor);
  }

  @PostMapping("/assessor-notes")
  @Authz("addAssessorNote")
  @Transactional
  public ResponseEntity<Object> addAssessorNote(
      @PathVariable UUID assessmentId,
      @RequestHeader("Idempotency-Key") UUID key,
      @RequestBody JsonNode raw) {
    NewNote body = bodies.bind(raw, NewNote.class);
    return idempotency.execute(
        "addAssessorNote:" + assessmentId,
        key,
        raw,
        HttpStatus.CREATED,
        () -> service.addNote(assessmentId, body.requirementId(), body.kind(), body.text()));
  }
}
