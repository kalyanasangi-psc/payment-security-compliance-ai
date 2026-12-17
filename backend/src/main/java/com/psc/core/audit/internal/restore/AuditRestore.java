package com.psc.core.audit.internal.restore;

import com.psc.core.audit.internal.merkle.AnchorDocument;
import com.psc.core.audit.internal.merkle.AnchorStore;
import com.psc.core.audit.internal.merkle.AuditBatcher;
import com.psc.core.audit.internal.merkle.AuditMerkle;
import com.psc.core.audit.internal.merkle.LocalAnchorStore;
import com.psc.core.audit.internal.persistence.AuditBatchStore;
import com.psc.core.audit.internal.persistence.AuditBatchStore.Batch;
import com.psc.core.audit.internal.persistence.AuditSources;
import com.psc.core.audit.internal.persistence.AuditSources.Chain;
import com.psc.pack.json.CanonicalJson;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The audit restore procedure (ADR-0017 amendment 2 point 8), run by {@code psc_audit_restore}
 * after a lossy database restore. A resumable state machine keyed by the restore id: each completed
 * step writes a create-only object {@code restores/<id>/steps/<n>.json}, and a rerun resumes after
 * the last one. The procedure holds the batcher's advisory lock for the whole run, so no batch is
 * cut while it works (review A2a M1).
 *
 * <ol>
 *   <li>anchor the surviving batches that were never anchored ({@code anchorPendingOnly}; done
 *       before X0 is fixed, so its platform events lie below the horizon), take the batcher lock,
 *       record X0 and H (equal, with no transaction holding an xid and no audited row at or above
 *       H), check the target cluster, collect the evidence;
 *   <li>confirm that nothing is left unanchored;
 *   <li>fence the old timeline;
 *   <li>list the anchors and other restore bodies, and choose the new epoch;
 *   <li>recover the current epoch's batches that the restored database reproduces ({@code to_xid <=
 *       X0}); the rest are lost, and a lost batch cut at or before R refuses the restore;
 *   <li>commit to the tail {@code [tail start, H)} of every chain;
 *   <li>write the record body and wait for two approvals from distinct registry approvers, neither
 *       of them the operator;
 *   <li>re-check the database against the body, declare the epoch ({@code declare_audit_epoch}) and
 *       unfence.
 * </ol>
 *
 * <p>Increment A2a runs in local mode only: the evidence and fence are local stubs, so every
 * declared boundary stays unverified until increment B supplies the AWS adapters.
 */
public final class AuditRestore {

  /** How a run ended. */
  public enum Outcome {
    DECLARED,
    WAITING_FOR_APPROVALS
  }

  /** A run's result: the new epoch and the record body's hash, once written. */
  public record Result(Outcome outcome, long epoch, String recordBodySha256) {}

  /** The procedure refused to continue; {@code code} names the reason. */
  public static final class Refused extends Exception {
    private static final long serialVersionUID = 1L;
    private final String code;

    public Refused(String code, String message) {
      super(message);
      this.code = code;
    }

    public String code() {
      return code;
    }
  }

  static final String FORMAT = RestoreRecord.FORMAT;
  static final String UNVERIFIABLE = "unverifiable-locally";
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final Pattern OPERATOR = Pattern.compile("^[a-z0-9-]{1,64}$");
  private static final Pattern CHAIN_KEY = Pattern.compile(LocalAnchorStore.CHAIN_KEY_RE);
  private static final Pattern BODY =
      Pattern.compile("^restores/(" + LocalAnchorStore.UUID_RE + ")/body\\.json$");
  private static final long DATA_TEST_LIMIT = 100_000;

  private final AuditBatcher.Connections restoreDb;
  private final AuditBatcher batcher;
  private final AnchorStore anchors;
  private final RestoreEvidence evidence;
  private final Fence fence;
  private final ApproverRegistry registry;
  private final String operator;
  private final UUID restoreId;

  public AuditRestore(
      AuditBatcher.Connections restoreDb,
      AuditBatcher batcher,
      AnchorStore anchors,
      RestoreEvidence evidence,
      Fence fence,
      ApproverRegistry registry,
      String operator,
      UUID restoreId) {
    String normalised = operator == null ? "" : operator.toLowerCase(java.util.Locale.ROOT);
    if (!OPERATOR.matcher(normalised).matches()) {
      throw new IllegalArgumentException("the operator id must match [a-z0-9-]{1,64}");
    }
    this.restoreDb = restoreDb;
    this.batcher = batcher;
    this.anchors = anchors;
    this.evidence = evidence;
    this.fence = fence;
    this.registry = registry;
    this.operator = normalised;
    this.restoreId = restoreId;
  }

