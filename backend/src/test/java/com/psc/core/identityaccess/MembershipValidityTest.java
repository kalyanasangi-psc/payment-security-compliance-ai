package com.psc.core.identityaccess;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.psc.core.support.Fixtures;
import com.psc.core.support.Fixtures.Tenant;
import com.psc.core.support.IntegrationTest;
import com.psc.core.support.ReleaseGate;
import com.psc.core.support.Users;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;

/**
 * Membership validity and database clock steps (V10). A membership granted with immediate effect
 * stays active if the database clock steps back after it was created; a future-dated grant still
 * waits for its start.
 */
// Release gate 3 (authentication and authorization, automated part) evidence.
@ReleaseGate(3)
class MembershipValidityTest extends IntegrationTest {

  @Value("${local.server.port}")
  private int port;

  /**
   * Moves the user's membership timestamps, as a backward clock step would make them appear. As a
   * superuser with the created_at trigger disabled for the change.
   */
  private static void shift(UUID userId, String validFrom, String createdAt) {
    Fixtures.exec("ALTER TABLE psc.membership DISABLE TRIGGER membership_created_at_fixed");
    try {
      Fixtures.exec(
          "UPDATE psc.membership SET valid_from = now() + ?::interval,"
              + " created_at = now() + ?::interval WHERE user_id = ?",
          validFrom,
          createdAt,
          userId);
    } finally {
      Fixtures.exec("ALTER TABLE psc.membership ENABLE TRIGGER membership_created_at_fixed");
    }
  }

  private static int visibleMemberships(UUID userId) throws Exception {
    try (Connection c = Fixtures.asApp();
        Statement s = c.createStatement()) {
      c.setAutoCommit(false);
      s.execute("SELECT set_config('app.user_id', '" + userId + "', true)");
      try (ResultSet rs = s.executeQuery("SELECT count(*) FROM psc.user_memberships()")) {
        rs.next();
        int count = rs.getInt(1);
        c.rollback();
        return count;
      }
    }
  }

  @Test
  void anImmediateGrantSurvivesTheClockSteppingBack() throws Exception {
    Tenant tenant = Fixtures.tenant("clockstep");
    Users.SignedIn signedIn = Users.signIn(port, tenant, "org_admin");
    UUID userId = Fixtures.userId(tenant, signedIn.subject());
    // Created "in the future" relative to the database clock: valid_from equals created_at.
    shift(userId, "2 seconds", "2 seconds");
    assertThat(signedIn.browser().get("/api/v1/me/memberships").statusCode()).isEqualTo(200);
    assertThat(visibleMemberships(userId)).isEqualTo(1);
  }

  @Test
  void theAllowanceIsBoundedToFiveSeconds() throws Exception {
    Tenant tenant = Fixtures.tenant("bigstep");
    Users.SignedIn signedIn = Users.signIn(port, tenant, "org_admin");
    UUID userId = Fixtures.userId(tenant, signedIn.subject());
    shift(userId, "1 minute", "1 minute");
    assertThat(visibleMemberships(userId)).isZero();
    assertThat(signedIn.browser().get("/api/v1/me/memberships").statusCode()).isEqualTo(401);
  }

  @Test
  void createdAtIsSetByTheDatabaseAndCannotBeChanged() throws Exception {
    Tenant tenant = Fixtures.tenant("createdat");
    Users.SignedIn signedIn = Users.signIn(port, tenant, "org_admin");
    UUID userId = Fixtures.userId(tenant, signedIn.subject());
    try (Connection c = Fixtures.asApp();
        Statement s = c.createStatement()) {
      c.setAutoCommit(false);
      s.execute("SELECT set_config('app.tenant_id', '" + tenant.id() + "', true)");
      assertThatThrownBy(() ->
              s.executeUpdate(
                  "UPDATE psc.membership SET created_at = now() + interval '1 year'"
                      + " WHERE user_id = '"
                      + userId
                      + "'"))
          .isInstanceOf(SQLException.class)
          .hasMessageContaining("membership_created_at_immutable");
      c.rollback();
    }
    // An insert that names created_at gets the database time instead.
    UUID other = UUID.randomUUID();
    Fixtures.exec(
        "INSERT INTO psc.app_user (id, identity_provider_id, subject, email)"
            + " SELECT ?, identity_provider_id, 'created-at-probe-' || ?, 'probe@example.test'"
            + " FROM psc.app_user WHERE id = ?",
        other,
        other.toString(),
        userId);
    // As the application role (the role the trigger guards against), in the tenant's context.
    try (Connection c = Fixtures.asApp();
        Statement s = c.createStatement()) {
      c.setAutoCommit(false);
      s.execute("SELECT set_config('app.tenant_id', '" + tenant.id() + "', true)");
      s.executeUpdate(
          "INSERT INTO psc.membership (id, tenant_id, user_id, kind, roles, created_at)"
              + " VALUES ('"
              + UUID.randomUUID()
              + "', '"
              + tenant.id()
              + "', '"
              + other
              + "', 'member', ARRAY['org_admin'], now() + interval '1 year')");
      c.commit();
    }
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.membership WHERE user_id = ?"
                    + " AND created_at <= now() + interval '1 second'",
                other))
        .isOne();
  }

  @Test
  void aFutureDatedGrantStillWaitsForItsStart() throws Exception {
    Tenant tenant = Fixtures.tenant("future");
    Users.SignedIn signedIn = Users.signIn(port, tenant, "org_admin");
    UUID userId = Fixtures.userId(tenant, signedIn.subject());
    assertThat(visibleMemberships(userId)).isEqualTo(1);
    // Granted now, effective in a minute: not active, so the session ends.
    shift(userId, "1 minute", "0 seconds");
    assertThat(visibleMemberships(userId)).isZero();
    assertThat(signedIn.browser().get("/api/v1/me/memberships").statusCode()).isEqualTo(401);
  }
}
