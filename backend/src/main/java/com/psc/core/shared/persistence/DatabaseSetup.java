package com.psc.core.shared.persistence;

import static com.psc.core.shared.persistence.DatabaseRoles.AWS_ADMINISTRATORS;
import static com.psc.core.shared.persistence.DatabaseRoles.AWS_LOGIN;
import static com.psc.core.shared.persistence.DatabaseRoles.AWS_SUPERUSER;
import static com.psc.core.shared.persistence.DatabaseRoles.DATABASE;
import static com.psc.core.shared.persistence.DatabaseRoles.MASTER;
import static com.psc.core.shared.persistence.DatabaseRoles.OWNER;
import static com.psc.core.shared.persistence.DatabaseRoles.READER;
import static com.psc.core.shared.persistence.DatabaseRoles.SCHEMA;

import com.psc.core.shared.persistence.DatabaseRoles.Role;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Compares the business database with {@link DatabaseRoles}, and makes what is missing (ADR-0024
 * rev 6). Works as {@code psc_master}, which is no superuser on AWS. Everything but the creation of
 * the database is one transaction, so a run that breaks off leaves nothing half done, and the
 * membership by which {@code psc_master} acts for {@code psc_owner} never outlives it.
 *
 * <p>What is there and should not be is only reported: a job must not take away what a person may
 * have needed, and whoever put it there should be found first.
 */
final class DatabaseSetup {

  /** Something that is not as listed. {@code repair} is null where only a person may decide. */
  record Deviation(String text, String repair) {
    boolean missing() {
      return repair != null;
    }
  }

  /** The step that failed, for the report: AWS may refuse one that works elsewhere. */
  static final class StepFailed extends SQLException {
    private static final long serialVersionUID = 1L;
    private final String step;

    StepFailed(String step, SQLException cause) {
      super("failed: " + step, cause.getSQLState(), cause);
      this.step = step;
    }

    String step() {
      return step;
    }
  }

  private static final String AUDIT_EXTENSION = "pgaudit";
  private static final String ACTING = "membership " + MASTER + " in " + OWNER;
  private static final Set<String> AWS_DATABASES =
      Set.of("postgres", "rdsadmin", "template0", "template1");
  private static final Set<String> AWS_SCHEMAS = Set.of("public", "information_schema");
  private static final String NAMES = names();

  private DatabaseSetup() {}

  /** The only statement outside a transaction: PostgreSQL allows no other way. */
  static void createDatabase(Connection first) throws SQLException {
    // The owner is set later, in the transaction. UTF8: the audit chains need it.
    run(
        first,
        "create the database",
        "CREATE DATABASE " + DATABASE + " ENCODING 'UTF8' TEMPLATE template0");
  }

  static boolean databaseExists(Connection c) throws SQLException {
    return !strings(c, "SELECT datname FROM pg_database WHERE datname = '" + DATABASE + "'")
        .isEmpty();
  }

  /** The session must be the administrator's, and that must be no superuser. */
  static void requireMaster(Connection c) throws SQLException {
    if (!strings(
            c,
            "SELECT rolname FROM pg_roles WHERE rolname = session_user AND NOT rolsuper"
                + " AND session_user = current_user")
        .equals(List.of(MASTER))) {
      throw new IllegalStateException("the database session is not " + MASTER + "'s");
    }
  }

  /** Makes what is missing, in one transaction. Returns what it made. */
  static List<String> apply(Connection c) throws SQLException {
    c.setAutoCommit(false);
    boolean ended = false;
    try {
      run(c, "set the limits of this session", "SET LOCAL lock_timeout = '10s'");
      // Somebody else's membership would be taken away together with ours, so a person must look.
      if (check(c).stream().anyMatch(d -> d.text().startsWith(ACTING))) {
        return List.of();
      }
      List<String> made = new ArrayList<>();
      // Each pass can uncover more: the rights on a schema are seen only once it is there.
      List<Deviation> missing = missing(c);
      boolean acting = false;
      for (int pass = 0; !missing.isEmpty() && pass < 5; pass++) {
        for (Deviation d : missing) {
          if (!acting && !d.repair().startsWith("CREATE ROLE")) {
            run(
                c,
                "act for " + OWNER,
                "GRANT " + OWNER + " TO " + MASTER + " WITH INHERIT TRUE, SET TRUE");
            acting = true;
          }
          run(c, d.text(), d.repair());
          made.add(d.text());
        }
        missing = missing(c);
      }
      if (acting) {
        run(c, "stop acting for " + OWNER, "REVOKE " + OWNER + " FROM " + MASTER);
      }
      c.commit();
      ended = true;
      return made;
    } finally {
      if (ended || rolledBack(c)) {
        // This would commit a transaction that is still open.
        c.setAutoCommit(true);
      }
    }
  }

