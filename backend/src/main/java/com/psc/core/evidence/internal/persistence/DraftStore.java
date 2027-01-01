package com.psc.core.evidence.internal.persistence;

import com.psc.core.shared.persistence.TenantJdbc;
import com.psc.core.shared.security.TenantContextHolder;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * Drafts of documents (V48), in the bound tenant under RLS. Only adds rows. The only program code
 * that names their table: nothing that counts or judges evidence may read it (FR-EVP-05).
 */
@Component
public class DraftStore {

  /** A draft without its text. */
  public record Head(
      UUID id,
      String kind,
      String title,
      List<String> requirementIds,
      UUID createdBy,
      OffsetDateTime createdAt,
      UUID replaces,
      UUID replacedBy) {

    public Head {
      requirementIds = List.copyOf(requirementIds);
    }
  }

  public record Draft(UUID versionId, Head head, String content) {}

  /** Each has up to 50,000 characters. */
  private static final WriteLimits LIMITS = new WriteLimits("DRAFT_LIMIT", 50, 500);

  private static final String HEAD =
      "SELECT d.id, d.kind, d.title, d.requirement_ids, d.created_by, d.created_at, d.replaces,"
          + " n.id AS replaced_by";

  private static final String FROM =
      " FROM draft_document d LEFT JOIN draft_document n"
          + " ON n.tenant_id = d.tenant_id AND n.replaces = d.id";

  private final TenantJdbc jdbc;

  DraftStore(TenantJdbc jdbc) {
    this.jdbc = jdbc;
  }

  /** Newest first. */
  public List<Head> page(UUID versionId, OffsetDateTime beforeTime, UUID beforeId, int limit) {
    return jdbc.sql(
            HEAD
                + FROM
                + " WHERE d.version_id = :v AND (CAST(:bt AS timestamptz) IS NULL"
                + "   OR (d.created_at, d.id) < (CAST(:bt AS timestamptz), CAST(:bi AS uuid)))"
                + " ORDER BY d.created_at DESC, d.id DESC LIMIT :l")
        .param("v", versionId)
        .param("bt", beforeTime, Types.TIMESTAMP_WITH_TIMEZONE)
        .param("bi", beforeId, Types.OTHER)
        .param("l", limit)
        .query((rs, n) -> head(rs))
        .list();
  }

  public Optional<Draft> find(UUID id) {
    return jdbc.sql(HEAD + ", d.version_id, d.content" + FROM + " WHERE d.id = :id")
        .param("id", id)
        .query((rs, n) ->
            new Draft(rs.getObject("version_id", UUID.class), head(rs), rs.getString("content")))
        .optional();
  }

  /** Whether the version has such a draft; that it was not replaced is checked when writing. */
  public boolean exists(UUID versionId, String kind, UUID id) {
    return jdbc.sql(
            "SELECT EXISTS (SELECT 1 FROM draft_document WHERE version_id = :v AND kind = :k"
                + " AND id = :id)")
        .param("v", versionId)
        .param("k", kind)
        .param("id", id)
        .query(Boolean.class)
        .single();
  }

  /** Whether this is the checksum of the file of a draft of the company. */
  public boolean isFileOfDraft(String sha256) {
    return jdbc.sql("SELECT EXISTS (SELECT 1 FROM draft_document WHERE file_sha256 = :h)")
        .param("h", sha256)
        .query(Boolean.class)
        .single();
  }

  /** The same for the drafts of one assessment. */
  public boolean isFileOfDraft(String sha256, UUID assessmentId) {
    return jdbc.sql(
            "SELECT EXISTS (SELECT 1 FROM draft_document d JOIN assessment_version v"
                + " ON v.tenant_id = d.tenant_id AND v.id = d.version_id"
                + " WHERE d.file_sha256 = :h AND v.assessment_id = :a)")
        .param("h", sha256)
        .param("a", assessmentId)
        .query(Boolean.class)
        .single();
  }

  public void requireRoom(UUID versionId, UUID by) {
    LIMITS.require(
        jdbc,
        "SELECT (SELECT count(*) FROM draft_document WHERE created_by = :u"
            + "   AND created_at > now() - interval '1 hour') AS last_hour,"
            + " (SELECT count(*) FROM draft_document WHERE version_id = :v) AS of_version",
        by,
        versionId);
  }

  /** The architecture version the assessment version rests on (V46). */
  public Optional<UUID> architecture(UUID versionId) {
    return jdbc.sql(
            "SELECT architecture_id FROM assessment_profile WHERE version_id = :v"
                + " ORDER BY seq DESC LIMIT 1")
        .param("v", versionId)
        .query(UUID.class)
        .optional();
  }

  public void insert(
      UUID id,
      UUID versionId,
      String kind,
      String title,
      String content,
      List<String> requirementIds,
      String fileSha256,
      UUID replaces,
      UUID by) {
    Replacements.guarded(
        "draft_document_replaced_once",
        () ->
            jdbc.sql(
                    "INSERT INTO draft_document (id, tenant_id, version_id, kind, title, content,"
                        + " requirement_ids, file_sha256, created_by, replaces) VALUES (:id, :t,"
                        + " :v, :k, :ti, :c, CAST(:r AS text[]), :h, :by, :old)")
                .param("id", id)
                .param("t", TenantContextHolder.require().tenantId())
                .param("v", versionId)
                .param("k", kind)
                .param("ti", title)
                .param("c", content)
                .param("r", requirementIds.toArray(String[]::new))
                .param("h", fileSha256)
                .param("by", by)
                .param("old", replaces, Types.OTHER)
                .update());
  }

  private static Head head(ResultSet rs) throws SQLException {
    return new Head(
        rs.getObject("id", UUID.class),
        rs.getString("kind"),
        rs.getString("title"),
        List.of((String[]) rs.getArray("requirement_ids").getArray()),
        rs.getObject("created_by", UUID.class),
        rs.getObject("created_at", OffsetDateTime.class),
        rs.getObject("replaces", UUID.class),
        rs.getObject("replaced_by", UUID.class));
  }
}
