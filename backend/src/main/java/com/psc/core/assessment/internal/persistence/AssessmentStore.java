package com.psc.core.assessment.internal.persistence;

import com.psc.core.shared.persistence.DatabaseRefusals;
import com.psc.core.shared.persistence.TenantJdbc;
import com.psc.core.shared.security.TenantContextHolder;
import com.psc.core.shared.web.ApiException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;

/** Assessments, versions, pinned packs, lifecycle history and scope decisions (RLS). */
@Component
public class AssessmentStore {

  /** An assessment version joined with its assessment and pinned pack version. */
  public record VersionRow(
      UUID assessmentId,
      String name,
      UUID productId,
      UUID environmentId,
      int currentVersionNo,
      UUID versionId,
      int versionNo,
      Integer supersedesVersionNo,
      String lifecycleState,
      String rulesRuntime,
      String pinsJson,
      long rowVersion,
      OffsetDateTime immutableAt,
      String closedReason,
      UUID packVersionId) {

    public boolean immutable() {
      return immutableAt != null;
    }
  }

  /** A scope decision row. */
  public record ScopeRow(
      UUID id,
      String componentRef,
      String category,
      String decision,
      String justification,
      String approvalState,
      UUID reviewId,
      UUID proposedBy,
      String source,
      boolean categoryOfPack) {}

  private static final String VERSION_COLUMNS =
      "SELECT a.id AS assessment_id, a.name, a.product_id, a.environment_id, a.current_version_no,"
          + " v.id AS version_id, v.version_no, v.supersedes_version_no, v.lifecycle_state,"
          + " v.rules_runtime_version, v.pins::text AS pins, v.row_version, v.immutable_at,"
          + " v.closed_reason, p.pack_version_id"
          + " FROM assessment a"
          + " JOIN assessment_version v ON v.tenant_id = a.tenant_id AND v.assessment_id = a.id"
          + " JOIN assessment_pack p ON p.tenant_id = v.tenant_id AND p.version_id = v.id";

  private final TenantJdbc jdbc;

  AssessmentStore(TenantJdbc jdbc) {
    this.jdbc = jdbc;
  }

  /** The tenant's assessments whose current version is not closed. */
  public long countOpen() {
    return jdbc.sql(
            "SELECT count(DISTINCT assessment_id) FROM assessment_version WHERE immutable_at IS NULL")
        .query(Long.class)
        .single();
  }

  public void insertAssessment(
      UUID id, UUID productId, UUID environmentId, String name, UUID createdBy) {
    jdbc.sql(
            "INSERT INTO assessment (id, tenant_id, product_id, environment_id, name,"
                + " current_version_no, created_by) VALUES (:id, :t, :p, :e, :n, 1, :u)")
        .param("id", id)
        .param("t", tenant())
        .param("p", productId)
        .param("e", environmentId)
        .param("n", name)
        .param("u", createdBy)
        .update();
  }

  public void insertVersion(
      UUID versionId,
      UUID assessmentId,
      int versionNo,
      Integer supersedes,
      String rulesRuntime,
      String pinsJson,
      String reason,
      UUID createdBy,
      UUID packVersionId) {
    jdbc.sql(
            "INSERT INTO assessment_version (id, tenant_id, assessment_id, version_no,"
                + " supersedes_version_no, lifecycle_state, rules_runtime_version, pins, reason,"
                + " created_by) VALUES (:id, :t, :a, :n, :s, 'created', :r, CAST(:p AS jsonb), :why,"
                + " :u)")
        .param("id", versionId)
        .param("t", tenant())
        .param("a", assessmentId)
        .param("n", versionNo)
        .param("s", supersedes)
        .param("r", rulesRuntime)
        .param("p", pinsJson)
        .param("why", reason)
        .param("u", createdBy)
        .update();
    jdbc.sql(
            "INSERT INTO assessment_pack (tenant_id, version_id, pack_version_id)"
                + " VALUES (:t, :v, :p)")
        .param("t", tenant())
        .param("v", versionId)
        .param("p", packVersionId)
        .update();
  }

