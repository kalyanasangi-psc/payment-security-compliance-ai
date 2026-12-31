package com.psc.core.identityaccess.internal.operator;

import com.psc.core.audit.AuditLog;
import com.psc.core.audit.AuditOutcome;
import com.psc.core.identityaccess.OperatorStepUp;
import com.psc.core.identityaccess.internal.Action;
import com.psc.core.identityaccess.internal.OperatorAuthentication;
import com.psc.core.identityaccess.internal.persistence.AdminSessionStore;
import com.psc.core.identityaccess.internal.persistence.OperatorStore;
import com.psc.core.identityaccess.internal.persistence.StepUpStore.Challenge;
import com.psc.core.identityaccess.internal.persistence.StepUpStore.Credential;
import com.psc.core.identityaccess.internal.stepup.StepUpBinding;
import com.psc.core.identityaccess.internal.stepup.StepUpChallenges;
import com.psc.core.identityaccess.internal.stepup.WebAuthnChecks;
import com.psc.core.identityaccess.internal.stepup.WebAuthnSettings;
import com.psc.core.shared.security.OperatorContext;
import com.psc.core.shared.security.OperatorContextHolder;
import com.psc.core.shared.security.OperatorRole;
import com.psc.core.shared.web.ApiException;
import com.webauthn4j.data.AuthenticationData;
import com.webauthn4j.data.AuthenticatorTransport;
import com.webauthn4j.data.RegistrationData;
import com.webauthn4j.data.attestation.authenticator.AttestedCredentialData;
import com.webauthn4j.data.attestation.authenticator.AuthenticatorData;
import java.nio.ByteBuffer;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Operator passkeys and step-up (ADR-0034 §4), with the same WebAuthn checks as tenant users but
 * separate credentials and challenges bound to the admin session. First key: only within a fresh
 * workforce sign-in; further keys: with step-up; reset: only through an approved two-person
 * request.
 */
@Service
class OperatorStepUpService implements OperatorStepUp {

  /** The names of the standard (WebAuthn, AuthenticatorTransport); a browser could send others. */
  private static final Set<String> TRANSPORTS =
      Set.of("usb", "nfc", "ble", "smart-card", "hybrid", "internal");

  static final String REGISTER = "adminRegisterWebAuthnCredential";
  private static final int MAX_OPEN = 20;
  private static final Duration TTL = Duration.ofSeconds(120);
  private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();

  private final OperatorStore store;
  private final WebAuthnSettings settings;
  private final AuditLog audit;
  private final JsonMapper json;
  private final Clock clock;
  private final AdminSessionStore sessions;
  private final String bootstrapSubject;
  private final String workforceIssuer;
  private final SecureRandom random = new SecureRandom();

  OperatorStepUpService(
      OperatorStore store,
      WebAuthnSettings settings,
      AuditLog audit,
      JsonMapper json,
      Clock clock,
      @org.springframework.beans.factory.annotation.Value("${psc.admin.webauthn.rp-id}")
          String adminRpId,
      @org.springframework.beans.factory.annotation.Value("${psc.admin.webauthn.origins}")
          java.util.List<String> adminOrigins,
      AdminSessionStore sessions,
      @org.springframework.beans.factory.annotation.Value("${psc.admin.bootstrap-subject:}")
          String bootstrapSubject,
      @org.springframework.beans.factory.annotation.Value(
              "${spring.security.oauth2.client.provider.workforce.issuer-uri}")
          String workforceIssuer) {
    this.workforceIssuer = workforceIssuer;
    this.store = store;
    this.sessions = sessions;
    this.bootstrapSubject = bootstrapSubject.strip();
    // The admin portal has its own origin allowlist (review 1.3c L6), disjoint from the
    // customer portal's (re-review N-L6).
    this.settings = settings.forPortal(adminRpId, adminOrigins);
    java.util.Set<String> customerOrigins =
        settings.origins().stream()
            .map(o -> com.psc.core.shared.security.Issuers.normalise(o.toString()))
            .collect(java.util.stream.Collectors.toSet());
    if (this.settings.origins().stream()
        .map(o -> com.psc.core.shared.security.Issuers.normalise(o.toString()))
        .anyMatch(customerOrigins::contains)) {
      throw new IllegalStateException("psc.admin.webauthn.origins must differ from the customer's");
    }
    this.audit = audit;
    this.json = json;
    this.clock = clock;
  }

