package com.psc.core.audit.internal.merkle;

import static org.assertj.core.api.Assertions.assertThat;

import com.psc.core.support.Containers;
import com.psc.core.support.Moto;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;

/**
 * The whole path with the real programs: audit records, the batcher program, anchors in the
 * emulator, the verifier program. In a database of its own, because the verifier checks all of it.
 */
class AuditBatchS3IntegrationTest {

  private static final String DB = "psc_batch_s3";
  private static final String CLUSTER = "dev-eu-1";
  private static final String FIRST = AnchorStore.key("platform", 1);

  private static S3Client s3;
  private String bucket;
  private final ByteArrayOutputStream out = new ByteArrayOutputStream();

  @TempDir Path dir;

  @BeforeAll
  static void client() {
    s3 = AnchorBuckets.client();
  }

  @AfterAll
  static void close() throws SQLException {
    s3.close();
    serverCluster(null);
    sql("psc", "DROP DATABASE IF EXISTS " + DB);
  }

  @BeforeEach
  void freshDatabaseAndBucket() throws SQLException {
    sql("psc", "DROP DATABASE IF EXISTS " + DB);
    sql("psc", "CREATE DATABASE " + DB + " OWNER psc_owner");
    sql(DB, "REVOKE ALL ON SCHEMA public FROM PUBLIC");
    sql(DB, "CREATE SCHEMA psc AUTHORIZATION psc_owner");
    sql(
        DB,
        "GRANT USAGE ON SCHEMA psc TO psc_app, psc_pack_admin, psc_audit, psc_audit_verifier,"
            + " psc_audit_restore, psc_admin");
    Flyway.configure()
        .dataSource(url(DB), "psc_owner", "psc_owner_local_only")
        .schemas("psc")
        .defaultSchema("psc")
        .createSchemas(false)
        .locations("classpath:db/migration")
        .load()
        .migrate();
    serverCluster(CLUSTER);
    bucket = AnchorBuckets.create(s3, AnchorBuckets.DAYS);
  }

  private static String url(String db) {
    return Containers.jdbcUrl().replaceAll("/psc$", "/" + db);
  }

  private static void sql(String db, String statement) throws SQLException {
    try (Connection c =
            DriverManager.getConnection(
                url(db), Containers.POSTGRES.getUsername(), Containers.POSTGRES.getPassword());
        Statement s = c.createStatement()) {
      s.execute(statement);
    }
  }

  /** The setting of the whole server, as a parameter group makes it; null removes it. */
  private static void serverCluster(String id) throws SQLException {
    sql(
        "psc",
        id == null
            ? "ALTER SYSTEM RESET psc.cluster_id"
            : "ALTER SYSTEM SET psc.cluster_id = '" + id + "'");
    sql("psc", "SELECT pg_reload_conf()");
    String expected = id == null ? "" : id;
    for (int i = 0; i < 100; i++) {
      try (Connection c =
              DriverManager.getConnection(
                  url("psc"),
                  Containers.POSTGRES.getUsername(),
                  Containers.POSTGRES.getPassword());
          Statement s = c.createStatement();
          ResultSet rs =
              s.executeQuery("SELECT coalesce(current_setting('psc.cluster_id', true), '')")) {
        rs.next();
        if (expected.equals(rs.getString(1))) {
          return;
        }
        Thread.sleep(50);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new SQLException(e);
      }
    }
    throw new SQLException("the server did not take the setting");
  }

  private static void event(String action) throws SQLException {
    sql(
        DB,
        "INSERT INTO psc.platform_audit_event (action, outcome) VALUES ('"
            + action
            + "', 'success')");
  }

  private static long unanchored() throws SQLException {
    try (Connection c =
            DriverManager.getConnection(
                url(DB), Containers.POSTGRES.getUsername(), Containers.POSTGRES.getPassword());
        Statement s = c.createStatement();
        ResultSet rs =
            s.executeQuery("SELECT count(*) FROM psc.audit_batch WHERE anchored_at IS NULL")) {
      rs.next();
      return rs.getLong(1);
    }
  }

  private Map<String, String> batcherSettings() {
    Map<String, String> env = AnchorBuckets.settings(bucket);
    env.put("PSC_DB_URL", url(DB));
    env.put("PSC_DB_AUDIT_PASSWORD", "psc_audit_local_only");
    env.put("PSC_AUDIT_BATCH_INTERVAL", "PT1S");
    env.put("PSC_AUDIT_CLUSTER_ID", CLUSTER);
    return env;
  }

