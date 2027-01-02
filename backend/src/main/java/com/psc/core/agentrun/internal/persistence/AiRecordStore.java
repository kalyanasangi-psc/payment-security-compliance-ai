package com.psc.core.agentrun.internal.persistence;

import com.psc.core.shared.persistence.DatabaseRefusals;
import com.psc.core.shared.persistence.TenantJdbc;
import com.psc.core.shared.security.TenantContextHolder;
import com.psc.core.shared.web.ApiException;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;

/** What the AI suggested and what its calls cost (V30), in the bound tenant under RLS. */
@Component
public class AiRecordStore {

  /** A suggestion to store; the evidence version and the definition only for {@code answers}. */
  public record NewSuggestion(
      UUID versionId,
      UUID runId,
      String requirementId,
      String kind,
      UUID evidenceVersionId,
      String definitionId,
      String contentJson) {}

  /** A stored suggestion. */
  public record Suggestion(
      UUID id,
      UUID versionId,
      UUID runId,
      UUID startedBy,
      String requirementId,
      String kind,
      UUID evidenceId,
      UUID evidenceVersionId,
      Integer evidenceVersion,
      String definitionId,
      String contentJson,
      String status,
      boolean current,
      OffsetDateTime createdAt) {}

  /** One call of a model: counts and versions, never a prompt or an answer. */
  public record NewCall(
      UUID versionId,
      UUID runId,
      String requirementId,
      String task,
      String model,
      String modelVersion,
      String promptVersion,
      String promptDigest,
      int tokensIn,
      int tokensOut,
      long costMicros,
      int attempts,
      int withheldUnits,
      int latencyMs,
      String outcome) {}

  /** What a run used so far. */
  public record Usage(long calls, long tokensIn, long tokensOut, long costMicros, long open) {
    public static final Usage NONE = new Usage(0, 0, 0, 0, 0);
  }

  private static final String COLUMNS =
      "SELECT s.id, s.version_id, s.run_id, r.initiated_by, s.requirement_id, s.kind,"
          + " s.evidence_version_id, v.evidence_id, v.version_no, s.definition_id,"
          + " s.content::text AS content, s.status, s.created_at,"
          // False when evidence the AI read was replaced since.
          + " NOT EXISTS (SELECT 1 FROM jsonb_array_elements("
          + "   coalesce(s.content -> 'evidence', '[]'::jsonb)) x WHERE NOT EXISTS ("
          + "   SELECT 1 FROM evidence_record e WHERE e.tenant_id = s.tenant_id"
          + "     AND e.id = CAST(x ->> 'evidenceId' AS uuid)"
          + "     AND e.current_version_no = CAST(x ->> 'evidenceVersion' AS integer)))"
          + "   AS is_current FROM ai_suggestion s"
          + " JOIN agent_run r ON r.tenant_id = s.tenant_id AND r.id = s.run_id"
          + " LEFT JOIN evidence_version v ON v.tenant_id = s.tenant_id"
          + " AND v.id = s.evidence_version_id";

  private final TenantJdbc jdbc;

  AiRecordStore(TenantJdbc jdbc) {
    this.jdbc = jdbc;
  }

  /** Stores a suggestion; an open one about the same thing is replaced. */
  public UUID insert(NewSuggestion s) {
    boolean waits = "answers".equals(s.kind()) || "measure".equals(s.kind());
    UUID id = UUID.randomUUID();
    try {
      if (waits) {
        jdbc.sql(
                "UPDATE ai_suggestion SET status = 'replaced' WHERE version_id = :v"
                    + " AND kind = :k AND status = 'open' AND CASE WHEN kind = 'answers'"
                    + " THEN evidence_version_id = CAST(:e AS uuid) AND definition_id = :d"
                    + " ELSE requirement_id = :r END")
            .param("v", s.versionId())
            .param("k", s.kind())
            .param("e", s.evidenceVersionId())
            .param("d", s.definitionId())
            .param("r", s.requirementId())
            .update();
      }
      jdbc.sql(
              "INSERT INTO ai_suggestion (id, tenant_id, version_id, run_id, requirement_id, kind,"
                  + " evidence_version_id, definition_id, content, status) VALUES (:id, :t, :v,"
                  + " :run, :r, :k, :e, :d, CAST(:c AS jsonb), :s)")
          .param("id", id)
          .param("t", tenant())
          .param("v", s.versionId())
          .param("run", s.runId())
          .param("r", s.requirementId())
          .param("k", s.kind())
          .param("e", s.evidenceVersionId())
          .param("d", s.definitionId())
          .param("c", s.contentJson())
          .param("s", waits ? "open" : "recorded")
          .update();
    } catch (DataAccessException e) {
      throw refusal(e);
    }
    return id;
  }