  public void setCurrentVersion(UUID assessmentId, int versionNo) {
    jdbc.sql("UPDATE assessment SET current_version_no = :n WHERE id = :a")
        .param("n", versionNo)
        .param("a", assessmentId)
        .update();
  }

  public Optional<VersionRow> current(UUID assessmentId) {
    return jdbc.sql(VERSION_COLUMNS + " WHERE a.id = :a AND v.version_no = a.current_version_no")
        .param("a", assessmentId)
        .query((rs, n) -> version(rs))
        .optional();
  }

  /** The current version, locked for update (lifecycle changes, completion). */
  public Optional<VersionRow> lockCurrent(UUID assessmentId) {
    return jdbc.sql(
            VERSION_COLUMNS
                + " WHERE a.id = :a AND v.version_no = a.current_version_no FOR UPDATE OF a, v")
        .param("a", assessmentId)
        .query((rs, n) -> version(rs))
        .optional();
  }

  /** Conflicts with the shared lock, not with foreign keys to the version; true when closed. */
  public boolean lockVersionForFacts(UUID versionId) {
    return jdbc.sql(
            "SELECT immutable_at IS NOT NULL FROM assessment_version WHERE id = :v"
                + " FOR NO KEY UPDATE")
        .param("v", versionId)
        .query(Boolean.class)
        .optional()
        .orElseThrow(ApiException::notFound);
  }

  /** Share-locks a version row (serialised with lifecycle changes); true when it is closed. */
  public boolean lockVersionShared(UUID versionId) {
    return jdbc.sql(
            "SELECT immutable_at IS NOT NULL FROM assessment_version WHERE id = :v FOR SHARE")
        .param("v", versionId)
        .query(Boolean.class)
        .optional()
        .orElseThrow(ApiException::notFound);
  }

  public Optional<VersionRow> byVersionId(UUID versionId) {
    return jdbc.sql(VERSION_COLUMNS + " WHERE v.id = :v")
        .param("v", versionId)
        .query((rs, n) -> version(rs))
        .optional();
  }

  public Optional<VersionRow> byVersionNo(UUID assessmentId, int versionNo) {
    return jdbc.sql(VERSION_COLUMNS + " WHERE a.id = :a AND v.version_no = :n")
        .param("a", assessmentId)
        .param("n", versionNo)
        .query((rs, n) -> version(rs))
        .optional();
  }

  /** How many of these assessments the tenant has. */
  public int count(Set<UUID> assessments) {
    return jdbc.sql("SELECT count(*) FROM assessment WHERE id = ANY(CAST(:s AS uuid[]))")
        .param("s", assessments.toArray(UUID[]::new))
        .query(Integer.class)
        .single();
  }

  /** Which of the assessments belong to one of the products. */
  public List<UUID> ofProducts(Set<UUID> products, List<UUID> assessments) {
    return jdbc.sql(
            "SELECT id FROM assessment WHERE product_id = ANY(CAST(:p AS uuid[]))"
                + " AND id = ANY(CAST(:s AS uuid[]))")
        .param("p", products.toArray(UUID[]::new))
        .param("s", assessments.toArray(UUID[]::new))
        .query(UUID.class)
        .list();
  }

  /** Current versions of the assessments visible in the caller's scope (keyset by id). */
  public List<VersionRow> list(
      boolean tenantWide, List<UUID> products, List<UUID> assessments, UUID after, int limit) {
    return jdbc.sql(
            VERSION_COLUMNS
                + " WHERE v.version_no = a.current_version_no"
                + " AND (:wide OR a.product_id = ANY(CAST(:p AS uuid[]))"
                + "   OR a.id = ANY(CAST(:s AS uuid[])))"
                + " AND (CAST(:after AS uuid) IS NULL OR a.id > CAST(:after AS uuid))"
                + " ORDER BY a.id LIMIT :l")
        .param("wide", tenantWide)
        .param("p", products.toArray(UUID[]::new))
        .param("s", assessments.toArray(UUID[]::new))
        .param("after", after)
        .param("l", limit)
        .query((rs, n) -> version(rs))
        .list();
  }

