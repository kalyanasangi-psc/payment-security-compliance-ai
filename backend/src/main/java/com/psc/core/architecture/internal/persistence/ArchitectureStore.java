package com.psc.core.architecture.internal.persistence;

import com.psc.core.architecture.internal.Model;
import com.psc.core.architecture.internal.Model.DataFlow;
import com.psc.core.architecture.internal.Model.Element;
import com.psc.core.architecture.internal.Model.Fact;
import com.psc.core.architecture.internal.Model.Relationship;
import com.psc.core.architecture.internal.Model.TrustBoundary;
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
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/** Architecture versions (V43) in the bound tenant under RLS. Only adds rows. */
@Component
public class ArchitectureStore {

  /**
   * A version with what was decided about it ({@code decision} null: nothing yet); {@code runId} is
   * the AI run that proposed it and {@code assessmentId} its assessment, null for a person's.
   */
  public record VersionRow(
      UUID id,
      UUID environmentId,
      int versionNo,
      UUID previousId,
      OffsetDateTime createdAt,
      UUID runId,
      UUID assessmentId,
      String decision,
      String corrections,
      UUID decidedBy,
      OffsetDateTime decidedAt) {}

  private static final String VERSIONS =
      "SELECT v.id, v.environment_id, v.version_no, v.previous_id, v.created_at, v.run_id,"
          + " r.assessment_id, d.decision, d.corrections, d.decided_by, d.decided_at FROM architecture_version v"
          + " LEFT JOIN agent_run r ON r.tenant_id = v.tenant_id AND r.id = v.run_id"
          + " LEFT JOIN architecture_decision d ON d.tenant_id = v.tenant_id"
          + " AND d.architecture_id = v.id";

  private final TenantJdbc jdbc;
  private final JsonMapper json;

  ArchitectureStore(TenantJdbc jdbc, JsonMapper json) {
    this.jdbc = jdbc;
    this.json = json;
  }

  /** All versions of an environment, newest first. */
  public List<VersionRow> versions(UUID environmentId) {
    return jdbc.sql(VERSIONS + " WHERE v.environment_id = :e ORDER BY v.version_no DESC")
        .param("e", environmentId)
        .query((rs, n) -> version(rs))
        .list();
  }

  public Optional<VersionRow> latest(UUID environmentId) {
    return jdbc.sql(VERSIONS + " WHERE v.environment_id = :e ORDER BY v.version_no DESC LIMIT 1")
        .param("e", environmentId)
        .query((rs, n) -> version(rs))
        .optional();
  }

  /** The newest version that a person confirmed. */
  public Optional<VersionRow> latestConfirmed(UUID environmentId) {
    return jdbc.sql(
            VERSIONS
                + " WHERE v.environment_id = :e AND d.decision = 'confirm'"
                + " ORDER BY v.version_no DESC LIMIT 1")
        .param("e", environmentId)
        .query((rs, n) -> version(rs))
        .optional();
  }

  /** How many versions of an environment were saved in the last 24 hours. */
  public int savedToday(UUID environmentId) {
    return jdbc.sql(
            "SELECT count(*) FROM architecture_version WHERE environment_id = :e"
                + " AND created_at > now() - interval '24 hours'")
        .param("e", environmentId)
        .query(Integer.class)
        .single();
  }

  /** Who saved or confirmed a version, and those after {@code since} up to it. */
  public List<UUID> people(UUID id, UUID since) {
    return jdbc.sql(
            "SELECT DISTINCT p.person FROM architecture_version a JOIN architecture_version v"
                + " ON v.tenant_id = a.tenant_id AND v.environment_id = a.environment_id"
                + " AND (v.id = a.id OR (v.version_no < a.version_no AND v.version_no > (SELECT"
                + "   s.version_no FROM architecture_version s WHERE s.tenant_id = a.tenant_id"
                + "   AND s.id = CAST(:s AS uuid))))"
                + " LEFT JOIN architecture_decision d ON d.tenant_id = v.tenant_id"
                + " AND d.architecture_id = v.id"
                + " CROSS JOIN LATERAL (VALUES (v.created_by), (d.decided_by)) AS p (person)"
                + " WHERE a.id = :id AND p.person IS NOT NULL")
        .param("id", id)
        .param("s", since, java.sql.Types.OTHER)
        .query(UUID.class)
        .list();
  }

