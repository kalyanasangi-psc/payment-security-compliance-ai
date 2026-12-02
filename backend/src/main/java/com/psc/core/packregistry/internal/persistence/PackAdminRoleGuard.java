package com.psc.core.packregistry.internal.persistence;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Review 1.3c M6 (interim, until IaC in 1.7): the pack operator command and its role {@code
 * psc_pack_admin} are for local bootstrap and tests only (ADR-0034 §8). Outside the {@code local}
 * and {@code test} profiles Core refuses to start unless:
 *
 * <ul>
 *   <li>{@code psc_pack_admin} cannot log in, and no role can SET or inherit it; an admin-only
 *       membership (the PostgreSQL 16+ grant to a non-superuser creator) is accepted only for the
 *       IaC role named in {@code psc.db.role-admin};
 *   <li>no non-superuser login role other than {@code psc_owner} and {@code psc_admin} can write
 *       the platform pack tables;
 *   <li>no non-superuser login role belongs to {@code pg_write_all_data} or bypasses RLS.
 * </ul>
 *
 * The same checks run every five minutes and log at ERROR when they fail (a change after start-up).
 * Superusers are break-glass and are not checked. {@code psc_owner} and {@code psc_admin} keep
 * their pack grants: that residual is recorded in the 1.3c review.
 */
@Component
public class PackAdminRoleGuard {

  static final String ROLE = "psc_pack_admin";
  static final Set<String> PACK_WRITERS = Set.of("psc_owner", "psc_admin");
  static final List<String> PACK_TABLES =
      List.of(
          "pack_version",
          "pack_artefact",
          "compliance_pack",
          "requirement",
          "testing_procedure",
          "rule_version",
          "pack_advisory",
          "standard_source",
          "pack_entitlement",
          "rules_runtime_version");

  private static final Logger LOG = LoggerFactory.getLogger(PackAdminRoleGuard.class);

  private final DataSource dataSource;
  private final boolean enforced;
  private final String roleAdmin;

  PackAdminRoleGuard(
      DataSource dataSource,
      Environment environment,
      @Value("${psc.db.role-admin:}") String roleAdmin)
      throws SQLException {
    this.dataSource = dataSource;
    this.enforced = !environment.acceptsProfiles(Profiles.of("local | test"));
    this.roleAdmin = roleAdmin.strip();
    if (enforced) {
      try (Connection c = dataSource.getConnection()) {
        check(c, ROLE, this.roleAdmin, PACK_WRITERS);
      }
    }
  }

  /** Re-check after start-up (review M6, LOW-1): a later ALTER ROLE or GRANT is reported. */
  @Scheduled(fixedDelayString = "${psc.db.role-check-interval:PT5M}")
  void recheck() {
    if (!enforced) {
      return;
    }
    try (Connection c = dataSource.getConnection()) {
      check(c, ROLE, roleAdmin, PACK_WRITERS);
    } catch (SQLException | IllegalStateException e) {
      LOG.error("SECURITY: pack role check failed: {}", e.getMessage());
    }
  }

  /** Every check; throws IllegalStateException naming each violation. */
  static void check(Connection c, String role, String roleAdmin, Set<String> packWriters)
      throws SQLException {
    List<String> violations = new ArrayList<>();
    violations.addAll(roleViolations(c, role, roleAdmin));
    violations.addAll(writerViolations(c, packWriters, role));
    if (!violations.isEmpty()) {
      throw new IllegalStateException(
          "database roles are not as required outside the local and test profiles (review 1.3c"
              + " M6): "
              + String.join("; ", violations));
    }
  }

  /** The pack operator role: NOLOGIN, no SET/INHERIT members, admin-only only for the IaC role. */
  static List<String> roleViolations(Connection c, String role, String roleAdmin)
      throws SQLException {
    List<String> violations = new ArrayList<>();
    try (PreparedStatement s =
        c.prepareStatement("SELECT rolcanlogin FROM pg_catalog.pg_roles WHERE rolname = ?")) {
      s.setString(1, role);
      try (ResultSet rs = s.executeQuery()) {
        if (!rs.next()) {
          // The migrations grant to the role, so it exists wherever Core runs.
          return List.of(role + " is missing");
        }
        if (rs.getBoolean(1)) {
          violations.add(role + " can log in");
        }
      }
    }
    try (PreparedStatement s =
        c.prepareStatement(
            "SELECT m.rolname, a.set_option OR a.inherit_option, a.admin_option"
                + " FROM pg_catalog.pg_auth_members a"
                + " JOIN pg_catalog.pg_roles r ON r.oid = a.roleid"
                + " JOIN pg_catalog.pg_roles m ON m.oid = a.member WHERE r.rolname = ?")) {
      s.setString(1, role);
      try (ResultSet rs = s.executeQuery()) {
        while (rs.next()) {
          String member = rs.getString(1);
          boolean usable = rs.getBoolean(2);
          if (usable || !member.equals(roleAdmin)) {
            violations.add(member + " is a member of " + role);
          }
        }
      }
    }
    return violations;
  }

  /**
   * Non-superuser login roles that can write the pack tables, beyond the allowed writers and the
   * pack operator role itself (reported separately); members of pg_write_all_data; BYPASSRLS.
   */
  static List<String> writerViolations(Connection c, Set<String> packWriters, String role)
      throws SQLException {
    List<String> violations = new ArrayList<>();
    StringBuilder writes = new StringBuilder();
    for (String table : PACK_TABLES) {
      if (writes.length() > 0) {
        writes.append(" OR ");
      }
      writes
          .append("has_table_privilege(r.oid, 'psc.")
          .append(table)
          .append("', 'INSERT, UPDATE, DELETE')");
    }
    try (PreparedStatement s =
        c.prepareStatement(
            "SELECT r.rolname,"
                + " ("
                + writes
                + ") AS writes,"
                + " pg_catalog.pg_has_role(r.oid, 'pg_write_all_data', 'USAGE') AS write_all,"
                + " r.rolbypassrls"
                + " FROM pg_catalog.pg_roles r WHERE r.rolcanlogin AND NOT r.rolsuper"
                + " ORDER BY r.rolname")) {
      try (ResultSet rs = s.executeQuery()) {
        while (rs.next()) {
          String name = rs.getString(1);
          if (rs.getBoolean(2) && !packWriters.contains(name) && !name.equals(role)) {
            violations.add(name + " can write pack tables");
          }
          if (rs.getBoolean(3)) {
            violations.add(name + " is a member of pg_write_all_data");
          }
          if (rs.getBoolean(4)) {
            violations.add(name + " bypasses row-level security");
          }
        }
      }
    }
    return violations;
  }
}
