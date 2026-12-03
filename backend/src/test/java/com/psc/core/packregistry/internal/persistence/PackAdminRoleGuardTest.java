package com.psc.core.packregistry.internal.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import com.psc.core.support.Fixtures;
import com.psc.core.support.IntegrationTest;
import java.sql.Connection;
import java.sql.Statement;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Review 1.3c M6: outside local/test the pack operator role must be NOLOGIN without usable members,
 * and no other non-superuser login role may write the pack tables. Uses roles of its own, so the
 * shared roles are never changed.
 */
class PackAdminRoleGuardTest extends IntegrationTest {

  @Test
  void thePackOperatorRoleMustBeNologinWithoutUsableMembers() throws Exception {
    String suffix = UUID.randomUUID().toString().substring(0, 8);
    String role = "psc_pack_admin_m6_" + suffix;
    String iac = "psc_iac_m6_" + suffix;
    String other = "psc_other_m6_" + suffix;
    try (Connection c = Fixtures.superuser();
        Statement s = c.createStatement()) {
      try {
        s.execute("CREATE ROLE " + role + " NOLOGIN");
        assertThat(PackAdminRoleGuard.roleViolations(c, role, "")).isEmpty();
        s.execute("ALTER ROLE " + role + " LOGIN");
        assertThat(PackAdminRoleGuard.roleViolations(c, role, ""))
            .containsExactly(role + " can log in");
        s.execute("ALTER ROLE " + role + " NOLOGIN");
        // PostgreSQL 16+: a non-superuser CREATEROLE creator gets an admin-only membership.
        s.execute("CREATE ROLE " + iac + " NOLOGIN");
        s.execute("GRANT " + role + " TO " + iac + " WITH ADMIN TRUE, INHERIT FALSE, SET FALSE");
        assertThat(PackAdminRoleGuard.roleViolations(c, role, iac)).isEmpty();
        assertThat(PackAdminRoleGuard.roleViolations(c, role, ""))
            .containsExactly(iac + " is a member of " + role);
        // A member that can SET (or inherit) the role is refused, even the IaC role.
        s.execute("CREATE ROLE " + other + " NOLOGIN");
        s.execute("GRANT " + role + " TO " + other + " WITH INHERIT FALSE, SET TRUE");
        assertThat(PackAdminRoleGuard.roleViolations(c, role, iac))
            .containsExactly(other + " is a member of " + role);
      } finally {
        s.execute("DROP ROLE IF EXISTS " + other);
        s.execute("DROP ROLE IF EXISTS " + iac);
        s.execute("DROP ROLE IF EXISTS " + role);
      }
      assertThat(PackAdminRoleGuard.roleViolations(c, role, ""))
          .containsExactly(role + " is missing");
    }
  }

  @Test
  void otherLoginRolesMayNotWritePackTables() throws Exception {
    String writer = "psc_writer_m6_" + UUID.randomUUID().toString().substring(0, 8);
    try (Connection c = Fixtures.superuser();
        Statement s = c.createStatement()) {
      try {
        // The local/test roles: only the owner writes pack tables (psc_admin goes through the
        // gated functions, ADR-0034 amendment 2); the pack operator role is reported by the role
        // check, not here.
        assertThat(
                PackAdminRoleGuard.writerViolations(
                    c, PackAdminRoleGuard.PACK_WRITERS, PackAdminRoleGuard.ROLE))
            .isEmpty();
        s.execute("CREATE ROLE " + writer + " LOGIN");
        s.execute("GRANT USAGE ON SCHEMA psc TO " + writer);
        s.execute("GRANT INSERT ON psc.pack_advisory TO " + writer);
        assertThat(
                PackAdminRoleGuard.writerViolations(
                    c, PackAdminRoleGuard.PACK_WRITERS, PackAdminRoleGuard.ROLE))
            .containsExactly(writer + " can write pack tables");
        s.execute("REVOKE INSERT ON psc.pack_advisory FROM " + writer);
        s.execute("GRANT TRUNCATE ON psc.pack_artefact TO " + writer);
        assertThat(
                PackAdminRoleGuard.writerViolations(
                    c, PackAdminRoleGuard.PACK_WRITERS, PackAdminRoleGuard.ROLE))
            .containsExactly(writer + " can write pack tables");
        s.execute("REVOKE TRUNCATE ON psc.pack_artefact FROM " + writer);
        assertThat(PackAdminRoleGuard.gateViolations(c, PackAdminRoleGuard.GATE_CALLERS)).isEmpty();
        s.execute("GRANT EXECUTE ON FUNCTION psc.admin_pack_revoke(uuid, text) TO " + writer);
        assertThat(PackAdminRoleGuard.gateViolations(c, PackAdminRoleGuard.GATE_CALLERS))
            .containsExactly(writer + " can execute the pack write gate");
        s.execute("REVOKE EXECUTE ON FUNCTION psc.admin_pack_revoke(uuid, text) FROM " + writer);
        s.execute("GRANT pg_write_all_data TO " + writer);
        s.execute("ALTER ROLE " + writer + " BYPASSRLS");
        assertThat(
                PackAdminRoleGuard.writerViolations(
                    c, PackAdminRoleGuard.PACK_WRITERS, PackAdminRoleGuard.ROLE))
            .contains(
                writer + " is a member of pg_write_all_data",
                writer + " bypasses row-level security");
      } finally {
        s.execute("REVOKE ALL ON SCHEMA psc FROM " + writer);
        s.execute("DROP ROLE IF EXISTS " + writer);
      }
    }
  }

  @Test
  void theLocalPackOperatorRoleWouldBeRefusedOutsideLocalAndTest() throws Exception {
    try (Connection c = Fixtures.superuser()) {
      assertThat(PackAdminRoleGuard.roleViolations(c, PackAdminRoleGuard.ROLE, ""))
          .contains(PackAdminRoleGuard.ROLE + " can log in");
    }
  }
}
