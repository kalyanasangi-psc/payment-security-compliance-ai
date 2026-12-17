package com.psc.core.audit.internal.merkle;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.json.JsonMapper;

/**
 * Audit verifier command (ADR-0017 amendment 1): {@code ./gradlew auditVerify}. Connects as the
 * read-only {@code psc_audit_verifier} role. Environment: {@code PSC_DB_URL}, {@code
 * PSC_DB_AUDIT_VERIFIER_USER} (default {@code psc_audit_verifier}), {@code
 * PSC_DB_AUDIT_VERIFIER_PASSWORD}, {@code PSC_AUDIT_ANCHOR_DIR}, {@code
 * PSC_AUDIT_APPROVER_REGISTRY} (needed once an epoch is declared), optional {@code
 * PSC_AUDIT_BACKLOG_LIMIT} (ISO-8601 duration, default PT15M), {@code PSC_AUDIT_CONFIRM_DELAY}
 * (default PT30S, before liveness findings are re-checked). Prints a JSON report; exit 0 =
 * verified, 1 = mismatch, 2 = environment error, 3 = unverified (no mismatch, but warnings such as
 * an epoch boundary not yet checkable; never a pass). Run the class directly (not through Gradle)
 * to keep the exit codes.
 */
public final class AuditVerifierMain {

  private static final JsonMapper JSON = JsonMapper.builder().build();

  private AuditVerifierMain() {}

  public static void main(String[] args) {
    PrintStream out = System.out;
    int code = 2;
    boolean reported = false;
    try {
      code = run(System.getenv(), out);
      reported = true;
    } finally {
      if (!reported) {
        // Any other failure still prints a report and exits 2 (re-review 2, N7).
        out.println(
            "{\"tool\":\"audit-verifier\",\"status\":\"error\",\"message\":\"unexpected error\","
                + "\"problems\":[]}");
      }
      System.exit(code);
    }
  }

  /** 0 = verified, 1 = mismatch, 3 = unverified (warnings only; never a pass). */
  public static int exitCode(AuditVerifier.Report result) {
    return !result.verified() ? 1 : result.complete() ? 0 : 3;
  }

  public static int run(Map<String, String> env, PrintStream out) {
    Map<String, Object> report = new LinkedHashMap<>();
    report.put("tool", "audit-verifier");
    try {
      String url = required(env, "PSC_DB_URL");
      String user = env.getOrDefault("PSC_DB_AUDIT_VERIFIER_USER", "psc_audit_verifier");
      String password = required(env, "PSC_DB_AUDIT_VERIFIER_PASSWORD");
      Duration backlog = Duration.parse(env.getOrDefault("PSC_AUDIT_BACKLOG_LIMIT", "PT15M"));
      Duration confirm = Duration.parse(env.getOrDefault("PSC_AUDIT_CONFIRM_DELAY", "PT30S"));
      // Restore records are checked against the approver registry (amendment 2 point 10); with a
      // declared epoch and no registry the verifier refuses to run (exit 2).
      String registryFile = env.getOrDefault("PSC_AUDIT_APPROVER_REGISTRY", "");
      Path anchorDir = Path.of(required(env, "PSC_AUDIT_ANCHOR_DIR")).toAbsolutePath().normalize();
      // The registry must lie outside what the restore role can write (point 10, review A2b M4).
      if (!registryFile.isBlank()
          && Path.of(registryFile).toAbsolutePath().normalize().startsWith(anchorDir)) {
        throw new IllegalArgumentException("the approver registry lies inside the anchor store");
      }
      java.util.Optional<com.psc.core.audit.internal.restore.ApproverRegistry> registry =
          registryFile.isBlank()
              ? java.util.Optional.empty()
              : java.util.Optional.of(
                  com.psc.core.audit.internal.restore.ApproverRegistry.load(Path.of(registryFile)));
      AuditVerifier verifier =
          new AuditVerifier(
              () -> DriverManager.getConnection(url, AuditBatchJob.properties(user, password)),
              new LocalAnchorStore(Path.of(required(env, "PSC_AUDIT_ANCHOR_DIR"))),
              backlog,
              confirm,
              registry);
      AuditVerifier.Report result = verifier.verify();
      // Warnings (restore evidence not checkable locally) are never a pass: status "unverified",
      // exit 3 (ADR-0017 amendment 2 point 18). Information never changes the status.
      report.put(
          "status",
          !result.verified() ? "mismatch" : result.complete() ? "verified" : "unverified");
      report.put("chains", result.chains());
      report.put("batches", result.batches());
      report.put("problems", result.problems());
      report.put("warnings", result.warnings());
      report.put("information", result.information());
      out.println(JSON.writeValueAsString(report));
      return exitCode(result);
    } catch (SQLException
        | IOException
        | IllegalArgumentException
        | java.time.format.DateTimeParseException
        | java.io.UncheckedIOException
        | IllegalStateException
        | ArithmeticException e) {
      report.put("status", "error");
      report.put("message", "environment error");
      // The exception type only: messages may carry data.
      report.put("errorType", e.getClass().getSimpleName());
      report.put("problems", List.of());
      out.println(JSON.writeValueAsString(report));
      return 2;
    }
  }

  private static String required(Map<String, String> env, String name) {
    String value = env.get(name);
    if (value == null || value.isBlank()) {
      throw new IllegalArgumentException(name + " is required");
    }
    return value;
  }
}
