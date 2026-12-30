package com.psc.core.testing.internal.persistence;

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

/** Runs of security tests (V38), in the bound tenant except for the queue. */
@Component
public class TestJobStore {

  public record Job(
      UUID id,
      UUID planId,
      UUID versionId,
      UUID productId,
      UUID assessmentId,
      UUID authorizationId,
      String testId,
      List<String> requirementIds,
      String toolId,
      String profileId,
      String target,
      UUID requestedBy,
      String status,
      String toolVersion,
      Integer requests,
      String resultSha256,
      UUID evidenceId,
      String error,
      OffsetDateTime createdAt,
      OffsetDateTime startedAt,
      OffsetDateTime testedAt,
      OffsetDateTime finishedAt) {

    public Job {
      requirementIds = List.copyOf(requirementIds);
    }

    public boolean live() {
      return List.of("queued", "running", "checking").contains(status);
    }
  }

  public record NewJob(
      UUID id,
      UUID planId,
      UUID versionId,
      UUID authorizationId,
      String testId,
      List<String> requirementIds,
      String toolId,
      String profileId,
      String target,
      UUID requestedBy) {

    public NewJob {
      requirementIds = List.copyOf(requirementIds);
    }
  }

  public record Claim(UUID jobId, UUID lease) {}

  private static final String JOB =
      "SELECT j.id, j.plan_id, j.version_id, p.product_id, p.assessment_id, j.authorization_id,"
          + " j.test_id, j.requirement_ids, j.tool_id, j.profile_id, j.target, j.requested_by,"
          + " j.status, j.tool_version, j.requests, j.result_sha256, j.evidence_id, j.error,"
          + " j.created_at, j.started_at, j.tested_at, j.finished_at FROM security_test_job j"
          + " JOIN security_test_plan p ON p.tenant_id = j.tenant_id AND p.id = j.plan_id";

  private final TenantJdbc jdbc;

  TestJobStore(TenantJdbc jdbc) {
    this.jdbc = jdbc;
  }

  public void insert(NewJob j) {
    guarded(() ->
        jdbc.sql(
                "INSERT INTO security_test_job (id, tenant_id, plan_id, version_id,"
                    + " authorization_id, test_id, requirement_ids, tool_id, profile_id, target,"
                    + " requested_by) VALUES (:id, :t, :p, :v, :a, :x, :r, :tool, :f, :g, :by)")
            .param("id", j.id())
            .param("t", TenantContextHolder.require().tenantId())
            .param("p", j.planId())
            .param("v", j.versionId())
            .param("a", j.authorizationId())
            .param("x", j.testId())
            .param("r", j.requirementIds().toArray(String[]::new))
            .param("tool", j.toolId())
            .param("f", j.profileId())
            .param("g", j.target())
            .param("by", j.requestedBy())
            .update());
  }

  public Optional<Job> job(UUID id) {
    return jdbc.sql(JOB + " WHERE j.id = :id").param("id", id).query((rs, n) -> job(rs)).optional();
  }

  public Optional<Job> lock(UUID id) {
    return jdbc.sql(JOB + " WHERE j.id = :id FOR UPDATE OF j")
        .param("id", id)
        .query((rs, n) -> job(rs))
        .optional();
  }

  /** The latest runs of a plan, the newest first. */
  public List<Job> jobs(UUID planId, int limit) {
    return jdbc.sql(JOB + " WHERE j.plan_id = :p ORDER BY j.created_at DESC, j.id DESC LIMIT :n")
        .param("p", planId)
        .param("n", limit)
        .query((rs, n) -> job(rs))
        .list();
  }

  /**
   * Per test the last run that completed, and a live one if there is any. A test that is done stays
   * done while it runs again. A run from before a person marked the test as blocked says nothing
   * about the time after it.
   */
  public List<Job> counting(UUID versionId) {
    return jdbc.sql(
            "SELECT DISTINCT ON (q.test_id, q.status = 'completed') q.* FROM ("
                + JOB
                + " WHERE j.version_id = :v AND j.status IN ('queued', 'running', 'checking',"
                + " 'completed') AND NOT EXISTS (SELECT 1 FROM security_test_block b"
                + "   WHERE b.tenant_id = j.tenant_id AND b.version_id = j.version_id"
                + "   AND b.test_id = j.test_id AND b.blocked_by IS NOT NULL"
                + "   AND b.created_at > j.created_at)) q"
                + " ORDER BY q.test_id, q.status = 'completed' DESC, q.created_at DESC")
        .param("v", versionId)
        .query((rs, n) -> job(rs))
        .list();
  }

  /** The requirements whose evidence the result of a run is; only for them was it done. */
  public Set<String> covered(UUID jobId) {
    return jdbc.sql(
            "SELECT DISTINCT m.requirement_id FROM security_test_job j"
                + " JOIN evidence_upload u ON u.tenant_id = j.tenant_id AND u.test_job_id = j.id"
                + " JOIN evidence_version v ON v.tenant_id = u.tenant_id AND v.upload_id = u.id"
                + " JOIN evidence_mapping m ON m.tenant_id = v.tenant_id"
                + "   AND m.evidence_version_id = v.id AND m.version_id = j.version_id"
                + " WHERE j.id = :id")
        .param("id", jobId)
        .query(String.class)
        .set();
  }

  /** The evidence of the last run of the same test. */
  public Optional<UUID> lastEvidence(UUID versionId, String testId, String target) {
    return jdbc.sql(
            "SELECT evidence_id FROM security_test_job WHERE version_id = :v AND test_id = :x"
                + " AND target = :g AND status = 'completed' ORDER BY finished_at DESC, id LIMIT 1")
        .param("v", versionId)
        .param("x", testId)
        .param("g", target)
        .query(UUID.class)
        .optional();
  }

