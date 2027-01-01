package com.psc.core.support;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.UUID;

/**
 * Synthetic test data written as the container superuser (bypasses RLS on purpose: fixtures stand
 * in for tenant provisioning, which is out of scope for increment 1.2). Never used by the app.
 */
public final class Fixtures {

  private Fixtures() {}

  /** A tenant with one IdP (issuer = mock IdP, idp claim = {@code idpKey}). */
  public record Tenant(UUID id, UUID idpId, String idpKey, String name) {}

  public static Connection superuser() throws SQLException {
    return DriverManager.getConnection(
        Containers.jdbcUrl(), Containers.POSTGRES.getUsername(), Containers.POSTGRES.getPassword());
  }

  public static Connection asApp() throws SQLException {
    return DriverManager.getConnection(
        Containers.jdbcUrl(), "psc_app", IntegrationTest.APP_PASSWORD);
  }

  /** The outbox relay's role (V22). */
  public static Connection asEvents() throws SQLException {
    return DriverManager.getConnection(
        Containers.jdbcUrl(), "psc_events", IntegrationTest.EVENTS_PASSWORD);
  }

  public static Connection asOwner() throws SQLException {
    return DriverManager.getConnection(
        Containers.jdbcUrl(), "psc_owner", IntegrationTest.OWNER_PASSWORD);
  }

  /** A tenant whose IdP has the platform-verified email domain {@code example.test}. */
  public static Tenant tenant(String label) {
    return tenant(label, "example.test");
  }

  /** A tenant whose IdP has the given verified email domains (none: may not receive guests). */
  public static Tenant tenant(String label, String... verifiedDomains) {
    UUID id = UUID.randomUUID();
    UUID idp = UUID.randomUUID();
    String key = label + "-" + id.toString().substring(0, 8);
    exec("INSERT INTO psc.tenant (id, name, geography) VALUES (?, ?, 'eu')", id, "Tenant " + key);
    exec(
        "INSERT INTO psc.identity_provider (id, tenant_id, issuer, idp_key, verified_domains)"
            + " VALUES (?, ?, ?, ?, ?)",
        idp,
        id,
        Containers.issuer(),
        key,
        verifiedDomains);
    return new Tenant(id, idp, key, "Tenant " + key);
  }

  /** Pending invitation for {@code email} via the tenant's IdP. */
  public static void invite(Tenant tenant, String email, String kind, String... roles) {
    invite(tenant, tenant.idpId(), email, kind, roles);
  }

  public static void invite(Tenant tenant, UUID idpId, String email, String kind, String... roles) {
    exec(
        "INSERT INTO psc.invitation (id, tenant_id, identity_provider_id, email, kind, roles,"
            + " expires_at) VALUES (?, ?, ?, ?, ?, ?, now() + interval '1 day')",
        UUID.randomUUID(),
        tenant.id(),
        idpId,
        email,
        kind,
        roles);
  }

  /** Adds a non-home membership for an existing user (stands in for a future grant flow). */
  public static UUID guestMembership(Tenant tenant, UUID userId, String... roles) {
    UUID id = UUID.randomUUID();
    exec(
        "INSERT INTO psc.membership (id, tenant_id, user_id, kind, roles, is_home)"
            + " VALUES (?, ?, ?, 'external_assessor', ?, false)",
        id,
        tenant.id(),
        userId,
        roles);
    return id;
  }

  /** Limits all of the user's memberships to these products. */
  public static void scopeToProducts(UUID userId, String... productIds) {
    setScope(
        userId,
        "{\"type\":\"products\",\"productIds\":[\"" + String.join("\",\"", productIds) + "\"]}");
  }

  public static void setScope(UUID userId, String scopeJson) {
    exec("UPDATE psc.membership SET scope = CAST(? AS jsonb) WHERE user_id = ?", scopeJson, userId);
  }

  public static void revokeAll(UUID userId) {
    exec(
        "UPDATE psc.membership SET valid_to = now() - interval '1 second' WHERE user_id = ?",
        userId);
  }

  public static void suspend(Tenant tenant) {
    exec("UPDATE psc.tenant SET status = 'suspended' WHERE id = ?", tenant.id());
  }