  /** Issues a step-up challenge for an admin action the operator may perform. */
  Map<String, Object> issue(String action, String resourceType, String resourceId, String digest) {
    OperatorContext operator = OperatorContextHolder.require();
    Action known =
        Action.byOperation(action)
            .filter(a -> a.admin() && (a.stepUp() || REGISTER.equals(a.operation())))
            .orElseThrow(
                () -> ApiException.badRequest("UNKNOWN_STEP_UP_ACTION", "Unknown step-up action"));
    if (!known.allowedWhilePending() && !operator.hasAnyRole(known.operatorRoles())) {
      throw ApiException.forbidden("FORBIDDEN", "Operation is not permitted");
    }
    if (!operator.active() && !known.allowedWhilePending()) {
      throw ApiException.forbidden("OPERATOR_NOT_ACTIVE", "The operator is not yet activated");
    }
    throttle(operator.operatorId());
    List<Credential> active = active(operator.operatorId());
    if (active.isEmpty()) {
      throw ApiException.forbidden(
          "NO_STEP_UP_CREDENTIAL", "Register a security key before using step-up");
    }
    byte[] nonce = new byte[32];
    random.nextBytes(nonce);
    byte[] challenge = StepUpBinding.challenge(nonce, action, resourceType, resourceId, digest);
    UUID id = UUID.randomUUID();
    Instant expires = clock.instant().plus(TTL);
    store.insertChallenge(
        id,
        operator.operatorId(),
        StepUpChallenges.currentSessionHash(),
        "step_up",
        action,
        resourceType,
        resourceId,
        digest,
        challenge,
        expires);
    Map<String, Object> options = new LinkedHashMap<>();
    options.put("challenge", B64.encodeToString(challenge));
    options.put("rpId", settings.rpId());
    options.put(
        "allowCredentials",
        active.stream()
            .map(c -> Map.of("type", "public-key", "id", B64.encodeToString(c.credentialId())))
            .toList());
    options.put("userVerification", "required");
    options.put("timeout", TTL.toMillis());
    Map<String, Object> issued = new LinkedHashMap<>();
    issued.put("challengeId", id.toString());
    issued.put("nonce", B64.encodeToString(nonce));
    issued.put("expiresAt", expires.toString());
    issued.put("summary", action + " (" + resourceType + " " + resourceId + ")");
    issued.put("publicKeyOptions", options);
    return issued;
  }