  /**
   * The results of the runs of a test that began after the moment.
   *
   * @param until when they had to be over, or null
   */
  public Set<UUID> evidenceBetween(
      UUID versionId, String testId, OffsetDateTime since, OffsetDateTime until) {
    return jdbc.sql(
            "SELECT evidence_id FROM security_test_job WHERE version_id = :v AND test_id = :x"
                + " AND status = 'completed' AND started_at > :m"
                + " AND finished_at <= coalesce(CAST(:n AS timestamptz), 'infinity')")
        .param("v", versionId)
        .param("x", testId)
        .param("m", since)
        .param("n", until, Types.TIMESTAMP_WITH_TIMEZONE)
        .query(UUID.class)
        .set();
  }

  /** Runs of the whole company in the last hour; nobody else of it starts one until the commit. */
  public int lastHour() {
    jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended(:k, 0))::text")
        .param("k", "security-tests:" + TenantContextHolder.require().tenantId())
        .query(String.class)
        .single();
    return jdbc.sql(
            "SELECT count(*) FROM security_test_job WHERE tenant_id = :t"
                + " AND created_at > now() - interval '1 hour'")
        .param("t", TenantContextHolder.require().tenantId())
        .query(Integer.class)
        .single();
  }

  /** Ends a run before its test is over; false if it is over. */
  public boolean cancel(UUID id, UUID by) {
    return guarded(() ->
        jdbc.sql(
                "UPDATE security_test_job SET status = 'cancelled', error = 'cancelled',"
                    + " cancelled_by = :by, finished_at = now()"
                    + " WHERE id = :id AND status IN ('queued', 'running')")
            .param("id", id)
            .param("by", by)
            .update())
        == 1;
  }

  /**
   * @param status {@code failed}, or {@code blocked} when the test could not be done at all
   */
  public void end(UUID id, String status, String error) {
    guarded(() ->
        jdbc.sql(
                "UPDATE security_test_job SET status = :s, error = :e, finished_at = now()"
                    + " WHERE id = :id AND status IN ('queued', 'running', 'checking')")
            .param("id", id)
            .param("s", status)
            .param("e", error)
            .update());
  }

  public void alive(UUID id) {
    guarded(() ->
        jdbc.sql(
                "UPDATE security_test_job SET lease_until = now() + interval '1 minute'"
                    + " WHERE id = :id AND status = 'running'")
            .param("id", id)
            .update());
  }

  public void checking(UUID id, String toolVersion, int requests, String sha256) {
    guarded(() ->
        jdbc.sql(
                "UPDATE security_test_job SET status = 'checking', tool_version = :v,"
                    + " requests = :n, result_sha256 = :s, tested_at = now() WHERE id = :id")
            .param("id", id)
            .param("v", toolVersion, Types.VARCHAR)
            .param("n", requests)
            .param("s", sha256)
            .update());
  }

  // ---------- The queue, across tenants (V38 definer functions) ----------

  @Transactional
  public Optional<Claim> claim() {
    return jdbc.sql("SELECT job_id, job_lease FROM claim_test_job()")
        .query((rs, n) ->
            new Claim(rs.getObject("job_id", UUID.class), rs.getObject("job_lease", UUID.class)))
        .optional();
  }

  @Transactional(readOnly = true)
  public List<UUID> withdrawn() {
    return jdbc.sql("SELECT j FROM withdrawn_test_jobs() j").query(UUID.class).list();
  }

  @Transactional
  public int expire(int batch) {
    return jdbc.sql("SELECT expire_test_jobs(:b)").param("b", batch).query(Integer.class).single();
  }

  private static <T> T guarded(Supplier<T> write) {
    try {
      return write.get();
    } catch (DuplicateKeyException e) {
      throw ApiException.conflict("TEST_RUNNING", "A test of this plan is running already");
    } catch (DataAccessException e) {
      if (DatabaseRefusals.checkViolation(e)) {
        throw ApiException.badRequest("INVALID_REQUEST", "The request is not valid");
      }
      if (DatabaseRefusals.reason(e).filter("test_job_invalid"::equals).isPresent()) {
        throw ApiException.conflict("TEST_PLAN_CHANGED", "The test plan changed; load it again");
      }
      throw e;
    }
  }

  private static Job job(ResultSet rs) throws SQLException {
    return new Job(
        rs.getObject("id", UUID.class),
        rs.getObject("plan_id", UUID.class),
        rs.getObject("version_id", UUID.class),
        rs.getObject("product_id", UUID.class),
        rs.getObject("assessment_id", UUID.class),
        rs.getObject("authorization_id", UUID.class),
        rs.getString("test_id"),
        List.of((String[]) rs.getArray("requirement_ids").getArray()),
        rs.getString("tool_id"),
        rs.getString("profile_id"),
        rs.getString("target"),
        rs.getObject("requested_by", UUID.class),
        rs.getString("status"),
        rs.getString("tool_version"),
        rs.getObject("requests", Integer.class),
        rs.getString("result_sha256"),
        rs.getObject("evidence_id", UUID.class),
        rs.getString("error"),
        rs.getObject("created_at", OffsetDateTime.class),
        rs.getObject("started_at", OffsetDateTime.class),
        rs.getObject("tested_at", OffsetDateTime.class),
        rs.getObject("finished_at", OffsetDateTime.class));
  }
}