  public Result run() throws SQLException, IOException, Refused {
    ObjectNode s1 = step(1).orElse(null);
    List<String> pending = List.of();
    if (s1 == null) {
      // Step 2's anchoring runs before X0 is fixed and before the lock is taken (the batcher needs
      // it): its anchorAuditBatch events then lie below the horizon (review A2a L7).
      pending = unanchoredKeys();
      AuditBatcher.Result anchored = batcher.anchorPendingOnly();
      if (!anchored.locked()) {
        throw new Refused("BATCHER_RUNNING", "the batcher holds its lock; retry");
      }
      if (anchored.failures() > 0 || anchored.conflicts() > 0) {
        throw new Refused("ANCHOR_PENDING_FAILED", "surviving batches could not all be anchored");
      }
    } else if (!operator.equals(s1.required("operator").asString())) {
      throw new Refused("OPERATOR_CHANGED", "this restore was started by another operator");
    }
    try (Connection lock = restoreDb.open()) {
      lock.setAutoCommit(false);
      boolean locked = AuditBatchStore.tryBatcherLock(lock);
      lock.commit();
      if (!locked) {
        throw new Refused("BATCHER_RUNNING", "the batcher holds its lock; retry");
      }
      try {
        return locked(s1, pending);
      } finally {
        lock.rollback();
        AuditBatchStore.releaseBatcherLock(lock);
        lock.commit();
      }
    }
  }

  private Result locked(ObjectNode first, List<String> pending)
      throws SQLException, IOException, Refused {
    ObjectNode s1 = first;
    if (s1 == null) {
      s1 = evidenceStep(pending);
      write(1, s1);
    }
    if (step(2).isEmpty()) {
      if (!unanchoredKeys().isEmpty()) {
        throw new Refused("ANCHOR_PENDING_FAILED", "unanchored batches remain");
      }
      ObjectNode s2 = JSON.createObjectNode();
      s2.put("unanchored", 0);
      write(2, s2);
    }
    ObjectNode s3 = step(3).orElse(null);
    if (s3 == null) {
      s3 = JSON.createObjectNode();
      s3.put("fence", fence.fence(restoreId));
      write(3, s3);
    }
    ObjectNode s4 = step(4).orElse(null);
    if (s4 == null) {
      s4 = listStep(s1);
      write(4, s4);
    }
    ObjectNode s5 = step(5).orElse(null);
    if (s5 == null) {
      s5 = recoverStep(s1, s4);
      write(5, s5);
    }
    ObjectNode s6 = step(6).orElse(null);
    if (s6 == null) {
      s6 = tailStep(s1);
      write(6, s6);
    }
    byte[] body = body(s1, s3, s4, s5, s6);
    String bodyKey = "restores/" + restoreId + "/body.json";
    AnchorStore.Put put = anchors.putIfAbsent(bodyKey, body);
    if (put == AnchorStore.Put.EXISTS_DIFFERENT) {
      // The steps and the body disagree: abandon this restore id. The next id's body lists this
      // one among its other bodies, so it never stops batching (review A2a H2).
      throw new Refused(
          "RECORD_BODY_CHANGED", "the record body for this restore id differs; use a new id");
    }
    String bodySha = sha256Hex(body);
    long epoch = s4.required("newEpoch").asLong();
    List<String> approved = approvers(restoreId, bodySha, operator);
    if (approved.size() < 2) {
      return new Result(Outcome.WAITING_FOR_APPROVALS, epoch, bodySha);
    }
    if (step(7).isEmpty()) {
      ObjectNode s7 = JSON.createObjectNode();
      ArrayNode list = s7.putArray("approvers");
      approved.forEach(list::add);
      write(7, s7);
    }
    if (step(8).isEmpty()) {
      declare(epoch, bodyKey, bodySha, s1, s6);
      ObjectNode s8 = JSON.createObjectNode();
      s8.put("unfence", fence.unfence(restoreId, epoch));
      write(8, s8);
    }
    return new Result(Outcome.DECLARED, epoch, bodySha);
  }

  // ---------- Step 1: X0, H, evidence ----------

