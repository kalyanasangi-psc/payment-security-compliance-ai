package com.psc.core.audit.internal.merkle;

import com.psc.core.shared.dlp.CommandLogging;
import com.psc.core.shared.persistence.AwsDatabase;
import com.psc.core.shared.persistence.AwsWorkload;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.json.JsonMapper;

/**
 * Audit verifier command (ADR-0017 amendment 1): {@code ./gradlew auditVerify}. Connects as the
 * read-only {@code psc_audit_verifier} role. Environment: {@code PSC_DB_URL}, {@code
 * PSC_DB_AUDIT_VERIFIER_USER} (default {@code psc_audit_verifier}), {@code
 * PSC_DB_AUDIT_VERIFIER_PASSWORD}, for anchors in S3 the address of {@link AwsDatabase}, the anchor
 * store ({@link AnchorStores}; without {@code PSC_AUDIT_ANCHOR_STORE} the local directory {@code
 * PSC_AUDIT_ANCHOR_DIR}), {@code PSC_AUDIT_APPROVER_REGISTRY} (needed once an epoch is declared),
 * optional {@code PSC_AUDIT_BACKLOG_LIMIT} (ISO-8601 duration, default PT15M), {@code
 * PSC_AUDIT_CONFIRM_DELAY} (default PT30S, before liveness findings are re-checked). Prints a JSON
 * report; exit 0 = verified, 1 = mismatch, 2 = environment error, 3 = unverified (no mismatch, but
 * warnings such as an epoch boundary not yet checkable; never a pass). If it breaks off, the report
 * says {@code incomplete} and keeps what was found: exit 1 with findings, else 2. Run the class
 * directly (not through Gradle) to keep the exit codes.
 */
public final class AuditVerifierMain {

  private static final JsonMapper JSON = JsonMapper.builder().build();

  private AuditVerifierMain() {}

  public static void main(String[] args) {
    CommandLogging.configure();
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
    return run(env, out, AnchorStores::forVerifier, Map.of());
  }

  /** {@code transport} is empty except in tests. */
  static int run(
      Map<String, String> given,
      PrintStream out,
      AnchorStores.Opener opener,
      Map<String, String> transport) {
    Map<String, String> env = new HashMap<>(given);
    if (!env.getOrDefault(AnchorStores.DIR, "").isBlank()) {
      env.putIfAbsent(AnchorStores.STORE, "local");
    }
    Map<String, Object> report = new LinkedHashMap<>();
    report.put("tool", "audit-verifier");
    try {
      String user = env.getOrDefault("PSC_DB_AUDIT_VERIFIER_USER", "psc_audit_verifier");
      String password = AwsWorkload.required(env, "PSC_DB_AUDIT_VERIFIER_PASSWORD");
      AuditBatcher.Connections connections;
      if (AnchorStores.isS3(env)) {
        // Its password would open a copy too, so a report names the address it verified.
        AwsDatabase database = AnchorStores.database(env);
        connections = () -> database.connect(user, password, "psc-audit-verifier", transport);
        report.put("database", database.host());
      } else {
        String url = AnchorStores.databaseUrl(env);
        connections =
            () -> DriverManager.getConnection(url, AuditBatchJob.properties(user, password));
      }
      Duration backlog = Duration.parse(env.getOrDefault("PSC_AUDIT_BACKLOG_LIMIT", "PT15M"));
      Duration confirm = Duration.parse(env.getOrDefault("PSC_AUDIT_CONFIRM_DELAY", "PT30S"));
      // Restore records are checked against the approver registry (amendment 2 point 10); with a
      // declared epoch and no registry the verifier refuses to run (exit 2).
      String registryFile = env.getOrDefault("PSC_AUDIT_APPROVER_REGISTRY", "");
      // The registry must lie outside what the restore role can write (point 10, review A2b M4).
      if (!AnchorStores.isS3(env)
          && !registryFile.isBlank()
          && Path.of(registryFile)
              .toAbsolutePath()
              .normalize()
              .startsWith(
                  Path.of(AwsWorkload.required(env, AnchorStores.DIR))
                      .toAbsolutePath()
                      .normalize())) {
        throw new IllegalArgumentException("the approver registry lies inside the anchor store");
      }
      java.util.Optional<com.psc.core.audit.internal.restore.ApproverRegistry> registry =
          registryFile.isBlank()
              ? java.util.Optional.empty()
              : java.util.Optional.of(
                  com.psc.core.audit.internal.restore.ApproverRegistry.load(Path.of(registryFile)));
      AuditVerifier verifier =
          new AuditVerifier(connections, opener.open(env), backlog, confirm, registry);
      report.put("anchorStore", AnchorStores.description(env));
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
    } catch (AuditVerifier.Incomplete e) {
      // What was found before the failure is never lost: a mismatch stays a mismatch.
      boolean mismatch = !e.problems().isEmpty();
      report.put("status", mismatch ? "mismatch" : "error");
      report.put("incomplete", true);
      report.put("errorType", e.getCause().getClass().getSimpleName());
      report.put("problems", e.problems());
      out.println(JSON.writeValueAsString(report));
      return mismatch ? 1 : 2;
    } catch (IOException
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
}
