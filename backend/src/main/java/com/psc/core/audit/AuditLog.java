package com.psc.core.audit;

import java.util.Map;

/**
 * Insert-only audit trail (ADR-0017, FR-AUD). Tenant and actor come from the bound tenant context;
 * events are written in the caller's transaction so they commit or roll back with the change.
 * Details must never contain evidence content, tokens, secrets or payment data.
 */
public interface AuditLog {

  /** Records an event in the current tenant, inside the caller's transaction. */
  void record(
      String action,
      AuditOutcome outcome,
      String subjectType,
      String subjectId,
      Map<String, String> details);

  /** Records an event in the current tenant in its own transaction (for refusals). */
  void recordIndependently(
      String action,
      AuditOutcome outcome,
      String subjectType,
      String subjectId,
      Map<String, String> details);

  /** Records an event that has no tenant (for example sign-in from an unknown IdP). */
  void recordPlatform(String action, AuditOutcome outcome, Map<String, String> details);

  /**
   * Records a platform event with the admin database role inside the admin transaction open on this
   * thread, so it commits or rolls back with the admin action; in its own transaction when none is
   * open (ADR-0034 §6, review 1.3c M7). For refusals that roll back, use {@link #recordPlatform}.
   */
  void recordAdmin(String action, AuditOutcome outcome, Map<String, String> details);
}
