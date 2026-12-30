package com.psc.core.evidence.internal.persistence;

import com.psc.core.shared.persistence.DatabaseRefusals;
import com.psc.core.shared.persistence.TenantJdbc;
import com.psc.core.shared.security.TenantContextHolder;
import com.psc.core.shared.web.ApiException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;

/**
 * Evidence offered to an assessment of another standard (V39). The database keeps its rules
 * independently of this class, and writes the mappings when an offer is accepted.
 */
@Component
public class SharedEvidenceStore {

  /** An offer; the four confirmations are null until somebody decided. */
  public record Share(
      UUID id,
      UUID evidenceId,
      UUID evidenceVersionId,
      int versionNo,
      boolean current,
      String fileName,
      String trustLevel,
      OffsetDateTime acceptedAt,
      UUID sourceAssessmentId,
      UUID sourceVersionId,
      UUID assessmentId,
      UUID versionId,
      String definitionId,
      List<String> requirementIds,
      UUID libraryVersionId,
      List<String> controlIds,
      String status,
      UUID offeredBy,
      boolean contributed,
      Boolean scopeFits,
      Boolean ageFits,
      Boolean methodFits,
      Boolean coverageFits,
      String comment,
      OffsetDateTime decidedAt,
      String withdrawalReason,
      OffsetDateTime createdAt,
      long rowVersion) {

    public Share {
      requirementIds = List.copyOf(requirementIds);
      controlIds = List.copyOf(controlIds);
    }
  }

  /** An offer to store. */
  public record NewShare(
      UUID id,
      UUID evidenceId,
      UUID evidenceVersionId,
      UUID sourceAssessmentId,
      UUID assessmentId,
      UUID versionId,
      String definitionId,
      List<String> requirementIds,
      UUID libraryVersionId,
      List<String> controlIds,
      UUID offeredBy) {

    public NewShare {
      requirementIds = List.copyOf(requirementIds);
      controlIds = List.copyOf(controlIds);
    }
  }

  /** What an assessor decided. */
  public record Decision(
      boolean accept,
      boolean scopeFits,
      boolean ageFits,
      boolean methodFits,
      boolean coverageFits,
      String comment) {}

  /** To whom a file goes on, and in whose name. */
  public record Target(UUID assessmentId, String definitionId, UUID offeredBy) {}

  /** The same file, accepted before for the same product and environment. */
  public record Known(UUID evidenceId, int versionNo, UUID assessmentId) {}

  private static final String SELECT =
      "SELECT s.*, v.version_no, v.version_no = r.current_version_no AS current, u.file_name,"
          + " v.trust_level, v.created_at AS accepted_at, u.version_id AS source_version_id,"
          + " contributed_evidence(s.tenant_id, s.evidence_version_id, :me) AS contributed"
          + " FROM evidence_share s"
          + " JOIN evidence_version v ON v.tenant_id = s.tenant_id AND v.id = s.evidence_version_id"
          + " JOIN evidence_record r ON r.tenant_id = s.tenant_id AND r.id = s.evidence_id"
          + " JOIN evidence_upload u ON u.tenant_id = v.tenant_id AND u.id = v.upload_id";

  private final TenantJdbc jdbc;

  SharedEvidenceStore(TenantJdbc jdbc) {
    this.jdbc = jdbc;
  }

  public Optional<Share> find(UUID id, UUID me) {
    return jdbc.sql(SELECT + " WHERE s.id = :id")
        .param("id", id)
        .param("me", me)
        .query((rs, n) -> share(rs))
        .optional();
  }

  /** Row-locks an offer and reads it then. */
  public Optional<Share> lock(UUID id, UUID me) {
    boolean found =
        jdbc.sql("SELECT status FROM evidence_share WHERE id = :id FOR UPDATE")
            .param("id", id)
            .query(String.class)
            .optional()
            .isPresent();
    return found ? find(id, me) : Optional.empty();
  }

  /** Offers to this version, and offers of evidence of its assessment; the latest 200. */
  public List<Share> of(UUID assessmentId, UUID versionId, UUID me) {
    return jdbc.sql(
            SELECT
                + " WHERE s.version_id = :v OR s.source_assessment_id = :a"
                + " ORDER BY s.created_at DESC, s.id LIMIT 200")
        .param("v", versionId)
        .param("a", assessmentId)
        .param("me", me)
        .query((rs, n) -> share(rs))
        .list();
  }