  /**
   * What a person sees for a requirement: open suggestions for its current evidence and for a
   * measure, and the latest judgement and second opinion.
   */
  public List<Suggestion> forRequirement(UUID versionId, String requirementId) {
    return jdbc.sql(
            COLUMNS
                + " WHERE s.version_id = :v AND ("
                + " (s.kind = 'answers' AND s.status = 'open'"
                + "   AND EXISTS (SELECT 1 FROM evidence_record e WHERE e.tenant_id = v.tenant_id"
                + "     AND e.id = v.evidence_id AND e.current_version_no = v.version_no)"
                + "   AND EXISTS (SELECT 1 FROM evidence_mapping m WHERE m.tenant_id = s.tenant_id"
                + "     AND m.evidence_version_id = s.evidence_version_id"
                + "     AND m.version_id = s.version_id AND m.requirement_id = :r))"
                + " OR (s.requirement_id = :r AND s.kind = 'measure' AND s.status = 'open')"
                + " OR (s.requirement_id = :r AND s.kind IN ('judgement', 'second_opinion',"
                + "     'evidence_plan', 'test_plan')"
                + "   AND NOT EXISTS (SELECT 1 FROM ai_suggestion l WHERE l.tenant_id = s.tenant_id"
                + "     AND l.version_id = s.version_id AND l.requirement_id = s.requirement_id"
                + "     AND l.kind = s.kind AND l.seq > s.seq))) ORDER BY s.seq DESC LIMIT 200")
        .param("v", versionId)
        .param("r", requirementId)
        .query((rs, n) -> suggestion(rs))
        .list();
  }

  /** Locks a suggestion for the rest of the transaction. */
  public Optional<Suggestion> lock(UUID id) {
    return jdbc.sql(COLUMNS + " WHERE s.id = :id FOR UPDATE OF s")
        .param("id", id)
        .query((rs, n) -> suggestion(rs))
        .optional();
  }

  /** Decides an open suggestion; false when it was not open any more. */
  public boolean decide(UUID id, String status, UUID decidedBy, UUID resultId) {
    try {
      return jdbc.sql(
                  "UPDATE ai_suggestion SET status = :s, decided_by = :u, decided_at = now(),"
                      + " result_id = :r WHERE id = :id AND status = 'open'")
              .param("s", status)
              .param("u", decidedBy)
              .param("r", resultId)
              .param("id", id)
              .update()
          == 1;
    } catch (DataAccessException e) {
      throw refusal(e);
    }
  }

  public void insertCall(NewCall c) {
    try {
      jdbc.sql(
              "INSERT INTO ai_call (id, tenant_id, version_id, run_id, requirement_id, task, model,"
                  + " model_version, prompt_version, prompt_digest, tokens_in, tokens_out,"
                  + " cost_micros, attempts, withheld_units, latency_ms, outcome) VALUES (:id, :t,"
                  + " :v, :run, :r, :task, :m, :mv, :pv, :pd, :in, :out, :c, :a, :w, :l, :o)")
          .param("id", UUID.randomUUID())
          .param("t", tenant())
          .param("v", c.versionId())
          .param("run", c.runId())
          .param("r", c.requirementId())
          .param("task", c.task())
          .param("m", c.model())
          .param("mv", c.modelVersion())
          .param("pv", c.promptVersion())
          .param("pd", c.promptDigest())
          .param("in", c.tokensIn())
          .param("out", c.tokensOut())
          .param("c", c.costMicros())
          .param("a", c.attempts())
          .param("w", c.withheldUnits())
          .param("l", c.latencyMs())
          .param("o", c.outcome())
          .update();
    } catch (DataAccessException e) {
      throw refusal(e);
    }
  }

