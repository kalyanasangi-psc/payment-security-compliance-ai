package com.psc.core.evidence.internal.persistence;

import com.psc.core.shared.persistence.DatabaseRefusals;
import com.psc.core.shared.persistence.TenantJdbc;
import com.psc.core.shared.security.TenantContextHolder;
import com.psc.core.shared.web.ApiException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/** Evidence plans (V44), in the bound tenant under RLS. */
@Component
public class EvidencePlanStore {

  public record Version(String lifecycleState, UUID packVersionId) {}

  /** What the pack says of an entry, and its state. */
  public record Planned(NewEntry entry, String state) {}

  /** An entry whose state has just changed to {@code state}. */
  public record Change(String requirementId, String state) {}

  /** An entry to add; null or an empty list is unknown. */
  public record NewEntry(
      int ordinal,
      String requirementId,
      String procedureId,
      String definitionId,
      String standard,
      String evidenceType,
      List<String> sources,
      List<String> targetComponentTypes,
      List<String> methods,
      String frequency,
      String coverage,
      Integer validityDays,
      Boolean reviewRequired,
      String reviewerRole) {

    public NewEntry {
      sources = List.copyOf(sources);
      targetComponentTypes = List.copyOf(targetComponentTypes);
      methods = List.copyOf(methods);
    }
  }

  /** A stored entry. */
  public record Entry(
      UUID id,
      UUID versionId,
      NewEntry planned,
      UUID ownerUserId,
      String targetComponent,
      String state,
      long rowVersion) {}

  private static final String COLUMNS =
      "SELECT id, version_id, ordinal, requirement_id, procedure_id, definition_id, standard,"
          + " evidence_type, sources, target_component_types, methods, frequency, coverage,"
          + " validity_days, review_required, reviewer_role, owner_user_id, target_component, state,"
          + " row_version FROM evidence_plan_entry";

  private final TenantJdbc jdbc;
  private final JsonMapper json;

  EvidencePlanStore(TenantJdbc jdbc, JsonMapper json) {
    this.jdbc = jdbc;
    this.json = json;
  }

  /** As it is now, also within a transaction that has changed it. */
  public Version version(UUID versionId) {
    return jdbc.sql(
            "SELECT v.lifecycle_state, p.pack_version_id FROM assessment_version v"
                + " JOIN assessment_pack p ON p.tenant_id = v.tenant_id AND p.version_id = v.id"
                + " WHERE v.id = :v")
        .param("v", versionId)
        .query((rs, n) -> new Version(rs.getString(1), rs.getObject(2, UUID.class)))
        .optional()
        .orElseThrow(ApiException::notFound);
  }

  /** Whether a plan was ever made for the version. */
  public boolean planned(UUID versionId) {
    return jdbc.sql("SELECT EXISTS (SELECT 1 FROM evidence_plan WHERE version_id = :v)")
        .param("v", versionId)
        .query(Boolean.class)
        .single();
  }

  public void start(UUID versionId) {
    guarded(() ->
        jdbc.sql(
                "INSERT INTO evidence_plan (tenant_id, version_id) VALUES (:t, :v)"
                    + " ON CONFLICT DO NOTHING")
            .param("t", TenantContextHolder.require().tenantId())
            .param("v", versionId)
            .update());
  }

  /**
   * Until the end of the transaction, only for those who bring the plan of this version in line.
   */
  public void lockPlan(UUID versionId) {
    jdbc.sql("SELECT 1 FROM pg_advisory_xact_lock(hashtextextended('evidence_plan' || :v, 0))")
        .param("v", versionId.toString())
        .query(Integer.class)
        .single();
  }

  /** Applicability by requirement id. */
  public Map<String, String> applicability(UUID versionId) {
    Map<String, String> values = new HashMap<>();
    jdbc.sql("SELECT requirement_id, applicability FROM requirement_status WHERE version_id = :v")
        .param("v", versionId)
        .query((rs, n) -> values.put(rs.getString(1), rs.getString(2)))
        .list();
    return values;
  }

  public List<Planned> entries(UUID versionId) {
    return jdbc.sql(COLUMNS + " WHERE version_id = :v")
        .param("v", versionId)
        .query((rs, n) -> {
          Entry e = entry(rs);
          return new Planned(e.planned(), e.state());
        })
        .list();
  }

  /** Adds the entries in their order; one that somebody else added meanwhile is left as it is. */
  public int insert(UUID versionId, List<NewEntry> entries) {
    String rows = json.writeValueAsString(entries.stream().map(EvidencePlanStore::row).toList());
    return guarded(() ->
        jdbc.sql(
                "INSERT INTO evidence_plan_entry (tenant_id, version_id, ordinal, requirement_id,"
                    + " procedure_id, definition_id, standard, evidence_type, sources,"
                    + " target_component_types, methods, frequency, coverage, validity_days,"
                    + " review_required, reviewer_role)"
                    + " SELECT :t, :v, r.* FROM jsonb_to_recordset(CAST(:rows AS jsonb)) AS r ("
                    + " ordinal integer, requirement_id text, procedure_id text,"
                    + " definition_id text, standard text, evidence_type text, sources text[],"
                    + " target_component_types text[], methods text[], frequency text,"
                    + " coverage text, validity_days integer, review_required boolean,"
                    + " reviewer_role text) ORDER BY r.ordinal ON CONFLICT DO NOTHING")
            .param("t", TenantContextHolder.require().tenantId())
            .param("v", versionId)
            .param("rows", rows)
            .update());
  }

