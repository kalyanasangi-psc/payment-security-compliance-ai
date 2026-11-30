package com.psc.core.shared.security;

import java.util.Locale;
import java.util.Optional;

/** The 12 roles of P09-S48 (FR-IAM-02). Stored lower-case in {@code membership.roles}. */
public enum Role {
  PLATFORM_ADMIN,
  ORG_ADMIN,
  COMPLIANCE_MANAGER,
  SECURITY_MANAGER,
  PRODUCT_OWNER,
  EVIDENCE_CONTRIBUTOR,
  SECURITY_TESTER,
  INTERNAL_ASSESSOR,
  EXTERNAL_ASSESSOR,
  LAB_REVIEWER,
  READONLY_AUDITOR,
  SUPPORT_ENGINEER;

  /** Stored code, for example {@code org_admin}. */
  public String code() {
    return name().toLowerCase(Locale.ROOT);
  }

  /** Unknown codes are ignored (never mapped to a default role). */
  public static Optional<Role> fromCode(String code) {
    for (Role role : values()) {
      if (role.code().equals(code)) {
        return Optional.of(role);
      }
    }
    return Optional.empty();
  }
}
