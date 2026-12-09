package com.psc.core.identityaccess.internal.stepup;

import com.psc.core.identityaccess.internal.persistence.StepUpStore.Credential;
import com.webauthn4j.converter.exception.DataConversionException;
import com.webauthn4j.credential.CredentialRecordImpl;
import com.webauthn4j.data.AuthenticationData;
import com.webauthn4j.data.AuthenticationParameters;
import com.webauthn4j.data.AuthenticatorTransport;
import com.webauthn4j.data.PublicKeyCredentialParameters;
import com.webauthn4j.data.PublicKeyCredentialType;
import com.webauthn4j.data.RegistrationData;
import com.webauthn4j.data.RegistrationParameters;
import com.webauthn4j.data.attestation.authenticator.AuthenticatorData;
import com.webauthn4j.data.attestation.statement.COSEAlgorithmIdentifier;
import com.webauthn4j.data.attestation.statement.NoneAttestationStatement;
import com.webauthn4j.verifier.exception.MaliciousCounterValueException;
import com.webauthn4j.verifier.exception.VerificationException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The WebAuthn checks shared by tenant users and platform operators (ADR-0032, ADR-0034 §4):
 * parsing and verifying a step-up assertion (signature, origin, RP id, challenge, UP and UV flags,
 * counter) and verifying a registration. Callers own challenge consumption and credential storage.
 */
public final class WebAuthnChecks {

  /** A refused assertion or registration; {@code reason} is a fixed audit code. */
  public static final class Invalid extends Exception {
    private static final long serialVersionUID = 1L;
    private final String reason;

    Invalid(String reason) {
      super(reason);
      this.reason = reason;
    }

    public String reason() {
      return reason;
    }
  }

  /** The authenticator's signature counter went backwards (possible cloned key). */
  public static final class CounterRegression extends Exception {
    private static final long serialVersionUID = 1L;
  }

  static final int MAX_HEADER = 8192;

  static final List<PublicKeyCredentialParameters> ALGORITHMS =
      List.of(
          new PublicKeyCredentialParameters(
              PublicKeyCredentialType.PUBLIC_KEY, COSEAlgorithmIdentifier.ES256),
          new PublicKeyCredentialParameters(
              PublicKeyCredentialType.PUBLIC_KEY, COSEAlgorithmIdentifier.RS256));

  private WebAuthnChecks() {}

  /** Decodes the {@code X-Step-Up-Assertion} header (base64url JSON) into assertion data. */
  public static AuthenticationData parseAssertion(WebAuthnSettings settings, String header)
      throws Invalid {
    if (header.length() > MAX_HEADER) {
      throw new Invalid("too_long");
    }
    AuthenticationData data;
    try {
      String assertion = new String(Base64.getUrlDecoder().decode(header), StandardCharsets.UTF_8);
      data = settings.manager().parseAuthenticationResponseJSON(assertion);
    } catch (IllegalArgumentException | DataConversionException | JacksonException e) {
      throw new Invalid("malformed");
    }
    if (data.getCollectedClientData() == null || data.getCredentialId() == null) {
      throw new Invalid("malformed");
    }
    if (Boolean.TRUE.equals(data.getCollectedClientData().getCrossOrigin())) {
      throw new Invalid("cross_origin");
    }
    return data;
  }

  /** The challenge bytes the client signed. */
  public static byte[] presentedChallenge(AuthenticationData data) {
    return data.getCollectedClientData().getChallenge().getValue();
  }

  /** Verifies the assertion against the consumed challenge and the stored credential. */
  public static void verifyAssertion(
      WebAuthnSettings settings, AuthenticationData data, byte[] challenge, Credential credential)
      throws Invalid, CounterRegression {
    AuthenticationParameters parameters =
        new AuthenticationParameters(
            settings.serverProperty(challenge),
            record(settings, credential),
            List.of(credential.credentialId()),
            true,
            true);
    try {
      settings.manager().verify(data, parameters);
    } catch (MaliciousCounterValueException e) {
      throw new CounterRegression();
    } catch (VerificationException e) {
      throw new Invalid("verification_failed");
    }
    if (!data.getAuthenticatorData().isFlagUP() || !data.getAuthenticatorData().isFlagUV()) {
      throw new Invalid("user_not_verified");
    }
  }

  static CredentialRecordImpl record(WebAuthnSettings settings, Credential credential) {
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

  /** Verifies a registration response against its challenge; UP and UV are required. */
  public static RegistrationData verifyRegistration(
      WebAuthnSettings settings, JsonMapper json, JsonNode credential, byte[] challenge)
      throws Invalid {
    RegistrationData data;
    try {
      data =
          settings
              .manager()
              .verifyRegistrationResponseJSON(
                  json.writeValueAsString(credential),
                  new RegistrationParameters(
                      settings.serverProperty(challenge), ALGORITHMS, true, true));
    } catch (DataConversionException
        | VerificationException
        | IllegalArgumentException
        | JacksonException e) {
      throw new Invalid("invalid_registration");
    }
    if (Boolean.TRUE.equals(data.getCollectedClientData().getCrossOrigin())) {
      throw new Invalid("invalid_registration");
    }
    AuthenticatorData<?> authenticator = data.getAttestationObject().getAuthenticatorData();
    if (!authenticator.isFlagUP() || !authenticator.isFlagUV()) {
      throw new Invalid("invalid_registration");
    }
    return data;
  }
}
