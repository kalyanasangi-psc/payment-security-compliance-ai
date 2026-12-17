package com.psc.core.audit.internal.persistence;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * {@code audit_batch} rows (read by the batcher and the verifier; written by the batcher). Batches
 * belong to an epoch (ADR-0017 amendment 2): epoch 0 is every chain before any restore; within an
 * epoch batch numbers start at 1. {@code cutAtMicros} is the server-set cut time (null in epoch 0
 * for batches cut before amendment 2).
 */
public final class AuditBatchStore {

  /** A batch row. */
  public record Batch(
      String chain,
      UUID tenantId,
      long epoch,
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
      long ageSeconds,
      Long cutAtMicros) {}

  private static final String COLUMNS =
      "SELECT chain, tenant_id, epoch, batch_no, from_xid::text, to_xid::text, leaf_count,"
          + " merkle_root, prev_chained_root, chained_root, algorithm, anchor_key,"
          + " anchored_at IS NOT NULL, extract(epoch FROM now() - created_at)::bigint,"
          + " (extract(epoch FROM cut_at) * 1000000)::bigint"
          + " FROM audit_batch";

  private AuditBatchStore() {}

  /** The chain's last batch in {@code epoch}, if any. */
  public static Optional<Batch> last(Connection c, String chain, long epoch) throws SQLException {
    try (PreparedStatement s =
        c.prepareStatement(
            COLUMNS + " WHERE chain = ? AND epoch = ? ORDER BY batch_no DESC LIMIT 1")) {
      s.setString(1, chain);
      s.setLong(2, epoch);
      List<Batch> rows = read(s);
      return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }
  }

  /** The chain's last batch in any epoch before {@code epoch} (recovered rows included), if any. */
  public static Optional<Batch> lastBefore(Connection c, String chain, long epoch)
      throws SQLException {
    try (PreparedStatement s =
        c.prepareStatement(
            COLUMNS
                + " WHERE chain = ? AND epoch < ? ORDER BY epoch DESC, batch_no DESC LIMIT 1")) {
      s.setString(1, chain);
      s.setLong(2, epoch);
      List<Batch> rows = read(s);
      return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }
  }

  /** One batch, if it exists. */
  public static Optional<Batch> get(Connection c, String chain, long epoch, long batchNo)
      throws SQLException {
    try (PreparedStatement s =
        c.prepareStatement(COLUMNS + " WHERE chain = ? AND epoch = ? AND batch_no = ?")) {
      s.setString(1, chain);
      s.setLong(2, epoch);
      s.setLong(3, batchNo);
      List<Batch> rows = read(s);
      return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }
  }

  /** Every batch of the chain, ordered by epoch, then batch number. */
  public static List<Batch> chain(Connection c, String chain) throws SQLException {
    try (PreparedStatement s =
        c.prepareStatement(COLUMNS + " WHERE chain = ? ORDER BY epoch, batch_no")) {
      s.setString(1, chain);
      return read(s);
    }
  }

  /** The newest declared epoch (0 when no restore has been declared). */
  public static long currentEpoch(Connection c) throws SQLException {
    try (PreparedStatement s =
            c.prepareStatement("SELECT coalesce(max(epoch), 0) FROM audit_epoch");
        ResultSet rs = s.executeQuery()) {
      rs.next();
      return rs.getLong(1);
    }
  }

  /** A declared epoch (ADR-0017 amendment 2): its target cluster and its restore record. */
  public record Epoch(
      long epoch, String targetCluster, String recordBodyKey, String recordBodySha256) {}

  /** A declared epoch row as the verifier compares it with its record body (increment A2b). */
  public record EpochRow(
      long epoch,
      java.util.UUID restoreId,
      Long restorePointMicros,
      Long restoreEventTimeMicros,
      long nextXid,
      long tailHorizon,
      String targetCluster) {}

  /** Every declared epoch row, by number. */
  public static java.util.Map<Long, EpochRow> epochRows(Connection c) throws SQLException {
    java.util.Map<Long, EpochRow> rows = new java.util.TreeMap<>();
    try (PreparedStatement s =
            c.prepareStatement(
                "SELECT epoch, restore_id, CASE WHEN isfinite(restore_point)"
                    + " THEN (extract(epoch FROM restore_point) * 1000000)::bigint END,"
                    + " CASE WHEN isfinite(restore_event_time)"
                    + " THEN (extract(epoch FROM restore_event_time) * 1000000)::bigint END,"
                    + " next_xid_at_restore::text, tail_horizon::text, target_cluster"
                    + " FROM audit_epoch ORDER BY epoch");
        ResultSet rs = s.executeQuery()) {
      while (rs.next()) {
        rows.put(
            rs.getLong(1),
            new EpochRow(
                rs.getLong(1),
                rs.getObject(2, java.util.UUID.class),
                rs.getObject(3, Long.class),
                rs.getObject(4, Long.class),
                Long.parseLong(rs.getString(5)),
                Long.parseLong(rs.getString(6)),
                rs.getString(7)));
      }
    }
    return rows;
  }

