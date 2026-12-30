package com.psc.core.findings.internal.persistence;

import com.psc.core.shared.persistence.DatabaseRefusals;
import com.psc.core.shared.persistence.TenantJdbc;
import com.psc.core.shared.security.TenantContextHolder;
import com.psc.core.shared.web.ApiException;
import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/** Measures and their history (V28), in the bound tenant under RLS. */
@Component
public class RemediationStore {

  /** What a person decides about a measure. */
  public record Plan(
      String recommendation,
      String securityImpact,
      String priority,
      List<String> affectedComponents,
      UUID ownerUserId,
      LocalDate dueDate,
      boolean retestRequired) {

    public Plan {
      affectedComponents = List.copyOf(affectedComponents);
    }
  }

  public record Measure(
      UUID id,
      UUID assessmentId,
      UUID versionId,
      String requirementId,
      UUID carriedFrom,
      OffsetDateTime openedAt,
      String gapClass,
      Plan plan,
      String status,
      List<UUID> proof,
      List<UUID> involved,
      UUID createdBy,
      OffsetDateTime closedAt,
      long rowVersion) {

    public Measure {
      proof = List.copyOf(proof);
      involved = List.copyOf(involved);
    }

    public boolean closed() {
      return "closed".equals(status);
    }
  }

  public record Event(
      String kind,
      String changesJson,
      List<UUID> evidenceIds,
      String comment,
      UUID actor,
      OffsetDateTime createdAt) {

    public Event {
      evidenceIds = List.copyOf(evidenceIds);
    }
  }

  private final TenantJdbc jdbc;

  RemediationStore(TenantJdbc jdbc) {
    this.jdbc = jdbc;
  }

  public void insert(
      UUID id,
      UUID assessmentId,
      UUID versionId,
      String requirementId,
      UUID carriedFrom,
      String gapClass,
      Plan plan,
      List<UUID> involved,
      UUID createdBy) {
    try {
      jdbc.sql(
              "INSERT INTO remediation (id, tenant_id, assessment_id, version_id, requirement_id,"
                  + " carried_from, gap_class, recommendation, security_impact, priority,"
                  + " affected_components, owner_user_id, due_date, retest_required, status,"
                  + " involved_user_ids, created_by) VALUES (:id, :t, :a, :v, :r, :c, :g, :rec,"
                  + " :imp, :p, CAST(:comp AS text[]), :o, :due, :rt, 'open',"
                  + " CAST(:inv AS uuid[]), :by)")
          .param("id", id)
          .param("t", TenantContextHolder.require().tenantId())
          .param("a", assessmentId)
          .param("v", versionId)
          .param("r", requirementId)
          .param("c", carriedFrom, Types.OTHER)
          .param("g", gapClass)
          .param("rec", plan.recommendation())
          .param("imp", plan.securityImpact())
          .param("p", plan.priority())
          .param("comp", plan.affectedComponents().toArray(String[]::new))
          .param("o", plan.ownerUserId())
          .param("due", plan.dueDate())
          .param("rt", plan.retestRequired())
          .param("inv", involved.toArray(UUID[]::new))
          .param("by", createdBy)
          .update();
    } catch (DataAccessException e) {
      throw refusal(e);
    }
  }

  public Optional<Measure> find(UUID id) {
    return jdbc.sql("SELECT * FROM remediation WHERE id = :id")
        .param("id", id)
        .query((rs, n) -> measure(rs))
        .optional();
  }

  public List<Measure> findAll(Collection<UUID> ids) {
    return jdbc.sql("SELECT * FROM remediation WHERE id = ANY(CAST(:ids AS uuid[]))")
        .param("ids", ids.toArray(UUID[]::new))
        .query((rs, n) -> measure(rs))
        .list();
  }

  /** Row-locks a measure, after the version's shared lock and the requirement's row. */
  public Optional<Measure> lock(UUID id) {
    return jdbc.sql("SELECT * FROM remediation WHERE id = :id FOR UPDATE")
        .param("id", id)
        .query((rs, n) -> measure(rs))
        .optional();
  }

  /** The one measure of a requirement that is not closed. */
  public Optional<Measure> open(UUID versionId, String requirementId) {
    return jdbc.sql(
            "SELECT * FROM remediation WHERE version_id = :v AND requirement_id = :r"
                + " AND status <> 'closed'")
        .param("v", versionId)
        .param("r", requirementId)
        .query((rs, n) -> measure(rs))
        .optional();
  }

