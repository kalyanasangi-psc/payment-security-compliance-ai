package com.psc.core.connections.internal.persistence;

import com.psc.core.shared.persistence.DatabaseRefusals;
import com.psc.core.shared.persistence.TenantJdbc;
import com.psc.core.shared.security.TenantContextHolder;
import com.psc.core.shared.web.ApiException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** Connections, plans and jobs (V35), all in the bound tenant except the three queue functions. */
@Component
public class ConnectionStore {

  /** A connection, never with its secret. */
  public record Connection(
      UUID id,
      UUID productId,
      UUID environmentId,
      String name,
      String provider,
      String baseUrl,
      String resource,
      boolean practice,
      String status,
      boolean paused,
      String lastError,
      OffsetDateTime verifiedAt,
      UUID createdBy,
      OffsetDateTime createdAt) {}

  /** What is collected for an assessment. */
  public record Plan(
      UUID id,
      UUID connectionId,
      UUID assessmentId,
      String capability,
      List<String> requirementIds,
      String schedule,
      OffsetDateTime nextDueAt,
      UUID evidenceId,
      OffsetDateTime lastSuccessAt,
      boolean active) {

    public Plan {
      requirementIds = List.copyOf(requirementIds);
    }
  }

  /** A run; {@code planId} is null for the check of a connection. */
  public record Job(
      UUID id,
      UUID connectionId,
      UUID planId,
      String capability,
      UUID requestedBy,
      boolean scheduled,
      String status,
      String trustLevel,
      String collectorVersion,
      String resultSha256,
      Integer notRead,
      boolean unchanged,
      String error,
      OffsetDateTime createdAt,
      OffsetDateTime finishedAt) {}

  /** A job handed to the collector. */
  public record Claim(UUID jobId, UUID lease) {}

  private static final String CONNECTION =
      "SELECT id, product_id, environment_id, name, provider, base_url, resource, practice, status,"
          + " paused, last_error, verified_at, created_by, created_at FROM connection";

  private static final String PLAN =
      "SELECT p.id, p.connection_id, p.assessment_id, p.capability, p.requirement_ids, p.schedule,"
          + " p.next_due_at, p.evidence_id, p.active, (SELECT max(j.finished_at)"
          + "   FROM evidence_collection_job j WHERE j.tenant_id = p.tenant_id AND j.plan_id = p.id"
          + "   AND j.status = 'succeeded') AS last_success_at FROM evidence_collection_plan p";

  private static final String JOB =
      "SELECT j.id, j.connection_id, j.plan_id, p.capability, j.requested_by, j.scheduled,"
          + " j.status, j.trust_level, j.collector_version, j.result_sha256, j.not_read,"
          + " j.unchanged, j.error, j.created_at, j.finished_at FROM evidence_collection_job j"
          + " LEFT JOIN evidence_collection_plan p ON p.tenant_id = j.tenant_id"
          + "   AND p.id = j.plan_id";

  private final TenantJdbc jdbc;

  ConnectionStore(TenantJdbc jdbc) {
    this.jdbc = jdbc;
  }

  private static UUID tenant() {
    return TenantContextHolder.require().tenantId();
  }

  // ---------- Connections ----------

  public void insert(Connection c, byte[] secret) {
    guarded(() ->
        jdbc.sql(
                "INSERT INTO connection (id, tenant_id, product_id, environment_id, name, provider,"
                    + " base_url, resource, practice, secret, created_by) VALUES (:id, :t, :p, :e,"
                    + " :n, :pr, :b, :r, :x, :s, :by)")
            .param("id", c.id())
            .param("t", tenant())
            .param("p", c.productId())
            .param("e", c.environmentId())
            .param("n", c.name())
            .param("pr", c.provider())
            .param("b", c.baseUrl())
            .param("r", c.resource())
            .param("x", c.practice())
            .param("s", secret)
            .param("by", c.createdBy())
            .update());
  }

