package com.psc.core.agentrun.internal.persistence;

import com.psc.core.shared.persistence.DatabaseRefusals;
import com.psc.core.shared.persistence.TenantJdbc;
import com.psc.core.shared.security.TenantContextHolder;
import com.psc.core.shared.web.ApiException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Component;

/** Agent runs, tool calls and verification results (V13), in the bound tenant under RLS. */
@Component
public class AgentRunStore {

  /** A run row. */
  public record Run(
      UUID id,
      UUID assessmentId,
      UUID versionId,
      UUID productId,
      UUID threadId,
      String graph,
      String graphVersion,
      String scopeTableVersion,
      String subjectRequirementId,
      UUID initiatedBy,
      UUID membershipId,
      String status,
      int toolCalls,
      int segmentNo,
      OffsetDateTime segmentStartedAt,
      OffsetDateTime segmentEndsAt,
      OffsetDateTime createdAt,
      OffsetDateTime endedAt,
      long rowVersion,
      List<String> unreviewedRequirements,
      String endReason,
      int segmentsLost) {

    /** {@code unreviewedRequirements} is null while the current segment has not reported (V14). */
    public Run {
      unreviewedRequirements =
          unreviewedRequirements == null ? null : List.copyOf(unreviewedRequirements);
    }

    public boolean active() {
      return "running".equals(status) || "interrupted".equals(status);
    }
  }

  /** A new run. */
  public record NewRun(
      UUID id,
      UUID assessmentId,
      UUID versionId,
      UUID productId,
      UUID threadId,
      String graph,
      String graphVersion,
      String scopeTableVersion,
      String subjectRequirementId,
      UUID initiatedBy,
      UUID membershipId) {}

  /** A tool-call record (no request or response content except stored verdict ids). */
  public record NewCall(
      UUID runId,
      int segmentNo,
      String tool,
      UUID idempotencyKey,
      String requestSha256,
      boolean success,
      int httpStatus,
      String errorCode,
      String subjectRef,
      String responseJson,
      int responseBytes,
      String tokenJti) {}

  /** The stored result of an earlier successful call with the same key, and its segment. */
  public record Stored(String requestSha256, String responseJson, int segmentNo) {}

  private static final String COLUMNS =
      "SELECT id, assessment_id, version_id, product_id, thread_id, graph, graph_version,"
          + " scope_table_version, subject_requirement_id, initiated_by, membership_id, status,"
          + " tool_calls, segment_no, segment_started_at, segment_ends_at, created_at, ended_at,"
          + " row_version, unreviewed_requirements, end_reason, segments_lost FROM agent_run";

  private final TenantJdbc jdbc;

  AgentRunStore(TenantJdbc jdbc) {
    this.jdbc = jdbc;
  }

  public void insert(NewRun run) {
    try {
      jdbc.sql(
              "INSERT INTO agent_run (id, tenant_id, assessment_id, version_id, product_id,"
                  + " thread_id, graph, graph_version, scope_table_version,"
                  + " subject_requirement_id, initiated_by, membership_id, status,"
                  + " segment_started_at, segment_ends_at) VALUES (:id, :t, :a, :v, :p, :th, :g,"
                  + " :gv, :sv, :sr, :u, :m, 'running', now(), now() + interval '30 minutes')")
          .param("id", run.id())
          .param("t", tenant())
          .param("a", run.assessmentId())
          .param("v", run.versionId())
          .param("p", run.productId())
          .param("th", run.threadId())
          .param("g", run.graph())
          .param("gv", run.graphVersion())
          .param("sv", run.scopeTableVersion())
          .param("sr", run.subjectRequirementId())
          .param("u", run.initiatedBy())
          .param("m", run.membershipId())
          .update();
    } catch (DuplicateKeyException e) {
      throw ApiException.conflict(
          "RUN_ALREADY_ACTIVE", "A run of this graph is already active on the assessment");
    } catch (DataAccessException e) {
      throw refusal(e);
    }
  }

  public Optional<Run> byId(UUID runId) {
    return jdbc.sql(COLUMNS + " WHERE id = :id")
        .param("id", runId)
        .query((rs, n) -> run(rs))
        .optional();
  }

