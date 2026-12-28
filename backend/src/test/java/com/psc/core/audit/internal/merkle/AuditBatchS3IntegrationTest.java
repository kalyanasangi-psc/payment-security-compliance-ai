package com.psc.core.audit.internal.merkle;

import static com.psc.core.support.RdsLikePostgres.HOST;
import static com.psc.core.support.RdsLikePostgres.POSTGRES;
import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.read.ListAppender;
import com.psc.core.shared.persistence.AwsDatabase;
import com.psc.core.support.Containers;
import com.psc.core.support.Moto;
import com.psc.core.support.RdsLikePostgres;
import com.psc.core.support.TestCa;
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
import org.slf4j.LoggerFactory;
import org.testcontainers.postgresql.PostgreSQLContainer;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;

/**
 * The whole path with the real programs: audit records, the batcher program, anchors in the
 * emulator, the verifier program. In a database of its own, because the verifier checks all of it.
 */
class AuditBatchS3IntegrationTest {

  private static final String DB = "psc";
  private static final String ADMIN_DB = "postgres";
  private static final String FIRST = AnchorStore.key("platform", 1);

  private static S3Client s3;
  private String bucket;
  private final ByteArrayOutputStream out = new ByteArrayOutputStream();

  /** Stands for AWS's login: the test server knows one password, handed out per connection. */
  private String token = "psc_audit_local_only";

  private final List<String> logins = new ArrayList<>();
  private PostgreSQLContainer server = POSTGRES;

  @TempDir Path dir;
  private Path ca;

  @BeforeAll
  static void client() {
    s3 = AnchorBuckets.client();
  }

  @AfterAll
  static void close() {
    s3.close();
  }

  @BeforeEach
  void freshDatabaseAndBucket() throws SQLException {
    sql(ADMIN_DB, "DROP DATABASE IF EXISTS " + DB + " WITH (FORCE)");
    sql(ADMIN_DB, "CREATE DATABASE " + DB + " OWNER psc_owner");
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
    bucket = AnchorBuckets.create(s3, AnchorBuckets.DAYS);
    ca = RdsLikePostgres.CA.writeCertificatePem(dir, "ca");
  }

  private static String url(String db) {
    return RdsLikePostgres.adminUrl(db);
  }

