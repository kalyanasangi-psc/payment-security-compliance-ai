package com.psc.core.identityaccess.internal.stepup;

import com.webauthn4j.WebAuthnManager;
import com.webauthn4j.converter.AttestedCredentialDataConverter;
import com.webauthn4j.converter.util.ObjectConverter;
import com.webauthn4j.data.client.Origin;
import com.webauthn4j.data.client.challenge.DefaultChallenge;
import com.webauthn4j.server.ServerProperty;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Relying-party configuration and the webauthn4j manager (ADR-0032 §1–2). */
@Component
public class WebAuthnSettings {

  private final String rpId;
  private final String rpName;
  private final Set<Origin> origins;
  private final Duration firstEnrolmentWindow;
  private final ObjectConverter converter = new ObjectConverter();
  private final WebAuthnManager manager = WebAuthnManager.createNonStrictWebAuthnManager(converter);
  private final AttestedCredentialDataConverter credentialData =
      new AttestedCredentialDataConverter(converter);

  WebAuthnSettings(
      @Value("${psc.webauthn.rp-id}") String rpId,
      @Value("${psc.webauthn.rp-name:Payment Security Compliance}") String rpName,
      @Value("${psc.webauthn.origins}") List<String> origins,
      @Value("${psc.webauthn.first-enrolment-window:5m}") Duration firstEnrolmentWindow) {
    if (origins.isEmpty()) {
      throw new IllegalStateException("psc.webauthn.origins must list at least one origin");
    }
    this.rpId = rpId;
    this.rpName = rpName;
    this.origins = origins.stream().map(Origin::create).collect(Collectors.toUnmodifiableSet());
    this.firstEnrolmentWindow = firstEnrolmentWindow;
  }

  public String rpId() {
    return rpId;
  }

  public String rpName() {
    return rpName;
  }

  public Set<Origin> origins() {
    return origins;
  }

  public Duration firstEnrolmentWindow() {
    return firstEnrolmentWindow;
  }

  /** Expected origin allowlist, RP id and challenge; cross-origin (iframe) use is not allowed. */
  public ServerProperty serverProperty(byte[] challenge) {
    return ServerProperty.builder()
        .origins(origins)
        .rpId(rpId)
        .challenge(new DefaultChallenge(challenge))
        .build();
  }

  public WebAuthnManager manager() {
    return manager;
  }

  public AttestedCredentialDataConverter credentialData() {
    return credentialData;
  }
}
