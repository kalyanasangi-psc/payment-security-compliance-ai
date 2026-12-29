package com.psc.core.evidence.internal.persistence;

import com.psc.core.shared.persistence.DatabaseRefusals;
import com.psc.core.shared.persistence.TenantJdbc;
import com.psc.core.shared.security.TenantContextHolder;
import com.psc.core.shared.web.ApiException;
import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;

/**
 * Evidence tables (V11). Every statement runs in the bound tenant under RLS; the database enforces
 * one-time stage transitions and immutability independently of this class.
 */
@Component
public class EvidenceStore {

  /** An upload row. */
  public record Upload(
      UUID id,
      UUID assessmentId,
      UUID versionId,
      List<String> requirementIds,
      UUID uploadedBy,
      String fileName,
      String contentType,
      long sizeBytes,
      String objectKey,
      String stage,
      OffsetDateTime receivedAt,
      String receivedSha256,
      Long receivedSizeBytes,
      String scannerVersion,
      String parserVersion,
      String dlpRulesetVersion,
      UUID evidenceId,
      String rejectionStage,
      String rejectionReason,
      String originalSha256,
      String failureReason,
      String intermediateSha256,
      UUID evidenceRequestId) {

    public Upload {
      requirementIds = List.copyOf(requirementIds);
    }
  }

  /** A new upload. */
  public record NewUpload(
      UUID id,
      UUID assessmentId,
      UUID versionId,
      List<String> requirementIds,
      UUID uploadedBy,
      String fileName,
      String contentType,
      long sizeBytes,
      String objectKey,
      UUID evidenceRequestId) {

    public NewUpload {
      requirementIds = List.copyOf(requirementIds);
    }
  }

  /** A new immutable evidence version. */
  public record NewVersion(
      UUID id,
      UUID evidenceId,
      int versionNo,
      UUID uploadId,
      String objectKey,
      String integritySha256,
      String classification,
      String trustLevel,
      String collectionMethod,
      UUID collectedBy,
      String provenanceJson) {}

  /** The current version of a record. */
  public record CurrentVersion(
      UUID evidenceId,
      UUID assessmentId,
      UUID versionId,
      int versionNo,
      String provenanceJson,
      OffsetDateTime createdAt) {}

  /** What an accepted upload's evidence version recorded (for replay comparison). */
  public record StoredVersion(
      String objectKey, String integritySha256, String classification, String provenanceJson) {}

  /** One mapped requirement of an evidence version. */
  public record Mapping(UUID versionId, String requirementId) {}

  /** One accepted evidence version mapped to a requirement (for evidence facts). */
  public record Support(UUID evidenceId, boolean current, String trustLevel, UUID collectedBy) {}

  private static final String UPLOAD_COLUMNS =
      "SELECT id, assessment_id, version_id, requirement_ids, uploaded_by, file_name, content_type,"
          + " size_bytes, object_key, stage, received_at, received_sha256, received_size_bytes,"
          + " scanner_version, parser_version, dlp_ruleset_version, evidence_id, rejection_stage,"
          + " rejection_reason, original_sha256, failure_reason, intermediate_sha256,"
          + " evidence_request_id FROM evidence_upload";

  private final TenantJdbc jdbc;

  EvidenceStore(TenantJdbc jdbc) {
    this.jdbc = jdbc;
  }

  /**
   * Within a quarter of an hour. A form is valid as long again, so that no file can arrive for an
   * upload that no longer counts as stored evidence ({@link #storedBytes}).
   */
  public boolean mayReceiveFile(UUID uploadId) {
    return jdbc.sql(
            "SELECT created_at > now() - interval '15 minutes' FROM evidence_upload WHERE id = :id")
        .param("id", uploadId)
        .query(Boolean.class)
        .single();
  }

  /** Uploads of this person for which a file may still arrive. */
  public int awaited(UUID userId) {
    return jdbc.sql(
            "SELECT count(*) FROM evidence_upload WHERE uploaded_by = :u AND stage = 'created'"
                + " AND created_at > now() - interval '30 minutes'")
        .param("u", userId)
        .query(Integer.class)
        .single();
  }

  /** Bytes of the tenant's files that are kept, are being checked or may still arrive. */
  public long storedBytes() {
    return jdbc.sql(
            "SELECT coalesce(sum(coalesce(received_size_bytes, size_bytes)), 0) FROM evidence_upload"
                + " WHERE stage NOT IN ('rejected', 'failed', 'created')"
                + " OR (stage = 'created' AND created_at > now() - interval '30 minutes')")
        .query(Long.class)
        .single();
  }