  /** False when the same evidence is offered or accepted there already. */
  public boolean insert(NewShare s) {
    try {
      return jdbc.sql(
                  "INSERT INTO evidence_share (id, tenant_id, evidence_id, evidence_version_id,"
                      + " source_assessment_id, assessment_id, version_id, definition_id,"
                      + " requirement_ids, library_version_id, control_ids, offered_by) VALUES (:id,"
                      + " :t, :e, :ev, :s, :a, :v, :d, CAST(:r AS text[]), :l,"
                      + " CAST(:c AS text[]), :by)"
                      + " ON CONFLICT DO NOTHING")
              .param("id", s.id())
              .param("t", TenantContextHolder.require().tenantId())
              .param("e", s.evidenceId())
              .param("ev", s.evidenceVersionId())
              .param("s", s.sourceAssessmentId())
              .param("a", s.assessmentId())
              .param("v", s.versionId())
              .param("d", s.definitionId())
              .param("r", s.requirementIds().toArray(String[]::new))
              .param("l", s.libraryVersionId())
              .param("c", s.controlIds().toArray(String[]::new))
              .param("by", s.offeredBy())
              .update()
          == 1;
    } catch (DataAccessException e) {
      throw refusal(e);
    }
  }

  /** Accepting also maps the evidence to the requirements (trigger). */
  public void decide(UUID id, Decision d, UUID by) {
    try {
      jdbc.sql(
              "UPDATE evidence_share SET status = :s, scope_fits = :sf, age_fits = :af,"
                  + " method_fits = :mf, coverage_fits = :cf, comment = :c, decided_by = :by,"
                  + " decided_at = now(), row_version = row_version + 1 WHERE id = :id")
          .param("s", d.accept() ? "accepted" : "refused")
          .param("sf", d.scopeFits())
          .param("af", d.ageFits())
          .param("mf", d.methodFits())
          .param("cf", d.coverageFits())
          .param("c", d.comment())
          .param("by", by)
          .param("id", id)
          .update();
    } catch (DataAccessException e) {
      throw refusal(e);
    }
  }

  /** Withdrawing an accepted offer also takes the mappings back while the version is open. */
  public void withdraw(UUID id, String reason, UUID by) {
    try {
      jdbc.sql(
              "UPDATE evidence_share SET status = 'withdrawn', withdrawal_reason = :r,"
                  + " withdrawn_by = :by, withdrawn_at = now(), row_version = row_version + 1"
                  + " WHERE id = :id")
          .param("r", reason)
          .param("by", by)
          .param("id", id)
          .update();
    } catch (DataAccessException e) {
      throw refusal(e);
    }
  }

  public void insertTarget(
      UUID requestId,
      UUID assessmentId,
      UUID versionId,
      String definitionId,
      List<String> requirementIds,
      UUID libraryVersionId,
      List<String> controlIds) {
    try {
      jdbc.sql(
              "INSERT INTO evidence_request_target (tenant_id, request_id, assessment_id,"
                  + " version_id, definition_id, requirement_ids, library_version_id, control_ids)"
                  + " VALUES (:t, :q, :a, :v, :d, CAST(:r AS text[]), :l, CAST(:c AS text[])) ON CONFLICT DO NOTHING")
          .param("t", TenantContextHolder.require().tenantId())
          .param("q", requestId)
          .param("a", assessmentId)
          .param("v", versionId)
          .param("d", definitionId)
          .param("r", requirementIds.toArray(String[]::new))
          .param("l", libraryVersionId)
          .param("c", controlIds.toArray(String[]::new))
          .update();
    } catch (DataAccessException e) {
      throw refusal(e);
    }
  }

  /**
   * Where an accepted file goes on to: what its request named, and where an earlier version of the
   * evidence was offered, unless that was withdrawn.
   */
  public List<Target> targets(UUID requestId, UUID evidenceId) {
    return jdbc.sql(
            "SELECT DISTINCT ON (assessment_id, definition_id) assessment_id, definition_id, by"
                + " FROM (SELECT t.assessment_id, t.definition_id, q.requested_by AS by,"
                + "     q.created_at FROM evidence_request_target t"
                + "     JOIN evidence_request q ON q.tenant_id = t.tenant_id AND q.id = t.request_id"
                + "     WHERE t.request_id = CAST(:q AS uuid)"
                + "   UNION ALL SELECT s.assessment_id, s.definition_id, s.offered_by, s.created_at"
                + "     FROM evidence_share s WHERE s.evidence_id = :e AND s.status <> 'withdrawn')"
                + " AS f ORDER BY assessment_id, definition_id, created_at DESC LIMIT 50")
        .param("q", requestId, java.sql.Types.OTHER)
        .param("e", evidenceId)
        .query((rs, n) ->
            new Target(rs.getObject(1, UUID.class), rs.getString(2), rs.getObject(3, UUID.class)))
        .list();
  }

