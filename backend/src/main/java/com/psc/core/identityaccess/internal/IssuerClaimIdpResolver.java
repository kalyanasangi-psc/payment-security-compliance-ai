package com.psc.core.identityaccess.internal;

import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;

/**
 * Local development and tests: the mock OIDC provider stands in for Cognito, and the {@code idp}
 * claim stands in for Cognito's {@code identities[].providerName} (set by Cognito, not the user).
 * Refuses to start outside the {@code local} and {@code test} profiles. The production resolver for
 * Cognito follows in increment 1.7.
 */
@Component
@ConditionalOnProperty(name = "psc.identity.idp-resolution", havingValue = "issuer-claim")
class IssuerClaimIdpResolver implements IdpResolver {

  IssuerClaimIdpResolver(Environment environment) {
    if (!environment.acceptsProfiles(Profiles.of("local | test"))) {
      throw new IllegalStateException(
          "issuer-claim IdP resolution runs only with the local or test profile");
    }
  }

  @Override
  public String idpKey(String issuer, Map<String, Object> claims) {
    Object key = claims.get("idp");
    return key instanceof String value && value.length() <= 128 ? value : "";
  }
}
