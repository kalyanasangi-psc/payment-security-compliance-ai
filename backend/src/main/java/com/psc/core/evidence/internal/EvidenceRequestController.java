package com.psc.core.evidence.internal;

import com.psc.core.evidence.internal.EvidenceRequestService.Changes;
import com.psc.core.evidence.internal.EvidenceRequestService.DefinitionView;
import com.psc.core.evidence.internal.EvidenceRequestService.OwnerView;
import com.psc.core.evidence.internal.EvidenceRequestService.RequestView;
import com.psc.core.shared.persistence.Idempotency;
import com.psc.core.shared.security.Authz;
import com.psc.core.shared.web.Bodies;
import com.psc.core.shared.web.Page;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.LocalDate;
import java.util.List;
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

/** What a pack asks for, and the requests made of it (FR-EVP-03/04). */
@RestController
@RequestMapping("/api/v1")
class EvidenceRequestController {

  /** Body of createEvidenceRequest. */
  record NewRequest(
      @NotNull @Pattern(regexp = "^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$") String definitionId,
      @NotNull UUID ownerUserId,
      @NotNull LocalDate dueDate,
      Boolean despiteExistingEvidence,
      @Size(max = 20) List<@NotNull @Valid Also> alsoFor) {}

  /** A linked assessment that needs evidence for the same control. */
  record Also(
      @NotNull UUID assessmentId,
      @NotNull @Pattern(regexp = "^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$") String definitionId) {}

  /** Body of updateEvidenceRequest. */
  record Update(
      UUID ownerUserId,
      LocalDate dueDate,
      @Pattern(regexp = "^(requested|collected|blocked)$") String status,
      @Size(min = 1, max = 500) @Pattern(regexp = "^[^\\p{Cntrl}]+$") String blockedReason) {}

  record Definitions(List<DefinitionView> items) {

    Definitions {
      items = List.copyOf(items);
    }
  }

  record Owners(List<OwnerView> items) {

    Owners {
      items = List.copyOf(items);
    }
  }

  private final EvidenceRequestService requests;
  private final Idempotency idempotency;
  private final Bodies bodies;

  EvidenceRequestController(
      EvidenceRequestService requests, Idempotency idempotency, Bodies bodies) {
    this.requests = requests;
    this.idempotency = idempotency;
    this.bodies = bodies;
  }

  @GetMapping("/assessments/{assessmentId}/evidence-definitions")
  @Authz("listEvidenceDefinitions")
  @Transactional(readOnly = true)
  public Definitions listEvidenceDefinitions(@PathVariable UUID assessmentId) {
    return new Definitions(requests.definitions(assessmentId));
  }

  @GetMapping("/assessments/{assessmentId}/evidence-request-owners")
  @Authz("listEvidenceRequestOwners")
  @Transactional(readOnly = true)
  public Owners listEvidenceRequestOwners(@PathVariable UUID assessmentId) {
    return new Owners(requests.owners(assessmentId));
  }

  @GetMapping("/assessments/{assessmentId}/evidence-requests")
  @Authz("listEvidenceRequests")
  @Transactional(readOnly = true)
  public Page<RequestView> listEvidenceRequests(
      @PathVariable UUID assessmentId,
      @RequestParam(required = false) Integer limit,
      @RequestParam(required = false) String cursor) {
    return requests.list(assessmentId, limit, cursor);
  }

  @PostMapping("/assessments/{assessmentId}/evidence-requests")
  @Authz("createEvidenceRequest")
  @Transactional
  public ResponseEntity<Object> createEvidenceRequest(
      @PathVariable UUID assessmentId,
      @RequestHeader("Idempotency-Key") UUID key,
      @RequestBody JsonNode raw) {
    NewRequest body = bodies.bind(raw, NewRequest.class);
    return idempotency.execute(
        "createEvidenceRequest:" + assessmentId,
        key,
        raw,
        HttpStatus.CREATED,
        () ->
            requests.create(
                assessmentId,
                body.definitionId(),
                body.ownerUserId(),
                body.dueDate(),
                Boolean.TRUE.equals(body.despiteExistingEvidence()),
                body.alsoFor() == null ? List.of() : body.alsoFor()));
  }

  @PatchMapping("/evidence-requests/{evidenceRequestId}")
  @Authz("updateEvidenceRequest")
  @Transactional
  public RequestView updateEvidenceRequest(
      @PathVariable UUID evidenceRequestId,
      @RequestHeader("If-Match") String ifMatch,
      @RequestBody JsonNode raw) {
    Update body = bodies.bind(raw, Update.class);
    return requests.update(
        evidenceRequestId,
        ifMatch,
        new Changes(body.ownerUserId(), body.dueDate(), body.status(), body.blockedReason()));
  }
}
