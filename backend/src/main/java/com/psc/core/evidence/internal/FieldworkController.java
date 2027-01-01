package com.psc.core.evidence.internal;

import com.psc.core.evidence.internal.FieldworkService.FieldworkView;
import com.psc.core.evidence.internal.FieldworkService.NewFieldwork;
import com.psc.core.evidence.internal.persistence.FieldworkStore.Procedure;
import com.psc.core.shared.persistence.Idempotency;
import com.psc.core.shared.security.Authz;
import com.psc.core.shared.web.Bodies;
import com.psc.core.shared.web.Page;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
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
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/** Interviews and observations of an assessment (FR-EVP-02). */
@RestController
@RequestMapping("/api/v1")
class FieldworkController {

  private static final String IDENTIFIER = "^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$";

  /** A testing procedure in the body of recordFieldwork. */
  record Named(
      @NotNull @Pattern(regexp = IDENTIFIER) String requirementId,
      @NotNull @Pattern(regexp = IDENTIFIER) String procedureId) {}

  /** Body of recordFieldwork. */
  record Request(
      @NotNull @Pattern(regexp = "interview|observation") String method,
      @NotNull LocalDate heldOn,
      @NotBlank @Size(max = 100) @Pattern(regexp = "^[^\\p{Cntrl}]+$") String role,
      @NotBlank @Size(max = 4000) @Pattern(regexp = "^[\\P{Cntrl}\\n\\r\\t]+$") String summary,
      @NotNull @Size(min = 1, max = 50) List<@NotNull @Valid Named> procedures,
      UUID replaces) {}

  /** Body of withdrawFieldwork. */
  record Withdrawal(
      @NotBlank @Size(max = 1000) @Pattern(regexp = "^[\\P{Cntrl}\\n\\r\\t]+$") String reason) {}

  private final FieldworkService service;
  private final Idempotency idempotency;
  private final Bodies bodies;

  FieldworkController(FieldworkService service, Idempotency idempotency, Bodies bodies) {
    this.service = service;
    this.idempotency = idempotency;
    this.bodies = bodies;
  }

  @GetMapping("/assessments/{assessmentId}/fieldwork")
  @Authz("listFieldwork")
  @Transactional(readOnly = true)
  public Page<FieldworkView> listFieldwork(
      @PathVariable UUID assessmentId,
      @RequestParam(required = false) @Size(max = 128) String requirementId,
      @RequestParam(required = false) Integer limit,
      @RequestParam(required = false) String cursor) {
    return service.list(assessmentId, requirementId, limit, cursor);
  }

  @PostMapping("/assessments/{assessmentId}/fieldwork")
  @Authz("recordFieldwork")
  @Transactional
  public ResponseEntity<Object> recordFieldwork(
      @PathVariable UUID assessmentId,
      @RequestHeader("Idempotency-Key") UUID key,
      @RequestBody JsonNode raw) {
    Request body = bodies.bind(raw, Request.class);
    service.requireVisible(assessmentId);
    NewFieldwork fieldwork =
        new NewFieldwork(
            body.method(),
            body.heldOn(),
            body.role(),
            body.summary(),
            body.procedures().stream()
                .map(p -> new Procedure(p.requirementId(), p.procedureId()))
                .distinct()
                .toList(),
            body.replaces());
    return idempotency.execute(
        "recordFieldwork:" + assessmentId,
        key,
        raw,
        HttpStatus.CREATED,
        () -> service.record(assessmentId, fieldwork));
  }

  @PostMapping("/fieldwork/{fieldworkId}/withdrawal")
  @Authz("withdrawFieldwork")
  @Transactional
  public ResponseEntity<Object> withdrawFieldwork(
      @PathVariable UUID fieldworkId,
      @RequestHeader("Idempotency-Key") UUID key,
      @RequestBody JsonNode raw) {
    Withdrawal body = bodies.bind(raw, Withdrawal.class);
    service.requireRecordVisible(fieldworkId);
    return idempotency.execute(
        "withdrawFieldwork:" + fieldworkId,
        key,
        raw,
        HttpStatus.OK,
        () -> service.withdraw(fieldworkId, body.reason()));
  }
}