  /**
   * Whether answers that proved {@code r} no longer count: they were about evidence accepted from a
   * linked assessment, that acceptance was withdrawn, and the same version was not accepted again
   * for the same questions. A newer version proves nothing by itself.
   */
  private static final String PROOF_WITHDRAWN =
      "EXISTS (SELECT 1 FROM evidence_share s JOIN evidence_version v"
          + "   ON v.tenant_id = s.tenant_id AND v.id = s.evidence_version_id"
          + " WHERE s.tenant_id = r.tenant_id"
          + " AND s.version_id = r.version_id AND s.evidence_id = ANY (r.proof_evidence_ids)"
          + " AND r.requirement_id = ANY (s.requirement_ids)"
          + " AND s.status = 'withdrawn' AND s.decided_at <= r.closed_at"
          // What was withdrawn before did not count when the repair was accepted.
          + " AND s.withdrawn_at > r.closed_at"
          + " AND EXISTS (SELECT 1 FROM evidence_reading g WHERE g.tenant_id = s.tenant_id"
          + "   AND g.version_id = s.version_id AND g.evidence_version_id = s.evidence_version_id"
          + "   AND g.definition_id = s.definition_id AND g.created_at <= r.closed_at"
          + "   AND r.requirement_id = ANY (g.requirement_ids))"
          // Answers about an earlier version did not count any more when the repair was accepted.
          + " AND NOT EXISTS (SELECT 1 FROM evidence_share n JOIN evidence_version w"
          + "   ON w.tenant_id = n.tenant_id AND w.id = n.evidence_version_id"
          + "   WHERE n.tenant_id = s.tenant_id AND n.version_id = s.version_id"
          + "   AND n.evidence_id = s.evidence_id AND n.decided_at <= r.closed_at"
          + "   AND w.version_no > v.version_no AND n.status IN ('accepted', 'withdrawn'))"
          + " AND NOT evidence_counts_for(s.tenant_id, s.evidence_version_id, s.version_id,"
          + "   s.definition_id, r.requirement_id))";

  /** Closed measures of the version whose proof was withdrawn since: they repair nothing now. */
  public Set<UUID> withoutProof(UUID versionId) {
    return Set.copyOf(
        jdbc.sql(
                "SELECT r.id FROM remediation r WHERE r.version_id = :v AND r.status = 'closed'"
                    + " AND "
                    + PROOF_WITHDRAWN)
            .param("v", versionId)
            .query(UUID.class)
            .list());
  }

  /** When the last measure opened whose fix was accepted, on proof that still stands. */
  public Optional<OffsetDateTime> repairedSince(UUID versionId, String requirementId) {
    return jdbc.sql(
            "SELECT r.opened_at FROM remediation r WHERE r.version_id = :v"
                + " AND r.requirement_id = :r AND r.status = 'closed' AND NOT "
                + PROOF_WITHDRAWN
                + " ORDER BY r.opened_at DESC LIMIT 1")
        .param("v", versionId)
        .param("r", requirementId)
        .query(OffsetDateTime.class)
        .optional();
  }

  /** Evidence that was named in a decided report, the last of which was rejected. */
  public Set<UUID> failedProof(UUID versionId, String requirementId) {
    return Set.copyOf(
        jdbc.sql(
                "SELECT l.id FROM (SELECT DISTINCT ON (p.id) p.id, e.kind, e.created_at"
                    + " FROM remediation_event e JOIN remediation r ON r.tenant_id = e.tenant_id"
                    + "   AND r.id = e.remediation_id CROSS JOIN unnest(e.evidence_ids) AS p (id)"
                    + " WHERE r.version_id = :v AND r.requirement_id = :r"
                    + "   AND e.kind IN ('accepted', 'rejected')"
                    + " ORDER BY p.id, e.seq DESC) l WHERE l.kind = 'rejected'"
                    // A newer version, handed in after the decision, is new proof.
                    + " AND NOT EXISTS (SELECT 1 FROM evidence_record x"
                    + "   JOIN evidence_version v ON v.tenant_id = x.tenant_id"
                    + "     AND v.evidence_id = x.id AND v.version_no = x.current_version_no"
                    + "   JOIN evidence_upload u ON u.tenant_id = v.tenant_id"
                    + "     AND u.id = v.upload_id"
                    + "   WHERE x.id = l.id AND u.created_at > l.created_at)")
            .param("v", versionId)
            .param("r", requirementId)
            .query(UUID.class)
            .list());
  }