  /** False if the connection is lost; the server then ends the transaction, without a commit. */
  private static boolean rolledBack(Connection c) {
    try {
      c.rollback();
      return true;
    } catch (SQLException e) {
      return false;
    }
  }

  private static List<Deviation> missing(Connection c) throws SQLException {
    return check(c).stream().filter(Deviation::missing).toList();
  }

  /** Everything that is not as listed; reads only. */
  static List<Deviation> check(Connection c) throws SQLException {
    List<Deviation> found = new ArrayList<>();
    roles(c, found);
    memberships(c, found);
    settings(c, found);
    databases(c, found);
    schemas(c, found);
    objects(c, found);
    return found;
  }

  private static void roles(Connection c, List<Deviation> found) throws SQLException {
    Map<String, Boolean> logins = new HashMap<>();
    try (Statement s = c.createStatement();
        ResultSet rs =
            s.executeQuery(
                "SELECT rolname, rolcanlogin, rolsuper OR rolcreatedb OR rolcreaterole"
                    + " OR rolreplication OR rolbypassrls, NOT rolinherit OR rolconnlimit <> -1"
                    + " OR rolvaliduntil IS NOT NULL"
                    + " FROM pg_roles ORDER BY rolname")) {
      while (rs.next()) {
        String name = rs.getString(1);
        logins.put(name, rs.getBoolean(2));
        boolean ours = DatabaseRoles.ALL.stream().anyMatch(r -> r.name().equals(name));
        if (ours && rs.getBoolean(3)) {
          report(found, name + " has a right over the whole server");
        }
        if (ours && rs.getBoolean(4)) {
          report(found, name + " has other attributes than listed");
        }
        if (!ours && rs.getBoolean(2) && !Set.of(MASTER, AWS_SUPERUSER).contains(name)) {
          report(found, "another user can log in: " + name);
        }
      }
    }
    for (Role role : DatabaseRoles.ALL) {
      Boolean login = logins.get(role.name());
      if (login == null) {
        found.add(
            new Deviation(
                "user " + role.name(),
                "CREATE ROLE "
                    + role.name()
                    + (role.login() ? " LOGIN" : " NOLOGIN")
                    + " NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS INHERIT"));
      } else if (login != role.login()) {
        report(found, role.name() + (login ? " can log in" : " cannot log in"));
      }
    }
  }

