package com.psc.core.shared.persistence;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The users of the business database and what each has of its own (ADR-0024 rev 6). Rights on
 * tables and functions come from the migrations. {@code db/init/00-roles.sql} creates the same
 * users for tests; a test compares the two.
 */
final class DatabaseRoles {

  /**
   * One user. All log in with an AWS role and none has a password. {@code usage}: may name things
   * in the schema {@code psc}.
   */
  record Role(String name, boolean login, boolean usage, Map<String, String> settings) {}

  static final String DATABASE = "psc";
  static final String SCHEMA = "psc";
  static final String OWNER = "psc_owner";

  /** AWS's administrator, no superuser. It exists before us, and its password is AWS's. */
  static final String MASTER = "psc_master";

  static final String READER = "psc_provenance_reader";
  static final String AWS_LOGIN = "rds_iam";
  static final String AWS_ADMINISTRATORS = "rds_superuser";

  /** AWS's own superuser, the only other user that may log in. */
  static final String AWS_SUPERUSER = "rdsadmin";

  private static final String SEARCH_PATH = "search_path";
  private static final String TIME_ZONE = "TimeZone";

  /**
   * What the two most powerful users change is logged: who, which table and how many rows. Not the
   * statement, which can hold a customer's values. Without {@code log_relation} the table would be
   * missing.
   */
  static final Map<String, String> LOGGED =
      ordered(
          "pgaudit.log", "ddl,role,write,misc",
          "pgaudit.log_relation", "on",
          "pgaudit.log_rows", "on",
          "pgaudit.log_statement", "off");

  /** Core's own limits are those of {@code psc.db.*}; these hold for whoever does not set them. */
  static final List<Role> ALL =
      List.of(
          // The migration tool holds its lock in a transaction that waits for all migrations.
          user(OWNER, false, false, limits(null, "10s", "1h", "1h"), LOGGED),
          user("psc_app", true, false, limits("30s", "5s", "60s", "5min")),
          user("psc_admin", true, false, limits("60s", "10s", "60s", "5min")),
          user("psc_events", true, true, limits("30s", "5s", "30s", "5min")),
          user("psc_audit", true, true, limits("4min", "10s", "60s", "10min")),
          user("psc_audit_verifier", true, true, limits("4min", "10s", "60s", "10min")),
          user("psc_audit_restore", true, true, limits("4min", "10s", "60s", "1h")),
          user("psc_provenance_verifier", true, true, limits("60s", "5s", "60s", "10min")),
          // Only for local use and tests (review 1.3c M6): here nobody can be it.
          new Role(
              "psc_pack_admin", false, true, settings(false, limits("60s", "10s", "60s", "5min"))),
          // Owns one function (V24).
          new Role(READER, false, true, Map.of()));

  private DatabaseRoles() {}

  @SafeVarargs
  private static Role user(String name, boolean usage, boolean utc, Map<String, String>... more) {
    return new Role(name, true, usage, settings(utc, more));
  }

  @SafeVarargs
  private static Map<String, String> settings(boolean utc, Map<String, String>... more) {
    Map<String, String> all = new LinkedHashMap<>();
    all.put(SEARCH_PATH, SCHEMA);
    if (utc) {
      all.put(TIME_ZONE, "UTC");
    }
    for (Map<String, String> m : more) {
      all.putAll(m);
    }
    return Map.copyOf(all);
  }

  private static Map<String, String> limits(
      String statement, String lock, String idleInTransaction, String transaction) {
    Map<String, String> limits = new LinkedHashMap<>();
    if (statement != null) {
      limits.put("statement_timeout", statement);
    }
    limits.put("lock_timeout", lock);
    limits.put("idle_in_transaction_session_timeout", idleInTransaction);
    limits.put("transaction_timeout", transaction);
    return limits;
  }

  private static Map<String, String> ordered(String... pairs) {
    Map<String, String> map = new LinkedHashMap<>();
    for (int i = 0; i < pairs.length; i += 2) {
      map.put(pairs[i], pairs[i + 1]);
    }
    return map;
  }
}
