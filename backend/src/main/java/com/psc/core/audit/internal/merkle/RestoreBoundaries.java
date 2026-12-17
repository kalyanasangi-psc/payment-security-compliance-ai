package com.psc.core.audit.internal.merkle;

import com.psc.core.audit.internal.merkle.AuditVerifier.Problem;
import com.psc.core.audit.internal.persistence.AuditBatchStore;
import com.psc.core.audit.internal.persistence.AuditBatchStore.Batch;
import com.psc.core.audit.internal.persistence.AuditBatchStore.EpochRow;
import com.psc.core.audit.internal.persistence.AuditBatchStore.RestoreRow;
import com.psc.core.audit.internal.persistence.AuditSources;
import com.psc.core.audit.internal.persistence.AuditSources.Chain;
import com.psc.core.audit.internal.restore.ApproverRegistry;
import com.psc.core.audit.internal.restore.RestoreRecord;
import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The verifier's restore-boundary checks (ADR-0017 amendment 2 points 10, 11, 14 and 15; increment
 * A2b). For every declared epoch the record body must exist, hash to the declared value, follow the
 * format, carry two valid approvals under the recorded registry and agree with the epoch row; its
 * surviving, recovered and lost batches must agree with the database and the anchors and continue
 * the chain; its tail commitment must recompute. Other restore bodies and superseded epochs count
 * only when a valid body lists them and, for epochs, a re-verified approved body backs them.
 * Evidence only the AWS adapters can supply (increment B) is a warning, never a pass (point 18).
 */
final class RestoreBoundaries {

  /** What the valid records account for: lost anchors, other bodies and superseded epochs. */
  record Outcome(Set<String> lostKeys, Set<String> accountedBodies, Set<Long> superseded) {}

  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final Pattern BODY_KEY =
      Pattern.compile("^restores/(" + LocalAnchorStore.UUID_RE + ")/body\\.json$");

  private final Connection c;
  private final AnchorStore anchors;
  private final ApproverRegistry registry;
  private final Map<String, List<Batch>> rows;
  private final List<Problem> problems;
  private final List<Problem> information;
  private final List<Problem> warnings;
  private Map<Long, AuditBatchStore.Epoch> epochs = Map.of();

  RestoreBoundaries(
      Connection c,
      AnchorStore anchors,
      ApproverRegistry registry,
      Map<String, List<Batch>> rows,
      List<Problem> problems,
      List<Problem> information,
      List<Problem> warnings) {
    this.c = c;
    this.anchors = anchors;
    this.registry = registry;
    this.rows = rows;
    this.problems = problems;
    this.information = information;
    this.warnings = warnings;
  }

  Outcome check(Map<Long, AuditBatchStore.Epoch> declared, List<String> bodies)
      throws SQLException, IOException {
    this.epochs = declared;
    Map<Long, EpochRow> epochRows = AuditBatchStore.epochRows(c);
    Map<Long, RestoreRecord> valid = new TreeMap<>();
    for (EpochRow row : epochRows.values()) {
      // R, the CloudTrail evidence, the approvers' kms:Sign events, anchor creation times and the
      // fence need the AWS adapters (increment B); each B check removes its own part of this.
      warnings.add(new Problem("epoch:" + row.epoch(), 0, "UNVERIFIABLE_LOCALLY"));
      record(row, declared.get(row.epoch()), epochRows).ifPresent(r -> valid.put(row.epoch(), r));
    }
    Set<String> lostKeys = new HashSet<>();
    Set<String> listedRecovered = new HashSet<>();
    Set<Long> superseded = new TreeSet<>();
    List<RestoreRow> restoreRows = AuditBatchStore.restoreRows(c);
    for (RestoreRecord r : valid.values()) {
      for (long e : r.superseded()) {
        if (epochRows.containsKey(e)) {
          continue;
        }
        if (supersededBacked(r, e)) {
          superseded.add(e);
        } else {
          // Only an epoch an approved body names counts (amendment 2 point 1, review A2b M1).
          problems.add(new Problem("restore:" + r.restoreId(), e, "RESTORE_RECORD_MISMATCH"));
        }
      }
      for (var entry : r.chains().entrySet()) {
        part(r, entry.getKey(), entry.getValue(), restoreRows, lostKeys, listedRecovered);
      }
      tails(r);
    }
    for (RestoreRow x : restoreRows) {
      if (!listedRecovered.contains(
          recoveredKey(x.chain(), x.epoch(), x.batchNo(), x.restoreId()))) {
        // A recovered row no valid record lists (a restore in progress, or a forged row).
        problems.add(new Problem(x.chain(), x.batchNo(), "RESTORE_RECORD_MISMATCH"));
      }
    }
    Set<String> bound = new HashSet<>();
    declared.values().forEach(e -> bound.add(e.recordBodyKey()));
    Set<String> accounted = new HashSet<>();
    for (String body : bodies) {
      if (bound.contains(body)) {
        continue;
      }
      Optional<byte[]> bytes = anchors.get(body);
      if (bytes.isEmpty()) {
        continue;
      }
      String sha = RestoreRecord.sha256Hex(bytes.get());
      boolean listed =
          valid.values().stream()
              .flatMap(r -> r.otherBodies().stream())
              .anyMatch(o -> o.key().equals(body) && o.sha256().equals(sha));
      if (listed) {
        accounted.add(body);
        information.add(new Problem(restoreOf(body), 0, "RESTORE_RECORD_SUPERSEDED"));
      }
    }
    return new Outcome(Set.copyOf(lostKeys), Set.copyOf(accounted), Set.copyOf(superseded));
  }

