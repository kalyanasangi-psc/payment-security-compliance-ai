package com.psc.core.evidence.internal.persistence;

import com.psc.core.shared.persistence.TenantJdbc;
import com.psc.core.shared.security.TenantContextHolder;
import java.sql.Types;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/** Interviews and observations (V48), in the bound tenant under RLS. Only adds rows. */
@Component
public class FieldworkStore {

  /** A testing procedure of a requirement. */
  public record Procedure(String requirementId, String procedureId) {}

  /** A stored record. */
  public record Row(
      UUID id,
      String method,
      LocalDate heldOn,
      String role,
      String summary,
      List<Procedure> procedures,
      UUID recordedBy,
      OffsetDateTime createdAt,
      UUID replaces,
      UUID replacedBy) {

    public Row {
      procedures = List.copyOf(procedures);
    }
  }

  private static final TypeReference<List<Procedure>> PROCEDURES = new TypeReference<>() {};

  private final TenantJdbc jdbc;
  private final JsonMapper json;

  FieldworkStore(TenantJdbc jdbc, JsonMapper json) {
    this.jdbc = jdbc;
    this.json = json;
  }

  /** Newest first; {@code requirementId} is null for all. */
  public List<Row> page(
      UUID versionId, String requirementId, OffsetDateTime beforeTime, UUID beforeId, int limit) {
    return jdbc.sql(
            "SELECT r.id, r.method, r.held_on, r.role, r.summary, r.recorded_by, r.created_at,"
                + " r.replaces, n.id AS replaced_by,"
                + " (SELECT jsonb_agg(jsonb_build_object('requirementId', p.requirement_id,"
                + "     'procedureId', p.procedure_id) ORDER BY p.requirement_id, p.procedure_id)"
                + "   FROM fieldwork_procedure p WHERE p.tenant_id = r.tenant_id"
                + "   AND p.record_id = r.id)::text AS procedures"
                + " FROM fieldwork_record r LEFT JOIN fieldwork_record n"
                + "   ON n.tenant_id = r.tenant_id AND n.replaces = r.id"
                + " WHERE r.version_id = :v AND (CAST(:r AS text) IS NULL OR EXISTS (SELECT 1"
                + "   FROM fieldwork_procedure p WHERE p.tenant_id = r.tenant_id"
                + "   AND p.record_id = r.id AND p.requirement_id = :r))"
                + " AND (CAST(:bt AS timestamptz) IS NULL"
                + "   OR (r.created_at, r.id) < (CAST(:bt AS timestamptz), CAST(:bi AS uuid)))"
                + " ORDER BY r.created_at DESC, r.id DESC LIMIT :l")
        .param("v", versionId)
        .param("r", requirementId, Types.VARCHAR)
        .param("bt", beforeTime, Types.TIMESTAMP_WITH_TIMEZONE)
        .param("bi", beforeId, Types.OTHER)
        .param("l", limit)
        .query((rs, n) ->
            new Row(
                rs.getObject("id", UUID.class),
                rs.getString("method"),
                rs.getObject("held_on", LocalDate.class),
                rs.getString("role"),
                rs.getString("summary"),
                json.readValue(rs.getString("procedures"), PROCEDURES),
                rs.getObject("recorded_by", UUID.class),
                rs.getObject("created_at", OffsetDateTime.class),
                rs.getObject("replaces", UUID.class),
                rs.getObject("replaced_by", UUID.class)))
        .list();
  }

  /** Whether the version has such a record; that it was not replaced is checked when writing. */
  public boolean exists(UUID versionId, String method, UUID id) {
    return jdbc.sql(
            "SELECT EXISTS (SELECT 1 FROM fieldwork_record WHERE version_id = :v AND method = :m"
                + " AND id = :id)")
        .param("v", versionId)
        .param("m", method)
        .param("id", id)
        .query(Boolean.class)
        .single();
  }

  public void insert(
      UUID id,
      UUID versionId,
      String method,
      LocalDate heldOn,
      String role,
      String summary,
      List<Procedure> procedures,
      UUID replaces,
      UUID by) {
    UUID tenant = TenantContextHolder.require().tenantId();
    Replacements.guarded(
        "fieldwork_record_replaced_once",
        () -> {
          jdbc.sql(
                  "INSERT INTO fieldwork_record (id, tenant_id, version_id, method, held_on, role,"
                      + " summary, recorded_by, replaces)"
                      + " VALUES (:id, :t, :v, :m, :h, :r, :s, :by, :old)")
              .param("id", id)
              .param("t", tenant)
              .param("v", versionId)
              .param("m", method)
              .param("h", heldOn)
              .param("r", role)
              .param("s", summary)
              .param("by", by)
              .param("old", replaces, Types.OTHER)
              .update();
          jdbc.sql(
                  "INSERT INTO fieldwork_procedure (tenant_id, version_id, record_id,"
                      + " requirement_id, procedure_id) SELECT :t, :v, :id, p.\"requirementId\","
                      + " p.\"procedureId\" FROM jsonb_to_recordset(CAST(:p AS jsonb))"
                      + " AS p (\"requirementId\" text, \"procedureId\" text)")
              .param("t", tenant)
              .param("v", versionId)
              .param("id", id)
              .param("p", json.writeValueAsString(procedures))
              .update();
        });
  }
}
