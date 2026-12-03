package com.psc.core.packregistry.internal.persistence;

import com.psc.core.shared.persistence.TenantJdbc;
import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * Reads, as {@code psc_app}, everything stored for one pack version, for the re-verification before
 * use (ADR-0033 amendment 2). JSON columns are returned as text.
 */
@Component
public class PackIntegrityQueries {

  /** The version row with its pack's derived columns. */
  public record StoredVersion(
      String packId,
      String packVersion,
      String standardVersion,
      String platformApi,
      String rulesRuntime,
      String manifest,
      String bundleSha256,
      String signingKeyId,
      String signature) {}

  public record StoredArtefact(String path, String kind, String content) {}

  public record StoredRequirement(
      String requirementId,
      String parentId,
      int level,
      String shortTitle,
      boolean critical,
      boolean assessable,
      int ordinal) {}

  public record StoredProcedure(String procedureId, String requirementId, List<String> types) {}

  public record StoredRule(
      String ruleId,
      String ruleVersion,
      String ruleType,
      List<String> requirementIds,
      String rulesRuntime,
      String definition) {}

  private final TenantJdbc jdbc;

  PackIntegrityQueries(TenantJdbc jdbc) {
    this.jdbc = jdbc;
  }

  public Optional<StoredVersion> version(UUID versionId) {
    return jdbc.sql(
            "SELECT v.pack_id, v.pack_version, v.standard_version, v.platform_api_range,"
                + " v.rules_runtime_range, v.manifest::text, v.bundle_sha256, v.signing_key_id,"
                + " v.signature FROM pack_version v WHERE v.id = :id")
        .param("id", versionId)
        .query((rs, n) ->
            new StoredVersion(
                rs.getString(1),
                rs.getString(2),
                rs.getString(3),
                rs.getString(4),
                rs.getString(5),
                rs.getString(6),
                rs.getString(7),
                rs.getString(8),
                rs.getString(9)))
        .optional();
  }

  public List<StoredArtefact> artefacts(UUID versionId) {
    return jdbc.sql(
            "SELECT path, kind, content::text FROM pack_artefact WHERE pack_version_id = :id"
                + " ORDER BY path")
        .param("id", versionId)
        .query((rs, n) -> new StoredArtefact(rs.getString(1), rs.getString(2), rs.getString(3)))
        .list();
  }

  public List<StoredRequirement> requirements(UUID versionId) {
    return jdbc.sql(
            "SELECT requirement_id, parent_id, level, short_title, critical, assessable, ordinal"
                + " FROM requirement WHERE pack_version_id = :id")
        .param("id", versionId)
        .query((rs, n) ->
            new StoredRequirement(
                rs.getString(1),
                rs.getString(2),
                rs.getInt(3),
                rs.getString(4),
                rs.getBoolean(5),
                rs.getBoolean(6),
                rs.getInt(7)))
        .list();
  }

  public List<StoredProcedure> procedures(UUID versionId) {
    return jdbc.sql(
            "SELECT procedure_id, requirement_id, procedure_types FROM testing_procedure"
                + " WHERE pack_version_id = :id")
        .param("id", versionId)
        .query((rs, n) -> new StoredProcedure(rs.getString(1), rs.getString(2), strings(rs, 3)))
        .list();
  }

  public List<StoredRule> rules(UUID versionId) {
    return jdbc.sql(
            "SELECT rule_id, rule_version, rule_type, requirement_ids, rules_runtime_range,"
                + " definition::text FROM rule_version WHERE pack_version_id = :id")
        .param("id", versionId)
        .query((rs, n) ->
            new StoredRule(
                rs.getString(1),
                rs.getString(2),
                rs.getString(3),
                strings(rs, 4),
                rs.getString(5),
                rs.getString(6)))
        .list();
  }

  private static List<String> strings(ResultSet rs, int column) throws SQLException {
    Array array = rs.getArray(column);
    return array == null ? List.of() : Arrays.asList((String[]) array.getArray());
  }
}
