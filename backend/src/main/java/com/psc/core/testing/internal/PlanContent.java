package com.psc.core.testing.internal;

import java.util.List;

/**
 * What is signed. Its JSON text is kept as it is, and the plan's fingerprint is that of the text.
 *
 * @param format of this text, so that a later form cannot be read as this one
 */
record PlanContent(
    int format,
    String planId,
    int revision,
    String assessmentVersionId,
    List<PlannedTest> tests,
    List<String> targets,
    Window window,
    Limits limits) {

  static final int FORMAT = 1;

  PlanContent {
    tests = List.copyOf(tests);
    targets = List.copyOf(targets);
  }

  record PlannedTest(String testId, String tool, String profileId) {}

  /** Moments as ISO-8601 in UTC. */
  record Window(String notBefore, String notAfter) {}

  record Limits(int requestsPerSecond, int maxRequests, int maxMinutes) {}

  boolean same(PlanContent other) {
    return tests.equals(other.tests)
        && targets.equals(other.targets)
        && window.equals(other.window)
        && limits.equals(other.limits);
  }

  boolean contains(String testId) {
    return tests.stream().anyMatch(t -> t.testId().equals(testId));
  }
}
