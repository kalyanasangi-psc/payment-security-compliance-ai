package com.psc.core.shared.persistence;

import java.io.PrintStream;
import java.util.Map;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;

/**
 * The database migration job (review 1.3c M6 follow-up): runs the Flyway migrations as the owner
 * role and exits, so Core itself never holds the {@code psc_owner} credential outside local and
 * test. Packaged as its own artefact ({@code migrateJar}) and excluded from Core's {@code bootJar}.
 * Configuration comes from the environment: {@code PSC_DB_URL}, {@code PSC_DB_OWNER_USER} (default
 * {@code psc_owner}) and {@code PSC_DB_OWNER_PASSWORD}. Exit code 0 on success, 1 on failure, 2 on
 * missing configuration. The Jenkins/Kubernetes job that runs it before a deployment is IaC (1.7).
 */
public final class MigrateMain {

  private MigrateMain() {}

  public static void main(String[] args) {
    System.exit(run(System.getenv(), System.out));
  }

  static int run(Map<String, String> env, PrintStream out) {
    String url = env.getOrDefault("PSC_DB_URL", "");
    String user = env.getOrDefault("PSC_DB_OWNER_USER", "psc_owner");
    String password = env.getOrDefault("PSC_DB_OWNER_PASSWORD", "");
    if (url.isBlank() || password.isBlank()) {
      out.println("PSC_DB_URL and PSC_DB_OWNER_PASSWORD are required");
      return 2;
    }
    try {
      var result =
          Flyway.configure()
              .dataSource(url, user, password)
              .schemas("psc")
              .defaultSchema("psc")
              .createSchemas(false)
              .locations("classpath:db/migration")
              .load()
              .migrate();
      out.println(
          "Migrations applied: "
              + result.migrationsExecuted
              + "; schema version "
              + result.targetSchemaVersion);
      return 0;
    } catch (FlywayException e) {
      out.println("Migration failed: " + e.getMessage());
      return 1;
    }
  }
}
