package com.psc.core.audit.internal.merkle;

import com.psc.core.audit.internal.persistence.AuditBatchStore;
import com.psc.core.audit.internal.persistence.AuditBatchStore.Batch;
import com.psc.core.audit.internal.persistence.AuditSources;
import com.psc.core.audit.internal.persistence.AuditSources.Chain;
import com.psc.core.audit.internal.restore.ApproverRegistry;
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

  /**
   * Verification result. {@code warnings} are findings that are neither a pass nor a mismatch, such
   * as restore evidence only the AWS adapters can check (ADR-0017 amendment 2 point 18). {@code
   * information} lists accounted-for restore outcomes (lost, recovered, superseded: point 14).
   * {@link #verified()} means no mismatch; {@link #complete()} also means no warning. A report with
   * warnings is never a pass.
   */
  public record Report(
      int chains,
      int batches,
      List<Problem> problems,
      List<Problem> warnings,
      List<Problem> information) {

    public Report(int chains, int batches, List<Problem> problems, List<Problem> warnings) {
      this(chains, batches, problems, warnings, List.of());
    }

    public boolean complete() {
      return problems.isEmpty() && warnings.isEmpty();
    }

    public boolean verified() {
      return problems.isEmpty();
    }
  }

  private static final Pattern ANCHOR = Pattern.compile(LocalAnchorStore.CHAIN_KEY_RE);
  private static final Pattern RESTORE = Pattern.compile(LocalAnchorStore.RESTORE_KEY_RE);

  /** An anchor key's chain, epoch and batch number. */
  private record AnchorRef(String chain, long epoch, long batchNo) {}

  private final AuditBatcher.Connections connections;
  private final Reading anchors;
  private static final java.util.Set<String> LIVENESS =
      java.util.Set.of("CHAIN_MISSING", "UNBATCHED_BACKLOG", "HORIZON_STALLED");

  private final Duration backlogLimit;
  private final Duration confirmDelay;
  private final Optional<ApproverRegistry> registry;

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
    this(connections, anchors, backlogLimit, confirmDelay, Optional.empty());
  }

  /**
   * {@code registry}: the approver registry the restore records' approvals are checked against.
   * Without it, a database with a declared epoch cannot be verified (environment error).
   */
  public AuditVerifier(
      AuditBatcher.Connections connections,
      AnchorStore anchors,
      Duration backlogLimit,
      Duration confirmDelay,
      Optional<ApproverRegistry> registry) {
    this.registry = registry;
    this.connections = connections;
    this.anchors = new Reading(anchors);
    this.backlogLimit = backlogLimit;
    this.confirmDelay = confirmDelay;
  }

  /**
   * The verification broke off, for example because the database failed. {@link #problems} were
   * found before that and stand; nothing else was checked.
   */
  static final class Incomplete extends IOException {
    private static final long serialVersionUID = 1L;
    private final transient List<Problem> problems;

    Incomplete(List<Problem> problems, Exception cause) {
      super("the audit verification broke off", cause);
      this.problems = problems;
    }

    List<Problem> problems() {
      return problems;
    }
  }

  /**
   * The store during one verification: it is listed once, and an object that is too large to be
   * anything counts as unreadable and is noted, so it cannot stop the other checks.
   */
  private static final class Reading implements AnchorStore {
    private final AnchorStore store;
    private final TreeSet<String> invalid = new TreeSet<>();
    private List<String> listed;

    Reading(AnchorStore store) {
      this.store = store;
    }

    void begin() {
      invalid.clear();
      listed = null;
    }

    @Override
    public Put putIfAbsent(String key, byte[] content) throws IOException {
      throw new IOException("the verifier writes no anchors");
    }

    @Override
    public Optional<byte[]> get(String key) throws IOException {
      try {
        return store.get(key);
      } catch (InvalidObject e) {
        invalid.add(key);
        return Optional.empty();
      }
    }

    @Override
    public List<String> keys() throws IOException {
      if (listed == null) {
        listed = List.copyOf(store.keys());
      }
      return listed;
    }

    @Override
    public List<Weakness> weaknesses() throws IOException {
      return store.weaknesses();
    }
  }

  public Report verify() throws IOException {
    List<Problem> problems = new ArrayList<>();
    anchors.begin();
    try {
      return verify(problems);
    } catch (SQLException
        | IOException
        | IllegalArgumentException
        | IllegalStateException
        | ArithmeticException
        | java.io.UncheckedIOException e) {
      invalid(problems);
      try {
        storage(problems);
      } catch (IOException also) {
        e.addSuppressed(also);
      }
      // Findings about delays need a second look that did not take place.
      throw new Incomplete(problems.stream().filter(p -> !LIVENESS.contains(p.code())).toList(), e);
    }
  }

  private Report verify(List<Problem> problems) throws SQLException, IOException {
    List<Problem> warnings = new ArrayList<>();
    List<Problem> information = new ArrayList<>();
    Map<String, List<Batch>> rowsByChain = new HashMap<>();
    RestoreBoundaries.Outcome boundary;
    List<String> restoreBodies = new ArrayList<>();
    // Anchors are listed before the database snapshot, so an anchor written meanwhile is never
    // mistaken for one whose batch row was deleted (review 1.3b M5).
    TreeMap<String, AnchorRef> anchorKeys = new TreeMap<>();
    for (String key : anchors.keys()) {
      Matcher m = ANCHOR.matcher(key);
      if (m.matches()) {
        anchorKeys.put(
            key,
            new AnchorRef(
                m.group(1),
                m.group(2) == null ? 0 : Long.parseLong(m.group(2)),
                Long.parseLong(m.group(3))));
      } else if (RESTORE.matcher(key).matches()) {
        if (key.endsWith("/body.json")) {
          restoreBodies.add(key);
        }
      } else {
        problems.add(new Problem("-", 0, "UNEXPECTED_ANCHOR_KEY"));
      }
    }
    int batches = 0;
    TreeSet<String> chains = new TreeSet<>();
    Map<String, Long> lastBatchNo = new HashMap<>();
    Map<Long, AuditBatchStore.Epoch> epochs;
    try (Connection c = snapshot()) {
      AuditSources.requireUtf8(c);
      long horizon = AuditBatchStore.horizon(c);
      epochs = AuditBatchStore.epochs(c);
      chains.addAll(AuditBatchStore.chains(c));
      anchorKeys.values().forEach(a -> chains.add(a.chain()));
      List<UUID> tenants = AuditSources.tenantIds(c);
      tenants.forEach(t -> chains.add(Chain.tenant(t).id()));
      chains.add(Chain.platform().id());
      for (String chainId : chains) {
        Chain chain = chainFor(chainId);
        List<Batch> rows = AuditBatchStore.chain(c, chainId);
        rowsByChain.put(chainId, rows);
        batches += rows.size();
        String prev = AuditMerkle.ZERO;
        long expectedFrom = 0;
        long epoch = 0;
        long index = 0;
        for (Batch b : rows) {
          if (b.epoch() != epoch) {
            // First batch of a later epoch (ADR-0017 amendment 2 point 15): it starts where the
            // chain's last batch of an earlier epoch ended, and chains from the epoch link over
            // that batch's root and the declared restore record's hash (review A1 H1).
            epoch = b.epoch();
            index = 0;
            AuditBatchStore.Epoch declared = epochs.get(epoch);
            if (declared == null) {
              problems.add(new Problem(chainId, b.batchNo(), "BATCH_IN_UNKNOWN_EPOCH"));
            } else {
              String link =
                  AuditMerkle.epochLink(prev, chainId, epoch, declared.recordBodySha256());
              if (!b.prevChainedRoot().equals(link)) {
                problems.add(new Problem(chainId, b.batchNo(), "EPOCH_LINK_MISMATCH"));
              }
            }
            prev = b.prevChainedRoot();
          }
          index++;
          lastBatchNo.merge(key(chainId, epoch), b.batchNo(), Math::max);
          if (b.batchNo() != index) {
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
          anchorKeys.remove(AnchorStore.key(b.chain(), b.epoch(), b.batchNo()));
          prev = chained;
          expectedFrom = b.toXid();
        }
        liveness(c, chain, rows.isEmpty(), expectedFrom, horizon, problems);
      }
      if (!epochs.isEmpty() && registry.isEmpty()) {
        throw new IllegalStateException("an approver registry is needed to verify restore records");
      }
      // The restore boundaries (amendment 2, increment A2b), on the same snapshot.
      boundary =
          new RestoreBoundaries(
                  c,
                  anchors,
                  registry.orElse(ApproverRegistry.empty()),
                  rowsByChain,
                  problems,
                  information,
                  warnings)
              .check(epochs, restoreBodies);
      c.rollback();
    }
    java.util.Set<String> bound = new java.util.HashSet<>();
    epochs.values().forEach(e -> bound.add(e.recordBodyKey()));
    for (String body : restoreBodies) {
      if (!bound.contains(body) && !boundary.accountedBodies().contains(body)) {
        // A restore record no declared record accounts for: a restore in progress, or a planted
        // record (point 11).
        problems.add(new Problem(RestoreBoundaries.restoreOf(body), 0, "RESTORE_RECORD_UNBOUND"));
      }
    }
    boundary.lostKeys().forEach(anchorKeys::remove);
    orphans(anchorKeys, lastBatchNo, epochs, boundary.superseded(), problems, information);
    invalid(problems);
    storage(problems);
    return new Report(
        chains.size(),
        batches,
        confirmLiveness(problems),
        List.copyOf(warnings),
        List.copyOf(information));
  }

  /**
   * Objects the storage does not protect as expected: hidden or repeated ({@code ANCHOR_VERSIONED})
   * or with a weak lock ({@code ANCHOR_LOCK_WEAK}; amendment 5). Always a mismatch.
   */
  private void storage(List<Problem> problems) throws IOException {
    for (AnchorStore.Weakness w : anchors.weaknesses()) {
      problems.add(problem(w.key(), w.code()));
    }
  }

  /** Objects that were too large to read: a mismatch each. */
  private void invalid(List<Problem> problems) {
    anchors.invalid.forEach(key -> problems.add(problem(key, "ANCHOR_INVALID")));
  }

  private static Problem problem(String key, String code) {
    Matcher m = ANCHOR.matcher(key);
    if (m.matches()) {
      return new Problem(m.group(1), Long.parseLong(m.group(3)), code);
    }
    boolean restore = RESTORE.matcher(key).matches();
    return new Problem(restore ? "restore:" + key.split("/")[1] : "-", 0, code);
  }

  private static String key(String chain, long epoch) {
    return chain + "#" + epoch;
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
   * Anchors with no batch row. One beyond the snapshot's last batch of its epoch may belong to a
   * batch that committed after the snapshot (or is not yet on the replica): it is checked again on
   * a fresh snapshot before it is reported (M5). An anchor in an epoch that was never declared is
   * {@code BATCH_IN_UNKNOWN_EPOCH} (ADR-0017 amendment 2).
   */
  private void orphans(
      TreeMap<String, AnchorRef> remaining,
      Map<String, Long> lastBatchNo,
      Map<Long, AuditBatchStore.Epoch> epochs,
      java.util.Set<Long> superseded,
      List<Problem> out,
      List<Problem> information)
      throws SQLException {
    if (remaining.isEmpty()) {
      return;
    }
    try (Connection fresh = snapshot()) {
      for (AnchorRef a : remaining.values()) {
        if (a.epoch() > 0 && !epochs.containsKey(a.epoch()) && superseded.contains(a.epoch())) {
          // An epoch a valid, backed restore record lists as superseded: lost as a whole (point
          // 11). Reported per anchor, so B can check each creation time (review A2b M2).
          information.add(new Problem(a.chain(), a.batchNo(), "EPOCH_LOST_IN_RESTORE"));
          continue;
        }
        if (a.epoch() > 0 && !epochs.containsKey(a.epoch())) {
          out.add(new Problem(a.chain(), a.batchNo(), "BATCH_IN_UNKNOWN_EPOCH"));
          continue;
        }
        boolean ahead = a.batchNo() > lastBatchNo.getOrDefault(key(a.chain(), a.epoch()), 0L);
        boolean nowPresent =
            ahead
                && AuditBatchStore.chain(fresh, a.chain()).stream()
                    .anyMatch(b -> b.epoch() == a.epoch() && b.batchNo() == a.batchNo());
        if (!nowPresent) {
          out.add(new Problem(a.chain(), a.batchNo(), "BATCH_ROW_MISSING"));
        }
      }
      fresh.rollback();
    }
  }

  /** The anchor must equal the document recomputed from the database, not just the batch row. */
  private void checkAnchor(
      Batch b, String chained, String merkle, int leafCount, String prev, List<Problem> problems)
      throws IOException {
    String key = AnchorStore.key(b.chain(), b.epoch(), b.batchNo());
    if (!key.equals(b.anchorKey())) {
      problems.add(new Problem(b.chain(), b.batchNo(), "ANCHOR_KEY_MISMATCH"));
    }
    Optional<byte[]> stored = anchors.get(key);
    if (anchors.invalid.contains(key)) {
      return; // reported as ANCHOR_INVALID
    }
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
            b.epoch(),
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
            0,
            b.cutAtMicros());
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

  /** Chain ids reaching here match the strict pattern, so the UUID always parses (L3). */
  private static Chain chainFor(String chainId) {
    return "platform".equals(chainId)
        ? Chain.platform()
        : Chain.tenant(UUID.fromString(chainId.substring("tenant:".length())));
  }
}
