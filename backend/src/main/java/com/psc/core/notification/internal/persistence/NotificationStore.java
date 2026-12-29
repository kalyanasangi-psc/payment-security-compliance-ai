package com.psc.core.notification.internal.persistence;

import com.psc.core.notification.NoticeKind;
import com.psc.core.notification.NoticeSource.Notice;
import com.psc.core.shared.persistence.TenantJdbc;
import com.psc.core.shared.security.TenantContextHolder;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Notices and email choices (V32). RLS limits every read and change to the signed-in person's own
 * rows; the consumer, which has none, only writes.
 */
@Component
public class NotificationStore {

  public record Row(
      UUID id,
      NoticeKind kind,
      String subjectKind,
      UUID subjectId,
      UUID assessmentId,
      UUID organizationId,
      String requirementId,
      OffsetDateTime createdAt,
      boolean read) {}

  private static final String SELECT =
      "SELECT id, kind, subject_kind, subject_id, assessment_id, requirement_id, created_at,"
          + " read_at IS NOT NULL AS is_read,"
          + " (SELECT p.organization_id FROM product p WHERE p.tenant_id = notification.tenant_id"
          + "   AND p.id = notification.product_id) AS organization_id FROM notification";

  private final TenantJdbc jdbc;

  NotificationStore(TenantJdbc jdbc) {
    this.jdbc = jdbc;
  }

  /** False when this event told the person already. */
  public boolean insert(UUID eventId, String subjectKind, Notice n) {
    // No conflict target: with one, PostgreSQL would ask for the right to read the row.
    return jdbc.sql(
                "INSERT INTO notification (id, tenant_id, user_id, kind, subject_kind, subject_id,"
                    + " assessment_id, product_id, requirement_id, event_id) VALUES (:id, :t, :u, :k,"
                    + " :sk, :s, :a, :p, :r, :e) ON CONFLICT DO NOTHING")
            .param("id", UUID.randomUUID())
            .param("t", TenantContextHolder.require().tenantId())
            .param("u", n.recipient())
            .param("k", n.kind().code())
            .param("sk", subjectKind)
            .param("s", n.subjectId())
            .param("a", n.assessmentId())
            .param("p", n.productId())
            .param("r", n.requirementId())
            .param("e", eventId)
            .update()
        == 1;
  }

  public List<Row> page(OffsetDateTime beforeTime, UUID beforeId, int limit) {
    return jdbc.sql(
            SELECT
                + " WHERE CAST(:c AS timestamptz) IS NULL"
                + " OR (created_at, id) < (CAST(:c AS timestamptz), CAST(:i AS uuid))"
                + " ORDER BY created_at DESC, id DESC LIMIT :l")
        .param("c", beforeTime)
        .param("i", beforeId)
        .param("l", limit)
        .query((rs, n) -> row(rs))
        .list();
  }

  public List<Row> unread(int limit) {
    return jdbc.sql(SELECT + " WHERE read_at IS NULL ORDER BY created_at DESC, id DESC LIMIT :l")
        .param("l", limit)
        .query((rs, n) -> row(rs))
        .list();
  }

  public boolean exists(UUID id) {
    return jdbc.sql("SELECT EXISTS (SELECT 1 FROM notification WHERE id = :id)")
        .param("id", id)
        .query(Boolean.class)
        .single();
  }

  public void markRead(UUID... ids) {
    jdbc.sql("UPDATE notification SET read_at = now() WHERE id = ANY(:ids) AND read_at IS NULL")
        .param("ids", ids)
        .update();
  }

  public void markAllRead() {
    jdbc.sql("UPDATE notification SET read_at = now() WHERE read_at IS NULL").update();
  }

  /** The signed-in person's choices; a kind that is missing was never changed. */
  public Map<String, Boolean> preferences() {
    Map<String, Boolean> chosen = new HashMap<>();
    jdbc.sql("SELECT kind, email FROM notification_preference")
        .query((rs, n) -> chosen.put(rs.getString("kind"), rs.getBoolean("email")))
        .list();
    return chosen;
  }

  public boolean wantsEmail(UUID userId, NoticeKind kind) {
    return jdbc.sql(
            "SELECT NOT EXISTS (SELECT 1 FROM notification_preference WHERE user_id = :u"
                + " AND kind = :k AND NOT email)")
        .param("u", userId)
        .param("k", kind.code())
        .query(Boolean.class)
        .single();
  }

  public void prefer(UUID userId, NoticeKind kind, boolean email) {
    jdbc.sql(
            "INSERT INTO notification_preference (tenant_id, user_id, kind, email)"
                + " VALUES (:t, :u, :k, :e) ON CONFLICT (tenant_id, user_id, kind)"
                + " DO UPDATE SET email = excluded.email, updated_at = now()")
        .param("t", TenantContextHolder.require().tenantId())
        .param("u", userId)
        .param("k", kind.code())
        .param("e", email)
        .update();
  }

  /** Announces due items in every tenant (V32 definer function); returns how many. */
  @Transactional
  public int raiseReminders(int batch) {
    return jdbc.sql("SELECT raise_due_reminders(:b)")
        .param("b", batch)
        .query(Integer.class)
        .single();
  }

  /** Deletes notices after 180 days and settled emails after 30, in every tenant. */
  @Transactional
  public int purge(int batch) {
    return jdbc.sql("SELECT purge_notifications(:b)")
        .param("b", batch)
        .query(Integer.class)
        .single();
  }

  private static Row row(ResultSet rs) throws SQLException {
    return new Row(
        rs.getObject("id", UUID.class),
        NoticeKind.fromCode(rs.getString("kind")).orElseThrow(),
        rs.getString("subject_kind"),
        rs.getObject("subject_id", UUID.class),
        rs.getObject("assessment_id", UUID.class),
        rs.getObject("organization_id", UUID.class),
        rs.getString("requirement_id"),
        rs.getObject("created_at", OffsetDateTime.class),
        rs.getBoolean("is_read"));
  }
}