  /** The report that raised a review. */
  public record Submission(
      UUID remediationId, UUID reviewId, List<UUID> evidenceIds, OffsetDateTime reportedAt) {

    public Submission {
      evidenceIds = List.copyOf(evidenceIds);
    }
  }

  public Optional<Submission> submission(UUID versionId, String requirementId, UUID reviewId) {
    return jdbc.sql(
            "SELECT e.remediation_id, e.changes ->> 'reviewId' AS review_id, e.evidence_ids,"
                + " e.created_at"
                + " FROM remediation_event e JOIN remediation r ON r.tenant_id = e.tenant_id"
                + "   AND r.id = e.remediation_id"
                + " WHERE r.version_id = :v AND r.requirement_id = :r AND e.kind = 'submitted'"
                + "   AND (CAST(:w AS text) IS NULL OR e.changes ->> 'reviewId' = CAST(:w AS text))"
                + " ORDER BY e.seq DESC LIMIT 1")
        .param("v", versionId)
        .param("r", requirementId)
        .param("w", reviewId == null ? null : reviewId.toString(), Types.VARCHAR)
        .query((rs, n) ->
            new Submission(
                rs.getObject("remediation_id", UUID.class),
                UUID.fromString(rs.getString("review_id")),
                List.of((UUID[]) rs.getArray("evidence_ids").getArray()),
                rs.getObject("created_at", OffsetDateTime.class)))
        .optional();
  }

  /** All measures of a version, by due date. */
  public List<Measure> all(UUID versionId) {
    return page(versionId, null, null, null, null);
  }

  /** By due date, after the given row; every argument but the version may be null. */
  public List<Measure> page(
      UUID versionId, UUID onlyOwner, LocalDate afterDue, UUID afterId, Integer limit) {
    return jdbc.sql(
            "SELECT * FROM remediation WHERE version_id = :v"
                + " AND (CAST(:o AS uuid) IS NULL OR owner_user_id = CAST(:o AS uuid))"
                + " AND (CAST(:ad AS date) IS NULL"
                + "   OR (due_date, id) > (CAST(:ad AS date), CAST(:ai AS uuid)))"
                + " ORDER BY due_date, id LIMIT CAST(:n AS bigint)")
        .param("v", versionId)
        .param("o", onlyOwner, Types.OTHER)
        .param("ad", afterDue, Types.DATE)
        .param("ai", afterId, Types.OTHER)
        .param("n", limit, Types.BIGINT)
        .query((rs, n) -> measure(rs))
        .list();
  }

  public void update(UUID id, Plan plan, String status, List<UUID> involved) {
    write(() ->
        jdbc.sql(
                "UPDATE remediation SET recommendation = :rec, security_impact = :imp,"
                    + " priority = :p, affected_components = CAST(:comp AS text[]),"
                    + " owner_user_id = :o, due_date = :due, retest_required = :rt, status = :s,"
                    + " involved_user_ids = CAST(:inv AS uuid[]), row_version = row_version + 1,"
                    + " updated_at = now() WHERE id = :id")
            .param("id", id)
            .param("rec", plan.recommendation())
            .param("imp", plan.securityImpact())
            .param("p", plan.priority())
            .param("comp", plan.affectedComponents().toArray(String[]::new))
            .param("o", plan.ownerUserId())
            .param("due", plan.dueDate())
            .param("rt", plan.retestRequired())
            .param("s", status)
            .param("inv", involved.toArray(UUID[]::new))
            .update());
  }

  public void report(UUID id, List<UUID> proof, List<UUID> involved) {
    write(() ->
        jdbc.sql(
                "UPDATE remediation SET status = 'closure_submitted',"
                    + " proof_evidence_ids = CAST(:p AS uuid[]),"
                    + " involved_user_ids = CAST(:inv AS uuid[]), row_version = row_version + 1,"
                    + " updated_at = now() WHERE id = :id")
            .param("id", id)
            .param("p", proof.toArray(UUID[]::new))
            .param("inv", involved.toArray(UUID[]::new))
            .update());
  }