  @Override
  public Map<String, String> verify(
      String action, String resourceType, String resourceId, Object body, String assertionHeader) {
    OperatorContext operator = OperatorContextHolder.require();
    StepUpBinding binding = new StepUpBinding(action, resourceType, resourceId, body);
    if (assertionHeader == null || assertionHeader.isBlank()) {
      throw ApiException.forbidden(
          "STEP_UP_REQUIRED", "This operation requires step-up authentication");
    }
    AuthenticationData data;
    try {
      data = WebAuthnChecks.parseAssertion(settings, assertionHeader);
    } catch (WebAuthnChecks.Invalid e) {
      throw invalid(operator, binding, e.reason());
    }
    String digest;
    try {
      digest = binding.digest(json);
    } catch (IllegalArgumentException e) {
      throw ApiException.badRequest("INVALID_REQUEST", "The request is not valid");
    }
    Optional<Challenge> challenge =
        store.consume(
            operator.operatorId(),
            WebAuthnChecks.presentedChallenge(data),
            StepUpChallenges.currentSessionHash(),
            action,
            resourceType,
            resourceId,
            digest);
    if (challenge.isEmpty()) {
      throw invalid(operator, binding, "challenge_not_matched");
    }
    Credential credential =
        store
            .credential(operator.operatorId(), data.getCredentialId())
            .filter(c -> "active".equals(c.status()))
            .orElseThrow(() -> invalid(operator, binding, "credential_not_active"));
    try {
      WebAuthnChecks.verifyAssertion(settings, data, challenge.get().challenge(), credential);
    } catch (WebAuthnChecks.CounterRegression e) {
      store.atomically(() -> {
        if (store.suspend(credential.id(), "counter_regression")) {
          audit.recordAdmin(
              "suspendOperatorCredential",
              AuditOutcome.SUCCESS,
              Map.of(
                  "operator", operator.operatorId().toString(),
                  "credential", credential.id().toString()));
        }
        return null;
      });
      throw invalid(operator, binding, "counter_regression");
    } catch (WebAuthnChecks.Invalid e) {
      throw invalid(operator, binding, e.reason());
    }
    store.recordUse(credential.id(), data.getAuthenticatorData().getSignCount());
    return Map.of(
        "stepUpCredential", credential.id().toString(),
        "stepUpChallenge", challenge.get().id().toString(),
        "stepUpAction", action,
        "stepUpResourceType", resourceType,
        "stepUpResourceId", resourceId,
        "stepUpDigest", digest);
  }

  @Override
  public boolean exists(UUID operatorId) {
    return store.operator(operatorId).isPresent();
  }

  @Override
  public int resetCredentials(UUID operatorId) {
    // Keys revoked, the operator back to pending (a new key needs a new activation) and every
    // admin session of the operator ended, in the approval's transaction (review 1.3c H1, L2).
    return store.atomically(() -> {
      int revoked = store.revokeAll(operatorId, "approved_reset");
      store.setStatus(operatorId, List.of("active"), "pending");
      sessions.endAll(operatorId);
      return revoked;
    });
  }

  @Override
  public Optional<String> status(UUID operatorId) {
    return store.status(operatorId);
  }

  @Override
  public boolean activate(
      UUID operatorId, List<String> roles, List<UUID> credentialIds, long generation) {
    return store.activate(operatorId, roles, credentialIds, generation);
  }

  @Override
  public Optional<Activation> activationBasis(UUID operatorId) {
    return store
        .state(operatorId)
        .map(st -> new Activation(st.generation(), store.activeCredentialIds(operatorId)));
  }

  @Override
  public boolean mayAct(UUID operatorId, String role) {
    return store.mayAct(operatorId, role);
  }

  @Override
  public Set<String> approvedRoles(UUID operatorId) {
    return store.state(operatorId).map(OperatorStore.State::approvedRoles).orElse(Set.of());
  }

  /** Registration options, when the operator may enrol now. */
  Map<String, Object> registrationOptions() {
    OperatorContext operator = OperatorContextHolder.require();
    requireEnrolmentAllowed(operator.operatorId());
    throttle(operator.operatorId());
    UUID registrationId = UUID.randomUUID();
    byte[] challenge = new byte[32];
    random.nextBytes(challenge);
    Instant expires = clock.instant().plus(TTL);
    store.insertChallenge(
        registrationId,
        operator.operatorId(),
        StepUpChallenges.currentSessionHash(),
        "registration",
        REGISTER,
        "operator_webauthn_credential",
        registrationId.toString(),
        "0".repeat(64),
        challenge,
        expires);
    String name =
        store
            .operator(operator.operatorId())
            .map(o -> o.email() == null ? o.id().toString() : o.email())
            .orElse(operator.operatorId().toString());
    Map<String, Object> publicKey = new LinkedHashMap<>();
    publicKey.put("challenge", B64.encodeToString(challenge));
    publicKey.put("rp", Map.of("id", settings.rpId(), "name", settings.rpName()));
    publicKey.put(
        "user",
        Map.of(
            "id",
            B64.encodeToString(uuidBytes(operator.operatorId())),
            "name",
            name,
            "displayName",
            name));
    publicKey.put(
        "pubKeyCredParams",
        List.of(
            Map.of("type", "public-key", "alg", -7), Map.of("type", "public-key", "alg", -257)));
    publicKey.put("timeout", TTL.toMillis());
    publicKey.put(
        "excludeCredentials",
        store.credentials(operator.operatorId()).stream()
            .map(c -> Map.of("type", "public-key", "id", B64.encodeToString(c.credentialId())))
            .toList());
    publicKey.put(
        "authenticatorSelection",
        Map.of("userVerification", "required", "residentKey", "preferred"));
    publicKey.put("attestation", "none");
    Map<String, Object> result = new LinkedHashMap<>();
    result.put("registrationId", registrationId.toString());
    result.put("expiresAt", expires.toString());
    result.put("publicKey", publicKey);
    return result;
  }

