package com.psc.core.evidence.internal.persistence;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Reads evidence provenance facts through {@code evidence_provenance_facts} (V24), as the {@code
 * psc_provenance_verifier} role, one keyset page (on the version id) at a time. Identifiers,
 * metadata and an allow-listed copy of the provenance object only: the definer returns no file
 * name, object key or content.
 */
public final class ProvenanceFactsReader {

  /** Rows per call; the definer caps it at 1000. */
  public static final int PAGE = 500;

  /** One evidence version's facts. Strings may be null where the column is. */
  public record Facts(
      UUID versionId,
      UUID tenantId,
      UUID evidenceId,
      int versionNo,
      String integritySha256,
      String classification,
      String trustLevel,
      String collectionMethod,
      UUID collectedBy,
      String provenanceJson,
      UUID uploadId,
      Boolean uploadSameTenant,
      String uploadStage,
      UUID uploadEvidenceId,
      String uploadReceivedSha256,
      String uploadScannerVersion,
      String uploadParserVersion,
      String uploadDlpRulesetVersion,
      long mappings) {}

  private final Connection connection;

  public ProvenanceFactsReader(Connection connection) {
    this.connection = connection;
  }

  /** The next page after the previous page's last row (by version id); null = the first page. */
  public List<Facts> page(Facts after) throws SQLException {
    List<Facts> rows = new ArrayList<>();
    try (PreparedStatement s =
        connection.prepareStatement(
            "SELECT version_id, tenant_id, evidence_id, version_no, integrity_sha256,"
                + " classification, trust_level, collection_method, collected_by,"
                + " provenance::text AS provenance, upload_id, upload_same_tenant, upload_stage,"
                + " upload_evidence_id, upload_received_sha256, upload_scanner_version,"
                + " upload_parser_version, upload_dlp_ruleset_version, mappings"
                + " FROM psc.evidence_provenance_facts(?, ?)")) {
      s.setObject(1, after == null ? null : after.versionId());
      s.setInt(2, PAGE);
      try (ResultSet rs = s.executeQuery()) {
        while (rs.next()) {
          rows.add(
              new Facts(
                  rs.getObject("version_id", UUID.class),
                  rs.getObject("tenant_id", UUID.class),
                  rs.getObject("evidence_id", UUID.class),
                  rs.getInt("version_no"),
                  rs.getString("integrity_sha256"),
                  rs.getString("classification"),
                  rs.getString("trust_level"),
                  rs.getString("collection_method"),
                  rs.getObject("collected_by", UUID.class),
                  rs.getString("provenance"),
                  rs.getObject("upload_id", UUID.class),
                  rs.getObject("upload_same_tenant", Boolean.class),
                  rs.getString("upload_stage"),
                  rs.getObject("upload_evidence_id", UUID.class),
                  rs.getString("upload_received_sha256"),
                  rs.getString("upload_scanner_version"),
                  rs.getString("upload_parser_version"),
                  rs.getString("upload_dlp_ruleset_version"),
                  rs.getLong("mappings")));
        }
      }
    }
    return rows;
  }
}
