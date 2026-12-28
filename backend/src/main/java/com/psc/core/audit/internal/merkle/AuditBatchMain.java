package com.psc.core.audit.internal.merkle;

import com.psc.core.audit.internal.persistence.AuditBatchStore;
import com.psc.core.audit.internal.restore.AuditRestoreMain;
import com.psc.core.shared.dlp.CommandLogging;
import com.psc.core.shared.persistence.AwsDatabase;
import com.psc.core.shared.persistence.AwsWorkload;
import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.json.JsonMapper;

/**
 * The audit batcher as a program of its own (ADR-0017 amendment 5): {@code ./gradlew auditBatch}.
 * Outside local and test it must not run inside Core, whose role may not write anchors.
 *
 * <ul>
 *   <li>no argument: seals and anchors every {@code PSC_AUDIT_BATCH_INTERVAL} until it is stopped;
 *   <li>{@code anchor-pending}: anchors the batches that have no anchor yet, seals nothing, and
 *       ends. The restore procedure needs this before the fence.
 * </ul>
 *
 * <p>Environment: {@code PSC_DB_URL}, optional {@code PSC_DB_AUDIT_USER} (only {@code psc_audit} is
 * accepted), {@code PSC_AUDIT_BATCH_INTERVAL} (default PT5M), {@code PSC_AUDIT_BATCH_CAP} (default
 * 100000), and the store ({@link AnchorStores}). With anchors in S3 the address must be the one of
 * {@link AwsDatabase}, and the program logs in with its AWS role; a password is refused. Local
 * anchors need {@code PSC_DB_AUDIT_PASSWORD} and a database whose {@code psc.cluster_id} is a local
 * or test one. Prints one JSON line per run, counts only. Exit 0 = done, 1 = {@code anchor-pending}
 * could not anchor everything, 2 = settings or environment. Stopped by a signal, the JVM exits with
 * 128 plus its number.
 */
public final class AuditBatchMain {

  private static final Logger LOG = LoggerFactory.getLogger(AuditBatchMain.class);
  static final String ANCHOR_PENDING = "anchor-pending";

  /** On AWS a database is known by its address, whose name holds its generation. */
  private record OnAws(AwsDatabase database) implements AuditBatcher.Identity {
    @Override
    public String of(Connection c) {
      return database.host();
    }

    @Override
    public boolean restored() {
      return database.restored();
    }
  }

  private static final String PASSWORD = "PSC_DB_AUDIT_PASSWORD";
  private static final String BATCH_ROLE = "psc_audit";
  // Kubernetes kills the program 30 seconds after asking it to stop. An unfinished run is safe:
  // its batches are anchored by the next one.
  private static final long STOP_WAIT_SECONDS = 25;
  private static final JsonMapper JSON = JsonMapper.builder().build();

  private AuditBatchMain() {}

  public static void main(String[] args) {
    CommandLogging.configure();
    CountDownLatch stop = new CountDownLatch(1);
    CountDownLatch finished = new CountDownLatch(1);
    Runtime.getRuntime().addShutdownHook(new Thread(() -> awaitEnd(stop, finished), "audit-stop"));
    int code = 2;
    boolean reported = false;
    try {
      code =
          run(
              System.getenv(),
              args,
              System.out,
              AnchorStores::forBatcher,
              AwsDatabase.Access.workload(),
              stop);
      reported = true;
    } finally {
      if (!reported) {
        LOG.error("Audit batcher ended by an unexpected error");
      }
      finished.countDown();
      // Not while the hook runs: exit would wait for it, and the hook has what it waits for.
      if (stop.getCount() > 0) {
        System.exit(code);
      }
    }
  }