  private static void memberships(Connection c, List<Deviation> found) throws SQLException {
    Set<String> expected = new TreeSet<>();
    for (Role role : DatabaseRoles.ALL) {
      if (role.login()) {
        expected.add(role.name() + " in " + AWS_LOGIN + ", inherits, may become it");
      }
    }
    // The one function's owner; an inherited right would open every tenant's evidence (V24).
    expected.add(OWNER + " in " + READER + ", may become it");
    Set<String> actual = new TreeSet<>();
    try (Statement s = c.createStatement();
        ResultSet rs =
            s.executeQuery(
                // Also what a user has through a group of a group. What AWS gives its own
                // administrators is not ours to judge.
                "WITH RECURSIVE held(oid) AS (SELECT oid FROM pg_roles WHERE rolname IN ("
                    + NAMES
                    + ",'"
                    + MASTER
                    + "') UNION SELECT a.roleid FROM pg_auth_members a"
                    + " JOIN held h ON h.oid = a.member JOIN pg_roles g ON g.oid = a.roleid"
                    + " WHERE g.rolname <> '"
                    + AWS_ADMINISTRATORS
                    + "') SELECT m.rolname, g.rolname, bool_or(a.inherit_option), bool_or(a.set_option),"
                    + " bool_or(a.admin_option) FROM pg_auth_members a"
                    + " JOIN pg_roles g ON g.oid = a.roleid JOIN pg_roles m ON m.oid = a.member"
                    + " WHERE g.rolname IN ("
                    + NAMES
                    + ") OR a.member IN (SELECT oid FROM held) GROUP BY 1, 2")) {
      while (rs.next()) {
        String member = rs.getString(1);
        String group = rs.getString(2);
        boolean usable = rs.getBoolean(3) || rs.getBoolean(4);
        // PostgreSQL gives the creator of a user the right to hand it out, and only that.
        boolean creator = member.equals(MASTER) && isListed(group) && !usable;
        if (!creator && !(member.equals(MASTER) && group.equals(AWS_ADMINISTRATORS))) {
          actual.add(
              member
                  + " in "
                  + group
                  + (rs.getBoolean(3) ? ", inherits" : "")
                  + (rs.getBoolean(4) ? ", may become it" : "")
                  + (rs.getBoolean(5) ? ", may hand it out" : ""));
        }
      }
    }
    for (String extra : actual) {
      if (!expected.contains(extra)) {
        report(found, "membership " + extra);
      }
    }
    for (String wanted : expected) {
      String pair = wanted.substring(0, wanted.indexOf(','));
      // One with other options is reported above and stays.
      if (actual.stream().noneMatch(a -> a.startsWith(pair + ",") || a.equals(pair))) {
        String member = pair.substring(0, pair.indexOf(' '));
        String group = pair.substring(pair.lastIndexOf(' ') + 1);
        found.add(
            new Deviation(
                "membership " + wanted,
                "GRANT "
                    + group
                    + " TO "
                    + member
                    + (group.equals(READER)
                        ? " WITH INHERIT FALSE, SET TRUE"
                        : " WITH INHERIT TRUE, SET TRUE")));
      }
    }
  }

  private static void settings(Connection c, List<Deviation> found) throws SQLException {
    Map<String, Map<String, String>> expected = new LinkedHashMap<>();
    DatabaseRoles.ALL.forEach(r -> expected.put(r.name(), r.settings()));
    expected.put(MASTER, DatabaseRoles.LOGGED);
    Map<String, Map<String, String>> actual = new HashMap<>();
    try (Statement s = c.createStatement();
        ResultSet rs =
            s.executeQuery(
                "SELECT r.rolname, d.datname, split_part(x, '=', 1),"
                    + " substr(x, strpos(x, '=') + 1)"
                    + " FROM pg_db_role_setting g LEFT JOIN pg_roles r ON r.oid = g.setrole"
                    + " LEFT JOIN pg_database d ON d.oid = g.setdatabase"
                    + " CROSS JOIN unnest(g.setconfig) x ORDER BY 1, 2, 3")) {
      while (rs.next()) {
        String user = rs.getString(1);
        String database = rs.getString(2);
        String setting = rs.getString(3);
        if (database == null && expected.containsKey(user)) {
          actual.computeIfAbsent(user, u -> new TreeMap<>()).put(setting, rs.getString(4));
        } else if (DATABASE.equals(database) || user == null && database == null) {
          report(
              found,
              "setting "
                  + setting
                  + " of "
                  + (user == null ? "every user" : user)
                  + " in "
                  + (database == null ? "every database" : database));
        } else if (expected.containsKey(user)) {
          report(found, "setting " + setting + " of " + user + " in " + database);
        }
      }
    }
    expected.forEach((user, wanted) -> {
      Map<String, String> there = actual.getOrDefault(user, Map.of());
      for (String setting : new TreeSet<>(wanted.keySet())) {
        String value = wanted.get(setting);
        String text = "setting " + setting + " of " + user;
        if (!there.containsKey(setting)) {
          found.add(
              new Deviation(text, "ALTER ROLE " + user + " SET " + setting + " = '" + value + "'"));
        } else if (!there.get(setting).equals(value)) {
          report(found, text + " is not " + value);
        }
      }
      for (String extra : there.keySet()) {
        if (!wanted.containsKey(extra)) {
          report(found, "setting " + extra + " of " + user + " is not listed");
        }
      }
    });
  }