  /** Accepted: closed for good. Rejected: open again. */
  public void decide(UUID id, boolean accepted, UUID decidedBy) {
    write(() ->
        jdbc.sql(
                "UPDATE remediation SET status = CASE WHEN :ok THEN 'closed' ELSE 'open' END,"
                    + " closed_by = CASE WHEN :ok THEN CAST(:by AS uuid) END,"
                    + " closed_at = CASE WHEN :ok THEN clock_timestamp() END, row_version = row_version + 1,"
                    + " updated_at = now() WHERE id = :id")
            .param("id", id)
            .param("ok", accepted)
            .param("by", decidedBy)
            .update());
  }

  public void event(
      UUID remediationId,
      UUID versionId,
      String kind,
      String changesJson,
      List<UUID> evidenceIds,
      String comment,
      UUID actor) {
    write(() ->
        jdbc.sql(
                "INSERT INTO remediation_event (id, tenant_id, remediation_id, version_id, kind,"
                    + " changes, evidence_ids, comment, actor_user_id) VALUES (:id, :t, :m, :v, :k,"
                    + " CAST(:c AS jsonb), CAST(:e AS uuid[]), :text, :by)")
            .param("id", UUID.randomUUID())
            .param("t", TenantContextHolder.require().tenantId())
            .param("m", remediationId)
            .param("v", versionId)
            .param("k", kind)
            .param("c", changesJson)
            .param("e", evidenceIds.toArray(UUID[]::new))
            .param("text", comment, Types.VARCHAR)
            .param("by", actor)
            .update());
  }

  /** Oldest first. */
  public List<Event> events(UUID remediationId) {
    return jdbc.sql(
            "SELECT kind, changes::text AS changes, evidence_ids, comment, actor_user_id, created_at"
                + " FROM remediation_event WHERE remediation_id = :m ORDER BY seq")
        .param("m", remediationId)
        .query((rs, n) ->
            new Event(
                rs.getString("kind"),
                rs.getString("changes"),
                uuids(rs.getArray("evidence_ids")),
                rs.getString("comment"),
                rs.getObject("actor_user_id", UUID.class),
                rs.getObject("created_at", OffsetDateTime.class)))
        .list();
  }

  private static void write(Runnable statement) {
    try {
      statement.run();
    } catch (DataAccessException e) {
      throw refusal(e);
    }
  }

  private static RuntimeException refusal(DataAccessException e) {
    if (e instanceof DuplicateKeyException) {
      return ApiException.conflict(
          "REMEDIATION_ALREADY_OPEN", "There is a measure for this requirement already");
    }
    return switch (DatabaseRefusals.reason(e).orElse("")) {
      case "version_immutable" ->
          ApiException.conflict("VERSION_IMMUTABLE", "The assessment version is closed");
      case "remediation_proof" ->
          new ApiException(
              HttpStatus.UNPROCESSABLE_CONTENT,
              "PROOF_TOO_OLD",
              "Proof has to be handed in after the measure was opened");
      case "remediation_closure" ->
          ApiException.forbidden(
              "SOD_VIOLATION", "Somebody who was not involved has to accept the fix");
      default -> e;
    };
  }

  private static Measure measure(ResultSet rs) throws SQLException {
    return new Measure(
        rs.getObject("id", UUID.class),
        rs.getObject("assessment_id", UUID.class),
        rs.getObject("version_id", UUID.class),
        rs.getString("requirement_id"),
        rs.getObject("carried_from", UUID.class),
        rs.getObject("opened_at", OffsetDateTime.class),
        rs.getString("gap_class"),
        new Plan(
            rs.getString("recommendation"),
            rs.getString("security_impact"),
            rs.getString("priority"),
            List.of((String[]) rs.getArray("affected_components").getArray()),
            rs.getObject("owner_user_id", UUID.class),
            rs.getObject("due_date", LocalDate.class),
            rs.getBoolean("retest_required")),
        rs.getString("status"),
        uuids(rs.getArray("proof_evidence_ids")),
        uuids(rs.getArray("involved_user_ids")),
        rs.getObject("created_by", UUID.class),
        rs.getObject("closed_at", OffsetDateTime.class),
        rs.getLong("row_version"));
  }

  private static List<UUID> uuids(Array array) throws SQLException {
    return List.of((UUID[]) array.getArray());
  }
}
