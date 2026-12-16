package com.psc.core.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.psc.core.audit.internal.merkle.AnchorStore;
import com.psc.core.audit.internal.merkle.AuditBatcher;
import com.psc.core.audit.internal.merkle.AuditVerifier;
import com.psc.core.audit.internal.merkle.LocalAnchorStore;
import com.psc.core.audit.internal.persistence.AuditBatchStore.Batch;
import com.psc.core.support.AssessmentWorld;
import com.psc.core.support.Containers;
import com.psc.core.support.Fixtures;
import com.psc.core.support.IntegrationTest;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Value;

/**
 * Tamper-evident audit end to end (ADR-0017 rev 3, amendment 1): batches per chain to the snapshot
 * horizon, write-once anchors, and the independent verifier detecting every tampering. Ordered: the
 * clean checks run before tampering; each tamper test uses its own tenant chain.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class AuditMerkleIntegrationTest extends IntegrationTest {

  private static final String AUDIT_PASSWORD = "psc_audit_local_only";
  private static final String VERIFIER_PASSWORD = "psc_audit_verifier_local_only";

  @TempDir static Path anchorDir;
  @TempDir Path artifacts;

  @Value("${local.server.port}")
  private int port;

  private static LocalAnchorStore anchors;

  @BeforeAll
  static void anchors() throws IOException {
    anchors = new LocalAnchorStore(anchorDir);
  }

  private static Connection audit() throws SQLException {
    return DriverManager.getConnection(Containers.jdbcUrl(), "psc_audit", AUDIT_PASSWORD);
  }

  private static Connection verifierConnection() throws SQLException {
    return DriverManager.getConnection(
        Containers.jdbcUrl(), "psc_audit_verifier", VERIFIER_PASSWORD);
  }

  private static AuditBatcher batcher() {
    return new AuditBatcher(AuditMerkleIntegrationTest::audit, anchors, 100_000);
  }

  private static AuditVerifier.Report verify() throws Exception {
    return verify(java.time.Duration.ofHours(1));
  }

  private static AuditVerifier.Report verify(java.time.Duration backlog) throws Exception {
    return new AuditVerifier(AuditMerkleIntegrationTest::verifierConnection, anchors, backlog)
        .verify();
  }

  private static List<AuditVerifier.Problem> problems(String chain) throws Exception {
    return verify().problems().stream().filter(p -> p.chain().equals(chain)).toList();
  }

  private static void event(UUID tenant, String action) {
    Fixtures.exec(
        "INSERT INTO psc.audit_event (tenant_id, action, outcome, details)"
            + " VALUES (?, ?, 'success', '{\"synthetic\":true}'::jsonb)",
        tenant,
        action);
  }

  private static void platformEvent(String action) {
    Fixtures.exec(
        "INSERT INTO psc.platform_audit_event (action, outcome) VALUES (?, 'success')", action);
  }

  private static long batches(String chain) {
    return Fixtures.count("SELECT count(*) FROM psc.audit_batch WHERE chain = ?", chain);
  }

  /** Runs as superuser with the audit insert-only triggers disabled, as a rogue owner could. */
  private static void tamper(String table, String sql, Object... args) throws SQLException {
    try (Connection c = Fixtures.superuser()) {
      c.setAutoCommit(false);
      try (Statement s = c.createStatement()) {
        s.execute("ALTER TABLE psc." + table + " DISABLE TRIGGER USER");
      }
      try (var s = c.prepareStatement(sql)) {
        for (int i = 0; i < args.length; i++) {
          s.setObject(i + 1, args[i]);
        }
        s.executeUpdate();
      }
      try (Statement s = c.createStatement()) {
        s.execute("ALTER TABLE psc." + table + " ENABLE TRIGGER USER");
      }
      c.commit();
    }
  }

  @Test
  @Order(1)
  void chainsAreBatchedAnchoredAndVerified() throws Exception {
    Fixtures.Tenant a = Fixtures.tenant("mka");
    Fixtures.Tenant b = Fixtures.tenant("mkb");
    event(a.id(), "a1");
    event(a.id(), "a2");
    event(b.id(), "b1");
    platformEvent("p1");
    AuditBatcher.Result first = batcher().runOnce();
    assertThat(first.locked()).isTrue();
    List<String> chains = first.created().stream().map(Batch::chain).toList();
    assertThat(chains).contains("platform", "tenant:" + a.id(), "tenant:" + b.id());
    assertThat(first.conflicts()).isZero();
    assertThat(anchors.keys())
        .contains(
            AnchorStore.key("tenant:" + a.id(), 1),
            AnchorStore.key("tenant:" + b.id(), 1),
            AnchorStore.key("platform", 1));
    assertThat(
            first.created().stream()
                .filter(x -> x.chain().equals("tenant:" + a.id()))
                .findFirst()
                .orElseThrow()
                .leafCount())
        .isEqualTo(2);
    assertThat(Fixtures.count("SELECT count(*) FROM psc.audit_batch WHERE anchored_at IS NULL"))
        .isZero();
    AuditVerifier.Report report = verify();
    assertThat(report.problems()).isEmpty();

    // No new rows for a chain: no new batch. New rows: batch 2 chained to batch 1.
    batcher().runOnce();
    assertThat(batches("tenant:" + b.id())).isEqualTo(1);
    event(a.id(), "a3");
    AuditBatcher.Result second = batcher().runOnce();
    Batch a2 =
        second.created().stream()
            .filter(x -> x.chain().equals("tenant:" + a.id()))
            .findFirst()
            .orElseThrow();
    assertThat(a2.batchNo()).isEqualTo(2);
    Batch a1 =
        first.created().stream()
            .filter(x -> x.chain().equals("tenant:" + a.id()))
            .findFirst()
            .orElseThrow();
    assertThat(a2.prevChainedRoot()).isEqualTo(a1.chainedRoot());
    assertThat(a2.fromXid()).isEqualTo(a1.toXid());
    assertThat(verify().problems()).isEmpty();
  }

  @Test
  @Order(2)
  void theVerifierCommandReportsAndExits() throws Exception {
    Map<String, String> env =
        Map.of(
            "PSC_DB_URL", Containers.jdbcUrl(),
            "PSC_DB_AUDIT_VERIFIER_PASSWORD", VERIFIER_PASSWORD,
            "PSC_AUDIT_ANCHOR_DIR", anchorDir.toString());
    assertThat(runMain(env)).isZero();
    assertThat(runMain(Map.of("PSC_DB_URL", Containers.jdbcUrl()))).isEqualTo(2);
  }

  private int runMain(Map<String, String> env) throws Exception {
    Class<?> main = Class.forName("com.psc.core.audit.internal.merkle.AuditVerifierMain");
    Method run = main.getDeclaredMethod("run", Map.class, PrintStream.class);
    run.setAccessible(true);
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    int code = (int) run.invoke(null, env, new PrintStream(out, true, StandardCharsets.UTF_8));
    assertThat(out.toString(StandardCharsets.UTF_8)).contains("\"tool\":\"audit-verifier\"");
    return code;
  }

  @Test
  @Order(3)
  void aLateCommittingRowIsAnchoredInTheNextBatch() throws Exception {
    Fixtures.Tenant t = Fixtures.tenant("mkl");
    String chain = "tenant:" + t.id();
    try (Connection open = Fixtures.superuser()) {
      open.setAutoCommit(false);
      try (var s =
          open.prepareStatement(
              "INSERT INTO psc.audit_event (tenant_id, action, outcome) VALUES (?, 'late',"
                  + " 'success')")) {
        s.setObject(1, t.id());
        s.executeUpdate();
      }
      event(t.id(), "committed-after-late-began");
      batcher().runOnce();
      assertThat(batches(chain)).as("neither row is below the horizon yet").isZero();
      open.commit();
    }
    batcher().runOnce();
    assertThat(batches(chain)).isEqualTo(1);
    assertThat(Fixtures.count("SELECT leaf_count FROM psc.audit_batch WHERE chain = ?", chain))
        .isEqualTo(2);
    assertThat(problems(chain)).isEmpty();
  }

  @Test
  @Order(4)
  void callersCannotChooseTheSaltOrTransactionId() {
    Fixtures.Tenant t = Fixtures.tenant("mks");
    Fixtures.exec(
        "INSERT INTO psc.audit_event (tenant_id, action, outcome, salt, txid)"
            + " VALUES (?, 'forged', 'success', '00000000-0000-0000-0000-000000000000', '3')",
        t.id());
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.audit_event WHERE tenant_id = ? AND (txid = '3'::xid8"
                    + " OR salt = '00000000-0000-0000-0000-000000000000')",
                t.id()))
        .isZero();
  }

  /** A tenant with one anchored batch of two events. */
  private static String anchoredTenant(String label) throws Exception {
    Fixtures.Tenant t = Fixtures.tenant(label);
    event(t.id(), label + "-1");
    event(t.id(), label + "-2");
    batcher().runOnce();
    String chain = "tenant:" + t.id();
    assertThat(problems(chain)).isEmpty();
    return chain;
  }

  private static UUID tenantOf(String chain) {
    return UUID.fromString(chain.substring("tenant:".length()));
  }

  @Test
  @Order(10)
  void editedDeletedAndBackdatedRowsAreDetected() throws Exception {
    String edited = anchoredTenant("mke");
    tamper(
        "audit_event",
        "UPDATE psc.audit_event SET details = '{\"synthetic\":false}'::jsonb WHERE tenant_id = ?",
        tenantOf(edited));
    assertThat(problems(edited))
        .extracting(AuditVerifier.Problem::code)
        .contains("MERKLE_ROOT_MISMATCH");

    String deleted = anchoredTenant("mkd");
    tamper(
        "audit_event",
        "DELETE FROM psc.audit_event WHERE seq = (SELECT min(seq) FROM psc.audit_event"
            + " WHERE tenant_id = ?)",
        tenantOf(deleted));
    assertThat(problems(deleted))
        .extracting(AuditVerifier.Problem::code)
        .contains("LEAF_COUNT_MISMATCH", "MERKLE_ROOT_MISMATCH");

    String backdated = anchoredTenant("mkx");
    String inRange =
        Fixtures.text("SELECT from_xid::text FROM psc.audit_batch WHERE chain = ?", backdated);
    tamper(
        "audit_event",
        "INSERT INTO psc.audit_event (tenant_id, action, outcome, txid)"
            + " VALUES (?, 'backdated', 'success', ?::xid8)",
        tenantOf(backdated),
        inRange);
    assertThat(problems(backdated))
        .extracting(AuditVerifier.Problem::code)
        .contains("LEAF_COUNT_MISMATCH");
  }

  @Test
  @Order(11)
  void tamperedBatchRowsAndAnchorsAreDetected() throws Exception {
    String root = anchoredTenant("mkr");
    tamper(
        "audit_batch",
        "UPDATE psc.audit_batch SET merkle_root = repeat('a', 64) WHERE chain = ?",
        root);
    assertThat(problems(root))
        .extracting(AuditVerifier.Problem::code)
        .contains("MERKLE_ROOT_MISMATCH");

    String link = anchoredTenant("mkn");
    tamper(
        "audit_batch",
        "UPDATE psc.audit_batch SET prev_chained_root = repeat('b', 64) WHERE chain = ?",
        link);
    assertThat(problems(link))
        .extracting(AuditVerifier.Problem::code)
        .contains("CHAIN_LINK_BROKEN");

    String file = anchoredTenant("mkf");
    Path anchor = anchorDir.resolve(AnchorStore.key(file, 1));
    assertThat(anchor.toFile().setWritable(true)).isTrue();
    Files.writeString(anchor, "{}");
    assertThat(problems(file)).extracting(AuditVerifier.Problem::code).contains("ANCHOR_MISMATCH");

    String missing = anchoredTenant("mkm");
    Files.delete(anchorDir.resolve(AnchorStore.key(missing, 1)));
    assertThat(problems(missing))
        .extracting(AuditVerifier.Problem::code)
        .contains("ANCHOR_MISSING");

    String orphan = anchoredTenant("mko");
    tamper("audit_batch", "DELETE FROM psc.audit_batch WHERE chain = ?", orphan);
    assertThat(problems(orphan))
        .extracting(AuditVerifier.Problem::code)
        .contains("BATCH_ROW_MISSING");
    // The chain is now behind its anchors, as after a lossy restore: the batcher skips it and
    // rebuilds nothing over the existing anchor (ADR-0017 amendment 2 point 7).
    AuditBatcher.Result run = batcher().runOnce();
    assertThat(run.behind()).contains(orphan);
    assertThat(run.behind()).doesNotContain(file, missing, "platform");
    assertThat(batches(orphan)).isZero();
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.platform_audit_event WHERE action = 'anchorAuditBatch'"
                    + " AND details ->> 'chain' = ?",
                orphan))
        .isZero();
  }

  @Test
  @Order(12)
  void statusAndLifecycleHistoryAreCovered() throws Exception {
    AssessmentWorld world = new AssessmentWorld(port, artifacts, "sds-1");
    String id = world.createAssessment(world.manager);
    AssessmentWorld.move(world.manager, id, "discovery");
    AssessmentWorld.ok(
        AssessmentWorld.propose(
            world.manager, id, "SDS-1.1", "applicability", "applicable", "Stores data"));
    batcher().runOnce();
    String chain = "tenant:" + world.tenant.id();
    assertThat(problems(chain)).isEmpty();
    tamper(
        "requirement_status_history",
        "UPDATE psc.requirement_status_history SET to_value = 'not_applicable'"
            + " WHERE tenant_id = ? AND dimension = 'applicability'",
        world.tenant.id());
    assertThat(problems(chain))
        .extracting(AuditVerifier.Problem::code)
        .contains("MERKLE_ROOT_MISMATCH");
  }

  @Test
  @Order(13)
  void anUnanchoredBatchIsCompletedByTheNextRun() throws Exception {
    Fixtures.Tenant t = Fixtures.tenant("mkc");
    event(t.id(), "crash");
    String target = "tenant:" + t.id();
    // Fails only for this chain; others (including an earlier test's deliberate conflict, which
    // stays unanchored and reported on every run) go to the real store.
    AnchorStore failing =
        new AnchorStore() {
          @Override
          public Put putIfAbsent(String key, byte[] content) throws IOException {
            if (key.contains(target)) {
              throw new IOException("simulated crash before the anchor write");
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
        };
    AuditBatcher.Result crashed =
        new AuditBatcher(AuditMerkleIntegrationTest::audit, failing, 100_000).runOnce();
    assertThat(crashed.failures())
        .as("anchor failure counted, other chains unaffected")
        .isPositive();
    String chain = "tenant:" + t.id();
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.audit_batch WHERE chain = ? AND anchored_at IS NULL",
                chain))
        .isEqualTo(1);
    batcher().runOnce();
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.audit_batch WHERE chain = ? AND anchored_at IS NULL",
                chain))
        .isZero();
    assertThat(problems(chain)).isEmpty();
  }

  @Test
  @Order(14)
  void concurrentBatchersNeverDuplicate() throws Exception {
    Fixtures.Tenant t = Fixtures.tenant("mkq");
    event(t.id(), "concurrent");
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      Callable<AuditBatcher.Result> run = () -> batcher().runOnce();
      List<Future<AuditBatcher.Result>> results = pool.invokeAll(List.of(run, run));
      for (Future<AuditBatcher.Result> r : results) {
        r.get();
      }
    } finally {
      pool.shutdownNow();
    }
    assertThat(batches("tenant:" + t.id())).isEqualTo(1);
  }

  @Test
  @Order(15)
  void rolesHaveOnlyTheirAccess() throws Exception {
    try (Connection c = audit();
        Statement s = c.createStatement()) {
      assertThatThrownBy(() ->
              s.executeUpdate(
                  "INSERT INTO audit_event (tenant_id, action, outcome) SELECT id, 'x',"
                      + " 'success' FROM tenant LIMIT 1"))
          .isInstanceOf(SQLException.class);
      assertThatThrownBy(() -> s.executeQuery("SELECT * FROM organization"))
          .isInstanceOf(SQLException.class);
      assertThatThrownBy(() -> s.executeUpdate("DELETE FROM audit_batch"))
          .isInstanceOf(SQLException.class);
    }
    try (Connection c = verifierConnection();
        Statement s = c.createStatement()) {
      assertThatThrownBy(() ->
              s.executeUpdate(
                  "UPDATE audit_batch SET anchored_at = now() WHERE anchored_at IS NULL"))
          .isInstanceOf(SQLException.class);
      assertThatThrownBy(() ->
              s.executeUpdate(
                  "INSERT INTO platform_audit_event (action, outcome)"
                      + " VALUES ('x', 'success')"))
          .isInstanceOf(SQLException.class);
    }
    // psc_app sees only its tenant's chain and cannot write batches.
    Fixtures.Tenant t = Fixtures.tenant("mkp");
    event(t.id(), "own");
    batcher().runOnce();
    try (Connection c = Fixtures.asApp()) {
      c.setAutoCommit(false);
      try (Statement s = c.createStatement()) {
        s.execute("SELECT set_config('app.tenant_id', '" + t.id() + "', true)");
        var rs = s.executeQuery("SELECT DISTINCT chain FROM psc.audit_batch");
        List<String> seen = new java.util.ArrayList<>();
        while (rs.next()) {
          seen.add(rs.getString(1));
        }
        assertThat(seen).containsExactly("tenant:" + t.id());
        s.execute("SAVEPOINT a");
        assertThatThrownBy(() ->
                s.executeUpdate(
                    "UPDATE psc.audit_batch SET anchored_at = now() WHERE anchored_at IS NULL"))
            .isInstanceOf(SQLException.class);
        s.execute("ROLLBACK TO SAVEPOINT a");
      }
      c.rollback();
    }
    // Batches are insert-only for everyone, anchored_at is set once.
    assertThatThrownBy(() ->
            Fixtures.exec(
                "UPDATE psc.audit_batch SET anchored_at = now() WHERE chain = ?",
                "tenant:" + t.id()))
        .hasMessageContaining("psc:audit_batch_immutable");
  }

  @Test
  @Order(16)
  void aStalledOrMissingChainIsReported() throws Exception {
    Fixtures.Tenant t = Fixtures.tenant("mkh");
    String chain = "tenant:" + t.id();
    event(t.id(), "never-batched");
    assertThat(
            verify(java.time.Duration.ZERO).problems().stream()
                .filter(p -> p.chain().equals(chain))
                .map(AuditVerifier.Problem::code))
        .containsExactly("CHAIN_MISSING");
    batcher().runOnce();
    event(t.id(), "waiting");
    assertThat(
            verify(java.time.Duration.ZERO).problems().stream()
                .filter(p -> p.chain().equals(chain))
                .map(AuditVerifier.Problem::code))
        .containsExactly("UNBATCHED_BACKLOG");
    batcher().runOnce();
    assertThat(problems(chain)).isEmpty();
  }

  @Test
  @Order(17)
  void timestampsAndPlatformEventsCannotBeForged() throws Exception {
    Fixtures.Tenant t = Fixtures.tenant("mkt");
    Fixtures.exec(
        "INSERT INTO psc.audit_event (tenant_id, action, outcome, occurred_at)"
            + " VALUES (?, 'old', 'success', '2020-01-01T00:00:00Z')",
        t.id());
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.audit_event WHERE tenant_id = ?"
                    + " AND occurred_at > now() - interval '1 hour'",
                t.id()))
        .isEqualTo(1);
    try (Connection c = audit();
        Statement s = c.createStatement()) {
      assertThatThrownBy(() ->
              s.executeUpdate(
                  "INSERT INTO platform_audit_event (action, outcome)"
                      + " VALUES ('installPack', 'success')"))
          .hasMessageContaining("psc:audit_role_event_not_allowed");
    }
    try (Connection c = Fixtures.asOwner();
        Statement s = c.createStatement()) {
      assertThatThrownBy(() -> s.execute("TRUNCATE psc.lifecycle_history"))
          .isInstanceOf(SQLException.class);
    }
  }

  @Test
  @Order(18)
  void largeBacklogsDrainInCappedBatchesWithoutSplittingTransactions() throws Exception {
    Fixtures.Tenant t = Fixtures.tenant("mkk");
    String chain = "tenant:" + t.id();
    event(t.id(), "one");
    event(t.id(), "two");
    // Three rows in one transaction.
    try (Connection c = Fixtures.superuser()) {
      c.setAutoCommit(false);
      for (int i = 0; i < 3; i++) {
        try (var s =
            c.prepareStatement(
                "INSERT INTO psc.audit_event (tenant_id, action, outcome) VALUES (?, 'bulk',"
                    + " 'success')")) {
          s.setObject(1, t.id());
          s.executeUpdate();
        }
      }
      c.commit();
    }
    new AuditBatcher(AuditMerkleIntegrationTest::audit, anchors, 1).runOnce();
    assertThat(Fixtures.count("SELECT count(*) FROM psc.audit_batch WHERE chain = ?", chain))
        .isEqualTo(3);
    assertThat(Fixtures.count("SELECT max(leaf_count) FROM psc.audit_batch WHERE chain = ?", chain))
        .as("the three-row transaction is one batch, never split")
        .isEqualTo(3);
    assertThat(problems(chain)).isEmpty();
  }

  @Test
  @Order(19)
  void everyColumnOfTheAuditedTablesIsCommitted() throws Exception {
    for (Map.Entry<String, java.util.Set<String>> e :
        com.psc.core.audit.internal.persistence.AuditSources.coverage().entrySet()) {
      List<String> columns = new java.util.ArrayList<>();
      try (Connection c = Fixtures.superuser();
          var s =
              c.prepareStatement(
                  "SELECT column_name FROM information_schema.columns"
                      + " WHERE table_schema = 'psc' AND table_name = ? AND column_name <> 'salt'")) {
        s.setString(1, e.getKey());
        try (var rs = s.executeQuery()) {
          while (rs.next()) {
            columns.add(rs.getString(1));
          }
        }
      }
      assertThat(columns).as(e.getKey()).containsExactlyInAnyOrderElementsOf(e.getValue());
    }
  }

  /** Three rows written by one transaction. */
  private static void bulk(UUID tenant) throws SQLException {
    try (Connection c = Fixtures.superuser()) {
      c.setAutoCommit(false);
      for (int i = 0; i < 3; i++) {
        try (var s =
            c.prepareStatement(
                "INSERT INTO psc.audit_event (tenant_id, action, outcome) VALUES (?, 'bulk',"
                    + " 'success')")) {
          s.setObject(1, tenant);
          s.executeUpdate();
        }
      }
      c.commit();
    }
  }

  @Test
  @Order(20)
  void anOversizedFirstTransactionNeverStallsAChain() throws Exception {
    AuditBatcher capped = new AuditBatcher(AuditMerkleIntegrationTest::audit, anchors, 1);
    // New chain whose first pending transaction exceeds the cap.
    Fixtures.Tenant fresh = Fixtures.tenant("mkz");
    bulk(fresh.id());
    capped.runOnce();
    assertThat(
            Fixtures.count(
                "SELECT max(leaf_count) FROM psc.audit_batch WHERE chain = ?",
                "tenant:" + fresh.id()))
        .isEqualTo(3);
    // Existing chain cut at a horizon, then an oversized transaction first in the next range.
    Fixtures.Tenant t = Fixtures.tenant("mky");
    String chain = "tenant:" + t.id();
    event(t.id(), "single");
    capped.runOnce();
    assertThat(batches(chain)).isEqualTo(1);
    bulk(t.id());
    AuditBatcher.Result next = capped.runOnce();
    assertThat(next.failures()).isZero();
    assertThat(batches(chain)).isEqualTo(2);
    assertThat(
            Fixtures.count(
                "SELECT leaf_count FROM psc.audit_batch WHERE chain = ? AND batch_no = 2", chain))
        .isEqualTo(3);
    assertThat(problems(chain)).isEmpty();
  }

  @Test
  @Order(21)
  void aHeldBackHorizonIsReported() throws Exception {
    Fixtures.Tenant holder = Fixtures.tenant("mkw");
    Fixtures.Tenant t = Fixtures.tenant("mkv");
    String chain = "tenant:" + t.id();
    try (Connection open = Fixtures.superuser()) {
      open.setAutoCommit(false);
      // An open transaction with an xid holds the snapshot horizon back.
      try (var s =
          open.prepareStatement(
              "INSERT INTO psc.audit_event (tenant_id, action, outcome) VALUES (?, 'hold',"
                  + " 'success')")) {
        s.setObject(1, holder.id());
        s.executeUpdate();
      }
      event(t.id(), "stuck-above-horizon");
      batcher().runOnce();
      assertThat(batches(chain)).isZero();
      assertThat(
              verify(java.time.Duration.ZERO).problems().stream()
                  .filter(p -> p.chain().equals(chain))
                  .map(AuditVerifier.Problem::code))
          .contains("HORIZON_STALLED");
      open.rollback();
    }
    batcher().runOnce();
    assertThat(problems(chain)).isEmpty();
  }

  @Test
  @Order(22)
  void onlyTheBatcherWritesConflictEventsAndBatchTimes() throws Exception {
    try (Connection c = Fixtures.asApp();
        Statement s = c.createStatement()) {
      assertThatThrownBy(() ->
              s.executeUpdate(
                  "INSERT INTO psc.platform_audit_event (action, outcome, details) VALUES"
                      + " ('anchorAuditBatch', 'failure', '{\"chain\":\"platform\","
                      + "\"batchNo\":\"99\",\"reason\":\"anchor_differs\"}')"))
          .hasMessageContaining("psc:audit_role_event_not_allowed");
    }
    try (Connection c = audit();
        Statement s = c.createStatement()) {
      assertThatThrownBy(() ->
              s.executeUpdate(
                  "INSERT INTO audit_batch (chain, batch_no, from_xid, to_xid, leaf_count,"
                      + " merkle_root, prev_chained_root, chained_root, algorithm, anchor_key,"
                      + " created_at) VALUES ('platform', 999999, '1', '2', 1, repeat('a', 64),"
                      + " repeat('a', 64), repeat('a', 64), 'psc-audit-v1', 'k',"
                      + " now() + interval '1 year')"))
          .hasMessageContaining("permission denied");
    }
  }

  @Test
  @Order(23)
  void aHeldLockIsCountedAndAnInvalidCapIsRefused() throws Exception {
    assertThatThrownBy(() -> new AuditBatcher(AuditMerkleIntegrationTest::audit, anchors, 0))
        .isInstanceOf(IllegalArgumentException.class);
    AuditBatcher batcher = batcher();
    try (Connection holder = Fixtures.superuser();
        Statement s = holder.createStatement()) {
      s.execute("SELECT pg_advisory_lock(hashtextextended('psc-audit-batcher', 0))");
      assertThat(batcher.runOnce().locked()).isFalse();
      assertThat(batcher.runOnce().locked()).isFalse();
      assertThat(batcher.consecutiveLockMisses()).isEqualTo(2);
      s.execute("SELECT pg_advisory_unlock(hashtextextended('psc-audit-batcher', 0))");
    }
    assertThat(batcher.runOnce().locked()).isTrue();
    assertThat(batcher.consecutiveLockMisses()).isZero();
  }

  /** An anchor store that adds planted keys to the shared one, so tests never pollute it. */
  private static AnchorStore withPlanted(java.util.Map<String, byte[]> planted) {
    return new AnchorStore() {
      @Override
      public Put putIfAbsent(String key, byte[] content) throws IOException {
        if (planted.containsKey(key)) {
          return java.util.Arrays.equals(planted.get(key), content)
              ? Put.EXISTS_SAME
              : Put.EXISTS_DIFFERENT;
        }
        return anchors.putIfAbsent(key, content);
      }

      @Override
      public Optional<byte[]> get(String key) throws IOException {
        return planted.containsKey(key) ? Optional.of(planted.get(key)) : anchors.get(key);
      }

      @Override
      public List<String> keys() throws IOException {
        List<String> keys = new java.util.ArrayList<>(anchors.keys());
        keys.addAll(planted.keySet());
        keys.sort(null);
        return keys;
      }
    };
  }

  /** Fails anchor writes for one chain, as a crash between batch and anchor would. */
  private static AnchorStore failingFor(String chain) {
    return new AnchorStore() {
      @Override
      public Put putIfAbsent(String key, byte[] content) throws IOException {
        if (key.contains(chain + "/")) {
          throw new IOException("simulated crash before the anchor write");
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
    };
  }

  // ---------- ADR-0017 amendment 2, increment A1 ----------

  @Test
  @Order(24)
  void aChainBehindItsAnchorsIsSkippedWhileOthersContinue() throws Exception {
    String behind = anchoredTenant("ep1");
    event(tenantOf(behind), "ep1-3");
    Fixtures.Tenant later = Fixtures.tenant("ep2");
    event(later.id(), "ep2-1");
    String laterChain = "tenant:" + later.id();
    Fixtures.Tenant future = Fixtures.tenant("ep3");
    event(future.id(), "ep3-1");
    String futureChain = "tenant:" + future.id();
    java.util.Map<String, byte[]> planted = new java.util.HashMap<>();
    // An anchor just beyond the head (the next batch), and one in a later epoch.
    planted.put(AnchorStore.key(behind, 2), "{}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
    planted.put(
        AnchorStore.key(futureChain, 3, 1), "{}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
    AuditBatcher.Result run =
        new AuditBatcher(AuditMerkleIntegrationTest::audit, withPlanted(planted), 100_000)
            .runOnce();
    assertThat(run.behind()).contains(behind, futureChain).doesNotContain(laterChain);
    assertThat(batches(behind)).as("the behind chain is not batched").isEqualTo(1);
    assertThat(batches(futureChain)).isZero();
    assertThat(batches(laterChain)).as("other chains keep batching").isEqualTo(1);
    assertThat(problems(laterChain)).isEmpty();
  }

  @Test
  @Order(25)
  void aDifferentAnchorForAnUnanchoredBatchIsRecordedOnceAsAConflict() throws Exception {
    Fixtures.Tenant t = Fixtures.tenant("ep4");
    event(t.id(), "ep4-1");
    String chain = "tenant:" + t.id();
    new AuditBatcher(AuditMerkleIntegrationTest::audit, failingFor(chain), 100_000).runOnce();
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.audit_batch WHERE chain = ? AND anchored_at IS NULL",
                chain))
        .isEqualTo(1);
    // Someone writes a different anchor at the batch's key before the batcher does.
    java.util.Map<String, byte[]> planted = new java.util.HashMap<>();
    planted.put(AnchorStore.key(chain, 1), "{}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
    AnchorStore store = withPlanted(planted);
    AuditBatcher batcher = new AuditBatcher(AuditMerkleIntegrationTest::audit, store, 100_000);
    AuditBatcher.Result first = batcher.runOnce();
    assertThat(first.behind()).doesNotContain(chain);
    assertThat(first.conflicts()).isPositive();
    batcher.runOnce();
    batcher.runOnce();
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.platform_audit_event WHERE action = 'anchorAuditBatch'"
                    + " AND details ->> 'chain' = ? AND details ->> 'epoch' IS NULL",
                chain))
        .as("a conflict is recorded once, in the epoch-0 shape")
        .isEqualTo(1);
  }

  @Test
  @Order(26)
  void theServerSetsCutTimeAndEpochAndTheBatcherCannot() throws Exception {
    java.time.Instant before = java.time.Instant.now().minusSeconds(5);
    String chain = anchoredTenant("ep5");
    java.time.Instant after = java.time.Instant.now().plusSeconds(5);
    try (Connection c = Fixtures.superuser();
        var s =
            c.prepareStatement(
                "SELECT epoch, cut_at, restore_id FROM psc.audit_batch WHERE chain = ?")) {
      s.setString(1, chain);
      try (var rs = s.executeQuery()) {
        assertThat(rs.next()).isTrue();
        assertThat(rs.getLong(1)).isZero();
        assertThat(rs.getTimestamp(2).toInstant()).isBetween(before, after);
        assertThat(rs.getObject(3)).isNull();
      }
    }
    try (Connection c = audit();
        Statement s = c.createStatement()) {
      for (String column : List.of("epoch", "cut_at", "restore_id")) {
        assertThatThrownBy(() ->
                s.executeUpdate(
                    "INSERT INTO audit_batch (chain, batch_no, from_xid, to_xid, leaf_count,"
                        + " merkle_root, prev_chained_root, chained_root, algorithm, anchor_key, "
                        + column
                        + ") VALUES ('platform', 999998, '1', '2', 1, repeat('a', 64),"
                        + " repeat('a', 64), repeat('a', 64), 'psc-audit-v1', 'k', NULL)"))
            .as(column)
            .hasMessageContaining("permission denied");
      }
      assertThatThrownBy(() -> s.executeUpdate("INSERT INTO audit_epoch (epoch) VALUES (1)"))
          .hasMessageContaining("permission denied");
    }
  }

  @Test
  @Order(27)
  void anchorPendingOnlyAnchorsWithoutBatching() throws Exception {
    Fixtures.Tenant t = Fixtures.tenant("ep6");
    event(t.id(), "ep6-1");
    String chain = "tenant:" + t.id();
    new AuditBatcher(AuditMerkleIntegrationTest::audit, failingFor(chain), 100_000).runOnce();
    event(t.id(), "ep6-2");
    AuditBatcher.Result result = batcher().anchorPendingOnly();
    assertThat(result.locked()).isTrue();
    assertThat(result.created()).isEmpty();
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.audit_batch WHERE chain = ? AND anchored_at IS NULL",
                chain))
        .isZero();
    assertThat(batches(chain)).as("the new event is not batched").isEqualTo(1);
  }

  @Test
  @Order(28)
  void conflictEventsAreUniquePerEpoch() throws Exception {
    String chain = "tenant:" + UUID.randomUUID();
    try (Connection c = audit();
        Statement s = c.createStatement()) {
      String insert =
          "INSERT INTO platform_audit_event (action, outcome, details) VALUES"
              + " ('anchorAuditBatch', 'failure', '{\"chain\":\""
              + chain
              + "\",\"batchNo\":\"1\",\"reason\":\"anchor_differs\"%s}')";
      s.executeUpdate(String.format(insert, ""));
      s.executeUpdate(String.format(insert, ",\"epoch\":\"1\""));
      assertThatThrownBy(() -> s.executeUpdate(String.format(insert, ",\"epoch\":\"0\"")))
          .as("epoch 0 written explicitly collides with the epoch-0 event")
          .hasMessageContaining("platform_audit_event_anchor_conflict");
    }
  }

  @Test
  @Order(29)
  void anchorsInUndeclaredEpochsAndRestoreRecordsAreClassified() throws Exception {
    Fixtures.Tenant t = Fixtures.tenant("ep7");
    String chain = "tenant:" + t.id();
    java.util.Map<String, byte[]> planted = new java.util.HashMap<>();
    planted.put(
        AnchorStore.key(chain, 7, 1), "{}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
    planted.put(
        "restores/" + UUID.randomUUID() + "/body.json",
        "{}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
    AuditVerifier.Report report =
        new AuditVerifier(
                AuditMerkleIntegrationTest::verifierConnection,
                withPlanted(planted),
                java.time.Duration.ofHours(1))
            .verify();
    assertThat(report.problems())
        .filteredOn(p -> p.chain().equals(chain))
        .extracting(AuditVerifier.Problem::code)
        .containsExactly("BATCH_IN_UNKNOWN_EPOCH");
    assertThat(report.problems())
        .extracting(AuditVerifier.Problem::code)
        .doesNotContain("UNEXPECTED_ANCHOR_KEY")
        .as("a restore record this database does not know")
        .contains("RESTORE_RECORD_UNBOUND");
  }

  @Test
  @Order(30)
  void anUnknownRestoreRecordStopsAllBatching() throws Exception {
    Fixtures.Tenant t = Fixtures.tenant("ep8");
    event(t.id(), "ep8-1");
    java.util.Map<String, byte[]> planted = new java.util.HashMap<>();
    planted.put(
        "restores/" + UUID.randomUUID() + "/body.json",
        "{}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
    AuditBatcher.Result run =
        new AuditBatcher(AuditMerkleIntegrationTest::audit, withPlanted(planted), 100_000)
            .runOnce();
    assertThat(run.stopped()).isTrue();
    assertThat(batches("tenant:" + t.id())).isZero();
  }

  @Test
  @Order(31)
  void aNonContiguousAnchorIsFoundByTheFullListing() throws Exception {
    String chain = anchoredTenant("ep9");
    event(tenantOf(chain), "ep9-3");
    java.util.Map<String, byte[]> planted = new java.util.HashMap<>();
    planted.put(AnchorStore.key(chain, 3), "{}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
    AuditBatcher.Result run =
        new AuditBatcher(AuditMerkleIntegrationTest::audit, withPlanted(planted), 100_000)
            .runOnce();
    assertThat(run.behind()).contains(chain);
    assertThat(batches(chain)).isEqualTo(1);
  }

  @Test
  @Order(32)
  void anAnchorStoreOutageSkipsChainsAsUncheckedNotAsARestore() throws Exception {
    Fixtures.Tenant t = Fixtures.tenant("ep10");
    event(t.id(), "ep10-1");
    String chain = "tenant:" + t.id();
    AnchorStore flaky =
        new AnchorStore() {
          @Override
          public Put putIfAbsent(String key, byte[] content) throws IOException {
            return anchors.putIfAbsent(key, content);
          }

          @Override
          public Optional<byte[]> get(String key) throws IOException {
            return anchors.get(key);
          }

          @Override
          public boolean exists(String key) throws IOException {
            if (key.contains(chain + "/")) {
              throw new IOException("simulated outage");
            }
            return anchors.exists(key);
          }

          @Override
          public List<String> keys() throws IOException {
            throw new IOException("simulated listing outage");
          }
        };
    AuditBatcher.Result run =
        new AuditBatcher(AuditMerkleIntegrationTest::audit, flaky, 100_000).runOnce();
    assertThat(run.behind()).as("an outage is not a restore").doesNotContain(chain);
    assertThat(run.unchecked()).contains(chain, "platform");
    assertThat(run.created()).as("a failed listing skips every chain").isEmpty();
  }

  @Test
  @Order(33)
  void aBatchTransactionOlderThanTheLimitIsRefused() throws Exception {
    try (Connection c = audit()) {
      c.setAutoCommit(false);
      try (Statement s = c.createStatement()) {
        s.execute("SELECT pg_sleep(11)");
        assertThatThrownBy(() ->
                s.executeUpdate(
                    "INSERT INTO audit_batch (chain, batch_no, from_xid, to_xid, leaf_count,"
                        + " merkle_root, prev_chained_root, chained_root, algorithm, anchor_key)"
                        + " VALUES ('platform', 999997, '1', '2', 1, repeat('a', 64),"
                        + " repeat('a', 64), repeat('a', 64), 'psc-audit-v1', 'k')"))
            .hasMessageContaining("psc:audit_batch_transaction_too_old");
      } finally {
        c.rollback();
      }
    }
  }
}