  /** The latest runs of a version, newest first. */
  public List<Run> latest(UUID versionId, int limit) {
    return jdbc.sql(COLUMNS + " WHERE version_id = :v ORDER BY created_at DESC, id LIMIT :n")
        .param("v", versionId)
        .param("n", limit)
        .query((rs, n) -> run(rs))
        .list();
  }

  /** The running and interrupted runs of one graph, oldest first. */
  public List<Run> active(UUID versionId, String graph) {
    return jdbc.sql(
            COLUMNS
                + " WHERE version_id = :v AND graph = :g AND status IN ('running', 'interrupted')"
                + " ORDER BY created_at, id")
        .param("v", versionId)
        .param("g", graph)
        .query((rs, n) -> run(rs))
        .list();
  }

  /**
   * A run that ended without a word about its requirements.
   *
   * @param why {@code spending_limit} or {@code model_unavailable}
   * @param said the AI service said so; otherwise it never took the run up
   */
  public record Ended(String why, boolean said, Duration ago) {}

  /**
   * The latest runs of this kind as far as they all ended so, newest first, since Core leads the
   * version. Empty when the latest did its work or is going on.
   */
  public List<Ended> failedInARow(UUID versionId, String graph) {
    return jdbc
        .sql(
            "SELECT r.status, r.stopped_by, r.tool_calls,"
                + " coalesce(extract(epoch FROM now() - r.ended_at), 0)::bigint AS ago"
                + " FROM agent_run r LEFT JOIN assessment_lead l ON l.tenant_id = r.tenant_id"
                + " AND l.version_id = r.version_id WHERE r.version_id = :v AND r.graph = :g"
                + " AND r.created_at > coalesce(l.since, '-infinity')"
                + " ORDER BY r.created_at DESC, r.id LIMIT 50")
        .param("v", versionId)
        .param("g", graph)
        .query((rs, n) -> {
          String said = rs.getString("stopped_by");
          boolean early =
              "failed".equals(rs.getString("status"))
                  && (said != null || rs.getInt("tool_calls") == 0);
          return Optional.of(
                  new Ended(
                      said == null ? "model_unavailable" : said,
                      said != null,
                      Duration.ofSeconds(rs.getLong("ago"))))
              .filter(e -> early);
        })
        .list()
        .stream()
        .takeWhile(Optional::isPresent)
        .flatMap(Optional::stream)
        .toList();
  }

  /** Whether Core leads the run's assessment for the person who started it. */
  public boolean led(Run run) {
    return jdbc.sql(
            "SELECT EXISTS (SELECT 1 FROM assessment_lead l WHERE l.version_id = :v AND l.led"
                + " AND l.user_id = :u)")
        .param("v", run.versionId())
        .param("u", run.initiatedBy())
        .query(Boolean.class)
        .single();
  }

  public Optional<Run> byThread(UUID threadId) {
    return jdbc.sql(COLUMNS + " WHERE thread_id = :th")
        .param("th", threadId)
        .query((rs, n) -> run(rs))
        .optional();
  }

  /** Locks the run row for the rest of the transaction. */
  public Optional<Run> lock(UUID runId) {
    return jdbc.sql(COLUMNS + " WHERE id = :id FOR UPDATE")
        .param("id", runId)
        .query((rs, n) -> run(rs))
        .optional();
  }

  /**
   * A run the expiry ended, with what it is owed: identifiers only. {@code kind} is {@code cancel}
   * (the run failed) or {@code stop} (a lost, acknowledged segment: the run is resumable, V20); a
   * stop names its segment.
   */
  public record Expired(UUID runId, UUID threadId, String kind, Integer segment, UUID generation) {

    /** The owed row as just queued by the expiry (claim 1). */
    public OwedCancel owed() {
      return new OwedCancel(runId, threadId, 1, kind, segment, generation);
    }
  }

  /**
   * Ends running runs past their segment deadline in every tenant, audited in each run's tenant
   * (V15/V20 definer function, bounded, {@code SKIP LOCKED}): failed, or with {@code resumable}
   * interrupted as lost when the AI service acknowledged the segment (ADR-0003 amendment 2).
   */
  public List<Expired> expireDue(int batch, boolean resumable) {
    return jdbc.sql(
            "SELECT run_id, thread_id, kind, segment_no, generation"
                + " FROM expire_agent_runs(:b, :r)")
        .param("b", batch)
        .param("r", resumable)
        .query((rs, n) -> expired(rs))
        .list();
  }

