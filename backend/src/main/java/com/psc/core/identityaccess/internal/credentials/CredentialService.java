package com.psc.core.identityaccess.internal.credentials;

import com.psc.core.audit.AuditLog;
import com.psc.core.audit.AuditOutcome;
import com.psc.core.identityaccess.internal.persistence.IdentityRepository;
import com.psc.core.identityaccess.internal.persistence.RecoveryStore;
import com.psc.core.identityaccess.internal.persistence.StepUpStore;
import com.psc.core.identityaccess.internal.persistence.StepUpStore.Challenge;
import com.psc.core.identityaccess.internal.persistence.StepUpStore.Credential;
import com.psc.core.identityaccess.internal.stepup.StepUpBinding;
import com.psc.core.identityaccess.internal.stepup.StepUpChallenges;
import com.psc.core.identityaccess.internal.stepup.StepUpVerifier;
import com.psc.core.identityaccess.internal.stepup.WebAuthnSettings;
import com.psc.core.shared.persistence.Outbox;
import com.psc.core.shared.security.TenantContextHolder;
import com.psc.core.shared.web.ApiException;
import com.webauthn4j.converter.exception.DataConversionException;
import com.webauthn4j.data.AuthenticatorTransport;
import com.webauthn4j.data.PublicKeyCredentialParameters;
import com.webauthn4j.data.PublicKeyCredentialType;
import com.webauthn4j.data.RegistrationData;
import com.webauthn4j.data.RegistrationParameters;
import com.webauthn4j.data.attestation.authenticator.AttestedCredentialData;
import com.webauthn4j.data.attestation.authenticator.AuthenticatorData;
import com.webauthn4j.data.attestation.statement.COSEAlgorithmIdentifier;
import com.webauthn4j.verifier.exception.VerificationException;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Credential enrolment and removal (ADR-0032 §6–8). Enrolment paths, checked when options are
 * issued and again at completion:
 *
 * <ul>
 *   <li>FIRST: the user never had a credential and signed in at most 5 minutes ago;
 *   <li>RECOVERY: an approved recovery passed its 24 h cool-down, no active credential, fresh
 *       sign-in; completing it revokes the suspended credentials;
 *   <li>STEP_UP: the user has an active credential and presents a step-up assertion.
 * </ul>
 */
@Service
public class CredentialService {

  /** How a registration is allowed. */
  public enum Path {
    FIRST,
    RECOVERY,
    STEP_UP
  }

  /** Credential view (no key material). */
  public record CredentialView(
      UUID credentialId,
      String label,
      String status,
      String aaguid,
      OffsetDateTime createdAt,
      OffsetDateTime lastUsedAt) {}

  private static final List<PublicKeyCredentialParameters> ALGORITHMS =
      List.of(
          new PublicKeyCredentialParameters(
              PublicKeyCredentialType.PUBLIC_KEY, COSEAlgorithmIdentifier.ES256),
          new PublicKeyCredentialParameters(
              PublicKeyCredentialType.PUBLIC_KEY, COSEAlgorithmIdentifier.RS256));

  private final StepUpStore store;
  private final RecoveryStore recoveries;
  private final IdentityRepository identities;
  private final StepUpChallenges challenges;
  private final StepUpVerifier verifier;
  private final WebAuthnSettings settings;
  private final AuditLog audit;
  private final Outbox outbox;
  private final Clock clock;
  private final JsonMapper json;
  private final TransactionTemplate independent;

  CredentialService(
      StepUpStore store,
      RecoveryStore recoveries,
      IdentityRepository identities,
      StepUpChallenges challenges,
      StepUpVerifier verifier,
      WebAuthnSettings settings,
      AuditLog audit,
      Outbox outbox,
      Clock clock,
      JsonMapper json,
      TransactionTemplate transactions) {
    this.store = store;
    this.recoveries = recoveries;
    this.identities = identities;
    this.challenges = challenges;
    this.verifier = verifier;
    this.settings = settings;
    this.audit = audit;
    this.outbox = outbox;
    this.clock = clock;
    this.json = json;
    this.independent = new TransactionTemplate(transactions.getTransactionManager());
    this.independent.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
  }

