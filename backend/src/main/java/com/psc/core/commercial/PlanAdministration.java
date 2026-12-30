package com.psc.core.commercial;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * Which plan a company has, for the admin listener (ADR-0026 amendment). A plan is given only for a
 * request a second operator approved; the database function of V40 checks that again.
 */
public interface PlanAdministration {

  /** A version of a plan; prices in whole cents a month. */
  record Plan(
      String planId,
      int planVersion,
      String name,
      boolean sample,
      String currency,
      long priceCents,
      long standardPriceCents,
      int trialDays) {}

  List<Plan> plans();

  /**
   * Why this cannot be assigned now, or null: UNKNOWN_PLAN, NO_TRIAL, TRIAL_USED, UNKNOWN_TENANT.
   */
  String refusal(UUID tenantId, String planId, int planVersion, boolean trial, LocalDate endsOn);

  /** Inside the approval's admin transaction; closes the request. Returns the subscription. */
  UUID assign(UUID requestId, UUID approvedBy, String rationale);
}
