package com.psc.core.audit.internal.merkle;

import com.psc.core.audit.internal.persistence.AuditBatchStore;
import com.psc.core.audit.internal.persistence.AuditBatchStore.Batch;
import com.psc.core.audit.internal.persistence.AuditSources;
import com.psc.core.audit.internal.persistence.AuditSources.Chain;
import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Merkle batcher (ADR-0017 rev 3 and amendment 1). Connects as {@code psc_audit}. One run: anchor
 * any committed batch still missing its anchor; take the cluster-wide lock and the snapshot
 * horizon; write one batch per chain with rows in {@code [last to_xid, boundary)}; commit; anchor.
 */
public final class AuditBatcher {

  /** Opens a connection as psc_audit. */
  @FunctionalInterface
  public interface Connections {
    Connection open() throws SQLException;
  }

  /** What a run did; {@code failures} counts anchors or chains that failed and will retry. */
  public record Result(
      boolean locked, List<Batch> created, int anchored, int conflicts, int failures) {}

  private static final Logger LOG = LoggerFactory.getLogger(AuditBatcher.class);
  private static final int MAX_BATCHES_PER_CHAIN = 10;
  private static final int LOCK_MISS_WARNING = 3;

  private final Connections connections;
  private final AnchorStore anchors;
  private final int cap;

  private final java.util.concurrent.atomic.AtomicInteger lockMisses =
      new java.util.concurrent.atomic.AtomicInteger();

  public AuditBatcher(Connections connections, AnchorStore anchors, int cap) {
    if (cap < 1) {
      throw new IllegalArgumentException("psc.audit.batch.cap must be at least 1");
    }
    this.connections = connections;
    this.anchors = anchors;
    this.cap = cap;
  }

  /** Consecutive runs that found the lock held elsewhere (re-review 2, issue 2). */
  public int consecutiveLockMisses() {
    return lockMisses.get();
  }

  public Result runOnce() throws SQLException {
    try (Connection c = connections.open()) {
      c.setAutoCommit(false);
      // The lock comes first, so anchoring and batching never run twice at once (re-review N4).
      boolean locked = AuditBatchStore.tryBatcherLock(c);
      c.commit();
      if (!locked) {
        int misses = lockMisses.incrementAndGet();
        if (misses >= LOCK_MISS_WARNING) {
          LOG.warn("Audit batcher lock held elsewhere for {} consecutive runs", misses);
        }
        return new Result(false, List.of(), 0, 0, 0);
      }
      lockMisses.set(0);
      try {
        AuditSources.requireUtf8(c);
        int[] before = anchorPending(c);
        long horizon = AuditBatchStore.horizon(c);
        c.commit();
        List<Chain> chains = new ArrayList<>();
        chains.add(Chain.platform());
        for (var tenant : AuditSources.tenantIds(c)) {
          chains.add(Chain.tenant(tenant));
        }
        c.commit();
        List<Batch> created = new ArrayList<>();
        int failures = 0;
        for (Chain chain : chains) {
          // One commit per chain: a failing chain never stops the others (re-review N3).
          try {
            List<Batch> made = new ArrayList<>();
            // A backlog drains over several batches per run, bounded (review 1.3b L2).
            for (int i = 0; i < MAX_BATCHES_PER_CHAIN; i++) {
              Optional<Batch> batch = batch(c, chain, horizon);
              if (batch.isEmpty()) {
                break;
              }
              made.add(batch.get());
            }
            c.commit();
            created.addAll(made);
          } catch (SQLException | IllegalStateException | ArithmeticException e) {
            rollbackQuietly(c, e);
            failures++;
            LOG.error("Audit batching failed for chain {}", chain.id(), e);
          }
        }
        int[] after = anchorPending(c);
        return new Result(
            true,
            created,
            before[0] + after[0],
            before[1] + after[1],
            failures + before[2] + after[2]);
      } finally {
        release(c);
      }
    }
  }