  private static void databases(Connection c, List<Deviation> found) throws SQLException {
    try (Statement s = c.createStatement();
        ResultSet rs =
            s.executeQuery(
                "SELECT datname, pg_get_userbyid(datdba), pg_encoding_to_char(encoding),"
                    + " datacl IS NOT NULL FROM pg_database ORDER BY datname")) {
      while (rs.next()) {
        String name = rs.getString(1);
        if (!name.equals(DATABASE)) {
          if (!AWS_DATABASES.contains(name)) {
            report(found, "another database: " + name);
          }
          continue;
        }
        if (rs.getString(2).equals(MASTER)) {
          found.add(
              new Deviation(
                  "owner of the database", "ALTER DATABASE " + DATABASE + " OWNER TO " + OWNER));
        } else if (!rs.getString(2).equals(OWNER)) {
          report(found, "the database belongs to " + rs.getString(2));
        }
        if (!"UTF8".equals(rs.getString(3))) {
          report(found, "the database is not UTF8");
        }
        if (rs.getBoolean(4)) {
          report(found, "the rights on the database were changed");
        }
      }
    }
    if (strings(c, "SELECT extname FROM pg_extension WHERE extname = '" + AUDIT_EXTENSION + "'")
        .isEmpty()) {
      found.add(
          new Deviation(
              "extension " + AUDIT_EXTENSION,
              "CREATE EXTENSION " + AUDIT_EXTENSION + " SCHEMA public"));
    }
  }

  private static void schemas(Connection c, List<Deviation> found) throws SQLException {
    Map<String, String> owners = new TreeMap<>();
    try (Statement s = c.createStatement();
        ResultSet rs =
            s.executeQuery(
                "SELECT nspname, pg_get_userbyid(nspowner) FROM pg_namespace"
                    + " WHERE nspname !~ '^pg_'")) {
      while (rs.next()) {
        owners.put(rs.getString(1), rs.getString(2));
      }
    }
    for (Map.Entry<String, String> schema : owners.entrySet()) {
      if (schema.getKey().equals(SCHEMA)) {
        if (!schema.getValue().equals(OWNER)) {
          report(found, "the schema " + SCHEMA + " belongs to " + schema.getValue());
        }
      } else if (!AWS_SCHEMAS.contains(schema.getKey())) {
        report(found, "another schema: " + schema.getKey());
      }
    }
    if (!owners.containsKey(SCHEMA)) {
      found.add(
          new Deviation("schema " + SCHEMA, "CREATE SCHEMA " + SCHEMA + " AUTHORIZATION " + OWNER));
    }
    Set<String> expected = new TreeSet<>();
    for (Role role : DatabaseRoles.ALL) {
      if (role.usage()) {
        expected.add(role.name());
      }
    }
    Set<String> there = new TreeSet<>();
    try (Statement s = c.createStatement();
        ResultSet rs =
            s.executeQuery(
                "SELECT n.nspname, CASE a.grantee WHEN 0 THEN 'everybody'"
                    + " ELSE pg_get_userbyid(a.grantee) END AS who,"
                    + " string_agg(a.privilege_type || CASE WHEN a.is_grantable"
                    + " THEN ' to hand out' ELSE '' END, ', ' ORDER BY a.privilege_type)"
                    + " FROM pg_namespace n CROSS JOIN aclexplode(n.nspacl) a"
                    + " WHERE n.nspname IN ('"
                    + SCHEMA
                    + "', 'public') AND a.grantee <> n.nspowner GROUP BY 1, 2 ORDER BY 1, 2")) {
      while (rs.next()) {
        String schema = rs.getString(1);
        String who = rs.getString(2);
        String rights = rs.getString(3);
        if (schema.equals("public") && who.equals("everybody") && rights.equals("USAGE")) {
          found.add(
              new Deviation(
                  "nobody uses the schema public", "REVOKE ALL ON SCHEMA public FROM PUBLIC"));
        } else if (schema.equals(SCHEMA) && expected.contains(who) && rights.equals("USAGE")) {
          there.add(who);
        } else {
          report(found, who + " has " + rights + " on the schema " + schema);
          there.add(who);
        }
      }
    }
    for (String who : expected) {
      if (OWNER.equals(owners.get(SCHEMA)) && !there.contains(who)) {
        found.add(
            new Deviation(
                "use of the schema " + SCHEMA + " by " + who,
                "GRANT USAGE ON SCHEMA " + SCHEMA + " TO " + who));
      }
    }
  }