  public void insertUpload(NewUpload u) {
    guarded(() ->
        jdbc.sql(
                "INSERT INTO evidence_upload (id, tenant_id, assessment_id, version_id,"
                    + " requirement_ids, uploaded_by, file_name, content_type, size_bytes,"
                    + " object_key, stage, evidence_request_id) VALUES (:id, :t, :a, :v,"
                    + " CAST(:r AS text[]), :by, :fn, :ct, :sz, :k, 'created', :q)")
            .param("id", u.id())
            .param("t", TenantContextHolder.require().tenantId())
            .param("a", u.assessmentId())
            .param("v", u.versionId())
            .param("r", u.requirementIds().toArray(String[]::new))
            .param("by", u.uploadedBy())
            .param("fn", u.fileName())
            .param("ct", u.contentType())
            .param("sz", u.sizeBytes())
            .param("k", u.objectKey())
            .param("q", u.evidenceRequestId(), java.sql.Types.OTHER)
            .update());
  }

  /** An upload as the list of an assessment shows it. */
  public record ListedUpload(
      UUID id,
      List<String> requirementIds,
      UUID uploadedBy,
      String fileName,
      String contentType,
      long sizeBytes,
      String stage,
      UUID evidenceId,
      String reason,
      OffsetDateTime createdAt) {

    public ListedUpload {
      requirementIds = List.copyOf(requirementIds);
    }
  }

  /**
   * Uploads of an assessment, newest first, after the given row (null = the first page). With
   * {@code onlyBy}, only what this user uploaded.
   */
  public List<ListedUpload> uploads(
      UUID assessmentId, UUID onlyBy, OffsetDateTime beforeTime, UUID beforeId, int limit) {
    return jdbc.sql(
            "SELECT id, requirement_ids, uploaded_by, file_name, content_type, size_bytes, stage,"
                + " evidence_id, coalesce(rejection_reason, failure_reason) AS reason, created_at"
                + " FROM evidence_upload WHERE assessment_id = :a"
                + " AND (CAST(:by AS uuid) IS NULL OR uploaded_by = CAST(:by AS uuid))"
                + " AND (CAST(:bt AS timestamptz) IS NULL"
                + "   OR (created_at, id) < (CAST(:bt AS timestamptz), CAST(:bi AS uuid)))"
                + " ORDER BY created_at DESC, id DESC LIMIT :n")
        .param("a", assessmentId)
        .param("by", onlyBy, Types.OTHER)
        .param("bt", beforeTime, Types.TIMESTAMP_WITH_TIMEZONE)
        .param("bi", beforeId, Types.OTHER)
        .param("n", limit)
        .query((rs, n) ->
            new ListedUpload(
                rs.getObject("id", UUID.class),
                List.of((String[]) rs.getArray("requirement_ids").getArray()),
                rs.getObject("uploaded_by", UUID.class),
                rs.getString("file_name"),
                rs.getString("content_type"),
                rs.getLong("size_bytes"),
                rs.getString("stage"),
                rs.getObject("evidence_id", UUID.class),
                rs.getString("reason"),
                rs.getObject("created_at", OffsetDateTime.class)))
        .list();
  }

  public Optional<Upload> findUpload(UUID uploadId) {
    return jdbc.sql(UPLOAD_COLUMNS + " WHERE id = :id")
        .param("id", uploadId)
        .query((rs, n) -> upload(rs))
        .optional();
  }

  public List<Upload> findUploads(Collection<UUID> ids) {
    return jdbc.sql(UPLOAD_COLUMNS + " WHERE id = ANY(CAST(:ids AS uuid[]))")
        .param("ids", ids.toArray(UUID[]::new))
        .query((rs, n) -> upload(rs))
        .list();
  }

  /** Reads and row-locks an upload (serialises concurrent stage calls). */
  public Optional<Upload> lockUpload(UUID uploadId) {
    return jdbc.sql(UPLOAD_COLUMNS + " WHERE id = :id FOR UPDATE")
        .param("id", uploadId)
        .query((rs, n) -> upload(rs))
        .optional();
  }

  public void markReceived(UUID uploadId, String sha256, long sizeBytes) {
    guarded(() ->
        jdbc.sql(
                "UPDATE evidence_upload SET stage = 'received', received_at = now(),"
                    + " received_sha256 = :h, received_size_bytes = :s WHERE id = :id")
            .param("id", uploadId)
            .param("h", sha256)
            .param("s", sizeBytes)
            .update());
  }

  public void markScanned(UUID uploadId, String scannerVersion) {
    guarded(() ->
        jdbc.sql(
                "UPDATE evidence_upload SET stage = 'scanned', scanned_at = now(),"
                    + " scanner_version = :sv WHERE id = :id")
            .param("id", uploadId)
            .param("sv", scannerVersion)
            .update());
  }