  /** "restore:&lt;id&gt;" for a body key, so a finding names the record it concerns (L6). */
  static String restoreOf(String bodyKey) {
    Matcher m = BODY_KEY.matcher(bodyKey);
    return m.matches() ? "restore:" + m.group(1) : "-";
  }

  /** The epoch's record, if it exists, hashes, parses, is approved and matches the epoch row. */
  private Optional<RestoreRecord> record(
      EpochRow row, AuditBatchStore.Epoch epoch, Map<Long, EpochRow> epochRows) throws IOException {
    String where = "epoch:" + row.epoch();
    // The key is derived from the restore id; a row that says otherwise was altered (L1).
    if (!epoch.recordBodyKey().equals("restores/" + row.restoreId() + "/body.json")) {
      problems.add(new Problem(where, 0, "RESTORE_RECORD_MISMATCH"));
      return Optional.empty();
    }
    Optional<byte[]> bytes = anchors.get(epoch.recordBodyKey());
    if (bytes.isEmpty()) {
      problems.add(new Problem(where, 0, "RESTORE_RECORD_MISSING"));
      return Optional.empty();
    }
    String sha = RestoreRecord.sha256Hex(bytes.get());
    RestoreRecord r;
    try {
      if (!sha.equals(epoch.recordBodySha256())) {
        throw new RestoreRecord.Invalid("hash differs from the epoch row");
      }
      r = approved(bytes.get(), sha);
    } catch (RestoreRecord.Invalid e) {
      problems.add(new Problem(where, 0, "RESTORE_RECORD_INVALID"));
      return Optional.empty();
    }
    long previous =
        epochRows.keySet().stream().filter(e -> e < row.epoch()).max(Long::compare).orElse(0L);
    boolean matches =
        r.restoreId().equals(row.restoreId())
            && r.epoch() == row.epoch()
            && r.previousEpoch() == previous
            && r.nextXid() == row.nextXid()
            && r.tailHorizon() == row.tailHorizon()
            && r.targetCluster().equals(row.targetCluster())
            && Long.valueOf(micros(r.restorePoint())).equals(row.restorePointMicros())
            && Long.valueOf(micros(r.restoreEventTime())).equals(row.restoreEventTimeMicros());
    if (!matches) {
      problems.add(new Problem(where, 0, "RESTORE_RECORD_MISMATCH"));
      return Optional.empty();
    }
    return Optional.of(r);
  }

  /**
   * A body that parses, was approved under the registry it records (review A2b M4; increment B
   * checks the registry valid at signing time) and carries two approvals other than its operator.
   */
  private RestoreRecord approved(byte[] body, String sha)
      throws IOException, RestoreRecord.Invalid {
    RestoreRecord r = RestoreRecord.parse(body);
    if (!r.approverRegistrySha256().equals(registry.sha256())) {
      throw new RestoreRecord.Invalid("approved under another approver registry");
    }
    if (RestoreRecord.approvers(anchors, registry, r.restoreId(), sha, r.operator()).size() < 2) {
      throw new RestoreRecord.Invalid("fewer than two valid approvals");
    }
    return r;
  }

  /**
   * A superseded epoch e counts only between the record's previous and new epochs, and only when
   * the record lists an approved body for e that is present with the listed hash and verifies again
   * (review A2b M1).
   */
  private boolean supersededBacked(RestoreRecord r, long e) throws IOException {
    if (e <= r.previousEpoch() || e >= r.epoch()) {
      return false;
    }
    for (RestoreRecord.OtherBody other : r.otherBodies()) {
      if (other.approvedEpoch() == null || other.approvedEpoch() != e) {
        continue;
      }
      Optional<byte[]> bytes = anchors.get(other.key());
      if (bytes.isEmpty() || !RestoreRecord.sha256Hex(bytes.get()).equals(other.sha256())) {
        continue;
      }
      try {
        RestoreRecord x = approved(bytes.get(), other.sha256());
        if (x.epoch() == e && other.key().equals("restores/" + x.restoreId() + "/body.json")) {
          return true;
        }
      } catch (RestoreRecord.Invalid ignored) {
        // Not a valid body: it does not back the epoch.
      }
    }
    return false;
  }

