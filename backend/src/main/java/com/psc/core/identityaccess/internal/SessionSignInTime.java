package com.psc.core.identityaccess.internal;

import com.psc.core.identityaccess.internal.credentials.SignInTime;
import java.time.Instant;
import java.util.Optional;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

/**
 * When the user last really authenticated at the IdP ({@code auth_time} of the ID token kept in the
 * session's {@link PscAuthentication}); empty when the IdP did not report it. Silent SSO re-use
 * does not make a session "fresh" (review M1).
 */
@Component
class SessionSignInTime implements SignInTime {

  @Override
  public Optional<Instant> current() {
    Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
    return authentication instanceof PscAuthentication psc
        ? psc.idpAuthenticatedAt()
        : Optional.empty();
  }
}
