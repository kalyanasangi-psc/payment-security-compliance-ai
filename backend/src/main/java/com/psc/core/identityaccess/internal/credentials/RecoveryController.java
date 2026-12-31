package com.psc.core.identityaccess.internal.credentials;

import com.psc.core.audit.AuditLog;
import com.psc.core.audit.AuditOutcome;
import com.psc.core.identityaccess.internal.SessionRevoker;
import com.psc.core.identityaccess.internal.persistence.IdentityRepository;
import com.psc.core.identityaccess.internal.persistence.RecoveryStore;
import com.psc.core.identityaccess.internal.persistence.RecoveryStore.Request;
import com.psc.core.identityaccess.internal.persistence.StepUpStore;
import com.psc.core.identityaccess.internal.stepup.StepUpBinding;
import com.psc.core.identityaccess.internal.stepup.StepUpVerifier;
import com.psc.core.shared.persistence.Outbox;
import com.psc.core.shared.security.Authz;
import com.psc.core.shared.security.Scopes;
import com.psc.core.shared.security.TenantContext;
import com.psc.core.shared.security.TenantContextHolder;
import com.psc.core.shared.web.ApiException;
import com.psc.core.shared.web.Bodies;
import com.psc.core.shared.web.StoredText;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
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
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/** Step-up credential recovery (ADR-0028 §6, ADR-0032 §8, TM-48). */
@RestController
class RecoveryController {

  /** Body of requestStepUpRecovery. */
  record RecoveryRequestBody(@NotBlank @Size(max = 500) String reason) {}

  /** Out-of-band verification recorded by the deciding administrator. */
  record OutOfBand(
      @NotNull @Pattern(regexp = "video_call|in_person|phone_callback|manager_confirmation")
          String method,
      @NotBlank @Size(max = 500) String reference) {}

  /** Body of decideStepUpRecovery. */
  record Decision(
      @NotNull @Pattern(regexp = "approve|reject") String decision,
      @NotNull @Valid OutOfBand outOfBandVerification) {}

  /** OpenAPI StepUpRecoveryRequest. */
  record RecoveryView(
      UUID recoveryRequestId,
      UUID userId,
      String email,
      String status,
      OffsetDateTime requestedAt,
      OffsetDateTime eligibleAt) {}

  private final RecoveryStore recoveries;
  private final StepUpStore credentials;
  private final IdentityRepository identities;
  private final StepUpVerifier verifier;
  private final SessionRevoker sessions;
  private final AuditLog audit;
  private final Outbox outbox;
  private final Bodies bodies;

  RecoveryController(
      RecoveryStore recoveries,
      StepUpStore credentials,
      IdentityRepository identities,
      StepUpVerifier verifier,
      SessionRevoker sessions,
      AuditLog audit,
      Outbox outbox,
      Bodies bodies) {
    this.recoveries = recoveries;
    this.credentials = credentials;
    this.identities = identities;
    this.verifier = verifier;
    this.sessions = sessions;
    this.audit = audit;
    this.outbox = outbox;
    this.bodies = bodies;
  }

  /** Requests recovery in the home tenant; only for users who have registered a key before. */
  @PostMapping("/api/v1/me/step-up-recovery")
  @Authz("requestStepUpRecovery")
  @Transactional
  public ResponseEntity<RecoveryView> request(@Valid @RequestBody RecoveryRequestBody body) {
    StoredText.require(body.reason());
    TenantContext context = TenantContextHolder.require();
    UUID userId = context.userId().orElseThrow(ApiException::unauthorized);
    boolean home =
        identities.userMemberships().stream()
            .anyMatch(
                m -> m.home() && context.membershipId().orElseThrow().equals(m.membershipId()));
    if (!home) {
      throw ApiException.conflict("SWITCH_TO_HOME", "Request recovery from your home tenant");
    }
    if (credentials.countAll() == 0) {
      throw ApiException.conflict(
          "NO_CREDENTIALS", "No security key was registered; register one instead");
    }
    if (recoveries.open(userId).isPresent()) {
      throw ApiException.conflict("RECOVERY_OPEN", "A recovery request is already open");
    }
    Request created = recoveries.insert(userId, body.reason());
    audit.record(
        "requestStepUpRecovery",
        AuditOutcome.SUCCESS,
        "recovery_request",
        created.id().toString(),
        Map.of("notify", "tenant_administrators"));
    outbox.append(
        "step_up_recovery.requested",
        "recovery_request",
        created.id().toString(),
        List.of(userId.toString()));
    return ResponseEntity.status(HttpStatus.CREATED).body(view(created, null));
  }