  private static void sql(String db, String statement) throws SQLException {
    try (Connection c =
            DriverManager.getConnection(url(db), POSTGRES.getUsername(), POSTGRES.getPassword());
        Statement s = c.createStatement()) {
      s.execute(statement);
    }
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
            DriverManager.getConnection(url(DB), POSTGRES.getUsername(), POSTGRES.getPassword());
        Statement s = c.createStatement();
        ResultSet rs =
            s.executeQuery("SELECT count(*) FROM psc.audit_batch WHERE anchored_at IS NULL")) {
      rs.next();
      return rs.getLong(1);
    }
  }

  private Map<String, String> batcherSettings() {
    Map<String, String> env = AnchorBuckets.settings(bucket);
    env.put("PSC_DB_URL", RdsLikePostgres.url(HOST, DB, ca));
    env.put("PSC_AUDIT_BATCH_INTERVAL", "PT1S");
    return env;
  }

  private AwsDatabase.Access access() {
    return new AwsDatabase.Access(
        (database, user) -> {
          logins.add(user + "@" + database.host());
          return token;
        },
        RdsLikePostgres.transport(server));
  }

  /** One run: the program is told to stop before it starts, and finishes its first run. */
  private int batch(URI endpoint, Map<String, String> env, String... args) {
    out.reset();
    return AuditBatchMain.run(
        env,
        args,
        new PrintStream(out, true, StandardCharsets.UTF_8),
        AnchorBuckets.opener(false, endpoint),
        access(),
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
    env.put("PSC_DB_URL", RdsLikePostgres.url(HOST, DB, ca));
    env.put("PSC_DB_AUDIT_VERIFIER_PASSWORD", "psc_audit_verifier_local_only");
    env.put("PSC_AUDIT_CONFIRM_DELAY", "PT0S");
    return AuditVerifierMain.run(
        env,
        new PrintStream(out, true, StandardCharsets.UTF_8),
        opener,
        RdsLikePostgres.transport(server));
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
            "\"status\":\"verified\"",
            "\"database\":\"" + HOST + "\"",
            "\"bucket\":\"" + bucket + "\"",
            "\"lockDays\":\"30\"");
  }

  private void refused(Map<String, String> env, String why) throws Exception {
    assertThat(batch(Moto.endpoint(), env)).as(why).isEqualTo(2);
    assertThat(printed()).as(why).contains("\"status\":\"error\"").doesNotContain("local_only");
    assertThat(batch(Moto.endpoint(), env, "anchor-pending")).as(why).isEqualTo(2);
    assertThat(AnchorBuckets.batcher(s3, bucket).keys()).as(why).isEmpty();
  }

  /** The wrong database, for example a copy made for an investigation, must never be anchored. */
  @Test
  void onlyTheServerWithTheRightCertificateIsAnchored() throws Exception {
    event("one");
    Map<String, String> generation = batcherSettings();
    generation.put("PSC_DB_URL", RdsLikePostgres.url(HOST.replace("-g1.", "-g3."), DB, ca));
    refused(generation, "the certificate is for another generation");
    Map<String, String> issuer = batcherSettings();
    Path other = TestCa.create("psc-test-other").writeCertificatePem(dir, "other");
    issuer.put("PSC_DB_URL", RdsLikePostgres.url(HOST, DB, other));
    refused(issuer, "an unknown issuer");
    Map<String, String> noIssuer = batcherSettings();
    noIssuer.put("PSC_DB_URL", RdsLikePostgres.url(HOST, DB, dir.resolve("missing.pem")));
    refused(noIssuer, "no issuers");
    server = Containers.POSTGRES;
    refused(batcherSettings(), "a server without TLS");
  }

  @Test
  void theBatcherLogsInAnewForEveryConnectionAndTakesNoPassword() throws Exception {
    event("one");
    assertThat(batch()).isZero();
    assertThat(logins).hasSizeGreaterThan(1).containsOnly("psc_audit@" + HOST);
    bucket = AnchorBuckets.create(s3, AnchorBuckets.DAYS);
    for (String name : List.of("PSC_DB_AUDIT_PASSWORD", "PSC_AUDIT_CLUSTER_ID")) {
      Map<String, String> env = batcherSettings();
      env.put(name, "psc_audit_local_only");
      refused(env, name);
    }
    token = "refused_local_only";
    refused(batcherSettings(), "the login is refused");
  }

  /** After the start a refused login fails the run, and its token appears nowhere. */
  @Test
  void aLoginRefusedLaterFailsTheRunWithoutShowingTheToken() throws Exception {
    var log = new ListAppender<ILoggingEvent>();
    var logger = (Logger) LoggerFactory.getLogger("com.psc.core.audit");
    log.start();
    logger.addAppender(log);
    out.reset();
    try {
      int code =
          AuditBatchMain.run(
              batcherSettings(),
              new String[0],
              new PrintStream(out, true, StandardCharsets.UTF_8),
              AnchorBuckets.opener(false, Moto.endpoint()),
              new AwsDatabase.Access(
                  (database, user) -> {
                    logins.add(user);
                    return logins.size() == 1 ? token : "refused_local_only";
                  },
                  RdsLikePostgres.transport(server)),
              new CountDownLatch(0));
      assertThat(code).as("the program goes on").isZero();
    } finally {
      logger.detachAppender(log);
    }
    assertThat(printed()).contains("\"status\":\"error\"").doesNotContain("local_only");
    assertThat(log.list).isNotEmpty();
    for (ILoggingEvent e : log.list) {
      assertThat(e.getFormattedMessage() + ThrowableProxyUtil.asString(e.getThrowableProxy()))
          .doesNotContain("local_only");
    }
  }

  /** The address is the identity a restore record names; nothing the database says about itself. */
  @Test
  void batchingStopsUnlessTheEpochNamesThisAddress() throws Exception {
    event("one");
    String other = HOST.replace("-g1.", "-g2.");
    sql(DB, "ALTER DATABASE " + DB + " SET psc.cluster_id = '" + other + "'");
    declareEpoch(other);
    assertThat(batch()).isZero();
    assertThat(printed()).contains("\"status\":\"stopped\"", "\"created\":0");
    assertThat(AnchorBuckets.batcher(s3, bucket).keys()).isEmpty();
    sql(DB, "ALTER TABLE psc.audit_epoch DISABLE TRIGGER USER");
    sql(DB, "UPDATE psc.audit_epoch SET target_cluster = '" + HOST + "'");
    sql(DB, "ALTER TABLE psc.audit_epoch ENABLE TRIGGER USER");
    assertThat(batch()).isZero();
    assertThat(printed()).contains("\"created\":1", "\"anchored\":1").doesNotContain("stopped");
  }

  /**
   * The first restore of a cell: no epoch names the old address yet, but the generation shows it.
   */
  @Test
  void aRestoredDatabaseSealsNothingBeforeItsEpochIsDeclared() throws Exception {
    event("one");
    assertThat(batch()).isZero();
    event("two");
    sql(DB, "ALTER TABLE psc.audit_batch DISABLE TRIGGER USER");
    sql(DB, "UPDATE psc.audit_batch SET anchored_at = NULL");
    sql(DB, "ALTER TABLE psc.audit_batch ENABLE TRIGGER USER");
    Map<String, String> restored = batcherSettings();
    restored.put("PSC_DB_URL", RdsLikePostgres.url(RdsLikePostgres.RESTORED, DB, ca));
    assertThat(batch(Moto.endpoint(), restored)).isZero();
    assertThat(printed()).contains("\"status\":\"stopped\"", "\"created\":0");
    assertThat(unanchored()).isEqualTo(1);
    assertThat(batch(Moto.endpoint(), restored, "anchor-pending")).as(printed()).isZero();
    assertThat(printed()).contains("\"created\":0", "\"anchored\":1");
    assertThat(AnchorBuckets.batcher(s3, bucket).keys()).containsExactly(FIRST);
  }

  @Test
  void aRestoredDatabaseSealsAgainOnceItsEpochNamesIt() throws Exception {
    event("one");
    Map<String, String> restored = batcherSettings();
    restored.put("PSC_DB_URL", RdsLikePostgres.url(RdsLikePostgres.RESTORED, DB, ca));
    declareEpoch(RdsLikePostgres.RESTORED);
    assertThat(batch(Moto.endpoint(), restored)).isZero();
    assertThat(printed()).contains("\"created\":1", "\"anchored\":1").doesNotContain("stopped");
    event("two");
    assertThat(batch()).as("the old database").isZero();
    assertThat(printed()).contains("\"status\":\"stopped\"", "\"created\":0");
  }

  @Test
  void withoutALoginTokenNothingRuns() throws Exception {
    AwsDatabase.Tokens none =
        AwsDatabase.signed(() -> {
          throw SdkClientException.create("local_only");
        });
    assertThat(runWith(none)).isEqualTo(2);
    assertThat(printed()).contains("\"error\":\"SQLException\"").doesNotContain("local_only");
    out.reset();
    AwsDatabase.Tokens onlyFirst =
        (database, user) -> {
          logins.add(user);
          return logins.size() == 1 ? token : none.create(database, user);
        };
    assertThat(runWith(onlyFirst)).as("the program goes on").isZero();
    assertThat(printed()).contains("\"error\":\"SQLException\"").doesNotContain("local_only");
  }

  private int runWith(AwsDatabase.Tokens tokens) {
    return AuditBatchMain.run(
        batcherSettings(),
        new String[0],
        new PrintStream(out, true, StandardCharsets.UTF_8),
        AnchorBuckets.opener(false, Moto.endpoint()),
        new AwsDatabase.Access(tokens, RdsLikePostgres.transport(server)),
        new CountDownLatch(0));
  }

  private static void declareEpoch(String target) throws SQLException {
    sql(
        DB,
        "INSERT INTO psc.audit_epoch (epoch, restore_id, record_body_key, record_body_sha256,"
            + " restore_point, restore_event_time, next_xid_at_restore, tail_horizon,"
            + " target_cluster) VALUES (1, '1b2c3d4e-5f60-4718-9a2b-3c4d5e6f7081',"
            + " 'restores/1b2c3d4e-5f60-4718-9a2b-3c4d5e6f7081/body.json', repeat('c', 64),"
            + " now() - interval '1 hour', now() - interval '10 minutes', '1000', '1000', '"
            + target
            + "')");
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
    declareEpoch("x");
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
            DriverManager.getConnection(url(DB), POSTGRES.getUsername(), POSTGRES.getPassword());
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
    bucket = "psc-cell-1-dev-audit-anchors-none";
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
    Map<String, String> plain = batcherSettings();
    plain.put("PSC_DB_URL", url(DB));
    for (Map<String, String> env : List.of(otherUser, noStore, interval, userInUrl, plain)) {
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
    env.put("PSC_DB_URL", url(DB));
    env.put("PSC_DB_AUDIT_PASSWORD", "psc_audit_local_only");
    event("one");
    for (String cluster : List.of("prod-eu-1", "")) {
      sql(DB, "ALTER DATABASE " + DB + " SET psc.cluster_id = '" + cluster + "'");
      assertThat(localRun(env)).isEqualTo(2);
    }
    sql(DB, "ALTER DATABASE " + DB + " SET psc.cluster_id = 'test-batch'");
    assertThat(localRun(env)).isZero();
    assertThat(logins).as("no AWS login").isEmpty();
    assertThat(new LocalAnchorStore(dir).keys()).containsExactly(FIRST);
  }

  private int localRun(Map<String, String> env) {
    return AuditBatchMain.run(
        env,
        new String[0],
        new PrintStream(out, true, StandardCharsets.UTF_8),
        AnchorStores::forBatcher,
        access(),
        new CountDownLatch(0));
  }
}