  /**
   * One chain's surviving, recovered and lost batches in the record's previous epoch P: they must
   * follow each other without gaps, the recovered ones must be the database's restore rows (at or
   * below X0, by this restore or a listed attempt) and the lost ones must equal their anchors, have
   * no row and continue the chain.
   */
  private void part(
      RestoreRecord r,
      String chain,
      RestoreRecord.ChainPart part,
      List<RestoreRow> restoreRows,
      Set<String> lostKeys,
      Set<String> listedRecovered)
      throws IOException {
    long p = r.previousEpoch();
    List<Batch> chainRows = rows.getOrDefault(chain, List.of());
    Set<Long> recoveredNos = new HashSet<>();
    restoreRows.stream()
        .filter(x -> x.chain().equals(chain) && x.epoch() == p)
        .forEach(x -> recoveredNos.add(x.batchNo()));
    Optional<Batch> surviving =
        chainRows.stream()
            .filter(b -> b.epoch() == p && !recoveredNos.contains(b.batchNo()))
            .reduce((a, b) -> b);
    RestoreRecord.Surviving listed = part.lastSurviving();
    boolean survivingMatches =
        surviving.isEmpty()
            ? listed == null
            : listed != null
                && listed.batchNo() == surviving.get().batchNo()
                && listed.key().equals(surviving.get().anchorKey())
                && listed.chainedRoot().equals(surviving.get().chainedRoot());
    if (!survivingMatches) {
      problems.add(new Problem(chain, 0, "RESTORE_RECORD_MISMATCH"));
    }
    Set<UUID> attempts = new HashSet<>();
    attempts.add(r.restoreId());
    for (RestoreRecord.OtherBody other : r.otherBodies()) {
      Matcher m = BODY_KEY.matcher(other.key());
      if (m.matches()) {
        attempts.add(UUID.fromString(m.group(1)));
      }
    }
    long next = surviving.map(Batch::batchNo).orElse(0L) + 1;
    for (RestoreRecord.Recovered rec : part.recovered()) {
      Optional<Batch> row =
          chainRows.stream()
              .filter(b -> b.epoch() == p && b.batchNo() == rec.batchNo())
              .findFirst();
      boolean exists =
          restoreRows.stream()
              .anyMatch(x ->
                  x.chain().equals(chain)
                      && x.epoch() == p
                      && x.batchNo() == rec.batchNo()
                      && x.restoreId().equals(rec.restoreId()));
      boolean ok =
          exists
              && rec.batchNo() == next
              && attempts.contains(rec.restoreId())
              && row.isPresent()
              && row.get().toXid() <= r.nextXid();
      if (ok) {
        listedRecovered.add(recoveredKey(chain, p, rec.batchNo(), rec.restoreId()));
        information.add(new Problem(chain, rec.batchNo(), "RECOVERED_IN_RESTORE"));
      } else {
        problems.add(new Problem(chain, rec.batchNo(), "RESTORE_RECORD_MISMATCH"));
      }
      next = rec.batchNo() + 1;
    }
    // What the first lost batch must continue from (review A2b M3).
    long prevTo;
    String prevRoot;
    if (next > 1) {
      final long before = next - 1;
      Optional<Batch> b =
          chainRows.stream().filter(x -> x.epoch() == p && x.batchNo() == before).findFirst();
      prevTo = b.map(Batch::toXid).orElse(-1L);
      prevRoot = b.map(Batch::chainedRoot).orElse("");
    } else if (p == 0) {
      prevTo = 0;
      prevRoot = AuditMerkle.ZERO;
    } else {
      Optional<Batch> earlier = chainRows.stream().filter(x -> x.epoch() < p).reduce((a, b) -> b);
      AuditBatchStore.Epoch declared = epochs.get(p);
      prevTo = earlier.map(Batch::toXid).orElse(0L);
      prevRoot =
          declared == null
              ? ""
              : AuditMerkle.epochLink(
                  earlier.map(Batch::chainedRoot).orElse(AuditMerkle.ZERO),
                  chain,
                  p,
                  declared.recordBodySha256());
    }
    for (RestoreRecord.Lost lost : part.lost()) {
      String code = lostCode(r, chain, p, next, lost, chainRows, prevTo, prevRoot);
      if (code == null) {
        lostKeys.add(lost.key());
        information.add(new Problem(chain, next, "LOST_IN_RESTORE"));
      } else {
        problems.add(new Problem(chain, next, code));
      }
      prevTo = lost.toXid();
      prevRoot = lost.chainedRoot();
      next++;
    }
  }

