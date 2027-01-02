package com.psc.core.review.internal.persistence;

import com.psc.core.review.ReviewKind;
import com.psc.core.review.ReviewTasks;
import com.psc.core.shared.persistence.TenantJdbc;
import com.psc.core.shared.security.TenantContextHolder;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/** Review tasks of the active tenant (RLS). */
@Component
public class ReviewStore {

  /** A task row. */
  public record Row(
      UUID id,
      UUID assessmentId,
      UUID versionId,
      UUID productId,
      ReviewKind kind,
      String subjectType,
      String subjectRef,
      UUID requestedBy,
      String payload,
      String status,
      UUID assigneeId,
      OffsetDateTime createdAt,
      OffsetDateTime dueAt,
      OffsetDateTime expiresAt,
      long rowVersion,
      String assessmentName,
      UUID organizationId,
      String decision,
      String rationale,
      UUID decidedBy,
      OffsetDateTime decidedAt) {

    public boolean live() {
      return "open".equals(status) || "assigned".equals(status);
    }

    public boolean overdue() {
      return live() && dueAt.isBefore(OffsetDateTime.now());
    }
  }

  private static final String COLUMNS =
      "SELECT id, assessment_id, version_id, product_id, kind, subject_type, subject_ref,"
          + " requested_by, payload::text AS payload, status, assignee_id, created_at, due_at,"
          + " expires_at, row_version, decision, rationale, decided_by, decided_at,"
          + " (SELECT a.name FROM assessment a WHERE a.tenant_id = review_task.tenant_id"
          + "   AND a.id = review_task.assessment_id) AS assessment_name,"
          + " (SELECT p.organization_id FROM product p WHERE p.tenant_id = review_task.tenant_id"
          + "   AND p.id = review_task.product_id) AS organization_id FROM review_task";

  private final TenantJdbc jdbc;
  private final JsonMapper json;

  ReviewStore(TenantJdbc jdbc, JsonMapper json) {
    this.jdbc = jdbc;
    this.json = json;
  }

  public Optional<ReviewTasks.Task> liveTask(UUID versionId, ReviewKind kind, String subjectRef) {
    return jdbc.sql(
            "SELECT id, assessment_id, subject_type, requested_by, payload::text FROM review_task"
                + " WHERE version_id = :v AND kind = :k AND subject_ref = :s"
                + " AND status IN ('open', 'assigned')")
        .param("v", versionId)
        .param("k", kind.code())
        .param("s", subjectRef)
        .query((rs, n) ->
            new ReviewTasks.Task(
                rs.getObject(1, UUID.class),
                rs.getObject(2, UUID.class),
                versionId,
                kind,
                rs.getString(3),
                subjectRef,
                rs.getObject(4, UUID.class),
                json.readTree(rs.getString(5))))
        .optional();
  }

  public void renew(UUID versionId, ReviewKind kind, String subjectRef) {
    jdbc.sql(
            "UPDATE review_task SET row_version = row_version + 1"
                + " WHERE version_id = :v AND kind = :k AND status IN ('open', 'assigned')"
                + " AND (CAST(:s AS text) IS NULL OR subject_ref = :s)")
        .param("v", versionId)
        .param("k", kind.code())
        .param("s", subjectRef, java.sql.Types.VARCHAR)
        .update();
  }

  public UUID insert(ReviewTasks.NewTask task, Duration due) {
    UUID id = UUID.randomUUID();
    jdbc.sql(
            "INSERT INTO review_task (id, tenant_id, version_id, assessment_id, product_id, kind,"
                + " subject_type, subject_ref, requested_by, payload, status, due_at, expires_at)"
                + " VALUES (:id, :t, :v, :a, :p, :k, :st, :s, :r, CAST(:pl AS jsonb), 'open',"
                + " now() + CAST(:due AS interval), now() + CAST(:due AS interval))")
        .param("id", id)
        .param("t", TenantContextHolder.require().tenantId())
        .param("v", task.versionId())
        .param("a", task.assessmentId())
        .param("p", task.productId())
        .param("k", task.kind().code())
        .param("st", task.subjectType())
        .param("s", task.subjectRef())
        .param("r", task.requestedBy())
        .param("pl", json.writeValueAsString(task.payload()))
        .param("due", due.getSeconds() + " seconds")
        .update();
    return id;
  }

  public Optional<Row> find(UUID id) {
    return jdbc.sql(COLUMNS + " WHERE id = :id")
        .param("id", id)
        .query((rs, n) -> row(rs))
        .optional();
  }

