package com.psc.core.evidence.internal.persistence;

import com.psc.core.evidence.EvidenceCoverage;
import com.psc.core.shared.persistence.TenantJdbc;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** {@link EvidenceCoverage} in one statement, in the bound tenant under RLS. */
@Component
class CoverageStore implements EvidenceCoverage {

  private static final String SQL =
      """
      WITH entries AS (
        SELECT e.requirement_id, e.procedure_id, e.review_required,
            s.evidence_validation = 'sufficient' AS sufficient,
            EXISTS (SELECT 1 FROM evidence_mapping m
              JOIN evidence_version v ON v.tenant_id = m.tenant_id AND v.id = m.evidence_version_id
              JOIN evidence_record r ON r.tenant_id = v.tenant_id AND r.id = v.evidence_id
                AND r.current_version_no = v.version_no
              WHERE m.tenant_id = e.tenant_id AND m.version_id = e.version_id
                AND m.requirement_id = e.requirement_id
                AND v.trust_level <> 'T0_ai_generated_draft') AS collected
          FROM evidence_plan_entry e
          JOIN requirement_status s ON s.tenant_id = e.tenant_id AND s.version_id = e.version_id
            AND s.requirement_id = e.requirement_id
          WHERE e.version_id = :v AND e.state = 'planned'),
      evidence AS (
        SELECT count(*) AS required,
            count(*) FILTER (WHERE collected) AS collected,
            count(*) FILTER (WHERE collected AND sufficient) AS validated,
            count(*) FILTER (WHERE review_required) AS reviews
          FROM entries),
      procedures AS (
        SELECT t.procedure_types,
            EXISTS (SELECT 1 FROM fieldwork_procedure f
              JOIN fieldwork_record r ON r.tenant_id = f.tenant_id AND r.id = f.record_id
              WHERE f.version_id = :v AND f.requirement_id = e.requirement_id
                AND f.procedure_id = e.procedure_id AND r.method = 'interview'
                AND NOT EXISTS (SELECT 1 FROM fieldwork_record n
                  WHERE n.tenant_id = r.tenant_id AND n.replaces = r.id)) AS interviewed,
            EXISTS (SELECT 1 FROM fieldwork_procedure f
              JOIN fieldwork_record r ON r.tenant_id = f.tenant_id AND r.id = f.record_id
              WHERE f.version_id = :v AND f.requirement_id = e.requirement_id
                AND f.procedure_id = e.procedure_id AND r.method = 'observation'
                AND NOT EXISTS (SELECT 1 FROM fieldwork_record n
                  WHERE n.tenant_id = r.tenant_id AND n.replaces = r.id)) AS observed
          FROM (SELECT DISTINCT requirement_id, procedure_id FROM entries) e
          JOIN assessment_pack p ON p.version_id = :v
          JOIN testing_procedure t ON t.pack_version_id = p.pack_version_id
            AND t.procedure_id = e.procedure_id),
      fieldwork AS (
        SELECT count(*) FILTER (WHERE 'interview' = ANY (procedure_types)) AS interviews,
            count(*) FILTER (WHERE 'interview' = ANY (procedure_types) AND interviewed) AS held,
            count(*) FILTER (WHERE 'observation' = ANY (procedure_types)) AS observations,
            count(*) FILTER (WHERE 'observation' = ANY (procedure_types) AND observed) AS made
          FROM procedures),
      tests AS (
        SELECT count(*) FILTER (WHERE testing <> 'not_required') AS required,
            count(*) FILTER (WHERE testing = 'completed') AS completed,
            count(*) FILTER (WHERE testing = 'blocked') AS blocked
          FROM requirement_status
          WHERE version_id = :v AND applicability <> 'not_applicable'),
      known AS (
        SELECT EXISTS (SELECT 1 FROM evidence_plan WHERE version_id = :v) AS planned)
      SELECT planned, planned OR tests.required > 0 AS tests_known, evidence.required,
          evidence.collected, evidence.validated, evidence.reviews, fieldwork.interviews,
          fieldwork.held, fieldwork.observations, fieldwork.made,
          tests.required AS tests_required, tests.completed, tests.blocked
        FROM known, evidence, fieldwork, tests
      """;

  private final TenantJdbc jdbc;

  CoverageStore(TenantJdbc jdbc) {
    this.jdbc = jdbc;
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public Counters counters(UUID versionId) {
    return jdbc.sql(SQL)
        .param("v", versionId)
        .query((rs, n) -> {
          boolean planned = rs.getBoolean("planned");
          boolean tests = rs.getBoolean("tests_known");
          return new Counters(
              planned ? rs.getInt("required") : null,
              planned ? rs.getInt("collected") : null,
              planned ? rs.getInt("validated") : null,
              tests ? rs.getInt("tests_required") : null,
              tests ? rs.getInt("completed") : null,
              tests ? rs.getInt("blocked") : null,
              planned ? rs.getInt("interviews") : null,
              planned ? rs.getInt("held") : null,
              planned ? rs.getInt("observations") : null,
              planned ? rs.getInt("made") : null,
              planned ? rs.getInt("reviews") : null);
        })
        .single();
  }
}