  /** Completes a registration (step-up required when an active key exists). */
  Map<String, Object> register(
      UUID registrationId, String label, JsonNode credential, JsonNode raw, String stepUpHeader) {
    OperatorContext operator = OperatorContextHolder.require();
    long generation =
        store
            .state(operator.operatorId())
            .map(OperatorStore.State::generation)
            .orElseThrow(ApiException::unauthorized);
    boolean hasActive = requireEnrolmentAllowed(operator.operatorId());
    Map<String, String> details = new HashMap<>();
    details.put("operator", operator.operatorId().toString());
    if (hasActive) {
      details.putAll(
          verify(
              REGISTER,
              "operator_webauthn_credential",
              registrationId.toString(),
              raw,
              stepUpHeader));
    }
    Challenge challenge =
        store
            .consumeRegistration(
                operator.operatorId(), registrationId, StepUpChallenges.currentSessionHash())
            .orElseThrow(() ->
                ApiException.forbidden(
                    "REGISTRATION_EXPIRED", "Registration options expired or used"));
    RegistrationData data;
    try {
      data = WebAuthnChecks.verifyRegistration(settings, json, credential, challenge.challenge());
    } catch (WebAuthnChecks.Invalid e) {
      throw ApiException.badRequest("INVALID_REGISTRATION", "The registration is not valid");
    }
    AuthenticatorData<?> authenticator = data.getAttestationObject().getAuthenticatorData();
    AttestedCredentialData attested = authenticator.getAttestedCredentialData();
    if (store.credentialExists(attested.getCredentialId())) {
      throw ApiException.conflict("CREDENTIAL_EXISTS", "This security key is already registered");
    }
    UUID id = UUID.randomUUID();
    Set<AuthenticatorTransport> transports =
        data.getTransports() == null ? Set.of() : data.getTransports();
    details.put("credential", id.toString());
    // The key and its audit row commit together (review 1.3c M7).
    store.atomically(() -> {
      // Serialise enrolments of this operator and recount: two concurrent first-key enrolments
      // cannot both skip step-up (re-review N-M1).
      store.lock(operator.operatorId());
      // Under the lock the situation must be the one checked before (re-review 2, finding 2): no
      // key appeared or vanished, the step-up key is still active and no status change (reset,
      // deactivation) happened meanwhile.
      if ((store.countActive(operator.operatorId()) > 0) != hasActive
          || (hasActive
              && !store.credentialActive(UUID.fromString(details.get("stepUpCredential"))))
          || store.state(operator.operatorId()).map(OperatorStore.State::generation).orElse(-1L)
              != generation) {
        throw ApiException.conflict(
            "ENROLMENT_CONFLICT", "The operator's keys or status changed; start again");
      }
      store.insertCredential(
          id,
          operator.operatorId(),
          attested.getCredentialId(),
          settings.credentialData().convert(attested),
          authenticator.getSignCount(),
          authenticator.isFlagUV(),
          authenticator.isFlagBE(),
          authenticator.isFlagBS(),
          attested.getAaguid() == null ? null : attested.getAaguid().getValue(),
          transports.stream()
              .map(AuthenticatorTransport::getValue)
              .filter(TRANSPORTS::contains)
              .toList(),
          label);
      if (!hasActive) {
        details.put("operatorStatus", firstKey(operator));
      }
      audit.recordAdmin(REGISTER, AuditOutcome.SUCCESS, details);
      return null;
    });
    Map<String, Object> result = new LinkedHashMap<>();
    result.put("credentialId", id.toString());
    result.put("status", "active");
    result.put("operatorStatus", store.status(operator.operatorId()).orElse("pending"));
    return result;
  }