  private ObjectNode evidenceStep(List<String> pending) throws SQLException, IOException, Refused {
    long x0;
    long h;
    long current;
    String cluster;
    try (Connection c = restoreDb.open()) {
      c.setAutoCommit(false);
      // Since PostgreSQL 14 a snapshot's xmax is the latest completed xid + 1, so a running
      // transaction can lie beyond it unseen. X0 = H therefore also needs no granted transaction-id
      // lock in the cluster (pg_locks needs no privilege and covers prepared transactions), with
      // both snapshots, taken before and after, equal (review A2a M2).
      if (count(c, "SELECT count(*) FROM pg_prepared_xacts") > 0) {
        throw new Refused("PREPARED_TRANSACTIONS", "prepared transactions exist");
      }
      long[] before = snapshot(c);
      long holders =
          count(
              c,
              "SELECT count(*) FROM pg_locks WHERE locktype = 'transactionid' AND granted"
                  + " AND pid IS DISTINCT FROM pg_backend_pid()");
      long[] after = snapshot(c);
      if (holders > 0 || before[0] != before[1] || after[0] != after[1] || before[0] != after[0]) {
        throw new Refused(
            "XID_HELD", "a transaction holds an xid; X0 and H differ (retry when it ends)");
      }
      h = before[0];
      x0 = before[1];
      // Point 8 step 1: no committed audited row at or above H.
      for (Chain chain : chains(c)) {
        if (AuditSources.hasRows(c, chain, h, Long.MAX_VALUE)) {
          throw new Refused(
              "ROWS_AT_OR_ABOVE_HORIZON", "an audited row lies at or above the horizon");
        }
      }
      current = AuditBatchStore.currentEpoch(c);
      cluster = AuditBatchStore.serverClusterId(c);
      c.rollback();
    }
    RestoreEvidence.Evidence collected = evidence.collect();
    // Microsecond precision, as timestamptz stores it, so the body equals the epoch row exactly.
    RestoreEvidence.Evidence facts =
        new RestoreEvidence.Evidence(
            collected.restorePoint().truncatedTo(ChronoUnit.MICROS),
            collected.restoreEventTime().truncatedTo(ChronoUnit.MICROS),
            collected.targetCluster(),
            collected.reference(),
            collected.incident(),
            collected.summary(),
            collected.sha256(),
            collected.verified());
    if (facts.restorePoint().isAfter(facts.restoreEventTime())) {
      throw new Refused("RESTORE_POINT_AFTER_EVENT", "the restore point is after the restore");
    }
    if (cluster.isEmpty() || !cluster.equals(facts.targetCluster())) {
      throw new Refused("NOT_TARGET_CLUSTER", "this database is not the restore's target cluster");
    }
    ObjectNode s = JSON.createObjectNode();
    s.put("operator", operator);
    s.put("nextXid", Long.toString(x0));
    s.put("tailHorizon", Long.toString(h));
    s.put("currentEpoch", current);
    s.put("restorePoint", facts.restorePoint().toString());
    s.put("restoreEventTime", facts.restoreEventTime().toString());
    s.put("targetCluster", facts.targetCluster());
    ObjectNode ev = s.putObject("evidence");
    ev.put("reference", facts.reference());
    ev.put("incident", facts.incident());
    ev.put("summary", facts.summary());
    ev.put("sha256", facts.sha256());
    ev.put("verified", facts.verified());
    s.put("approverRegistrySha256", registry.sha256());
    ArrayNode anchored = s.putArray("anchoredPending");
    pending.forEach(anchored::add);
    return s;
  }

  private static long[] snapshot(Connection c) throws SQLException {
    try (PreparedStatement s =
            c.prepareStatement(
                "SELECT pg_snapshot_xmin(snap)::text, pg_snapshot_xmax(snap)::text"
                    + " FROM (SELECT pg_current_snapshot() AS snap) q");
        ResultSet rs = s.executeQuery()) {
      rs.next();
      return new long[] {Long.parseLong(rs.getString(1)), Long.parseLong(rs.getString(2))};
    }
  }

  private static long count(Connection c, String sql) throws SQLException {
    try (PreparedStatement s = c.prepareStatement(sql);
        ResultSet rs = s.executeQuery()) {
      rs.next();
      return rs.getLong(1);
    }
  }

  /** Anchor keys of committed batches without an anchor (any epoch). */
  private List<String> unanchoredKeys() throws SQLException {
    List<String> keys = new ArrayList<>();
    try (Connection c = restoreDb.open();
        PreparedStatement s =
            c.prepareStatement(
                "SELECT anchor_key FROM audit_batch WHERE anchored_at IS NULL ORDER BY anchor_key");
        ResultSet rs = s.executeQuery()) {
      while (rs.next()) {
        keys.add(rs.getString(1));
      }
    }
    return keys;
  }

  // ---------- Step 4: list anchors and bodies, choose the new epoch ----------