  /** Fails lost runs nobody resumed within 7 days, or whose version closed (V20). */
  public List<Expired> endLost(int batch) {
    return jdbc.sql(
            "SELECT run_id, thread_id, kind, segment_no, generation FROM end_lost_agent_runs(:b)")
        .param("b", batch)
        .query((rs, n) -> expired(rs))
        .list();
  }

  private static Expired expired(ResultSet rs) throws SQLException {
    return new Expired(
        rs.getObject("run_id", UUID.class),
        rs.getObject("thread_id", UUID.class),
        rs.getString("kind"),
        (Integer) rs.getObject("segment_no"),
        rs.getObject("generation", UUID.class));
  }

  /**
   * A cancel or stop owed to the AI service (V16, V20): identifiers only, and the claim number and
   * generation that fence the settle.
   */
  public record OwedCancel(
      UUID runId, UUID threadId, int claim, String kind, Integer segment, UUID generation) {

    public boolean stop() {
      return "stop".equals(kind);
    }
  }

  /**
   * Claims, in every tenant, due cancels still owed for expired runs (V16 definer function,
   * bounded, {@code SKIP LOCKED}, each leased with a backoff); gives up, audited in the run's
   * tenant, on those past their attempt or age limit. Returns identifiers only, oldest first.
   */
  public List<OwedCancel> claimCancels(int batch) {
    return jdbc.sql(
            "SELECT run_id, thread_id, claim, kind, segment_no, generation"
                + " FROM claim_agent_run_cancels(:b)")
        .param("b", batch)
        .query((rs, n) ->
            new OwedCancel(
                rs.getObject("run_id", UUID.class),
                rs.getObject("thread_id", UUID.class),
                rs.getInt("claim"),
                rs.getString("kind"),
                (Integer) rs.getObject("segment_no"),
                rs.getObject("generation", UUID.class)))
        .list();
  }

  /**
   * Clears the cancels the AI service confirmed and returns, uncounted, those claimed but not sent
   * (V16 definer function); a cancel re-claimed by another sweep since is left alone.
   */
  public void settleCancels(Collection<OwedCancel> confirmed, Collection<OwedCancel> unsent) {
    settleCancels(confirmed, unsent, List.of());
  }

  /**
   * As {@link #settleCancels(Collection, Collection)}, plus the stops the AI service answered 409
   * STOPPING (the old worker is still running): not counted, due again in 2 minutes (V20).
   */
  public void settleCancels(
      Collection<OwedCancel> confirmed,
      Collection<OwedCancel> unsent,
      Collection<OwedCancel> stopping) {
    jdbc.sql(
            "SELECT settle_agent_run_cancels(CAST(:c AS uuid[]), CAST(:cc AS integer[]),"
                + " CAST(:cg AS uuid[]), CAST(:u AS uuid[]), CAST(:uc AS integer[]),"
                + " CAST(:ug AS uuid[]), CAST(:s AS uuid[]), CAST(:sc AS integer[]),"
                + " CAST(:sg AS uuid[]))")
        .param("c", ids(confirmed))
        .param("cc", claims(confirmed))
        .param("cg", generations(confirmed))
        .param("u", ids(unsent))
        .param("uc", claims(unsent))
        .param("ug", generations(unsent))
        .param("s", ids(stopping))
        .param("sc", claims(stopping))
        .param("sg", generations(stopping))
        .query((rs, n) -> 1)
        .list();
  }

  private static UUID[] ids(Collection<OwedCancel> owed) {
    return owed.stream().map(OwedCancel::runId).toArray(UUID[]::new);
  }

  private static Integer[] claims(Collection<OwedCancel> owed) {
    return owed.stream().map(OwedCancel::claim).toArray(Integer[]::new);
  }

  private static UUID[] generations(Collection<OwedCancel> owed) {
    return owed.stream().map(OwedCancel::generation).toArray(UUID[]::new);
  }

  /**
   * Records, in the bound tenant, that the AI service is owed a cancel for a run that ended failed
   * or cancelled in this transaction (V20 {@code queue_agent_run_cancel}: upgrades a pending stop,
   * returns an existing cancel, or inserts one, born claimed once and leased, so the expiry sweep
   * retries it if it is not confirmed). Returns the row the dispatch settles once confirmed.
   */
  public OwedCancel queueCancel(UUID runId, UUID threadId) {
    return jdbc.sql("SELECT claim, generation FROM queue_agent_run_cancel(:r, :t)")
        .param("r", runId)
        .param("t", threadId)
        .query((rs, n) ->
            new OwedCancel(
                runId,
                threadId,
                rs.getInt("claim"),
                "cancel",
                null,
                rs.getObject("generation", UUID.class)))
        .single();
  }

