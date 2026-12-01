package com.psc.core.identityaccess.internal.stepup;

import com.psc.core.audit.AuditLog;
import com.psc.core.audit.AuditOutcome;
import com.psc.core.identityaccess.internal.persistence.StepUpStore;
import com.psc.core.identityaccess.internal.persistence.StepUpStore.Challenge;
import com.psc.core.identityaccess.internal.persistence.StepUpStore.Credential;
import com.psc.core.shared.persistence.Outbox;
import com.psc.core.shared.web.ApiException;
import com.webauthn4j.converter.exception.DataConversionException;
import com.webauthn4j.credential.CredentialRecordImpl;
import com.webauthn4j.data.AuthenticationData;
import com.webauthn4j.data.AuthenticationParameters;
import com.webauthn4j.data.AuthenticatorTransport;
import com.webauthn4j.data.attestation.statement.NoneAttestationStatement;
import com.webauthn4j.server.ServerProperty;
import com.webauthn4j.verifier.exception.MaliciousCounterValueException;
import com.webauthn4j.verifier.exception.VerificationException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * Verifies the {@code X-Step-Up-Assertion} for a binding (ADR-0032 §5). The challenge is consumed
 * in its own committed transaction first, so it is single-use even when verification or the
 * operation fails; signature, origin, RP id, UV/UP and counter are then checked with webauthn4j.
 */
@Service
public class StepUpVerifier {

  /** Proof of a verified step-up, recorded in the operation's audit details. */
  public record Verified(
      UUID credentialId, UUID challengeId, StepUpBinding binding, String digest) {

    /**
     * Step-up evidence kept in the audit trail (ADR-0032 Compliance): credential, challenge,
     * binding.
     */
    public Map<String, String> auditDetails() {
      return Map.of(
          "stepUpCredential", credentialId.toString(),
          "stepUpChallenge", challengeId.toString(),
          "stepUpAction", binding.action(),
          "stepUpResourceType", binding.resourceType(),
          "stepUpResourceId", binding.resourceId(),
          "stepUpDigest", digest);
    }
  }

  private static final int MAX_HEADER = 8192;

  private final StepUpStore store;
  private final WebAuthnSettings settings;
  private final TransactionTemplate independent;
  private final JsonMapper json;
  private final AuditLog audit;
  private final Outbox outbox;

  StepUpVerifier(
      StepUpStore store,
      WebAuthnSettings settings,
      TransactionTemplate transactions,
      JsonMapper json,
      AuditLog audit,
      Outbox outbox) {
    this.store = store;
    this.settings = settings;
    this.independent = new TransactionTemplate(transactions.getTransactionManager());
    this.independent.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    this.json = json;
    this.audit = audit;
    this.outbox = outbox;
  }

  /** Verifies the assertion for this binding or throws 403 STEP_UP_REQUIRED / STEP_UP_INVALID. */
  @Transactional(propagation = Propagation.MANDATORY)
  public Verified verify(StepUpBinding binding, String assertionHeader) {
    if (assertionHeader == null || assertionHeader.isBlank()) {
      throw required();
    }
    if (assertionHeader.length() > MAX_HEADER) {
      throw invalid(binding, "too_long");
    }
    AuthenticationData data;
    try {
      String assertion =
          new String(Base64.getUrlDecoder().decode(assertionHeader), StandardCharsets.UTF_8);
      data = settings.manager().parseAuthenticationResponseJSON(assertion);
    } catch (IllegalArgumentException | DataConversionException | JacksonException e) {
      throw invalid(binding, "malformed");
    }
    if (data.getCollectedClientData() == null || data.getCredentialId() == null) {
      throw invalid(binding, "malformed");
    }
    if (Boolean.TRUE.equals(data.getCollectedClientData().getCrossOrigin())) {
      throw invalid(binding, "cross_origin");
    }
    byte[] presented = data.getCollectedClientData().getChallenge().getValue();
    String digest;
    try {
      digest = binding.digest(json);
    } catch (IllegalArgumentException e) {
      throw ApiException.badRequest("INVALID_REQUEST", "The request is not valid");
    }
    String session = SessionHash.current();
    Optional<Challenge> challenge =
        independent.execute(s ->
            store.consume(
                presented,
                session,
                "step_up",
                binding.action(),
                binding.resourceType(),
                binding.resourceId(),
                digest));
    if (challenge == null || challenge.isEmpty()) {
      throw invalid(binding, "challenge_not_matched");
    }
    Credential credential =
        store
            .credentialByRawId(data.getCredentialId())
            .filter(c -> "active".equals(c.status()))
            .orElseThrow(() -> invalid(binding, "credential_not_active"));
    ServerProperty server = settings.serverProperty(challenge.get().challenge());
    AuthenticationParameters parameters =
        new AuthenticationParameters(
            server, record(credential), List.of(credential.credentialId()), true, true);
    try {
      settings.manager().verify(data, parameters);
    } catch (MaliciousCounterValueException e) {
      independent.executeWithoutResult(s -> {
        if (store.setStatus(credential.id(), "active", "suspended", "counter_regression")) {
          audit.record(
              "suspendWebAuthnCredential",
              AuditOutcome.SUCCESS,
              "webauthn_credential",
              credential.id().toString(),
              Map.of("reason", "counter_regression"));
          outbox.append(
              "webauthn_credential.suspended",
              "webauthn_credential",
              credential.id().toString(),
              List.of());
        }
      });
      throw invalid(binding, "counter_regression");
    } catch (VerificationException e) {
      throw invalid(binding, "verification_failed");
    }
    if (!data.getAuthenticatorData().isFlagUP() || !data.getAuthenticatorData().isFlagUV()) {
      throw invalid(binding, "user_not_verified");
    }
    store.recordUse(credential.id(), data.getAuthenticatorData().getSignCount());
    return new Verified(credential.id(), challenge.get().id(), binding, digest);
  }

  CredentialRecordImpl record(Credential credential) {
    Set<AuthenticatorTransport> transports =
        credential.transports().stream()
            .map(AuthenticatorTransport::create)
            .collect(Collectors.toUnmodifiableSet());
    return new CredentialRecordImpl(
        new NoneAttestationStatement(),
        credential.uvInitialized(),
        credential.backupEligible(),
        credential.backupState(),
        credential.signCount(),
        settings.credentialData().convert(credential.attestedCredentialData()),
        null,
        null,
        null,
        transports);
  }

  private static ApiException required() {
    return ApiException.forbidden(
        "STEP_UP_REQUIRED", "This operation requires step-up authentication");
  }

  private ApiException invalid(StepUpBinding binding, String reason) {
    audit.recordIndependently(
        binding.action(),
        AuditOutcome.DENIED,
        binding.resourceType(),
        binding.resourceId(),
        Map.of("reason", "step_up_" + reason));
    return ApiException.forbidden("STEP_UP_INVALID", "Step-up verification failed");
  }
}