  public Optional<VersionRow> version(UUID id) {
    return jdbc.sql(VERSIONS + " WHERE v.id = :id")
        .param("id", id)
        .query((rs, n) -> version(rs))
        .optional();
  }

  public Model model(UUID id) {
    return new Model(
        jdbc.sql(
                "SELECT element_id, type, name, component_version, facts::text AS facts"
                    + " FROM architecture_component WHERE architecture_id = :id"
                    + " ORDER BY lower(name)")
            .param("id", id)
            .query((rs, n) ->
                new Element(
                    rs.getString("element_id"),
                    rs.getString("type"),
                    rs.getString("name"),
                    rs.getString("component_version"),
                    facts(rs)))
            .list(),
        jdbc.sql(
                "SELECT relationship_id, from_id, to_id, type, facts::text AS facts"
                    + " FROM architecture_relationship WHERE architecture_id = :id"
                    + " ORDER BY relationship_id")
            .param("id", id)
            .query((rs, n) ->
                new Relationship(
                    rs.getString("relationship_id"),
                    rs.getString("from_id"),
                    rs.getString("to_id"),
                    rs.getString("type"),
                    facts(rs)))
            .list(),
        jdbc.sql(
                "SELECT flow_id, kind, data_types, path, facts::text AS facts"
                    + " FROM architecture_flow WHERE architecture_id = :id ORDER BY flow_id")
            .param("id", id)
            .query((rs, n) ->
                new DataFlow(
                    rs.getString("flow_id"),
                    rs.getString("kind"),
                    texts(rs, "data_types"),
                    texts(rs, "path"),
                    facts(rs)))
            .list(),
        jdbc.sql(
                "SELECT boundary_id, name, members, facts::text AS facts"
                    + " FROM architecture_boundary WHERE architecture_id = :id ORDER BY lower(name)")
            .param("id", id)
            .query((rs, n) ->
                new TrustBoundary(
                    rs.getString("boundary_id"),
                    rs.getString("name"),
                    texts(rs, "members"),
                    facts(rs)))
            .list());
  }

  /** The environment that a run of the AI is about. */
  public UUID environmentOfRun(UUID runId) {
    return jdbc.sql(
            "SELECT a.environment_id FROM agent_run r JOIN assessment a"
                + " ON a.tenant_id = r.tenant_id AND a.id = r.assessment_id WHERE r.id = :r")
        .param("r", runId)
        .query(UUID.class)
        .optional()
        .orElseThrow(ApiException::notFound);
  }