  /** Issues registration options when one of the enrolment paths applies. */
  @Transactional
  public Map<String, Object> options(Optional<Instant> authenticatedAt) {
    requireHome();
    path(authenticatedAt);
    UUID userId = userId();
    String name = identities.currentUserEmail(userId).orElse(userId.toString());
    return challenges.registration(UUID.randomUUID(), name);
  }

  /** Completes a registration; {@code stepUpHeader} is required on the STEP_UP path. */
  @Transactional
  public CredentialView register(
      Optional<Instant> authenticatedAt,
      UUID registrationId,
      String label,
      JsonNode credential,
      JsonNode rawBody,
      String stepUpHeader) {
    requireHome();
    store.lockUser();
    Path path = path(authenticatedAt);
    Map<String, String> details = new java.util.HashMap<>(Map.of("path", path.name()));
    if (path == Path.STEP_UP) {
      details.putAll(
          verifier
              .verify(
                  new StepUpBinding(
                      "registerWebAuthnCredential",
                      "webauthn_credential",
                      registrationId.toString(),
                      rawBody),
                  stepUpHeader)
              .auditDetails());
    }
    String session = sessionHash();
    Optional<Challenge> challenge =
        independent.execute(s -> store.consumeRegistration(registrationId, session));
    if (challenge == null || challenge.isEmpty()) {
      throw ApiException.forbidden("REGISTRATION_EXPIRED", "Registration options expired or used");
    }
    RegistrationData data;
    try {
      data =
          settings
              .manager()
              .verifyRegistrationResponseJSON(
                  json.writeValueAsString(credential),
                  new RegistrationParameters(
                      settings.serverProperty(challenge.get().challenge()),
                      ALGORITHMS,
                      true,
                      true));
    } catch (DataConversionException
        | VerificationException
        | IllegalArgumentException
        | JacksonException e) {
      throw ApiException.badRequest("INVALID_REGISTRATION", "The registration is not valid");
    }
    if (Boolean.TRUE.equals(data.getCollectedClientData().getCrossOrigin())) {
      throw ApiException.badRequest("INVALID_REGISTRATION", "The registration is not valid");
    }
    AuthenticatorData<?> authenticator = data.getAttestationObject().getAuthenticatorData();
    // Defence in depth: require user presence and verification flags explicitly (ADR-0032 §2).
    if (!authenticator.isFlagUP() || !authenticator.isFlagUV()) {
      throw ApiException.badRequest("INVALID_REGISTRATION", "The registration is not valid");
    }
    AttestedCredentialData attested = authenticator.getAttestedCredentialData();
    if (store.credentialByRawId(attested.getCredentialId()).isPresent()) {
      throw ApiException.conflict("CREDENTIAL_EXISTS", "This security key is already registered");
    }
    UUID id = UUID.randomUUID();
    Set<AuthenticatorTransport> transports =
        data.getTransports() == null ? Set.of() : data.getTransports();
    store.insertCredential(
        id,
        attested.getCredentialId(),
        settings.credentialData().convert(attested),
        authenticator.getSignCount(),
        authenticator.isFlagUV(),
        authenticator.isFlagBE(),
        authenticator.isFlagBS(),
        attested.getAaguid() == null ? null : attested.getAaguid().getValue(),
        transports.stream().map(AuthenticatorTransport::getValue).toList(),
        label);
    if (path == Path.RECOVERY) {
      recoveries
          .open(userId())
          .filter(r -> "approved".equals(r.status()))
          .ifPresent(r -> {
            recoveries.complete(r.id());
            store.revokeSuspended();
            details.put("recoveryRequest", r.id().toString());
          });
    }
    audit.record(
        "registerWebAuthnCredential",
        AuditOutcome.SUCCESS,
        "webauthn_credential",
        id.toString(),
        details);
    outbox.append(
        "webauthn_credential.registered",
        "webauthn_credential",
        id.toString(),
        List.of(userId().toString()));
    return view(
        store.credentials().stream().filter(c -> c.id().equals(id)).findFirst().orElseThrow());
  }

