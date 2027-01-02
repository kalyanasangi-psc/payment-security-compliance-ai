package com.psc.core.agentrun.internal.persistence;

import com.psc.core.shared.persistence.TenantJdbc;
import com.psc.core.shared.security.TenantContextHolder;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Component;

/** The part of a standard each run is for (V49), and how far the runs of a version have come. */
@Component
public class RunBatchStore {

  /**
   * A requirement and what runs of one kind did about it since its basis last changed (its
   * evidence, or for the scope the facts people confirmed).
   *
   * @param handled the AI proposed something, or left it to a person and said so
   * @param tries how many runs were started for it
   * @param lastTry the last of them, or null
   */
  public record Progress(
      String requirementId,
      String applicability,
      String approval,
      boolean handled,
      int tries,
      OffsetDateTime lastTry) {}

  private static final String MINE =
      " FROM agent_run_requirement b JOIN agent_run r ON r.tenant_id = b.tenant_id"
          + " AND r.id = b.run_id WHERE b.tenant_id = s.tenant_id AND b.version_id = s.version_id"
          + " AND b.requirement_id = s.requirement_id AND r.graph = :g"
          + " AND r.created_at > c.changed";

  private static final String SAID =
      "EXISTS (SELECT 1 FROM agent_tool_call t JOIN agent_run r ON r.tenant_id = t.tenant_id"
          + " AND r.id = t.run_id WHERE t.tenant_id = s.tenant_id"
          + " AND t.subject_ref = s.requirement_id AND t.outcome = 'success'"
          + " AND r.version_id = s.version_id AND r.graph = :g AND r.created_at > c.changed"
          + " AND s.requirement_id <> ALL (coalesce(r.unreviewed_requirements, '{}'))";

  private final TenantJdbc jdbc;

  RunBatchStore(TenantJdbc jdbc) {
    this.jdbc = jdbc;
  }

  /** With the run, before its first tool call (V49 checks it). */
  public void insert(UUID runId, UUID versionId, List<String> requirementIds) {
    jdbc.sql(
            "INSERT INTO agent_run_requirement (tenant_id, run_id, version_id, requirement_id)"
                + " SELECT :t, :r, :v, q FROM unnest(CAST(:q AS text[])) AS q")
        .param("t", TenantContextHolder.require().tenantId())
        .param("r", runId)
        .param("v", versionId)
        .param("q", requirementIds.toArray(String[]::new))
        .update();
  }

  /** The requirements a run is for, in catalogue order; empty: all of its version. */
  public List<String> of(UUID runId) {
    return jdbc.sql(
            "SELECT b.requirement_id FROM agent_run_requirement b JOIN requirement_status s"
                + " ON s.tenant_id = b.tenant_id AND s.version_id = b.version_id"
                + " AND s.requirement_id = b.requirement_id WHERE b.run_id = :r ORDER BY s.ordinal")
        .param("r", runId)
        .query(String.class)
        .list();
  }

  /** Every requirement of the version in catalogue order, as far as validation runs have come. */
  public List<Progress> validation(UUID versionId) {
    return progress(
        versionId,
        "validation_gaps",
        "SELECT max(greatest(e.created_at, m.created_at)) FROM evidence_mapping m"
            + " JOIN evidence_version e ON e.tenant_id = m.tenant_id AND e.id = m.evidence_version_id"
            + " WHERE m.tenant_id = s.tenant_id AND m.version_id = s.version_id"
            + " AND m.requirement_id = s.requirement_id",
        SAID + " AND t.tool IN ('save_draft_finding', 'request_human_review'))");
  }

  /** The same for scope and applicability: a completed run names what it leaves to a person. */
  public List<Progress> scoping(UUID versionId) {
    return progress(
        versionId,
        "scoping_applicability",
        "SELECT max(f.created_at) FROM customer_fact f WHERE f.tenant_id = s.tenant_id"
            + " AND f.version_id = s.version_id AND f.recorded_by IS NOT NULL",
        "("
            + SAID
            + " AND t.tool = 'propose_applicability') OR EXISTS (SELECT 1"
            + MINE
            + " AND r.status = 'completed'))");
  }

  private List<Progress> progress(UUID versionId, String graph, String changed, String handled) {
    return jdbc.sql(
            "SELECT s.requirement_id, s.applicability, s.approval, "
                + handled
                + " AS handled, (SELECT count(*)"
                + MINE
                + ") AS tries,"
                + " (SELECT max(r.created_at)"
                + MINE
                + ") AS last_try"
                + " FROM requirement_status s CROSS JOIN LATERAL (SELECT coalesce(("
                + changed
                + "), '-infinity') AS changed) c WHERE s.version_id = :v ORDER BY s.ordinal")
        .param("g", graph)
        .param("v", versionId)
        .query((rs, n) ->
            new Progress(
                rs.getString("requirement_id"),
                rs.getString("applicability"),
                rs.getString("approval"),
                rs.getBoolean("handled"),
                rs.getInt("tries"),
                rs.getObject("last_try", OffsetDateTime.class)))
        .list();
  }
}