  /** One run: the program is told to stop before it starts, and finishes its first run. */
  private int batch(URI endpoint, Map<String, String> env, String... args) {
    out.reset();
    return AuditBatchMain.run(
        env,
        args,
        new PrintStream(out, true, StandardCharsets.UTF_8),
        AnchorBuckets.opener(false, endpoint),
        new CountDownLatch(0));
  }

  private int batch(String... args) {
    return batch(Moto.endpoint(), batcherSettings(), args);
  }

  private int verify() {
    return verify(AnchorBuckets.opener(true, Moto.endpoint()));
  }

  private int verify(AnchorStores.Opener opener) {
    out.reset();
    Map<String, String> env = AnchorBuckets.settings(bucket);
    env.put("PSC_DB_URL", url(DB));
    env.put("PSC_DB_AUDIT_VERIFIER_PASSWORD", "psc_audit_verifier_local_only");
    env.put("PSC_AUDIT_CONFIRM_DELAY", "PT0S");
    return AuditVerifierMain.run(env, new PrintStream(out, true, StandardCharsets.UTF_8), opener);
  }

  private String printed() {
    return out.toString(StandardCharsets.UTF_8);
  }

  @Test
  void recordsAreSealedAnchoredAndVerified() throws Exception {
    event("one");
    assertThat(batch()).isZero();
    assertThat(printed())
        .contains("\"tool\":\"audit-batcher\",\"status\":\"ok\"", "\"anchored\":1")
        .hasLineCount(1);
    event("two");
    assertThat(batch()).isZero();
    assertThat(unanchored()).isZero();
    assertThat(AnchorBuckets.batcher(s3, bucket).keys())
        .containsExactly(FIRST, AnchorStore.key("platform", 2));
    assertThat(verify()).as(printed()).isZero();
    assertThat(printed())
        .contains(
            "\"status\":\"verified\"", "\"bucket\":\"" + bucket + "\"", "\"lockDays\":\"30\"");
  }

  /** The wrong database, for example a copy made for an investigation, must never be anchored. */
  @Test
  void onlyTheExpectedClusterIsAnchored() throws Exception {
    event("one");
    for (String cluster : List.of("dev-eu-2", "local-x", "")) {
      serverCluster(cluster);
      assertThat(batch()).as(cluster).isEqualTo(2);
      assertThat(batch("anchor-pending")).as(cluster).isEqualTo(2);
    }
    // A copy brings its database settings along, so they prove nothing.
    sql(DB, "ALTER DATABASE " + DB + " SET psc.cluster_id = '" + CLUSTER + "'");
    assertThat(batch()).as("set in the database").isEqualTo(2);
    sql(DB, "ALTER DATABASE " + DB + " RESET psc.cluster_id");
    serverCluster("local-x");
    Map<String, String> env = batcherSettings();
    env.put("PSC_AUDIT_CLUSTER_ID", "local-x");
    assertThat(batch(Moto.endpoint(), env)).as("a local database and S3").isEqualTo(2);
    env.remove("PSC_AUDIT_CLUSTER_ID");
    assertThat(batch(Moto.endpoint(), env)).isEqualTo(2);
    assertThat(AnchorBuckets.batcher(s3, bucket).keys()).isEmpty();
  }

  @Test
  void aFailureNeverHidesWhatTheVerifierFoundBefore() throws Exception {
    event("one");
    batch();
    event("two");
    batch();
    AnchorStore real = AnchorBuckets.verifier(s3, bucket, "GOVERNANCE", AnchorBuckets.DAYS);
    assertThat(verify(env -> new Broken(real, null))).as("nothing found").isEqualTo(2);
    assertThat(printed()).contains("\"incomplete\":true", "\"status\":\"error\"");

    sql(DB, "ALTER TABLE psc.audit_batch DISABLE TRIGGER USER");
    sql(DB, "UPDATE psc.audit_batch SET merkle_root = repeat('a', 64) WHERE batch_no = 2");
    sql(DB, "ALTER TABLE psc.audit_batch ENABLE TRIGGER USER");
    assertThat(verify(env -> new Broken(real, FIRST))).isEqualTo(1);
    assertThat(printed()).contains("ANCHOR_INVALID", "MERKLE_ROOT_MISMATCH", "\"incomplete\":true");
  }

