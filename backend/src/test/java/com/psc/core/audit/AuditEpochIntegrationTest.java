package com.psc.core.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.psc.core.audit.internal.merkle.AnchorStore;
import com.psc.core.audit.internal.merkle.AuditBatcher;
import com.psc.core.audit.internal.merkle.AuditMerkle;
import com.psc.core.audit.internal.merkle.AuditVerifier;
import com.psc.core.audit.internal.merkle.LocalAnchorStore;
import com.psc.core.support.Containers;
import java.io.IOException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.io.TempDir;

/**
 * Epoch rows (ADR-0017 amendment 2, increment A1) in a database of their own: once an epoch is
 * declared, batching stops everywhere but its target cluster, so these tests never touch the shared
 * test database. The restore procedure that declares epochs arrives in increment A2; here the
 * superuser declares one directly. The cluster identity is the database's {@code psc.cluster_id}
 * setting, as a parameter group would set it.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class AuditEpochIntegrationTest {

  private static final String DB = "psc_epoch_test";
  private static final String TARGET = "cluster-a";
  private static final String BODY_SHA = "c".repeat(64);
  private static final String BODY_KEY = "restores/1b2c3d4e-5f60-4718-9a2b-3c4d5e6f7081/body.json";

  @TempDir static Path anchorDir;

  private static LocalAnchorStore anchors;
  private static String tenantChain;

  @BeforeAll
  static void database() throws Exception {
    try (Connection c = superuser("psc");
        Statement s = c.createStatement()) {
      s.execute("DROP DATABASE IF EXISTS " + DB);
      s.execute("CREATE DATABASE " + DB + " OWNER psc_owner");
    }
    try (Connection c = superuser(DB);
        Statement s = c.createStatement()) {
      s.execute("REVOKE ALL ON SCHEMA public FROM PUBLIC");
      s.execute("CREATE SCHEMA psc AUTHORIZATION psc_owner");
      s.execute(
          "GRANT USAGE ON SCHEMA psc TO psc_app, psc_pack_admin, psc_audit, psc_audit_verifier,"
              + " psc_audit_restore, psc_admin");
    }
    Flyway.configure()
        .dataSource(url(DB), "psc_owner", "psc_owner_local_only")
        .schemas("psc")
        .defaultSchema("psc")
        .createSchemas(false)
        .locations("classpath:db/migration")
        .load()
        .migrate();
    anchors = new LocalAnchorStore(anchorDir);
    UUID tenant = UUID.randomUUID();
    tenantChain = "tenant:" + tenant;
    try (Connection c = superuser(DB);
        Statement s = c.createStatement()) {
      s.execute(
          "INSERT INTO psc.tenant (id, name, geography) VALUES ('"
              + tenant
              + "', 'epoch-test', 'test')");
    }
    event(tenant, "before-epoch-1");
    assertThat(batcher().runOnce().created()).isNotEmpty();
    // A second epoch-0 batch whose anchor write "crashes": it stays unanchored into epoch 1.
    event(tenant, "before-epoch-2");
    new AuditBatcher(AuditEpochIntegrationTest::audit, failing(), 100_000).runOnce();
    try (Connection c = superuser(DB);
        Statement s = c.createStatement()) {
      s.execute(
          "INSERT INTO psc.audit_epoch (epoch, restore_id, record_body_key, record_body_sha256,"
              + " restore_point, restore_event_time, next_xid_at_restore, tail_horizon,"
              + " target_cluster) VALUES (1, '1b2c3d4e-5f60-4718-9a2b-3c4d5e6f7081', '"
              + BODY_KEY
              + "', '"
              + BODY_SHA
              + "', now() - interval '1 hour', now() - interval '10 minutes', '1000', '1000', '"
              + TARGET
              + "')");
    }
  }

  private static void event(UUID tenant, String action) throws SQLException {
    try (Connection c = superuser(DB);
        Statement s = c.createStatement()) {
      s.execute(
          "INSERT INTO psc.audit_event (tenant_id, action, outcome) VALUES ('"
              + tenant
              + "', '"
              + action
              + "', 'success')");
    }
  }

  private static AnchorStore failing() {
    return new AnchorStore() {
      @Override
      public Put putIfAbsent(String key, byte[] content) throws IOException {
        if (key.contains(tenantChain + "/")) {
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

  private static String url(String db) {
    return Containers.jdbcUrl().replaceAll("/psc$", "/" + db);
  }

  private static Connection superuser(String db) throws SQLException {
    return DriverManager.getConnection(
        url(db), Containers.POSTGRES.getUsername(), Containers.POSTGRES.getPassword());
  }

  private static Connection audit() throws SQLException {
    return DriverManager.getConnection(url(DB), "psc_audit", "psc_audit_local_only");
  }

  private static Connection verifier() throws SQLException {
    return DriverManager.getConnection(
        url(DB), "psc_audit_verifier", "psc_audit_verifier_local_only");
  }

  private static AuditBatcher batcher() {
    return new AuditBatcher(AuditEpochIntegrationTest::audit, anchors, 100_000);
  }

  /** The server-side cluster identity (a parameter-group setting in production). */
  private static void cluster(String id) throws SQLException {
    try (Connection c = superuser(DB);
        Statement s = c.createStatement()) {
      s.execute(
          id == null
              ? "ALTER DATABASE " + DB + " RESET psc.cluster_id"
              : "ALTER DATABASE " + DB + " SET psc.cluster_id = '" + id + "'");
    }
  }

  private static long count(String sql) throws SQLException {
    try (Connection c = superuser(DB);
        Statement s = c.createStatement();
        ResultSet rs = s.executeQuery(sql)) {
      rs.next();
      return rs.getLong(1);
    }
  }

  @Test
  @Order(1)
  void epochRowsAreImmutableIncreasingAndReadableOnlyByTheAuditRoles() throws Exception {
    try (Connection c = superuser(DB);
        Statement s = c.createStatement()) {
      assertThatThrownBy(() -> s.execute("UPDATE psc.audit_epoch SET target_cluster = 'x'"))
          .hasMessageContaining("psc:audit_epoch_immutable");
      assertThatThrownBy(() -> s.execute("DELETE FROM psc.audit_epoch"))
          .hasMessageContaining("psc:audit_epoch_immutable");
      assertThatThrownBy(() -> s.execute("TRUNCATE psc.audit_epoch CASCADE"))
          .hasMessageContaining("audit records are insert-only");
      try (ResultSet rs =
          s.executeQuery("SELECT created_at > now() - interval '1 hour' FROM psc.audit_epoch")) {
        assertThat(rs.next()).isTrue();
        assertThat(rs.getBoolean(1)).isTrue();
      }
    }
    try (Connection c = superuser(DB)) {
      c.setAutoCommit(false);
      try (Statement s = c.createStatement()) {
        String insert =
            "INSERT INTO psc.audit_epoch (epoch, restore_id, record_body_key, record_body_sha256,"
                + " restore_point, restore_event_time, next_xid_at_restore, tail_horizon,"
                + " target_cluster) VALUES (%d, '%s', 'restores/%s/body.json', repeat('d', 64),"
                + " %s, now(), '5', '5', 'c')";
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();
        s.execute("SAVEPOINT p");
        assertThatThrownBy(
                () -> s.execute(String.format(insert, 3, a, a, "now() + interval '1 h'")))
            .as("a restore point after the restore event")
            .isInstanceOf(SQLException.class);
        s.execute("ROLLBACK TO SAVEPOINT p");
        s.execute(String.format(insert, 3, a, a, "now()"));
        assertThatThrownBy(() -> s.execute(String.format(insert, 2, b, b, "now()")))
            .hasMessageContaining("psc:audit_epoch_not_increasing");
      } finally {
        c.rollback();
      }
    }
    for (String[] role :
        List.of(
            new String[] {"psc_app", "psc_app_local_only"},
            new String[] {"psc_owner", "psc_owner_local_only"})) {
      try (Connection c = DriverManager.getConnection(url(DB), role[0], role[1]);
          Statement s = c.createStatement()) {
        try (ResultSet rs = s.executeQuery("SELECT count(*) FROM psc.audit_epoch")) {
          rs.next();
          assertThat(rs.getLong(1)).as(role[0] + " sees no epochs (RLS)").isZero();
        } catch (SQLException denied) {
          assertThat(denied.getMessage()).contains("permission denied");
        }
        assertThatThrownBy(() ->
                s.execute(
                    "INSERT INTO psc.audit_epoch (epoch, restore_id, record_body_key,"
                        + " record_body_sha256, restore_point, restore_event_time,"
                        + " next_xid_at_restore, tail_horizon, target_cluster) VALUES (9,"
                        + " gen_random_uuid(), 'k', repeat('e', 64), now(), now(), '1', '1', 'c')"))
            .as(role[0])
            .isInstanceOf(SQLException.class);
      }
    }
  }

  @Test
  @Order(2)
  void batchingStopsUnlessTheServerIsTheEpochsTargetCluster() throws Exception {
    cluster(null);
    assertThat(batcher().runOnce().stopped()).as("an unset server identity").isTrue();
    cluster("cluster-b");
    AuditBatcher.Result other = batcher().runOnce();
    assertThat(other.stopped()).isTrue();
    assertThat(other.created()).isEmpty();
    cluster(TARGET);
    AuditBatcher.Result target = batcher().runOnce();
    assertThat(target.stopped()).isFalse();
    // The first batch of epoch 1 starts at the restore procedure's tail (increment A2).
    assertThat(target.created()).isEmpty();
  }

  @Test
  @Order(3)
  void olderEpochBatchesAreLeftToTheProcedure() throws Exception {
    String unanchored =
        "SELECT count(*) FROM psc.audit_batch WHERE epoch = 0 AND anchored_at IS NULL";
    assertThat(count(unanchored)).isEqualTo(1);
    batcher().runOnce();
    assertThat(count(unanchored)).as("the batcher anchors only the current epoch").isEqualTo(1);
    assertThat(batcher().anchorPendingOnly().anchored()).isEqualTo(1);
    assertThat(count(unanchored)).isZero();
  }

  @Test
  @Order(4)
  void onlyTheBatcherInsertsBatchesAndTheyTakeTheDeclaredEpoch() throws Exception {
    String insert =
        "INSERT INTO audit_batch (chain, batch_no, from_xid, to_xid, leaf_count,"
            + " merkle_root, prev_chained_root, chained_root, algorithm, anchor_key)"
            + " VALUES ('platform', 1, '1', '2', 1, repeat('a', 64), repeat('a', 64),"
            + " repeat('a', 64), 'psc-audit-v1', '%s')";
    try (Connection c = superuser(DB);
        Statement s = c.createStatement()) {
      s.execute("SET search_path = psc");
      assertThatThrownBy(() -> s.execute(String.format(insert, AnchorStore.key("platform", 1, 1))))
          .as("another role would read audit_epoch without a policy and get epoch 0")
          .hasMessageContaining("psc:audit_batch_role_not_allowed");
    }
    try (Connection c = audit()) {
      c.setAutoCommit(false);
      try (Statement s = c.createStatement()) {
        s.execute("SAVEPOINT p");
        assertThatThrownBy(
                () -> s.execute(String.format(insert, AnchorStore.key("platform", 0, 1))))
            .as("an epoch-0 key while epoch 1 is current")
            .hasMessageContaining("audit_batch_anchor_key_epoch");
        s.execute("ROLLBACK TO SAVEPOINT p");
        s.execute(String.format(insert, AnchorStore.key("platform", 1, 1)));
        try (ResultSet rs =
            s.executeQuery(
                "SELECT epoch, cut_at IS NOT NULL, restore_id FROM audit_batch"
                    + " WHERE chain = 'platform' AND epoch = 1")) {
          assertThat(rs.next()).isTrue();
          assertThat(rs.getLong(1)).isEqualTo(1);
          assertThat(rs.getBoolean(2)).isTrue();
          assertThat(rs.getObject(3)).isNull();
        }
      } finally {
        c.rollback();
      }
    }
  }

  @Test
  @Order(5)
  void theVerifierChecksEpochLinksAndNeverPassesAnUnverifiedBoundary() throws Exception {
    // The tenant chain's last epoch-0 batch: the first epoch-1 batch must start at its end and
    // chain from the epoch link over its root and the declared record's hash.
    long lastTo;
    String lastRoot;
    try (Connection c = superuser(DB);
        PreparedStatement s =
            c.prepareStatement(
                "SELECT to_xid::text, chained_root FROM psc.audit_batch WHERE chain = ?"
                    + " ORDER BY epoch DESC, batch_no DESC LIMIT 1")) {
      s.setString(1, tenantChain);
      try (ResultSet rs = s.executeQuery()) {
        assertThat(rs.next()).isTrue();
        lastTo = Long.parseLong(rs.getString(1));
        lastRoot = rs.getString(2);
      }
    }
    String link = AuditMerkle.epochLink(lastRoot, tenantChain, 1, BODY_SHA);
    try (Connection c = audit();
        PreparedStatement s =
            c.prepareStatement(
                "INSERT INTO audit_batch (chain, tenant_id, batch_no, from_xid, to_xid,"
                    + " leaf_count, merkle_root, prev_chained_root, chained_root, algorithm,"
                    + " anchor_key) VALUES (?, ?::uuid, 1, ?::xid8, ?::xid8, 1, repeat('a', 64),"
                    + " ?, repeat('a', 64), 'psc-audit-v1', ?)")) {
      s.setString(1, tenantChain);
      s.setString(2, tenantChain.substring("tenant:".length()));
      s.setString(3, Long.toString(lastTo));
      s.setString(4, Long.toString(lastTo + 1));
      s.setString(5, link);
      s.setString(6, AnchorStore.key(tenantChain, 1, 1));
      s.executeUpdate();
    }
    // The platform chain's first epoch-1 batch with a forged link and a gap.
    try (Connection c = audit();
        Statement s = c.createStatement()) {
      s.execute(
          "INSERT INTO audit_batch (chain, batch_no, from_xid, to_xid, leaf_count, merkle_root,"
              + " prev_chained_root, chained_root, algorithm, anchor_key) VALUES ('platform', 1,"
              + " '999999', '1000000', 1, repeat('a', 64), repeat('b', 64), repeat('a', 64),"
              + " 'psc-audit-v1', '"
              + AnchorStore.key("platform", 1, 1)
              + "')");
    }
    // A rogue owner forging a batch in an epoch that was never declared.
    try (Connection c = superuser(DB)) {
      c.setAutoCommit(false);
      try (Statement s = c.createStatement()) {
        s.execute("ALTER TABLE psc.audit_batch DISABLE TRIGGER USER");
        s.execute(
            "INSERT INTO psc.audit_batch (chain, epoch, batch_no, from_xid, to_xid, leaf_count,"
                + " merkle_root, prev_chained_root, chained_root, algorithm, anchor_key, cut_at)"
                + " VALUES ('platform', 5, 1, '1', '2', 1, repeat('a', 64), repeat('a', 64),"
                + " repeat('a', 64), 'psc-audit-v1', '"
                + AnchorStore.key("platform", 5, 1)
                + "', now())");
        s.execute("ALTER TABLE psc.audit_batch ENABLE TRIGGER USER");
      }
      c.commit();
    }
    AuditVerifier.Report report =
        new AuditVerifier(
                AuditEpochIntegrationTest::verifier,
                anchors,
                Duration.ofHours(1),
                Duration.ZERO,
                java.util.Optional.of(com.psc.core.audit.internal.restore.ApproverRegistry.empty()))
            .verify();
    assertThat(report.problems())
        .filteredOn(p -> p.chain().equals(tenantChain) && p.batchNo() == 1)
        .extracting(AuditVerifier.Problem::code)
        .doesNotContain("EPOCH_LINK_MISMATCH", "XID_RANGE_GAP", "CHAIN_LINK_BROKEN");
    assertThat(report.warnings())
        .extracting(AuditVerifier.Problem::code)
        .contains("UNVERIFIABLE_LOCALLY");
    assertThat(report.problems())
        .filteredOn(p -> p.chain().equals("platform"))
        .extracting(AuditVerifier.Problem::code)
        .contains("EPOCH_LINK_MISMATCH", "XID_RANGE_GAP", "BATCH_IN_UNKNOWN_EPOCH");
    // Epochs declared without a restore record (A2b): every boundary is a mismatch.
    assertThat(report.problems())
        .extracting(AuditVerifier.Problem::code)
        .contains("RESTORE_RECORD_MISSING");
    assertThat(report.verified()).isFalse();
    assertThat(report.complete()).isFalse();
    // Without an approver registry a database with declared epochs is not verified at all.
    org.assertj.core.api.Assertions.assertThatThrownBy(() ->
            new AuditVerifier(AuditEpochIntegrationTest::verifier, anchors, Duration.ofHours(1))
                .verify())
        .hasCauseInstanceOf(IllegalStateException.class);
  }
}
