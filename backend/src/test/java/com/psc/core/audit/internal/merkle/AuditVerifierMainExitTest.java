package com.psc.core.audit.internal.merkle;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;

/** A report with warnings only is never a pass (ADR-0017 amendment 2 point 18). */
class AuditVerifierMainExitTest {

  private static final AuditVerifier.Problem P = new AuditVerifier.Problem("platform", 1, "X");

  @Test
  void exitCodesSeparateMismatchesFromUnverifiedBoundaries() {
    assertThat(AuditVerifierMain.exitCode(new AuditVerifier.Report(1, 1, List.of(), List.of())))
        .isZero();
    assertThat(AuditVerifierMain.exitCode(new AuditVerifier.Report(1, 1, List.of(P), List.of())))
        .isEqualTo(1);
    assertThat(AuditVerifierMain.exitCode(new AuditVerifier.Report(1, 1, List.of(), List.of(P))))
        .isEqualTo(3);
    assertThat(AuditVerifierMain.exitCode(new AuditVerifier.Report(1, 1, List.of(P), List.of(P))))
        .isEqualTo(1);
  }
}