  /** What the runs of a version used, by run. */
  public Map<UUID, Usage> usage(UUID versionId) {
    Map<UUID, Usage> usage = new HashMap<>();
    jdbc.sql(
            "SELECT r.id, coalesce(c.calls, 0) AS calls, coalesce(c.tin, 0) AS tin,"
                + " coalesce(c.tout, 0) AS tout, coalesce(c.cost, 0) AS cost,"
                + " (SELECT count(*) FROM ai_suggestion s WHERE s.tenant_id = r.tenant_id"
                + "   AND s.run_id = r.id AND s.status = 'open') AS open"
                + " FROM agent_run r LEFT JOIN (SELECT run_id, count(*) AS calls,"
                + "   sum(tokens_in) AS tin, sum(tokens_out) AS tout, sum(cost_micros) AS cost"
                + "   FROM ai_call WHERE version_id = :v GROUP BY run_id) c ON c.run_id = r.id"
                + " WHERE r.version_id = :v")
        .param("v", versionId)
        .query((rs, n) ->
            usage.put(
                rs.getObject("id", UUID.class),
                new Usage(
                    rs.getLong("calls"),
                    rs.getLong("tin"),
                    rs.getLong("tout"),
                    rs.getLong("cost"),
                    rs.getLong("open"))))
        .list();
    return usage;
  }

  private static Suggestion suggestion(java.sql.ResultSet rs) throws java.sql.SQLException {
    return new Suggestion(
        rs.getObject("id", UUID.class),
        rs.getObject("version_id", UUID.class),
        rs.getObject("run_id", UUID.class),
        rs.getObject("initiated_by", UUID.class),
        rs.getString("requirement_id"),
        rs.getString("kind"),
        rs.getObject("evidence_id", UUID.class),
        rs.getObject("evidence_version_id", UUID.class),
        (Integer) rs.getObject("version_no"),
        rs.getString("definition_id"),
        rs.getString("content"),
        rs.getString("status"),
        rs.getBoolean("is_current"),
        rs.getObject("created_at", OffsetDateTime.class));
  }

  private static ApiException refusal(DataAccessException e) {
    String reason = DatabaseRefusals.reason(e).orElseThrow(() -> e);
    return switch (reason) {
      case "version_immutable" ->
          ApiException.conflict("VERSION_IMMUTABLE", "The assessment version is closed");
      default -> ApiException.conflict("SUGGESTION_REFUSED", "The suggestion was refused");
    };
  }

  /** The runs of the bound tenant working now, over all products. */
  public long running() {
    return jdbc.sql("SELECT count(*) FROM agent_run WHERE status = 'running'")
        .query(Long.class)
        .single();
  }

  /**
   * The tenant's cost this month (UTC). A running run counts with {@code perRun}, less what its
   * current segment spent: after a restart the AI service does not know of earlier ones. A run that
   * was cancelled or failed within the last five minutes counts with {@code perCall}: its last call
   * may still be reported.
   */
  public long costThisMonth(long perRun, long perCall) {
    return jdbc.sql(
            "SELECT (SELECT coalesce(sum(c.cost_micros), 0) FROM ai_call c"
                + "   WHERE c.created_at >= date_trunc('month', now(), 'UTC'))"
                + " + (SELECT coalesce(sum(greatest(0, :m - (SELECT coalesce(sum(c.cost_micros), 0)"
                + "   FROM ai_call c WHERE c.tenant_id = r.tenant_id AND c.run_id = r.id"
                + "     AND c.created_at >= r.segment_started_at))), 0)"
                + "   FROM agent_run r WHERE r.status = 'running')"
                + " + (SELECT :c * count(*) FROM agent_run r WHERE r.status IN ('cancelled', 'failed')"
                + "   AND r.ended_at > now() - interval '5 minutes')")
        .param("m", perRun)
        .param("c", perCall)
        .query(Long.class)
        .single();
  }

  private static UUID tenant() {
    return TenantContextHolder.require().tenantId();
  }
}
