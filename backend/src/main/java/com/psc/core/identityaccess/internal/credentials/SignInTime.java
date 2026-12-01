package com.psc.core.identityaccess.internal.credentials;

import java.time.Instant;
import java.util.Optional;

/** When the user last authenticated at the IdP (auth_time), if reported. */
public interface SignInTime {

  Optional<Instant> current();
}
