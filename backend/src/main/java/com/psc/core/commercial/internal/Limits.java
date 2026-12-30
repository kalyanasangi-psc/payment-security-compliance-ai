package com.psc.core.commercial.internal;

import com.psc.core.commercial.Quota;
import com.psc.core.commercial.internal.persistence.PlanStore;
import com.psc.core.commercial.internal.persistence.PlanStore.Subscription;
import com.psc.core.commercial.internal.persistence.QuotaStore.RequestLimits;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** The limits: of the company's plan, or the settings for a company without one (base plan). */
@Component
class Limits {

  private static final long MICROS = 1_000_000;
  private static final long GIGABYTE = 1L << 30;

  private final long aiCost;
  private final long aiRuns;
  private final long storage;
  private final long assessments;
  private final long perPerson;
  private final long perCompany;
  private final PlanStore plans;

  Limits(
      PlanStore plans,
      @Value("${psc.quota.ai-cost-usd-per-month}") long aiCostUsd,
      @Value("${psc.quota.ai-runs}") long aiRuns,
      @Value("${psc.quota.storage-gb}") long storageGb,
      @Value("${psc.quota.assessments}") long assessments,
      @Value("${psc.quota.requests-per-minute-person}") long perPerson,
      @Value("${psc.quota.requests-per-minute-company}") long perCompany) {
    this.plans = plans;
    this.aiCost = Math.multiplyExact(positive(aiCostUsd), MICROS);
    this.aiRuns = positive(aiRuns);
    this.storage = Math.multiplyExact(positive(storageGb), GIGABYTE);
    this.assessments = positive(assessments);
    this.perPerson = positive(perPerson);
    this.perCompany = positive(perCompany);
  }

  /** Within a transaction of the company. */
  long of(Quota quota) {
    Subscription plan = plans.current().orElse(null);
    if (plan != null) {
      return switch (quota) {
        case AI_COST -> Math.multiplyExact(plan.aiCostUsd(), MICROS);
        case AI_RUNS -> plan.aiRuns();
        case STORAGE -> Math.multiplyExact(plan.storageGb(), GIGABYTE);
        case ASSESSMENTS -> plan.assessments();
      };
    }
    return switch (quota) {
      case AI_COST -> aiCost;
      case AI_RUNS -> aiRuns;
      case STORAGE -> storage;
      case ASSESSMENTS -> assessments;
    };
  }

  /** Requests a minute; {@code plan}: what the company's plan says, or null. */
  RequestLimits requests(RequestLimits plan) {
    return plan == null ? new RequestLimits(perPerson, perCompany) : plan;
  }

  /** Within a transaction of the company. */
  RequestLimits requests() {
    return requests(
        plans
            .current()
            .map(p -> new RequestLimits(p.requestsPerson(), p.requestsCompany()))
            .orElse(null));
  }

  private static long positive(long value) {
    if (value < 1) {
      throw new IllegalStateException("a limit (psc.quota) must be at least 1");
    }
    return value;
  }
}
