package com.psc.core.packregistry.internal.persistence;

import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * JDBC for the pack operator command, on a connection of the {@code psc_pack_admin} role (platform
 * tables; ADR-0033 §5). The caller owns the transaction.
 */
public final class OperatorStore {

  /** A registered pack version. */
  public record VersionRow(UUID id, String packId, String packVersion, String state) {}

  private final Connection c;

  public OperatorStore(Connection connection) {
    this.c = connection;
  }

  /** Serialises operator changes to one pack. */
  public void lockPack(String packId) throws SQLException {
    try (PreparedStatement s =
        c.prepareStatement("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))")) {
      s.setString(1, "pack:" + packId);
      s.executeQuery().close();
    }
  }

  public void upsertSource(String id, String standardId, String name, String status, String note)
      throws SQLException {
    update(
        "INSERT INTO standard_source (register_entry_id, standard_id, name, status, note)"
            + " VALUES (?, ?, ?, ?, ?) ON CONFLICT (register_entry_id) DO UPDATE SET"
            + " standard_id = EXCLUDED.standard_id, name = EXCLUDED.name, status = EXCLUDED.status,"
            + " note = EXCLUDED.note, synced_at = now()",
        id,
        standardId,
        name,
        status,
        note);
  }

  /** Register entries as (id, standardId, status). */
  public List<String[]> sources() throws SQLException {
    try (PreparedStatement s =
            c.prepareStatement(
                "SELECT register_entry_id, standard_id, status FROM standard_source");
        ResultSet rs = s.executeQuery()) {
      java.util.ArrayList<String[]> rows = new java.util.ArrayList<>();
      while (rs.next()) {
        rows.add(new String[] {rs.getString(1), rs.getString(2), rs.getString(3)});
      }
      return rows;
    }
  }

  /** The stored files of a version (canonical JSON text), for approval checks after install. */
  public List<String> artefacts(UUID versionId) throws SQLException {
    List<String> files = new ArrayList<>();
    try (PreparedStatement s =
        c.prepareStatement(
            "SELECT content::text FROM pack_artefact WHERE pack_version_id = ? ORDER BY path")) {
      s.setObject(1, versionId);
      try (ResultSet rs = s.executeQuery()) {
        while (rs.next()) {
          files.add(rs.getString(1));
        }
      }
    }
    return files;
  }

  public Optional<VersionRow> version(String packId, String packVersion) throws SQLException {
    try (PreparedStatement s =
        c.prepareStatement(
            "SELECT id, pack_id, pack_version, state FROM pack_version WHERE pack_id = ? AND pack_version = ?")) {
      s.setString(1, packId);
      s.setString(2, packVersion);
      try (ResultSet rs = s.executeQuery()) {
        return rs.next()
            ? Optional.of(
                new VersionRow(
                    rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getString(4)))
            : Optional.empty();
      }
    }
  }

  public void ensurePack(String packId, String standardId, String name) throws SQLException {
    update(
        "INSERT INTO compliance_pack (pack_id, standard_id, name) VALUES (?, ?, ?)"
            + " ON CONFLICT (pack_id) DO NOTHING",
        packId,
        standardId,
        name);
  }

  public void ensureRuntime(String version, String libraryDigest, String factSchemaDigest)
      throws SQLException {
    update(
        "INSERT INTO rules_runtime_version (version, library_digest, fact_schema_digest)"
            + " VALUES (?, ?, ?) ON CONFLICT (version) DO NOTHING",
        version,
        libraryDigest,
        factSchemaDigest);
  }

  /** Marks the currently published version of a pack superseded; returns how many changed. */
  public int supersedePublished(String packId) throws SQLException {
    return update(
        "UPDATE pack_version SET state = 'superseded', state_changed_at = now()"
            + " WHERE pack_id = ? AND state = 'published'",
        packId);
  }

  public void insertVersion(
      UUID id,
      String packId,
      String packVersion,
      String standardVersion,
      String sha256,
      String keyId,
      String signature,
      String manifestJson,
      String platformApi,
      String rulesRuntime,
      String operator)
      throws SQLException {
    update(
        "INSERT INTO pack_version (id, pack_id, pack_version, state, standard_version, bundle_sha256,"
            + " signing_key_id, signature, manifest, platform_api_range, rules_runtime_range, installed_by)"
            + " VALUES (?, ?, ?, 'published', ?, ?, ?, ?, CAST(? AS jsonb), ?, ?, ?)",
        id,
        packId,
        packVersion,
        standardVersion,
        sha256,
        keyId,
        signature,
        manifestJson,
        platformApi,
        rulesRuntime,
        operator);
  }

  public void insertArtefact(UUID versionId, String path, String kind, String json)
      throws SQLException {
    update(
        "INSERT INTO pack_artefact (pack_version_id, path, kind, content) VALUES (?, ?, ?, CAST(? AS jsonb))",
        versionId,
        path,
        kind,
        json);
  }

  public void insertRequirement(
      UUID versionId,
      String requirementId,
      String parentId,
      int level,
      String title,
      boolean critical,
      boolean assessable,
      int ordinal)
      throws SQLException {
    update(
        "INSERT INTO requirement (pack_version_id, requirement_id, parent_id, level, short_title,"
            + " critical, assessable, ordinal) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
        versionId,
        requirementId,
        parentId,
        level,
        title,
        critical,
        assessable,
        ordinal);
  }