  private ObjectNode listStep(ObjectNode s1) throws SQLException, IOException {
    long current = s1.required("currentEpoch").asLong();
    long highest = current;
    TreeSet<Long> superseded = new TreeSet<>();
    TreeSet<String> unboundEpochKeys = new TreeSet<>();
    Map<String, List<Long>> beyond = new TreeMap<>();
    ArrayNode others = JSON.createArrayNode();
    Map<String, Batch> heads = new TreeMap<>();
    // The last batch that survived the restore (no restore id): rows an abandoned attempt recovered
    // are listed as recovered, never as surviving (increment A2b).
    Map<String, Batch> survivors = new TreeMap<>();
    try (Connection c = restoreDb.open()) {
      c.setAutoCommit(false);
      highest = Math.max(highest, AuditBatchStore.currentEpoch(c));
      for (Chain chain : chains(c)) {
        AuditBatchStore.last(c, chain.id(), current).ifPresent(b -> heads.put(chain.id(), b));
        survivor(c, chain.id(), current).ifPresent(b -> survivors.put(chain.id(), b));
      }
      c.rollback();
    }
    List<String> keys = anchors.keys();
    for (String key : keys) {
      Matcher body = BODY.matcher(key);
      if (!body.matches() || body.group(1).equals(restoreId.toString())) {
        continue;
      }
      Optional<byte[]> bytes = anchors.get(key);
      if (bytes.isEmpty()) {
        continue;
      }
      // Every other body is listed with its hash, approved or not (abandoned attempts and
      // superseded timelines: amendment 2 point 11, review A2a H2). Only an epoch named by a
      // validly approved body counts towards numbering and supersession (point 1, review M3).
      Optional<Long> named = approvedEpoch(UUID.fromString(body.group(1)), bytes.get());
      ObjectNode other = others.addObject();
      other.put("key", key);
      other.put("sha256", sha256Hex(bytes.get()));
      if (named.isPresent()) {
        other.put("approvedEpoch", named.get());
        highest = Math.max(highest, named.get());
        if (named.get() > current) {
          superseded.add(named.get());
        }
      } else {
        other.putNull("approvedEpoch");
      }
    }
    for (String key : keys) {
      Matcher m = CHAIN_KEY.matcher(key);
      if (!m.matches()) {
        continue;
      }
      long epoch = m.group(2) == null ? 0 : Long.parseLong(m.group(2));
      long batchNo = Long.parseLong(m.group(3));
      if (epoch > current) {
        if (!superseded.contains(epoch)) {
          // A later-epoch key no approved body explains stays a mismatch (review A2a M3).
          unboundEpochKeys.add(key);
        }
      } else if (epoch == current) {
        Batch head = heads.get(m.group(1));
        if (batchNo > (head == null ? 0 : head.batchNo())) {
          beyond.computeIfAbsent(m.group(1), k -> new ArrayList<>()).add(batchNo);
        }
      }
    }
    ObjectNode s = JSON.createObjectNode();
    s.put("newEpoch", highest + 1);
    ArrayNode sup = s.putArray("superseded");
    superseded.forEach(sup::add);
    ArrayNode unbound = s.putArray("unboundEpochKeys");
    unboundEpochKeys.forEach(unbound::add);
    s.set("otherBodies", others);
    ObjectNode surviving = s.putObject("lastSurviving");
    survivors.forEach((chain, b) -> {
      ObjectNode h = surviving.putObject(chain);
      h.put("batchNo", b.batchNo());
      h.put("key", b.anchorKey());
      h.put("chainedRoot", b.chainedRoot());
    });
    ObjectNode chains = s.putObject("beyond");
    beyond.forEach((chain, numbers) -> {
      ArrayNode list = chains.putArray(chain);
      numbers.stream().sorted().forEach(list::add);
    });
    return s;
  }

  private static Optional<Batch> survivor(Connection c, String chain, long epoch)
      throws SQLException {
    try (PreparedStatement s =
        c.prepareStatement(
            "SELECT batch_no FROM audit_batch WHERE chain = ? AND epoch = ?"
                + " AND restore_id IS NULL ORDER BY batch_no DESC LIMIT 1")) {
      s.setString(1, chain);
      s.setLong(2, epoch);
      try (ResultSet rs = s.executeQuery()) {
        if (!rs.next()) {
          return Optional.empty();
        }
        return AuditBatchStore.get(c, chain, epoch, rs.getLong(1));
      }
    }
  }

  /**
   * The epoch another restore body names, if two registry approvers other than its own operator
   * signed it. Uses today's registry; increment B checks the registry valid at signing time.
   */
  private Optional<Long> approvedEpoch(UUID otherRestore, byte[] body) throws IOException {
    JsonNode doc;
    try {
      doc = JSON.readTree(body);
    } catch (JacksonException e) {
      return Optional.empty();
    }
    String otherOperator = doc.path("operator").asString("");
    if (approvers(otherRestore, sha256Hex(body), otherOperator).size() < 2
        || !doc.path("epoch").canConvertToLong()) {
      return Optional.empty();
    }
    return Optional.of(doc.path("epoch").asLong());
  }

  private static List<Chain> chains(Connection c) throws SQLException {
    List<Chain> chains = new ArrayList<>();
    chains.add(Chain.platform());
    for (UUID tenant : AuditSources.tenantIds(c)) {
      chains.add(Chain.tenant(tenant));
    }
    return chains;
  }

  // ---------- Step 5: recover reproducible batches ----------