  /** Connections that are not deleted, by name; the caller applies the product scope. */
  public List<Connection> connections() {
    return jdbc.sql(CONNECTION + " WHERE status <> 'revoked' ORDER BY name, id")
        .query((rs, n) -> connection(rs))
        .list();
  }

  public Optional<Connection> connection(UUID id) {
    return jdbc.sql(CONNECTION + " WHERE id = :id")
        .param("id", id)
        .query((rs, n) -> connection(rs))
        .optional();
  }

  /** The encrypted secret; empty once the connection is deleted. */
  public Optional<byte[]> secret(UUID id) {
    return jdbc.sql("SELECT secret FROM connection WHERE id = :id AND secret IS NOT NULL")
        .param("id", id)
        .query(byte[].class)
        .optional();
  }

  /** Removes the secret, ends what waits and stops the plans; the evidence stays. */
  public void revoke(UUID id) {
    jdbc.sql(
            "UPDATE evidence_collection_job SET status = 'failed', error = 'connection_revoked',"
                + " finished_at = now() WHERE connection_id = :id"
                + " AND status IN ('queued', 'claimed')")
        .param("id", id)
        .update();
    jdbc.sql(
            "UPDATE connection SET status = 'revoked', secret = NULL,"
                + " row_version = row_version + 1 WHERE id = :id AND status <> 'revoked'")
        .param("id", id)
        .update();
    jdbc.sql(
            "UPDATE evidence_collection_plan SET active = false, next_due_at = NULL,"
                + " row_version = row_version + 1 WHERE connection_id = :id AND active")
        .param("id", id)
        .update();
  }

  /** Going on forgets the failures so far. */
  public void setPaused(UUID id, boolean paused) {
    jdbc.sql(
            "UPDATE connection SET paused = :p, failures = CASE WHEN :p THEN failures ELSE 0 END,"
                + " row_version = row_version + 1 WHERE id = :id AND status <> 'revoked'")
        .param("id", id)
        .param("p", paused)
        .update();
  }

  // ---------- Plans ----------

  public List<Plan> plans(UUID connectionId) {
    return jdbc.sql(PLAN + " WHERE p.connection_id = :c AND p.active ORDER BY p.created_at, p.id")
        .param("c", connectionId)
        .query((rs, n) -> plan(rs))
        .list();
  }

  public Optional<Plan> plan(UUID planId) {
    return jdbc.sql(PLAN + " WHERE p.id = :id")
        .param("id", planId)
        .query((rs, n) -> plan(rs))
        .optional();
  }

  /** Creates or changes the one plan for this capability and assessment; returns its id. */
  public UUID savePlan(
      UUID connectionId,
      UUID assessmentId,
      String capability,
      List<String> requirementIds,
      String schedule,
      UUID by) {
    return guarded(() ->
        jdbc.sql(
                "INSERT INTO evidence_collection_plan AS p (id, tenant_id, connection_id,"
                    + " assessment_id, capability, requirement_ids, schedule, next_due_at,"
                    + " created_by) VALUES (gen_random_uuid(), :t, :c, :a, :k, CAST(:r AS text[]),"
                    + " :s, CASE :s WHEN 'daily' THEN now() + interval '1 day' WHEN 'weekly'"
                    + " THEN now() + interval '7 days' END, :by)"
                    + " ON CONFLICT (tenant_id, connection_id, assessment_id, capability)"
                    + " WHERE active DO UPDATE SET requirement_ids = excluded.requirement_ids,"
                    + " schedule = excluded.schedule, next_due_at = excluded.next_due_at,"
                    + " created_by = excluded.created_by, row_version = p.row_version + 1"
                    + " RETURNING id")
            .param("t", tenant())
            .param("c", connectionId)
            .param("a", assessmentId)
            .param("k", capability)
            .param("r", requirementIds.toArray(String[]::new))
            .param("s", schedule)
            .param("by", by)
            .query(UUID.class)
            .single());
  }

