package com.psc.core.evidence.internal.provenance;

import com.psc.core.evidence.internal.persistence.ProvenanceFactsReader;
import com.psc.core.evidence.internal.persistence.ProvenanceFactsReader.Facts;
import java.io.PrintStream;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;
import tools.jackson.databind.json.JsonMapper;

/**
 * Evidence provenance verifier (release gate 7, first half; V24): {@code ./gradlew
 * provenanceVerify} or {@code make provenance-verify}. Connects as {@code psc_provenance_verifier},
 * which may only execute the facts definer (environment {@code PSC_DB_URL}, {@code
 * PSC_DB_PROVENANCE_VERIFIER_USER}, {@code PSC_DB_PROVENANCE_VERIFIER_PASSWORD}), and checks every
 * evidence version of every tenant with {@link ProvenanceCheck} in one read-only snapshot. Prints a
 * JSON report of counts per failure code and the failing (tenant, version) identifiers, never
 * provenance values. Exit 0 = every version complete, 1 = at least one incomplete, 2 = environment
 * error. Run the class directly (not through Gradle) to keep the exit codes.
 */
public final class ProvenanceVerifierMain {

  /** Failing entries listed in the report at most; the counts always cover every version. */
  static final int MAX_LISTED = 1000;

  private static final JsonMapper JSON = JsonMapper.builder().build();

  private ProvenanceVerifierMain() {}

  public static void main(String[] args) {
    PrintStream out = System.out;
    int code = 2;
    boolean finished = false;
    try {
      code = run(System.getenv(), out);
      finished = true;
    } finally {
      if (!finished) {
        // Any other failure is an environment error, never "incomplete" (review L7); no message.
        out.println("{\"tool\":\"provenance-verifier\",\"status\":\"error\"}");
      }
      System.exit(finished ? code : 2);
    }
  }

  public static int run(Map<String, String> env, PrintStream out) {
    Map<String, Object> report = new LinkedHashMap<>();
    report.put("tool", "provenance-verifier");
    report.put("gate", 7);
    report.put("checkedAt", Instant.now().toString());
    try {
      String url = required(env, "PSC_DB_URL");
      String user = env.getOrDefault("PSC_DB_PROVENANCE_VERIFIER_USER", "psc_provenance_verifier");
      String password = required(env, "PSC_DB_PROVENANCE_VERIFIER_PASSWORD");
      long checked = 0;
      long complete = 0;
      Map<String, Long> byCode = new TreeMap<>();
      List<Map<String, Object>> failing = new ArrayList<>();
      try (Connection c = DriverManager.getConnection(url, properties(user, password))) {
        c.setReadOnly(true);
        c.setAutoCommit(false);
        try (Statement s = c.createStatement()) {
          s.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY");
          s.execute("SET LOCAL statement_timeout = '60s'");
          s.execute("SET LOCAL lock_timeout = '5s'");
          // One snapshot for the whole run, bounded so it cannot hold back vacuum or the audit
          // snapshot horizon for long (review of V24, N6; PostgreSQL 17+).
          s.execute("SET LOCAL transaction_timeout = '10min'");
        }
        ProvenanceFactsReader reader = new ProvenanceFactsReader(c);
        Facts last = null;
        List<Facts> page;
        do {
          page = reader.page(last);
          for (Facts f : page) {
            checked++;
            List<String> codes = ProvenanceCheck.failures(f);
            if (codes.isEmpty()) {
              complete++;
              continue;
            }
            codes.forEach(code -> byCode.merge(code, 1L, Long::sum));
            if (failing.size() < MAX_LISTED) {
              Map<String, Object> entry = new LinkedHashMap<>();
              entry.put("tenantId", f.tenantId().toString());
              entry.put("evidenceVersionId", f.versionId().toString());
              entry.put("codes", codes);
              failing.add(entry);
            }
          }
          if (!page.isEmpty()) {
            last = page.get(page.size() - 1);
          }
        } while (page.size() == ProvenanceFactsReader.PAGE);
        c.rollback();
      }
      report.put("status", complete == checked ? "complete" : "incomplete");
      report.put("versionsChecked", checked);
      report.put("versionsComplete", complete);
      report.put("failuresByCode", byCode);
      report.put("failing", failing);
      report.put("failingListed", failing.size());
      out.println(JSON.writeValueAsString(report));
      return complete == checked ? 0 : 1;
    } catch (SQLException | IllegalArgumentException | IllegalStateException e) {
      report.put("status", "error");
      report.put("message", "environment error");
      // The exception type only: messages may carry data.
      report.put("errorType", e.getClass().getSimpleName());
      out.println(JSON.writeValueAsString(report));
      return 2;
    }
  }

  private static Properties properties(String user, String password) {
    Properties props = new Properties();
    props.setProperty("user", user);
    props.setProperty("password", password);
    props.setProperty("connectTimeout", "10");
    props.setProperty("socketTimeout", "300");
    props.setProperty("ApplicationName", "psc-provenance-verifier");
    return props;
  }

  private static String required(Map<String, String> env, String name) {
    String value = env.get(name);
    if (value == null || value.isBlank()) {
      throw new IllegalArgumentException("missing " + name);
    }
    return value;
  }
}
