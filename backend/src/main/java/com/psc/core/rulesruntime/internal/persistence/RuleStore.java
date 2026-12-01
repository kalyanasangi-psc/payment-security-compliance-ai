package com.psc.core.rulesruntime.internal.persistence;

import com.psc.core.shared.persistence.TenantJdbc;
import com.psc.core.shared.security.TenantContextHolder;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Component;

/** Rule versions (platform, read-only) and rule evaluations (tenant, insert-only). */
@Component
public class RuleStore {

  private final TenantJdbc jdbc;

  RuleStore(TenantJdbc jdbc) {
    this.jdbc = jdbc;
  }

  /**
   * Definition of a rule version from a pack the active tenant is entitled to and that is not
   * withdrawn (review 1.4 L10; the entitlement row is RLS-scoped to the tenant).
   */
  public Optional<String> ruleDefinition(UUID ruleVersionId) {
    return jdbc.sql(
            "SELECT r.definition::text FROM rule_version r"
                + " JOIN pack_version v ON v.id = r.pack_version_id AND v.state <> 'withdrawn'"
                + " JOIN pack_entitlement e ON e.pack_id = v.pack_id"
                + " WHERE r.id = :id")
        .param("id", ruleVersionId)
        .query(String.class)
        .optional();
  }

  /** Registered library and fact-schema digests of a runtime version. */
  public Optional<String[]> runtimeDigests(String version) {
    return jdbc.sql(
            "SELECT library_digest, fact_schema_digest FROM rules_runtime_version WHERE version = :v")
        .param("v", version)
        .query((rs, n) -> new String[] {rs.getString(1), rs.getString(2)})
        .optional();
  }

  public UUID insertEvaluation(
      UUID ruleVersionId,
      String runtimeVersion,
      String inputsSha256,
      String status,
      String outcome,
      String reason) {
    UUID id = UUID.randomUUID();
    jdbc.sql(
            "INSERT INTO rule_evaluation (id, tenant_id, rule_version_id, runtime_version,"
                + " inputs_sha256, status, outcome, reason) VALUES (:id, :t, :r, :v, :h, :s, :o, :x)")
        .param("id", id)
        .param("t", TenantContextHolder.require().tenantId())
        .param("r", ruleVersionId)
        .param("v", runtimeVersion)
        .param("h", inputsSha256)
        .param("s", status)
        .param("o", outcome)
        .param("x", reason)
        .update();
    return id;
  }
}
