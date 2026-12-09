package com.psc.core.identityaccess.internal.stepup;

import com.psc.core.identityaccess.internal.Action;
import com.psc.core.identityaccess.internal.persistence.StepUpStore;
import com.psc.core.identityaccess.internal.persistence.StepUpStore.Credential;
import com.psc.core.shared.security.Scopes;
import com.psc.core.shared.security.TenantContext;
import com.psc.core.shared.security.TenantContextHolder;
import com.psc.core.shared.web.ApiException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Issues single-use step-up and registration challenges (ADR-0032 §3). */
@Service
public class StepUpChallenges {

  /** Actions whose step-up depends on the request (not flagged stepUp in the contract). */
  public static final Set<String> CONDITIONAL =
      Set.of("switchActiveMembership", "registerWebAuthnCredential");

  /** Step-up actions that also need a tenant-wide membership. */
  static final Set<String> TENANT_WIDE =
      Set.of("grantMembership", "revokeMembership", "decideStepUpRecovery");

  /** Open (unused, unexpired) challenges allowed per user and tenant. */
  static final int MAX_OPEN = 20;

  static final Duration TTL = Duration.ofSeconds(120);
  private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();

  private static final Map<String, String> SUMMARIES =
      Map.of(
          "grantMembership", "Grant a membership",
          "revokeMembership", "Revoke a membership",
          "switchActiveMembership", "Enter another tenant",
          "acceptInvitation", "Accept an invitation to another tenant",
          "revokeWebAuthnCredential", "Remove a security key",
          "registerWebAuthnCredential", "Add a security key",
          "decideStepUpRecovery", "Decide a security-key recovery request");

  /** Issued challenge returned to the client. */
  public record Issued(
      UUID challengeId,
      String nonce,
      Instant expiresAt,
      String summary,
      Map<String, Object> publicKeyOptions) {}

  private final StepUpStore store;
  private final WebAuthnSettings settings;
  private final Clock clock;
  private final SecureRandom random = new SecureRandom();

  StepUpChallenges(StepUpStore store, WebAuthnSettings settings, Clock clock) {
    this.store = store;
    this.settings = settings;
    this.clock = clock;
  }

  /**
   * Issues a challenge when the caller would be authorized for {@code action} apart from step-up
   * and holds at least one active credential.
   */
  @Transactional
  public Issued issue(String action, String resourceType, String resourceId, String digestHex) {
    Action known =
        Action.byOperation(action)
            .filter(a -> !a.admin())
            .filter(a -> a.stepUp() || CONDITIONAL.contains(a.operation()))
            .orElseThrow(
                () -> ApiException.badRequest("UNKNOWN_STEP_UP_ACTION", "Unknown step-up action"));
    TenantContext context = TenantContextHolder.require();
    if (known.access() == Action.Access.ROLES && !context.hasAnyRole(known.roles())) {
      throw ApiException.forbidden("FORBIDDEN", "Operation is not permitted");
    }
    if (TENANT_WIDE.contains(action)) {
      Scopes.requireTenantWide();
    }
    throttle();
    List<Credential> active =
        store.credentials().stream().filter(c -> "active".equals(c.status())).toList();
    if (active.isEmpty()) {
      throw ApiException.forbidden(
          "NO_STEP_UP_CREDENTIAL", "Register a security key before using step-up");
    }
    byte[] nonce = new byte[32];
    random.nextBytes(nonce);
    byte[] challenge = StepUpBinding.challenge(nonce, action, resourceType, resourceId, digestHex);
    UUID id = UUID.randomUUID();
    Instant expires = clock.instant().plus(TTL);
    store.insertChallenge(
        id,
        SessionHash.current(),
        "step_up",
        action,
        resourceType,
        resourceId,
        digestHex,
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
    return new Issued(
        id,
        B64.encodeToString(nonce),
        expires,
        SUMMARIES.getOrDefault(action, action) + " (" + resourceType + " " + resourceId + ")",
        options);
  }

  /** Random registration challenge bound to this session (purpose {@code registration}). */
  @Transactional
  public Map<String, Object> registration(UUID registrationId, String userName) {
    throttle();
    byte[] challenge = new byte[32];
    random.nextBytes(challenge);
    Instant expires = clock.instant().plus(TTL);
    String digest = "0".repeat(64);
    store.insertChallenge(
        registrationId,
        SessionHash.current(),
        "registration",
        "registerWebAuthnCredential",
        "webauthn_credential",
        registrationId.toString(),
        digest,
        challenge,
        expires);
    TenantContext context = TenantContextHolder.require();
    byte[] userHandle = uuidBytes(context.userId().orElseThrow());
    Map<String, Object> publicKey = new LinkedHashMap<>();
    publicKey.put("challenge", B64.encodeToString(challenge));
    publicKey.put("rp", Map.of("id", settings.rpId(), "name", settings.rpName()));
    publicKey.put(
        "user",
        Map.of("id", B64.encodeToString(userHandle), "name", userName, "displayName", userName));
    publicKey.put(
        "pubKeyCredParams",
        List.of(
            Map.of("type", "public-key", "alg", -7), Map.of("type", "public-key", "alg", -257)));
    publicKey.put("timeout", TTL.toMillis());
    publicKey.put(
        "excludeCredentials",
        store.credentials().stream()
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

  private void throttle() {
    if (store.openChallenges() >= MAX_OPEN) {
      throw new ApiException(
          org.springframework.http.HttpStatus.TOO_MANY_REQUESTS,
          "STEP_UP_THROTTLED",
          "Too many open step-up challenges");
    }
  }

  /** Hash of the current session id (for binding registration challenges). */
  public static String currentSessionHash() {
    return SessionHash.current();
  }

  static byte[] uuidBytes(UUID id) {
    return java.nio.ByteBuffer.allocate(16)
        .putLong(id.getMostSignificantBits())
        .putLong(id.getLeastSignificantBits())
        .array();
  }
}
