package com.psc.core.audit.internal.persistence;

import com.psc.core.audit.AuditLog;
import com.psc.core.audit.AuditOutcome;
import com.psc.core.shared.dlp.DlpRuleset;
import com.psc.core.shared.persistence.AdminDatabase;
import com.psc.core.shared.persistence.TenantJdbc;
import com.psc.core.shared.security.TenantContext;
import com.psc.core.shared.security.TenantContextHolder;
import com.psc.core.shared.web.CorrelationId;
import java.util.Map;
import java.util.TreeMap;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/** Writes audit events through the tenant-aware connection (RLS WITH CHECK applies). */
@Component
class JdbcAuditLog implements AuditLog {

  private static final int MAX_DETAIL_LENGTH = 256;

  private final TenantJdbc jdbc;
  private final AdminDatabase admin;
  private final JsonMapper json;

  JdbcAuditLog(TenantJdbc jdbc, AdminDatabase admin, JsonMapper json) {
    this.jdbc = jdbc;
    this.admin = admin;
    this.json = json;
  }

  @Override
  public void recordAdmin(String action, AuditOutcome outcome, Map<String, String> details) {
    String body = toJson(details);
    admin.inTransaction(j ->
        j.sql(
                "INSERT INTO platform_audit_event (action, outcome, correlation_id, details)"
                    + " VALUES (:a, :o, :c, CAST(:d AS jsonb))")
            .param("a", action)
            .param("o", outcome.code())
            .param("c", CorrelationId.current())
            .param("d", body)
            .update());
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public void record(
      String action,
      AuditOutcome outcome,
      String subjectType,
      String subjectId,
      Map<String, String> details) {
    insert(action, outcome, subjectType, subjectId, details);
  }

  @Override
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void recordIndependently(
      String action,
      AuditOutcome outcome,
      String subjectType,
      String subjectId,
      Map<String, String> details) {
    insert(action, outcome, subjectType, subjectId, details);
  }

  @Override
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void recordPlatform(String action, AuditOutcome outcome, Map<String, String> details) {
    jdbc.sql(
            "INSERT INTO platform_audit_event (action, outcome, correlation_id, details)"
                + " VALUES (:a, :o, :c, CAST(:d AS jsonb))")
        .param("a", action)
        .param("o", outcome.code())
        .param("c", CorrelationId.current())
        .param("d", toJson(details))
        .update();
  }

  private void insert(
      String action,
      AuditOutcome outcome,
      String subjectType,
      String subjectId,
      Map<String, String> details) {
    TenantContext context = TenantContextHolder.require();
    jdbc.sql(
            "INSERT INTO audit_event (tenant_id, actor_user_id, action, outcome, subject_type,"
                + " subject_id, correlation_id, details)"
                + " VALUES (:t, :u, :a, :o, :st, :si, :c, CAST(:d AS jsonb))")
        .param("t", context.tenantId())
        .param("u", context.userId().orElse(null))
        .param("a", action)
        .param("o", outcome.code())
        .param("st", subjectType)
        .param("si", subjectId == null ? null : DlpRuleset.packaged().storableDetail(subjectId))
        .param("c", CorrelationId.current())
        .param("d", toJson(TenantContextHolder.forAbsent() ? led(details) : details))
        .update();
  }

  /** What Core did in the name of a person is never shown as done by them (ADR-0025 am. 9). */
  private static Map<String, String> led(Map<String, String> details) {
    Map<String, String> marked = new TreeMap<>(details);
    marked.put("led", "true");
    return marked;
  }

  private static String bounded(String value) {
    return value.length() <= MAX_DETAIL_LENGTH ? value : value.substring(0, MAX_DETAIL_LENGTH);
  }

  /** The last net: whatever a caller hands over, no card data and no secret enters the audit. */
  private String toJson(Map<String, String> details) {
    Map<String, String> bounded = new TreeMap<>();
    details.forEach((k, v) ->
        bounded.put(k, v == null ? null : bounded(DlpRuleset.packaged().storableDetail(v))));
    return json.writeValueAsString(bounded);
  }
}
