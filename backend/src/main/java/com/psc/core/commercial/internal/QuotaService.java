package com.psc.core.commercial.internal;

import com.psc.core.commercial.Metered;
import com.psc.core.commercial.Quota;
import com.psc.core.commercial.Quotas;
import com.psc.core.commercial.internal.persistence.QuotaStore;
import com.psc.core.shared.persistence.Outbox;
import com.psc.core.shared.web.ApiException;
import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Compares what is in use with the limits. */
@Service
class QuotaService implements Quotas {

  /** Announced when a quota reaches a new level; the subject is its counter row. */
  static final String LEVEL_REACHED = "quota.level_reached";

  static final String SUBJECT = "quota";

  private final Map<Quota, Metered> meters = new EnumMap<>(Quota.class);
  private final Limits limits;
  private final PlanService plans;
  private final QuotaStore store;
  private final RefusalAudit refusals;
  private final Outbox outbox;
  private final Clock clock;

  QuotaService(
      List<Metered> metered,
      Limits limits,
      PlanService plans,
      QuotaStore store,
      RefusalAudit refusals,
      Outbox outbox,
      Clock clock) {
    for (Metered m : metered) {
      if (meters.put(m.quota(), m) != null) {
        throw new IllegalStateException("two meters for " + m.quota());
      }
    }
    if (meters.size() != Quota.values().length) {
      throw new IllegalStateException("a quota has no meter");
    }
    this.limits = limits;
    this.plans = plans;
    this.store = store;
    this.refusals = refusals;
    this.outbox = outbox;
    this.clock = clock;
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public void require(Quota quota, long amount) {
    if (quota == Quota.ASSESSMENTS || quota == Quota.AI_RUNS) {
      plans.requireActive();
    }
    store.lock(quota.code()); // before counting: see Quotas
    long used = used(quota);
    long limit = limits.of(quota);
    if (used + amount > limit) {
      refusals.refused(
          quota.code(),
          Map.of(
              "used", Long.toString(used),
              "asked", Long.toString(amount),
              "limit", Long.toString(limit)));
      ApiException refusal =
          new ApiException(
                  HttpStatus.TOO_MANY_REQUESTS,
                  "QUOTA_EXCEEDED",
                  "Your company has reached its limit for " + words(quota))
              .withProperty("quota", quota.code());
      throw switch (quota) {
        case AI_COST -> refusal.withProperty("retryAfterSeconds", untilNextMonth().toSeconds());
        case AI_RUNS -> refusal.withProperty("retryAfterSeconds", 60L);
        case STORAGE, ASSESSMENTS -> refusal;
      };
    }
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public void requireActivePlan() {
    plans.requireActive();
  }

  private static String words(Quota quota) {
    return switch (quota) {
      case AI_COST -> "AI cost this month";
      case AI_RUNS -> "AI runs at the same time";
      case STORAGE -> "stored evidence";
      case ASSESSMENTS -> "open assessments";
    };
  }

  long used(Quota quota) {
    return meters.get(quota).used();
  }

  /** Announces every quota that reached 80% or 100% since it was last looked at. */
  @Transactional(propagation = Propagation.MANDATORY)
  void watch() {
    for (Quota quota : List.of(Quota.AI_COST, Quota.STORAGE, Quota.ASSESSMENTS)) {
      int before = store.lock(quota.code());
      long used = used(quota);
      long limit = limits.of(quota);
      int now = used >= limit ? 100 : used >= limit - limit / 5 ? 80 : 0;
      if (now != before) {
        String id = store.level(quota.code(), now).toString();
        if (now > before) {
          outbox.append(LEVEL_REACHED, SUBJECT, id, List.of());
        }
      }
    }
  }

  OffsetDateTime nextMonth() {
    return OffsetDateTime.now(clock)
        .withOffsetSameInstant(ZoneOffset.UTC)
        .truncatedTo(ChronoUnit.DAYS)
        .withDayOfMonth(1)
        .plusMonths(1);
  }

  private Duration untilNextMonth() {
    return Duration.between(OffsetDateTime.now(clock), nextMonth()).plusSeconds(1);
  }
}
