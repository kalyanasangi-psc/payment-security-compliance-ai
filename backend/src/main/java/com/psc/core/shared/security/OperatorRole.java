package com.psc.core.shared.security;

import java.util.Arrays;
import java.util.Locale;
import java.util.Optional;

/** Platform operator roles (ADR-0034 §3), granted by workforce IdP groups at sign-in. */
public enum OperatorRole {
  PLATFORM_ADMIN,
  PACK_OPERATOR,
  TENANT_OPERATOR;

  public String code() {
    return name().toLowerCase(Locale.ROOT);
  }

  public static Optional<OperatorRole> fromCode(String code) {
    return Arrays.stream(values()).filter(r -> r.code().equals(code)).findFirst();
  }
}
