package com.psc.core.audit.internal.merkle;

import com.psc.core.audit.internal.persistence.AuditBatchStore;
import com.psc.core.audit.internal.persistence.AuditBatchStore.Batch;
import com.psc.core.audit.internal.persistence.AuditSources;
import com.psc.core.audit.internal.persistence.AuditSources.Chain;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

/**
 * Merkle batcher (ADR-0017 rev 3, amendments 1 and 2). Connects as {@code psc_audit}. One run:
 *
 * <ol>
 *   <li>take the cluster-wide lock;
 *   <li>stop everything if an epoch has been declared for another database cluster (known by its
 *       {@link Identity}), or if the anchor store holds a restore record this database does not
 *       know (a fail-back cluster, or a restore in progress);
 *   <li>pre-check every chain against the anchor store: a chain with an anchor beyond its head (or
 *       in a later epoch) is behind its anchors, as after a lossy restore, and is skipped until the
 *       restore procedure has run (amendment 2 point 7);
 *   <li>anchor committed batches of the current epoch still missing their anchor;
 *   <li>write batches per chain, each in its own transaction whose first statement takes the
 *       snapshot horizon, so the server-set cut time lies at the cut (amendment 2 point 2);
 *   <li>anchor again.
 * </ol>
 */
public final class AuditBatcher {

  /** Opens a connection as psc_audit. */
  @FunctionalInterface
  public interface Connections {
    Connection open() throws SQLException;
  }

  /**
   * What a run did. {@code failures} counts anchors or chains that failed and will retry; {@code
   * behind} lists chains skipped because they are behind their anchors; {@code unchecked} lists
   * chains skipped because the anchor store could not be read (an outage, not a restore); {@code
   * stopped} is true when nothing ran because this database is not the current epoch's target
   * cluster, was restored and has no epoch yet, or does not know a restore record in the store.
   */
  public record Result(
      boolean locked,
      List<Batch> created,
      int anchored,
      int conflicts,
      int failures,
      List<String> behind,
      List<String> unchecked,
      boolean stopped) {

    static Result notLocked() {
      return new Result(false, List.of(), 0, 0, 0, List.of(), List.of(), false);
    }

    static Result stoppedRun() {
      return new Result(true, List.of(), 0, 0, 0, List.of(), List.of(), true);
    }
  }

  private record Precheck(Set<String> behind, Set<String> unchecked, boolean unboundRecord) {

    Set<String> skipped() {
      Set<String> all = new TreeSet<>(behind);
      all.addAll(unchecked);
      return all;
    }
  }

  private static final Logger LOG = LoggerFactory.getLogger(AuditBatcher.class);
  private static final int MAX_BATCHES_PER_CHAIN = 10;
  private static final int LOCK_MISS_WARNING = 3;
  private static final long FULL_LISTING_NANOS = Duration.ofHours(1).toNanos();
  private static final Pattern CHAIN_KEY = Pattern.compile(LocalAnchorStore.CHAIN_KEY_RE);
  private static final tools.jackson.databind.json.JsonMapper BODY_JSON =
      tools.jackson.databind.json.JsonMapper.builder().build();
  private static final Pattern RESTORE_BODY =
      Pattern.compile("^restores/" + LocalAnchorStore.UUID_RE + "/body\\.json$");
  private static final String TOO_OLD = "psc:audit_batch_transaction_too_old";
  private static final int MIN_CAP = 100;

  /** Which database a connection leads to, as {@code audit_epoch.target_cluster} names it. */
  @FunctionalInterface
  public interface Identity {
    String of(Connection c) throws SQLException;

    /**
     * True if it is known to come from a restore, after which nothing is sealed without an epoch.
     */
    default boolean restored() {
      return false;
    }
  }

  private final Connections connections;
  private final Identity identity;
  private final AnchorStore anchors;
  private final int cap;

  private final AtomicInteger lockMisses = new AtomicInteger();
  private volatile long lastFullListing = Long.MIN_VALUE;

  /** For local and test databases, which name themselves with {@code psc.cluster_id}. */
  public AuditBatcher(Connections connections, AnchorStore anchors, int cap) {
    this(connections, AuditBatchStore::serverClusterId, anchors, cap);
  }

