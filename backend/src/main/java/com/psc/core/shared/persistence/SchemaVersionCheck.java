package com.psc.core.shared.persistence;

import java.io.IOException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.stereotype.Component;

/**
 * Migrations as a separate job (review 1.3c M6 follow-up). Outside the {@code local} and {@code
 * test} profiles Core refuses to start when:
 *
 * <ul>
 *   <li>it would migrate on start-up or holds an owner credential ({@code spring.flyway.enabled},
 *       {@code spring.flyway.password}, {@code PSC_DB_OWNER_PASSWORD}); or
 *   <li>a role Core connects as (application, admin, audit batch) is a superuser, a member of
 *       {@code psc_owner}, or owns objects in the {@code psc} schema (security review of this
 *       change, M2: a misconfigured user name must not make Core the table owner); or
 *   <li>the database schema (read as {@code psc_app} from {@code flyway_schema_history}) is older
 *       than the newest migration Core was built with.
 * </ul>
 */
@Component
public class SchemaVersionCheck {

  private static final Pattern MIGRATION = Pattern.compile("^V(\\d+)__.+\\.sql$");

  SchemaVersionCheck(
      DataSource dataSource,
      AdminDatabase admin,
      Environment environment,
      @Value("${psc.audit.db.user:psc_audit}") String auditUser,
      @Value("${PSC_DB_OWNER_USER:psc_owner}") String ownerUser,
      @Value("${psc.audit.db.password:}") String auditPassword,
      @Value("${spring.datasource.url:}") String url,
      @Value("${spring.flyway.enabled:false}") boolean migrateOnStart,
      @Value("${spring.flyway.password:}") String ownerPassword,
      @Value("${PSC_DB_OWNER_PASSWORD:}") String ownerSecret)
      throws SQLException, IOException {
    if (environment.acceptsProfiles(Profiles.of("local | test"))) {
      return;
    }
    if (migrateOnStart || !ownerPassword.isBlank() || !ownerSecret.isBlank()) {
      throw new IllegalStateException(
          "Core must not migrate or hold the owner credential outside the local and test profiles;"
              + " run the migration job instead (review 1.3c M6)");
    }
    List<String> problems = new ArrayList<>();
    try (Connection c = dataSource.getConnection()) {
      problems.addAll(ownerProblems(c, "application"));
      if (problems.isEmpty()) {
        require(appliedVersion(c), expectedVersion());
      }
    }
    if (admin.configured()) {
      try (Connection c = admin.connection()) {
        problems.addAll(ownerProblems(c, "admin"));
      }
    }
    if (auditUser.strip().equals("psc_owner") || auditUser.strip().equals(ownerUser.strip())) {
      problems.add("the audit batch user is the owner role");
    } else if (!auditPassword.isBlank()) {
      try (Connection c = DriverManager.getConnection(url, auditUser, auditPassword)) {
        problems.addAll(ownerProblems(c, "audit batch"));
      }
    }
    if (!problems.isEmpty()) {
      throw new IllegalStateException(
          "database roles are not as required (review 1.3c M6): " + String.join("; ", problems));
    }
  }

  /**
   * Why the connection's role must not be used by Core, if it must not: a superuser, or the owner
   * (or a member of the owner, whatever its name) of any relation or function in {@code psc}.
   */
  public static List<String> ownerProblems(Connection c, String label) throws SQLException {
    List<String> problems = new ArrayList<>();
    try (PreparedStatement s =
            c.prepareStatement(
                "SELECT r.rolsuper,"
                    + " EXISTS (SELECT 1 FROM pg_catalog.pg_class k"
                    + "   JOIN pg_catalog.pg_namespace n ON n.oid = k.relnamespace"
                    + "   WHERE n.nspname = 'psc'"
                    + "   AND pg_catalog.pg_has_role(current_user, k.relowner, 'MEMBER'))"
                    + " OR EXISTS (SELECT 1 FROM pg_catalog.pg_proc p"
                    + "   JOIN pg_catalog.pg_namespace n ON n.oid = p.pronamespace"
                    + "   WHERE n.nspname = 'psc'"
                    + "   AND pg_catalog.pg_has_role(current_user, p.proowner, 'MEMBER'))"
                    + " FROM pg_catalog.pg_roles r WHERE r.rolname = current_user");
        ResultSet rs = s.executeQuery()) {
      if (!rs.next()) {
        return List.of(label + " role not found");
      }
      if (rs.getBoolean(1)) {
        problems.add(label + " role is a superuser");
      }
      if (rs.getBoolean(2)) {
        problems.add(label + " role owns, or is a member of the owner of, objects in psc");
      }
    }
    return problems;
  }

  /** Throws unless the applied schema version is at least the expected one. */
  static void require(int applied, int expected) {
    if (applied < expected) {
      throw new IllegalStateException(
          "database schema version "
              + applied
              + " is older than "
              + expected
              + "; run the migration job first");
    }
  }

  /** The highest successfully applied versioned migration, or 0. */
  static int appliedVersion(Connection c) throws SQLException {
    try (PreparedStatement s =
            c.prepareStatement(
                "SELECT coalesce(max(version::integer), 0) FROM psc.flyway_schema_history"
                    + " WHERE success AND version IS NOT NULL");
        ResultSet rs = s.executeQuery()) {
      rs.next();
      return rs.getInt(1);
    }
  }

  /** The highest migration version packaged with Core. */
  static int expectedVersion() throws IOException {
    int max = 0;
    for (Resource r :
        new PathMatchingResourcePatternResolver()
            .getResources("classpath*:db/migration/V*__*.sql")) {
      Matcher m = MIGRATION.matcher(r.getFilename() == null ? "" : r.getFilename());
      if (m.matches()) {
        max = Math.max(max, Integer.parseInt(m.group(1)));
      }
    }
    return max;
  }
}
