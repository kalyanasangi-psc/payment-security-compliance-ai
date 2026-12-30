package com.psc.core.assessors.internal.persistence;

import com.psc.core.shared.persistence.TenantJdbc;
import com.psc.core.shared.security.TenantContextHolder;
import com.psc.core.transition.VersionLookup.VersionContext;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Component;

/** Qualifications, declarations and notes (V40), in the bound tenant under RLS. */
@Component
public class AssessorStore {

  public record Qualification(
      UUID id, String text, LocalDate verifiedUntil, boolean sample, boolean withdrawn) {}

  public record Declaration(UUID id, int textVersion, OffsetDateTime declaredAt) {}

  public record Note(
      UUID id,
      long seq,
      UUID assessmentId,
      UUID versionId,
      String requirementId,
      String kind,
      String body,
      UUID authorId,
      OffsetDateTime createdAt) {}

  private static final String NOTE =
      "SELECT id, seq, assessment_id, version_id, requirement_id, kind, body, author_id, created_at"
          + " FROM assessor_note";

  private final TenantJdbc jdbc;

  AssessorStore(TenantJdbc jdbc) {
    this.jdbc = jdbc;
  }

  /** The person's qualification for a standard: one that stands, else the one that ended last. */
  public Optional<Qualification> qualification(UUID userId, String packId) {
    return jdbc.sql(
            "SELECT id, qualification, verified_until, sample, withdrawn_at IS NOT NULL AS withdrawn"
                + " FROM assessor_qualification WHERE user_id = :u AND pack_id = :p"
                + " ORDER BY withdrawn_at IS NOT NULL, verified_until DESC, recorded_at DESC LIMIT 1")
        .param("u", userId)
        .param("p", packId)
        .query((rs, n) ->
            new Qualification(
                rs.getObject("id", UUID.class),
                rs.getString("qualification"),
                rs.getObject("verified_until", LocalDate.class),
                rs.getBoolean("sample"),
                rs.getBoolean("withdrawn")))
        .optional();
  }

  public Optional<Declaration> declaration(UUID versionId, UUID userId) {
    return jdbc.sql(
            "SELECT id, text_version, declared_at FROM independence_declaration"
                + " WHERE version_id = :v AND user_id = :u")
        .param("v", versionId)
        .param("u", userId)
        .query((rs, n) ->
            new Declaration(
                rs.getObject("id", UUID.class),
                rs.getInt("text_version"),
                rs.getObject("declared_at", OffsetDateTime.class)))
        .optional();
  }

  /** False when this person declared it for the version already. */
  public boolean declare(UUID id, VersionContext version, UUID userId, int textVersion) {
    return jdbc.sql(
                "INSERT INTO independence_declaration (id, tenant_id, assessment_id, version_id,"
                    + " user_id, text_version) VALUES (:id, :t, :a, :v, :u, :x)"
                    + " ON CONFLICT (tenant_id, version_id, user_id) DO NOTHING")
            .param("id", id)
            .param("t", TenantContextHolder.require().tenantId())
            .param("a", version.assessmentId())
            .param("v", version.versionId())
            .param("u", userId)
            .param("x", textVersion)
            .update()
        == 1;
  }

  /** Whether one of these people contributed evidence the version rests on or was offered. */
  public boolean contributed(VersionContext version, Set<UUID> people) {
    return jdbc.sql(
            "SELECT coalesce(bool_or(contributed_to_version(:t, :a, :v, p.id)), false)"
                + " FROM unnest(CAST(:p AS uuid[])) AS p (id)")
        .param("t", TenantContextHolder.require().tenantId())
        .param("a", version.assessmentId())
        .param("v", version.versionId())
        .param("p", people.toArray(UUID[]::new))
        .query(Boolean.class)
        .single();
  }

  /** Requirements without a result a person decided on. */
  public int undecided(UUID versionId) {
    return jdbc.sql("SELECT undecided_requirements(:t, :v)")
        .param("t", TenantContextHolder.require().tenantId())
        .param("v", versionId)
        .query(Integer.class)
        .single();
  }

  public void insertNote(
      UUID id, VersionContext version, String requirementId, String kind, String body, UUID by) {
    jdbc.sql(
            "INSERT INTO assessor_note (id, tenant_id, assessment_id, version_id, requirement_id,"
                + " kind, body, author_id) VALUES (:id, :t, :a, :v, :r, :k, :b, :u)")
        .param("id", id)
        .param("t", TenantContextHolder.require().tenantId())
        .param("a", version.assessmentId())
        .param("v", version.versionId())
        .param("r", requirementId)
        .param("k", kind)
        .param("b", body)
        .param("u", by)
        .update();
  }

  public Optional<Note> note(UUID id) {
    return jdbc.sql(NOTE + " WHERE id = :id").param("id", id).query((rs, n) -> note(rs)).optional();
  }

  /** Of a version, newest first; of one requirement when it is given. */
  public List<Note> notes(UUID versionId, String requirementId, Long before, int limit) {
    return jdbc.sql(
            NOTE
                + " WHERE version_id = :v AND (CAST(:r AS text) IS NULL OR requirement_id = :r)"
                + " AND (CAST(:b AS bigint) IS NULL OR seq < :b) ORDER BY seq DESC LIMIT :l")
        .param("v", versionId)
        .param("r", requirementId)
        .param("b", before)
        .param("l", limit)
        .query((rs, n) -> note(rs))
        .list();
  }

  /** One note of a person at a time, so that the count before it holds. */
  public void lockAuthor(UUID userId) {
    jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended(:k, 0))::text")
        .param("k", "assessor_note:" + userId)
        .query(String.class)
        .single();
  }

  /** How many notes this person wrote in the last hour. */
  public int lastHour(UUID userId) {
    return jdbc.sql(
            "SELECT count(*) FROM assessor_note WHERE author_id = :u"
                + " AND created_at > now() - interval '1 hour'")
        .param("u", userId)
        .query(Integer.class)
        .single();
  }

  private static Note note(ResultSet rs) throws SQLException {
    return new Note(
        rs.getObject("id", UUID.class),
        rs.getLong("seq"),
        rs.getObject("assessment_id", UUID.class),
        rs.getObject("version_id", UUID.class),
        rs.getString("requirement_id"),
        rs.getString("kind"),
        rs.getString("body"),
        rs.getObject("author_id", UUID.class),
        rs.getObject("created_at", OffsetDateTime.class));
  }
}
