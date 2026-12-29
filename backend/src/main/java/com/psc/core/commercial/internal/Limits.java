package com.psc.core.commercial.internal;

import com.psc.core.commercial.Quota;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** The limits, the same for every company until there are plans (M9). */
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

  Limits(
      @Value("${psc.quota.ai-cost-usd-per-month}") long aiCostUsd,
      @Value("${psc.quota.ai-runs}") long aiRuns,
      @Value("${psc.quota.storage-gb}") long storageGb,
      @Value("${psc.quota.assessments}") long assessments,
      @Value("${psc.quota.requests-per-minute-person}") long perPerson,
      @Value("${psc.quota.requests-per-minute-company}") long perCompany) {
    this.aiCost = Math.multiplyExact(positive(aiCostUsd), MICROS);
    this.aiRuns = positive(aiRuns);
    this.storage = Math.multiplyExact(positive(storageGb), GIGABYTE);
    this.assessments = positive(assessments);
    this.perPerson = positive(perPerson);
    this.perCompany = positive(perCompany);
  }

  long of(Quota quota) {
    return switch (quota) {
      case AI_COST -> aiCost;
      case AI_RUNS -> aiRuns;
      case STORAGE -> storage;
      case ASSESSMENTS -> assessments;
    };
  }

  long perPerson() {
    return perPerson;
  }

  long perCompany() {
    return perCompany;
  }

  private static long positive(long value) {
    if (value < 1) {
      throw new IllegalStateException("a limit (psc.quota) must be at least 1");
    }
    return value;
  }
}
