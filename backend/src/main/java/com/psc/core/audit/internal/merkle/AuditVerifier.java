package com.psc.core.audit.internal.merkle;

import com.psc.core.audit.internal.persistence.AuditBatchStore;
import com.psc.core.audit.internal.persistence.AuditBatchStore.Batch;
import com.psc.core.audit.internal.persistence.AuditSources;
import com.psc.core.audit.internal.persistence.AuditSources.Chain;
import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Independent verifier (ADR-0017 amendment 1). Connects read-only as {@code psc_audit_verifier}.
 * Integrity: for every chain found in the database or the anchor store it recomputes each batch
 * from the audited rows and checks it against the batch row and the anchor. Liveness (review 1.3b
 * H1): it also reports tenants with audited rows but no chain, and finished rows left unbatched for
 * longer than the backlog limit, so a stalled or disabled batcher cannot hide changes.
 */
public final class AuditVerifier {

  /** One mismatch; {@code batchNo} is 0 when it concerns the whole chain. */
  public record Problem(String chain, long batchNo, String code) {}

  /** Verification result. */
  public record Report(int chains, int batches, List<Problem> problems) {

    public boolean verified() {
      return problems.isEmpty();
    }
  }

  private static final Pattern ANCHOR =
      Pattern.compile(
          "^chains/(platform|tenant:" + LocalAnchorStore.UUID_RE + ")/(\\d{12})\\.json$");

  private final AuditBatcher.Connections connections;
  private final AnchorStore anchors;
  private static final java.util.Set<String> LIVENESS =
      java.util.Set.of("CHAIN_MISSING", "UNBATCHED_BACKLOG", "HORIZON_STALLED");

  private final Duration backlogLimit;
  private final Duration confirmDelay;

  public AuditVerifier(
      AuditBatcher.Connections connections, AnchorStore anchors, Duration backlogLimit) {
    this(connections, anchors, backlogLimit, Duration.ZERO);
  }

  /**
   * {@code confirmDelay}: liveness findings are confirmed on a fresh snapshot taken this much
   * later, so a long transaction committing at the wrong moment is not reported (re-review 2, issue
   * 5).
   */
  public AuditVerifier(
      AuditBatcher.Connections connections,
      AnchorStore anchors,
      Duration backlogLimit,
      Duration confirmDelay) {
    this.connections = connections;
    this.anchors = anchors;
    this.backlogLimit = backlogLimit;
    this.confirmDelay = confirmDelay;
  }

  public Report verify() throws SQLException, IOException {
    List<Problem> problems = new ArrayList<>();
    // Anchors are listed before the database snapshot, so an anchor written meanwhile is never
    // mistaken for one whose batch row was deleted (review 1.3b M5).
    TreeMap<String, Long> anchorKeys = new TreeMap<>();
    for (String key : anchors.keys()) {
      Matcher m = ANCHOR.matcher(key);
      if (m.matches()) {
        anchorKeys.put(key, Long.parseLong(m.group(2)));
      } else {
        problems.add(new Problem("-", 0, "UNEXPECTED_ANCHOR_KEY"));
      }
    }
    int batches = 0;
    TreeSet<String> chains = new TreeSet<>();
    Map<String, Long> lastBatchNo = new HashMap<>();
    try (Connection c = snapshot()) {
      AuditSources.requireUtf8(c);
      long horizon = AuditBatchStore.horizon(c);
      chains.addAll(AuditBatchStore.chains(c));
      anchorKeys.keySet().forEach(k -> chains.add(chainOf(k)));
      List<UUID> tenants = AuditSources.tenantIds(c);
      tenants.forEach(t -> chains.add(Chain.tenant(t).id()));
      chains.add(Chain.platform().id());
      for (String chainId : chains) {
        Chain chain = chainFor(chainId);
        List<Batch> rows = AuditBatchStore.chain(c, chainId);
        batches += rows.size();
        lastBatchNo.put(chainId, rows.isEmpty() ? 0 : rows.get(rows.size() - 1).batchNo());
        String prev = AuditMerkle.ZERO;
        long expectedFrom = 0;
        for (int i = 0; i < rows.size(); i++) {
          Batch b = rows.get(i);
          if (b.batchNo() != i + 1) {
            problems.add(new Problem(chainId, b.batchNo(), "BATCH_NUMBER_GAP"));
          }
          if (b.fromXid() != expectedFrom) {
            problems.add(new Problem(chainId, b.batchNo(), "XID_RANGE_GAP"));
          }
          if (!b.prevChainedRoot().equals(prev)) {
            problems.add(new Problem(chainId, b.batchNo(), "CHAIN_LINK_BROKEN"));
          }
          AuditMerkle.Builder tree = new AuditMerkle.Builder();
          AuditSources.leaves(c, chain, b.fromXid(), b.toXid(), tree::add);
          int leafCount = Math.toIntExact(tree.count());
          String merkle = AuditMerkle.hex(tree.root());
          if (leafCount != b.leafCount()) {
            problems.add(new Problem(chainId, b.batchNo(), "LEAF_COUNT_MISMATCH"));
          }
          if (!merkle.equals(b.merkleRoot())) {
            problems.add(new Problem(chainId, b.batchNo(), "MERKLE_ROOT_MISMATCH"));
          }
          String chained =
              AuditMerkle.chained(
                  prev, chainId, b.batchNo(), b.fromXid(), b.toXid(), leafCount, merkle);
          if (!chained.equals(b.chainedRoot())) {
            problems.add(new Problem(chainId, b.batchNo(), "CHAINED_ROOT_MISMATCH"));
          }
          checkAnchor(b, chained, merkle, leafCount, prev, problems);
          anchorKeys.remove(b.anchorKey());
          prev = chained;
          expectedFrom = b.toXid();
        }
        liveness(c, chain, rows.isEmpty(), expectedFrom, horizon, problems);
      }
      c.rollback();
    }
    orphans(anchorKeys, lastBatchNo, problems);
    return new Report(chains.size(), batches, confirmLiveness(problems));
  }

