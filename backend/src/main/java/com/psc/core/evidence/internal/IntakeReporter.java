package com.psc.core.evidence.internal;

import com.psc.core.shared.security.PipelineIdentity;
import java.util.Map;
import java.util.function.Supplier;

/**
 * The pipeline identity reporting the current intake call (1.5c), carried as a scoped value from
 * the internal HTTP adapter to the intake's audit events. It is bound only from the verified client
 * certificate's identity, never from a request body, and is private to the evidence module, so the
 * public {@link com.psc.core.evidence.EvidenceIntake} contract is unchanged. Calls with no reporter
 * bound (in-process callers, tests) are audited without one.
 */
final class IntakeReporter {

  private static final ScopedValue<PipelineIdentity> REPORTER = ScopedValue.newInstance();

  private IntakeReporter() {}

  /** Runs {@code call} with {@code identity} as the reporter. */
  static <T> T as(PipelineIdentity identity, Supplier<T> call) {
    return ScopedValue.where(REPORTER, identity).call(call::get);
  }

  /** Adds {@code identity=<scanner|parser|dlp>} to audit details when a reporter is bound. */
  static void addTo(Map<String, String> details) {
    if (REPORTER.isBound()) {
      details.put("identity", REPORTER.get().id());
    }
  }
}
