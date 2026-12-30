package com.psc.core.packregistry.internal.persistence;

import com.psc.pack.validate.PackValidator;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

/**
 * JDBC for the pack operator, on a connection of the {@code psc_pack_admin} role (dev/test command;
 * direct table writes) or, gated, of {@code psc_admin} (admin listener): then every write goes
 * through a definer function that needs a write grant of the current transaction ({@link
 * #beginWrite}, {@link #beginAction}; ADR-0034 amendment 2). The caller owns the transaction.
 */
public final class OperatorStore {

  /** A registered pack version. */
  public record VersionRow(UUID id, String packId, String packVersion, String state) {}

  private final Connection c;
  private final boolean gated;

  public OperatorStore(Connection connection) {
    this(connection, false);
  }

  public OperatorStore(Connection connection, boolean gated) {
    this.c = connection;
    this.gated = gated;
  }

  /**
   * Write grant for a pending two-person pack request (install or withdrawal) and its decider; the
   * gated write that completes the action closes the request with {@code rationale}.
   */
  public void beginWrite(UUID requestId, String kind, UUID operatorId, String rationale)
      throws SQLException {
    call("SELECT admin_begin_pack_write(?, ?, ?, ?)", requestId, kind, operatorId, rationale);
  }

  /** Write grant for a single-operator step-up action. */
  public void beginAction(UUID operatorId, String action, String packId, String packVersion)
      throws SQLException {
    call("SELECT admin_begin_pack_action(?, ?, ?, ?)", operatorId, action, packId, packVersion);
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
    if (gated) {
      call("SELECT admin_pack_upsert_source(?, ?, ?, ?, ?)", id, standardId, name, status, note);
      return;
    }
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
    if (gated) {
      call("SELECT admin_pack_ensure_pack(?, ?, ?)", packId, standardId, name);
      return;
    }
    update(
        "INSERT INTO compliance_pack (pack_id, standard_id, name) VALUES (?, ?, ?)"
            + " ON CONFLICT (pack_id) DO NOTHING",
        packId,
        standardId,
        name);
  }

  public void ensureRuntime(String version, String libraryDigest, String factSchemaDigest)
      throws SQLException {
    if (gated) {
      call("SELECT admin_pack_ensure_runtime(?, ?, ?)", version, libraryDigest, factSchemaDigest);
      return;
    }
    update(
        "INSERT INTO rules_runtime_version (version, library_digest, fact_schema_digest)"
            + " VALUES (?, ?, ?) ON CONFLICT (version) DO NOTHING",
        version,
        libraryDigest,
        factSchemaDigest);
  }

