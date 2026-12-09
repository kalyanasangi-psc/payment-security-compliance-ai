package com.psc.core.identityaccess.internal.credentials;

import com.psc.core.identityaccess.internal.credentials.CredentialService.CredentialView;
import com.psc.core.shared.security.Authz;
import com.psc.core.shared.web.Bodies;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/** The signed-in user's WebAuthn credentials. */
@RestController
@RequestMapping("/api/v1/me/webauthn")
class CredentialController {

  /** Body of registerWebAuthnCredential. */
  record RegisterRequest(
      @NotNull UUID registrationId,
      @Size(max = 64) @jakarta.validation.constraints.Pattern(regexp = "^[^\\p{Cntrl}]*$")
          String label,
      @NotNull JsonNode credential) {}

  private final CredentialService credentials;
  private final Bodies bodies;
  private final SignInTime signInTime;

  CredentialController(CredentialService credentials, Bodies bodies, SignInTime signInTime) {
    this.credentials = credentials;
    this.bodies = bodies;
    this.signInTime = signInTime;
  }

  @PostMapping("/registration-options")
  @Authz("createWebAuthnRegistrationOptions")
  public ResponseEntity<Map<String, Object>> options() {
    return ResponseEntity.status(HttpStatus.CREATED).body(credentials.options(signedInAt()));
  }

  @PostMapping("/credentials")
  @Authz("registerWebAuthnCredential")
  public ResponseEntity<CredentialView> register(
      @RequestBody JsonNode raw,
      @RequestHeader(value = "X-Step-Up-Assertion", required = false) String stepUp) {
    RegisterRequest body = bodies.bind(raw, RegisterRequest.class);
    return ResponseEntity.status(HttpStatus.CREATED)
        .body(
            credentials.register(
                signedInAt(), body.registrationId(), body.label(), body.credential(), raw, stepUp));
  }

  @GetMapping("/credentials")
  @Authz("listMyWebAuthnCredentials")
  public List<CredentialView> list() {
    return credentials.list();
  }

  @DeleteMapping("/credentials/{credentialId}")
  @Authz("revokeWebAuthnCredential")
  public ResponseEntity<Void> revoke(
      @PathVariable UUID credentialId,
      @RequestHeader(value = "X-Step-Up-Assertion", required = false) String stepUp) {
    credentials.revoke(credentialId, stepUp);
    return ResponseEntity.noContent().build();
  }

  private java.util.Optional<Instant> signedInAt() {
    return signInTime.current();
  }
}
