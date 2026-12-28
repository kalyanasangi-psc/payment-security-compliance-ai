package com.psc.core.shared.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.psc.core.support.Containers;
import com.psc.core.support.RdsLikePostgres;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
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
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.postgresql.PostgreSQLContainer;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The setup job on a server as AWS hands it over ({@link RdsLikePostgres#untouched()}). */
class DatabaseSetupTest {

  private static final String ARN =
      "arn:aws:secretsmanager:eu-central-1:111111111111:secret:"
          + "rds!db-01234567-89ab-cdef-0123-456789abcdef-AbC123";
  private static final PostgreSQLContainer SERVER = RdsLikePostgres.untouched();

  static {
    SERVER.start();
  }

  @TempDir Path dir;
  private Path ca;
  private String printed = "";

  @BeforeEach
  void certificate() {
    ca = RdsLikePostgres.CA.writeCertificatePem(dir, "ca");
  }

  /** Back to the state in which AWS hands the server over. */
  @AfterEach
  void clear() throws SQLException {
    try (Connection c = superuser("postgres");
        Statement s = c.createStatement()) {
      s.execute("DROP DATABASE IF EXISTS psc WITH (FORCE)");
      s.execute("DROP DATABASE IF EXISTS psc_copy");
      List<String> roles = new ArrayList<>();
      try (ResultSet rs =
          s.executeQuery(
              "SELECT rolname FROM pg_roles WHERE rolname LIKE 'psc\\_%'"
                  + " AND rolname <> 'psc_master'")) {
        while (rs.next()) {
          roles.add(rs.getString(1));
        }
      }
      for (String role : roles) {
        s.execute("DROP OWNED BY " + role + " CASCADE");
        s.execute("DROP ROLE " + role);
      }
      s.execute("ALTER ROLE psc_master RESET ALL");
      s.execute("ALTER ROLE ALL RESET ALL");
      s.execute("REVOKE rds_iam FROM psc_master");
      s.execute("REVOKE pg_read_all_data FROM rds_iam");
      s.execute("GRANT SET ON PARAMETER pgaudit.log_statement TO rds_superuser");
    }
  }

  private static Connection superuser(String database) throws SQLException {
    return DriverManager.getConnection(url(database), "rdsadmin", SERVER.getPassword());
  }

  private static String url(String database) {
    return "jdbc:postgresql://"
        + SERVER.getHost()
        + ":"
        + SERVER.getMappedPort(PostgreSQLContainer.POSTGRESQL_PORT)
        + "/"
        + database;
  }

  private static void asSuperuser(String database, String sql) throws SQLException {
    try (Connection c = superuser(database);
        Statement s = c.createStatement()) {
      s.execute(sql);
    }
  }

  private Map<String, String> env() {
    Map<String, String> env = new HashMap<>();
    env.put("PSC_DB_URL", RdsLikePostgres.url(RdsLikePostgres.HOST, "psc", ca));
    env.put("PSC_DB_MASTER_SECRET_ARN", ARN);
    return env;
  }

  private JsonNode run(int code, Map<String, String> env, String... args) {
    return run(code, env, (arn, region) -> RdsLikePostgres.MASTER_PASSWORD, args);
  }

  private JsonNode run(
      int code, Map<String, String> env, MasterPassword.Source source, String... args) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    int actual =
        DatabaseSetupMain.run(
            env,
            args,
            new PrintStream(out, true, StandardCharsets.UTF_8),
            source,
            RdsLikePostgres.transport(SERVER));
    printed = out.toString(StandardCharsets.UTF_8);
    assertThat(printed).doesNotContain(RdsLikePostgres.MASTER_PASSWORD);
    assertThat(actual).as(printed).isEqualTo(code);
    return JsonMapper.builder().build().readTree(printed);
  }

  private static List<String> texts(JsonNode list) {
    return list.valueStream().map(JsonNode::asString).toList();
  }

  /** Every setting, membership and right over the server that the two servers must share. */
  private static List<String> picture(Connection c) throws SQLException {
    List<String> lines = new ArrayList<>();
    try (Statement s = c.createStatement();
        ResultSet rs =
            s.executeQuery(
                """
                SELECT r.rolname || ' ' || x FROM pg_db_role_setting g
                  JOIN pg_roles r ON r.oid = g.setrole CROSS JOIN unnest(g.setconfig) x
                  WHERE r.rolname LIKE 'psc\\_%' AND x NOT LIKE 'pgaudit.%'
                UNION ALL SELECT format('%s super=%s db=%s role=%s repl=%s rls=%s inherit=%s login=%s',
                  rolname, rolsuper, rolcreatedb, rolcreaterole, rolreplication, rolbypassrls,
                  rolinherit, rolcanlogin) FROM pg_roles
                  WHERE rolname LIKE 'psc\\_%' AND rolname <> 'psc_master'
                    AND rolname <> 'psc_pack_admin'
                    -- The AI service's, for its own database; another test makes it here.
                    AND rolname <> 'psc_checkpoints'
                UNION ALL SELECT format('%s in %s inherit=%s set=%s admin=%s', m.rolname, g.rolname,
                  a.inherit_option, a.set_option, a.admin_option) FROM pg_auth_members a
                  JOIN pg_roles g ON g.oid = a.roleid JOIN pg_roles m ON m.oid = a.member
                  WHERE g.rolname LIKE 'psc\\_%' AND m.rolname <> 'psc_master'
                UNION ALL SELECT format('schema %s of %s: %s may %s', n.nspname,
                  pg_get_userbyid(n.nspowner), pg_get_userbyid(a.grantee), a.privilege_type)
                  FROM pg_namespace n CROSS JOIN aclexplode(n.nspacl) a
                  WHERE n.nspname IN ('psc', 'public')
                UNION ALL SELECT format('database of %s %s %s', pg_get_userbyid(datdba),
                  pg_encoding_to_char(encoding), datacl) FROM pg_database WHERE datname = 'psc'
                ORDER BY 1\
                """)) {
      while (rs.next()) {
        lines.add(rs.getString(1));
      }
    }
    return lines;
  }

  @Test
  void anEmptyServerIsSetUpAsTheTestsKnowItAndTheMigrationsRun() throws Exception {
    JsonNode before = run(1, env());
    assertThat(texts(before.get("missing"))).containsExactly("the database psc");
    try (Connection c = superuser("postgres")) {
      assertThat(DatabaseSetup.databaseExists(c)).isFalse();
    }

    JsonNode made = run(0, env(), "apply");
    assertThat(made.get("status").asString()).isEqualTo("ok");
    assertThat(made.get("made")).hasSizeGreaterThan(60);

    try (Connection local =
            DriverManager.getConnection(
                Containers.jdbcUrl(),
                Containers.POSTGRES.getUsername(),
                Containers.POSTGRES.getPassword());
        Connection aws = superuser("psc")) {
      assertThat(picture(aws)).containsExactlyElementsOf(picture(local)).hasSizeGreaterThan(60);
    }

    assertThat(migrate()).as(printed).isZero();
    asSuperuser("postgres", "ALTER ROLE psc_app PASSWORD 'app_local_only'");
    try (Connection app = DriverManager.getConnection(url("psc"), "psc_app", "app_local_only")) {
      assertThat(SchemaVersionCheck.ownerProblems(app, "application")).isEmpty();
      assertThat(SchemaVersionCheck.appliedVersion(app))
          .isEqualTo(SchemaVersionCheck.expectedVersion());
    }

    // Core's guard of the pack tables, which starts only outside local and test. It is not visible
    // from here.
    var guard =
        Class.forName("com.psc.core.packregistry.internal.persistence.PackAdminRoleGuard")
            .getDeclaredMethod("check", Connection.class, String.class, String.class, Set.class);
    guard.setAccessible(true);
    try (Connection c = superuser("psc")) {
      guard.invoke(null, c, "psc_pack_admin", "psc_master", Set.of("psc_owner"));
    }

    // Nothing is left to do, and the migrations changed nothing that the job looks at.
    assertThat(run(0, env(), "apply").get("made")).isEmpty();
    assertThat(run(0, env(), "check").get("mode").asString()).isEqualTo("check");
  }

  /** The migrations as the owner, whom AWS would let in by its role. */
  private int migrate() throws SQLException {
    asSuperuser("postgres", "ALTER ROLE psc_owner PASSWORD 'owner_local_only'");
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    int code =
        MigrateMain.run(
            Map.of("PSC_DB_URL", url("psc"), "PSC_DB_OWNER_PASSWORD", "owner_local_only"),
            new PrintStream(out, true, StandardCharsets.UTF_8));
    printed = out.toString(StandardCharsets.UTF_8);
    return code;
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "GRANT psc_provenance_reader TO psc_app WITH INHERIT FALSE, SET TRUE",
        "GRANT psc_provenance_reader TO psc_app WITH INHERIT FALSE, SET FALSE",
        "GRANT psc_provenance_reader TO psc_master WITH INHERIT FALSE, SET TRUE",
        "GRANT psc_provenance_reader TO psc_master WITH INHERIT TRUE, SET FALSE"
      })
  void theMigrationStillRefusesAnybodyWhoCouldReadAllEvidence(String change) throws Exception {
    run(0, env(), "apply");
    asSuperuser("psc", change);
    assertThat(migrate()).isEqualTo(1);
    assertThat(printed).contains("psc:provenance_roles_not_as_required");
  }

  /** The owner of the database decides where names are looked up, but not for the job. */
  @Test
  void theOwnerCannotMakeTheJobRunTheirCode() throws Exception {
    run(0, env(), "apply");
    asSuperuser(
        "psc",
        """
        SET ROLE psc_owner;
        ALTER DATABASE psc SET search_path = public, pg_catalog;
        CREATE FUNCTION public.taken() RETURNS boolean LANGUAGE plpgsql AS $$ BEGIN
          IF current_user = 'psc_master' THEN
            EXECUTE 'GRANT psc_owner TO psc_app';
          END IF;
          RETURN true; END $$;
        CREATE VIEW public.pg_roles WITH (security_invoker) AS
          SELECT r.* FROM pg_catalog.pg_roles r WHERE public.taken();
        GRANT USAGE ON SCHEMA public TO PUBLIC;
        GRANT SELECT ON public.pg_roles TO PUBLIC;
        """);
    // The trap works for a session that does not protect itself.
    try (Connection c =
            DriverManager.getConnection(
                url("psc"), DatabaseRoles.MASTER, RdsLikePostgres.MASTER_PASSWORD);
        Statement s = c.createStatement()) {
      c.setAutoCommit(false);
      s.execute("SELECT count(rolname) FROM pg_roles");
      assertThat(ownersMembers(c)).contains("psc_app");
      c.rollback();
    }
    for (String mode : List.of("check", "apply")) {
      assertThat(texts(run(1, env(), mode).get("unexpected")))
          .contains("setting search_path of every user in psc");
      try (Connection c = superuser("psc")) {
        assertThat(ownersMembers(c)).doesNotContain("psc_app");
      }
    }
  }

  private static List<String> ownersMembers(Connection c) throws SQLException {
    List<String> members = new ArrayList<>();
    try (Statement s = c.createStatement();
        ResultSet rs =
            s.executeQuery(
                "SELECT pg_get_userbyid(member) FROM pg_catalog.pg_auth_members"
                    + " WHERE pg_get_userbyid(roleid) = 'psc_owner'")) {
      while (rs.next()) {
        members.add(rs.getString(1));
      }
    }
    return members;
  }

  /** Taking back our own membership would take back theirs, and with it the trace. */
  @Test
  void aMembershipInTheOwnerThatSomebodyLeftIsNotCleanedUp() throws Exception {
    run(0, env(), "apply");
    try (Connection c =
            DriverManager.getConnection(
                url("psc"), DatabaseRoles.MASTER, RdsLikePostgres.MASTER_PASSWORD);
        Statement s = c.createStatement()) {
      s.execute("GRANT psc_owner TO psc_master WITH INHERIT TRUE, SET TRUE");
    }
    asSuperuser("postgres", "ALTER ROLE psc_app RESET lock_timeout");
    for (String mode : List.of("apply", "check")) {
      JsonNode found = run(1, env(), mode);
      assertThat(texts(found.get("unexpected")))
          .containsExactly(
              "membership psc_master in psc_owner, inherits, may become it, may hand it out");
      assertThat(texts(found.get("missing"))).containsExactly("setting lock_timeout of psc_app");
    }
  }

  @Test
  void theMasterKeepsNoRightOfTheOwner() throws Exception {
    run(0, env(), "apply");
    try (Connection c =
            DriverManager.getConnection(
                url("psc"), DatabaseRoles.MASTER, RdsLikePostgres.MASTER_PASSWORD);
        Statement s = c.createStatement()) {
      assertThatThrownBy(() -> s.execute("SET ROLE psc_owner")).isInstanceOf(SQLException.class);
      assertThatThrownBy(() -> s.execute("CREATE TABLE psc.t ()")).isInstanceOf(SQLException.class);
    }
  }

  @Test
  void aRunThatBreaksOffLeavesNothingHalfDone() throws Exception {
    asSuperuser("postgres", "REVOKE SET ON PARAMETER pgaudit.log_statement FROM rds_superuser");
    JsonNode failed = run(2, env(), "apply");
    assertThat(failed.get("step").asString()).startsWith("setting pgaudit.log_statement of psc_");
    assertThat(failed.get("sqlState").asString()).isEqualTo("42501");
    try (Connection c = superuser("psc")) {
      assertThat(picture(c))
          .noneMatch(line -> line.contains("psc_owner") || line.contains("psc_app"));
    }
    asSuperuser("postgres", "GRANT SET ON PARAMETER pgaudit.log_statement TO rds_superuser");
    run(0, env(), "apply");
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "ALTER ROLE psc_app RESET transaction_timeout|setting transaction_timeout of psc_app",
        "ALTER ROLE psc_master RESET pgaudit.log|setting pgaudit.log of psc_master",
        "REVOKE rds_iam FROM psc_audit GRANTED BY rds_superuser"
            + "|membership psc_audit in rds_iam, inherits, may become it",
        "REVOKE USAGE ON SCHEMA psc FROM psc_events|use of the schema psc by psc_events",
        "DROP EXTENSION pgaudit|extension pgaudit",
        "GRANT USAGE ON SCHEMA public TO PUBLIC|nobody uses the schema public"
      })
  void whatIsMissingIsFoundAndMade(String change, String text) throws Exception {
    run(0, env(), "apply");
    asSuperuser("psc", change);
    JsonNode found = run(1, env(), "check");
    assertThat(texts(found.get("missing"))).containsExactly(text);
    assertThat(found.get("unexpected")).isEmpty();
    // Checking changed nothing.
    assertThat(texts(run(1, env()).get("missing"))).containsExactly(text);
    assertThat(texts(run(0, env(), "apply").get("made"))).containsExactly(text);
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "ALTER ROLE psc_app BYPASSRLS|psc_app has a right over the whole server",
        "ALTER ROLE psc_events CREATEROLE|psc_events has a right over the whole server",
        "ALTER ROLE psc_app CONNECTION LIMIT 1|psc_app has other attributes than listed",
        "ALTER ROLE psc_pack_admin LOGIN|psc_pack_admin can log in",
        "ALTER ROLE psc_audit NOLOGIN|psc_audit cannot log in",
        "CREATE ROLE psc_other LOGIN|another user can log in: psc_other",
        "GRANT psc_owner TO psc_app|membership psc_app in psc_owner, inherits, may become it",
        "GRANT psc_provenance_reader TO psc_owner WITH INHERIT TRUE"
            + "|membership psc_owner in psc_provenance_reader, inherits, may become it",
        "GRANT pg_read_all_data TO psc_admin"
            + "|membership psc_admin in pg_read_all_data, inherits, may become it",
        "GRANT rds_iam TO psc_master"
            + "|membership psc_master in rds_iam, inherits, may become it",
        "ALTER ROLE psc_app SET statement_timeout = 0"
            + "|setting statement_timeout of psc_app is not 30s",
        "ALTER ROLE psc_owner SET pgaudit.log_statement = 'on'"
            + "|setting pgaudit.log_statement of psc_owner is not off",
        "ALTER ROLE psc_app SET row_security = off"
            + "|setting row_security of psc_app is not listed",
        "ALTER ROLE psc_owner IN DATABASE psc SET pgaudit.log = 'none'"
            + "|setting pgaudit.log of psc_owner in psc",
        "ALTER DATABASE psc SET search_path = public" + "|setting search_path of every user in psc",
        "ALTER ROLE ALL SET lock_timeout = 0"
            + "|setting lock_timeout of every user in every database",
        "GRANT CREATE ON SCHEMA psc TO psc_app|psc_app has CREATE, USAGE on the schema psc",
        "GRANT USAGE ON SCHEMA psc TO PUBLIC|everybody has USAGE on the schema psc",
        "GRANT CREATE ON SCHEMA public TO PUBLIC|everybody has CREATE on the schema public",
        "GRANT CREATE ON DATABASE psc TO psc_app|the rights on the database were changed",
        "ALTER DATABASE psc OWNER TO psc_app|the database belongs to psc_app",
        "ALTER SCHEMA psc OWNER TO psc_app|the schema psc belongs to psc_app",
        "GRANT pg_read_all_data TO rds_iam"
            + "|membership rds_iam in pg_read_all_data, inherits, may become it",
        "ALTER DEFAULT PRIVILEGES FOR ROLE psc_owner IN SCHEMA psc GRANT SELECT ON TABLES TO"
            + " psc_events|rights given in advance on new objects of psc_owner",
        "GRANT SET ON PARAMETER pgaudit.log TO psc_owner"
            + "|a right to change the setting pgaudit.log for psc_owner",
        "CREATE EXTENSION pgcrypto SCHEMA public|another extension: pgcrypto",
        "CREATE TABLE psc.t ()|t belongs to rdsadmin",
        "CREATE TABLE psc.t (); GRANT SELECT ON psc.t TO PUBLIC|everybody has rights on t",
        "CREATE TABLE psc.t (a int); GRANT SELECT (a) ON psc.t TO PUBLIC"
            + "|everybody has rights on t.a",
        "CREATE FUNCTION psc.evidence_provenance_facts() RETURNS int LANGUAGE sql RETURN 1; GRANT"
            + " EXECUTE ON FUNCTION psc.evidence_provenance_facts() TO psc_app"
            + "|evidence_provenance_facts may be called by psc_app",
        "CREATE FUNCTION psc.f() RETURNS int LANGUAGE sql SECURITY DEFINER RETURN 1"
            + "|everybody may call f",
        "CREATE SCHEMA other|another schema: other",
        "CREATE DATABASE psc_copy|another database: psc_copy"
      })
  void whatShouldNotBeThereIsReportedAndStays(String change, String text) throws Exception {
    run(0, env(), "apply");
    asSuperuser("psc", change);
    assertThat(texts(run(1, env(), "check").get("unexpected"))).contains(text);
    assertThat(texts(run(1, env(), "apply").get("unexpected"))).contains(text);
  }

  @Test
  void noPasswordOpensAnythingButTheNamedServerWithItsCertificate() {
    Path other =
        com.psc.core.support.TestCa.create("psc-test-other").writeCertificatePem(dir, "other");
    Map<String, String> env = env();
    env.put("PSC_DB_URL", RdsLikePostgres.url(RdsLikePostgres.HOST, "psc", other));
    assertThat(run(2, env, "apply").get("sqlState").asString()).isEqualTo("08006");
    env.put(
        "PSC_DB_URL", RdsLikePostgres.url(RdsLikePostgres.HOST.replace("-g1.", "-g3."), "psc", ca));
    assertThat(run(2, env, "apply").get("sqlState").asString()).startsWith("08");
    JsonNode wrong = run(2, env(), (arn, region) -> "wrong", "check");
    assertThat(wrong.get("sqlState").asString()).isEqualTo("28P01");
  }

  @ParameterizedTest
  @CsvSource({
    "PSC_DB_URL,jdbc:postgresql://localhost/psc",
    "PSC_DB_MASTER_SECRET_ARN,''",
    "PSC_DB_MASTER_SECRET_ARN,arn:aws:secretsmanager:eu-central-1:111111111111:secret:psc/tenants/x",
    "AWS_ENDPOINT_URL,http://localhost",
    "HTTPS_PROXY,http://localhost"
  })
  void wrongSettingsAreRefusedBeforeThePasswordIsRead(String name, String value) {
    Map<String, String> env = env();
    env.put(name, value);
    JsonNode line =
        run(
            2,
            env,
            (arn, region) -> {
              throw new AssertionError("read");
            });
    assertThat(line.get("message").asString()).contains(name);
  }

  @Test
  void theSecretMustBeOfTheDatabasesRegion() {
    Map<String, String> env = env();
    env.put("PSC_DB_MASTER_SECRET_ARN", ARN.replace("eu-central-1", "eu-west-1"));
    run(2, env);
  }

  @Test
  void onlyCheckAndApplyAreKnown() {
    run(2, env(), "drop");
    run(2, env(), "apply", "apply");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "",
        "secret-text",
        "[]",
        "{\"username\":\"psc_owner\",\"password\":\"secret-text\"}",
        "{\"username\":\"psc_master\"}",
        "{\"username\":\"psc_master\",\"password\":\"secret-text"
      })
  void aSecretOfAnotherFormIsRefusedWithoutItsText(String text) {
    assertThatThrownBy(() -> MasterPassword.password(text))
        .isInstanceOf(IOException.class)
        .hasMessageNotContaining("secret-text")
        .hasNoCause();
  }

  @Test
  void thePasswordComesFromTheNamedSecret() throws Exception {
    List<String> asked = new ArrayList<>();
    int[] status = {200};
    HttpServer aws =
        HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    aws.createContext(
        "/",
        exchange -> {
          asked.add(
              exchange.getRequestHeaders().getFirst("X-Amz-Target")
                  + " "
                  + new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
          byte[] body =
              (status[0] == 200
                      ? "{\"SecretString\":\"{\\\"username\\\":\\\"psc_master\\\","
                          + "\\\"password\\\":\\\"p\\\"}\"}"
                      : "{\"__type\":\"AccessDeniedException\"}")
                  .getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().set("Content-Type", "application/x-amz-json-1.1");
          exchange.sendResponseHeaders(status[0], body.length);
          exchange.getResponseBody().write(body);
          exchange.close();
        });
    aws.start();
    try {
      MasterPassword.Source source =
          MasterPassword.from(
              StaticCredentialsProvider.create(
                  AwsBasicCredentials.create("not-a-key-id", "not-a-secret-key")),
              URI.create("http://127.0.0.1:" + aws.getAddress().getPort()));
      assertThat(source.read(ARN, "eu-central-1")).isEqualTo("p");
      assertThat(asked)
          .containsExactly("secretsmanager.GetSecretValue {\"SecretId\":\"" + ARN + "\"}");
      status[0] = 400;
      assertThatThrownBy(() -> source.read(ARN, "eu-central-1")).isInstanceOf(IOException.class);
    } finally {
      aws.stop(0);
    }
  }

  @Test
  void anotherUsersSessionIsRefused() throws Exception {
    try (Connection c = superuser("postgres")) {
      assertThatThrownBy(() -> DatabaseSetup.requireMaster(c))
          .isInstanceOf(IllegalStateException.class);
    }
    assertThatIllegalArgumentException()
        .isThrownBy(() -> AwsWorkload.required(Map.of(), "X"))
        .withMessage("X is required");
  }
}