  /** Changes the lifecycle state (optimistic on row version); closing sets immutability. */
  public boolean updateLifecycle(
      UUID versionId, long rowVersion, String state, String closedReason) {
    return guarded(() ->
        jdbc.sql(
                    "UPDATE assessment_version SET lifecycle_state = :s, row_version = row_version + 1,"
                        + " immutable_at = CASE WHEN CAST(:c AS text) IS NULL THEN immutable_at"
                        + "   ELSE now() END,"
                        + " closed_reason = coalesce(CAST(:c AS text), closed_reason)"
                        + " WHERE id = :v AND row_version = :rv")
                .param("s", state)
                .param("c", closedReason)
                .param("v", versionId)
                .param("rv", rowVersion)
                .update()
            == 1);
  }

  /** Closes an open version superseded by a new one (its lifecycle state is kept). */
  public void supersede(UUID versionId) {
    guarded(() ->
        jdbc.sql(
                "UPDATE assessment_version SET immutable_at = now(), closed_reason = 'superseded',"
                    + " row_version = row_version + 1 WHERE id = :v AND immutable_at IS NULL")
            .param("v", versionId)
            .update());
  }

  public void insertLifecycleHistory(
      UUID versionId, String from, String to, UUID actor, String rationale, String predicatesJson) {
    jdbc.sql(
            "INSERT INTO lifecycle_history (id, tenant_id, version_id, from_state, to_state,"
                + " actor_id, rationale, predicates) VALUES (:id, :t, :v, :f, :to, :a, :r,"
                + " CAST(:p AS jsonb))")
        .param("id", UUID.randomUUID())
        .param("t", tenant())
        .param("v", versionId)
        .param("f", from)
        .param("to", to)
        .param("a", actor)
        .param("r", rationale)
        .param("p", predicatesJson)
        .update();
  }

  // ---------- Scope decisions ----------

  public List<ScopeRow> liveScopeDecisions(UUID versionId) {
    return jdbc.sql(
            "SELECT id, component_ref, category, decision, justification, approval_state,"
                + " review_id, proposed_by, source, category_of_pack FROM scope_decision WHERE version_id = :v"
                + " AND approval_state <> 'superseded' ORDER BY component_ref, id")
        .param("v", versionId)
        .query((rs, n) -> scope(rs))
        .list();
  }

  /** A decision by id, also a superseded one. */
  public Optional<ScopeRow> scopeDecision(UUID id) {
    return jdbc.sql(
            "SELECT id, component_ref, category, decision, justification, approval_state,"
                + " review_id, proposed_by, source, category_of_pack FROM scope_decision WHERE id = :id")
        .param("id", id)
        .query((rs, n) -> scope(rs))
        .optional();
  }

  public Optional<ScopeRow> lockScopeDecision(UUID id) {
    return jdbc.sql(
            "SELECT id, component_ref, category, decision, justification, approval_state,"
                + " review_id, proposed_by, source, category_of_pack FROM scope_decision WHERE id = :id FOR UPDATE")
        .param("id", id)
        .query((rs, n) -> scope(rs))
        .optional();
  }

  /**
   * Source ({@code human} or {@code ai}) and approval state of the live decision for a component,
   * locked for the rest of the transaction.
   */
  public Optional<String[]> lockLiveScopeDecision(UUID versionId, String componentRef) {
    return jdbc.sql(
            "SELECT source, approval_state FROM scope_decision WHERE version_id = :v"
                + " AND component_ref = :c AND approval_state <> 'superseded' FOR UPDATE")
        .param("v", versionId)
        .param("c", componentRef)
        .query((rs, n) -> new String[] {rs.getString(1), rs.getString(2)})
        .optional();
  }

