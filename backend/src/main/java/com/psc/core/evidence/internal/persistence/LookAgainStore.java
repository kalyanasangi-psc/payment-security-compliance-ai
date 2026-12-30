package com.psc.core.evidence.internal.persistence;

import com.psc.core.shared.persistence.TenantJdbc;
import com.psc.core.shared.security.TenantContextHolder;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** Reasons to look at a result again (V39). They are only ever added. */
@Component
public class LookAgainStore {

  /** The latest answers about one piece of evidence that counts. */
  public record Answered(
      UUID readingId, String definitionId, List<String> requirementIds, LocalDate evidenceDate) {

    public Answered {
      requirementIds = List.copyOf(requirementIds);
    }
  }

  /** Newly collected evidence nobody answered questions about, and what was said before. */
  public record Collected(
      UUID evidenceId,
      UUID evidenceVersionId,
      String definitionId,
      List<String> requirementIds,
      String answersJson) {

    public Collected {
      requirementIds = List.copyOf(requirementIds);
    }
  }

  /** An accepted offer whose evidence was withdrawn or replaced since. */
  public record Lost(UUID shareId, String definitionId, List<String> requirementIds) {

    public Lost {
      requirementIds = List.copyOf(requirementIds);
    }
  }

  /** A reason that was found before. */
  public record Found(
      String cause,
      UUID subjectId,
      String definitionId,
      List<String> requirementIds,
      LocalDate since) {

    public Found {
      requirementIds = List.copyOf(requirementIds);
    }
  }

  private final TenantJdbc jdbc;

  LookAgainStore(TenantJdbc jdbc) {
    this.jdbc = jdbc;
  }

  /** Announces the assessments due for their daily look, in every tenant; how many. */
  @Transactional
  public int announce(int batch) {
    return jdbc.sql("SELECT announce_assessment_watch(:b)")
        .param("b", batch)
        .query(Integer.class)
        .single();
  }

  /** Current evidence only, and per evidence and definition the latest answers. */
  public List<Answered> answered(UUID versionId) {
    return jdbc.sql(
            "SELECT DISTINCT ON (g.evidence_version_id, g.definition_id) g.id,"
                + " g.definition_id, ARRAY(SELECT q.id FROM unnest(g.requirement_ids) AS q (id)"
                + "   WHERE evidence_counts_for(g.tenant_id, g.evidence_version_id, g.version_id,"
                + "     g.definition_id, q.id)) AS requirement_ids,"
                + " g.evidence_date FROM evidence_reading g"
                + " JOIN evidence_version v ON v.tenant_id = g.tenant_id"
                + "   AND v.id = g.evidence_version_id"
                + " JOIN evidence_record r ON r.tenant_id = v.tenant_id AND r.id = v.evidence_id"
                + "   AND r.current_version_no = v.version_no"
                + " WHERE g.version_id = :v AND EXISTS (SELECT 1 FROM evidence_mapping m"
                + "   WHERE m.tenant_id = g.tenant_id AND m.version_id = g.version_id"
                + "   AND m.evidence_version_id = g.evidence_version_id)"
                + " ORDER BY g.evidence_version_id, g.definition_id, g.seq DESC")
        .param("v", versionId)
        .query((rs, n) ->
            new Answered(
                rs.getObject(1, UUID.class),
                rs.getString(2),
                List.of((String[]) rs.getArray(3).getArray()),
                rs.getObject(4, LocalDate.class)))
        .list();
  }

  /** {@code answersJson}: the last answers about an earlier version of it. */
  public List<Collected> collectedAnew(UUID versionId) {
    return jdbc
        .sql(
            "SELECT DISTINCT ON (v.created_at, v.id, g.definition_id) v.evidence_id, v.id,"
                + " g.definition_id, ARRAY(SELECT q.id FROM unnest(g.requirement_ids) AS q (id)"
                + "   WHERE evidence_counts_for(g.tenant_id, v.id, g.version_id,"
                + "     g.definition_id, q.id)) AS requirement_ids,"
                + " g.answers::text FROM evidence_reading g"
                + " JOIN evidence_version p ON p.tenant_id = g.tenant_id"
                + "   AND p.id = g.evidence_version_id"
                + " JOIN evidence_record r ON r.tenant_id = p.tenant_id AND r.id = p.evidence_id"
                + " JOIN evidence_version v ON v.tenant_id = r.tenant_id AND v.evidence_id = r.id"
                + "   AND v.version_no = r.current_version_no AND v.version_no > p.version_no"
                + "   AND v.collection_method = 'automatic'"
                + " WHERE g.version_id = :v AND EXISTS (SELECT 1 FROM evidence_mapping m"
                + "   WHERE m.tenant_id = v.tenant_id AND m.version_id = g.version_id"
                + "   AND m.evidence_version_id = v.id)"
                + " AND NOT EXISTS (SELECT 1 FROM evidence_reading l WHERE l.tenant_id = v.tenant_id"
                + "   AND l.evidence_version_id = v.id AND l.version_id = g.version_id"
                + "   AND l.definition_id = g.definition_id)"
                + " ORDER BY v.created_at DESC, v.id, g.definition_id, g.seq DESC")
        .param("v", versionId)
        .query((rs, n) ->
            new Collected(
                rs.getObject(1, UUID.class),
                rs.getObject(2, UUID.class),
                rs.getString(3),
                List.of((String[]) rs.getArray(4).getArray()),
                rs.getString(5)))
        .list()
        .stream()
        .filter(c -> !c.requirementIds().isEmpty())
        .toList();
  }

