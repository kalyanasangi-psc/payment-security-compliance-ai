package com.psc.core.commercial.internal;

import com.psc.core.commercial.internal.persistence.PlanStore.Booking;
import com.psc.core.commercial.internal.persistence.PlanStore.Subscription;
import com.psc.core.commercial.internal.persistence.QuotaStore.Month;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * What a month costs by the prices of the plans. Counted by days (UTC): a day belongs to the plan
 * that was given last on it, and to a standard that was booked at any time of it. Every line is
 * rounded to whole cents, half a cent up; the total is the sum of the lines. Days of a trial, after
 * a plan's last day and before the first plan cost nothing.
 *
 * @param period for example {@code 2026-12}
 */
record MonthlyStatement(
    String schemaVersion,
    String period,
    String note,
    boolean sample,
    String currency,
    List<Line> lines,
    long totalCents,
    Usage usage) {

  static final String NOTE = "This is not an invoice. Nothing is collected.";
  static final String SAMPLE_NOTE = NOTE + " The plans and prices are invented samples.";

  /**
   * @param kind plan or standard
   * @param packId the standard, or null
   */
  record Line(
      String kind,
      String label,
      String planId,
      int planVersion,
      String packId,
      int days,
      int daysInMonth,
      long monthlyPriceCents,
      boolean trial,
      long amountCents) {}

  /** What was used, for information; it changes no amount. */
  record Usage(long aiCostMicros, long aiTokens, long evidenceBytes, long assessments) {}

  MonthlyStatement {
    lines = List.copyOf(lines);
  }

  /**
   * @param until the first day that does not count yet, or later than the month for a whole one
   */
  static MonthlyStatement of(
      YearMonth month,
      LocalDate until,
      List<Subscription> subscriptions,
      List<Booking> bookings,
      Month used) {
    Map<Integer, Integer> planDays = new LinkedHashMap<>();
    Map<Integer, Map<String, Integer>> standardDays = new LinkedHashMap<>();
    LocalDate end = month.plusMonths(1).atDay(1);
    LocalDate stop = until.isBefore(end) ? until : end;
    for (LocalDate day = month.atDay(1); day.isBefore(stop); day = day.plusDays(1)) {
      int plan = planOn(day, subscriptions);
      if (plan < 0) {
        continue;
      }
      planDays.merge(plan, 1, Integer::sum);
      for (String packId : bookedOn(day, bookings)) {
        standardDays
            .computeIfAbsent(plan, p -> new LinkedHashMap<>())
            .merge(packId, 1, Integer::sum);
      }
    }
    int length = month.lengthOfMonth();
    List<Line> lines = new ArrayList<>();
    planDays.forEach((index, days) -> {
      Subscription s = subscriptions.get(index);
      lines.add(line("plan", s.name(), s, null, days, length, s.priceCents()));
      standardDays
          .getOrDefault(index, Map.of())
          .forEach((packId, n) ->
              lines.add(
                  line(
                      "standard",
                      name(packId, bookings),
                      s,
                      packId,
                      n,
                      length,
                      s.standardPriceCents())));
    });
    boolean sample = subscriptions.stream().anyMatch(Subscription::sample);
    return new MonthlyStatement(
        "1.0",
        month.toString(),
        sample ? SAMPLE_NOTE : NOTE,
        sample,
        subscriptions.getLast().currency(),
        lines,
        lines.stream().mapToLong(Line::amountCents).reduce(0, Math::addExact),
        new Usage(used.aiCostMicros(), used.aiTokens(), used.evidenceBytes(), used.assessments()));
  }

  private static Line line(
      String kind, String label, Subscription s, String packId, int days, int length, long price) {
    return new Line(
        kind,
        label,
        s.planId(),
        s.planVersion(),
        packId,
        days,
        length,
        price,
        s.trial(),
        s.trial() ? 0 : share(price, days, length));
  }

  /** {@code price * days / length}, half a cent up. */
  static long share(long price, int days, int length) {
    return Math.addExact(Math.multiplyExact(price, 2L * days), length) / (2L * length);
  }

  private static int planOn(LocalDate day, List<Subscription> subscriptions) {
    int found = -1;
    for (int i = 0; i < subscriptions.size(); i++) {
      if (day(subscriptions.get(i).startsAt()).compareTo(day) <= 0) {
        found = i;
      }
    }
    if (found < 0) {
      return found;
    }
    LocalDate last = subscriptions.get(found).endsOn();
    return last != null && last.isBefore(day) ? -1 : found;
  }

  private static TreeSet<String> bookedOn(LocalDate day, List<Booking> bookings) {
    TreeSet<String> packs = new TreeSet<>();
    for (Booking b : bookings) {
      if (!day(b.bookedAt()).isAfter(day)
          && (b.endedAt() == null || !day(b.endedAt()).isBefore(day))) {
        packs.add(b.packId());
      }
    }
    return packs;
  }

  private static String name(String packId, List<Booking> bookings) {
    return bookings.stream()
        .filter(b -> b.packId().equals(packId))
        .map(Booking::name)
        .findFirst()
        .orElse(packId);
  }

  private static LocalDate day(OffsetDateTime at) {
    return at.withOffsetSameInstant(ZoneOffset.UTC).toLocalDate();
  }
}
