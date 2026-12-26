package com.psc.core.audit.internal.restore;

import com.psc.core.audit.internal.merkle.AuditBatcher;
import com.psc.core.audit.internal.merkle.LocalAnchorStore;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import tools.jackson.databind.json.JsonMapper;

/**
 * Audit restore command (ADR-0017 amendment 2 point 8): {@code ./gradlew auditRestore}. Runs the
 * resumable procedure of {@link AuditRestore} after a lossy database restore. Environment:
 *
 * <ul>
 *   <li>{@code PSC_AUDIT_RESTORE_MODE}: must be {@code local}; the AWS adapters (increment B) do
 *       not exist yet, so the command refuses any other mode, and any server whose {@code
 *       psc.cluster_id} is not {@code local-...} or {@code test-...};
 *   <li>{@code PSC_DB_URL}, {@code PSC_DB_AUDIT_RESTORE_USER} (default {@code psc_audit_restore}),
 *       {@code PSC_DB_AUDIT_RESTORE_PASSWORD}, {@code PSC_DB_AUDIT_USER} (default {@code
 *       psc_audit}), {@code PSC_DB_AUDIT_PASSWORD};
 *   <li>{@code PSC_AUDIT_ANCHOR_DIR}, {@code PSC_AUDIT_RESTORE_EVIDENCE} (JSON file), {@code
 *       PSC_AUDIT_APPROVER_REGISTRY} (JSON file), {@code PSC_AUDIT_RESTORE_OPERATOR}, {@code
 *       PSC_AUDIT_RESTORE_ID} (UUID; rerun with the same id to resume).
 * </ul>
 *
 * <p>Prints a JSON report. Exit 0 = epoch declared, 1 = refused, 2 = environment error, 4 = waiting
 * for approvals (rerun once two approvers have signed the record body).
 */
public final class AuditRestoreMain {

  private static final JsonMapper JSON = JsonMapper.builder().build();

  private AuditRestoreMain() {}

  public static void main(String[] args) {
    PrintStream out = System.out;
    int code = 2;
    boolean reported = false;
    try {
      code = run(System.getenv(), out);
      reported = true;
    } finally {
      if (!reported) {
        out.println("{\"tool\":\"audit-restore\",\"status\":\"error\"}");
      }
      System.exit(code);
    }
  }

  static int run(Map<String, String> env, PrintStream out) {
    Map<String, Object> report = new LinkedHashMap<>();
    report.put("tool", "audit-restore");
    try {
      if (!"local".equals(env.getOrDefault("PSC_AUDIT_RESTORE_MODE", ""))
          || !"local".equals(env.getOrDefault("PSC_AUDIT_ANCHOR_STORE", "local"))) {
        report.put("status", "error");
        report.put(
            "message",
            "only local mode with local anchors exists; the AWS adapters arrive with increment B");
        out.println(JSON.writeValueAsString(report));
        return 2;
      }
      String url = required(env, "PSC_DB_URL");
      String restoreUser = env.getOrDefault("PSC_DB_AUDIT_RESTORE_USER", "psc_audit_restore");
      String restorePassword = required(env, "PSC_DB_AUDIT_RESTORE_PASSWORD");
      String auditUser = env.getOrDefault("PSC_DB_AUDIT_USER", "psc_audit");
      String auditPassword = required(env, "PSC_DB_AUDIT_PASSWORD");
      // Local mode is a property of the server too, not only of this environment (review A2a L1).
      try (java.sql.Connection c =
              DriverManager.getConnection(url, properties(restoreUser, restorePassword));
          java.sql.Statement st = c.createStatement();
          java.sql.ResultSet rs =
              st.executeQuery("SELECT coalesce(current_setting('psc.cluster_id', true), '')")) {
        rs.next();
        if (!localCluster(rs.getString(1))) {
          report.put("status", "error");
          report.put("message", "the server's psc.cluster_id is not a local or test cluster");
          out.println(JSON.writeValueAsString(report));
          return 2;
        }
      }
      LocalAnchorStore anchors =
          new LocalAnchorStore(Path.of(required(env, "PSC_AUDIT_ANCHOR_DIR")));
      AuditRestore restore =
          new AuditRestore(
              () -> DriverManager.getConnection(url, properties(restoreUser, restorePassword)),
              new AuditBatcher(
                  () -> DriverManager.getConnection(url, properties(auditUser, auditPassword)),
                  anchors,
                  100_000),
              anchors,
              new LocalRestoreEvidence(Path.of(required(env, "PSC_AUDIT_RESTORE_EVIDENCE"))),
              Fence.local(),
              ApproverRegistry.load(Path.of(required(env, "PSC_AUDIT_APPROVER_REGISTRY"))),
              required(env, "PSC_AUDIT_RESTORE_OPERATOR"),
              UUID.fromString(required(env, "PSC_AUDIT_RESTORE_ID")));
      AuditRestore.Result result = restore.run();
      report.put(
          "status",
          result.outcome() == AuditRestore.Outcome.DECLARED ? "declared" : "waiting-for-approvals");
      report.put("epoch", result.epoch());
      report.put("recordBodySha256", result.recordBodySha256());
      out.println(JSON.writeValueAsString(report));
      return result.outcome() == AuditRestore.Outcome.DECLARED ? 0 : 4;
    } catch (AuditRestore.Refused e) {
      report.put("status", "refused");
      report.put("code", e.code());
      out.println(JSON.writeValueAsString(report));
      return 1;
    } catch (SQLException
        | IOException
        | IllegalArgumentException
        | IllegalStateException
        | java.io.UncheckedIOException e) {
      report.put("status", "error");
      // The exception type only: messages may carry data.
      report.put("error", e.getClass().getSimpleName());
      out.println(JSON.writeValueAsString(report));
      return 2;
    }
  }

  /** Local mode needs a server whose {@code psc.cluster_id} names a local or test cluster. */
  public static boolean localCluster(String clusterId) {
    return clusterId != null && clusterId.matches("^(local|test)-[a-z0-9-]{1,64}$");
  }

  /** Bounded connect and socket timeouts; statement and lock limits are set on the roles. */
  private static java.util.Properties properties(String user, String password) {
    java.util.Properties props = new java.util.Properties();
    props.setProperty("user", user);
    props.setProperty("password", password);
    props.setProperty("connectTimeout", "10");
    props.setProperty("socketTimeout", "300");
    props.setProperty("ApplicationName", "psc-audit-restore");
    return props;
  }

  private static String required(Map<String, String> env, String name) {
    String value = env.getOrDefault(name, "");
    if (value.isBlank()) {
      throw new IllegalArgumentException(name + " is required");
    }
    return value;
  }
}