  public void endPlan(UUID planId) {
    jdbc.sql(
            "UPDATE evidence_collection_plan SET active = false, next_due_at = NULL,"
                + " row_version = row_version + 1 WHERE id = :id AND active")
        .param("id", planId)
        .update();
  }

  // ---------- Jobs ----------

  /** Empty when the connection already has a job that is not finished. */
  public Optional<UUID> queue(UUID connectionId, UUID planId, UUID by) {
    UUID id = UUID.randomUUID();
    int inserted =
        guarded(() ->
            jdbc.sql(
                    "INSERT INTO evidence_collection_job (id, tenant_id, connection_id, plan_id,"
                        + " requested_by) VALUES (:id, :t, :c, :p, :by) ON CONFLICT DO NOTHING")
                .param("id", id)
                .param("t", tenant())
                .param("c", connectionId)
                .param("p", planId, Types.OTHER)
                .param("by", by)
                .update());
    return inserted == 1 ? Optional.of(id) : Optional.empty();
  }

  public int startedLastHour(UUID connectionId) {
    return jdbc.sql(
            "SELECT count(*) FROM evidence_collection_job WHERE connection_id = :c"
                + " AND created_at > now() - interval '1 hour'")
        .param("c", connectionId)
        .query(Integer.class)
        .single();
  }

  /** The latest jobs of a connection, newest first, after the given one (null = the first). */
  public List<Job> jobs(UUID connectionId, OffsetDateTime beforeTime, UUID beforeId, int limit) {
    return jdbc.sql(
            JOB
                + " WHERE j.connection_id = :c AND (CAST(:bt AS timestamptz) IS NULL"
                + "   OR (j.created_at, j.id) < (CAST(:bt AS timestamptz), CAST(:bi AS uuid)))"
                + " ORDER BY j.created_at DESC, j.id DESC LIMIT :n")
        .param("c", connectionId)
        .param("bt", beforeTime, Types.TIMESTAMP_WITH_TIMEZONE)
        .param("bi", beforeId, Types.OTHER)
        .param("n", limit)
        .query((rs, n) -> job(rs))
        .list();
  }

  public Optional<Job> job(UUID jobId) {
    return jdbc.sql(JOB + " WHERE j.id = :id")
        .param("id", jobId)
        .query((rs, n) -> job(rs))
        .optional();
  }

  public Optional<Job> lockJob(UUID jobId) {
    return jdbc.sql(JOB + " WHERE j.id = :id FOR UPDATE OF j")
        .param("id", jobId)
        .query((rs, n) -> job(rs))
        .optional();
  }

  public void checking(
      UUID jobId, String trustLevel, String collectorVersion, String sha256, int notRead) {
    guarded(() ->
        jdbc.sql(
                "UPDATE evidence_collection_job SET status = 'checking', trust_level = :t,"
                    + " collector_version = :v, result_sha256 = :h, not_read = :n WHERE id = :id")
            .param("id", jobId)
            .param("t", trustLevel)
            .param("v", collectorVersion)
            .param("h", sha256)
            .param("n", notRead)
            .update());
  }

  /** Ends a check, or a scheduled run ({@code unchanged}) that found the same as before. */
  public void succeed(
      UUID jobId, String collectorVersion, String sha256, Integer notRead, boolean unchanged) {
    guarded(() ->
        jdbc.sql(
                "UPDATE evidence_collection_job SET status = 'succeeded', collector_version = :v,"
                    + " result_sha256 = :h, not_read = :n, unchanged = :u, finished_at = now()"
                    + " WHERE id = :id")
            .param("id", jobId)
            .param("v", collectorVersion)
            .param("h", sha256, Types.VARCHAR)
            .param("n", notRead, Types.INTEGER)
            .param("u", unchanged)
            .update());
  }

  public void fail(UUID jobId, String error) {
    guarded(() ->
        jdbc.sql(
                "UPDATE evidence_collection_job SET status = 'failed', error = :e,"
                    + " finished_at = now() WHERE id = :id")
            .param("id", jobId)
            .param("e", error)
            .update());
  }