  /** A row inserted by the restore procedure (amendment 2 point 9). */
  public record RestoreRow(String chain, long epoch, long batchNo, java.util.UUID restoreId) {}

  /** Every recovered row (with a restore id). */
  public static List<RestoreRow> restoreRows(Connection c) throws SQLException {
    List<RestoreRow> rows = new java.util.ArrayList<>();
    try (PreparedStatement s =
            c.prepareStatement(
                "SELECT chain, epoch, batch_no, restore_id FROM audit_batch"
                    + " WHERE restore_id IS NOT NULL ORDER BY chain, epoch, batch_no");
        ResultSet rs = s.executeQuery()) {
      while (rs.next()) {
        rows.add(
            new RestoreRow(
                rs.getString(1),
                rs.getLong(2),
                rs.getLong(3),
                rs.getObject(4, java.util.UUID.class)));
      }
    }
    return rows;
  }

  /** Declared epochs (no epoch 0), by number. */
  public static java.util.Map<Long, Epoch> epochs(Connection c) throws SQLException {
    java.util.Map<Long, Epoch> epochs = new java.util.TreeMap<>();
    try (PreparedStatement s =
            c.prepareStatement(
                "SELECT epoch, target_cluster, record_body_key, record_body_sha256"
                    + " FROM audit_epoch ORDER BY epoch");
        ResultSet rs = s.executeQuery()) {
      while (rs.next()) {
        epochs.put(
            rs.getLong(1),
            new Epoch(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4)));
      }
    }
    return epochs;
  }

  /**
   * The connected server's cluster identity: the custom setting {@code psc.cluster_id}, set per
   * cluster in its parameter group (IaC), never by the application (review A1 M3). Empty if unset.
   */
  public static String serverClusterId(Connection c) throws SQLException {
    try (PreparedStatement s =
            c.prepareStatement("SELECT coalesce(current_setting('psc.cluster_id', true), '')");
        ResultSet rs = s.executeQuery()) {
      rs.next();
      return rs.getString(1).strip();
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

  /**
   * Committed batches without an anchor. Recovered rows (with a restore id) are never anchored by
   * the batcher: the restore procedure anchors them in their own transaction (review A2a H1).
   */
  public static List<Batch> unanchored(Connection c) throws SQLException {
    try (PreparedStatement s =
        c.prepareStatement(
            COLUMNS
                + " WHERE anchored_at IS NULL AND restore_id IS NULL"
                + " ORDER BY chain, epoch, batch_no")) {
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

  public static void markAnchored(Connection c, String chain, long epoch, long batchNo)
      throws SQLException {
    try (PreparedStatement s =
        c.prepareStatement(
            "UPDATE audit_batch SET anchored_at = now() WHERE chain = ? AND epoch = ?"
                + " AND batch_no = ? AND anchored_at IS NULL")) {
      s.setString(1, chain);
      s.setLong(2, epoch);
      s.setLong(3, batchNo);
      s.executeUpdate();
    }
  }

  /**
   * Records an anchor conflict in the platform audit trail once per batch (insert-only; review 1.3b
   * M3: no new event on every run).
   */
  public static void recordAnchorConflict(Connection c, String chain, long epoch, long batchNo)
      throws SQLException {
    // Epoch 0 events keep the amendment 1 shape (no epoch member); the unique index treats a
    // missing epoch as 0, so conflicts of different epochs never collapse into one.
    String details =
        epoch == 0
            ? "jsonb_build_object('chain', ?::text, 'batchNo', ?::bigint,"
                + " 'reason', 'anchor_differs')"
            : "jsonb_build_object('chain', ?::text, 'batchNo', ?::bigint,"
                + " 'reason', 'anchor_differs', 'epoch', ?::bigint)";
    try (PreparedStatement s =
        c.prepareStatement(
            "INSERT INTO platform_audit_event (action, outcome, details)"
                + " SELECT 'anchorAuditBatch', 'failure', "
                + details
                + " WHERE NOT EXISTS (SELECT 1 FROM platform_audit_event"
                + " WHERE action = 'anchorAuditBatch' AND details ->> 'chain' = ?"
                + " AND coalesce(details ->> 'epoch', '0') = ?"
                + " AND details ->> 'batchNo' = ? AND details ->> 'reason' = 'anchor_differs')"
                + " ON CONFLICT DO NOTHING")) {
      int i = 1;
      s.setString(i++, chain);
      s.setLong(i++, batchNo);
      if (epoch != 0) {
        s.setLong(i++, epoch);
      }
      s.setString(i++, chain);
      s.setString(i++, Long.toString(epoch));
      s.setString(i, Long.toString(batchNo));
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
                rs.getLong(4),
                Long.parseLong(rs.getString(5)),
                Long.parseLong(rs.getString(6)),
                rs.getInt(7),
                rs.getString(8),
                rs.getString(9),
                rs.getString(10),
                rs.getString(11),
                rs.getString(12),
                rs.getBoolean(13),
                rs.getLong(14),
                rs.getObject(15) == null ? null : rs.getLong(15)));
      }
    }
    return rows;
  }
}
