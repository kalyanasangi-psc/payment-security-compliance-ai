package com.psc.core.support;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Arrays;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.IntStream;
import org.junit.platform.engine.TestExecutionResult;
import org.junit.platform.engine.support.descriptor.MethodSource;
import org.junit.platform.launcher.TestExecutionListener;
import org.junit.platform.launcher.TestIdentifier;
import org.junit.platform.launcher.TestPlan;

/**
 * Records the outcome of every test whose class (or an enclosing class) or method carries {@link
 * ReleaseGate}, and writes {@code build/gate-reports/gate-<n>.json} when the test plan finishes.
 * Registered through {@code META-INF/services}; tests without the annotation are ignored.
 */
public final class GateReportListener implements TestExecutionListener {

  static final Path DIR = Path.of("build", "gate-reports");

  private final GateReport report = new GateReport();
  private final Map<String, Long> started = new ConcurrentHashMap<>();

  @Override
  public void executionStarted(TestIdentifier id) {
    if (id.isTest()) {
      started.put(id.getUniqueId(), System.nanoTime());
    }
  }

  @Override
  public void executionSkipped(TestIdentifier id, String reason) {
    if (id.isTest()) {
      gates(id).ifPresent(g -> report.record(g, entry(id, "skipped", 0)));
    }
  }

  @Override
  public void executionFinished(TestIdentifier id, TestExecutionResult result) {
    if (!id.isTest()) {
      return;
    }
    Long start = started.remove(id.getUniqueId());
    long millis = start == null ? 0 : (System.nanoTime() - start) / 1_000_000;
    String outcome =
        switch (result.getStatus()) {
          case SUCCESSFUL -> "passed";
          case FAILED -> "failed";
          case ABORTED -> "aborted";
        };
    gates(id).ifPresent(g -> report.record(g, entry(id, outcome, millis)));
  }

  @Override
  public void testPlanExecutionFinished(TestPlan plan) {
    String selection =
        Boolean.parseBoolean(System.getProperty("psc.gate-report.filtered", "false"))
            ? "filtered"
            : System.getProperty("psc.gate-report.filtered") == null ? "unknown" : "full";
    try {
      report.write(DIR, selection, Instant.now());
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static GateReport.Entry entry(TestIdentifier id, String outcome, long millis) {
    String testClass =
        id.getSource()
            .filter(MethodSource.class::isInstance)
            .map(s -> ((MethodSource) s).getClassName())
            .orElse("");
    return new GateReport.Entry(testClass, id.getDisplayName(), outcome, millis);
  }

  /** The gates of a test: its method's annotation, else its class's or an enclosing class's. */
  static Optional<int[]> gates(TestIdentifier id) {
    Optional<MethodSource> source =
        id.getSource().filter(MethodSource.class::isInstance).map(MethodSource.class::cast);
    if (source.isEmpty()) {
      return Optional.empty();
    }
    Class<?> type;
    Method method;
    try {
      type = source.get().getJavaClass();
      method = source.get().getJavaMethod();
    } catch (org.junit.platform.commons.PreconditionViolationException e) {
      return Optional.empty();
    }
    int[] gates = new int[0];
    ReleaseGate onMethod = method.getAnnotation(ReleaseGate.class);
    if (onMethod != null) {
      gates = onMethod.value();
    }
    for (Class<?> c = type; c != null; c = c.getEnclosingClass()) {
      ReleaseGate onClass = c.getAnnotation(ReleaseGate.class);
      if (onClass != null) {
        gates =
            IntStream.concat(Arrays.stream(gates), Arrays.stream(onClass.value()))
                .distinct()
                .toArray();
      }
    }
    return gates.length == 0 ? Optional.empty() : Optional.of(gates);
  }
}
