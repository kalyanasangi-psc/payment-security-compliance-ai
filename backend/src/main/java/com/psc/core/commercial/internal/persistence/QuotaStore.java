package com.psc.core.commercial.internal.persistence;

import com.psc.core.shared.persistence.TenantJdbc;
import com.psc.core.shared.security.TenantContextHolder;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** Counters and records of use of the bound tenant (V33). */
@Component
public class QuotaStore {

  /** The requests of this minute, this one included. */
  public record Requests(long person, long company) {}

  /** The company's own limits of requests a minute, or null with the base plan. */
  public record RequestLimits(long person, long company) {}

  public record Counted(Requests requests, RequestLimits limits) {}

  /** What was used in a month (UTC), as {@code 2026-12}. */
  public record Month(
      String month, long aiCostMicros, long aiTokens, long evidenceBytes, long assessments) {}

  private static final String REQUESTS = "requests";

  private static final String MONTHS =
      "SELECT to_char(occurred_at AT TIME ZONE 'UTC', 'YYYY-MM') AS month,"
          + " coalesce(sum(quantity) FILTER (WHERE metric = 'ai_cost_micros'), 0) AS cost,"
          + " coalesce(sum(quantity) FILTER (WHERE metric = 'ai_tokens'), 0) AS tokens,"
          + " coalesce(sum(quantity) FILTER (WHERE metric = 'evidence_bytes'), 0) AS bytes,"
          + " coalesce(sum(quantity) FILTER (WHERE metric = 'assessments'), 0) AS assessments"
          + " FROM usage_record";

  private final TenantJdbc jdbc;

  QuotaStore(TenantJdbc jdbc) {
    this.jdbc = jdbc;
  }

  /** Locks the quota's row until the transaction ends; the level last told about. */
  public int lock(String quota) {
    return jdbc.sql(
            "INSERT INTO quota_counter (tenant_id, key) VALUES (:t, :k)"
                + " ON CONFLICT (tenant_id, key) DO UPDATE SET used = quota_counter.used"
                + " RETURNING level")
        .param("t", tenant())
        .param("k", quota)
        .query(Integer.class)
        .single();
  }

  /** Keeps the level and returns the row's id. */
  public UUID level(String quota, int level) {
    return jdbc.sql("UPDATE quota_counter SET level = :l WHERE key = :k RETURNING id")
        .param("l", level)
        .param("k", quota)
        .query(UUID.class)
        .single();
  }

  /** The level of the quota with this row id. */
  public Optional<Integer> levelOf(UUID id) {
    return jdbc.sql("SELECT level FROM quota_counter WHERE id = :id")
        .param("id", id)
        .query(Integer.class)
        .optional();
  }

  /** Counts one request; its own short transaction. */
  @Transactional
  public Counted countRequest(UUID userId) {
    RequestLimits limits =
        jdbc.sql(
                "SELECT p.requests_person, p.requests_company FROM subscription s"
                    + " JOIN plan_version p ON p.id = s.plan_version_id ORDER BY s.seq DESC LIMIT 1")
            .query((rs, n) ->
                new RequestLimits(rs.getLong("requests_person"), rs.getLong("requests_company")))
            .optional()
            .orElse(null);
    long person = count(REQUESTS + ":" + userId);
    return new Counted(new Requests(person, count(REQUESTS)), limits);
  }

  private long count(String key) {
    return jdbc.sql(
            "INSERT INTO quota_counter AS q (tenant_id, key, window_start, used)"
                + " VALUES (:t, :k, date_trunc('minute', clock_timestamp()), 1)"
                + " ON CONFLICT (tenant_id, key) DO UPDATE SET"
                + " used = CASE WHEN q.window_start >= excluded.window_start THEN q.used + 1 ELSE 1 END,"
                + " window_start = greatest(q.window_start, excluded.window_start) RETURNING used")
        .param("t", tenant())
        .param("k", key)
        .query(Long.class)
        .single();
  }

  /** One month, for example {@code 2026-12}; zeros without any use. */
  public Month month(String month) {
    return jdbc.sql(
            MONTHS
                + " WHERE occurred_at >= (CAST(:m AS date)::timestamp AT TIME ZONE 'UTC')"
                + " AND occurred_at < ((CAST(:m AS date) + interval '1 month') AT TIME ZONE 'UTC')"
                + " GROUP BY 1")
        .param("m", month + "-01")
        .query((rs, n) -> month(rs))
        .optional()
        .orElse(new Month(month, 0, 0, 0, 0));
  }

  /** The last twelve months with any use, newest first. */
  public List<Month> months() {
    return jdbc.sql(
            MONTHS
                + " WHERE occurred_at > now() - interval '13 months'"
                + " GROUP BY 1 ORDER BY 1 DESC LIMIT 12")
        .query((rs, n) -> month(rs))
        .list();
  }

  private static Month month(ResultSet rs) throws SQLException {
    return new Month(
        rs.getString("month"),
        rs.getLong("cost"),
        rs.getLong("tokens"),
        rs.getLong("bytes"),
        rs.getLong("assessments"));
  }

  private static UUID tenant() {
    return TenantContextHolder.require().tenantId();
  }
}
