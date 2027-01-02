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
   * @param judged it proposed a result
   * @param saidBy source of the latest proposal of a finding, "" without one
   * @param said its value, "" without one
   * @param tries how many runs were started for it
   * @param lastTry the last of them, or null
   */
  public record Progress(
      String requirementId,
      String applicability,
      String approval,
      boolean handled,
      boolean judged,
      String finding,
      String saidBy,
      String said,
      boolean rejected,
      int tries,
      OffsetDateTime lastTry) {}

  /** Not a run that no AI service took up, or that ended for lack of money or of a model. */
  private static final String LOOKED =
      " AND NOT (r.status = 'failed' AND (r.tool_calls = 0 OR r.stopped_by IS NOT NULL))";

  private static final String MINE =
      " FROM agent_run_requirement b JOIN agent_run r ON r.tenant_id = b.tenant_id"
          + " AND r.id = b.run_id WHERE b.tenant_id = s.tenant_id AND b.version_id = s.version_id"
          + " AND b.requirement_id = s.requirement_id AND r.graph = :g"
          + " AND r.created_at > c.changed"
          + LOOKED;

  private static final String SAID =
      "EXISTS (SELECT 1 FROM agent_tool_call t JOIN agent_run r ON r.tenant_id = t.tenant_id"
          + " AND r.id = t.run_id WHERE t.tenant_id = s.tenant_id"
          + " AND t.subject_ref = s.requirement_id AND t.outcome = 'success'"
          + " AND r.version_id = s.version_id AND r.graph = :g AND r.created_at > c.changed"
          + " AND s.requirement_id <> ALL (coalesce(r.unreviewed_requirements, '{}'))";

  /** Whether a person did not accept this proposal. */
  private static final String REJECTED =
      " EXISTS (SELECT 1 FROM review_task k WHERE k.tenant_id = s.tenant_id"
          + " AND k.version_id = s.version_id AND k.subject_ref = s.requirement_id"
          + " AND k.decision = 'reject' AND k.payload ->> 'proposalId' = %s.id::text)";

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

  /**
   * The same for the evidence plan: a run that saw a requirement says so, also without a remark.
   */
  public List<Progress> planning(UUID versionId) {
    return progress(
        versionId,
        "planning_collection",
        "SELECT NULL::timestamptz",
        SAID + " AND t.tool = 'propose_evidence_requirements')");
  }

  /** How often the AI was started to write about the results since one last changed. */
  public int reportTries(UUID versionId) {
    return jdbc.sql(
            "SELECT count(*) FROM agent_run r WHERE r.version_id = :v AND r.graph = 'reporting'"
                + " AND r.created_at > coalesce((SELECT max(h.created_at) FROM"
                + " requirement_status_history h"
                + " WHERE h.tenant_id = r.tenant_id AND h.version_id = r.version_id), '-infinity')"
                + LOOKED)
        .param("v", versionId)
        .query(Integer.class)
        .single();
  }

  /**
   * Requirements whose latest result is a conclusion of the AI without a second opinion, apart from
   * those that two runs already tried to give one, and those that one is running for.
   */
  public List<String> withoutOpinion(UUID versionId, int tries) {
    return jdbc.sql(
            "SELECT s.requirement_id FROM requirement_status s CROSS JOIN LATERAL (SELECT p.source,"
                + " p.proposed_value, p.created_at, p.id FROM status_proposal p WHERE p.tenant_id ="
                + " s.tenant_id AND p.version_id = s.version_id AND p.requirement_id ="
                + " s.requirement_id AND p.dimension = 'finding' AND p.source <> 'review'"
                + " ORDER BY p.created_at DESC, p.id LIMIT 1) p WHERE s.version_id = :v"
                + " AND p.source = 'ai' AND p.proposed_value IN ('satisfied', 'not_satisfied')"
                + " AND NOT "
                + REJECTED.formatted("p")
                + " AND NOT EXISTS (SELECT 1 FROM verification_result o WHERE o.tenant_id ="
                + " s.tenant_id AND o.version_id = s.version_id AND o.requirement_id ="
                + " s.requirement_id AND o.created_at > p.created_at)"
                + " AND NOT EXISTS (SELECT 1 FROM agent_run r WHERE r.tenant_id = s.tenant_id"
                + " AND r.version_id = s.version_id AND r.subject_requirement_id = s.requirement_id"
                + " AND r.status IN ('running', 'interrupted'))"
                + " AND (SELECT count(*) FROM agent_run r WHERE r.tenant_id = s.tenant_id"
                + " AND r.version_id = s.version_id AND r.subject_requirement_id = s.requirement_id"
                + " AND r.created_at > p.created_at"
                + LOOKED
                + ") < :n ORDER BY s.ordinal")
        .param("v", versionId)
        .param("n", tries)
        .query(String.class)
        .list();
  }

  /** Whether people wrote or sent something no discovery run has looked at yet. */
  public boolean unread(UUID versionId, int tries) {
    return news(
        versionId,
        "discovery",
        tries,
        "greatest((SELECT max(c.created_at) FROM chat_message c WHERE c.version_id = :v"
            + " AND c.role = 'person'), (SELECT max(greatest(e.created_at,"
            + " m.created_at)) FROM evidence_version e"
            + " JOIN evidence_mapping m ON m.tenant_id = e.tenant_id"
            + " AND m.evidence_version_id = e.id WHERE m.version_id = :v))");
  }

  /** Whether no run has looked at the components since a person last stated a fact. */
  public boolean unscoped(UUID versionId, int tries) {
    return news(
        versionId,
        "scoping_applicability",
        tries,
        "coalesce((SELECT max(f.created_at) FROM customer_fact f WHERE f.version_id = :v"
            + " AND f.recorded_by IS NOT NULL), '-infinity')");
  }

  /** True until one run started after {@code latest} completed, or so many ended otherwise. */
  private boolean news(UUID versionId, String graph, int tries, String latest) {
    return jdbc.sql(
            "SELECT coalesce((SELECT count(*) FILTER (WHERE r.status = 'completed') = 0"
                + " AND count(*) < :n FROM agent_run r WHERE r.version_id = :v AND r.graph = :g"
                + " AND r.created_at > n.latest"
                + LOOKED
                + ") AND n.latest IS NOT NULL, false) FROM (SELECT "
                + latest
                + " AS latest) n")
        .param("v", versionId)
        .param("g", graph)
        .param("n", tries)
        .query(Boolean.class)
        .single();
  }

  private List<Progress> progress(UUID versionId, String graph, String changed, String handled) {
    return jdbc.sql(
            "SELECT s.requirement_id, s.applicability, s.approval, s.finding,"
                + " coalesce(f.source, '') AS said_by, coalesce(f.proposed_value, '') AS said,"
                + REJECTED.formatted("f")
                + " AS rejected, "
                + handled
                + " AS handled, "
                + SAID
                + " AND t.tool = 'save_draft_finding') AS judged, (SELECT count(*)"
                + MINE
                + ") AS tries,"
                + " (SELECT max(r.created_at)"
                + MINE
                + ") AS last_try"
                + " FROM requirement_status s CROSS JOIN LATERAL (SELECT coalesce(("
                + changed
                + "), '-infinity') AS changed) c LEFT JOIN LATERAL (SELECT p.id, p.source,"
                + " p.proposed_value FROM status_proposal p WHERE p.tenant_id = s.tenant_id"
                + " AND p.version_id = s.version_id AND p.requirement_id = s.requirement_id"
                + " AND p.dimension = 'finding' ORDER BY p.created_at DESC, p.id LIMIT 1) f"
                + " ON true WHERE s.version_id = :v ORDER BY s.ordinal")
        .param("g", graph)
        .param("v", versionId)
        .query((rs, n) ->
            new Progress(
                rs.getString("requirement_id"),
                rs.getString("applicability"),
                rs.getString("approval"),
                rs.getBoolean("handled"),
                rs.getBoolean("judged"),
                rs.getString("finding"),
                rs.getString("said_by"),
                rs.getString("said"),
                rs.getBoolean("rejected"),
                rs.getInt("tries"),
                rs.getObject("last_try", OffsetDateTime.class)))
        .list();
  }
}
