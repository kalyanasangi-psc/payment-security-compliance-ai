package com.psc.core.audit.internal.persistence;

import com.psc.core.audit.internal.merkle.AuditMerkle;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * The audited tables and the canonical text of each field ({@code psc-audit-v1}, ADR-0017 amendment
 * 1). The batcher and the verifier both read leaves through this class, so they use the same
 * canonical form: timestamps as epoch microseconds, {@code jsonb::text}, lower-case UUIDs, decimal
 * integers, SQL NULL as null. Leaves are ordered by table name, then by primary key: numerically
 * for {@code seq}, in PostgreSQL uuid byte order (= lower-case hex text order) for {@code id}.
 */
public final class AuditSources {

  /** A chain: the platform chain or one tenant's chain. */
  public record Chain(String id, UUID tenantId) {

    public static Chain platform() {
      return new Chain("platform", null);
    }

    public static Chain tenant(UUID tenantId) {
      return new Chain("tenant:" + tenantId, tenantId);
    }

    public boolean isPlatform() {
      return tenantId == null;
    }
  }

  private record Source(String table, String key, Map<String, String> fields) {}

  /**
   * Epoch microseconds (UTC), an injective encoding for finite timestamps (finite by CHECK); review
   * 1.3b M1.
   */
  private static String ts(String column) {
    return "(extract(epoch FROM " + column + ") * 1000000)::bigint::text";
  }

  private static Map<String, String> fields(String... nameExpr) {
    Map<String, String> map = new LinkedHashMap<>();
    for (int i = 0; i < nameExpr.length; i += 2) {
      map.put(nameExpr[i], nameExpr[i + 1]);
    }
    return map;
  }

  private static final Source PLATFORM =
      new Source(
          "platform_audit_event",
          "seq",
          fields(
              "seq", "seq::text",
              "occurred_at", ts("occurred_at"),
              "action", "action",
              "outcome", "outcome",
              "correlation_id", "correlation_id",
              "details", "details::text",
              "txid", "txid::text"));

  /** Tenant chain sources, in leaf order (table name). */
  private static final List<Source> TENANT =
      List.of(
          new Source(
              "audit_event",
              "seq",
              fields(
                  "seq", "seq::text",
                  "tenant_id", "tenant_id::text",
                  "occurred_at", ts("occurred_at"),
                  "actor_user_id", "actor_user_id::text",
                  "action", "action",
                  "outcome", "outcome",
                  "subject_type", "subject_type",
                  "subject_id", "subject_id",
                  "correlation_id", "correlation_id",
                  "details", "details::text",
                  "txid", "txid::text")),
          new Source(
              "lifecycle_history",
              "id",
              fields(
                  "id", "id::text",
                  "tenant_id", "tenant_id::text",
                  "version_id", "version_id::text",
                  "from_state", "from_state",
                  "to_state", "to_state",
                  "actor_id", "actor_id::text",
                  "rationale", "rationale",
                  "predicates", "predicates::text",
                  "created_at", ts("created_at"),
                  "txid", "txid::text")),
          new Source(
              "requirement_status_history",
              "id",
              fields(
                  "id", "id::text",
                  "tenant_id", "tenant_id::text",
                  "version_id", "version_id::text",
                  "requirement_id", "requirement_id",
                  "dimension", "dimension",
                  "from_value", "from_value",
                  "to_value", "to_value",
                  "proposed_value", "proposed_value",
                  "verdict", "verdict",
                  "source", "source",
                  "actor_id", "actor_id::text",
                  "proposal_id", "proposal_id::text",
                  "review_id", "review_id::text",
                  "rule_evaluation_ids", "rule_evaluation_ids::text",
                  "reasons", "reasons::text",
                  "row_version", "row_version::text",
                  "created_at", ts("created_at"),
                  "txid", "txid::text")));

  private AuditSources() {}

  private static List<Source> sources(Chain chain) {
    return chain.isPlatform() ? List.of(PLATFORM) : TENANT;
  }

  /** Every tenant id (each tenant's chain head is then probed through its own index). */
  public static List<UUID> tenantIds(Connection c) throws SQLException {
    List<UUID> ids = new ArrayList<>();
    try (PreparedStatement s = c.prepareStatement("SELECT id FROM tenant ORDER BY id");
        ResultSet rs = s.executeQuery()) {
      while (rs.next()) {
        ids.add(rs.getObject(1, UUID.class));
      }
    }
    return ids;
  }

  /** True when the chain has rows with {@code fromXid <= txid < toXid} (index probes). */
  public static boolean hasRows(Connection c, Chain chain, long fromXid, long toXid)
      throws SQLException {
    for (Source source : sources(chain)) {
      try (PreparedStatement s =
          c.prepareStatement(
              "SELECT EXISTS (SELECT 1 FROM " + source.table() + where(chain) + ")")) {
        bind(s, 1, chain, fromXid, toXid, 1);
        try (ResultSet rs = s.executeQuery()) {
          rs.next();
          if (rs.getBoolean(1)) {
            return true;
          }
        }
      }
    }
    return false;
  }

  /**
   * True when the chain has rows with {@code fromXid <= txid < toXid} whose own timestamp is older
   * than {@code limitSeconds} (verifier liveness check, review 1.3b H1).
   */
  public static boolean hasRowsOlderThan(
      Connection c, Chain chain, long fromXid, long toXid, long limitSeconds) throws SQLException {
    for (Source source : sources(chain)) {
      String time = source.fields().containsKey("occurred_at") ? "occurred_at" : "created_at";
      try (PreparedStatement s =
          c.prepareStatement(
              "SELECT EXISTS (SELECT 1 FROM "
                  + source.table()
                  + where(chain)
                  + " AND "
                  + time
                  + " < now() - make_interval(secs => ?))")) {
        int p = bind(s, 1, chain, fromXid, toXid, 1);
        s.setLong(p, limitSeconds);
        try (ResultSet rs = s.executeQuery()) {
          rs.next();
          if (rs.getBoolean(1)) {
            return true;
          }
        }
      }
    }
    return false;
  }