  // ---------- The queue, across tenants (V35 definer functions) ----------

  @Transactional
  public Optional<Claim> claim() {
    return jdbc.sql("SELECT job_id, job_lease FROM claim_collection_job()")
        .query((rs, n) ->
            new Claim(rs.getObject("job_id", UUID.class), rs.getObject("job_lease", UUID.class)))
        .optional();
  }

  @Transactional
  public int queueDue(int batch) {
    return jdbc.sql("SELECT queue_due_collections(:b)")
        .param("b", batch)
        .query(Integer.class)
        .single();
  }

  @Transactional
  public int expire(int batch) {
    return jdbc.sql("SELECT expire_collection_jobs(:b)")
        .param("b", batch)
        .query(Integer.class)
        .single();
  }

  /** Of these connections, the paused ones that are not deleted. */
  public Set<UUID> paused(Set<UUID> ids) {
    return Set.copyOf(
        jdbc.sql(
                "SELECT id FROM connection WHERE id = ANY(CAST(:ids AS uuid[])) AND paused"
                    + " AND status <> 'revoked'")
            .param("ids", ids.toArray(UUID[]::new))
            .query(UUID.class)
            .list());
  }

  private static <T> T guarded(Supplier<T> write) {
    try {
      return write.get();
    } catch (DuplicateKeyException e) {
      throw e;
    } catch (DataAccessException e) {
      if (DatabaseRefusals.checkViolation(e)) {
        throw ApiException.badRequest("INVALID_REQUEST", "The request is not valid");
      }
      String reason = DatabaseRefusals.reason(e).orElseThrow(() -> e);
      throw switch (reason) {
        case "collection_plan_invalid" ->
            ApiException.conflict(
                "OTHER_ENVIRONMENT", "The assessment is about another environment");
        case "collection_job_invalid", "connection_invalid" ->
            ApiException.conflict("COLLECTION_CHANGED", "The collection changed; load it again");
        default -> e;
      };
    }
  }

  private static Connection connection(ResultSet rs) throws SQLException {
    return new Connection(
        rs.getObject("id", UUID.class),
        rs.getObject("product_id", UUID.class),
        rs.getObject("environment_id", UUID.class),
        rs.getString("name"),
        rs.getString("provider"),
        rs.getString("base_url"),
        rs.getString("resource"),
        rs.getBoolean("practice"),
        rs.getString("status"),
        rs.getBoolean("paused"),
        rs.getString("last_error"),
        rs.getObject("verified_at", OffsetDateTime.class),
        rs.getObject("created_by", UUID.class),
        rs.getObject("created_at", OffsetDateTime.class));
  }

  private static Plan plan(ResultSet rs) throws SQLException {
    return new Plan(
        rs.getObject("id", UUID.class),
        rs.getObject("connection_id", UUID.class),
        rs.getObject("assessment_id", UUID.class),
        rs.getString("capability"),
        List.of((String[]) rs.getArray("requirement_ids").getArray()),
        rs.getString("schedule"),
        rs.getObject("next_due_at", OffsetDateTime.class),
        rs.getObject("evidence_id", UUID.class),
        rs.getObject("last_success_at", OffsetDateTime.class),
        rs.getBoolean("active"));
  }

  private static Job job(ResultSet rs) throws SQLException {
    return new Job(
        rs.getObject("id", UUID.class),
        rs.getObject("connection_id", UUID.class),
        rs.getObject("plan_id", UUID.class),
        rs.getString("capability"),
        rs.getObject("requested_by", UUID.class),
        rs.getBoolean("scheduled"),
        rs.getString("status"),
        rs.getString("trust_level"),
        rs.getString("collector_version"),
        rs.getString("result_sha256"),
        rs.getObject("not_read", Integer.class),
        rs.getBoolean("unchanged"),
        rs.getString("error"),
        rs.getObject("created_at", OffsetDateTime.class),
        rs.getObject("finished_at", OffsetDateTime.class));
  }
}