  @Test
  void anUnexpectedErrorKeepsTheFindingsToo() throws Exception {
    event("one");
    batch();
    sql(DB, "ALTER TABLE psc.audit_batch DISABLE TRIGGER USER");
    sql(DB, "UPDATE psc.audit_batch SET merkle_root = repeat('a', 64)");
    sql(DB, "ALTER TABLE psc.audit_batch ENABLE TRIGGER USER");
    // A declared epoch without an approver registry ends the verification with an unchecked error.
    sql(
        DB,
        "INSERT INTO psc.audit_epoch (epoch, restore_id, record_body_key, record_body_sha256,"
            + " restore_point, restore_event_time, next_xid_at_restore, tail_horizon,"
            + " target_cluster) VALUES (1, '1b2c3d4e-5f60-4718-9a2b-3c4d5e6f7081',"
            + " 'restores/1b2c3d4e-5f60-4718-9a2b-3c4d5e6f7081/body.json', repeat('c', 64),"
            + " now() - interval '1 hour', now() - interval '10 minutes', '1000', '1000', 'x')");
    byte[] same = AnchorBuckets.batcher(s3, bucket).get(FIRST).orElseThrow();
    s3.putObject(b -> b.bucket(bucket).key(FIRST), RequestBody.fromBytes(same));
    assertThat(verify()).isEqualTo(1);
    assertThat(printed())
        .contains("MERKLE_ROOT_MISMATCH", "ANCHOR_VERSIONED", "\"incomplete\":true");
  }

  /** A restore record nobody can read must not switch off the checks that come after it. */
  @Test
  void anOversizedRestoreRecordDoesNotStopTheOtherChecks() throws Exception {
    event("one");
    batch();
    event("two");
    batch();
    String body = "restores/1b2c3d4e-5f60-4718-9a2b-3c4d5e6f7081/body.json";
    s3.putObject(
        b -> b.bucket(bucket).key(body),
        RequestBody.fromBytes(new byte[S3AnchorStore.MAX_BYTES + 1]));
    s3.deleteObject(b -> b.bucket(bucket).key(FIRST));
    String planted = AnchorStore.key("platform", 9);
    AnchorBuckets.batcher(s3, bucket).putIfAbsent(planted, new byte[] {1});
    s3.putObject(
        b -> b.bucket(bucket).key(AnchorStore.key("platform", 2)),
        RequestBody.fromBytes(new byte[S3AnchorStore.MAX_BYTES + 1]));
    assertThat(verify()).isEqualTo(1);
    assertThat(printed())
        .contains(
            "RESTORE_RECORD_UNBOUND", "ANCHOR_INVALID", "ANCHOR_VERSIONED", "BATCH_ROW_MISSING")
        .doesNotContain("incomplete");
  }

  /** Fails at the end of a verification, and holds an oversized object at {@code invalid}. */
  private record Broken(AnchorStore store, String invalid) implements AnchorStore {
    @Override
    public Put putIfAbsent(String key, byte[] content) throws IOException {
      return store.putIfAbsent(key, content);
    }

    @Override
    public Optional<byte[]> get(String key) throws IOException {
      if (key.equals(invalid)) {
        throw new InvalidObject();
      }
      return store.get(key);
    }

    @Override
    public List<String> keys() throws IOException {
      return store.keys();
    }

    @Override
    public List<Weakness> weaknesses() throws IOException {
      throw new IOException("503");
    }
  }

  // ---------- The program itself, as a process of its own ----------

