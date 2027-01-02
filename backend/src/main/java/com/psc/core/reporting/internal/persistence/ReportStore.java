package com.psc.core.reporting.internal.persistence;

import com.psc.core.assessors.AssessorStanding;
import com.psc.core.shared.persistence.DatabaseRefusals;
import com.psc.core.shared.persistence.TenantJdbc;
import com.psc.core.shared.security.TenantContextHolder;
import com.psc.core.shared.web.ApiException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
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

  /** An assessor's sign-off of a report (V40). */
  public record SignOff(
      UUID reportId,
      UUID userId,
      String qualification,
      LocalDate qualifiedUntil,
      boolean sample,
      OffsetDateTime signedAt) {}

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
  public List<Row> page(UUID assessmentId, Long before, int limit, String without) {
    return jdbc.sql(
            COLUMNS
                + " WHERE assessment_id = :a AND (CAST(:b AS bigint) IS NULL OR seq < :b)"
                + " AND report_type IS DISTINCT FROM CAST(:w AS text)"
                + " ORDER BY seq DESC LIMIT :l")
        .param("a", assessmentId)
        .param("b", before)
        .param("l", limit)
        .param("w", without)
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
                "UPDATE report SET label = CASE WHEN label IN ('internal_readiness',"
                    + " 'ai_generated_draft') THEN :l ELSE label END,"
                    + " approved_by = :by, approved_at = now()"
                    + " WHERE id = :id AND approved_by IS NULL")
            .param("l", label)
            .param("by", by)
            .param("id", id)
            .update()
        == 1;
  }

  /** The database checks who signs and what the sign-off rests on once more. */
  public void signOff(UUID id, Row report, UUID by, AssessorStanding.Standing standing) {
    try {
      jdbc.sql(
              "INSERT INTO assessor_sign_off (id, tenant_id, report_id, assessment_id, version_id,"
                  + " user_id, declaration_id, qualification_id, qualification, qualified_until,"
                  + " sample, results_fingerprint, content_sha256) VALUES (:id, :t, :r, :a, :v, :u,"
                  + " :d, :q, :qt, :qu, :s, :f, :c)")
          .param("id", id)
          .param("t", TenantContextHolder.require().tenantId())
          .param("r", report.id())
          .param("a", report.assessmentId())
          .param("v", report.versionId())
          .param("u", by)
          .param("d", standing.declarationId())
          .param("q", standing.qualificationId())
          .param("qt", standing.qualification())
          .param("qu", standing.verifiedUntil())
          .param("s", standing.sample())
          .param("f", report.fingerprint())
          .param("c", report.sha256())
          .update();
    } catch (DuplicateKeyException e) {
      throw ApiException.conflict("REPORT_SIGNED_OFF", "The report has been signed off already");
    } catch (DataAccessException e) {
      if (DatabaseRefusals.reason(e).filter(r -> r.startsWith("sign_off_")).isPresent()) {
        throw ApiException.conflict(
            "SIGN_OFF_REFUSED", "This assessment cannot be signed off now; load it again");
      }
      throw e;
    }
    jdbc.sql("UPDATE report SET label = 'qualified_assessor_reviewed' WHERE id = :id")
        .param("id", report.id())
        .update();
  }

  public Map<UUID, SignOff> signOffs(Set<UUID> reportIds) {
    return jdbc
        .sql(
            "SELECT report_id, user_id, qualification, qualified_until, sample, signed_at"
                + " FROM assessor_sign_off WHERE report_id = ANY(CAST(:r AS uuid[]))")
        .param("r", reportIds.toArray(UUID[]::new))
        .query((rs, n) ->
            new SignOff(
                rs.getObject("report_id", UUID.class),
                rs.getObject("user_id", UUID.class),
                rs.getString("qualification"),
                rs.getObject("qualified_until", LocalDate.class),
                rs.getBoolean("sample"),
                rs.getObject("signed_at", OffsetDateTime.class)))
        .list()
        .stream()
        .collect(Collectors.toMap(SignOff::reportId, Function.identity()));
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