  @Transactional(readOnly = true)
  public List<CredentialView> list() {
    return store.credentials().stream().map(CredentialService::view).toList();
  }

  /** Revokes one of the user's credentials (step-up; never the last active one). */
  @Transactional
  public void revoke(UUID credentialId, String stepUpHeader) {
    requireHome();
    store.lockUser();
    StepUpVerifier.Verified verified =
        verifier.verify(
            StepUpBinding.of(
                "revokeWebAuthnCredential", "webauthn_credential", credentialId.toString()),
            stepUpHeader);
    Credential target =
        store.credentials().stream()
            .filter(c -> c.id().equals(credentialId) && !"revoked".equals(c.status()))
            .findFirst()
            .orElseThrow(ApiException::notFound);
    if ("active".equals(target.status()) && store.countActive() <= 1) {
      throw ApiException.conflict(
          "LAST_CREDENTIAL", "The last active security key cannot be removed");
    }
    store.setStatus(target.id(), target.status(), "revoked", "user_removed");
    audit.record(
        "revokeWebAuthnCredential",
        AuditOutcome.SUCCESS,
        "webauthn_credential",
        credentialId.toString(),
        verified.auditDetails());
  }

  /** The enrolment path that applies now, or 403 ENROLMENT_NOT_ALLOWED. */
  Path path(Optional<Instant> authenticatedAt) {
    if (store.countActive() > 0) {
      return Path.STEP_UP;
    }
    // Fresh = the IdP reports a real authentication (auth_time) within the window; sign in with
    // GET /auth/login?reauth=true to force one.
    boolean fresh =
        authenticatedAt
            .map(t -> !t.plus(settings.firstEnrolmentWindow()).isBefore(clock.instant()))
            .orElse(false);
    if (!fresh) {
      throw notAllowed("Sign in again to register a security key");
    }
    if (store.countAll() == 0) {
      return Path.FIRST;
    }
    boolean recoveryReady =
        recoveries
            .open(userId())
            .filter(r -> "approved".equals(r.status()))
            .filter(
                r -> r.eligibleAt() != null && !r.eligibleAt().toInstant().isAfter(clock.instant()))
            .isPresent();
    if (recoveryReady) {
      return Path.RECOVERY;
    }
    throw notAllowed("A security-key recovery must be approved and its cool-down completed");
  }

  /** Credentials are managed from the home tenant only, where their audit trail lives (L3). */
  private void requireHome() {
    UUID membership =
        TenantContextHolder.require().membershipId().orElseThrow(ApiException::unauthorized);
    boolean home =
        identities.userMemberships().stream()
            .anyMatch(m -> m.home() && m.membershipId().equals(membership));
    if (!home) {
      throw ApiException.conflict("SWITCH_TO_HOME", "Manage security keys from your home tenant");
    }
  }

  private static ApiException notAllowed(String detail) {
    return ApiException.forbidden("ENROLMENT_NOT_ALLOWED", detail);
  }

  private static UUID userId() {
    return TenantContextHolder.require().userId().orElseThrow(ApiException::unauthorized);
  }

  private static String sessionHash() {
    return com.psc.core.identityaccess.internal.stepup.StepUpChallenges.currentSessionHash();
  }

  static CredentialView view(Credential c) {
    return new CredentialView(
        c.id(),
        c.label(),
        c.status(),
        c.aaguid() == null ? null : c.aaguid().toString(),
        c.createdAt(),
        c.lastUsedAt());
  }
}
