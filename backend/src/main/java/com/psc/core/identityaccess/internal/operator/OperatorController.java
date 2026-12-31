package com.psc.core.identityaccess.internal.operator;

import com.psc.core.shared.persistence.AdminIdempotency;
import com.psc.core.shared.security.Authz;
import com.psc.core.shared.security.OperatorContext;
import com.psc.core.shared.security.OperatorContextHolder;
import com.psc.core.shared.security.OperatorRole;
import com.psc.core.shared.web.ApiException;
import com.psc.core.shared.web.Bodies;
import com.psc.core.shared.web.StoredText;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/** The signed-in operator: CSRF token, identity, step-up challenges and passkeys (ADR-0034). */
@RestController
class OperatorController {

  /** Body of adminCreateStepUpChallenge. */
  record ChallengeRequest(
      @NotBlank @Size(max = 64) String action,
      @NotBlank @Size(max = 64) String resourceType,
      @NotBlank @Size(max = 200) String resourceId,
      @NotNull @Pattern(regexp = "^[a-f0-9]{64}$") String resourceDigest) {}

  /** Body of adminRegisterWebAuthnCredential. */
  record Registration(
      @NotNull UUID registrationId, @Size(max = 64) String label, @NotNull JsonNode credential) {}

  private final OperatorStepUpService stepUp;
  private final Bodies bodies;
  private final AdminIdempotency idempotency;

  OperatorController(OperatorStepUpService stepUp, Bodies bodies, AdminIdempotency idempotency) {
    this.stepUp = stepUp;
    this.bodies = bodies;
    this.idempotency = idempotency;
  }

  private static UUID operatorId() {
    return OperatorContextHolder.require().operatorId();
  }

  @GetMapping("/api/v1/admin-auth/csrf")
  @Authz("adminGetCsrfToken")
  public Map<String, String> adminGetCsrfToken(HttpServletRequest request) {
    CsrfToken token = (CsrfToken) request.getAttribute(CsrfToken.class.getName());
    if (token == null) {
      throw ApiException.unauthorized();
    }
    return Map.of("token", token.getToken());
  }

  @GetMapping("/api/v1/admin/me")
  @Authz("adminWhoAmI")
  public Map<String, Object> adminWhoAmI() {
    OperatorContext operator = OperatorContextHolder.require();
    Map<String, Object> view = new LinkedHashMap<>();
    view.put("operatorId", operator.operatorId().toString());
    view.put(
        "email",
        operator.identities().stream()
            .filter(i -> i.startsWith("email:"))
            .map(i -> i.substring("email:".length()))
            .findFirst()
            .orElse(null));
    view.put("roles", operator.roles().stream().map(OperatorRole::code).sorted().toList());
    view.put("status", operator.active() ? "active" : "pending");
    view.put("activeCredentials", stepUp.activeCount(operator.operatorId()));
    return view;
  }

  @PostMapping("/api/v1/admin/me/step-up-challenges")
  @Authz("adminCreateStepUpChallenge")
  public ResponseEntity<Object> adminCreateStepUpChallenge(
      @RequestHeader("Idempotency-Key") UUID key, @RequestBody JsonNode raw) {
    ChallengeRequest body = bodies.bind(raw, ChallengeRequest.class);
    StoredText.requireDetail(body.resourceType());
    StoredText.requireDetail(body.resourceId());
    return idempotency.execute(
        operatorId(),
        "adminCreateStepUpChallenge",
        key,
        raw,
        HttpStatus.CREATED,
        () ->
            stepUp.issue(
                body.action(), body.resourceType(), body.resourceId(), body.resourceDigest()));
  }

  @PostMapping("/api/v1/admin/me/webauthn/registration-options")
  @Authz("adminCreateWebAuthnRegistrationOptions")
  public ResponseEntity<Object> adminCreateWebAuthnRegistrationOptions(
      @RequestHeader("Idempotency-Key") UUID key) {
    return idempotency.execute(
        operatorId(),
        "adminCreateWebAuthnRegistrationOptions",
        key,
        Map.of(),
        HttpStatus.CREATED,
        stepUp::registrationOptions);
  }

  @PostMapping("/api/v1/admin/me/webauthn/credentials")
  @Authz("adminRegisterWebAuthnCredential")
  public ResponseEntity<Object> adminRegisterWebAuthnCredential(
      @RequestHeader("Idempotency-Key") UUID key,
      @RequestBody JsonNode raw,
      @RequestHeader(value = "X-Step-Up-Assertion", required = false) String assertion) {
    Registration body = bodies.bind(raw, Registration.class);
    StoredText.require(body.label());
    return idempotency.execute(
        operatorId(),
        "adminRegisterWebAuthnCredential",
        key,
        raw,
        HttpStatus.CREATED,
        () ->
            stepUp.register(
                body.registrationId(), body.label(), body.credential(), raw, assertion));
  }
}
