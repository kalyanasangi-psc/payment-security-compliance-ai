package com.psc.core.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.psc.core.audit.internal.merkle.AnchorStore;
import com.psc.core.audit.internal.merkle.AuditBatcher;
import com.psc.core.audit.internal.merkle.AuditMerkle;
import com.psc.core.audit.internal.merkle.AuditVerifier;
import com.psc.core.audit.internal.merkle.LocalAnchorStore;
import com.psc.core.audit.internal.restore.ApproverRegistry;
import com.psc.core.audit.internal.restore.AuditRestore;
import com.psc.core.audit.internal.restore.Fence;
import com.psc.core.audit.internal.restore.LocalRestoreEvidence;
import com.psc.core.support.Containers;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.io.TempDir;

/**
 * The audit restore procedure (ADR-0017 amendment 2, increment A2a) on a simulated lossy restore: a
 * source database batches and anchors, a copy is taken at the restore point ({@code CREATE DATABASE
 * ... TEMPLATE}), the source keeps batching (those anchors outlive the copy), and the procedure
 * runs on the copy. Both databases share one PostgreSQL cluster and so one transaction-id space; a
 * real restore is a different cluster (the {@code to_xid > X0} rule is therefore not exercised
 * here).
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class AuditRestoreIntegrationTest {

  private static final String SRC = "psc_restore_src";
  private static final String COPY = "psc_restore_copy";
  private static final String SECOND = "psc_restore_second";
  private static final String TARGET = "test-restored";
  private static final UUID RESTORE = UUID.fromString("0a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d");
  private static final UUID ABANDONED = UUID.fromString("1b2c3d4e-5f60-4a7b-9c8d-0e1f2a3b4c5d");

  @TempDir static Path anchorDir;
  @TempDir static Path files;

  private static LocalAnchorStore anchors;
  private static UUID tenant;
  private static String chain;
  private static Instant restorePoint;
  private static KeyPair alice;
  private static KeyPair bob;
  private static KeyPair operatorKey;
  private static KeyPair stranger;
  private static Path registry;
  private static Path evidence;

  @BeforeAll
  static void lossyRestore() throws Exception {
    anchors = new LocalAnchorStore(anchorDir);
    database(SRC);
    tenant = UUID.randomUUID();
    chain = "tenant:" + tenant;
    exec(
        SRC, "INSERT INTO psc.tenant (id, name, geography) VALUES ('" + tenant + "', 'r', 'test')");
    event(SRC, "e1");
    batcher(SRC).runOnce();
    event(SRC, "e2");
    // The restore point: the copy has e2 but no batch for it.
    restorePoint = Instant.now();
    copy(SRC, COPY, TARGET);
    // The lost timeline: batch 2 covers e2 (in the copy: recoverable); batch 3 covers an aborted
    // transaction and e3 (not in the copy: lost).
    batcher(SRC).runOnce();
    try (Connection c = superuser(SRC)) {
      c.setAutoCommit(false);
      try (Statement s = c.createStatement()) {
        s.execute(
            "INSERT INTO psc.audit_event (tenant_id, action, outcome) VALUES ('"
                + tenant
                + "', 'aborted', 'success')");
      }
      c.rollback();
    }
    event(SRC, "e3");
    batcher(SRC).runOnce();
    assertThat(batches(SRC, chain)).isEqualTo(3);
    assertThat(batches(COPY, chain)).isEqualTo(1);

    alice = keys();
    bob = keys();
    operatorKey = keys();
    stranger = keys();
    registry = files.resolve("registry.json");
    Files.writeString(
        registry,
        "{\"approvers\":["
            + entry("security-lead", alice)
            + ","
            + entry("sre-lead", bob)
            + ","
            + entry("operator-1", operatorKey)
            + "]}");
    evidence = evidence(restorePoint, Instant.now(), TARGET);
  }

  // ---------- Helpers ----------

  private static void database(String db) throws SQLException {
    try (Connection c = superuser("psc");
        Statement s = c.createStatement()) {
      s.execute("DROP DATABASE IF EXISTS " + SECOND);
      s.execute("DROP DATABASE IF EXISTS " + COPY);
      s.execute("DROP DATABASE IF EXISTS " + db);
      s.execute("CREATE DATABASE " + db + " OWNER psc_owner");
    }
    try (Connection c = superuser(db);
        Statement s = c.createStatement()) {
      s.execute("REVOKE ALL ON SCHEMA public FROM PUBLIC");
      s.execute("CREATE SCHEMA psc AUTHORIZATION psc_owner");
      s.execute(
          "GRANT USAGE ON SCHEMA psc TO psc_app, psc_pack_admin, psc_audit, psc_audit_verifier,"
              + " psc_audit_restore, psc_admin");
    }
    Flyway.configure()
        .dataSource(url(db), "psc_owner", "psc_owner_local_only")
        .schemas("psc")
        .defaultSchema("psc")
        .createSchemas(false)
        .locations("classpath:db/migration")
        .load()
        .migrate();
  }

  /** A restore of {@code from} as it is now: a template copy with its own cluster identity. */
  private static void copy(String from, String to, String cluster) throws SQLException {
    try (Connection c = superuser("psc");
        Statement s = c.createStatement()) {
      s.execute("DROP DATABASE IF EXISTS " + to);
      s.execute("CREATE DATABASE " + to + " TEMPLATE " + from + " OWNER psc_owner");
      s.execute("ALTER DATABASE " + to + " SET psc.cluster_id = '" + cluster + "'");
    }
  }

  private static String url(String db) {
    return Containers.jdbcUrl().replaceAll("/psc$", "/" + db);
  }

  private static Connection superuser(String db) throws SQLException {
    return DriverManager.getConnection(
        url(db), Containers.POSTGRES.getUsername(), Containers.POSTGRES.getPassword());
  }

  private static Connection as(String db, String role) throws SQLException {
    return DriverManager.getConnection(url(db), role, role + "_local_only");
  }

  private static void exec(String db, String sql) throws SQLException {
    try (Connection c = superuser(db);
        Statement s = c.createStatement()) {
      s.execute(sql);
    }
  }

  private static void event(String db, String action) throws SQLException {
    exec(
        db,
        "INSERT INTO psc.audit_event (tenant_id, action, outcome) VALUES ('"
            + tenant
            + "', '"
            + action
            + "', 'success')");
  }

  private static long batches(String db, String chainId) throws SQLException {
    try (Connection c = superuser(db);
        PreparedStatement s =
            c.prepareStatement("SELECT count(*) FROM psc.audit_batch WHERE chain = ?")) {
      s.setString(1, chainId);
      try (ResultSet rs = s.executeQuery()) {
        rs.next();
        return rs.getLong(1);
      }
    }
  }

  private static AuditBatcher batcher(String db) {
    return new AuditBatcher(() -> as(db, "psc_audit"), anchors, 100_000);
  }

  private static KeyPair keys() throws Exception {
    return KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
  }

  private static String entry(String id, KeyPair keys) {
    return "{\"id\":\""
        + id
        + "\",\"publicKey\":\""
        + Base64.getEncoder().encodeToString(keys.getPublic().getEncoded())
        + "\"}";
  }

  private static Path evidence(Instant point, Instant event, String target) throws Exception {
    Path file = files.resolve(UUID.randomUUID() + ".json");
    Files.writeString(
        file,
        "{\"restorePoint\":\""
            + point
            + "\",\"restoreEventTime\":\""
            + event
            + "\",\"targetCluster\":\""
            + target
            + "\",\"reference\":\"simulated\",\"incident\":\"INC-0001\","
            + "\"summary\":\"synthetic lossy restore\"}");
    return file;
  }

  private static AuditRestore restore(String db, UUID id, Path evidenceFile, AnchorStore store)
      throws Exception {
    return new AuditRestore(
        () -> as(db, "psc_audit_restore"),
        new AuditBatcher(() -> as(db, "psc_audit"), store, 100_000),
        store,
        new LocalRestoreEvidence(evidenceFile),
        Fence.local(),
        ApproverRegistry.load(registry),
        "operator-1",
        id);
  }

  private static AuditRestore restore(UUID id, Path evidenceFile) throws Exception {
    return restore(COPY, id, evidenceFile, anchors);
  }

  /** Runs, retrying while another session in the shared test cluster holds an xid. */
  private static AuditRestore.Result run(AuditRestore restore) throws Exception {
    for (int i = 0; ; i++) {
      try {
        return restore.run();
      } catch (AuditRestore.Refused e) {
        if (!"XID_HELD".equals(e.code()) || i >= 50) {
          throw e;
        }
        Thread.sleep(200);
      }
    }
  }

  private static String refusal(ThrowingRunnable action) {
    Throwable t = catchThrowable(action::run);
    assertThat(t).isInstanceOf(AuditRestore.Refused.class);
    return ((AuditRestore.Refused) t).code();
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static void sign(UUID restore, String approver, KeyPair keys, byte[] message)
      throws Exception {
    Signature signer = Signature.getInstance("Ed25519");
    signer.initSign(keys.getPrivate());
    signer.update(message);
    byte[] sig = signer.sign();
    anchors.putIfAbsent(
        "restores/"
            + restore
            + "/approvals/"
            + approver
            + "/"
            + AuditRestore.sha256Hex(sig)
            + ".sig",
        sig);
  }

  private static void approve(UUID restore, String approver, KeyPair keys, String bodySha)
      throws Exception {
    sign(restore, approver, keys, ApproverRegistry.approvalMessage(restore, bodySha));
  }

  private static String body(UUID restore) throws IOException {
    return new String(
        anchors.get("restores/" + restore + "/body.json").orElseThrow(), StandardCharsets.UTF_8);
  }

  private static AuditVerifier.Report verify(String db, AnchorStore store) throws Exception {
    return new AuditVerifier(
            () -> as(db, "psc_audit_verifier"),
            store,
            Duration.ofHours(1),
            Duration.ZERO,
            Optional.of(ApproverRegistry.load(registry)))
        .verify();
  }

  private static List<String> codes(AuditVerifier.Report report) {
    return report.problems().stream().map(AuditVerifier.Problem::code).toList();
  }

  /** The anchor store as an attacker left it: objects replaced, hidden or added. */
  private static final class Tampered implements AnchorStore {
    private final java.util.Map<String, byte[]> replaced = new java.util.HashMap<>();
    private final java.util.Set<String> hidden = new java.util.HashSet<>();

    Tampered replace(String key, byte[] content) {
      replaced.put(key, content);
      return this;
    }

    Tampered hide(java.util.function.Predicate<String> keys) throws IOException {
      anchors.keys().stream().filter(keys).forEach(hidden::add);
      return this;
    }

    @Override
    public Put putIfAbsent(String key, byte[] content) {
      throw new UnsupportedOperationException("read only");
    }

    @Override
    public Optional<byte[]> get(String key) throws IOException {
      if (hidden.contains(key)) {
        return Optional.empty();
      }
      return replaced.containsKey(key) ? Optional.of(replaced.get(key)) : anchors.get(key);
    }

    @Override
    public List<String> keys() throws IOException {
      java.util.TreeSet<String> keys = new java.util.TreeSet<>(anchors.keys());
      keys.addAll(replaced.keySet());
      keys.removeAll(hidden);
      return List.copyOf(keys);
    }
  }

  /** Fails the first write of step 5: a crash after recovery committed, before the step object. */
  private static final class CrashingStore implements AnchorStore {
    private final AtomicBoolean crashed = new AtomicBoolean();

    @Override
    public Put putIfAbsent(String key, byte[] content) throws IOException {
      if (key.endsWith("/steps/5.json") && crashed.compareAndSet(false, true)) {
        throw new IOException("simulated crash");
      }
      return anchors.putIfAbsent(key, content);
    }

    @Override
    public Optional<byte[]> get(String key) throws IOException {
      return anchors.get(key);
    }

    @Override
    public List<String> keys() throws IOException {
      return anchors.keys();
    }
  }

  private static void assertSqlFails(Statement s, String sql, String expected) {
    Throwable t = catchThrowable(() -> s.execute(sql));
    assertThat(t).as(sql).isInstanceOf(SQLException.class);
    SQLException e = (SQLException) t;
    if (expected.startsWith("psc:")) {
      assertThat(e.getMessage()).as(sql).contains(expected);
    } else {
      assertThat(e.getSQLState()).as(sql).isEqualTo(expected);
    }
  }

  // ---------- Tests ----------

  @Test
  @Order(1)
  void refusalsComeBeforeAnyStateIsWritten() throws Exception {
    UUID other = UUID.randomUUID();
    assertThat(refusal(() -> run(restore(other, evidence(restorePoint, Instant.now(), "other")))))
        .as("target cluster")
        .isEqualTo("NOT_TARGET_CLUSTER");
    assertThat(
            refusal(() ->
                run(
                    restore(
                        other, evidence(Instant.now().plusSeconds(60), Instant.now(), TARGET)))))
        .as("restore point after the event")
        .isEqualTo("RESTORE_POINT_AFTER_EVENT");
    // A transaction holding an xid anywhere in the cluster keeps X0 and H apart.
    try (Connection holder = superuser(COPY)) {
      holder.setAutoCommit(false);
      try (Statement s = holder.createStatement()) {
        s.execute("SELECT pg_current_xact_id()");
        assertThat(refusal(() -> restore(other, evidence).run()))
            .as("xid held")
            .isEqualTo("XID_HELD");
      } finally {
        holder.rollback();
      }
    }
    // The batcher's lock held elsewhere: the procedure never runs beside the batcher.
    try (Connection batcherSession = as(COPY, "psc_audit");
        Statement s = batcherSession.createStatement()) {
      s.execute("SELECT pg_advisory_lock(hashtextextended('psc-audit-batcher', 0))");
      assertThat(refusal(() -> restore(other, evidence).run()))
          .as("batcher running")
          .isEqualTo("BATCHER_RUNNING");
    }
    assertThat(anchors.keys()).noneMatch(k -> k.startsWith("restores/" + other));
  }

  @Test
  @Order(2)
  void aCrashInsideRecoveryResumesAndAnAbandonedAttemptKeepsItsRows() throws Exception {
    AnchorStore crashing = new CrashingStore();
    assertThat(catchThrowable(() -> run(restore(COPY, ABANDONED, evidence, crashing))))
        .isInstanceOf(IOException.class);
    // Batch 2 was recovered and committed before the crash; the rerun counts it (review A2a H3).
    AuditRestore.Result resumed = run(restore(COPY, ABANDONED, evidence, crashing));
    assertThat(resumed.outcome()).isEqualTo(AuditRestore.Outcome.WAITING_FOR_APPROVALS);
    String body = body(ABANDONED);
    assertThat(body)
        .contains("{\"batchNo\":2,\"restoreId\":\"" + ABANDONED + "\"}")
        .contains(AnchorStore.key(chain, 3))
        .contains("\"cutCheck\":\"unverifiable-locally\"")
        .contains("\"verified\":false")
        .contains("not fenced")
        .contains("INC-0001");
    // A resume by another operator is refused (review A2a L2).
    AuditRestore other =
        new AuditRestore(
            () -> as(COPY, "psc_audit_restore"),
            batcher(COPY),
            anchors,
            new LocalRestoreEvidence(evidence),
            Fence.local(),
            ApproverRegistry.load(registry),
            "operator-2",
            ABANDONED);
    assertThat(refusal(other::run)).isEqualTo("OPERATOR_CHANGED");
  }

  @Test
  @Order(3)
  void theProcedureWaitsForTwoDistinctApprovers() throws Exception {
    AuditRestore.Result first = run(restore(RESTORE, evidence));
    assertThat(first.outcome()).isEqualTo(AuditRestore.Outcome.WAITING_FOR_APPROVALS);
    assertThat(first.epoch()).isEqualTo(1);
    String body = body(RESTORE);
    // The abandoned attempt is listed with its hash, and its recovered row is reported.
    assertThat(body)
        .contains("\"key\":\"restores/" + ABANDONED + "/body.json\"")
        .contains(
            AuditRestore.sha256Hex(
                anchors.get("restores/" + ABANDONED + "/body.json").orElseThrow()))
        .contains("{\"batchNo\":2,\"restoreId\":\"" + ABANDONED + "\"}");
    String sha = first.recordBodySha256();
    approve(RESTORE, "security-lead", alice, sha);
    approve(RESTORE, "operator-1", operatorKey, sha); // the operator never counts
    approve(RESTORE, "unknown", stranger, sha); // not in the registry
    approve(RESTORE, "sre-lead", alice, sha); // the wrong key for this approver
    // A signature over the bare hash (no purpose or restore id) never counts (review A2a M6).
    sign(RESTORE, "sre-lead", bob, sha.getBytes(StandardCharsets.US_ASCII));
    AuditRestore.Result waiting = run(restore(RESTORE, evidence));
    assertThat(waiting.outcome()).isEqualTo(AuditRestore.Outcome.WAITING_FOR_APPROVALS);
    assertThat(waiting.recordBodySha256()).isEqualTo(sha);
  }

  @Test
  @Order(4)
  void twoApproversDeclareTheEpochAndTheBatcherContinues() throws Exception {
    String sha = run(restore(RESTORE, evidence)).recordBodySha256();
    // A bad signature does not block its approver: the good one sits beside it (review A2a L3).
    approve(RESTORE, "sre-lead", bob, sha);
    AuditRestore.Result declared = run(restore(RESTORE, evidence));
    assertThat(declared.outcome()).isEqualTo(AuditRestore.Outcome.DECLARED);
    try (Connection c = superuser(COPY);
        Statement s = c.createStatement();
        ResultSet rs =
            s.executeQuery(
                "SELECT (SELECT count(*) FROM psc.audit_epoch WHERE epoch = 1),"
                    + " (SELECT count(*) FROM psc.platform_audit_event"
                    + " WHERE action = 'declareAuditEpoch')")) {
      rs.next();
      assertThat(rs.getLong(1)).isEqualTo(1);
      assertThat(rs.getLong(2)).isEqualTo(1);
    }
    // Resuming a declared restore is a no-op.
    assertThat(run(restore(RESTORE, evidence)).outcome()).isEqualTo(AuditRestore.Outcome.DECLARED);

    // The restored database batches epoch 1 from the epoch link over recovered batch 2; the
    // abandoned attempt's body is accounted for by the declared body (review A2a H2).
    event(COPY, "after-restore");
    AuditBatcher.Result run = batcher(COPY).runOnce();
    assertThat(run.stopped()).isFalse();
    assertThat(run.created()).isNotEmpty();
    String batch2Root;
    long batch2To;
    try (Connection c = superuser(COPY);
        PreparedStatement s =
            c.prepareStatement(
                "SELECT chained_root, to_xid::text FROM psc.audit_batch"
                    + " WHERE chain = ? AND epoch = 0 AND batch_no = 2")) {
      s.setString(1, chain);
      try (ResultSet rs = s.executeQuery()) {
        rs.next();
        batch2Root = rs.getString(1);
        batch2To = Long.parseLong(rs.getString(2));
      }
    }
    try (Connection c = superuser(COPY);
        PreparedStatement s =
            c.prepareStatement(
                "SELECT from_xid::text, prev_chained_root FROM psc.audit_batch"
                    + " WHERE chain = ? AND epoch = 1 AND batch_no = 1")) {
      s.setString(1, chain);
      try (ResultSet rs = s.executeQuery()) {
        assertThat(rs.next()).isTrue();
        assertThat(Long.parseLong(rs.getString(1))).isEqualTo(batch2To);
        assertThat(rs.getString(2))
            .isEqualTo(AuditMerkle.epochLink(batch2Root, chain, 1, declared.recordBodySha256()));
      }
    }
    AuditVerifier.Report report = verify(COPY, anchors);
    // A2b: the boundary verifies. The lost batch, the recovered batch and the abandoned attempt
    // are information; only the evidence B supplies stays a warning, so the status is
    // "unverified" (exit 3), never a pass.
    assertThat(report.problems()).isEmpty();
    assertThat(report.information())
        .extracting(AuditVerifier.Problem::code)
        .contains("LOST_IN_RESTORE", "RECOVERED_IN_RESTORE", "RESTORE_RECORD_SUPERSEDED");
    assertThat(report.information())
        .filteredOn(p -> p.code().equals("LOST_IN_RESTORE"))
        .extracting(AuditVerifier.Problem::chain, AuditVerifier.Problem::batchNo)
        .containsExactly(org.assertj.core.groups.Tuple.tuple(chain, 3L));
    assertThat(report.warnings())
        .extracting(AuditVerifier.Problem::code)
        .containsOnly("UNVERIFIABLE_LOCALLY");
    assertThat(com.psc.core.audit.internal.merkle.AuditVerifierMain.exitCode(report)).isEqualTo(3);
    // The old timeline sees a restore record it does not know and stops.
    assertThat(batcher(SRC).runOnce().stopped()).isTrue();
  }

  /** The database as an attacker left it: a scratch copy of the restored database, altered. */
  private static List<String> tamperedDatabase(String... statements) throws Exception {
    String scratch = "psc_restore_tamper";
    copy(COPY, scratch, "test-tamper");
    try (Connection c = superuser(scratch);
        Statement s = c.createStatement()) {
      s.execute("ALTER TABLE psc.audit_batch DISABLE TRIGGER USER");
      s.execute("ALTER TABLE psc.audit_event DISABLE TRIGGER USER");
      s.execute("ALTER TABLE psc.audit_epoch DISABLE TRIGGER USER");
      for (String sql : statements) {
        s.execute(sql);
      }
    }
    try {
      return codes(verify(scratch, anchors));
    } finally {
      exec("psc", "DROP DATABASE IF EXISTS " + scratch);
    }
  }

  @Test
  @Order(5)
  void everyTamperedBoundaryIsAMismatch() throws Exception {
    String bodyKey = "restores/" + RESTORE + "/body.json";
    byte[] body = anchors.get(bodyKey).orElseThrow();
    String abandonedKey = "restores/" + ABANDONED + "/body.json";
    String lostKey = AnchorStore.key(chain, 3);
    // The record body changed: a mismatch, and its lost batch is no longer information.
    byte[] edited =
        new String(body, StandardCharsets.UTF_8)
            .replace("INC-0001", "INC-0002")
            .getBytes(StandardCharsets.UTF_8);
    AuditVerifier.Report editedReport = verify(COPY, new Tampered().replace(bodyKey, edited));
    assertThat(codes(editedReport))
        .contains("RESTORE_RECORD_INVALID", "BATCH_ROW_MISSING", "RESTORE_RECORD_UNBOUND");
    assertThat(editedReport.information())
        .extracting(AuditVerifier.Problem::code)
        .doesNotContain("LOST_IN_RESTORE", "RECOVERED_IN_RESTORE", "RESTORE_RECORD_SUPERSEDED");
    // Missing, or without its approvals.
    assertThat(codes(verify(COPY, new Tampered().hide(k -> k.equals(bodyKey)))))
        .contains("RESTORE_RECORD_MISSING");
    assertThat(
            codes(
                verify(
                    COPY,
                    new Tampered().hide(k -> k.startsWith("restores/" + RESTORE + "/approvals/")))))
        .contains("RESTORE_RECORD_INVALID");
    // Another body planted, or the abandoned one replaced.
    assertThat(
            codes(
                verify(
                    COPY,
                    new Tampered().replace("restores/" + UUID.randomUUID() + "/body.json", body))))
        .containsExactly("RESTORE_RECORD_UNBOUND");
    assertThat(
            codes(
                verify(
                    COPY,
                    new Tampered().replace(abandonedKey, "{}".getBytes(StandardCharsets.UTF_8)))))
        .containsExactly("RESTORE_RECORD_UNBOUND");
    // An anchor planted in an epoch no record explains.
    assertThat(
            codes(
                verify(
                    COPY,
                    new Tampered()
                        .replace(
                            AnchorStore.key(chain, 7, 1), "{}".getBytes(StandardCharsets.UTF_8)))))
        .containsExactly("BATCH_IN_UNKNOWN_EPOCH");
    // A lost anchor that differs from the record, or that does not continue the chain.
    String lostDoc = new String(anchors.get(lostKey).orElseThrow(), StandardCharsets.UTF_8);
    String otherRoot =
        lostDoc.replaceFirst(
            "\"chainedRoot\":\"[0-9a-f]{64}\"", "\"chainedRoot\":\"" + "f".repeat(64) + "\"");
    assertThat(
            codes(
                verify(
                    COPY,
                    new Tampered().replace(lostKey, otherRoot.getBytes(StandardCharsets.UTF_8)))))
        .contains("RESTORE_RECORD_MISMATCH", "BATCH_ROW_MISSING");
    String otherPrev =
        lostDoc.replaceFirst(
            "\"prevChainedRoot\":\"[0-9a-f]{64}\"",
            "\"prevChainedRoot\":\"" + "e".repeat(64) + "\"");
    assertThat(
            codes(
                verify(
                    COPY,
                    new Tampered().replace(lostKey, otherPrev.getBytes(StandardCharsets.UTF_8)))))
        .contains("LOST_BATCH_MISMATCH", "BATCH_ROW_MISSING");

    // The database tampered with, one change per scratch copy.
    assertThat(
            tamperedDatabase(
                "UPDATE psc.audit_batch SET restore_id = gen_random_uuid()"
                    + " WHERE restore_id IS NOT NULL"))
        .as("a recovered row's restore id")
        .contains("RESTORE_RECORD_MISMATCH");
    assertThat(tamperedDatabase("DELETE FROM psc.audit_batch WHERE restore_id IS NOT NULL"))
        .as("a recovered row deleted")
        .contains("RESTORE_RECORD_MISMATCH");
    assertThat(
            tamperedDatabase(
                "INSERT INTO psc.audit_event (tenant_id, action, outcome, txid) VALUES ('"
                    + tenant
                    + "', 'slipped-in', 'success', ((SELECT tail_horizon FROM psc.audit_epoch"
                    + " WHERE epoch = 1)::text::bigint - 1)::text::xid8)"))
        .as("a row slipped into the tail")
        .contains("TAIL_MISMATCH");
    assertThat(
            tamperedDatabase(
                "UPDATE psc.audit_epoch SET restore_point = restore_point - interval '1 second'"))
        .as("the epoch row's restore point")
        .contains("RESTORE_RECORD_MISMATCH");
    assertThat(tamperedDatabase("DELETE FROM psc.audit_epoch"))
        .as("the epoch row deleted")
        .contains("RESTORE_RECORD_UNBOUND", "BATCH_IN_UNKNOWN_EPOCH");
  }

  @Test
  @Order(6)
  void theVerifierCommandFailsClosedWithoutAValidRegistry() throws Exception {
    java.util.Map<String, String> env = new java.util.HashMap<>();
    env.put("PSC_DB_URL", url(COPY));
    env.put("PSC_DB_AUDIT_VERIFIER_PASSWORD", "psc_audit_verifier_local_only");
    env.put("PSC_AUDIT_ANCHOR_DIR", anchorDir.toString());
    env.put("PSC_AUDIT_CONFIRM_DELAY", "PT0S");
    java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
    java.io.PrintStream print = new java.io.PrintStream(out, true, StandardCharsets.UTF_8);
    // No registry: a database with a declared epoch is not verified at all.
    assertThat(com.psc.core.audit.internal.merkle.AuditVerifierMain.run(env, print)).isEqualTo(2);
    assertThat(out.toString(StandardCharsets.UTF_8)).contains("\"status\":\"error\"");
    // A registry inside the anchor store, or an unreadable one.
    Path inside = anchorDir.resolve("registry.json");
    Files.copy(registry, inside);
    env.put("PSC_AUDIT_APPROVER_REGISTRY", inside.toString());
    assertThat(com.psc.core.audit.internal.merkle.AuditVerifierMain.run(env, print)).isEqualTo(2);
    Files.delete(inside);
    Path broken = files.resolve("broken-registry.json");
    Files.writeString(broken, "{\"approvers\":[{\"id\":\"x\"}]}");
    env.put("PSC_AUDIT_APPROVER_REGISTRY", broken.toString());
    assertThat(com.psc.core.audit.internal.merkle.AuditVerifierMain.run(env, print)).isEqualTo(2);
    // The right registry: unverified, never a pass.
    env.put("PSC_AUDIT_APPROVER_REGISTRY", registry.toString());
    out.reset();
    assertThat(com.psc.core.audit.internal.merkle.AuditVerifierMain.run(env, print)).isEqualTo(3);
    assertThat(out.toString(StandardCharsets.UTF_8))
        .contains("\"status\":\"unverified\"")
        .contains("LOST_IN_RESTORE");
  }

  @Test
  @Order(7)
  void theRolesCannotBypassTheProcedure() throws Exception {
    String insert =
        "INSERT INTO audit_batch (chain, epoch, batch_no, from_xid, to_xid, leaf_count,"
            + " merkle_root, prev_chained_root, chained_root, algorithm, anchor_key, cut_at,"
            + " restore_id) VALUES ('platform', %d, 999, '1', '2', 1, repeat('a', 64),"
            + " repeat('a', 64), repeat('a', 64), 'psc-audit-v1', '%s', now(), %s)";
    String declare =
        "SELECT psc.declare_audit_epoch(%d, gen_random_uuid(), 'k', repeat('e', 64), now(),"
            + " now(), %s, %s, 'c')";
    String horizon = "pg_snapshot_xmin(pg_current_snapshot())";
    String ahead = "(pg_snapshot_xmin(pg_current_snapshot())::text::bigint + 1000)::text::xid8";
    try (Connection c = as(COPY, "psc_audit_restore");
        Statement s = c.createStatement()) {
      // Recovery only in the current epoch, under an undeclared id, contiguous with the head
      // (review A2a H1).
      assertSqlFails(
          s,
          String.format(
              insert, 0, AnchorStore.key("platform", 0, 999), "'" + UUID.randomUUID() + "'"),
          "psc:audit_restore_epoch_not_current");
      assertSqlFails(
          s,
          String.format(insert, 1, AnchorStore.key("platform", 1, 999), "'" + RESTORE + "'"),
          "psc:audit_restore_already_declared");
      assertSqlFails(
          s,
          String.format(
              insert, 1, AnchorStore.key("platform", 1, 999), "'" + UUID.randomUUID() + "'"),
          "psc:audit_restore_not_contiguous");
      assertSqlFails(
          s,
          String.format(insert, 1, AnchorStore.key("platform", 1, 999), "NULL"),
          "psc:audit_restore_id_required");
      assertSqlFails(
          s,
          "INSERT INTO audit_epoch (epoch, restore_id, record_body_key,"
              + " record_body_sha256, restore_point, restore_event_time,"
              + " next_xid_at_restore, tail_horizon, target_cluster) VALUES (2,"
              + " gen_random_uuid(), 'k', repeat('e', 64), now(), now(), '1', '1', 'c')",
          "42501");
      for (String action : List.of("anchorAuditBatch", "declareAuditEpoch", "other")) {
        assertSqlFails(
            s,
            "INSERT INTO platform_audit_event (action, outcome) VALUES ('"
                + action
                + "', 'success')",
            "42501");
      }
      // Declaration is bounded and checked even for the restore role (review A2a M7); under the
      // definer the V18 ordering check now sees the existing epochs.
      assertSqlFails(
          s, String.format(declare, 200, horizon, horizon), "psc:audit_epoch_jump_too_large");
      assertSqlFails(
          s, String.format(declare, 2, "'1'", "'1'"), "psc:audit_epoch_batches_beyond_restore");
      assertSqlFails(s, String.format(declare, 2, ahead, ahead), "psc:audit_epoch_next_xid_ahead");
      assertSqlFails(
          s, String.format(declare, 1, horizon, horizon), "psc:audit_epoch_not_increasing");
    }
    for (String role : List.of("psc_audit", "psc_app")) {
      try (Connection c = as(COPY, role);
          Statement s = c.createStatement()) {
        assertSqlFails(s, String.format(declare, 2, horizon, horizon), "42501");
      }
    }
    try (Connection c =
            DriverManager.getConnection(url(COPY), "psc_owner", "psc_owner_local_only");
        Statement s = c.createStatement()) {
      assertSqlFails(
          s, String.format(declare, 2, horizon, horizon), "psc:audit_epoch_declare_not_allowed");
      assertSqlFails(
          s,
          "INSERT INTO psc.audit_epoch (epoch, restore_id, record_body_key,"
              + " record_body_sha256, restore_point, restore_event_time,"
              + " next_xid_at_restore, tail_horizon, target_cluster) VALUES (2,"
              + " gen_random_uuid(), 'k', repeat('e', 64), now(), now(), '1', '1', 'c')",
          "42501");
    }
    try (Connection c = as(COPY, "psc_app");
        Statement s = c.createStatement()) {
      assertSqlFails(
          s,
          "INSERT INTO psc.platform_audit_event (action, outcome) VALUES"
              + " ('declareAuditEpoch', 'success')",
          "psc:audit_role_event_not_allowed");
    }
  }

  @Test
  @Order(8)
  void aLostBatchCutBeforeTheRestorePointRefusesTheRestore() throws Exception {
    // A second restore of the restored database, taken before its epoch-1 batch 2.
    copy(COPY, SECOND, "test-second");
    event(COPY, "after-second-copy");
    batcher(COPY).runOnce();
    assertThat(anchors.get(AnchorStore.key(chain, 1, 2))).isPresent();
    // The claimed restore point lies after that batch's cut time, yet the batch does not
    // reproduce from the copy: the restore point or the copy is wrong (amendment 2 point 9).
    // Well after the cut: the database clock (in the container VM) may run ahead of the JVM.
    Instant now = Instant.now().plusSeconds(30);
    UUID id = UUID.randomUUID();
    assertThat(refusal(() -> run(restore(SECOND, id, evidence(now, now, "test-second"), anchors))))
        .isEqualTo("LOST_BATCH_MISMATCH");
  }
}