  /**
   * After a first key (new operator, or none active any more): the operator is pending until a
   * different active platform_admin approves an activation (review 1.3c H1). The one exception is
   * the one-time bootstrap: the platform administrator whose workforce subject IaC configured,
   * while no operator is active and no bootstrap has happened.
   */
  private String firstKey(OperatorContext operator) {
    UUID id = operator.operatorId();
    boolean bootstrap =
        !bootstrapSubject.isEmpty()
            && operator.idpRoles().contains(OperatorRole.PLATFORM_ADMIN)
            && store
                .operator(id)
                .map(
                    o -> bootstrapSubject.equals(o.subject()) && workforceIssuer.equals(o.issuer()))
                .orElse(false)
            && !store.anyActive()
            && store.recordBootstrap(id);
    if (bootstrap) {
      store.bootstrapActivate(id);
      audit.recordAdmin(
          "bootstrapOperator", AuditOutcome.SUCCESS, Map.of("operator", id.toString()));
      return "active";
    }
    store.setStatus(id, List.of("active"), "pending");
    return "pending";
  }

  long activeCount(UUID operatorId) {
    return store.countActive(operatorId);
  }

  /**
   * True when the operator already has an active key (step-up path). Without one, enrolment needs a
   * workforce sign-in whose {@code auth_time} is within the first-enrolment window.
   */
  private boolean requireEnrolmentAllowed(UUID operatorId) {
    if (store.countActive(operatorId) > 0) {
      return true;
    }
    boolean fresh =
        SecurityContextHolder.getContext().getAuthentication()
                instanceof OperatorAuthentication auth
            && auth.idpAuthenticatedAt()
                .map(t -> !t.plus(settings.firstEnrolmentWindow()).isBefore(clock.instant()))
                .orElse(false);
    if (!fresh) {
      throw ApiException.forbidden(
          "ENROLMENT_NOT_ALLOWED", "Sign in again to register a security key");
    }
    return false;
  }

  private List<Credential> active(UUID operatorId) {
    return store.credentials(operatorId).stream().filter(c -> "active".equals(c.status())).toList();
  }

  private void throttle(UUID operatorId) {
    store.purgeExpired(operatorId);
    if (store.openChallenges(operatorId) >= MAX_OPEN) {
      throw new ApiException(
          HttpStatus.TOO_MANY_REQUESTS, "STEP_UP_THROTTLED", "Too many open step-up challenges");
    }
  }

  private ApiException invalid(OperatorContext operator, StepUpBinding binding, String reason) {
    audit.recordPlatform(
        binding.action(),
        AuditOutcome.DENIED,
        Map.of(
            "operator", operator.operatorId().toString(),
            "reason", "step_up_" + reason,
            "resourceType", binding.resourceType(),
            "resourceId", binding.resourceId()));
    return ApiException.forbidden("STEP_UP_INVALID", "Step-up verification failed");
  }

  private static byte[] uuidBytes(UUID id) {
    return ByteBuffer.allocate(16)
        .putLong(id.getMostSignificantBits())
        .putLong(id.getLeastSignificantBits())
        .array();
  }
}