  @GetMapping("/api/v1/step-up-recovery-requests")
  @Authz("listStepUpRecoveryRequests")
  @Transactional(readOnly = true)
  public List<RecoveryView> list() {
    Scopes.requireTenantWide();
    List<Request> requests = recoveries.list();
    Map<UUID, String> emails =
        identities.emails(
            requests.stream().map(Request::userId).collect(java.util.stream.Collectors.toSet()));
    return requests.stream().map(r -> view(r, emails.get(r.userId()))).toList();
  }

  /**
   * Approve or reject (tenant administrator, not the requester, with step-up). Approval suspends
   * the requester's keys, revokes their sessions and starts the 24 h cool-down.
   */
  @PostMapping("/api/v1/step-up-recovery-requests/{recoveryRequestId}/decision")
  @Authz("decideStepUpRecovery")
  @Transactional
  public ResponseEntity<Map<String, Object>> decide(
      @PathVariable UUID recoveryRequestId,
      @RequestBody JsonNode raw,
      @RequestHeader(value = "X-Step-Up-Assertion", required = false) String stepUp) {
    Scopes.requireTenantWide();
    Decision decision = bodies.bind(raw, Decision.class);
    StoredText.require(decision.outOfBandVerification().reference());
    UUID admin = TenantContextHolder.require().userId().orElseThrow(ApiException::unauthorized);
    Request request = recoveries.byId(recoveryRequestId).orElseThrow(ApiException::notFound);
    if (request.userId().equals(admin)) {
      throw ApiException.forbidden("SELF_APPROVAL", "You cannot decide your own recovery request");
    }
    if (!"pending".equals(request.status())) {
      throw ApiException.conflict("NOT_PENDING", "The request has already been decided");
    }
    StepUpVerifier.Verified verified =
        verifier.verify(
            new StepUpBinding(
                "decideStepUpRecovery", "recovery_request", recoveryRequestId.toString(), raw),
            stepUp);
    Map<String, String> details = new HashMap<>(verified.auditDetails());
    details.put("decision", decision.decision());
    details.put("oobMethod", decision.outOfBandVerification().method());
    if ("approve".equals(decision.decision())) {
      UUID requester =
          recoveries
              .approve(
                  recoveryRequestId,
                  decision.outOfBandVerification().method(),
                  decision.outOfBandVerification().reference())
              .orElseThrow(ApiException::notFound);
      details.put("sessionsRevoked", Integer.toString(sessions.revokeAll(requester)));
    } else if (!recoveries.reject(
        recoveryRequestId,
        admin,
        decision.outOfBandVerification().method(),
        decision.outOfBandVerification().reference())) {
      throw ApiException.notFound();
    }
    audit.record(
        "decideStepUpRecovery",
        AuditOutcome.SUCCESS,
        "recovery_request",
        recoveryRequestId.toString(),
        details);
    outbox.append(
        "step_up_recovery.decided",
        "recovery_request",
        recoveryRequestId.toString(),
        List.of(request.userId().toString()));
    return ResponseEntity.status(HttpStatus.CREATED)
        .body(Map.of("recordedAt", OffsetDateTime.now(ZoneOffset.UTC).toString()));
  }

  static RecoveryView view(Request r, String email) {
    return new RecoveryView(r.id(), r.userId(), email, r.status(), r.requestedAt(), r.eligibleAt());
  }
}
