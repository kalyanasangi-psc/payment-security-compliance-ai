package com.psc.core.identityaccess;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.psc.core.support.Fixtures;
import com.psc.core.support.Fixtures.Tenant;
import com.psc.core.support.IntegrationTest;
import com.psc.core.support.ReleaseGate;
import com.psc.core.support.Users;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;

/** Identity tables seen directly by the runtime role (defence in depth below the API). */
// Release gate 1 (multi-tenant isolation) evidence.
@ReleaseGate(1)
class IdentityDatabaseTest extends IntegrationTest {

  @Value("${local.server.port}")
  private int port;

  private Tenant a;
  private Tenant b;
  private UUID userA;
  private UUID userB;

  @BeforeEach
  void seed() {
    a = Fixtures.tenant("ida");
    b = Fixtures.tenant("idb");
    userA = Fixtures.userId(a, Users.signIn(port, a, "org_admin").subject());
    userB = Fixtures.userId(b, Users.signIn(port, b, "org_admin").subject());
  }

  @Test
  void userMembershipsReturnsOnlyTheSessionUsersRows() throws Exception {
    try (Connection c = Fixtures.asApp()) {
      c.setAutoCommit(false);
      assertThat(count(c, "SELECT count(*) FROM user_memberships()")).as("no user set").isZero();
      set(c, "app.user_id", userA.toString());
      try (ResultSet rs =
          c.createStatement().executeQuery("SELECT tenant_id FROM user_memberships()")) {
        assertThat(rs.next()).isTrue();
        assertThat(rs.getObject(1, UUID.class)).isEqualTo(a.id());
        assertThat(rs.next()).isFalse();
      }
      c.rollback();
    }
  }

  @Test
  void userMembershipsTakesNoUserArgument() throws Exception {
    try (Connection c = Fixtures.asApp()) {
      assertThatThrownBy(() ->
              c.createStatement().executeQuery("SELECT * FROM user_memberships('" + userB + "')"))
          .isInstanceOf(SQLException.class);
    }
  }

  @Test
  void appUserIsVisibleOnlyWithinTheActiveTenant() throws Exception {
    try (Connection c = Fixtures.asApp()) {
      c.setAutoCommit(false);
      assertThat(count(c, "SELECT count(*) FROM app_user")).as("no context").isZero();
      set(c, "app.tenant_id", a.id().toString());
      assertThat(countUser(c, userA)).isEqualTo(1);
      assertThat(countUser(c, userB)).as("user of another tenant").isZero();
      c.rollback();
    }
  }

  @Test
  void usersCannotBeCreatedForAnotherTenantsIdp() throws Exception {
    try (Connection c = Fixtures.asApp()) {
      c.setAutoCommit(false);
      set(c, "app.tenant_id", a.id().toString());
      try (PreparedStatement s =
          c.prepareStatement(
              "INSERT INTO app_user (id, identity_provider_id, subject) VALUES (?, ?, 'x')")) {
        s.setObject(1, UUID.randomUUID());
        s.setObject(2, b.idpId());
        assertThatThrownBy(s::executeUpdate).hasMessageContaining("row-level security");
      }
      c.rollback();
    }
  }

  @Test
  void membershipScopeMustBeExplicit() {
    for (String bad :
        new String[] {
          "{}",
          "{\"productIds\":[]}",
          "{\"type\":\"products\",\"productIds\":[]}",
          "{\"type\":\"products\",\"productIds\":[\"" + UUID.randomUUID() + "\"],\"extra\":1}",
          "{\"type\":\"organizations\",\"organizationIds\":[\"" + UUID.randomUUID() + "\"]}"
        }) {
      assertThatThrownBy(() -> Fixtures.setScope(userA, bad)).as(bad).hasMessageContaining("check");
    }
  }

  @Test
  void homeMembershipOnlyInTheUsersIdpTenantAndOnlyOnce() {
    assertThatThrownBy(() ->
            Fixtures.exec(
                "INSERT INTO psc.membership (id, tenant_id, user_id, kind, roles, is_home)"
                    + " VALUES (?, ?, ?, 'member', ARRAY['org_admin'], true)",
                UUID.randomUUID(),
                b.id(),
                userA))
        .hasMessageContaining("home membership");
    UUID guest = Fixtures.guestMembership(b, userA, "external_assessor");
    assertThatThrownBy(
            () -> Fixtures.exec("UPDATE psc.membership SET is_home = true WHERE id = ?", guest))
        .hasMessageContaining("home membership");
  }

  /** Review M3: the recovery-approval function checks the approver itself, not only Core. */
  @Test
  void recoveryApprovalFunctionRequiresAnActiveTenantWideAdministrator() throws Exception {
    Users.SignedIn plain = Users.signIn(port, a, "readonly_auditor");
    UUID request = UUID.randomUUID();
    Fixtures.exec(
        "INSERT INTO psc.stepup_recovery_request (id, tenant_id, user_id, reason) VALUES (?, ?, ?, 'x')",
        request,
        a.id(),
        userA);
    try (Connection c = Fixtures.asApp()) {
      c.setAutoCommit(false);
      set(c, "app.tenant_id", a.id().toString());
      set(c, "app.user_id", Fixtures.userId(a, plain.subject()).toString());
      try (PreparedStatement s =
          c.prepareStatement("SELECT approve_step_up_recovery(?, 'video_call', 'x')")) {
        s.setObject(1, request);
        try (ResultSet rs = s.executeQuery()) {
          rs.next();
          assertThat(rs.getObject(1)).as("non-admin caller").isNull();
        }
      }
      c.rollback();
    }
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.stepup_recovery_request WHERE id = ? AND status = 'pending'",
                request))
        .isEqualTo(1);
  }

  private static void set(Connection c, String name, String value) throws SQLException {
    try (PreparedStatement s = c.prepareStatement("SELECT set_config(?, ?, true)")) {
      s.setString(1, name);
      s.setString(2, value);
      s.execute();
    }
  }

  private static long count(Connection c, String sql) throws SQLException {
    try (ResultSet rs = c.createStatement().executeQuery(sql)) {
      rs.next();
      return rs.getLong(1);
    }
  }

  private static long countUser(Connection c, UUID id) throws SQLException {
    try (PreparedStatement s = c.prepareStatement("SELECT count(*) FROM app_user WHERE id = ?")) {
      s.setObject(1, id);
      try (ResultSet rs = s.executeQuery()) {
        rs.next();
        return rs.getLong(1);
      }
    }
  }
}
