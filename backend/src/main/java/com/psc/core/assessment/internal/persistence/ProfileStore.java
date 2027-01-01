package com.psc.core.assessment.internal.persistence;

import com.psc.core.shared.persistence.DatabaseRefusals;
import com.psc.core.shared.persistence.TenantJdbc;
import com.psc.core.shared.security.TenantContextHolder;
import com.psc.core.shared.web.ApiException;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** What an assessment rests on and the evidence for its exclusions (V46). Only adds rows. */
@Component
public class ProfileStore {

  /** What a version was last compared with. */
  public record Profile(UUID architectureId, JsonNode facts) {}

  /**
   * Evidence attached to an exclusion.
   *
   * @param contributedBy everybody who had a part in the evidence (V39), or let that of a linked
   *     assessment count here
   * @param counts accepted for this assessment version and not replaced by a newer file
   */
  public record Attached(
      UUID decisionId,
      UUID evidenceId,
      String fileName,
      UUID addedBy,
      Set<UUID> contributedBy,
      boolean counts) {

    public Attached {
      contributedBy = Set.copyOf(contributedBy);
    }
  }

  private final TenantJdbc jdbc;
  private final JsonMapper json;

  ProfileStore(TenantJdbc jdbc, JsonMapper json) {
    this.jdbc = jdbc;
    this.json = json;
  }

  public Optional<Profile> latest(UUID versionId) {
    return jdbc.sql(
            "SELECT architecture_id, facts::text FROM assessment_profile WHERE version_id = :v"
                + " ORDER BY seq DESC LIMIT 1")
        .param("v", versionId)
        .query((rs, n) -> new Profile(rs.getObject(1, UUID.class), json.readTree(rs.getString(2))))
        .optional();
  }

  public void insert(UUID versionId, UUID architectureId, JsonNode facts, UUID by) {
    try {
      jdbc.sql(
              "INSERT INTO assessment_profile (id, tenant_id, version_id, architecture_id, facts,"
                  + " recorded_by) VALUES (:id, :t, :v, :a, CAST(:f AS jsonb), :u)")
          .param("id", UUID.randomUUID())
          .param("t", TenantContextHolder.require().tenantId())
          .param("v", versionId)
          .param("a", architectureId)
          .param("f", json.writeValueAsString(facts))
          .param("u", by)
          .update();
    } catch (DataAccessException e) {
      if (DatabaseRefusals.reason(e).filter("profile_architecture"::equals).isPresent()) {
        throw ApiException.conflict(
            "ARCHITECTURE_OUTDATED", "A newer architecture version is confirmed by now");
      }
      throw e;
    }
  }

  /**
   * Attaches the present versions of accepted evidence; anything else is refused.
   *
   * @return how many were not attached before
   */
  public int attach(UUID versionId, UUID decisionId, Collection<UUID> evidenceIds, UUID by) {
    try {
      int[] counts =
          jdbc.sql(
                  "WITH wanted AS (SELECT DISTINCT r.tenant_id, v.id FROM evidence_record r"
                      + " JOIN evidence_version v ON v.tenant_id = r.tenant_id"
                      + "   AND v.evidence_id = r.id AND v.version_no = r.current_version_no"
                      + " JOIN evidence_mapping m ON m.tenant_id = v.tenant_id"
                      + "   AND m.evidence_version_id = v.id AND m.version_id = :v"
                      + " WHERE r.id = ANY(CAST(:e AS uuid[]))),"
                      + " added AS (INSERT INTO scope_decision_evidence (tenant_id,"
                      + " scope_decision_id, evidence_version_id, version_id, added_by)"
                      + " SELECT tenant_id, :d, id, :v, :u FROM wanted"
                      + " ON CONFLICT DO NOTHING RETURNING 1)"
                      + " SELECT (SELECT count(*) FROM wanted), (SELECT count(*) FROM added)")
              .param("v", versionId)
              .param("e", evidenceIds.toArray(UUID[]::new))
              .param("d", decisionId)
              .param("u", by)
              .query((rs, n) -> new int[] {rs.getInt(1), rs.getInt(2)})
              .single();
      if (counts[0] != evidenceIds.size()) {
        throw unusable();
      }
      return counts[1];
    } catch (DataAccessException e) {
      if (DatabaseRefusals.reason(e).filter("scope_evidence"::equals).isPresent()) {
        throw unusable();
      }
      throw e;
    }
  }

  public List<Attached> attached(UUID versionId) {
    return jdbc.sql(
            "SELECT x.scope_decision_id, v.evidence_id, u.file_name, x.added_by,"
                + " ARRAY(SELECT DISTINCT m.user_id FROM membership m"
                + "   WHERE m.tenant_id = x.tenant_id"
                + "   AND contributed_evidence(x.tenant_id, x.evidence_version_id, m.user_id)"
                + "   UNION SELECT p.id FROM evidence_share s"
                + "   CROSS JOIN LATERAL (VALUES (s.offered_by), (s.decided_by)) p (id)"
                + "   WHERE s.tenant_id = x.tenant_id AND s.version_id = x.version_id"
                + "   AND s.evidence_version_id = x.evidence_version_id"
                + "   AND p.id IS NOT NULL),"
                + " scope_evidence_counts(x.tenant_id, x.version_id, x.evidence_version_id)"
                + " FROM scope_decision_evidence x"
                + " JOIN evidence_version v ON v.tenant_id = x.tenant_id"
                + "   AND v.id = x.evidence_version_id"
                + " JOIN evidence_upload u ON u.tenant_id = v.tenant_id AND u.id = v.upload_id"
                + " WHERE x.version_id = :v ORDER BY x.created_at, v.evidence_id")
        .param("v", versionId)
        .query((rs, n) ->
            new Attached(
                rs.getObject(1, UUID.class),
                rs.getObject(2, UUID.class),
                rs.getString(3),
                rs.getObject(4, UUID.class),
                Set.of((UUID[]) rs.getArray(5).getArray()),
                rs.getBoolean(6)))
        .list();
  }

  private static ApiException unusable() {
    return new ApiException(
        HttpStatus.UNPROCESSABLE_CONTENT,
        "SCOPE_EVIDENCE_NOT_USABLE",
        "Only accepted, current evidence of this assessment can support an exclusion");
  }
}