  public List<Row> findAll(Collection<UUID> ids) {
    return jdbc.sql(COLUMNS + " WHERE id = ANY(CAST(:ids AS uuid[]))")
        .param("ids", ids.toArray(UUID[]::new))
        .query((rs, n) -> row(rs))
        .list();
  }

  public Optional<Row> lock(UUID id) {
    return jdbc.sql(COLUMNS + " WHERE id = :id FOR UPDATE")
        .param("id", id)
        .query((rs, n) -> row(rs))
        .optional();
  }

  /**
   * The caller's queue: live tasks assigned to them, plus open tasks of kinds they may decide, in
   * their product scope, that they did not request. Ordered by due time (keyset pagination).
   */
  public List<Row> queue(
      UUID me,
      List<String> kinds,
      boolean tenantWide,
      List<UUID> products,
      List<UUID> assessments,
      OffsetDateTime afterDue,
      UUID afterId,
      int limit) {
    return jdbc.sql(
            COLUMNS
                + " WHERE status IN ('open', 'assigned')"
                + " AND (assignee_id = :me OR (status = 'open' AND kind = ANY(CAST(:k AS text[]))))"
                + " AND (requested_by IS NULL OR requested_by <> :me)"
                + " AND (:wide OR product_id = ANY(CAST(:p AS uuid[]))"
                + "   OR assessment_id = ANY(CAST(:s AS uuid[])))"
                + " AND (cardinality(CAST(:s AS uuid[])) = 0"
                + "   OR payload->>:hidden IS DISTINCT FROM 'true')"
                + " AND (CAST(:d AS timestamptz) IS NULL"
                + "      OR (due_at, id) > (CAST(:d AS timestamptz), CAST(:a AS uuid)))"
                + " ORDER BY due_at, id LIMIT :l")
        .param("me", me)
        .param("k", kinds.toArray(String[]::new))
        .param("wide", tenantWide)
        .param("p", products.toArray(UUID[]::new))
        .param("s", assessments.toArray(UUID[]::new))
        .param("hidden", ReviewTasks.NOT_FOR_SINGLE_ASSESSMENTS)
        .param("d", afterDue)
        .param("a", afterId)
        .param("l", limit)
        .query((rs, n) -> row(rs))
        .list();
  }

  public List<ReviewTasks.LiveTask> live(UUID versionId) {
    return jdbc.sql(
            "SELECT id, kind, subject_ref FROM review_task WHERE version_id = :v"
                + " AND status IN ('open', 'assigned') ORDER BY created_at, id")
        .param("v", versionId)
        .query((rs, n) ->
            new ReviewTasks.LiveTask(
                rs.getObject(1, UUID.class),
                ReviewKind.fromCode(rs.getString(2)).orElseThrow(),
                rs.getString(3)))
        .list();
  }

  public Optional<String> latestDecision(UUID versionId, ReviewKind kind, String subjectRef) {
    return jdbc.sql(
            "SELECT decision FROM review_task WHERE version_id = :v AND kind = :k"
                + " AND subject_ref = :s AND status = 'decided' ORDER BY decided_at DESC, id LIMIT 1")
        .param("v", versionId)
        .param("k", kind.code())
        .param("s", subjectRef)
        .query(String.class)
        .optional();
  }

  public List<ReviewTasks.Decided> latestDecisions(UUID versionId, ReviewKind kind) {
    return jdbc.sql(
            "SELECT DISTINCT ON (subject_type, subject_ref) subject_type, subject_ref, decision,"
                + " decided_at FROM review_task WHERE version_id = :v AND kind = :k"
                + " AND status = 'decided' ORDER BY subject_type, subject_ref, decided_at DESC, id")
        .param("v", versionId)
        .param("k", kind.code())
        .query(ReviewTasks.Decided.class)
        .list();
  }

  public boolean assign(UUID id, long rowVersion, UUID assignee, Duration lease) {
    return jdbc.sql(
                "UPDATE review_task SET status = 'assigned', assignee_id = :u,"
                    + " expires_at = now() + CAST(:lease AS interval), row_version = row_version + 1"
                    + " WHERE id = :id AND row_version = :rv AND status IN ('open', 'assigned')")
            .param("u", assignee)
            .param("lease", lease.getSeconds() + " seconds")
            .param("id", id)
            .param("rv", rowVersion)
            .update()
        == 1;
  }

