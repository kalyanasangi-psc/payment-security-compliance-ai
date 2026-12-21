package com.psc.core.tenancy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.psc.core.support.Fixtures;
import com.psc.core.support.Fixtures.Tenant;
import com.psc.core.support.IntegrationTest;
import com.psc.core.support.ReleaseGate;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Row-level security seen directly by the runtime role, bypassing the application. */
// Release gate 1 (multi-tenant isolation) evidence.
@ReleaseGate(1)
class DatabaseIsolationTest extends IntegrationTest {

  private static final List<String> TENANT_TABLES =
      List.of(
          "membership",
          "invitation",
          "organization",
          "product",
          "environment",
          "idempotency_key",
          "audit_event");

  private Tenant a;
  private Tenant b;

  @BeforeEach
  void seed() {
    a = Fixtures.tenant("dba");
    b = Fixtures.tenant("dbb");
    for (Tenant t : List.of(a, b)) {
      UUID org = UUID.randomUUID();
      UUID product = UUID.randomUUID();
      Fixtures.exec(
          "INSERT INTO psc.organization (id, tenant_id, name) VALUES (?, ?, 'Org')", org, t.id());
      Fixtures.exec(
          "INSERT INTO psc.product (id, tenant_id, organization_id, name) VALUES (?, ?, ?, 'P')",
          product,
          t.id(),
          org);
      Fixtures.exec(
          "INSERT INTO psc.environment (id, tenant_id, product_id, name, kind)"
              + " VALUES (?, ?, ?, 'E', 'test')",
          UUID.randomUUID(),
          t.id(),
          product);
      Fixtures.invite(t, "x@example.test", "member", "org_admin");
      Fixtures.exec(
          "INSERT INTO psc.audit_event (tenant_id, action, outcome) VALUES (?, 'seed', 'success')",
          t.id());
    }
  }

  @Test
  void noTenantContextSeesNoRows() throws Exception {
    try (Connection c = Fixtures.asApp()) {
      for (String table : TENANT_TABLES) {
        assertThat(count(c, table, null)).as(table).isZero();
      }
      c.setAutoCommit(false);
      set(c, "");
      for (String table : TENANT_TABLES) {
        assertThat(count(c, table, null)).as(table + " with empty tenant").isZero();
      }
      c.rollback();
    }
  }

  @Test
  void tenantContextSeesOnlyItsOwnRows() throws Exception {
    try (Connection c = Fixtures.asApp()) {
      c.setAutoCommit(false);
      set(c, a.id().toString());
      for (String table :
          List.of("organization", "product", "environment", "invitation", "audit_event")) {
        assertThat(count(c, table, null)).as(table).isPositive();
        assertThat(count(c, table, b.id())).as(table + " of other tenant").isZero();
      }
      c.rollback();
    }
  }

  @Test
  void writesForAnotherTenantAreRejected() throws Exception {
    try (Connection c = Fixtures.asApp()) {
      c.setAutoCommit(false);
      set(c, a.id().toString());
      try (PreparedStatement s =
          c.prepareStatement("INSERT INTO organization (id, tenant_id, name) VALUES (?, ?, 'X')")) {
        s.setObject(1, UUID.randomUUID());
        s.setObject(2, b.id());
        assertThatThrownBy(s::executeUpdate)
            .isInstanceOf(SQLException.class)
            .hasMessageContaining("row-level security");
      }
      c.rollback();
    }
  }

  @Test
  void updatesCannotMoveRowsToAnotherTenant() throws Exception {
    try (Connection c = Fixtures.asApp()) {
      c.setAutoCommit(false);
      set(c, a.id().toString());
      try (PreparedStatement s = c.prepareStatement("UPDATE organization SET tenant_id = ?")) {
        s.setObject(1, b.id());
        assertThatThrownBy(s::executeUpdate).isInstanceOf(SQLException.class);
      }
      c.rollback();
    }
  }

  @Test
  void tenantSettingDoesNotLeakAcrossTransactions() throws Exception {
    try (Connection c = Fixtures.asApp()) {
      c.setAutoCommit(false);
      set(c, a.id().toString());
      c.commit();
      assertThat(count(c, "organization", null)).isZero();
      c.rollback();
    }
  }

  private static void set(Connection c, String tenant) throws SQLException {
    try (PreparedStatement s = c.prepareStatement("SELECT set_config('app.tenant_id', ?, true)")) {
      s.setString(1, tenant);
      s.execute();
    }
  }

  private static long count(Connection c, String table, UUID tenant) throws SQLException {
    String sql = "SELECT count(*) FROM " + table + (tenant == null ? "" : " WHERE tenant_id = ?");
    try (PreparedStatement s = c.prepareStatement(sql)) {
      if (tenant != null) {
        s.setObject(1, tenant);
      }
      try (ResultSet rs = s.executeQuery()) {
        rs.next();
        return rs.getLong(1);
      }
    }
  }
}