  public AuditBatcher(Connections connections, Identity identity, AnchorStore anchors, int cap) {
    if (cap < 1) {
      throw new IllegalArgumentException("psc.audit.batch.cap must be at least 1");
    }
    this.connections = connections;
    this.identity = identity;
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
      if (!lock(c)) {
        return Result.notLocked();
      }
      try {
        AuditSources.requireUtf8(c);
        long epoch = AuditBatchStore.currentEpoch(c);
        Map<Long, AuditBatchStore.Epoch> epochs = AuditBatchStore.epochs(c);
        String clusterId = identity.of(c);
        List<Chain> chains = new ArrayList<>();
        chains.add(Chain.platform());
        for (var tenant : AuditSources.tenantIds(c)) {
          chains.add(Chain.tenant(tenant));
        }
        c.commit();
        if (epoch == 0 && identity.restored()) {
          LOG.error("Audit batching stopped: a restored database without a declared epoch");
          return Result.stoppedRun();
        }
        if (epoch > 0
            && (clusterId.isEmpty() || !clusterId.equals(epochs.get(epoch).targetCluster()))) {
          LOG.error(
              "Audit batching stopped: this database is not the target cluster of epoch {}", epoch);
          return Result.stoppedRun();
        }
        Precheck check = precheck(c, chains, epoch, epochs);
        if (check.unboundRecord()) {
          return Result.stoppedRun();
        }
        Set<String> skipped = check.skipped();
        int[] before = anchorPending(c, skipped, epoch);
        List<Batch> created = new ArrayList<>();
        int failures = 0;
        for (Chain chain : chains) {
          if (skipped.contains(chain.id())) {
            continue;
          }
          // One transaction per batch: a failing batch never stops other chains (re-review N3),
          // and each batch's horizon is taken at the start of its own transaction.
          try {
            created.addAll(
                drain(c, chain, epoch, epoch > 0 ? epochs.get(epoch).recordBodySha256() : null));
          } catch (SQLException | IllegalStateException | ArithmeticException e) {
            rollbackQuietly(c, e);
            failures++;
            LOG.error("Audit batching failed for chain {}", chain.id(), e);
          }
        }
        int[] after = anchorPending(c, skipped, epoch);
        return new Result(
            true,
            created,
            before[0] + after[0],
            before[1] + after[1],
            failures + before[2] + after[2],
            List.copyOf(check.behind()),
            List.copyOf(check.unchecked()),
            false);
      } finally {
        release(c);
      }
    }
  }

  /**
   * Anchors committed, unanchored batches of every epoch without batching anything (amendment 2
   * point 8, step 2: the restore procedure anchors the surviving batches before it fences the old
   * timeline).
   */
  public Result anchorPendingOnly() throws SQLException {
    try (Connection c = connections.open()) {
      c.setAutoCommit(false);
      if (!lock(c)) {
        return Result.notLocked();
      }
      try {
        AuditSources.requireUtf8(c);
        c.commit();
        int[] done = anchorPending(c, Set.of(), -1);
        return new Result(true, List.of(), done[0], done[1], done[2], List.of(), List.of(), false);
      } finally {
        release(c);
      }
    }
  }

  /** The lock comes first, so anchoring and batching never run twice at once (re-review N4). */
  private boolean lock(Connection c) throws SQLException {
    boolean locked = AuditBatchStore.tryBatcherLock(c);
    c.commit();
    if (!locked) {
      int misses = lockMisses.incrementAndGet();
      if (misses >= LOCK_MISS_WARNING) {
        LOG.warn("Audit batcher lock held elsewhere for {} consecutive runs", misses);
      }
      return false;
    }
    lockMisses.set(0);
    return true;
  }

  /**
   * Up to {@link #MAX_BATCHES_PER_CHAIN} batches for one chain, each committed on its own. A batch
   * whose transaction outlives the database's limit is refused; the range is retried with a smaller
   * cap, so a large backlog cannot stall the chain (review A1 M1).
   */
  private List<Batch> drain(Connection c, Chain chain, long epoch, String recordBodySha256)
      throws SQLException {
    List<Batch> made = new ArrayList<>();
    int chainCap = cap;
    int i = 0;
    while (i < MAX_BATCHES_PER_CHAIN) {
      Optional<Batch> batch;
      try {
        batch = batch(c, chain, epoch, recordBodySha256, chainCap);
      } catch (SQLException e) {
        if (!String.valueOf(e.getMessage()).contains(TOO_OLD) || chainCap <= MIN_CAP) {
          throw e;
        }
        rollbackQuietly(c, e);
        chainCap = Math.max(MIN_CAP, chainCap / 2);
        LOG.warn(
            "Audit batch for chain {} outlived the transaction limit; retrying with cap {}",
            chain.id(),
            chainCap);
        continue;
      }
      c.commit();
      if (batch.isEmpty()) {
        break;
      }
      made.add(batch.get());
      i++;
    }
    return made;
  }

  /**
   * Chains behind their anchors (amendment 2 point 7). Every run checks the key after each chain's
   * head; once an hour (and on the first run) the whole store is listed, which also finds anchors
   * in later epochs, non-contiguous anchors beyond the head, and restore records this database does
   * not know. A chain that cannot be checked is skipped as unchecked: an outage is not reported as
   * a restore (review A1 M6). Only the affected chain stops; a planted anchor in one chain cannot
   * stop the others. An unknown restore record stops everything: a restore is in progress, or this
   * cluster is not the newest timeline (review A1 M2); only the restore role writes {@code
   * restores/}.
   */
  private Precheck precheck(
      Connection c, List<Chain> chains, long epoch, Map<Long, AuditBatchStore.Epoch> epochs)
      throws SQLException {
    Set<String> boundRecords = new HashSet<>();
    epochs.values().forEach(e -> boundRecords.add(e.recordBodyKey()));
    Map<String, Long> heads = new HashMap<>();
    for (Chain chain : chains) {
      heads.put(
          chain.id(), AuditBatchStore.last(c, chain.id(), epoch).map(Batch::batchNo).orElse(0L));
    }
    c.commit();
    Set<String> behind = new TreeSet<>();
    Set<String> unchecked = new TreeSet<>();
    for (Chain chain : chains) {
      try {
        if (anchors.exists(AnchorStore.key(chain.id(), epoch, heads.get(chain.id()) + 1))) {
          behind.add(chain.id());
        }
      } catch (IOException | UncheckedIOException | IllegalArgumentException e) {
        unchecked.add(chain.id());
        LOG.error("Audit pre-check could not read the anchor store for chain {}", chain.id(), e);
      }
    }
    boolean unboundRecord = false;
    long now = System.nanoTime();
    if (lastFullListing == Long.MIN_VALUE || now - lastFullListing >= FULL_LISTING_NANOS) {
      try {
        Set<String> listedOthers = null;
        for (String key : anchors.keys()) {
          if (RESTORE_BODY.matcher(key).matches() && !boundRecords.contains(key)) {
            if (listedOthers == null) {
              listedOthers = listedByDeclared(epochs);
            }
            if (listedOthers.contains(key)) {
              continue;
            }
            unboundRecord = true;
            LOG.error(
                "Audit batching stopped: the anchor store holds restore record {}, which this"
                    + " database does not know",
                key);
            continue;
          }
          Matcher m = CHAIN_KEY.matcher(key);
          if (!m.matches() || !heads.containsKey(m.group(1))) {
            continue;
          }
          long keyEpoch = m.group(2) == null ? 0 : Long.parseLong(m.group(2));
          long batchNo = Long.parseLong(m.group(3));
          if (keyEpoch > epoch || (keyEpoch == epoch && batchNo > heads.get(m.group(1)))) {
            behind.add(m.group(1));
          }
        }
        if (!unboundRecord) {
          lastFullListing = now;
        }
      } catch (IOException | UncheckedIOException | IllegalArgumentException e) {
        LOG.error("Audit pre-check could not list the anchor store", e);
        chains.forEach(ch -> unchecked.add(ch.id()));
      }
    }
    unchecked.removeAll(behind);
    for (String chain : behind) {
      LOG.error("Audit chain {} is behind its anchors: restore detected", chain);
    }
    return new Precheck(behind, unchecked, unboundRecord);
  }

  /**
   * Restore bodies that a declared epoch's record body lists among its other bodies (an abandoned
   * attempt or a superseded timeline, amendment 2 point 11), with the hash it recorded: these are
   * accounted for and do not stop batching (review A2a H2). The declared body itself must match the
   * hash in {@code audit_epoch}; anything unreadable counts as not listed (fail closed).
   */
  private Set<String> listedByDeclared(Map<Long, AuditBatchStore.Epoch> epochs) throws IOException {
    Set<String> listed = new HashSet<>();
    for (AuditBatchStore.Epoch e : epochs.values()) {
      Optional<byte[]> body = anchors.get(e.recordBodyKey());
      if (body.isEmpty() || !sha256Hex(body.get()).equals(e.recordBodySha256())) {
        continue;
      }
      try {
        for (JsonNode other : BODY_JSON.readTree(body.get()).path("otherBodies")) {
          String key = other.path("key").asString("");
          Optional<byte[]> bytes = RESTORE_BODY.matcher(key).matches() ? anchors.get(key) : null;
          if (bytes != null
              && bytes.isPresent()
              && sha256Hex(bytes.get()).equals(other.path("sha256").asString(""))) {
            listed.add(key);
          }
        }
      } catch (JacksonException ex) {
        LOG.error("Audit pre-check could not read declared restore record {}", e.recordBodyKey());
      }
    }
    return listed;
  }

  static String sha256Hex(byte[] bytes) {
    try {
      return java.util.HexFormat.of()
          .formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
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

  /**
   * One batch in the current transaction; the horizon is its first statement. The first batch of a
   * chain in a new epoch starts where the chain's last earlier batch (surviving or recovered) ended
   * and chains from the epoch link over that batch's root and the declared record's hash (amendment
   * 2 point 15); a chain that never had a batch starts at 0 from the zero root.
   */
  private Optional<Batch> batch(
      Connection c, Chain chain, long epoch, String recordBodySha256, int batchCap)
      throws SQLException {
    long horizon = AuditBatchStore.horizon(c);
    Optional<Batch> last = AuditBatchStore.last(c, chain.id(), epoch);
    long from;
    String prev;
    if (last.isPresent()) {
      from = last.get().toXid();
      prev = last.get().chainedRoot();
    } else if (epoch > 0) {
      Optional<Batch> earlier = AuditBatchStore.lastBefore(c, chain.id(), epoch);
      from = earlier.map(Batch::toXid).orElse(0L);
      prev =
          AuditMerkle.epochLink(
              earlier.map(Batch::chainedRoot).orElse(AuditMerkle.ZERO),
              chain.id(),
              epoch,
              recordBodySha256);
    } else {
      from = 0;
      prev = AuditMerkle.ZERO;
    }
    // Index probe from the chain head: no scan of the whole history (review 1.3b M4).
    if (from >= horizon || !AuditSources.hasRows(c, chain, from, horizon)) {
      return Optional.empty();
    }
    long to = AuditSources.boundary(c, chain, from, horizon, batchCap);
    AuditMerkle.Builder tree = new AuditMerkle.Builder();
    AuditSources.leaves(c, chain, from, to, tree::add);
    if (tree.count() == 0) {
      // hasRows found rows: an empty range means the boundary is wrong; never skip silently (N1).
      throw new SQLException("audit batch range is empty: " + chain.id());
    }
    int leafCount = Math.toIntExact(tree.count());
    long batchNo = last.map(b -> b.batchNo() + 1).orElse(1L);
    String merkle = AuditMerkle.hex(tree.root());
    Batch batch =
        new Batch(
            chain.id(),
            chain.tenantId(),
            epoch,
            batchNo,
            from,
            to,
            leafCount,
            merkle,
            prev,
            AuditMerkle.chained(prev, chain.id(), batchNo, from, to, leafCount, merkle),
            AuditMerkle.ALGORITHM,
            AnchorStore.key(chain.id(), epoch, batchNo),
            false,
            0,
            null);
    // The database sets the epoch and cut time; its CHECK ties the key to the epoch it set.
    AuditBatchStore.insert(c, batch);
    return Optional.of(batch);
  }

  /**
   * Writes anchors of committed, unanchored batches (read back with their server-set cut time), one
   * at a time; a failing anchor is logged and retried next run without stopping the others
   * (re-review N3). Skipped chains are left alone, and so are batches of other epochs than {@code
   * epoch} (-1: every epoch): after an epoch is declared, older batches belong to the restore
   * procedure (review A1 M5). Returns {anchored, conflicts, failures}.
   */
  private int[] anchorPending(Connection c, Set<String> skipped, long epoch) throws SQLException {
    int anchored = 0;
    int conflicts = 0;
    int failures = 0;
    for (Batch b : AuditBatchStore.unanchored(c)) {
      if (skipped.contains(b.chain()) || (epoch >= 0 && b.epoch() != epoch)) {
        continue;
      }
      try {
        AnchorStore.Put put = anchors.putIfAbsent(b.anchorKey(), AnchorDocument.of(b));
        if (put == AnchorStore.Put.EXISTS_DIFFERENT) {
          // Never overwritten: the conflict is reported once and left for investigation.
          LOG.error(
              "Audit anchor differs from its batch: chain={} epoch={} batch={}",
              b.chain(),
              b.epoch(),
              b.batchNo());
          AuditBatchStore.recordAnchorConflict(c, b.chain(), b.epoch(), b.batchNo());
          conflicts++;
        } else {
          AuditBatchStore.markAnchored(c, b.chain(), b.epoch(), b.batchNo());
          anchored++;
        }
        c.commit();
      } catch (IOException | SQLException | IllegalStateException e) {
        // One failing anchor never stops the others or the batching (re-review 2, N3).
        rollbackQuietly(c, e);
        failures++;
        LOG.error(
            "Audit anchoring failed: chain={} epoch={} batch={}",
            b.chain(),
            b.epoch(),
            b.batchNo(),
            e);
      }
    }
    c.commit();
    return new int[] {anchored, conflicts, failures};
  }
}