  public static UUID userId(Tenant tenant, String subject) {
    try (Connection c = superuser();
        PreparedStatement s =
            c.prepareStatement(
                "SELECT id FROM psc.app_user WHERE identity_provider_id = ? AND subject = ?")) {
      s.setObject(1, tenant.idpId());
      s.setString(2, subject);
      try (var rs = s.executeQuery()) {
        if (!rs.next()) {
          throw new IllegalStateException("no user " + subject);
        }
        return rs.getObject(1, UUID.class);
      }
    } catch (SQLException e) {
      throw new IllegalStateException(e);
    }
  }

  public static UUID uuid(String sql, Object... args) {
    try (Connection c = superuser();
        PreparedStatement s = c.prepareStatement(sql)) {
      bind(c, s, args);
      try (var rs = s.executeQuery()) {
        if (!rs.next()) {
          throw new IllegalStateException("no row: " + sql);
        }
        return rs.getObject(1, UUID.class);
      }
    } catch (SQLException e) {
      throw new IllegalStateException(e);
    }
  }

  public static String text(String sql, Object... args) {
    try (Connection c = superuser();
        PreparedStatement s = c.prepareStatement(sql)) {
      bind(c, s, args);
      try (var rs = s.executeQuery()) {
        if (!rs.next()) {
          throw new IllegalStateException("no row: " + sql);
        }
        return rs.getString(1);
      }
    } catch (SQLException e) {
      throw new IllegalStateException(e);
    }
  }

  /** The first column of every row, as UUIDs. */
  public static java.util.List<UUID> uuids(String sql, Object... args) {
    try (Connection c = superuser();
        PreparedStatement s = c.prepareStatement(sql)) {
      bind(c, s, args);
      java.util.List<UUID> ids = new java.util.ArrayList<>();
      try (var rs = s.executeQuery()) {
        while (rs.next()) {
          ids.add(rs.getObject(1, UUID.class));
        }
      }
      return ids;
    } catch (SQLException e) {
      throw new IllegalStateException(e);
    }
  }

  public static long count(String sql, Object... args) {
    try (Connection c = superuser();
        PreparedStatement s = c.prepareStatement(sql)) {
      bind(c, s, args);
      try (var rs = s.executeQuery()) {
        rs.next();
        return rs.getLong(1);
      }
    } catch (SQLException e) {
      throw new IllegalStateException(e);
    }
  }

  /** A row as an earlier program left it: today's triggers do not look at it. */
  public static void asBefore(String sql, Object... args) {
    try (Connection c = superuser()) {
      c.setAutoCommit(false);
      c.createStatement().execute("SET LOCAL session_replication_role = replica");
      try (PreparedStatement s = c.prepareStatement(sql)) {
        bind(c, s, args);
        s.executeUpdate();
      }
      c.commit();
    } catch (SQLException e) {
      throw new IllegalStateException(e);
    }
  }

  public static void exec(String sql, Object... args) {
    try (Connection c = superuser();
        PreparedStatement s = c.prepareStatement(sql)) {
      bind(c, s, args);
      s.executeUpdate();
    } catch (SQLException e) {
      throw new IllegalStateException(e);
    }
  }

  private static void bind(Connection c, PreparedStatement s, Object... args) throws SQLException {
    for (int i = 0; i < args.length; i++) {
      if (args[i] instanceof String[] array) {
        s.setArray(i + 1, c.createArrayOf("text", array));
      } else {
        s.setObject(i + 1, args[i]);
      }
    }
  }

  /** Claims JSON for the mock IdP, with auth_time = now (a real authentication). */
  public static String claims(Tenant tenant, String email, boolean verified) {
    return claimsWithoutAuthTime(tenant, email, verified)
        .replace("}", ",\"auth_time\":" + java.time.Instant.now().getEpochSecond() + "}");
  }

  /** Claims JSON without auth_time (an IdP that does not report when the user authenticated). */
  public static String claimsWithoutAuthTime(Tenant tenant, String email, boolean verified) {
    return "{\"idp\":\""
        + tenant.idpKey()
        + "\",\"email\":\""
        + email
        + "\",\"email_verified\":"
        + verified
        + "}";
  }
}