  /**
   * Ways to a right that do not show in the list of users. Which user may use which table comes
   * from the migrations and is not compared.
   */
  private static void objects(Connection c, List<Deviation> found) throws SQLException {
    for (String text :
        strings(
            c,
            "SELECT 'rights given in advance on new objects of ' || pg_get_userbyid(defaclrole)"
                + " FROM pg_default_acl"
                + " UNION SELECT 'a right to change the setting ' || p.parname || ' for '"
                + " || CASE a.grantee WHEN 0 THEN 'everybody' ELSE pg_get_userbyid(a.grantee) END"
                + " FROM pg_parameter_acl p CROSS JOIN aclexplode(p.paracl) a"
                + " WHERE a.grantee = 0 OR pg_get_userbyid(a.grantee) IN ("
                + NAMES
                + ",'"
                + AWS_LOGIN
                + "') UNION SELECT 'another extension: ' || extname FROM pg_extension"
                + " WHERE extname NOT IN ('plpgsql', '"
                + AUDIT_EXTENSION
                + "') UNION SELECT o.name || ' belongs to ' || pg_get_userbyid(o.owner) FROM ("
                + "SELECT relname AS name, relowner AS owner, relnamespace AS schema FROM pg_class"
                + " UNION ALL SELECT proname, proowner, pronamespace FROM pg_proc) o"
                + " JOIN pg_namespace n ON n.oid = o.schema WHERE n.nspname = '"
                + SCHEMA
                + "' AND pg_get_userbyid(o.owner) <> '"
                + OWNER
                + "' AND (o.name::text, pg_get_userbyid(o.owner)::text)"
                + " <> ('evidence_provenance_facts', '"
                + READER
                + "') UNION SELECT 'everybody has rights on ' || r.relname FROM pg_class r"
                + " JOIN pg_namespace n ON n.oid = r.relnamespace"
                + " CROSS JOIN aclexplode(r.relacl) a WHERE n.nspname = '"
                + SCHEMA
                + "' AND a.grantee = 0"
                + " UNION SELECT 'everybody has rights on ' || r.relname || '.' || t.attname"
                + " FROM pg_attribute t JOIN pg_class r ON r.oid = t.attrelid"
                + " JOIN pg_namespace n ON n.oid = r.relnamespace"
                + " CROSS JOIN aclexplode(t.attacl) a WHERE n.nspname = '"
                + SCHEMA
                + "' AND a.grantee = 0"
                // The one function that reads the evidence metadata of every tenant (V24).
                + " UNION SELECT p.proname || ' may be called by ' || pg_get_userbyid(a.grantee)"
                + " FROM pg_proc p CROSS JOIN aclexplode(p.proacl) a"
                + " WHERE p.proname = 'evidence_provenance_facts' AND a.grantee <> 0"
                + " AND pg_get_userbyid(a.grantee) NOT IN ('"
                + READER
                + "', 'psc_provenance_verifier')"
                // Without a list of rights everybody may call a function.
                + " UNION SELECT 'everybody may call ' || p.proname FROM pg_proc p"
                + " JOIN pg_namespace n ON n.oid = p.pronamespace CROSS JOIN"
                + " aclexplode(coalesce(p.proacl, acldefault('f', p.proowner))) a"
                + " WHERE n.nspname = '"
                + SCHEMA
                + "' AND p.prosecdef AND p.prorettype <> 'trigger'::regtype AND a.grantee = 0"
                + " ORDER BY 1")) {
      report(found, text);
    }
  }

  private static boolean isListed(String name) {
    return DatabaseRoles.ALL.stream().anyMatch(r -> r.name().equals(name));
  }

  private static void report(List<Deviation> found, String text) {
    found.add(new Deviation(text, null));
  }

  private static void run(Connection c, String step, String sql) throws SQLException {
    try (Statement s = c.createStatement()) {
      s.execute(sql);
    } catch (SQLException e) {
      throw new StepFailed(step, e);
    }
  }

  private static List<String> strings(Connection c, String sql) throws SQLException {
    List<String> values = new ArrayList<>();
    try (Statement s = c.createStatement();
        ResultSet rs = s.executeQuery(sql)) {
      while (rs.next()) {
        values.add(rs.getString(1));
      }
    }
    return values;
  }

  private static String names() {
    List<String> quoted = DatabaseRoles.ALL.stream().map(r -> "'" + r.name() + "'").toList();
    return String.join(",", quoted);
  }
}
