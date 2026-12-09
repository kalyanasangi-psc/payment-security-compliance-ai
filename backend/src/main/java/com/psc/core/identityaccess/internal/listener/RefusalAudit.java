package com.psc.core.identityaccess.internal.listener;

import com.psc.core.audit.AuditLog;
import com.psc.core.audit.AuditOutcome;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.LongSupplier;
import org.springframework.beans.factory.ObjectProvider;

/**
 * Bounded audit of pre-identity refusals on an internal listener (security review 1.5c M1). Anyone
 * who can reach the port can cause a refusal, so each refusal reason is audited individually at
 * most {@link #PER_WINDOW} times per window; the rest are counted and recorded as one summary event
 * per reason when the next window starts. Database writes therefore stay bounded whatever the
 * connection rate.
 */
final class RefusalAudit {

  static final String ACTION = "pipelineAuthentication";
  static final int PER_WINDOW = 20;
  static final long WINDOW_NANOS = 60_000_000_000L;

  private final ObjectProvider<AuditLog> audit;
  private final LongSupplier nanos;
  private final String action;
  private final Map<String, Integer> recorded = new HashMap<>();
  private final Map<String, Long> suppressed = new HashMap<>();
  private long windowStart;

  RefusalAudit(ObjectProvider<AuditLog> audit, LongSupplier nanos) {
    this(audit, nanos, ACTION);
  }

  /** A refusal audit recording under {@code action} (one per listener). */
  RefusalAudit(ObjectProvider<AuditLog> audit, LongSupplier nanos, String action) {
    this.audit = audit;
    this.nanos = nanos;
    this.action = action;
    this.windowStart = nanos.getAsLong();
  }

  /** Audits a refusal with {@code reason} and the given details, within the per-window bound. */
  void refuse(String reason, Map<String, String> details) {
    Map<String, Long> summary = Map.of();
    boolean record;
    synchronized (this) {
      long now = nanos.getAsLong();
      if (now - windowStart >= WINDOW_NANOS) {
        summary = new LinkedHashMap<>(suppressed);
        suppressed.clear();
        recorded.clear();
        windowStart = now;
      }
      int count = recorded.merge(reason, 1, Integer::sum);
      record = count <= PER_WINDOW;
      if (!record) {
        suppressed.merge(reason, 1L, Long::sum);
      }
    }
    AuditLog log = audit.getObject();
    summary.forEach((r, n) ->
        log.recordPlatform(
            action,
            AuditOutcome.DENIED,
            Map.of("reason", "suppressed_refusals", "suppressedReason", r, "count", n.toString())));
    if (record) {
      Map<String, String> event = new HashMap<>(details);
      event.put("reason", reason);
      log.recordPlatform(action, AuditOutcome.DENIED, event);
    }
  }
}
