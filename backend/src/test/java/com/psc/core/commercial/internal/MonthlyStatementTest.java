package com.psc.core.commercial.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.psc.core.commercial.internal.persistence.PlanStore.Booking;
import com.psc.core.commercial.internal.persistence.PlanStore.Subscription;
import com.psc.core.commercial.internal.persistence.QuotaStore.Month;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** The amounts of a month: days, plan changes, trials, ends and rounding. */
class MonthlyStatementTest {

  private static final YearMonth MARCH = YearMonth.of(2026, 3); // 31 days
  private static final LocalDate WHOLE = LocalDate.of(2026, 4, 1);
  private static final Month USED = new Month("2026-03", 5, 6, 7, 8);

  private static Subscription plan(
      String id, long price, long standard, boolean trial, String from, String until) {
    return new Subscription(
        UUID.randomUUID(),
        id,
        1,
        id,
        true,
        "USD",
        price,
        standard,
        trial,
        OffsetDateTime.parse(from),
        until == null ? null : LocalDate.parse(until),
        1,
        1,
        1,
        1,
        60,
        60);
  }

  private static Booking booking(String pack, String from, String until) {
    return new Booking(
        pack,
        "Standard " + pack,
        OffsetDateTime.parse(from),
        until == null ? null : OffsetDateTime.parse(until));
  }

  private static MonthlyStatement march(List<Subscription> plans, Booking... bookings) {
    return MonthlyStatement.of(MARCH, WHOLE, plans, List.of(bookings), USED);
  }

  @Test
  void aWholeMonthCostsThePrice() {
    MonthlyStatement s =
        march(
            List.of(plan("a", 19900, 9900, false, "2026-01-15T10:00:00Z", null)),
            booking("x", "2026-01-15T10:00:00Z", null),
            booking("y", "2026-02-01T00:00:00Z", null));
    assertThat(s.totalCents()).isEqualTo(19900 + 2 * 9900);
    assertThat(s.lines()).hasSize(3);
    assertThat(s.note()).startsWith("This is not an invoice.").contains("invented samples");
    assertThat(s.usage().aiCostMicros()).isEqualTo(5);
  }

  @Test
  void aDayBelongsToThePlanGivenLastOnItAndHalfACentIsRoundedUp() {
    MonthlyStatement s =
        march(
            List.of(
                plan("a", 19900, 9900, false, "2026-01-01T00:00:00Z", null),
                plan("b", 59900, 14900, false, "2026-03-11T23:59:59Z", null)));
    // 10 days of the first plan, 21 of the second.
    assertThat(s.lines().get(0).days()).isEqualTo(10);
    assertThat(s.lines().get(0).amountCents()).isEqualTo(6419); // 6419.35
    assertThat(s.lines().get(1).days()).isEqualTo(21);
    assertThat(s.lines().get(1).amountCents()).isEqualTo(40577); // 40577.42
    assertThat(s.totalCents()).isEqualTo(6419 + 40577);
    assertThat(MonthlyStatement.share(1, 15, 30)).isEqualTo(1);
    assertThat(MonthlyStatement.share(1, 14, 30)).isZero();
    assertThat(MonthlyStatement.share(100_000_000, 31, 31)).isEqualTo(100_000_000);
  }

  @Test
  void trialsEndedPlansAndDaysBeforeCostNothing() {
    MonthlyStatement s =
        march(
            List.of(
                plan("a", 31000, 0, true, "2026-03-05T12:00:00Z", "2026-03-18"),
                plan("a", 31000, 0, false, "2026-03-25T12:00:00Z", "2026-03-26")));
    assertThat(s.lines()).extracting(MonthlyStatement.Line::days).containsExactly(14, 2);
    assertThat(s.lines()).extracting(MonthlyStatement.Line::amountCents).containsExactly(0L, 2000L);
    assertThat(s.totalCents()).isEqualTo(2000);
  }

  @Test
  void aStandardCostsItsDaysOnceEvenWhenBookedTwiceOnOne() {
    MonthlyStatement s =
        march(
            List.of(plan("a", 0, 3100, false, "2026-01-01T00:00:00Z", null)),
            booking("x", "2026-02-01T00:00:00Z", "2026-03-10T08:00:00Z"),
            booking("x", "2026-03-10T09:00:00Z", "2026-03-12T00:00:00Z"));
    MonthlyStatement.Line line = s.lines().get(1);
    assertThat(line.packId()).isEqualTo("x");
    assertThat(line.days()).isEqualTo(12);
    assertThat(line.amountCents()).isEqualTo(1200);
  }

  @Test
  void theRunningMonthCountsUpToToday() {
    MonthlyStatement s =
        MonthlyStatement.of(
            MARCH,
            LocalDate.of(2026, 3, 2),
            List.of(plan("a", 3100, 0, false, "2026-01-01T00:00:00Z", null)),
            List.of(),
            USED);
    assertThat(s.totalCents()).isEqualTo(100);
  }
}