  /** Whether a stop (or any owed row) is still pending for the run (V20; STOP_PENDING). */
  public boolean stopPending(UUID runId) {
    return Boolean.TRUE.equals(
        jdbc.sql("SELECT check_agent_run_stop(:r)")
            .param("r", runId)
            .query(Boolean.class)
            .single());
  }

  /**
   * Records that the AI service answered 202 to the start or resume of the run's current segment
   * (V20: once per segment, only while running); false when the run left that segment.
   */
  public boolean acknowledge(UUID runId, int segment) {
    return jdbc.sql(
                "UPDATE agent_run SET segment_acknowledged_at = now() WHERE id = :id"
                    + " AND status = 'running' AND segment_no = :s"
                    + " AND segment_acknowledged_at IS NULL")
            .param("id", runId)
            .param("s", segment)
            .update()
        == 1;
  }

  /**
   * A resume met a process still running an earlier segment: back to interrupted as lost, without
   * counting a loss (V20); false when the run left that segment.
   */
  public boolean returnToLost(UUID runId, int segment) {
    return Boolean.TRUE.equals(
        jdbc.sql("SELECT return_agent_run_to_lost(:r, :s)")
            .param("r", runId)
            .param("s", segment)
            .query(Boolean.class)
            .single());
  }

  /** Moves a run to {@code to} from one of {@code from}; false when it was not in one of them. */
  public boolean setStatus(UUID runId, Set<String> from, String to) {
    boolean ends = !"running".equals(to) && !"interrupted".equals(to);
    return jdbc.sql(
                "UPDATE agent_run SET status = :to, row_version = row_version + 1,"
                    + " ended_at = CASE WHEN :ends THEN now() ELSE ended_at END"
                    + " WHERE id = :id AND status IN (:from)")
            .param("to", to)
            .param("ends", ends)
            .param("id", runId)
            .param("from", List.copyOf(from))
            .update()
        == 1;
  }

  /**
   * Ends a running segment as {@code to} and records the requirements it left without human review,
   * in one update (V14: the list changes only when a segment ends); false when the run was not
   * running.
   *
   * @param stoppedBy see {@link #failedInARow}; null for every other end
   */
  public boolean endSegment(UUID runId, String to, List<String> unreviewed, String stoppedBy) {
    boolean ends = !"interrupted".equals(to);
    try {
      return jdbc.sql(
                  "UPDATE agent_run SET status = :to, row_version = row_version + 1,"
                      + " ended_at = CASE WHEN :ends THEN now() ELSE ended_at END,"
                      + " stopped_by = :by,"
                      + " unreviewed_requirements = CAST(:unreviewed AS text[])"
                      + " WHERE id = :id AND status = 'running'")
              .param("to", to)
              .param("ends", ends)
              .param("by", stoppedBy, java.sql.Types.VARCHAR)
              .param("id", runId)
              .param(
                  "unreviewed",
                  "{"
                      + String.join(",", unreviewed.stream().map(AgentRunStore::quoted).toList())
                      + "}")
              .update()
          == 1;
    } catch (DataAccessException e) {
      // A V14 trigger or CHECK refusal is a conflict, not an outage (security review L7).
      throw refusal(e);
    }
  }

  /** A text-array literal element (identifiers only; quoted and escaped all the same). */
  private static String quoted(String value) {
    return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
  }

  /** Resumes an interrupted run with a new 30-minute segment (database time). */
  public boolean resume(UUID runId) {
    try {
      return resumeRow(runId);
    } catch (DataAccessException e) {
      // V20: the database refuses a resume while the previous segment is still owed a stop.
      if (DatabaseRefusals.reason(e).filter("agent_run_stop_pending"::equals).isPresent()) {
        throw ApiException.conflict(
            "STOP_PENDING", "The run's previous segment is still being stopped; try again later");
      }
      throw e;
    }
  }

