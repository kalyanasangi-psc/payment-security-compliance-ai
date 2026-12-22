package com.psc.core.support;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The results of one test run's {@link ReleaseGate} tests, written as one JSON report per gate.
 * Test names and outcomes only: never assertion messages, which can carry synthetic tokens.
 */
public final class GateReport {

  /** One annotated test's outcome. */
  public record Entry(String testClass, String test, String outcome, long millis) {}

  static final List<String> OUTCOMES = List.of("passed", "failed", "aborted", "skipped");

  private static final JsonMapper JSON = JsonMapper.builder().build();

  private final Map<Integer, List<Entry>> byGate = new TreeMap<>();

  /** Records an outcome (passed, failed, aborted or skipped) under each of the test's gates. */
  public synchronized void record(int[] gates, Entry entry) {
    if (!OUTCOMES.contains(entry.outcome())) {
      throw new IllegalArgumentException("unknown outcome");
    }
    for (int gate : gates) {
      byGate.computeIfAbsent(gate, g -> new ArrayList<>()).add(entry);
    }
  }

  /** The report of one gate. Passed when at least one test ran and none failed or aborted. */
  public synchronized ObjectNode render(int gate, String selection, Instant at) {
    List<Entry> entries = byGate.getOrDefault(gate, List.of());
    ObjectNode report = JSON.createObjectNode();
    report.put("gate", gate);
    report.put("suite", "junit");
    report.put("generatedAt", at.toString());
    report.put("selection", selection);
    ObjectNode counts = report.putObject("counts");
    for (String outcome : OUTCOMES) {
      counts.put(outcome, entries.stream().filter(e -> e.outcome().equals(outcome)).count());
    }
    long ran =
        counts.path("passed").asLong()
            + counts.path("failed").asLong()
            + counts.path("aborted").asLong();
    report.put(
        "passed",
        ran > 0 && counts.path("failed").asLong() == 0 && counts.path("aborted").asLong() == 0);
    ArrayNode tests = report.putArray("tests");
    entries.stream()
        .sorted((a, b) -> (a.testClass() + a.test()).compareTo(b.testClass() + b.test()))
        .forEach(e -> {
          ObjectNode t = tests.addObject();
          t.put("class", e.testClass());
          t.put("test", e.test());
          t.put("outcome", e.outcome());
          t.put("millis", e.millis());
        });
    return report;
  }

  /** Writes {@code gate-<n>.json} for every gate that has entries; returns the gates written. */
  public synchronized List<Integer> write(Path dir, String selection, Instant at)
      throws IOException {
    Files.createDirectories(dir);
    List<Integer> written = new ArrayList<>();
    for (int gate : byGate.keySet()) {
      Files.writeString(
          dir.resolve("gate-" + gate + ".json"),
          JSON.writerWithDefaultPrettyPrinter().writeValueAsString(render(gate, selection, at)));
      written.add(gate);
    }
    return written;
  }
}