  /** Marks the currently published version of a pack superseded; returns how many changed. */
  public int supersedePublished(String packId) throws SQLException {
    if (gated) {
      return queryInt("SELECT admin_pack_supersede(?)", packId);
    }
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
    if (gated) {
      call(
          "SELECT admin_pack_insert_version(?, ?, ?, ?, ?, ?, ?, CAST(? AS jsonb), ?, ?)",
          id,
          packId,
          packVersion,
          standardVersion,
          sha256,
          keyId,
          signature,
          manifestJson,
          platformApi,
          rulesRuntime);
      return;
    }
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
    if (gated) {
      call(
          "SELECT admin_pack_insert_artefact(?, ?, ?, CAST(? AS jsonb))",
          versionId,
          path,
          kind,
          json);
      return;
    }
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
    if (gated) {
      call(
          "SELECT admin_pack_insert_requirement(?, ?, ?, ?, ?, ?, ?, ?)",
          versionId,
          requirementId,
          parentId,
          level,
          title,
          critical,
          assessable,
          ordinal);
      return;
    }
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
    if (gated) {
      call(
          "SELECT admin_pack_insert_procedure(?, ?, ?, ?)",
          versionId,
          procedureId,
          requirementId,
          types);
      return;
    }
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
    if (gated) {
      call(
          "SELECT admin_pack_insert_rule(?, ?, ?, ?, ?, ?, CAST(? AS jsonb))",
          versionId,
          ruleId,
          ruleVersion,
          ruleType,
          requirementIds,
          runtimeRange,
          json);
      return;
    }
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

  /** The assessable requirements of every installed pack version, by pack and version. */
  public Map<String, Map<String, Set<String>>> assessableRequirements() throws SQLException {
    Map<String, Map<String, Set<String>>> packs = new TreeMap<>();
    try (PreparedStatement s =
            c.prepareStatement(
                "SELECT v.pack_id, v.pack_version, r.requirement_id FROM pack_version v"
                    + " JOIN requirement r ON r.pack_version_id = v.id AND r.assessable"
                    + " WHERE v.state <> 'withdrawn'");
        ResultSet rs = s.executeQuery()) {
      while (rs.next()) {
        packs
            .computeIfAbsent(rs.getString(1), k -> new TreeMap<>())
            .computeIfAbsent(rs.getString(2), k -> new TreeSet<>())
            .add(rs.getString(3));
      }
    }
    return packs;
  }

  public List<String> controlLibraryVersions(String libraryId) throws SQLException {
    try (PreparedStatement s =
        c.prepareStatement(
            "SELECT library_version FROM control_library_version WHERE library_id = ?")) {
      s.setString(1, libraryId);
      try (ResultSet rs = s.executeQuery()) {
        List<String> versions = new ArrayList<>();
        while (rs.next()) {
          versions.add(rs.getString(1));
        }
        return versions;
      }
    }
  }

  /** Stores a checked control library, which takes the place of the one in use. */
  public void insertControlLibrary(JsonNode library, String sha256, String operator)
      throws SQLException {
    if (gated) {
      throw new SQLException("the control library is installed by the local command only");
    }
    List<String> approvers = new ArrayList<>();
    library
        .at("/approval/approvers")
        .forEach(a ->
            approvers.add(PackValidator.canonicalPrincipal(a.path("principalId").asString(""))));
    update("UPDATE control_library_version SET state = 'superseded' WHERE state = 'published'");
    UUID id = UUID.randomUUID();
    update(
        "INSERT INTO control_library_version (id, library_id, library_version, name, sample, sha256,"
            + " authored_by, approvers, installed_by) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
        id,
        library.path("libraryId").asString(""),
        library.path("libraryVersion").asString(""),
        library.path("name").asString(""),
        library.path("sample").asBoolean(true),
        sha256,
        PackValidator.canonicalPrincipal(library.at("/approval/authoredBy").asString("")),
        approvers.toArray(String[]::new),
        operator);
    for (JsonNode control : library.path("controls")) {
      for (JsonNode m : control.path("mappings")) {
        update(
            "INSERT INTO control_mapping (library_version_id, control_id, control_title, pack_id,"
                + " pack_versions, requirement_id) VALUES (?, ?, ?, ?, ?, ?)",
            id,
            control.path("controlId").asString(""),
            control.path("title").asString(""),
            m.path("packId").asString(""),
            m.path("packVersions").asString(""),
            m.path("requirementId").asString(""));
      }
    }
  }

  /** Withdraws a version under advisory; false when it is in another state. */
  public boolean withdraw(UUID versionId) throws SQLException {
    if (gated) {
      return queryBoolean("SELECT admin_pack_withdraw(?)", versionId);
    }
    return setState(versionId, List.of("advisory"), "withdrawn");
  }

  /**
   * Moves a published, superseded or advisory version to advisory and records the advisory with its
   * review tasks, as one unit. Returns the number of tasks, or -1 when the version is in another
   * state (nothing changed).
   */
  public int raiseAdvisory(
      UUID versionId, String severity, String description, String[] affected, String operator)
      throws SQLException {
    if (gated) {
      return queryInt(
          "SELECT admin_pack_raise_advisory(?, ?, ?, ?)",
          versionId,
          severity,
          description,
          affected);
    }
    if (!setState(versionId, List.of("published", "superseded", "advisory"), "advisory")) {
      return -1;
    }
    return insertAdvisory(versionId, severity, description, affected, operator);
  }

  private boolean setState(UUID versionId, List<String> from, String to) throws SQLException {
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
  private int insertAdvisory(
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
    if (gated) {
      return queryInt("SELECT admin_pack_block_missing_sources(?)", (Object) presentIds);
    }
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
    if (gated) {
      return queryInt("SELECT admin_pack_entitle(?, ?)", tenantId, packId);
    }
    return update(
        "INSERT INTO pack_entitlement (tenant_id, pack_id, granted_by) VALUES (?, ?, ?)"
            + " ON CONFLICT (tenant_id, pack_id) DO NOTHING",
        tenantId,
        packId,
        operator);
  }

  public int revoke(UUID tenantId, String packId) throws SQLException {
    if (gated) {
      return queryInt("SELECT admin_pack_revoke(?, ?)", tenantId, packId);
    }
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
    try (PreparedStatement s = prepare(sql, args)) {
      return s.executeUpdate();
    }
  }

  private void call(String sql, Object... args) throws SQLException {
    try (PreparedStatement s = prepare(sql, args)) {
      s.executeQuery().close();
    }
  }

  private int queryInt(String sql, Object... args) throws SQLException {
    try (PreparedStatement s = prepare(sql, args);
        ResultSet rs = s.executeQuery()) {
      rs.next();
      return rs.getInt(1);
    }
  }

  private boolean queryBoolean(String sql, Object... args) throws SQLException {
    try (PreparedStatement s = prepare(sql, args);
        ResultSet rs = s.executeQuery()) {
      return rs.next() && rs.getBoolean(1);
    }
  }

  private PreparedStatement prepare(String sql, Object... args) throws SQLException {
    PreparedStatement s = c.prepareStatement(sql);
    try {
      for (int i = 0; i < args.length; i++) {
        if (args[i] instanceof String[] array) {
          Array a = c.createArrayOf("text", array);
          s.setArray(i + 1, a);
        } else {
          s.setObject(i + 1, args[i]);
        }
      }
      return s;
    } catch (SQLException e) {
      s.close();
      throw e;
    }
  }
}
