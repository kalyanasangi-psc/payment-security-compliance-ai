package com.psc.core.audit;

/** Outcome of an audited action. */
public enum AuditOutcome {
  SUCCESS,
  DENIED,
  FAILURE;

  public String code() {
    return name().toLowerCase(java.util.Locale.ROOT);
  }
}