  /** Supersedes the live decision for a component; returns its id, if there was one. */
  public Optional<UUID> supersedeScopeDecision(UUID versionId, String componentRef) {
    return guarded(() ->
        jdbc.sql(
                "UPDATE scope_decision SET approval_state = 'superseded', row_version = row_version + 1"
                    + " WHERE version_id = :v AND component_ref = :c AND approval_state <> 'superseded'"
                    + " RETURNING id")
            .param("v", versionId)
            .param("c", componentRef)
            .query(UUID.class)
            .optional());
  }

  public void insertScopeDecision(
      UUID id,
      UUID versionId,
      String componentRef,
      String category,
      String decision,
      String justification,
      String approvalState,
      UUID proposedBy,
      UUID agentRunId,
      String citationsJson) {
    guarded(() ->
        jdbc.sql(
                "INSERT INTO scope_decision (id, tenant_id, version_id, component_ref, category,"
                    + " decision, justification, approval_state, proposed_by, source, agent_run_id,"
                    + " citations, category_of_pack) VALUES (:id, :t, :v, :c, :cat, :d, :j, :s, :u,"
                    + " :src, :run, CAST(:cit AS jsonb), true)")
            .param("src", agentRunId == null ? "human" : "ai")
            .param("run", agentRunId)
            .param("cit", citationsJson)
            .param("id", id)
            .param("t", tenant())
            .param("v", versionId)
            .param("c", componentRef)
            .param("cat", category)
            .param("d", decision)
            .param("j", justification)
            .param("s", approvalState)
            .param("u", proposedBy)
            .update());
  }

  public void linkScopeReview(UUID id, UUID reviewId) {
    guarded(() ->
        jdbc.sql("UPDATE scope_decision SET review_id = :r WHERE id = :id AND review_id IS NULL")
            .param("r", reviewId)
            .param("id", id)
            .update());
  }

  public void setScopeApproval(UUID id, String state) {
    guarded(() ->
        jdbc.sql(
                "UPDATE scope_decision SET approval_state = :s, row_version = row_version + 1"
                    + " WHERE id = :id AND approval_state = 'pending'")
            .param("s", state)
            .param("id", id)
            .update());
  }

  private static <T> T guarded(java.util.function.Supplier<T> write) {
    try {
      return write.get();
    } catch (DataAccessException e) {
      String reason = DatabaseRefusals.reason(e).orElseThrow(() -> e);
      throw switch (reason) {
        case "version_immutable" ->
            ApiException.conflict("VERSION_IMMUTABLE", "The assessment version is closed");
        case "scope_decision_decided" ->
            ApiException.conflict("SCOPE_DECISION_DECIDED", "The scope decision is decided");
        case "scope_decision_granted" ->
            ApiException.conflict(
                "SCOPE_DECISION_GRANTED",
                "An approved scope decision changes only in a new assessment version");
        default -> e;
      };
    }
  }

  private static UUID tenant() {
    return TenantContextHolder.require().tenantId();
  }

  private static VersionRow version(ResultSet rs) throws SQLException {
    return new VersionRow(
        rs.getObject("assessment_id", UUID.class),
        rs.getString("name"),
        rs.getObject("product_id", UUID.class),
        rs.getObject("environment_id", UUID.class),
        rs.getInt("current_version_no"),
        rs.getObject("version_id", UUID.class),
        rs.getInt("version_no"),
        (Integer) rs.getObject("supersedes_version_no"),
        rs.getString("lifecycle_state"),
        rs.getString("rules_runtime_version"),
        rs.getString("pins"),
        rs.getLong("row_version"),
        rs.getObject("immutable_at", OffsetDateTime.class),
        rs.getString("closed_reason"),
        rs.getObject("pack_version_id", UUID.class));
  }

  private static ScopeRow scope(ResultSet rs) throws SQLException {
    return new ScopeRow(
        rs.getObject("id", UUID.class),
        rs.getString("component_ref"),
        rs.getString("category"),
        rs.getString("decision"),
        rs.getString("justification"),
        rs.getString("approval_state"),
        rs.getObject("review_id", UUID.class),
        rs.getObject("proposed_by", UUID.class),
        rs.getString("source"),
        rs.getBoolean("category_of_pack"));
  }
}
