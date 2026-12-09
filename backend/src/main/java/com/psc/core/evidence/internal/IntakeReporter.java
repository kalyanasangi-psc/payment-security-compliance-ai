package com.psc.core.evidence.internal;

import com.psc.core.shared.security.PipelineCaller;
import java.util.Map;
import java.util.function.Supplier;

/**
 * The pipeline caller reporting the current intake call (1.5c): its identity and client-certificate
 * fingerprint, carried as a scoped value from the internal HTTP adapter to the intake's audit
 * events. It is bound only from the verified TLS client certificate, never from a request body, and
 * is private to the evidence module, so the public {@link com.psc.core.evidence.EvidenceIntake}
 * contract is unchanged. Calls with no reporter bound (in-process callers, tests) are audited
 * without one.
 */
final class IntakeReporter {

  private static final ScopedValue<PipelineCaller> REPORTER = ScopedValue.newInstance();

  private IntakeReporter() {}

  /** Runs {@code call} with {@code caller} as the reporter. */
  static <T> T as(PipelineCaller caller, Supplier<T> call) {
    return ScopedValue.where(REPORTER, caller).call(call::get);
  }

  /**
   * Adds {@code identity=<scanner|parser|dlp>} and {@code certificateSha256} to audit details when
   * a reporter is bound (the fingerprint, never certificate text).
   */
  static void addTo(Map<String, String> details) {
    if (REPORTER.isBound()) {
      details.put("identity", REPORTER.get().identity().id());
      details.put("certificateSha256", REPORTER.get().certificateSha256());
    }
  }
}