  private Process start(String cluster, String... args) throws Exception {
    sql(DB, "ALTER DATABASE " + DB + " SET psc.cluster_id = '" + cluster + "'");
    List<String> command =
        new ArrayList<>(
            List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp",
                System.getProperty("java.class.path"),
                AuditBatchMain.class.getName()));
    command.addAll(List.of(args));
    ProcessBuilder builder = new ProcessBuilder(command);
    builder.environment().clear();
    builder
        .environment()
        .putAll(
            Map.of(
                "PSC_DB_URL",
                url(DB),
                "PSC_DB_AUDIT_PASSWORD",
                "psc_audit_local_only",
                "PSC_AUDIT_ANCHOR_STORE",
                "local",
                "PSC_AUDIT_ANCHOR_DIR",
                Files.createDirectories(dir.resolve("a")).toString()));
    return builder
        .redirectOutput(dir.resolve("out").toFile())
        .redirectError(dir.resolve("err").toFile())
        .start();
  }

  private String lines() throws IOException {
    return Files.readString(dir.resolve("out"));
  }

  private static void await(Callable<Boolean> condition) throws Exception {
    for (int i = 0; i < 300; i++) {
      if (condition.call()) {
        return;
      }
      Thread.sleep(100);
    }
    throw new AssertionError("timed out");
  }

  @Test
  void theProgramEndsWithItsExitCode() throws Exception {
    event("one");
    Process done = start("test-batch", "anchor-pending");
    assertThat(done.waitFor(30, TimeUnit.SECONDS)).isTrue();
    assertThat(done.exitValue()).as(lines()).isZero();
    assertThat(lines()).hasLineCount(1).contains("\"status\":\"ok\"");
    Process refused = start("prod-eu-1");
    assertThat(refused.waitFor(30, TimeUnit.SECONDS)).isTrue();
    assertThat(refused.exitValue()).isEqualTo(2);
  }

  @Test
  void aStopIsPromptBetweenRunsAndWaitsForARunInProgress() throws Exception {
    event("one");
    Process idle = start("test-batch");
    await(() -> lines().contains("\"anchored\":1"));
    idle.destroy();
    assertThat(idle.waitFor(10, TimeUnit.SECONDS)).as("stopped between two runs").isTrue();

    event("two");
    Process busy;
    try (Connection c =
            DriverManager.getConnection(
                url(DB), Containers.POSTGRES.getUsername(), Containers.POSTGRES.getPassword());
        Statement s = c.createStatement()) {
      c.setAutoCommit(false);
      s.execute("LOCK TABLE psc.audit_batch IN ACCESS EXCLUSIVE MODE");
      busy = start("test-batch");
      await(() -> {
        try (ResultSet rs =
            s.executeQuery(
                "SELECT count(*) FROM pg_locks WHERE NOT granted"
                    + " AND relation = 'psc.audit_batch'::regclass")) {
          rs.next();
          return rs.getInt(1) > 0;
        }
      });
      busy.destroy();
      assertThat(busy.waitFor(2, TimeUnit.SECONDS)).as("still in its run").isFalse();
      c.rollback();
    }
    assertThat(busy.waitFor(20, TimeUnit.SECONDS)).isTrue();
    assertThat(lines()).hasLineCount(1).contains("\"anchored\":1");
    assertThat(unanchored()).isZero();
  }

  @Test
  void hiddenRepeatedAndWeaklyLockedAnchorsAreMismatches() throws Exception {
    event("one");
    batch();
    s3.deleteObject(b -> b.bucket(bucket).key(FIRST));
    assertThat(verify()).isEqualTo(1);
    assertThat(printed()).contains("ANCHOR_VERSIONED", "ANCHOR_MISSING");

    bucket = AnchorBuckets.create(s3, AnchorBuckets.DAYS);
    sql(DB, "ALTER TABLE psc.audit_batch DISABLE TRIGGER USER");
    sql(DB, "UPDATE psc.audit_batch SET anchored_at = NULL");
    sql(DB, "ALTER TABLE psc.audit_batch ENABLE TRIGGER USER");
    assertThat(batch()).isZero();
    assertThat(verify()).as("the same batch in a new bucket").isZero();
    byte[] same = AnchorBuckets.batcher(s3, bucket).get(FIRST).orElseThrow();
    s3.putObject(b -> b.bucket(bucket).key(FIRST), RequestBody.fromBytes(same));
    assertThat(verify()).as("written twice, with the same content").isEqualTo(1);
    assertThat(printed()).contains("ANCHOR_VERSIONED").doesNotContain("ANCHOR_MISMATCH");

    bucket = AnchorBuckets.create(s3, AnchorBuckets.DAYS - 1);
    AnchorBuckets.batcher(s3, bucket).putIfAbsent(FIRST, same);
    assertThat(verify()).as("locked for a day less").isEqualTo(1);
    assertThat(printed()).contains("ANCHOR_LOCK_WEAK").doesNotContain("ANCHOR_VERSIONED");
  }

  /** The fence: the bucket policy refuses anchors, and reading still works. */
  @Test
  void aRefusedWriteLeavesTheBatchUnanchoredUntilTheFenceIsLifted() throws Exception {
    HttpServer fenced =
        HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    fenced.createContext(
        "/",
        exchange -> {
          try (exchange) {
            exchange.getRequestBody().readAllBytes();
            boolean list =
                String.valueOf(exchange.getRequestURI().getQuery()).contains("list-type");
            boolean put = "PUT".equals(exchange.getRequestMethod());
            byte[] body =
                (list
                        ? "<ListBucketResult><IsTruncated>false</IsTruncated></ListBucketResult>"
                        : "<Error><Code>"
                            + (put ? "AccessDenied" : "NoSuchKey")
                            + "</Code></Error>")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(list ? 200 : put ? 403 : 404, body.length);
            exchange.getResponseBody().write(body);
          }
        });
    fenced.start();
    URI behindFence = URI.create("http://127.0.0.1:" + fenced.getAddress().getPort());
    try {
      event("one");
      assertThat(batch(behindFence, batcherSettings())).isZero();
      assertThat(printed()).contains("\"status\":\"attention\"", "\"anchored\":0");
      assertThat(unanchored()).isEqualTo(1);
      assertThat(batch(behindFence, batcherSettings(), "anchor-pending")).isEqualTo(1);
      assertThat(unanchored()).isEqualTo(1);
    } finally {
      fenced.stop(0);
    }
    event("two");
    assertThat(batch("anchor-pending")).isZero();
    assertThat(printed()).contains("\"created\":0", "\"anchored\":1");
    assertThat(unanchored()).isZero();
    assertThat(batch()).isZero();
    assertThat(verify()).as(printed()).isZero();
  }

  @Test
  void aStoreThatCannotBeReadSealsNothing() throws Exception {
    event("one");
    bucket = "psc-test-no-such-bucket";
    assertThat(batch()).isZero();
    assertThat(printed()).contains("\"status\":\"attention\"", "\"created\":0");
  }

  @Test
  void wrongSettingsEndTheProgram() throws Exception {
    Map<String, String> otherUser = batcherSettings();
    otherUser.put("PSC_DB_AUDIT_USER", "psc_app");
    Map<String, String> noStore = batcherSettings();
    noStore.remove("PSC_AUDIT_ANCHOR_STORE");
    Map<String, String> interval = batcherSettings();
    interval.put("PSC_AUDIT_BATCH_INTERVAL", "PT0S");
    Map<String, String> userInUrl = batcherSettings();
    userInUrl.put("PSC_DB_URL", url(DB) + "?user=psc_owner&password=psc_owner_local_only");
    for (Map<String, String> env : List.of(otherUser, noStore, interval, userInUrl)) {
      assertThat(batch(Moto.endpoint(), env)).isEqualTo(2);
      assertThat(printed()).contains("\"status\":\"error\"").doesNotContain("local_only");
    }
    assertThat(batch("delete-everything")).isEqualTo(2);
  }

  @Test
  void localAnchorsNeedALocalDatabase() throws Exception {
    Map<String, String> env = new HashMap<>(batcherSettings());
    env.keySet().removeIf(k -> k.startsWith("PSC_AUDIT_ANCHOR_"));
    env.put("PSC_AUDIT_ANCHOR_STORE", "local");
    env.put("PSC_AUDIT_ANCHOR_DIR", dir.toString());
    event("one");
    for (String cluster : List.of("prod-eu-1", "")) {
      sql(DB, "ALTER DATABASE " + DB + " SET psc.cluster_id = '" + cluster + "'");
      assertThat(localRun(env)).isEqualTo(2);
    }
    sql(DB, "ALTER DATABASE " + DB + " SET psc.cluster_id = 'test-batch'");
    assertThat(localRun(env)).isZero();
    assertThat(new LocalAnchorStore(dir).keys()).containsExactly(FIRST);
  }

  private int localRun(Map<String, String> env) {
    return AuditBatchMain.run(
        env,
        new String[0],
        new PrintStream(out, true, StandardCharsets.UTF_8),
        AnchorStores::forBatcher,
        new CountDownLatch(0));
  }
}