  /**
   * Ends the run: rolls back, releases the session lock and commits, each step guarded. If the lock
   * cannot be released (for example a broken connection), the session is aborted so the server
   * drops it and its lock (re-review 2, issue 3).
   */
  private static void release(Connection c) {
    try {
      c.rollback();
      AuditBatchStore.releaseBatcherLock(c);
      c.commit();
    } catch (SQLException e) {
      LOG.error("Audit batcher could not release its lock; aborting the session", e);
      try {
        c.abort(Runnable::run);
      } catch (SQLException abortFailure) {
        LOG.error("Audit batcher session abort failed", abortFailure);
      }
    }
  }

  private static void rollbackQuietly(Connection c, Exception cause) {
    try {
      c.rollback();
    } catch (SQLException e) {
      cause.addSuppressed(e);
    }
  }

  private Optional<Batch> batch(Connection c, Chain chain, long horizon) throws SQLException {
    Optional<Batch> last = AuditBatchStore.last(c, chain.id());
    long from = last.map(Batch::toXid).orElse(0L);
    // Index probe from the chain head: no scan of the whole history (review 1.3b M4).
    if (from >= horizon || !AuditSources.hasRows(c, chain, from, horizon)) {
      return Optional.empty();
    }
    long to = AuditSources.boundary(c, chain, from, horizon, cap);
    AuditMerkle.Builder tree = new AuditMerkle.Builder();
    AuditSources.leaves(c, chain, from, to, tree::add);
    if (tree.count() == 0) {
      // hasRows found rows: an empty range means the boundary is wrong; never skip silently (N1).
      throw new SQLException("audit batch range is empty: " + chain.id());
    }
    int leafCount = Math.toIntExact(tree.count());
    long batchNo = last.map(b -> b.batchNo() + 1).orElse(1L);
    String prev = last.map(Batch::chainedRoot).orElse(AuditMerkle.ZERO);
    String merkle = AuditMerkle.hex(tree.root());
    Batch batch =
        new Batch(
            chain.id(),
            chain.tenantId(),
            batchNo,
            from,
            to,
            leafCount,
            merkle,
            prev,
            AuditMerkle.chained(prev, chain.id(), batchNo, from, to, leafCount, merkle),
            AuditMerkle.ALGORITHM,
            AnchorStore.key(chain.id(), batchNo),
            false,
            0);
    AuditBatchStore.insert(c, batch);
    return Optional.of(batch);
  }

  /**
   * Writes anchors of committed, unanchored batches, one at a time; a failing anchor is logged and
   * retried next run without stopping the others (re-review N3). Returns {anchored, conflicts,
   * failures}.
   */
  private int[] anchorPending(Connection c) throws SQLException {
    int anchored = 0;
    int conflicts = 0;
    int failures = 0;
    for (Batch b : AuditBatchStore.unanchored(c)) {
      try {
        AnchorStore.Put put = anchors.putIfAbsent(b.anchorKey(), AnchorDocument.of(b));
        if (put == AnchorStore.Put.EXISTS_DIFFERENT) {
          // Never overwritten: the conflict is reported once and left for investigation.
          LOG.error(
              "Audit anchor differs from its batch: chain={} batch={}", b.chain(), b.batchNo());
          AuditBatchStore.recordAnchorConflict(c, b.chain(), b.batchNo());
          conflicts++;
        } else {
          AuditBatchStore.markAnchored(c, b.chain(), b.batchNo());
          anchored++;
        }
        c.commit();
      } catch (IOException | SQLException | IllegalStateException e) {
        // One failing anchor never stops the others or the batching (re-review 2, N3).
        rollbackQuietly(c, e);
        failures++;
        LOG.error("Audit anchoring failed: chain={} batch={}", b.chain(), b.batchNo(), e);
      }
    }
    c.commit();
    return new int[] {anchored, conflicts, failures};
  }
}