  /** Null when the listed lost batch is consistent; otherwise the mismatch code. */
  private String lostCode(
      RestoreRecord r,
      String chain,
      long p,
      long batchNo,
      RestoreRecord.Lost lost,
      List<Batch> chainRows,
      long prevTo,
      String prevRoot)
      throws IOException {
    String key;
    try {
      key = AnchorStore.key(chain, p, batchNo);
    } catch (IllegalArgumentException e) {
      return "RESTORE_RECORD_MISMATCH";
    }
    if (!key.equals(lost.key())
        || chainRows.stream().anyMatch(b -> b.epoch() == p && b.batchNo() == batchNo)) {
      return "RESTORE_RECORD_MISMATCH";
    }
    Optional<byte[]> stored = anchors.get(key);
    if (stored.isEmpty()) {
      return "RESTORE_RECORD_MISMATCH";
    }
    JsonNode doc;
    try {
      doc = JSON.readTree(stored.get());
    } catch (JacksonException e) {
      return "RESTORE_RECORD_MISMATCH";
    }
    if (doc == null || !doc.isObject()) {
      return "RESTORE_RECORD_MISMATCH";
    }
    String cutAt = doc.path("cutAt").isString() ? doc.path("cutAt").asString() : null;
    boolean same =
        doc.path("chainedRoot").asString("").equals(lost.chainedRoot())
            && doc.path("fromXid").asString("").equals(Long.toString(lost.fromXid()))
            && doc.path("toXid").asString("").equals(Long.toString(lost.toXid()))
            && (lost.cutAtMicros() == null
                ? cutAt == null
                : Long.toString(lost.cutAtMicros()).equals(cutAt));
    if (!same || (p > 0) != (lost.cutAtMicros() != null)) {
      return "RESTORE_RECORD_MISMATCH";
    }
    if (!RestoreRecord.continues(doc, chain, p, batchNo, prevTo, prevRoot)) {
      return "LOST_BATCH_MISMATCH";
    }
    // Epoch 0 anchors carry no cut time: their creation time (B) is covered by the warning.
    if (p > 0 && lost.cutAtMicros() <= micros(r.restorePoint())) {
      return "LOST_BATCH_MISMATCH";
    }
    return null;
  }

  /**
   * The tail commitment of every chain: exactly the rows in {@code [start, H)}, where start is the
   * end of the chain's last batch in an epoch up to P (recovered rows included).
   */
  private void tails(RestoreRecord r) throws SQLException {
    long p = r.previousEpoch();
    long h = r.tailHorizon();
    Set<String> chains = new TreeSet<>(rows.keySet());
    r.chains().forEach((chain, part) -> chains.add(chain));
    for (String chainId : chains) {
      Optional<Batch> head =
          rows.getOrDefault(chainId, List.of()).stream()
              .filter(b -> b.epoch() <= p)
              .reduce((a, b) -> b);
      long start = head.map(Batch::toXid).orElse(0L);
      String root = head.map(Batch::chainedRoot).orElse(AuditMerkle.ZERO);
      AuditMerkle.Builder tree = new AuditMerkle.Builder();
      if (start < h) {
        AuditSources.leaves(c, chain(chainId), start, h, tree::add);
      }
      RestoreRecord.ChainPart part = r.chains().get(chainId);
      RestoreRecord.Tail tail = part == null ? null : part.tail();
      boolean ok =
          tail == null
              ? tree.count() == 0 && start <= h
              : tail.start() == start
                  && tail.horizon() == h
                  && tail.leafCount() == tree.count()
                  && tail.merkleRoot().equals(AuditMerkle.hex(tree.root()))
                  && tail.lastChainedRoot().equals(root);
      if (!ok) {
        problems.add(new Problem(chainId, 0, "TAIL_MISMATCH"));
      }
    }
  }

  private static String recoveredKey(String chain, long epoch, long batchNo, UUID restoreId) {
    return chain + "|" + epoch + "|" + batchNo + "|" + restoreId;
  }

  private static long micros(Instant t) {
    return Math.addExact(Math.multiplyExact(t.getEpochSecond(), 1_000_000L), t.getNano() / 1000);
  }

  private static Chain chain(String chainId) {
    return "platform".equals(chainId)
        ? Chain.platform()
        : Chain.tenant(UUID.fromString(chainId.substring("tenant:".length())));
  }
}
