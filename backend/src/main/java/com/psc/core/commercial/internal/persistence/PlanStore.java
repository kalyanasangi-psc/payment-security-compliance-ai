package com.psc.core.commercial.internal.persistence;

import com.psc.core.shared.persistence.TenantJdbc;
import com.psc.core.shared.security.TenantContextHolder;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** Plans, booked standards and closed months of the bound tenant (V40). */
@Component
public class PlanStore {

  /**
   * A plan the company had or has, with the version's prices and limits.
   *
   * @param endsOn the last day (UTC), or null while it is open
   */
  public record Subscription(
      UUID id,
      String planId,
      int planVersion,
      String name,
      boolean sample,
      String currency,
      long priceCents,
      long standardPriceCents,
      boolean trial,
      OffsetDateTime startsAt,
      LocalDate endsOn,
      long aiCostUsd,
      long aiRuns,
      long storageGb,
      long assessments,
      long requestsPerson,
      long requestsCompany) {}

  public record Booking(
      String packId, String name, OffsetDateTime bookedAt, OffsetDateTime endedAt) {}

  public record Statement(
      UUID id,
      LocalDate period,
      String currency,
      long totalCents,
      String content,
      String sha256,
      OffsetDateTime closedAt) {}

  private static final String SUBSCRIPTIONS =
      "SELECT s.id, p.plan_id, p.version_no, p.name, p.sample, p.currency, p.price_cents,"
          + " p.standard_price_cents, s.trial, s.starts_at, s.ends_on, p.ai_cost_usd, p.ai_runs,"
          + " p.storage_gb, p.assessments, p.requests_person, p.requests_company"
          + " FROM subscription s JOIN plan_version p ON p.id = s.plan_version_id";

  private final TenantJdbc jdbc;

  PlanStore(TenantJdbc jdbc) {
    this.jdbc = jdbc;
  }

  /** The newest one; empty for the base plan. */
  public Optional<Subscription> current() {
    return subscriptions(" ORDER BY s.seq DESC LIMIT 1").stream().findFirst();
  }

  /** All, in the order they were given. */
  public List<Subscription> all() {
    return subscriptions(" ORDER BY s.seq");
  }

  private List<Subscription> subscriptions(String end) {
    return jdbc.sql(SUBSCRIPTIONS + end)
        .query((rs, n) ->
            new Subscription(
                rs.getObject("id", UUID.class),
                rs.getString("plan_id"),
                rs.getInt("version_no"),
                rs.getString("name"),
                rs.getBoolean("sample"),
                rs.getString("currency"),
                rs.getLong("price_cents"),
                rs.getLong("standard_price_cents"),
                rs.getBoolean("trial"),
                rs.getObject("starts_at", OffsetDateTime.class),
                rs.getObject("ends_on", LocalDate.class),
                rs.getLong("ai_cost_usd"),
                rs.getLong("ai_runs"),
                rs.getLong("storage_gb"),
                rs.getLong("assessments"),
                rs.getLong("requests_person"),
                rs.getLong("requests_company")))
        .list();
  }

  public List<Booking> bookings() {
    return jdbc.sql(
            "SELECT b.pack_id, c.name, b.booked_at, b.ended_at FROM standard_booking b"
                + " JOIN compliance_pack c ON c.pack_id = b.pack_id ORDER BY b.booked_at, b.pack_id")
        .query((rs, n) ->
            new Booking(
                rs.getString("pack_id"),
                rs.getString("name"),
                rs.getObject("booked_at", OffsetDateTime.class),
                rs.getObject("ended_at", OffsetDateTime.class)))
        .list();
  }

  /** False when the month is closed already. */
  public boolean close(Statement s) {
    return jdbc.sql(
                "INSERT INTO billing_statement (id, tenant_id, period, currency, total_cents,"
                    + " content, content_sha256) VALUES (:id, :t, :p, :cur, :total, :c, :s)"
                    + " ON CONFLICT (tenant_id, period) DO NOTHING")
            .param("id", s.id())
            .param("t", TenantContextHolder.require().tenantId())
            .param("p", s.period())
            .param("cur", s.currency())
            .param("total", s.totalCents())
            .param("c", s.content())
            .param("s", s.sha256())
            .update()
        == 1;
  }

  public List<LocalDate> closedPeriods() {
    return jdbc.sql("SELECT period FROM billing_statement").query(LocalDate.class).list();
  }

  /** Newest first. */
  public List<Statement> statements(LocalDate before, int limit) {
    return jdbc.sql(
            "SELECT id, period, currency, total_cents, content, content_sha256, closed_at"
                + " FROM billing_statement WHERE CAST(:b AS date) IS NULL OR period < :b"
                + " ORDER BY period DESC LIMIT :l")
        .param("b", before)
        .param("l", limit)
        .query((rs, n) ->
            new Statement(
                rs.getObject("id", UUID.class),
                rs.getObject("period", LocalDate.class),
                rs.getString("currency"),
                rs.getLong("total_cents"),
                rs.getString("content"),
                rs.getString("content_sha256"),
                rs.getObject("closed_at", OffsetDateTime.class)))
        .list();
  }

  /** Announces the companies with a month to close, each in its own tenant. */
  @Transactional
  public int announceDue(int batch) {
    return jdbc.sql("SELECT announce_statements_due(:b)")
        .param("b", batch)
        .query(Integer.class)
        .single();
  }
}
