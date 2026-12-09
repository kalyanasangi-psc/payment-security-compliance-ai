package com.psc.core.audit.internal.persistence;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** {@code audit_batch} rows (read by the batcher and the verifier; written by the batcher). */
public final class AuditBatchStore {

  /** A batch row. */
  public record Batch(
      String chain,
      UUID tenantId,
      long batchNo,
      long fromXid,
      long toXid,
      int leafCount,
      String merkleRoot,
      String prevChainedRoot,
      String chainedRoot,
      String algorithm,
      String anchorKey,
      boolean anchored,
      long ageSeconds) {}

  private static final String COLUMNS =
      "SELECT chain, tenant_id, batch_no, from_xid::text, to_xid::text, leaf_count, merkle_root,"
          + " prev_chained_root, chained_root, algorithm, anchor_key, anchored_at IS NOT NULL,"
          + " extract(epoch FROM now() - created_at)::bigint"
          + " FROM audit_batch";

  private AuditBatchStore() {}

  public static Optional<Batch> last(Connection c, String chain) throws SQLException {
    try (PreparedStatement s =
        c.prepareStatement(COLUMNS + " WHERE chain = ? ORDER BY batch_no DESC LIMIT 1")) {
      s.setString(1, chain);
      List<Batch> rows = read(s);
      return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }
  }

  public static List<Batch> chain(Connection c, String chain) throws SQLException {
    try (PreparedStatement s = c.prepareStatement(COLUMNS + " WHERE chain = ? ORDER BY batch_no")) {
      s.setString(1, chain);
      return read(s);
    }
  }

  public static List<String> chains(Connection c) throws SQLException {
    List<String> chains = new ArrayList<>();
    try (PreparedStatement s =
            c.prepareStatement("SELECT DISTINCT chain FROM audit_batch ORDER BY chain");
        ResultSet rs = s.executeQuery()) {
      while (rs.next()) {
        chains.add(rs.getString(1));
      }
    }
    return chains;
  }

  public static List<Batch> unanchored(Connection c) throws SQLException {
    try (PreparedStatement s =
        c.prepareStatement(COLUMNS + " WHERE anchored_at IS NULL ORDER BY chain, batch_no")) {
      return read(s);
    }
  }

  public static void insert(Connection c, Batch b) throws SQLException {
    try (PreparedStatement s =
        c.prepareStatement(
            "INSERT INTO audit_batch (chain, tenant_id, batch_no, from_xid, to_xid, leaf_count,"
                + " merkle_root, prev_chained_root, chained_root, algorithm, anchor_key)"
                + " VALUES (?, ?, ?, ?::xid8, ?::xid8, ?, ?, ?, ?, ?, ?)")) {
      s.setString(1, b.chain());
      s.setObject(2, b.tenantId());
      s.setLong(3, b.batchNo());
      s.setString(4, Long.toString(b.fromXid()));
      s.setString(5, Long.toString(b.toXid()));
      s.setInt(6, b.leafCount());
      s.setString(7, b.merkleRoot());
      s.setString(8, b.prevChainedRoot());
      s.setString(9, b.chainedRoot());
      s.setString(10, b.algorithm());
      s.setString(11, b.anchorKey());
      s.executeUpdate();
    }
  }

  public static void markAnchored(Connection c, String chain, long batchNo) throws SQLException {
    try (PreparedStatement s =
        c.prepareStatement(
            "UPDATE audit_batch SET anchored_at = now() WHERE chain = ? AND batch_no = ?"
                + " AND anchored_at IS NULL")) {
      s.setString(1, chain);
      s.setLong(2, batchNo);
      s.executeUpdate();
    }
  }

  /**
   * Records an anchor conflict in the platform audit trail once per batch (insert-only; review 1.3b
   * M3: no new event on every run).
   */
  public static void recordAnchorConflict(Connection c, String chain, long batchNo)
      throws SQLException {
    try (PreparedStatement s =
        c.prepareStatement(
            "INSERT INTO platform_audit_event (action, outcome, details)"
                + " SELECT 'anchorAuditBatch', 'failure', jsonb_build_object('chain', ?::text,"
                + " 'batchNo', ?::bigint, 'reason', 'anchor_differs')"
                + " WHERE NOT EXISTS (SELECT 1 FROM platform_audit_event"
                + " WHERE action = 'anchorAuditBatch' AND details ->> 'chain' = ?"
                + " AND details ->> 'batchNo' = ? AND details ->> 'reason' = 'anchor_differs')"
                + " ON CONFLICT DO NOTHING")) {
      s.setString(1, chain);
      s.setLong(2, batchNo);
      s.setString(3, chain);
      s.setString(4, Long.toString(batchNo));
      s.executeUpdate();
    }
  }

  /**
   * Takes the cluster-wide batcher lock for the session (held across the per-chain commits); false
   * if another batcher holds it. Released by {@link #releaseBatcherLock}.
   */
  public static boolean tryBatcherLock(Connection c) throws SQLException {
    try (PreparedStatement s =
            c.prepareStatement(
                "SELECT pg_try_advisory_lock(hashtextextended('psc-audit-batcher', 0))");
        ResultSet rs = s.executeQuery()) {
      rs.next();
      return rs.getBoolean(1);
    }
  }

  public static void releaseBatcherLock(Connection c) throws SQLException {
    try (PreparedStatement s =
            c.prepareStatement(
                "SELECT pg_advisory_unlock(hashtextextended('psc-audit-batcher', 0))");
        ResultSet rs = s.executeQuery()) {
      rs.next();
    }
  }

  /** Every transaction with an id below the returned value has finished. */
  public static long horizon(Connection c) throws SQLException {
    try (PreparedStatement s =
            c.prepareStatement("SELECT pg_snapshot_xmin(pg_current_snapshot())::text");
        ResultSet rs = s.executeQuery()) {
      rs.next();
      return Long.parseLong(rs.getString(1));
    }
  }

  private static List<Batch> read(PreparedStatement s) throws SQLException {
    List<Batch> rows = new ArrayList<>();
    try (ResultSet rs = s.executeQuery()) {
      while (rs.next()) {
        rows.add(
            new Batch(
                rs.getString(1),
                rs.getObject(2, UUID.class),
                rs.getLong(3),
                Long.parseLong(rs.getString(4)),
                Long.parseLong(rs.getString(5)),
                rs.getInt(6),
                rs.getString(7),
                rs.getString(8),
                rs.getString(9),
                rs.getString(10),
                rs.getString(11),
                rs.getBoolean(12),
                rs.getLong(13)));
      }
    }
    return rows;
  }
}
