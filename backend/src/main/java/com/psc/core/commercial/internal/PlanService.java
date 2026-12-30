package com.psc.core.commercial.internal;

import com.psc.core.audit.AuditLog;
import com.psc.core.audit.AuditOutcome;
import com.psc.core.commercial.internal.persistence.PlanStore;
import com.psc.core.commercial.internal.persistence.PlanStore.Booking;
import com.psc.core.commercial.internal.persistence.PlanStore.Statement;
import com.psc.core.commercial.internal.persistence.PlanStore.Subscription;
import com.psc.core.commercial.internal.persistence.QuotaStore;
import com.psc.core.shared.web.ApiException;
import com.psc.core.shared.web.Cursors;
import com.psc.core.shared.web.Page;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The company's plan, what it costs, and its closed months. No payments (ADR-0026 amendment). */
@Service
@Transactional(propagation = Propagation.MANDATORY)
class PlanService {

  record PlanView(
      String planId,
      int planVersion,
      String name,
      boolean sample,
      String currency,
      long priceCents,
      long standardPriceCents,
      boolean trial,
      String startsAt,
      String endsOn,
      boolean ended) {}

  record StandardView(String packId, String name, String bookedAt) {}

  /**
   * @param plan null for the base plan: the limits everybody has, no price and no end
   * @param thisMonth what the month has cost up to today; it can still change
   */
  record PlanPage(PlanView plan, List<StandardView> standards, MonthlyStatement thisMonth) {

    PlanPage {
      standards = List.copyOf(standards);
    }
  }

  record StatementView(UUID statementId, String closedAt, String contentSha256, JsonNode content) {}

  private final PlanStore plans;
  private final QuotaStore usage;
  private final AuditLog audit;
  private final JsonMapper json;
  private final Clock clock;

  PlanService(PlanStore plans, QuotaStore usage, AuditLog audit, JsonMapper json, Clock clock) {
    this.plans = plans;
    this.usage = usage;
    this.audit = audit;
    this.json = json;
    this.clock = clock;
  }

  /** Refuses anything new once the plan has ended; what is there stays usable. */
  void requireActive() {
    if (plans.current().filter(this::ended).isPresent()) {
      throw new ApiException(
          HttpStatus.FORBIDDEN,
          "PLAN_ENDED",
          "Your company's plan has ended. What is there stays, but nothing new can be started");
    }
  }

  private boolean ended(Subscription s) {
    return s.endsOn() != null && s.endsOn().isBefore(today());
  }

  PlanPage page() {
    List<Subscription> all = plans.all();
    List<Booking> bookings = plans.bookings();
    PlanView view = null;
    MonthlyStatement month = null;
    if (!all.isEmpty()) {
      Subscription s = all.getLast();
      view =
          new PlanView(
              s.planId(),
              s.planVersion(),
              s.name(),
              s.sample(),
              s.currency(),
              s.priceCents(),
              s.standardPriceCents(),
              s.trial(),
              s.startsAt().toInstant().toString(),
              s.endsOn() == null ? null : s.endsOn().toString(),
              ended(s));
      YearMonth now = YearMonth.from(today());
      month =
          MonthlyStatement.of(now, today().plusDays(1), all, bookings, usage.month(now.toString()));
    }
    return new PlanPage(
        view,
        bookings.stream()
            .filter(b -> b.endedAt() == null)
            .map(b -> new StandardView(b.packId(), b.name(), b.bookedAt().toInstant().toString()))
            .toList(),
        month);
  }

  Page<StatementView> statements(Integer limit, String cursor) {
    int size = Cursors.limit(limit);
    LocalDate before = Cursors.decodeLong(cursor).map(LocalDate::ofEpochDay).orElse(null);
    List<Statement> rows = plans.statements(before, size + 1);
    String next = null;
    if (rows.size() > size) {
      rows = rows.subList(0, size);
      next = Cursors.encode(Long.toString(rows.get(size - 1).period().toEpochDay()));
    }
    return new Page<>(
        rows.stream()
            .map(s ->
                new StatementView(
                    s.id(),
                    s.closedAt().toInstant().toString(),
                    s.sha256(),
                    json.readTree(s.content())))
            .toList(),
        next);
  }

  /**
   * Closes every month that ended more than a day ago and is still open, oldest first. A closed one
   * is never written again, so doing this twice changes nothing.
   */
  void closeMonths() {
    List<Subscription> all = plans.all();
    if (all.isEmpty()) {
      return;
    }
    List<Booking> bookings = plans.bookings();
    Set<LocalDate> closed = new HashSet<>(plans.closedPeriods());
    // One day later, so that what was used in the last minutes is recorded.
    YearMonth open =
        YearMonth.from(
            OffsetDateTime.now(clock).withOffsetSameInstant(ZoneOffset.UTC).minusDays(1));
    YearMonth month =
        YearMonth.from(all.getFirst().startsAt().withOffsetSameInstant(ZoneOffset.UTC));
    for (; month.isBefore(open); month = month.plusMonths(1)) {
      LocalDate period = month.atDay(1);
      if (closed.contains(period)) {
        continue;
      }
      MonthlyStatement s =
          MonthlyStatement.of(
              month,
              month.plusMonths(1).atDay(1),
              upTo(all, month),
              bookings,
              usage.month(month.toString()));
      String content = json.writeValueAsString(s);
      Statement row =
          new Statement(
              UUID.randomUUID(),
              period,
              s.currency(),
              s.totalCents(),
              content,
              sha256(content),
              null);
      if (plans.close(row)) {
        audit.record(
            "closeStatement",
            AuditOutcome.SUCCESS,
            "billing_statement",
            row.id().toString(),
            Map.of(
                "period", s.period(),
                "totalCents", Long.toString(s.totalCents()),
                "contentSha256", row.sha256()));
      }
    }
  }

  /** The plans given until the end of the month: later ones say nothing about it. */
  private static List<Subscription> upTo(List<Subscription> all, YearMonth month) {
    OffsetDateTime end = month.plusMonths(1).atDay(1).atStartOfDay().atOffset(ZoneOffset.UTC);
    return all.stream().filter(s -> s.startsAt().isBefore(end)).toList();
  }

  private LocalDate today() {
    return LocalDate.now(clock.withZone(ZoneOffset.UTC));
  }

  private static String sha256(String text) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}
