package com.psc.core.shared.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.psc.core.support.Fixtures;
import com.psc.core.support.IntegrationTest;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

/** Migrations as a separate job (review 1.3c M6 follow-up). */
class SchemaVersionCheckTest extends IntegrationTest {

  private static MockEnvironment production() {
    MockEnvironment env = new MockEnvironment();
    env.setActiveProfiles("prod");
    return env;
  }

  @Test
  void outsideLocalAndTestCoreNeitherMigratesNorHoldsTheOwnerCredential() {
    assertThatThrownBy(() ->
            new SchemaVersionCheck(
                null, null, production(), "psc_audit", "psc_owner", "", "", true, "", ""))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("migration job");
    assertThatThrownBy(() ->
            new SchemaVersionCheck(
                null, null, production(), "psc_audit", "psc_owner", "", "", false, "owner", ""))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() ->
            new SchemaVersionCheck(
                null, null, production(), "psc_audit", "psc_owner", "", "", false, "", "owner"))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void theAppRoleReadsTheAppliedVersionAndAnOlderSchemaIsRefused() throws Exception {
    int expected = SchemaVersionCheck.expectedVersion();
    assertThat(expected).isGreaterThanOrEqualTo(9);
    try (Connection c = Fixtures.asApp()) {
      assertThat(SchemaVersionCheck.appliedVersion(c)).isEqualTo(expected);
    }
    assertThatCode(() -> SchemaVersionCheck.require(expected, expected)).doesNotThrowAnyException();
    assertThatThrownBy(() -> SchemaVersionCheck.require(expected - 1, expected))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("run the migration job");
  }

  @Test
  void coreRolesMayNotBeTheOwner() throws Exception {
    try (Connection c = Fixtures.asApp()) {
      assertThat(SchemaVersionCheck.ownerProblems(c, "application")).isEmpty();
    }
    try (Connection c = Fixtures.asOwner()) {
      assertThat(SchemaVersionCheck.ownerProblems(c, "application"))
          .contains("application role owns, or is a member of the owner of, objects in psc");
    }
    // A login that is a member of the owner, under any name (re-review M2).
    String member = "psc_owner_member_" + java.util.UUID.randomUUID().toString().substring(0, 8);
    try (Connection su = Fixtures.superuser();
        java.sql.Statement s = su.createStatement()) {
      s.execute("CREATE ROLE " + member + " LOGIN PASSWORD 'local_only_test'");
      try {
        s.execute("GRANT psc_owner TO " + member);
        try (Connection c =
            java.sql.DriverManager.getConnection(
                com.psc.core.support.Containers.jdbcUrl(), member, "local_only_test")) {
          assertThat(SchemaVersionCheck.ownerProblems(c, "audit batch")).isNotEmpty();
        }
      } finally {
        s.execute("DROP ROLE " + member);
      }
    }
  }

  @Test
  void theMigrationJobNeedsItsConfiguration() {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    assertThat(MigrateMain.run(Map.of(), new PrintStream(out, true, StandardCharsets.UTF_8)))
        .isEqualTo(2);
    assertThat(out.toString(StandardCharsets.UTF_8)).contains("PSC_DB_OWNER_PASSWORD");
  }

  @Test
  void theMigrationJobIsIdempotentOnAMigratedDatabase() {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    int code =
        MigrateMain.run(
            Map.of(
                "PSC_DB_URL",
                com.psc.core.support.Containers.jdbcUrl(),
                "PSC_DB_OWNER_PASSWORD",
                OWNER_PASSWORD),
            new PrintStream(out, true, StandardCharsets.UTF_8));
    assertThat(code).as(out.toString(StandardCharsets.UTF_8)).isZero();
    assertThat(out.toString(StandardCharsets.UTF_8)).contains("Migrations applied: 0");
  }
}