  /** Field names per audited table (coverage test: every column but {@code salt}). */
  public static Map<String, java.util.Set<String>> coverage() {
    Map<String, java.util.Set<String>> map = new LinkedHashMap<>();
    map.put(PLATFORM.table(), java.util.Set.copyOf(PLATFORM.fields().keySet()));
    for (Source source : TENANT) {
      map.put(source.table(), java.util.Set.copyOf(source.fields().keySet()));
    }
    return map;
  }

  /**
   * The exclusive upper bound for a batch starting at {@code fromXid}: the horizon, or a lower
   * transaction boundary when more than {@code cap} rows are pending (rows of one transaction are
   * never split).
   */
  public static long boundary(Connection c, Chain chain, long fromXid, long horizon, int cap)
      throws SQLException {
    Optional<Long> first = minTxid(c, chain, fromXid, horizon);
    if (first.isEmpty()) {
      return horizon;
    }
    StringBuilder sql = new StringBuilder("SELECT txid::text FROM (");
    List<Source> sources = sources(chain);
    for (int i = 0; i < sources.size(); i++) {
      if (i > 0) {
        sql.append(" UNION ALL ");
      }
      sql.append("SELECT txid FROM ").append(sources.get(i).table()).append(where(chain));
    }
    sql.append(") t ORDER BY txid OFFSET ? LIMIT 1");
    try (PreparedStatement s = c.prepareStatement(sql.toString())) {
      int p = bind(s, 1, chain, fromXid, horizon, sources.size());
      s.setInt(p, cap);
      try (ResultSet rs = s.executeQuery()) {
        if (!rs.next()) {
          return horizon;
        }
        long at = Long.parseLong(rs.getString(1));
        // Compared with the first pending transaction, not with the range start (re-review N1).
        if (at > first.get()) {
          return at;
        }
      }
    }
    // The first pending transaction alone exceeds the cap: it gets a batch of its own (L2).
    return minTxid(c, chain, first.get() + 1, horizon).orElse(horizon);
  }

  /** The smallest txid of the chain's rows in {@code [fromXid, toXid)}, if any. */
  private static Optional<Long> minTxid(Connection c, Chain chain, long fromXid, long toXid)
      throws SQLException {
    StringBuilder sql = new StringBuilder("SELECT min(txid)::text FROM (");
    List<Source> sources = sources(chain);
    for (int i = 0; i < sources.size(); i++) {
      if (i > 0) {
        sql.append(" UNION ALL ");
      }
      sql.append("SELECT txid FROM ").append(sources.get(i).table()).append(where(chain));
    }
    sql.append(") t");
    try (PreparedStatement s = c.prepareStatement(sql.toString())) {
      bind(s, 1, chain, fromXid, toXid, sources.size());
      try (ResultSet rs = s.executeQuery()) {
        rs.next();
        String min = rs.getString(1);
        return min == null ? Optional.empty() : Optional.of(Long.parseLong(min));
      }
    }
  }

  /**
   * Streams the leaves of the chain's rows with {@code fromXid <= txid < toXid}, in leaf order, to
   * {@code sink}; returns the number of leaves.
   */
  public static long leaves(
      Connection c, Chain chain, long fromXid, long toXid, java.util.function.Consumer<byte[]> sink)
      throws SQLException {
    long count = 0;
    for (Source source : sources(chain)) {
      StringBuilder sql = new StringBuilder("SELECT salt, ").append(source.key()).append("::text");
      for (String expr : source.fields().values()) {
        sql.append(", ").append(expr);
      }
      sql.append(" FROM ")
          .append(source.table())
          .append(where(chain))
          .append(" ORDER BY ")
          .append(source.key());
      try (PreparedStatement s = c.prepareStatement(sql.toString())) {
        s.setFetchSize(1000);
        bind(s, 1, chain, fromXid, toXid, 1);
        try (ResultSet rs = s.executeQuery()) {
          while (rs.next()) {
            Map<String, String> values = new LinkedHashMap<>();
            int column = 3;
            for (String name : source.fields().keySet()) {
              values.put(name, rs.getString(column++));
            }
            sink.accept(
                AuditMerkle.leaf(
                    source.table(), rs.getString(2), rs.getObject(1, UUID.class), values));
            count++;
          }
        }
      }
    }
    return count;
  }

  /** Refuses databases whose text encoding is not UTF8 (canonical hashing, review 1.3b I2). */
  public static void requireUtf8(Connection c) throws SQLException {
    try (PreparedStatement s = c.prepareStatement("SELECT current_setting('server_encoding')");
        ResultSet rs = s.executeQuery()) {
      rs.next();
      if (!"UTF8".equals(rs.getString(1))) {
        throw new SQLException("audit hashing requires a UTF8 database");
      }
    }
  }

  private static String where(Chain chain) {
    return chain.isPlatform()
        ? " WHERE txid >= ?::xid8 AND txid < ?::xid8"
        : " WHERE tenant_id = ? AND txid >= ?::xid8 AND txid < ?::xid8";
  }

  private static int bind(
      PreparedStatement s, int start, Chain chain, long fromXid, long toXid, int repeats)
      throws SQLException {
    int p = start;
    for (int i = 0; i < repeats; i++) {
      if (!chain.isPlatform()) {
        s.setObject(p++, chain.tenantId());
      }
      s.setString(p++, Long.toString(fromXid));
      s.setString(p++, Long.toString(toXid));
    }
    return p;
  }
}