  /** Records the scanner version and rejects at the scan stage in one write. */
  public void markScanRejected(
      UUID uploadId, String scannerVersion, String reason, String originalSha256) {
    guarded(() ->
        jdbc.sql(
                "UPDATE evidence_upload SET stage = 'rejected', scanned_at = now(),"
                    + " scanner_version = :sv, rejected_at = now(), rejection_stage = 'scan',"
                    + " rejection_reason = :r, original_sha256 = :h, file_name = NULL"
                    + " WHERE id = :id")
            .param("id", uploadId)
            .param("sv", scannerVersion)
            .param("r", reason)
            .param("h", originalSha256)
            .update());
  }

  public void markParsed(UUID uploadId, String parserVersion, String intermediateSha256) {
    guarded(() ->
        jdbc.sql(
                "UPDATE evidence_upload SET stage = 'parsed', parsed_at = now(),"
                    + " parser_version = :pv, intermediate_sha256 = :ih WHERE id = :id")
            .param("id", uploadId)
            .param("pv", parserVersion)
            .param("ih", intermediateSha256)
            .update());
  }

  public void markAccepted(UUID uploadId, String rulesetVersion, UUID evidenceId) {
    guarded(() ->
        jdbc.sql(
                "UPDATE evidence_upload SET stage = 'accepted', accepted_at = now(),"
                    + " dlp_ruleset_version = :rv, evidence_id = :e WHERE id = :id")
            .param("id", uploadId)
            .param("rv", rulesetVersion)
            .param("e", evidenceId)
            .update());
  }

  public void markRejected(
      UUID uploadId, String rejectionStage, String reason, String originalSha256) {
    guarded(() ->
        jdbc.sql(
                "UPDATE evidence_upload SET stage = 'rejected', rejected_at = now(),"
                    + " rejection_stage = :st, rejection_reason = :r, original_sha256 = :h,"
                    + " file_name = NULL WHERE id = :id")
            .param("id", uploadId)
            .param("st", rejectionStage)
            .param("r", reason)
            .param("h", originalSha256)
            .update());
  }

  public void markFailed(UUID uploadId, String reason) {
    guarded(() ->
        jdbc.sql(
                "UPDATE evidence_upload SET stage = 'failed', failed_at = now(),"
                    + " failure_reason = :r WHERE id = :id")
            .param("id", uploadId)
            .param("r", reason)
            .update());
  }

  public void insertRecord(UUID evidenceId, UUID assessmentId) {
    guarded(() ->
        jdbc.sql(
                "INSERT INTO evidence_record (id, tenant_id, assessment_id, current_version_no)"
                    + " VALUES (:id, :t, :a, 1)")
            .param("id", evidenceId)
            .param("t", TenantContextHolder.require().tenantId())
            .param("a", assessmentId)
            .update());
  }

  public void insertVersion(NewVersion v) {
    guarded(() ->
        jdbc.sql(
                "INSERT INTO evidence_version (id, tenant_id, evidence_id, version_no, upload_id,"
                    + " object_key, integrity_sha256, classification, trust_level,"
                    + " collection_method, collected_by, provenance) VALUES (:id, :t, :e, :n, :u,"
                    + " :k, :h, :c, :tl, :cm, :by, CAST(:p AS jsonb))")
            .param("id", v.id())
            .param("t", TenantContextHolder.require().tenantId())
            .param("e", v.evidenceId())
            .param("n", v.versionNo())
            .param("u", v.uploadId())
            .param("k", v.objectKey())
            .param("h", v.integritySha256())
            .param("c", v.classification())
            .param("tl", v.trustLevel())
            .param("cm", v.collectionMethod())
            .param("by", v.collectedBy())
            .param("p", v.provenanceJson())
            .update());
  }

  public void insertMapping(UUID evidenceVersionId, UUID versionId, String requirementId) {
    guarded(() ->
        jdbc.sql(
                "INSERT INTO evidence_mapping (id, tenant_id, evidence_version_id, version_id,"
                    + " requirement_id) VALUES (:id, :t, :ev, :v, :r)")
            .param("id", UUID.randomUUID())
            .param("t", TenantContextHolder.require().tenantId())
            .param("ev", evidenceVersionId)
            .param("v", versionId)
            .param("r", requirementId)
            .update());
  }