  /**
   * Writes a whole version; whoever comes second with the same number is refused.
   *
   * @param runId the run of the AI that proposes it, null for the person who is signed in
   */
  public void insert(
      UUID id, UUID environmentId, int versionNo, UUID previousId, UUID runId, Model model) {
    UUID tenant = tenant();
    try {
      jdbc.sql(
              "INSERT INTO architecture_version (id, tenant_id, environment_id, version_no,"
                  + " previous_id, created_by, run_id) VALUES (:id, :t, :e, :n, :p, :by, :r)")
          .param("id", id)
          .param("t", tenant)
          .param("e", environmentId)
          .param("n", versionNo)
          .param("p", previousId)
          .param("by", runId == null ? user() : null, java.sql.Types.OTHER)
          .param("r", runId, java.sql.Types.OTHER)
          .update();
    } catch (DuplicateKeyException e) {
      throw outdated();
    }
    for (Element e : model.elements()) {
      jdbc.sql(
              "INSERT INTO architecture_component (tenant_id, architecture_id, element_id, type,"
                  + " name, component_version, facts) VALUES (:t, :a, :id, :type, :name, :v,"
                  + " CAST(:f AS jsonb))")
          .param("t", tenant)
          .param("a", id)
          .param("id", e.elementId())
          .param("type", e.type())
          .param("name", e.name())
          .param("v", e.componentVersion())
          .param("f", json.writeValueAsString(e.facts()))
          .update();
    }
    for (Relationship r : model.relationships()) {
      jdbc.sql(
              "INSERT INTO architecture_relationship (tenant_id, architecture_id, relationship_id,"
                  + " from_id, to_id, type, facts) VALUES (:t, :a, :id, :from, :to, :type,"
                  + " CAST(:f AS jsonb))")
          .param("t", tenant)
          .param("a", id)
          .param("id", r.relationshipId())
          .param("from", r.from())
          .param("to", r.to())
          .param("type", r.type())
          .param("f", json.writeValueAsString(r.facts()))
          .update();
    }
    for (DataFlow f : model.dataFlows()) {
      jdbc.sql(
              "INSERT INTO architecture_flow (tenant_id, architecture_id, flow_id, kind, data_types,"
                  + " path, facts) VALUES (:t, :a, :id, :kind, :types, :path, CAST(:f AS jsonb))")
          .param("t", tenant)
          .param("a", id)
          .param("id", f.flowId())
          .param("kind", f.kind())
          .param("types", f.dataTypes().toArray(String[]::new))
          .param("path", f.path().toArray(String[]::new))
          .param("f", json.writeValueAsString(f.facts()))
          .update();
    }
    for (TrustBoundary b : model.trustBoundaries()) {
      jdbc.sql(
              "INSERT INTO architecture_boundary (tenant_id, architecture_id, boundary_id, name,"
                  + " members, facts) VALUES (:t, :a, :id, :name, :members, CAST(:f AS jsonb))")
          .param("t", tenant)
          .param("a", id)
          .param("id", b.boundaryId())
          .param("name", b.name())
          .param("members", b.members().toArray(String[]::new))
          .param("f", json.writeValueAsString(b.facts()))
          .update();
    }
  }

  /** Records what a person decided; a version is decided once. */
  public OffsetDateTime decide(UUID id, String decision, String corrections) {
    try {
      return jdbc.sql(
              "INSERT INTO architecture_decision (tenant_id, architecture_id, decision,"
                  + " corrections, decided_by) VALUES (:t, :a, :d, :c, :by) RETURNING decided_at")
          .param("t", tenant())
          .param("a", id)
          .param("d", decision)
          .param("c", corrections)
          .param("by", user())
          .query(OffsetDateTime.class)
          .single();
    } catch (DuplicateKeyException e) {
      throw ApiException.conflict(
          "ARCHITECTURE_DECIDED", "This version has been confirmed or rejected already");
    } catch (DataAccessException e) {
      throw DatabaseRefusals.reason(e).filter("architecture_newer"::equals).isPresent()
          ? outdated()
          : e;
    }
  }

  /** Somebody else saved a newer version. */
  public static ApiException outdated() {
    return ApiException.conflict(
        "ARCHITECTURE_OUTDATED", "There is a newer version; load it and make the change there");
  }

  private List<Fact> facts(ResultSet rs) throws SQLException {
    return json.readValue(rs.getString("facts"), new TypeReference<List<Fact>>() {});
  }

  private static List<String> texts(ResultSet rs, String column) throws SQLException {
    return List.of((String[]) rs.getArray(column).getArray());
  }

  private static VersionRow version(ResultSet rs) throws SQLException {
    return new VersionRow(
        rs.getObject("id", UUID.class),
        rs.getObject("environment_id", UUID.class),
        rs.getInt("version_no"),
        rs.getObject("previous_id", UUID.class),
        rs.getObject("created_at", OffsetDateTime.class),
        rs.getObject("run_id", UUID.class),
        rs.getObject("assessment_id", UUID.class),
        rs.getString("decision"),
        rs.getString("corrections"),
        rs.getObject("decided_by", UUID.class),
        rs.getObject("decided_at", OffsetDateTime.class));
  }

  private static UUID tenant() {
    return TenantContextHolder.require().tenantId();
  }

  private static UUID user() {
    return TenantContextHolder.require().userId().orElseThrow(ApiException::unauthorized);
  }
}
