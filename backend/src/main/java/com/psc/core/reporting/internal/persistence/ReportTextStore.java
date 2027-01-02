package com.psc.core.reporting.internal.persistence;

import com.psc.core.shared.persistence.TenantJdbc;
import com.psc.core.shared.security.TenantContextHolder;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Repository;

/** What the AI wrote about the results of a version (V52). */
@Repository
public class ReportTextStore {

  private final TenantJdbc jdbc;

  ReportTextStore(TenantJdbc jdbc) {
    this.jdbc = jdbc;
  }

  public void insert(
      UUID id, UUID versionId, UUID runId, String part, String body, String fingerprint) {
    jdbc.sql(
            "INSERT INTO report_text (id, tenant_id, version_id, run_id, part, body,"
                + " results_fingerprint, created_by) VALUES (:id, :t, :v, :r, :p, :b, :f, :u)")
        .param("id", id)
        .param("t", TenantContextHolder.require().tenantId())
        .param("v", versionId)
        .param("r", runId)
        .param("p", part)
        .param("b", body)
        .param("f", fingerprint)
        .param("u", TenantContextHolder.require().userId().orElseThrow())
        .update();
  }

  /** The latest text of each part about exactly these results, in the order of the report. */
  public List<String> about(UUID versionId, String fingerprint) {
    return jdbc.sql(
            "SELECT body FROM (SELECT DISTINCT ON (part) part, body FROM report_text"
                + " WHERE version_id = :v AND results_fingerprint = :f ORDER BY part, seq DESC) t"
                + " ORDER BY array_position(ARRAY['overview', 'gaps', 'next_steps'], part)")
        .param("v", versionId)
        .param("f", fingerprint)
        .query(String.class)
        .list();
  }
}
