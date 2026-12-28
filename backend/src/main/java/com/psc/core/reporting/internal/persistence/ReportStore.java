package com.psc.core.reporting.internal.persistence;

import com.psc.core.shared.persistence.TenantJdbc;
import com.psc.core.shared.security.TenantContextHolder;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Component;

/** Reports (V29), in the bound tenant under RLS. The content never changes. */
@Component
public class ReportStore {

  /** A report without its content. */
  public record Row(
      UUID id,
      long seq,
      UUID assessmentId,
      UUID versionId,
      String reportType,
      String title,
      List<String> formats,
      String label,
      String sha256,
      String fingerprint,
      UUID createdBy,
      OffsetDateTime createdAt,
      UUID approvedBy,
      OffsetDateTime approvedAt) {

    public Row {
      formats = List.copyOf(formats);
    }
  }

  public record NewReport(
      UUID id,
      UUID assessmentId,
      UUID versionId,
      String reportType,
      String templateId,
      String title,
      List<String> formats,
      String label,
      String content,
      String sha256,
      String fingerprint,
      UUID createdBy) {

    public NewReport {
      formats = List.copyOf(formats);
    }
  }

  private static final String COLUMNS =
      "SELECT id, seq, assessment_id, version_id, report_type, title, formats, label,"
          + " content_sha256, results_fingerprint, created_by, created_at, approved_by, approved_at"
          + " FROM report";

  private final TenantJdbc jdbc;

  ReportStore(TenantJdbc jdbc) {
    this.jdbc = jdbc;
  }

  public void insert(NewReport r) {
    jdbc.sql(
            "INSERT INTO report (id, tenant_id, assessment_id, version_id, report_type,"
                + " template_id, title, formats, label, content, content_sha256,"
                + " results_fingerprint, created_by) VALUES (:id, :t, :a, :v, :ty, :tpl, :ti,"
                + " CAST(:f AS text[]), :l, :c, :s, :rf, :by)")
        .param("id", r.id())
        .param("t", TenantContextHolder.require().tenantId())
        .param("a", r.assessmentId())
        .param("v", r.versionId())
        .param("ty", r.reportType())
        .param("tpl", r.templateId())
        .param("ti", r.title())
        .param("f", r.formats().toArray(String[]::new))
        .param("l", r.label())
        .param("c", r.content())
        .param("s", r.sha256())
        .param("rf", r.fingerprint())
        .param("by", r.createdBy())
        .update();
  }

  public Optional<Row> find(UUID id) {
    return jdbc.sql(COLUMNS + " WHERE id = :id")
        .param("id", id)
        .query((rs, n) -> row(rs))
        .optional();
  }

  public String content(UUID id) {
    return jdbc.sql("SELECT content FROM report WHERE id = :id")
        .param("id", id)
        .query(String.class)
        .single();
  }

  /** Of every version of an assessment, newest first. */
  public List<Row> page(UUID assessmentId, Long before, int limit) {
    return jdbc.sql(
            COLUMNS
                + " WHERE assessment_id = :a AND (CAST(:b AS bigint) IS NULL OR seq < :b)"
                + " ORDER BY seq DESC LIMIT :l")
        .param("a", assessmentId)
        .param("b", before)
        .param("l", limit)
        .query((rs, n) -> row(rs))
        .list();
  }

  /** Whether there is a report of this type that shows exactly these results. */
  public boolean exists(UUID versionId, String reportType, String fingerprint) {
    return jdbc.sql(
            "SELECT EXISTS (SELECT 1 FROM report WHERE version_id = :v AND report_type = :ty"
                + " AND results_fingerprint = :f)")
        .param("v", versionId)
        .param("ty", reportType)
        .param("f", fingerprint)
        .query(Boolean.class)
        .single();
  }

  public long count(UUID versionId, String reportType) {
    return jdbc.sql("SELECT count(*) FROM report WHERE version_id = :v AND report_type = :ty")
        .param("v", versionId)
        .param("ty", reportType)
        .query(Long.class)
        .single();
  }

  public long lastHour(UUID assessmentId) {
    return jdbc.sql(
            "SELECT count(*) FROM report WHERE assessment_id = :a"
                + " AND created_at > now() - interval '1 hour'")
        .param("a", assessmentId)
        .query(Long.class)
        .single();
  }

  /** Until the end of the transaction; false when somebody else is making one. */
  public boolean lock(UUID assessmentId) {
    return jdbc.sql("SELECT pg_try_advisory_xact_lock(hashtextextended(:k, 0))")
        .param("k", "report:" + assessmentId)
        .query(Boolean.class)
        .single();
  }

  /** Marks a report as reviewed by the signed-in person; false when it already is. */
  public boolean approve(UUID id, String label, UUID by) {
    return jdbc.sql(
                "UPDATE report SET label = :l, approved_by = :by, approved_at = now()"
                    + " WHERE id = :id AND approved_by IS NULL")
            .param("l", label)
            .param("by", by)
            .param("id", id)
            .update()
        == 1;
  }

  private static Row row(ResultSet rs) throws SQLException {
    return new Row(
        rs.getObject("id", UUID.class),
        rs.getLong("seq"),
        rs.getObject("assessment_id", UUID.class),
        rs.getObject("version_id", UUID.class),
        rs.getString("report_type"),
        rs.getString("title"),
        List.of((String[]) rs.getArray("formats").getArray()),
        rs.getString("label"),
        rs.getString("content_sha256"),
        rs.getString("results_fingerprint"),
        rs.getObject("created_by", UUID.class),
        rs.getObject("created_at", OffsetDateTime.class),
        rs.getObject("approved_by", UUID.class),
        rs.getObject("approved_at", OffsetDateTime.class));
  }
}