  private boolean resumeRow(UUID runId) {
    return jdbc.sql(
                "UPDATE agent_run SET status = 'running', row_version = row_version + 1,"
                    + " unreviewed_requirements = NULL,"
                    + " segment_no = segment_no + 1, segment_started_at = statement_timestamp(),"
                    + " segment_ends_at = statement_timestamp() + interval '30 minutes'"
                    + " WHERE id = :id AND status = 'interrupted'")
            .param("id", runId)
            .update()
        == 1;
  }

  /** Counts one call against the run's cap; false when the cap is reached. */
  public boolean reserveCall(UUID runId, int cap) {
    return jdbc.sql(
                "UPDATE agent_run SET tool_calls = tool_calls + 1"
                    + " WHERE id = :id AND tool_calls < :cap")
            .param("id", runId)
            .param("cap", cap)
            .update()
        == 1;
  }

  /** Counts a report of a model call, a repeated one too; false when the run sent too many. */
  public boolean reserveReport(UUID runId, int cap) {
    return jdbc.sql(
                "UPDATE agent_run SET call_reports = call_reports + 1"
                    + " WHERE id = :id AND call_reports < :cap")
            .param("id", runId)
            .param("cap", cap)
            .update()
        == 1;
  }

  /** Successful calls of a tool in a run (per-tool limits). */
  public long successfulCalls(UUID runId, String tool) {
    return jdbc.sql(
            "SELECT count(*) FROM agent_tool_call WHERE run_id = :r AND tool = :t"
                + " AND outcome = 'success'")
        .param("r", runId)
        .param("t", tool)
        .query(Long.class)
        .single();
  }

  /** Response bytes returned in a run segment (2 MB cap). */
  public long segmentBytes(UUID runId, int segmentNo) {
    return jdbc.sql(
            "SELECT coalesce(sum(response_bytes), 0) FROM agent_tool_call"
                + " WHERE run_id = :r AND segment_no = :s")
        .param("r", runId)
        .param("s", segmentNo)
        .query(Long.class)
        .single();
  }

  public Optional<Stored> stored(UUID runId, String tool, UUID key) {
    return jdbc.sql(
            "SELECT request_sha256, response_body::text, segment_no FROM agent_tool_call"
                + " WHERE run_id = :r AND tool = :t AND idempotency_key = :k"
                + " AND outcome = 'success'")
        .param("r", runId)
        .param("t", tool)
        .param("k", key)
        .query((rs, n) -> new Stored(rs.getString(1), rs.getString(2), rs.getInt(3)))
        .optional();
  }

  public void recordCall(NewCall call) {
    jdbc.sql(
            "INSERT INTO agent_tool_call (id, tenant_id, run_id, segment_no, tool,"
                + " idempotency_key, request_sha256, outcome, http_status, error_code,"
                + " subject_ref, response_body, response_bytes, token_jti) VALUES (:id, :t, :r,"
                + " :s, :tool, :k, :h, :o, :st, :e, :subj, CAST(:b AS jsonb), :bytes, :jti)")
        .param("id", UUID.randomUUID())
        .param("t", tenant())
        .param("r", call.runId())
        .param("s", call.segmentNo())
        .param("tool", call.tool())
        .param("k", call.idempotencyKey())
        .param("h", call.requestSha256())
        .param("o", call.success() ? "success" : "rejected")
        .param("st", call.httpStatus())
        .param("e", call.errorCode())
        .param("subj", call.subjectRef())
        .param("b", call.responseJson())
        .param("bytes", call.responseBytes())
        .param("jti", call.tokenJti())
        .update();
  }

  public void insertVerification(
      UUID id,
      UUID versionId,
      String requirementId,
      UUID runId,
      String outcome,
      String reasons,
      UUID proposedBy,
      UUID reviewId) {
    try {
      jdbc.sql(
              "INSERT INTO verification_result (id, tenant_id, version_id, requirement_id,"
                  + " run_id, outcome, reasons, proposed_by, review_id) VALUES (:id, :t, :v, :r,"
                  + " :run, :o, :why, :u, :rev)")
          .param("id", id)
          .param("t", tenant())
          .param("v", versionId)
          .param("r", requirementId)
          .param("run", runId)
          .param("o", outcome)
          .param("why", reasons)
          .param("u", proposedBy)
          .param("rev", reviewId)
          .update();
    } catch (DuplicateKeyException e) {
      throw ApiException.conflict(
          "VERIFICATION_RECORDED", "The run has already recorded its verification result");
    } catch (DataAccessException e) {
      throw refusal(e);
    }
  }