  public void insertProcedure(
      UUID versionId, String procedureId, String requirementId, String[] types)
      throws SQLException {
    update(
        "INSERT INTO testing_procedure (pack_version_id, procedure_id, requirement_id, procedure_types)"
            + " VALUES (?, ?, ?, ?)",
        versionId,
        procedureId,
        requirementId,
        types);
  }

  public void insertRule(
      UUID versionId,
      String ruleId,
      String ruleVersion,
      String ruleType,
      String[] requirementIds,
      String runtimeRange,
      String json)
      throws SQLException {
    update(
        "INSERT INTO rule_version (id, pack_version_id, rule_id, rule_version, rule_type,"
            + " requirement_ids, rules_runtime_range, definition) VALUES (?, ?, ?, ?, ?, ?, ?, CAST(? AS jsonb))",
        UUID.randomUUID(),
        versionId,
        ruleId,
        ruleVersion,
        ruleType,
        requirementIds,
        runtimeRange,
        json);
  }

  public boolean setState(UUID versionId, List<String> from, String to) throws SQLException {
    return update(
            "UPDATE pack_version SET state = ?, state_changed_at = now() WHERE id = ? AND state = ANY(?)",
            to,
            versionId,
            from.toArray(String[]::new))
        > 0;
  }

  /**
   * Inserts the advisory and, in the same transaction, a review task for every open assessment
   * version pinned to the pack version (FR-PACK-10) through the narrow definer function. Returns
   * the number of tasks created.
   */
  public int insertAdvisory(
      UUID versionId, String severity, String description, String[] affected, String operator)
      throws SQLException {
    UUID advisoryId = UUID.randomUUID();
    update(
        "INSERT INTO pack_advisory (id, pack_version_id, severity, description, affected_requirement_ids,"
            + " raised_by) VALUES (?, ?, ?, ?, ?, ?)",
        advisoryId,
        versionId,
        severity,
        description,
        affected,
        operator);
    try (PreparedStatement s = c.prepareStatement("SELECT create_advisory_review_tasks(?)")) {
      s.setObject(1, advisoryId);
      try (ResultSet rs = s.executeQuery()) {
        rs.next();
        return rs.getInt(1);
      }
    }
  }

  public boolean tenantExists(UUID tenantId) throws SQLException {
    try (PreparedStatement s = c.prepareStatement("SELECT pack_operator_tenant_exists(?)")) {
      s.setObject(1, tenantId);
      try (ResultSet rs = s.executeQuery()) {
        return rs.next() && rs.getBoolean(1);
      }
    }
  }

  /** Highest installed version of a pack (for the no-downgrade rule). */
  public List<String> installedVersions(String packId) throws SQLException {
    try (PreparedStatement s =
        c.prepareStatement("SELECT pack_version FROM pack_version WHERE pack_id = ?")) {
      s.setString(1, packId);
      try (ResultSet rs = s.executeQuery()) {
        java.util.ArrayList<String> versions = new java.util.ArrayList<>();
        while (rs.next()) {
          versions.add(rs.getString(1));
        }
        return versions;
      }
    }
  }

  /** Library and fact-schema digests registered for a runtime version, if any. */
  public Optional<String[]> runtimeDigests(String version) throws SQLException {
    try (PreparedStatement s =
        c.prepareStatement(
            "SELECT library_digest, fact_schema_digest FROM rules_runtime_version WHERE version = ?")) {
      s.setString(1, version);
      try (ResultSet rs = s.executeQuery()) {
        return rs.next()
            ? Optional.of(new String[] {rs.getString(1), rs.getString(2)})
            : Optional.empty();
      }
    }
  }

  /** Marks register entries not present in the synced file as blocked (review 1.4 L6). */
  public int blockMissingSources(String[] presentIds) throws SQLException {
    return update(
        "UPDATE standard_source SET status = 'blocked', note = 'removed from the register file',"
            + " synced_at = now() WHERE NOT (register_entry_id = ANY(?)) AND status <> 'blocked'",
        (Object) presentIds);
  }

  public boolean packExists(String packId) throws SQLException {
    try (PreparedStatement s =
        c.prepareStatement("SELECT 1 FROM compliance_pack WHERE pack_id = ?")) {
      s.setString(1, packId);
      try (ResultSet rs = s.executeQuery()) {
        return rs.next();
      }
    }
  }

  public int entitle(UUID tenantId, String packId, String operator) throws SQLException {
    return update(
        "INSERT INTO pack_entitlement (tenant_id, pack_id, granted_by) VALUES (?, ?, ?)"
            + " ON CONFLICT (tenant_id, pack_id) DO NOTHING",
        tenantId,
        packId,
        operator);
  }

  public int revoke(UUID tenantId, String packId) throws SQLException {
    return update(
        "DELETE FROM pack_entitlement WHERE tenant_id = ? AND pack_id = ?", tenantId, packId);
  }

  public void audit(String action, String outcome, String detailsJson) throws SQLException {
    try (PreparedStatement s =
        c.prepareStatement("SELECT record_pack_operator_audit(?, ?, CAST(? AS jsonb))")) {
      s.setString(1, action);
      s.setString(2, outcome);
      s.setString(3, detailsJson);
      s.executeQuery().close();
    }
  }

  private int update(String sql, Object... args) throws SQLException {
    try (PreparedStatement s = c.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        if (args[i] instanceof String[] array) {
          Array a = c.createArrayOf("text", array);
          s.setArray(i + 1, a);
        } else {
          s.setObject(i + 1, args[i]);
        }
      }
      return s.executeUpdate();
    }
  }
}