  public Optional<CurrentVersion> current(UUID evidenceId) {
    return jdbc.sql(
            "SELECT r.id, r.assessment_id, v.id AS version_id, v.version_no,"
                + " v.provenance::text AS provenance, v.created_at FROM evidence_record r"
                + " JOIN evidence_version v ON v.tenant_id = r.tenant_id"
                + " AND v.evidence_id = r.id AND v.version_no = r.current_version_no"
                + " WHERE r.id = :id")
        .param("id", evidenceId)
        .query((rs, n) ->
            new CurrentVersion(
                rs.getObject("id", UUID.class),
                rs.getObject("assessment_id", UUID.class),
                rs.getObject("version_id", UUID.class),
                rs.getInt("version_no"),
                rs.getString("provenance"),
                rs.getObject("created_at", OffsetDateTime.class)))
        .optional();
  }

  public Optional<StoredVersion> versionOfUpload(UUID uploadId) {
    return jdbc.sql(
            "SELECT object_key, integrity_sha256, classification, provenance::text AS provenance"
                + " FROM evidence_version WHERE upload_id = :u")
        .param("u", uploadId)
        .query((rs, n) ->
            new StoredVersion(
                rs.getString("object_key"),
                rs.getString("integrity_sha256"),
                rs.getString("classification"),
                rs.getString("provenance")))
        .optional();
  }

  public List<Mapping> mappings(UUID evidenceVersionId) {
    return jdbc.sql(
            "SELECT version_id, requirement_id FROM evidence_mapping"
                + " WHERE evidence_version_id = :ev ORDER BY requirement_id")
        .param("ev", evidenceVersionId)
        .query((rs, n) ->
            new Mapping(rs.getObject("version_id", UUID.class), rs.getString("requirement_id")))
        .list();
  }

  /** Accepted evidence versions mapped to the requirement on the assessment version. */
  public List<Support> support(UUID versionId, String requirementId) {
    return jdbc.sql(
            "SELECT v.evidence_id, v.version_no = r.current_version_no AS current, v.trust_level,"
                + " v.collected_by FROM evidence_mapping m"
                + " JOIN evidence_version v ON v.tenant_id = m.tenant_id"
                + "   AND v.id = m.evidence_version_id"
                + " JOIN evidence_record r ON r.tenant_id = v.tenant_id AND r.id = v.evidence_id"
                + " WHERE m.version_id = :v AND m.requirement_id = :r"
                + " ORDER BY v.evidence_id, v.version_no")
        .param("v", versionId)
        .param("r", requirementId)
        .query((rs, n) ->
            new Support(
                rs.getObject("evidence_id", UUID.class),
                rs.getBoolean("current"),
                rs.getString("trust_level"),
                rs.getObject("collected_by", UUID.class)))
        .list();
  }

  /** Maps database guard refusals to stable conflicts (never a 500). */
  private static <T> T guarded(Supplier<T> write) {
    try {
      return write.get();
    } catch (DataAccessException e) {
      if (DatabaseRefusals.checkViolation(e)) {
        throw ApiException.badRequest("INVALID_REQUEST", "The request is not valid");
      }
      String reason = DatabaseRefusals.reason(e).orElseThrow(() -> e);
      throw switch (reason) {
        case "version_immutable" ->
            ApiException.conflict("VERSION_IMMUTABLE", "The assessment version is closed");
        case "evidence_request_mismatch" ->
            ApiException.conflict("REQUEST_CHANGED", "The evidence request changed; load it again");
        case "upload_stage_order",
            "upload_terminal",
            "upload_identity_immutable",
            "evidence_upload_mismatch" ->
            ApiException.conflict("UPLOAD_STAGE_REFUSED", "The upload stage cannot change so");
        default -> e;
      };
    }
  }

  private static Upload upload(ResultSet rs) throws SQLException {
    Array ids = rs.getArray("requirement_ids");
    String[] requirementIds = (String[]) ids.getArray();
    long receivedSize = rs.getLong("received_size_bytes");
    Long received = rs.wasNull() ? null : receivedSize;
    return new Upload(
        rs.getObject("id", UUID.class),
        rs.getObject("assessment_id", UUID.class),
        rs.getObject("version_id", UUID.class),
        List.of(requirementIds),
        rs.getObject("uploaded_by", UUID.class),
        rs.getString("file_name"),
        rs.getString("content_type"),
        rs.getLong("size_bytes"),
        rs.getString("object_key"),
        rs.getString("stage"),
        rs.getObject("received_at", OffsetDateTime.class),
        rs.getString("received_sha256"),
        received,
        rs.getString("scanner_version"),
        rs.getString("parser_version"),
        rs.getString("dlp_ruleset_version"),
        rs.getObject("evidence_id", UUID.class),
        rs.getString("rejection_stage"),
        rs.getString("rejection_reason"),
        rs.getString("original_sha256"),
        rs.getString("failure_reason"),
        rs.getString("intermediate_sha256"),
        rs.getObject("evidence_request_id", UUID.class));
  }
}
