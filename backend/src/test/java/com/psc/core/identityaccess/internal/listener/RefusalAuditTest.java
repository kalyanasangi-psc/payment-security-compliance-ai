package com.psc.core.identityaccess.internal.listener;

import static org.assertj.core.api.Assertions.assertThat;

import com.psc.core.audit.AuditLog;
import com.psc.core.audit.AuditOutcome;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

/** Pre-identity refusals are audited within a fixed bound per window (review 1.5c M1). */
class RefusalAuditTest {

  /** Records platform events only. */
  static final class Recorder implements AuditLog {
    final List<Map<String, String>> events = new ArrayList<>();

    @Override
    public void record(
        String action,
        AuditOutcome outcome,
        String subjectType,
        String subjectId,
        Map<String, String> details) {
      throw new AssertionError("tenant audit not expected");
    }

    @Override
    public void recordIndependently(
        String action,
        AuditOutcome outcome,
        String subjectType,
        String subjectId,
        Map<String, String> details) {
      throw new AssertionError("tenant audit not expected");
    }

    @Override
    public void recordPlatform(String action, AuditOutcome outcome, Map<String, String> details) {
      assertThat(action).isEqualTo("pipelineAuthentication");
      assertThat(outcome).isEqualTo(AuditOutcome.DENIED);
      events.add(details);
    }

    @Override
    public void recordAdmin(String action, AuditOutcome outcome, Map<String, String> details) {
      throw new AssertionError("admin audit not expected");
    }
  }

  static RefusalAudit audit(Recorder recorder, AtomicLong clock) {
    StaticListableBeanFactory beans = new StaticListableBeanFactory(Map.of("audit", recorder));
    return new RefusalAudit(beans.getBeanProvider(AuditLog.class), clock::get);
  }

  @Test
  void eachReasonIsBoundedPerWindowAndTheExcessIsSummarised() {
    Recorder recorder = new Recorder();
    AtomicLong clock = new AtomicLong();
    RefusalAudit refusals = audit(recorder, clock);

    for (int i = 0; i < RefusalAudit.PER_WINDOW + 30; i++) {
      refusals.refuse("no_client_certificate", Map.of("remote", "198.51.100.7"));
    }
    refusals.refuse("unknown_subject", Map.of());
    assertThat(recorder.events).hasSize(RefusalAudit.PER_WINDOW + 1);
    assertThat(recorder.events.get(0))
        .containsEntry("reason", "no_client_certificate")
        .containsEntry("remote", "198.51.100.7");

    // The next window: one summary for the suppressed refusals, then individual events again.
    clock.addAndGet(RefusalAudit.WINDOW_NANOS);
    refusals.refuse("no_client_certificate", Map.of());
    assertThat(recorder.events).hasSize(RefusalAudit.PER_WINDOW + 3);
    assertThat(recorder.events.get(RefusalAudit.PER_WINDOW + 1))
        .containsEntry("reason", "suppressed_refusals")
        .containsEntry("suppressedReason", "no_client_certificate")
        .containsEntry("count", "30");
    assertThat(recorder.events.get(RefusalAudit.PER_WINDOW + 2))
        .containsEntry("reason", "no_client_certificate");
  }
}