  /**
   * Accepted offers whose evidence is no longer what was accepted. An open version whose
   * requirements were answered from other evidence or concluded again since then needs no other
   * look; answers that were there before settle nothing.
   */
  public List<Lost> lost(UUID versionId) {
    return jdbc.sql(
            "SELECT s.id, s.definition_id, ARRAY(SELECT q.id FROM unnest(s.requirement_ids) AS q (id)"
                + "   WHERE a.immutable_at IS NOT NULL OR NOT (EXISTS (SELECT 1"
                + "     FROM evidence_reading g JOIN evidence_version e ON e.tenant_id = g.tenant_id"
                + "       AND e.id = g.evidence_version_id"
                + "     JOIN evidence_record c ON c.tenant_id = e.tenant_id AND c.id = e.evidence_id"
                + "       AND c.current_version_no = e.version_no"
                + "     WHERE g.tenant_id = s.tenant_id AND g.version_id = s.version_id"
                + "       AND g.definition_id = s.definition_id AND g.created_at > l.lost_at"
                + "       AND q.id = ANY (g.requirement_ids)"
                + "       AND evidence_counts_for(g.tenant_id, g.evidence_version_id, g.version_id,"
                + "         g.definition_id, q.id))"
                + "     OR EXISTS (SELECT 1 FROM status_proposal p WHERE p.tenant_id = s.tenant_id"
                + "       AND p.version_id = s.version_id AND p.requirement_id = q.id"
                + "       AND p.dimension = 'finding' AND p.source = 'human'"
                + "       AND p.resulting_value IN ('satisfied', 'not_satisfied')"
                + "       AND p.created_at > l.lost_at)))"
                + " FROM evidence_share s"
                + " JOIN assessment_version a ON a.tenant_id = s.tenant_id AND a.id = s.version_id"
                + " JOIN evidence_version v ON v.tenant_id = s.tenant_id"
                + "   AND v.id = s.evidence_version_id"
                + " JOIN evidence_record r ON r.tenant_id = v.tenant_id AND r.id = v.evidence_id"
                + " CROSS JOIN LATERAL (SELECT least(s.withdrawn_at, (SELECT min(n.created_at)"
                + "   FROM evidence_version n WHERE n.tenant_id = v.tenant_id"
                + "   AND n.evidence_id = v.evidence_id AND n.version_no > v.version_no))"
                + "   AS lost_at) l"
                + " WHERE s.version_id = :v AND s.decided_by IS NOT NULL AND s.scope_fits"
                + " AND s.age_fits AND s.method_fits AND s.coverage_fits"
                + " AND (s.status = 'withdrawn' OR v.version_no <> r.current_version_no)"
                + " ORDER BY s.created_at, s.id")
        .param("v", versionId)
        .query((rs, n) ->
            new Lost(
                rs.getObject(1, UUID.class),
                rs.getString(2),
                List.of((String[]) rs.getArray(3).getArray())))
        .list();
  }

  /** Assessments that accepted this evidence from another one. */
  public List<UUID> acceptedIn(UUID evidenceId) {
    return jdbc.sql(
            "SELECT DISTINCT assessment_id FROM evidence_share WHERE evidence_id = :e"
                + " AND decided_by IS NOT NULL AND status <> 'refused'")
        .param("e", evidenceId)
        .query(UUID.class)
        .list();
  }

  /** False when it was found before. */
  public boolean insert(
      UUID assessmentId,
      UUID versionId,
      String cause,
      UUID subject,
      String definitionId,
      List<String> requirementIds) {
    return jdbc.sql(
                "INSERT INTO look_again (id, tenant_id, assessment_id, version_id, cause,"
                    + " subject_id, definition_id, requirement_ids) VALUES (:id, :t, :a, :v, :c, :s, :d,"
                    + " CAST(:r AS text[])) ON CONFLICT DO NOTHING")
            .param("id", UUID.randomUUID())
            .param("t", TenantContextHolder.require().tenantId())
            .param("a", assessmentId)
            .param("v", versionId)
            .param("c", cause)
            .param("s", subject)
            .param("d", definitionId)
            .param("r", requirementIds.toArray(String[]::new))
            .update()
        == 1;
  }

  public List<Found> found(UUID versionId) {
    return jdbc.sql(
            "SELECT cause, subject_id, definition_id, requirement_ids, (found_at AT TIME ZONE 'UTC')::date"
                + " FROM look_again WHERE version_id = :v ORDER BY found_at, id")
        .param("v", versionId)
        .query((rs, n) ->
            new Found(
                rs.getString(1),
                rs.getObject(2, UUID.class),
                rs.getString(3),
                List.of((String[]) rs.getArray(4).getArray()),
                rs.getObject(5, LocalDate.class)))
        .list();
  }
}