  private static void awaitEnd(CountDownLatch stop, CountDownLatch finished) {
    stop.countDown();
    try {
      if (!finished.await(STOP_WAIT_SECONDS, TimeUnit.SECONDS)) {
        LOG.warn("Audit batcher stopped during a run; the next one completes it");
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  static int run(
      Map<String, String> env,
      String[] args,
      PrintStream out,
      AnchorStores.Opener opener,
      AwsDatabase.Access access,
      CountDownLatch stop) {
    AuditBatcher batcher;
    Duration interval;
    boolean pendingOnly;
    try {
      pendingOnly = args.length == 1 && ANCHOR_PENDING.equals(args[0]);
      if (args.length > 0 && !pendingOnly) {
        throw new IllegalArgumentException("unknown argument");
      }
      interval = Duration.parse(env.getOrDefault("PSC_AUDIT_BATCH_INTERVAL", "PT5M"));
      if (interval.compareTo(Duration.ofSeconds(1)) < 0
          || interval.compareTo(Duration.ofHours(1)) > 0) {
        throw new IllegalArgumentException("PSC_AUDIT_BATCH_INTERVAL must be PT1S to PT1H");
      }
      int cap = Integer.parseInt(env.getOrDefault("PSC_AUDIT_BATCH_CAP", "100000"));
      if (!BATCH_ROLE.equals(env.getOrDefault("PSC_DB_AUDIT_USER", BATCH_ROLE))) {
        throw new IllegalArgumentException("PSC_DB_AUDIT_USER must be " + BATCH_ROLE);
      }
      AuditBatcher.Connections login;
      AuditBatcher.Identity identity;
      boolean aws = AnchorStores.isS3(env);
      if (aws) {
        // A password would open a copy of the database as well.
        for (String name : List.of(PASSWORD, "PSC_AUDIT_CLUSTER_ID")) {
          if (!env.getOrDefault(name, "").isBlank()) {
            throw new IllegalArgumentException(name + " must not be set with anchors in S3");
          }
        }
        AwsDatabase database = AnchorStores.database(env);
        login =
            () ->
                database.connect(
                    BATCH_ROLE,
                    access.tokens().create(database, BATCH_ROLE),
                    "psc-audit-batcher",
                    access.transport());
        identity = new OnAws(database);
      } else {
        String url = AnchorStores.databaseUrl(env);
        String password = AwsWorkload.required(env, PASSWORD);
        login =
            () -> DriverManager.getConnection(url, AuditBatchJob.properties(BATCH_ROLE, password));
        identity = AuditBatchStore::serverClusterId;
      }
      // Checked on every connection: the address can lead to another database between two runs,
      // and an anchor of the wrong database cannot be taken back.
      AuditBatcher.Connections connections =
          () -> {
            Connection c = login.open();
            boolean accepted = false;
            try {
              requireIdentity(c, aws);
              accepted = true;
              return c;
            } finally {
              if (!accepted) {
                c.close();
              }
            }
          };
      AnchorStore anchors = opener.open(env);
      connections.open().close();
      batcher = new AuditBatcher(connections, identity, anchors, cap);
    } catch (SQLException
        | IOException
        | IllegalArgumentException
        | IllegalStateException
        | DateTimeParseException e) {
      // The type only, except for our own messages: others may carry data.
      Map<String, Object> line = line("error");
      line.put("error", e.getClass().getSimpleName());
      if (e.getClass() == IllegalArgumentException.class) {
        line.put("message", e.getMessage());
      }
      out.println(JSON.writeValueAsString(line));
      return 2;
    }
    if (pendingOnly) {
      return anchorPending(batcher, out);
    }
    try {
      do {
        runOnce(batcher, out);
      } while (!stop.await(interval.toMillis(), TimeUnit.MILLISECONDS));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    return 0;
  }

  private static int anchorPending(AuditBatcher batcher, PrintStream out) {
    try {
      AuditBatcher.Result result = batcher.anchorPendingOnly();
      print(out, result);
      return result.locked() && result.failures() == 0 && result.conflicts() == 0 ? 0 : 1;
    } catch (SQLException
        | IllegalArgumentException
        | IllegalStateException
        | ArithmeticException
        | UncheckedIOException e) {
      failed(out, e);
      return 2;
    }
  }

  /** A failed run is reported and tried again; only settings end the program. */
  private static void runOnce(AuditBatcher batcher, PrintStream out) {
    try {
      print(out, batcher.runOnce());
    } catch (SQLException
        | IllegalArgumentException
        | IllegalStateException
        | ArithmeticException
        | UncheckedIOException e) {
      failed(out, e);
    }
  }

  private static void failed(PrintStream out, Exception e) {
    LOG.error("Audit batch run failed", e);
    Map<String, Object> line = line("error");
    line.put("error", e.getClass().getSimpleName());
    out.println(JSON.writeValueAsString(line));
  }

  private static void print(PrintStream out, AuditBatcher.Result r) {
    boolean clean =
        r.conflicts() == 0 && r.failures() == 0 && r.behind().isEmpty() && r.unchecked().isEmpty();
    Map<String, Object> line =
        line(!r.locked() ? "busy" : r.stopped() ? "stopped" : clean ? "ok" : "attention");
    line.put("created", r.created().size());
    line.put("anchored", r.anchored());
    line.put("conflicts", r.conflicts());
    line.put("failures", r.failures());
    line.put("behind", r.behind().size());
    line.put("unchecked", r.unchecked().size());
    out.println(JSON.writeValueAsString(line));
  }

  private static Map<String, Object> line(String status) {
    Map<String, Object> line = new LinkedHashMap<>();
    line.put("tool", "audit-batcher");
    line.put("status", status);
    return line;
  }

  /**
   * The session must be the batcher's. On AWS the certificate and the login have shown which
   * instance this is, and {@link AwsDatabase} fixes the name of the database in it. Local anchors
   * are not write-once storage and need a local or test database.
   */
  private static void requireIdentity(Connection c, boolean aws) throws SQLException {
    try (Statement s = c.createStatement();
        ResultSet rs = s.executeQuery("SELECT session_user")) {
      rs.next();
      if (!BATCH_ROLE.equals(rs.getString(1))) {
        throw new IllegalArgumentException("the database session is not " + BATCH_ROLE + "'s");
      }
    }
    if (!aws && !AuditRestoreMain.localCluster(AuditBatchStore.serverClusterId(c))) {
      throw new IllegalArgumentException("local anchors need a local or test database");
    }
  }
}