  private static Map<String, Object> row(NewEntry e) {
    Map<String, Object> row = new LinkedHashMap<>();
    row.put("ordinal", e.ordinal());
    row.put("requirement_id", e.requirementId());
    row.put("procedure_id", e.procedureId());
    row.put("definition_id", e.definitionId());
    row.put("standard", e.standard());
    row.put("evidence_type", e.evidenceType());
    row.put("sources", e.sources());
    row.put("target_component_types", e.targetComponentTypes());
    row.put("methods", e.methods());
    row.put("frequency", e.frequency());
    row.put("coverage", e.coverage());
    row.put("validity_days", e.validityDays());
    row.put("review_required", e.reviewRequired());
    row.put("reviewer_role", e.reviewerRole());
    return row;
  }

  /** Cancels what is approved as not applicable and restores what no longer is. */
  public List<Change> followApplicability(UUID versionId) {
    return guarded(() ->
        jdbc.sql(
                "UPDATE evidence_plan_entry e SET state = CASE WHEN s.applicability ="
                    + " 'not_applicable' THEN 'cancelled' ELSE 'planned' END,"
                    + " row_version = e.row_version + 1, updated_at = now()"
                    + " FROM requirement_status s WHERE s.tenant_id = e.tenant_id"
                    + " AND s.version_id = e.version_id AND s.requirement_id = e.requirement_id"
                    + " AND e.version_id = :v"
                    + " AND (s.applicability = 'not_applicable') <> (e.state = 'cancelled')"
                    + " RETURNING e.requirement_id, e.state")
            .param("v", versionId)
            .query((rs, n) -> new Change(rs.getString(1), rs.getString(2)))
            .list());
  }

  // ---------- For people ----------

  /** In the order of the catalogue; each filter is null for all. */
  public List<Entry> page(
      UUID versionId,
      String requirementId,
      String state,
      UUID onlyOwner,
      Integer afterOrdinal,
      UUID afterId,
      int limit) {
    return jdbc.sql(
            COLUMNS
                + " WHERE version_id = :v AND (CAST(:r AS text) IS NULL OR requirement_id = :r)"
                + " AND (CAST(:s AS text) IS NULL OR state = :s)"
                + " AND (CAST(:o AS uuid) IS NULL OR owner_user_id = :o)"
                + " AND (CAST(:n AS integer) IS NULL"
                + "   OR (ordinal, id) > (CAST(:n AS integer), CAST(:i AS uuid)))"
                + " ORDER BY ordinal, id LIMIT :l")
        .param("v", versionId)
        .param("r", requirementId, Types.VARCHAR)
        .param("s", state, Types.VARCHAR)
        .param("o", onlyOwner, Types.OTHER)
        .param("n", afterOrdinal, Types.INTEGER)
        .param("i", afterId, Types.OTHER)
        .param("l", limit)
        .query((rs, n) -> entry(rs))
        .list();
  }

  public Optional<Entry> find(UUID id) {
    return jdbc.sql(COLUMNS + " WHERE id = :id")
        .param("id", id)
        .query((rs, n) -> entry(rs))
        .optional();
  }

  public Optional<Entry> lock(UUID id) {
    return jdbc.sql(COLUMNS + " WHERE id = :id FOR UPDATE")
        .param("id", id)
        .query((rs, n) -> entry(rs))
        .optional();
  }

  /** Names of components that people gave entries of the version. */
  public List<String> components(UUID versionId) {
    return jdbc.sql(
            "SELECT DISTINCT target_component FROM evidence_plan_entry WHERE version_id = :v"
                + " AND target_component IS NOT NULL ORDER BY target_component")
        .param("v", versionId)
        .query(String.class)
        .list();
  }

  public void assign(UUID id, UUID ownerUserId, String targetComponent) {
    guarded(() ->
        jdbc.sql(
                "UPDATE evidence_plan_entry SET owner_user_id = :o, target_component = :c,"
                    + " row_version = row_version + 1, updated_at = now() WHERE id = :id")
            .param("id", id)
            .param("o", ownerUserId, Types.OTHER)
            .param("c", targetComponent, Types.VARCHAR)
            .update());
  }

  private static <T> T guarded(java.util.function.Supplier<T> write) {
    try {
      return write.get();
    } catch (DataAccessException e) {
      if (DatabaseRefusals.reason(e).filter("version_immutable"::equals).isPresent()) {
        throw ApiException.conflict("VERSION_IMMUTABLE", "The assessment version is closed");
      }
      throw e;
    }
  }

  private static Entry entry(ResultSet rs) throws SQLException {
    return new Entry(
        rs.getObject("id", UUID.class),
        rs.getObject("version_id", UUID.class),
        new NewEntry(
            rs.getInt("ordinal"),
            rs.getString("requirement_id"),
            rs.getString("procedure_id"),
            rs.getString("definition_id"),
            rs.getString("standard"),
            rs.getString("evidence_type"),
            list(rs, "sources"),
            list(rs, "target_component_types"),
            list(rs, "methods"),
            rs.getString("frequency"),
            rs.getString("coverage"),
            rs.getObject("validity_days", Integer.class),
            rs.getObject("review_required", Boolean.class),
            rs.getString("reviewer_role")),
        rs.getObject("owner_user_id", UUID.class),
        rs.getString("target_component"),
        rs.getString("state"),
        rs.getLong("row_version"));
  }

  private static List<String> list(ResultSet rs, String column) throws SQLException {
    return List.of((String[]) rs.getArray(column).getArray());
  }
}