  public boolean decide(UUID id, long rowVersion, String decision, String rationale, UUID by) {
    return jdbc.sql(
                "UPDATE review_task SET status = 'decided', decision = :d, rationale = :r,"
                    + " decided_by = :u, decided_at = now(), row_version = row_version + 1"
                    + " WHERE id = :id AND row_version = :rv AND status IN ('open', 'assigned')")
            .param("d", decision)
            .param("r", rationale)
            .param("u", by)
            .param("id", id)
            .param("rv", rowVersion)
            .update()
        == 1;
  }

  /** A comment of a request for changes. */
  public record Comment(String text, UUID writtenBy, OffsetDateTime writtenAt) {}

  public List<Comment> comments(UUID reviewId) {
    return jdbc.sql(
            "SELECT comment, written_by, created_at FROM review_comment WHERE review_id = :id"
                + " ORDER BY seq")
        .param("id", reviewId)
        .query((rs, n) ->
            new Comment(
                rs.getString("comment"),
                rs.getObject("written_by", UUID.class),
                rs.getObject("created_at", OffsetDateTime.class)))
        .list();
  }

  public void addComment(UUID reviewId, String text, UUID writtenBy) {
    jdbc.sql(
            "INSERT INTO review_comment (id, tenant_id, review_id, comment, written_by)"
                + " VALUES (:id, :t, :r, :c, :u)")
        .param("id", UUID.randomUUID())
        .param("t", TenantContextHolder.require().tenantId())
        .param("r", reviewId)
        .param("c", text)
        .param("u", writtenBy)
        .update();
  }

  /**
   * Records a request for changes: the task stays live, with the comment, and returns to the queue.
   */
  public boolean returnToQueue(UUID id, long rowVersion, String rationale) {
    return jdbc.sql(
                "UPDATE review_task SET status = 'open', assignee_id = NULL, rationale = :r,"
                    + " row_version = row_version + 1"
                    + " WHERE id = :id AND row_version = :rv AND status IN ('open', 'assigned')")
            .param("r", rationale)
            .param("id", id)
            .param("rv", rowVersion)
            .update()
        == 1;
  }

  public int cancelLive(UUID versionId) {
    return jdbc.sql(
            "UPDATE review_task SET status = 'cancelled', row_version = row_version + 1"
                + " WHERE version_id = :v AND status IN ('open', 'assigned')")
        .param("v", versionId)
        .update();
  }

  public void lockLive(UUID versionId, ReviewKind kind) {
    jdbc.sql(
            "SELECT id FROM review_task WHERE version_id = :v AND kind = :k"
                + " AND status IN ('open', 'assigned') ORDER BY id FOR UPDATE")
        .param("v", versionId)
        .param("k", kind.code())
        .query(rs -> {});
  }

  public int cancel(UUID versionId, ReviewKind kind, String subjectRef) {
    return jdbc.sql(
            "UPDATE review_task SET status = 'cancelled', row_version = row_version + 1"
                + " WHERE version_id = :v AND kind = :k AND subject_ref = :s"
                + " AND status IN ('open', 'assigned')")
        .param("v", versionId)
        .param("k", kind.code())
        .param("s", subjectRef)
        .update();
  }

  /** Requeues assignments past their expiry in every tenant (definer function, bounded). */
  public int requeueExpired(int batch) {
    return jdbc.sql("SELECT requeue_expired_review_tasks(:b)")
        .param("b", batch)
        .query(Integer.class)
        .single();
  }

  private static Row row(ResultSet rs) throws SQLException {
    return new Row(
        rs.getObject("id", UUID.class),
        rs.getObject("assessment_id", UUID.class),
        rs.getObject("version_id", UUID.class),
        rs.getObject("product_id", UUID.class),
        ReviewKind.fromCode(rs.getString("kind")).orElseThrow(),
        rs.getString("subject_type"),
        rs.getString("subject_ref"),
        rs.getObject("requested_by", UUID.class),
        rs.getString("payload"),
        rs.getString("status"),
        rs.getObject("assignee_id", UUID.class),
        rs.getObject("created_at", OffsetDateTime.class),
        rs.getObject("due_at", OffsetDateTime.class),
        rs.getObject("expires_at", OffsetDateTime.class),
        rs.getLong("row_version"),
        rs.getString("assessment_name"),
        rs.getObject("organization_id", UUID.class),
        rs.getString("decision"),
        rs.getString("rationale"),
        rs.getObject("decided_by", UUID.class),
        rs.getObject("decided_at", OffsetDateTime.class));
  }
}
