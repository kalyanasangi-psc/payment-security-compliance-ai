package com.psc.core.recovery;

import com.psc.core.audit.AuditLog;
import com.psc.core.audit.AuditOutcome;
import com.psc.core.shared.events.EventConsumer;
import com.psc.core.shared.events.EventEnvelope;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Test-only event consumer for gate 21's outbox cases ({@link OutboxRecoveryGateTest}): writes one
 * success audit row per event in the bound tenant, and fails or "crashes" when told to. A component
 * of the test sources, so every test context has it and the gate shares the cached context instead
 * of opening another connection pool; it is inert elsewhere because tests run the relay and the
 * dispatch only explicitly.
 */
@Component
class RecordingEventConsumer implements EventConsumer {

  static final String NAME = "test.recording";
  static final String EFFECT = "testEventConsumed";

  /** Event types the recording consumer subscribes to: every type Core writes. */
  static final Set<String> ALL_TYPES =
      Set.of(
          "membership.granted",
          "membership.revoked",
          "invitation.accepted",
          "webauthn_credential.registered",
          "webauthn_credential.suspended",
          "step_up_recovery.requested",
          "step_up_recovery.decided",
          "assessment.created",
          "assessment.lifecycle_changed",
          "assessment.version_created",
          "requirement.status_changed",
          "scope_decision.proposed",
          "review.created",
          "review.decided",
          "tenant.provisioned",
          "identity_provider.domains_changed",
          "evidence.updated",
          "evidence_request.assigned",
          "evidence.refused",
          "remediation.assigned",
          "agent_run.stopped",
          "reminder.due_soon",
          "reminder.overdue",
          "remediation.completed",
          "quota.level_reached",
          "connection.paused",
          "assessment.watch_due",
          "assessment.look_again",
          "assessor_note.added",
          "plan.assigned",
          "statement.due");

  /** Failures still to inject, per event id. */
  static final Map<UUID, Integer> FAIL_TIMES = new ConcurrentHashMap<>();

  /** Events whose effect commits, followed by a failure before the message is deleted. */
  static final Set<UUID> CRASH_AFTER_COMMIT = ConcurrentHashMap.newKeySet();

  private final AuditLog audit;

  RecordingEventConsumer(AuditLog audit) {
    this.audit = audit;
  }

  @Override
  public String name() {
    return NAME;
  }

  @Override
  public Set<String> eventTypes() {
    return ALL_TYPES;
  }

  @Override
  public void handle(EventEnvelope event) {
    Integer left = FAIL_TIMES.computeIfPresent(event.eventId(), (k, v) -> v - 1);
    if (left != null && left >= 0) {
      throw new IllegalStateException("injected consumer failure");
    }
    audit.record(
        EFFECT,
        AuditOutcome.SUCCESS,
        "domain_event",
        event.eventId().toString(),
        Map.of("eventType", event.eventType()));
    if (CRASH_AFTER_COMMIT.remove(event.eventId())) {
      // The effect and its ledger entry commit; the consumer "crashes" before the delete.
      TransactionSynchronizationManager.registerSynchronization(
          new TransactionSynchronization() {
            @Override
            public void afterCommit() {
              throw new IllegalStateException("injected crash after commit");
            }
          });
    }
  }
}