  /** The latest second opinion, unless evidence or answers came after it. */
  public Optional<String> opinion(UUID versionId, String requirementId) {
    return opinion(versionId, requirementId, OffsetDateTime.parse("1970-01-01T00:00:00Z"));
  }

  /** The same, if it was given after this moment. */
  public Optional<String> opinion(UUID versionId, String requirementId, OffsetDateTime after) {
    return jdbc.sql(
            "SELECT o.outcome FROM verification_result o WHERE o.version_id = :v"
                + " AND o.requirement_id = :q AND o.created_at > :after"
                + " AND NOT EXISTS (SELECT 1 FROM evidence_mapping m JOIN evidence_version e"
                + "   ON e.tenant_id = m.tenant_id AND e.id = m.evidence_version_id"
                + "   WHERE m.tenant_id = o.tenant_id AND m.version_id = o.version_id"
                + "   AND m.requirement_id = o.requirement_id AND greatest(e.created_at, m.created_at) > o.created_at)"
                + " AND NOT EXISTS (SELECT 1 FROM evidence_reading g WHERE g.tenant_id ="
                + "   o.tenant_id AND g.version_id = o.version_id"
                + "   AND o.requirement_id = ANY (g.requirement_ids)"
                + "   AND g.created_at > o.created_at)"
                + " ORDER BY o.created_at DESC, o.id LIMIT 1")
        .param("v", versionId)
        .param("q", requirementId)
        .param("after", after)
        .query(String.class)
        .optional();
  }

  /**
   * Initiators of runs that made successful proposals about the requirement on the version, and of
   * verification runs bound to it (G15: they may not accept its conclusion).
   */
  public Set<UUID> initiators(UUID versionId, String requirementId) {
    return Set.copyOf(
        jdbc.sql(
                "SELECT DISTINCT r.initiated_by FROM agent_run r WHERE r.version_id = :v AND ("
                    + " r.subject_requirement_id = :q OR EXISTS (SELECT 1 FROM agent_tool_call c"
                    + " WHERE c.tenant_id = r.tenant_id AND c.run_id = r.id"
                    + " AND c.outcome = 'success' AND c.subject_ref = :q"
                    + " AND c.tool IN ('propose_applicability', 'save_draft_finding',"
                    + " 'propose_verification_result', 'request_human_review')))")
            .param("v", versionId)
            .param("q", requirementId)
            .query(UUID.class)
            .list());
  }

  private static ApiException refusal(DataAccessException e) {
    String reason = DatabaseRefusals.reason(e).orElseThrow(() -> e);
    return switch (reason) {
      case "version_immutable" ->
          ApiException.conflict("VERSION_IMMUTABLE", "The assessment version is closed");
      default -> ApiException.conflict("RUN_REFUSED", "The run change was refused");
    };
  }

  private static UUID tenant() {
    return TenantContextHolder.require().tenantId();
  }

  private static Run run(ResultSet rs) throws SQLException {
    return new Run(
        rs.getObject("id", UUID.class),
        rs.getObject("assessment_id", UUID.class),
        rs.getObject("version_id", UUID.class),
        rs.getObject("product_id", UUID.class),
        rs.getObject("thread_id", UUID.class),
        rs.getString("graph"),
        rs.getString("graph_version"),
        rs.getString("scope_table_version"),
        rs.getString("subject_requirement_id"),
        rs.getObject("initiated_by", UUID.class),
        rs.getObject("membership_id", UUID.class),
        rs.getString("status"),
        rs.getInt("tool_calls"),
        rs.getInt("segment_no"),
        rs.getObject("segment_started_at", OffsetDateTime.class),
        rs.getObject("segment_ends_at", OffsetDateTime.class),
        rs.getObject("created_at", OffsetDateTime.class),
        rs.getObject("ended_at", OffsetDateTime.class),
        rs.getLong("row_version"),
        unreviewed(rs.getArray("unreviewed_requirements")),
        rs.getString("end_reason"),
        rs.getInt("segments_lost"));
  }

  private static List<String> unreviewed(java.sql.Array array) throws SQLException {
    if (array == null) {
      return null;
    }
    return List.of((String[]) array.getArray());
  }
}
