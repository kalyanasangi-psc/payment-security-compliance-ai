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
      WITH version AS (
        -- A closed version keeps its counters: nothing expires there any more.
        SELECT (coalesce(immutable_at, now()) AT TIME ZONE 'UTC')::date AS today, immutable_at
          FROM assessment_version WHERE id = :v),
      entries AS (
        SELECT e.requirement_id, e.procedure_id, e.review_required, e.validity_days,
            s.evidence_validation = 'sufficient' AS sufficient,
            EXISTS (SELECT 1 FROM evidence_mapping m
              JOIN evidence_version v ON v.tenant_id = m.tenant_id AND v.id = m.evidence_version_id
              JOIN evidence_record r ON r.tenant_id = v.tenant_id AND r.id = v.evidence_id
              JOIN evidence_upload u ON u.tenant_id = v.tenant_id AND u.id = v.upload_id
              LEFT JOIN evidence_request q ON q.tenant_id = u.tenant_id
                AND q.id = u.evidence_request_id AND q.version_id = e.version_id
                AND q.definition_id = e.definition_id
              -- The newest answers that a person recorded for the definition.
              LEFT JOIN LATERAL (SELECT a.evidence_date FROM evidence_reading a
                WHERE a.tenant_id = m.tenant_id AND a.version_id = e.version_id
                  AND a.evidence_version_id = v.id AND a.definition_id = e.definition_id
                  AND e.requirement_id = ANY (a.requirement_ids)
                ORDER BY a.seq DESC LIMIT 1) answers ON true
              WHERE m.tenant_id = e.tenant_id AND m.version_id = e.version_id
                AND m.requirement_id = e.requirement_id
                AND v.trust_level <> 'T0_ai_generated_draft'
                -- The newest one, or the newest of the day it closed: an assessment that lent the
                -- evidence may replace it afterwards.
                AND CASE WHEN version.immutable_at IS NULL THEN r.current_version_no = v.version_no
                  ELSE NOT EXISTS (SELECT 1 FROM evidence_version n WHERE n.tenant_id = v.tenant_id
                    AND n.evidence_id = v.evidence_id AND n.version_no > v.version_no
                    AND n.created_at <= version.immutable_at) END
                -- Evidence of a linked assessment counts per definition, and only while accepted.
                AND evidence_counts_for(m.tenant_id, v.id, e.version_id, e.definition_id,
                  e.requirement_id)
                AND (q.id IS NOT NULL OR answers.evidence_date IS NOT NULL
                  OR EXISTS (SELECT 1 FROM evidence_share o WHERE o.tenant_id = e.tenant_id
                    AND o.evidence_version_id = v.id AND o.version_id = e.version_id
                    AND o.definition_id = e.definition_id
                    AND e.requirement_id = ANY (o.requirement_ids)
                    AND (o.status = 'accepted' OR (o.status = 'withdrawn'
                      AND o.decided_by IS NOT NULL AND o.after_closure))))
                -- Without a recorded day it is at least as old as its file is here.
                AND (e.validity_days IS NULL OR version.today - e.validity_days
                  <= coalesce(answers.evidence_date, (v.created_at AT TIME ZONE 'UTC')::date))
              ) AS collected
          FROM version, evidence_plan_entry e
          JOIN requirement_status s ON s.tenant_id = e.tenant_id AND s.version_id = e.version_id
            AND s.requirement_id = e.requirement_id
          WHERE e.version_id = :v AND e.state = 'planned'),
      evidence AS (
        SELECT count(*) AS required,
            count(*) FILTER (WHERE collected) AS collected,
            count(*) FILTER (WHERE collected AND sufficient) AS validated,
            count(*) FILTER (WHERE review_required) AS reviews
          FROM entries),
      counted AS (
        SELECT f.requirement_id, f.procedure_id, r.method, max(r.held_on) AS held_on
          FROM fieldwork_procedure f
          JOIN fieldwork_record r ON r.tenant_id = f.tenant_id AND r.id = f.record_id
          WHERE f.version_id = :v
            AND NOT EXISTS (SELECT 1 FROM fieldwork_record n
              WHERE n.tenant_id = r.tenant_id AND n.replaces = r.id)
            AND NOT EXISTS (SELECT 1 FROM fieldwork_withdrawal w
              WHERE w.tenant_id = r.tenant_id AND w.record_id = r.id)
          GROUP BY f.requirement_id, f.procedure_id, r.method),
      procedures AS (
        SELECT t.procedure_types,
            EXISTS (SELECT 1 FROM counted c WHERE c.requirement_id = e.requirement_id
              AND c.procedure_id = e.procedure_id AND c.method = 'interview'
              AND (e.validity_days IS NULL OR c.held_on >= version.today - e.validity_days))
              AS interviewed,
            EXISTS (SELECT 1 FROM counted c WHERE c.requirement_id = e.requirement_id
              AND c.procedure_id = e.procedure_id AND c.method = 'observation'
              AND (e.validity_days IS NULL OR c.held_on >= version.today - e.validity_days))
              AS observed
          -- A procedure with several entries: the shortest validity that one of them states.
          FROM version, (SELECT requirement_id, procedure_id, min(validity_days) AS validity_days
            FROM entries GROUP BY requirement_id, procedure_id) e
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