  /** Keeps a liveness finding only if a fresh snapshot, taken after the delay, still shows it. */
  private List<Problem> confirmLiveness(List<Problem> problems) throws SQLException {
    if (problems.stream().noneMatch(p -> LIVENESS.contains(p.code()))) {
      return List.copyOf(problems);
    }
    try {
      Thread.sleep(confirmDelay.toMillis());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return List.copyOf(problems);
    }
    List<Problem> confirmed = new ArrayList<>();
    try (Connection c = snapshot()) {
      long horizon = AuditBatchStore.horizon(c);
      for (Problem p : problems) {
        if (!LIVENESS.contains(p.code())) {
          confirmed.add(p);
          continue;
        }
        List<Batch> rows = AuditBatchStore.chain(c, p.chain());
        long head = rows.isEmpty() ? 0 : rows.get(rows.size() - 1).toXid();
        List<Problem> again = new ArrayList<>();
        liveness(c, chainFor(p.chain()), rows.isEmpty(), head, horizon, again);
        if (again.stream().anyMatch(a -> a.code().equals(p.code()))) {
          confirmed.add(p);
        }
      }
      c.rollback();
    }
    return List.copyOf(confirmed);
  }

  /**
   * Liveness (H1, re-review N2): finished rows left unbatched too long, a tenant with rows and no
   * chain, and committed rows older than the limit that are still above the snapshot horizon
   * (something holds the horizon back, so nothing can be batched).
   */
  private void liveness(
      Connection c, Chain chain, boolean noBatches, long head, long horizon, List<Problem> out)
      throws SQLException {
    long limit = backlogLimit.toSeconds();
    if (head < horizon && AuditSources.hasRowsOlderThan(c, chain, head, horizon, limit)) {
      out.add(new Problem(chain.id(), 0, noBatches ? "CHAIN_MISSING" : "UNBATCHED_BACKLOG"));
    }
    if (AuditSources.hasRowsOlderThan(c, chain, Math.max(head, horizon), Long.MAX_VALUE, limit)) {
      out.add(new Problem(chain.id(), 0, "HORIZON_STALLED"));
    }
  }

  /**
   * Anchors with no batch row. One beyond the snapshot's last batch may belong to a batch that
   * committed after the snapshot (or is not yet on the replica): it is checked again on a fresh
   * snapshot before it is reported (M5).
   */
  private void orphans(
      TreeMap<String, Long> remaining, Map<String, Long> lastBatchNo, List<Problem> out)
      throws SQLException {
    if (remaining.isEmpty()) {
      return;
    }
    try (Connection fresh = snapshot()) {
      for (Map.Entry<String, Long> e : remaining.entrySet()) {
        String chain = chainOf(e.getKey());
        boolean ahead = e.getValue() > lastBatchNo.getOrDefault(chain, 0L);
        boolean nowPresent =
            ahead
                && AuditBatchStore.chain(fresh, chain).stream()
                    .anyMatch(b -> b.batchNo() == e.getValue());
        if (!nowPresent) {
          out.add(new Problem(chain, e.getValue(), "BATCH_ROW_MISSING"));
        }
      }
      fresh.rollback();
    }
  }

  /** The anchor must equal the document recomputed from the database, not just the batch row. */
  private void checkAnchor(
      Batch b, String chained, String merkle, int leafCount, String prev, List<Problem> problems)
      throws IOException {
    if (!AnchorStore.key(b.chain(), b.batchNo()).equals(b.anchorKey())) {
      problems.add(new Problem(b.chain(), b.batchNo(), "ANCHOR_KEY_MISMATCH"));
    }
    Optional<byte[]> stored = anchors.get(AnchorStore.key(b.chain(), b.batchNo()));
    if (stored.isEmpty()) {
      // A batch committed moments ago may not be anchored yet (re-review N5).
      if (b.anchored() || b.ageSeconds() >= backlogLimit.toSeconds()) {
        problems.add(new Problem(b.chain(), b.batchNo(), "ANCHOR_MISSING"));
      }
      return;
    }
    Batch recomputed =
        new Batch(
            b.chain(),
            b.tenantId(),
            b.batchNo(),
            b.fromXid(),
            b.toXid(),
            leafCount,
            merkle,
            prev,
            chained,
            AuditMerkle.ALGORITHM,
            b.anchorKey(),
            true,
            0);
    if (!Arrays.equals(stored.get(), AnchorDocument.of(recomputed))) {
      problems.add(new Problem(b.chain(), b.batchNo(), "ANCHOR_MISMATCH"));
    }
  }

  /** A read-only, repeatable-read transaction: one consistent snapshot. */
  private Connection snapshot() throws SQLException {
    Connection c = connections.open();
    c.setAutoCommit(false);
    c.setReadOnly(true);
    try (var s = c.createStatement()) {
      s.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY");
    }
    return c;
  }

  private static String chainOf(String anchorKey) {
    Matcher m = ANCHOR.matcher(anchorKey);
    if (!m.matches()) {
      throw new IllegalStateException("unexpected anchor key");
    }
    return m.group(1);
  }

  /** Chain ids reaching here match the strict pattern, so the UUID always parses (L3). */
  private static Chain chainFor(String chainId) {
    return "platform".equals(chainId)
        ? Chain.platform()
        : Chain.tenant(UUID.fromString(chainId.substring("tenant:".length())));
  }
}