  private ObjectNode recoverStep(ObjectNode s1, ObjectNode s4)
      throws SQLException, IOException, Refused {
    long current = s1.required("currentEpoch").asLong();
    long x0 = Long.parseLong(s1.required("nextXid").asString());
    Instant restorePoint = Instant.parse(s1.required("restorePoint").asString());
    ObjectNode s = JSON.createObjectNode();
    for (var entry : s4.required("beyond").properties()) {
      String chainId = entry.getKey();
      Chain chain = chainFor(chainId);
      ObjectNode out = s.putObject(chainId);
      ArrayNode lost = out.putArray("lost");
      boolean losing = false;
      long prevTo = 0;
      String prevRoot = null;
      for (JsonNode n : entry.getValue()) {
        long batchNo = n.asLong();
        String key = AnchorStore.key(chainId, current, batchNo);
        Optional<byte[]> stored = anchors.get(key);
        if (stored.isEmpty()) {
          throw new Refused("ANCHOR_VANISHED", "an anchor listed in step 4 is gone: " + key);
        }
        JsonNode doc;
        try {
          doc = JSON.readTree(stored.get());
        } catch (JacksonException e) {
          throw new Refused("ANCHOR_UNREADABLE", "an anchor is not valid JSON: " + key);
        }
        if (!losing && recover(chain, current, batchNo, doc, stored.get(), x0)) {
          continue;
        }
        if (!losing) {
          // The batch before the first lost one: what every lost anchor must chain from.
          Prev before = previous(chainId, current, batchNo);
          prevTo = before.toXid();
          prevRoot = before.chainedRoot();
        }
        losing = true;
        if (!RestoreRecord.continues(doc, chainId, current, batchNo, prevTo, prevRoot)) {
          throw new Refused(
              "LOST_BATCH_MISMATCH", "a lost anchor does not continue the chain: " + key);
        }
        prevTo = Long.parseLong(doc.required("toXid").asString());
        prevRoot = doc.required("chainedRoot").asString();
        ObjectNode l = lost.addObject();
        l.put("key", key);
        l.put("chainedRoot", doc.path("chainedRoot").asString(""));
        l.put("fromXid", doc.path("fromXid").asString(""));
        l.put("toXid", doc.path("toXid").asString(""));
        // The anchor's creation time is part of the evidence B adds (S3 version metadata).
        l.put("anchorCreatedAt", UNVERIFIABLE);
        if (current > 0) {
          long cutAt;
          try {
            cutAt = Long.parseLong(doc.required("cutAt").asString());
          } catch (NumberFormatException | JacksonException e) {
            throw new Refused("ANCHOR_UNREADABLE", "an anchor has no valid cut time: " + key);
          }
          l.put("cutAt", Long.toString(cutAt));
          if (!Instant.EPOCH.plus(cutAt, ChronoUnit.MICROS).isAfter(restorePoint)) {
            throw new Refused(
                "LOST_BATCH_MISMATCH",
                "a batch cut at or before the restore point does not reproduce: " + key);
          }
          l.put("cutCheck", "after-restore-point");
        } else {
          // Epoch-0 anchors carry no cut time: judged by the anchor creation time (B), so the
          // check is recorded as not done and the verifier reports a warning (review A2a L10).
          l.putNull("cutAt");
          l.put("cutCheck", UNVERIFIABLE);
        }
        dataTest(doc, x0, key);
      }
      ArrayNode recovered = out.putArray("recovered");
      recoveredRows(chainId, current).forEach(recovered::add);
    }
    return s;
  }