  /**
   * Accepted evidence whose file has this fingerprint, for the product and environment of the
   * assessment; {@code onlyBy} may be null.
   */
  public Optional<Known> known(UUID assessmentId, String sha256, UUID onlyBy) {
    return jdbc.sql(
            "SELECT r.id, v.version_no, r.assessment_id FROM evidence_upload u"
                + " JOIN evidence_version v ON v.tenant_id = u.tenant_id AND v.upload_id = u.id"
                + " JOIN evidence_record r ON r.tenant_id = v.tenant_id AND r.id = v.evidence_id"
                + "   AND r.current_version_no = v.version_no"
                + " JOIN assessment a ON a.tenant_id = r.tenant_id AND a.id = r.assessment_id"
                + " JOIN assessment mine ON mine.id = :a AND mine.product_id = a.product_id"
                + "   AND mine.environment_id = a.environment_id"
                + " WHERE u.received_sha256 = :h AND u.stage = 'accepted'"
                + " AND (CAST(:by AS uuid) IS NULL OR u.uploaded_by = CAST(:by AS uuid))"
                + " ORDER BY r.assessment_id = :a DESC, v.created_at DESC LIMIT 1")
        .param("a", assessmentId)
        .param("h", sha256)
        .param("by", onlyBy, java.sql.Types.OTHER)
        .query((rs, n) ->
            new Known(rs.getObject(1, UUID.class), rs.getInt(2), rs.getObject(3, UUID.class)))
        .optional();
  }

  private static Share share(ResultSet rs) throws SQLException {
    return new Share(
        rs.getObject("id", UUID.class),
        rs.getObject("evidence_id", UUID.class),
        rs.getObject("evidence_version_id", UUID.class),
        rs.getInt("version_no"),
        rs.getBoolean("current"),
        rs.getString("file_name"),
        rs.getString("trust_level"),
        rs.getObject("accepted_at", OffsetDateTime.class),
        rs.getObject("source_assessment_id", UUID.class),
        rs.getObject("source_version_id", UUID.class),
        rs.getObject("assessment_id", UUID.class),
        rs.getObject("version_id", UUID.class),
        rs.getString("definition_id"),
        List.of((String[]) rs.getArray("requirement_ids").getArray()),
        rs.getObject("library_version_id", UUID.class),
        List.of((String[]) rs.getArray("control_ids").getArray()),
        rs.getString("status"),
        rs.getObject("offered_by", UUID.class),
        rs.getBoolean("contributed"),
        rs.getObject("scope_fits", Boolean.class),
        rs.getObject("age_fits", Boolean.class),
        rs.getObject("method_fits", Boolean.class),
        rs.getObject("coverage_fits", Boolean.class),
        rs.getString("comment"),
        rs.getObject("decided_at", OffsetDateTime.class),
        rs.getString("withdrawal_reason"),
        rs.getObject("created_at", OffsetDateTime.class),
        rs.getLong("row_version"));
  }

  private static RuntimeException refusal(DataAccessException e) {
    if (DatabaseRefusals.checkViolation(e)) {
      return ApiException.badRequest("INVALID_REQUEST", "The request is not valid");
    }
    return switch (DatabaseRefusals.reason(e).orElse("")) {
      case "version_immutable" ->
          ApiException.conflict("VERSION_IMMUTABLE", "The assessment version is closed");
      case "evidence_share_own" -> own();
      case "evidence_share_outdated" -> outdated();
      case "evidence_share_no_control" ->
          new ApiException(
              org.springframework.http.HttpStatus.UNPROCESSABLE_CONTENT,
              "NO_COMMON_CONTROL",
              "The control library in use no longer connects the two");
      default -> e;
    };
  }

  /** Nobody checks for another standard what they offered or contributed. */
  public static ApiException own() {
    return new ApiException(
        org.springframework.http.HttpStatus.FORBIDDEN,
        "SHARED_EVIDENCE_OWN",
        "Somebody else decides about evidence you offered or contributed");
  }

  public static ApiException outdated() {
    return ApiException.conflict(
        "EVIDENCE_SUPERSEDED",
        "There is a newer version of this evidence, or the assessments are no longer linked");
  }
}
