package com.psc.core.shared.persistence;

import com.psc.core.shared.dlp.CommandLogging;
import java.io.IOException;
import java.io.PrintStream;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.json.JsonMapper;

/**
 * Sets up the business database of a cell on AWS (ADR-0024 rev 6), before the first migration and
 * after a change of {@link DatabaseRoles}: the database, its users, their limits and the logging of
 * what the two most powerful ones change.
 *
 * <ul>
 *   <li>{@code check}, or no argument: compares and changes nothing;
 *   <li>{@code apply}: makes what is missing, then compares again.
 * </ul>
 *
 * <p>Environment: {@code PSC_DB_URL} ({@link AwsDatabase}) and {@code PSC_DB_MASTER_SECRET_ARN}
 * ({@link MasterPassword}). Credentials come only from the workload's own role. Prints one JSON
 * line: names of users and settings, never a value. Exit 0 = as listed, 1 = something is missing or
 * should not be there, 2 = settings or environment.
 */
public final class DatabaseSetupMain {

  static final String CHECK = "check";
  static final String APPLY = "apply";
  private static final String APPLICATION = "psc-database-setup";
  private static final JsonMapper JSON = JsonMapper.builder().build();

  private DatabaseSetupMain() {}

  public static void main(String[] args) {
    CommandLogging.configure();
    System.exit(
        run(
            System.getenv(),
            args,
            System.out,
            MasterPassword.from(AwsWorkload.credentials(), null),
            Map.of()));
  }

  /** {@code transport} is empty except in tests. */
  static int run(
      Map<String, String> env,
      String[] args,
      PrintStream out,
      MasterPassword.Source source,
      Map<String, String> transport) {
    Map<String, Object> line = new LinkedHashMap<>();
    line.put("tool", "database-setup");
    int code = 2;
    try {
      String mode = args.length == 0 ? CHECK : args[0];
      if (args.length > 1 || !List.of(CHECK, APPLY).contains(mode)) {
        throw new IllegalArgumentException("the argument must be check or apply");
      }
      line.put("mode", mode);
      AwsWorkload.refuseOtherSources(env, System.getProperties().stringPropertyNames());
      AwsDatabase database = AwsDatabase.of(env);
      String secret = MasterPassword.secretArn(env, database);
      line.put("database", database.host());
      String password = source.read(secret, database.region());
      code = work(database, password, transport, mode.equals(APPLY), line);
      line.put("status", code == 0 ? "ok" : "attention");
    } catch (DatabaseSetup.StepFailed e) {
      error(line, e);
      line.put("step", e.step());
      line.put("sqlState", e.getSQLState());
    } catch (SQLException e) {
      // Its message can carry data.
      error(line, e);
      line.put("sqlState", e.getSQLState());
    } catch (IOException | IllegalArgumentException | IllegalStateException e) {
      error(line, e);
      if (e.getClass() == IllegalArgumentException.class) {
        line.put("message", e.getMessage());
      }
    }
    out.println(JSON.writeValueAsString(line));
    return code;
  }

  private static int work(
      AwsDatabase database,
      String password,
      Map<String, String> transport,
      boolean apply,
      Map<String, Object> line)
      throws SQLException {
    try (Connection first =
        database.administer(true, DatabaseRoles.MASTER, password, APPLICATION, transport)) {
      DatabaseSetup.requireMaster(first);
      if (!DatabaseSetup.databaseExists(first)) {
        if (!apply) {
          line.put("missing", List.of("the database " + DatabaseRoles.DATABASE));
          return 1;
        }
        DatabaseSetup.createDatabase(first);
      }
    }
    try (Connection c =
        database.administer(false, DatabaseRoles.MASTER, password, APPLICATION, transport)) {
      DatabaseSetup.requireMaster(c);
      if (apply) {
        line.put("made", DatabaseSetup.apply(c));
      }
      List<DatabaseSetup.Deviation> found = DatabaseSetup.check(c);
      line.put("missing", texts(found, true));
      line.put("unexpected", texts(found, false));
      return found.isEmpty() ? 0 : 1;
    }
  }

  private static List<String> texts(List<DatabaseSetup.Deviation> found, boolean missing) {
    return found.stream()
        .filter(d -> d.missing() == missing)
        .map(DatabaseSetup.Deviation::text)
        .toList();
  }

  private static void error(Map<String, Object> line, Exception e) {
    line.put("status", "error");
    line.put("error", e.getClass().getSimpleName());
  }
}