  /**
   * Recomputes one anchored batch from the restored database and, if it reproduces exactly, inserts
   * it as a recovered batch, re-reads and compares the anchor and marks it anchored, all in one
   * transaction. A row already there (a resumed run, or an abandoned attempt) counts when its
   * anchor document equals the stored one (review A2a H3). Returns false when it does not
   * reproduce.
   */
  private boolean recover(
      Chain chain, long epoch, long batchNo, JsonNode doc, byte[] stored, long x0)
      throws SQLException, IOException, Refused {
    long from;
    long to;
    try {
      from = Long.parseLong(doc.required("fromXid").asString());
      to = Long.parseLong(doc.required("toXid").asString());
    } catch (NumberFormatException | JacksonException e) {
      return false;
    }
    if (to > x0) {
      // Its range may contain xids the restored database hands out again (amendment 2 point 9).
      return false;
    }
    String key = AnchorStore.key(chain.id(), epoch, batchNo);
    try (Connection c = restoreDb.open()) {
      c.setAutoCommit(false);
      try {
        Optional<Batch> existing = AuditBatchStore.get(c, chain.id(), epoch, batchNo);
        if (existing.isPresent()) {
          c.rollback();
          return Arrays.equals(AnchorDocument.of(existing.get()), stored);
        }
        Optional<Batch> last = AuditBatchStore.last(c, chain.id(), epoch);
        long expectedNo = last.map(b -> b.batchNo() + 1).orElse(1L);
        if (batchNo != expectedNo) {
          c.rollback();
          return false;
        }
        long expectedFrom;
        String prev;
        if (last.isPresent()) {
          expectedFrom = last.get().toXid();
          prev = last.get().chainedRoot();
        } else if (epoch > 0) {
          // The current epoch's first batch: it chains from the epoch link (point 15).
          Optional<Batch> earlier = AuditBatchStore.lastBefore(c, chain.id(), epoch);
          expectedFrom = earlier.map(Batch::toXid).orElse(0L);
          AuditBatchStore.Epoch declared = AuditBatchStore.epochs(c).get(epoch);
          if (declared == null) {
            c.rollback();
            return false;
          }
          prev =
              AuditMerkle.epochLink(
                  earlier.map(Batch::chainedRoot).orElse(AuditMerkle.ZERO),
                  chain.id(),
                  epoch,
                  declared.recordBodySha256());
        } else {
          expectedFrom = 0;
          prev = AuditMerkle.ZERO;
        }
        if (from != expectedFrom || !prev.equals(doc.path("prevChainedRoot").asString(""))) {
          c.rollback();
          return false;
        }
        AuditMerkle.Builder tree = new AuditMerkle.Builder();
        AuditSources.leaves(c, chain, from, to, tree::add);
        int leafCount = Math.toIntExact(tree.count());
        String merkle = AuditMerkle.hex(tree.root());
        String chained =
            AuditMerkle.chained(prev, chain.id(), batchNo, from, to, leafCount, merkle);
        Long cutAt = epoch == 0 ? null : Long.parseLong(doc.required("cutAt").asString());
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
                chained,
                AuditMerkle.ALGORITHM,
                key,
                true,
                0,
                cutAt);
        if (!Arrays.equals(AnchorDocument.of(batch), stored)) {
          c.rollback();
          return false;
        }
        // GET and compare inside the transaction that inserts the row (review A2a L9).
        Optional<byte[]> again = anchors.get(key);
        if (again.isEmpty() || !Arrays.equals(again.get(), stored)) {
          c.rollback();
          throw new Refused("ANCHOR_VANISHED", "an anchor changed during recovery: " + key);
        }
        insertRecovered(c, batch);
        AuditBatchStore.markAnchored(c, chain.id(), epoch, batchNo);
        c.commit();
        return true;
      } catch (NumberFormatException | JacksonException | ArithmeticException e) {
        c.rollback();
        return false;
      } catch (SQLException e) {
        c.rollback();
        if (String.valueOf(e.getMessage()).contains("psc:audit_restore_beyond_horizon")) {
          // A transaction started after step 1 holds an xid at or below the range: retry later.
          throw new Refused("XID_HELD", "a transaction holds an xid during recovery; retry");
        }
        throw e;
      }
    }
  }

  /** Where the batch numbered {@code batchNo} must continue from: end and chained root. */
  record Prev(long toXid, String chainedRoot) {}

  /**
   * The batch before {@code batchNo} in {@code epoch}; for an epoch's first batch, the chain's last
   * batch of an earlier epoch and the epoch link (point 15), or zero in epoch 0. A missing row in
   * between gives a start nothing can chain from, so the caller refuses.
   */
  private Prev previous(String chain, long epoch, long batchNo) throws SQLException {
    try (Connection c = restoreDb.open()) {
      if (batchNo > 1) {
        return AuditBatchStore.get(c, chain, epoch, batchNo - 1)
            .map(b -> new Prev(b.toXid(), b.chainedRoot()))
            .orElse(new Prev(-1, ""));
      }
      if (epoch == 0) {
        return new Prev(0, AuditMerkle.ZERO);
      }
      AuditBatchStore.Epoch declared = AuditBatchStore.epochs(c).get(epoch);
      Optional<Batch> earlier = AuditBatchStore.lastBefore(c, chain, epoch);
      return new Prev(
          earlier.map(Batch::toXid).orElse(0L),
          AuditMerkle.epochLink(
              earlier.map(Batch::chainedRoot).orElse(AuditMerkle.ZERO),
              chain,
              epoch,
              declared.recordBodySha256()));
    }
  }

  private void insertRecovered(Connection c, Batch b) throws SQLException {
    try (PreparedStatement s =
        c.prepareStatement(
            "INSERT INTO audit_batch (chain, tenant_id, epoch, batch_no, from_xid, to_xid,"
                + " leaf_count, merkle_root, prev_chained_root, chained_root, algorithm,"
                + " anchor_key, cut_at, restore_id) VALUES (?, ?, ?, ?, ?::xid8, ?::xid8, ?, ?,"
                + " ?, ?, ?, ?, ?, ?)")) {
      s.setString(1, b.chain());
      s.setObject(2, b.tenantId());
      s.setLong(3, b.epoch());
      s.setLong(4, b.batchNo());
      s.setString(5, Long.toString(b.fromXid()));
      s.setString(6, Long.toString(b.toXid()));
      s.setInt(7, b.leafCount());
      s.setString(8, b.merkleRoot());
      s.setString(9, b.prevChainedRoot());
      s.setString(10, b.chainedRoot());
      s.setString(11, b.algorithm());
      s.setString(12, b.anchorKey());
      s.setObject(
          13,
          b.cutAtMicros() == null
              ? null
              : OffsetDateTime.ofInstant(
                  Instant.EPOCH.plus(b.cutAtMicros(), ChronoUnit.MICROS), ZoneOffset.UTC));
      s.setObject(14, restoreId);
      s.executeUpdate();
    }
  }

  /**
   * Recovered rows of the current epoch whose restore id was never declared: this restore's and
   * those of abandoned attempts (review A2a H3), read from the database so a resumed run lists
   * them.
   */
  private List<JsonNode> recoveredRows(String chain, long epoch) throws SQLException {
    List<JsonNode> rows = new ArrayList<>();
    try (Connection c = restoreDb.open();
        PreparedStatement s =
            c.prepareStatement(
                "SELECT b.batch_no, b.restore_id::text FROM audit_batch b WHERE b.chain = ?"
                    + " AND b.epoch = ? AND b.restore_id IS NOT NULL AND NOT EXISTS"
                    + " (SELECT 1 FROM audit_epoch e WHERE e.restore_id = b.restore_id)"
                    + " ORDER BY b.batch_no")) {
      s.setString(1, chain);
      s.setLong(2, epoch);
      try (ResultSet rs = s.executeQuery()) {
        while (rs.next()) {
          ObjectNode row = JSON.createObjectNode();
          row.put("batchNo", rs.getLong(1));
          row.put("restoreId", rs.getString(2));
          rows.add(row);
        }
      }
    }
    return rows;
  }

  /**
   * Best-effort data test (amendment 2 point 9): if every xid of a lost batch's range is committed
   * in the restored database, the batch should have reproduced. Real ranges almost always contain
   * aborted xids, so this rarely fires; the primary control is the server-set cut time.
   */
  private void dataTest(JsonNode doc, long x0, String key) throws SQLException, Refused {
    long from;
    long to;
    try {
      from = Long.parseLong(doc.required("fromXid").asString());
      to = Long.parseLong(doc.required("toXid").asString());
    } catch (NumberFormatException | JacksonException e) {
      return;
    }
    if (to > x0 || to <= from || to - from > DATA_TEST_LIMIT) {
      return;
    }
    try (Connection c = restoreDb.open();
        PreparedStatement s =
            c.prepareStatement(
                "SELECT bool_and(coalesce(pg_xact_status(x::text::xid8) = 'committed', false))"
                    + " FROM generate_series(?::bigint, ?::bigint - 1) x")) {
      s.setLong(1, from);
      s.setLong(2, to);
      try (ResultSet rs = s.executeQuery()) {
        if (rs.next() && rs.getBoolean(1)) {
          throw new Refused(
              "LOST_BATCH_MISMATCH",
              "every transaction of a lost batch committed, yet it does not reproduce: " + key);
        }
      }
    }
  }

  // ---------- Step 6: tail commitment ----------

  private ObjectNode tailStep(ObjectNode s1) throws SQLException, Refused {
    long current = s1.required("currentEpoch").asLong();
    long h = Long.parseLong(s1.required("tailHorizon").asString());
    ObjectNode s = JSON.createObjectNode();
    try (Connection c = restoreDb.open()) {
      c.setAutoCommit(false);
      requireNothingBeyond(c, s1);
      for (Chain chain : chains(c)) {
        Optional<Batch> last = head(c, chain.id(), current);
        long start = last.map(Batch::toXid).orElse(0L);
        if (start > h) {
          throw new Refused("BATCHED_AFTER_RESTORE", "a chain's head lies beyond the horizon");
        }
        AuditMerkle.Builder tree = new AuditMerkle.Builder();
        if (start < h) {
          AuditSources.leaves(c, chain, start, h, tree::add);
        }
        ObjectNode t = s.putObject(chain.id());
        t.put("start", Long.toString(start));
        t.put("horizon", Long.toString(h));
        t.put("leafCount", tree.count());
        t.put("merkleRoot", AuditMerkle.hex(tree.root()));
        t.put("lastChainedRoot", last.map(Batch::chainedRoot).orElse(AuditMerkle.ZERO));
      }
      c.rollback();
    }
    return s;
  }

  /** The chain's last batch in the current epoch, else in an earlier one. */
  private static Optional<Batch> head(Connection c, String chain, long current)
      throws SQLException {
    Optional<Batch> last = AuditBatchStore.last(c, chain, current);
    return last.isPresent() ? last : AuditBatchStore.lastBefore(c, chain, current);
  }

  /** No batch reaches beyond X0: nothing was batched after step 1 (review A2a M1). */
  private static void requireNothingBeyond(Connection c, ObjectNode s1)
      throws SQLException, Refused {
    try (PreparedStatement s =
        c.prepareStatement("SELECT count(*) FROM audit_batch WHERE to_xid > ?::xid8")) {
      s.setString(1, s1.required("nextXid").asString());
      try (ResultSet rs = s.executeQuery()) {
        rs.next();
        if (rs.getLong(1) > 0) {
          throw new Refused("BATCHED_AFTER_RESTORE", "a batch was cut after step 1");
        }
      }
    }
  }

  // ---------- Step 7: record body and approvals ----------

  private byte[] body(ObjectNode s1, ObjectNode s3, ObjectNode s4, ObjectNode s5, ObjectNode s6) {
    ObjectNode b = JSON.createObjectNode();
    b.put("format", FORMAT);
    b.put("restoreId", restoreId.toString());
    b.put("epoch", s4.required("newEpoch").asLong());
    b.put("previousEpoch", s1.required("currentEpoch").asLong());
    b.put("restorePoint", s1.required("restorePoint").asString());
    b.put("restoreEventTime", s1.required("restoreEventTime").asString());
    b.put("targetCluster", s1.required("targetCluster").asString());
    b.put("nextXid", s1.required("nextXid").asString());
    b.put("tailHorizon", s1.required("tailHorizon").asString());
    b.set("evidence", s1.required("evidence"));
    ObjectNode config = b.putObject("configuration");
    config.put("approverRegistrySha256", s1.required("approverRegistrySha256").asString());
    b.put("fence", s3.required("fence").asString());
    b.put("operator", s1.required("operator").asString());
    b.set("anchoredPending", s1.required("anchoredPending"));
    b.set("superseded", s4.required("superseded"));
    b.set("unboundEpochKeys", s4.required("unboundEpochKeys"));
    b.set("otherBodies", s4.required("otherBodies"));
    // Every chain any step saw: a chain whose tenant is gone keeps its lost batches (review M4).
    TreeSet<String> ids = new TreeSet<>();
    s4.required("lastSurviving").propertyNames().forEach(ids::add);
    s5.propertyNames().forEach(ids::add);
    s6.propertyNames().forEach(ids::add);
    ObjectNode chains = b.putObject("chains");
    for (String id : ids) {
      ObjectNode ch = chains.putObject(id);
      JsonNode surviving = s4.required("lastSurviving").path(id);
      if (surviving.isMissingNode()) {
        ch.putNull("lastSurviving");
      } else {
        ch.set("lastSurviving", surviving);
      }
      JsonNode recovered = s5.path(id);
      ch.set(
          "recovered",
          recovered.isMissingNode() ? JSON.createArrayNode() : recovered.path("recovered"));
      ch.set("lost", recovered.isMissingNode() ? JSON.createArrayNode() : recovered.path("lost"));
      JsonNode tail = s6.path(id);
      if (tail.isMissingNode()) {
        ch.putNull("tail");
      } else {
        ch.set("tail", tail);
      }
    }
    return CanonicalJson.canonicalize(b).getBytes(StandardCharsets.UTF_8);
  }

  private List<String> approvers(UUID restore, String bodySha, String excluded) throws IOException {
    return RestoreRecord.approvers(anchors, registry, restore, bodySha, excluded);
  }

  // ---------- Step 8: declare ----------

  private void declare(long epoch, String bodyKey, String bodySha, ObjectNode s1, ObjectNode s6)
      throws SQLException, Refused {
    try (Connection c = restoreDb.open()) {
      c.setAutoCommit(false);
      try (PreparedStatement exists =
          c.prepareStatement("SELECT count(*) FROM audit_epoch WHERE restore_id = ?")) {
        exists.setObject(1, restoreId);
        try (ResultSet rs = exists.executeQuery()) {
          rs.next();
          if (rs.getLong(1) > 0) {
            c.rollback();
            return;
          }
        }
      }
      // The database must still be what the approvers signed (review A2a M7).
      long previous = s1.required("currentEpoch").asLong();
      if (AuditBatchStore.currentEpoch(c) != previous) {
        throw new Refused("EPOCH_CHANGED", "another epoch was declared since step 1");
      }
      requireNothingBeyond(c, s1);
      for (var entry : s6.properties()) {
        String root =
            head(c, entry.getKey(), previous).map(Batch::chainedRoot).orElse(AuditMerkle.ZERO);
        if (!root.equals(entry.getValue().required("lastChainedRoot").asString())) {
          throw new Refused("DATABASE_CHANGED", "a chain's head differs from the record body");
        }
      }
      try (PreparedStatement s =
          c.prepareStatement("SELECT declare_audit_epoch(?, ?, ?, ?, ?, ?, ?::xid8, ?::xid8, ?)")) {
        s.setLong(1, epoch);
        s.setObject(2, restoreId);
        s.setString(3, bodyKey);
        s.setString(4, bodySha);
        s.setObject(5, utc(s1.required("restorePoint").asString()));
        s.setObject(6, utc(s1.required("restoreEventTime").asString()));
        s.setString(7, s1.required("nextXid").asString());
        s.setString(8, s1.required("tailHorizon").asString());
        s.setString(9, s1.required("targetCluster").asString());
        s.execute();
      } catch (SQLException e) {
        c.rollback();
        if (String.valueOf(e.getMessage()).contains("psc:audit_epoch_")) {
          throw new Refused("DECLARATION_REFUSED", "the database refused the declaration");
        }
        throw e;
      }
      c.commit();
    }
  }

  private static OffsetDateTime utc(String instant) {
    return OffsetDateTime.ofInstant(Instant.parse(instant), ZoneOffset.UTC);
  }

  // ---------- Step objects ----------

  private Optional<ObjectNode> step(int n) throws IOException {
    Optional<byte[]> bytes = anchors.get(stepKey(n));
    if (bytes.isEmpty()) {
      return Optional.empty();
    }
    try {
      return Optional.of((ObjectNode) JSON.readTree(bytes.get()));
    } catch (JacksonException | ClassCastException e) {
      throw new IOException("unreadable restore step " + n, e);
    }
  }

  private void write(int n, ObjectNode content) throws IOException, Refused {
    byte[] bytes = CanonicalJson.canonicalize(content).getBytes(StandardCharsets.UTF_8);
    if (anchors.putIfAbsent(stepKey(n), bytes) == AnchorStore.Put.EXISTS_DIFFERENT) {
      throw new Refused("STEP_CONFLICT", "restore step " + n + " was written differently");
    }
  }

  private String stepKey(int n) {
    return "restores/" + restoreId + "/steps/" + n + ".json";
  }

  private static Chain chainFor(String chainId) {
    return "platform".equals(chainId)
        ? Chain.platform()
        : Chain.tenant(UUID.fromString(chainId.substring("tenant:".length())));
  }

  /** Hex SHA-256 of raw bytes (record bodies are hashed as stored: review A2a L6). */
  public static String sha256Hex(byte[] bytes) {
    return RestoreRecord.sha256Hex(bytes);
  }
}
