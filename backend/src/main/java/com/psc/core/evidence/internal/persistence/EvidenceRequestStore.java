package com.psc.core.evidence.internal.persistence;

import com.psc.core.shared.persistence.DatabaseRefusals;
import com.psc.core.shared.persistence.TenantJdbc;
import com.psc.core.shared.security.TenantContextHolder;
import com.psc.core.shared.web.ApiException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Component;

/** Evidence requests (V26), in the bound tenant under RLS. */
@Component
public class EvidenceRequestStore {

  /** A request with the number of its accepted uploads. */
  public record Request(
      UUID id,
      UUID assessmentId,
      UUID versionId,
      String definitionId,
      List<String> requirementIds,
      UUID ownerUserId,
      LocalDate dueDate,
      String status,
      String blockedReason,
      long rowVersion,
      OffsetDateTime createdAt,
      int acceptedUploads) {

    public Request {
      requirementIds = List.copyOf(requirementIds);
    }
  }

  private static final String SELECT =
      "SELECT r.*, (SELECT count(*) FROM evidence_upload u WHERE u.tenant_id = r.tenant_id"
          + " AND u.evidence_request_id = r.id AND u.stage = 'accepted') AS accepted_uploads"
          + " FROM evidence_request r";

  private final TenantJdbc jdbc;

  EvidenceRequestStore(TenantJdbc jdbc) {
    this.jdbc = jdbc;
  }

  public void insert(
      UUID id,
      UUID assessmentId,
      UUID versionId,
      String definitionId,
      List<String> requirementIds,
      UUID ownerUserId,
      LocalDate dueDate,
      UUID requestedBy) {
    try {
      jdbc.sql(
              "INSERT INTO evidence_request (id, tenant_id, assessment_id, version_id,"
                  + " definition_id, requirement_ids, owner_user_id, due_date, status,"
                  + " requested_by) VALUES (:id, :t, :a, :v, :d, CAST(:r AS text[]), :o, :due,"
                  + " 'requested', :by)")
          .param("id", id)
          .param("t", TenantContextHolder.require().tenantId())
          .param("a", assessmentId)
          .param("v", versionId)
          .param("d", definitionId)
          .param("r", requirementIds.toArray(String[]::new))
          .param("o", ownerUserId)
          .param("due", dueDate)
          .param("by", requestedBy)
          .update();
    } catch (DataAccessException e) {
      throw refusal(e);
    }
  }

  public Optional<Request> find(UUID id) {
    return jdbc.sql(SELECT + " WHERE r.id = :id")
        .param("id", id)
        .query((rs, n) -> request(rs))
        .optional();
  }

  public List<Request> findAll(Collection<UUID> ids) {
    return jdbc.sql(SELECT + " WHERE r.id = ANY(CAST(:ids AS uuid[]))")
        .param("ids", ids.toArray(UUID[]::new))
        .query((rs, n) -> request(rs))
        .list();
  }

  /**
   * Row-locks a request, after the version's shared lock, and then reads it: files accepted while
   * this waited are counted.
   */
  public Optional<Request> lock(UUID id) {
    boolean found =
        jdbc.sql("SELECT status FROM evidence_request WHERE id = :id FOR UPDATE")
            .param("id", id)
            .query(String.class)
            .optional()
            .isPresent();
    return found ? find(id) : Optional.empty();
  }

  /** By due date, after the given row (null = the first page); {@code onlyOwner} may be null. */
  public List<Request> page(
      UUID assessmentId, UUID onlyOwner, LocalDate afterDue, UUID afterId, int limit) {
    return jdbc.sql(
            SELECT
                + " WHERE r.assessment_id = :a"
                + " AND (CAST(:o AS uuid) IS NULL OR r.owner_user_id = CAST(:o AS uuid))"
                + " AND (CAST(:ad AS date) IS NULL"
                + "   OR (r.due_date, r.id) > (CAST(:ad AS date), CAST(:ai AS uuid)))"
                + " ORDER BY r.due_date, r.id LIMIT :n")
        .param("a", assessmentId)
        .param("o", onlyOwner, Types.OTHER)
        .param("ad", afterDue, Types.DATE)
        .param("ai", afterId, Types.OTHER)
        .param("n", limit)
        .query((rs, n) -> request(rs))
        .list();
  }

  /** The open requests of a version. */
  public List<Request> open(UUID versionId) {
    return jdbc.sql(SELECT + " WHERE r.version_id = :v AND r.status <> 'collected'")
        .param("v", versionId)
        .query((rs, n) -> request(rs))
        .list();
  }

  public void update(
      UUID id, UUID ownerUserId, LocalDate dueDate, String status, String blockedReason) {
    try {
      jdbc.sql(
              "UPDATE evidence_request SET owner_user_id = :o, due_date = :due, status = :s,"
                  + " blocked_reason = :b, row_version = row_version + 1, updated_at = now()"
                  + " WHERE id = :id")
          .param("id", id)
          .param("o", ownerUserId)
          .param("due", dueDate)
          .param("s", status)
          .param("b", blockedReason, Types.VARCHAR)
          .update();
    } catch (DataAccessException e) {
      throw refusal(e);
    }
  }

  /**
   * The first accepted upload of a request; a blocked or collected one stays as it is. Waits for a
   * change in progress, which would otherwise miss this upload. True when the status changed.
   */
  public boolean uploadAccepted(UUID requestId) {
    Request request = lock(requestId).orElseThrow();
    if (!"requested".equals(request.status())) {
      return false;
    }
    update(requestId, request.ownerUserId(), request.dueDate(), "partially_collected", null);
    return true;
  }

  /** How many accepted pieces of evidence are mapped to any of the requirements. */
  public int acceptedEvidence(UUID versionId, List<String> requirementIds) {
    return jdbc.sql(
            "SELECT count(DISTINCT v.evidence_id) FROM evidence_mapping m"
                + " JOIN evidence_version v ON v.tenant_id = m.tenant_id"
                + "   AND v.id = m.evidence_version_id"
                + " WHERE m.version_id = :v AND m.requirement_id = ANY (CAST(:r AS text[]))")
        .param("v", versionId)
        .param("r", requirementIds.toArray(String[]::new))
        .query(Integer.class)
        .single();
  }

  /** Definitions that somebody asked for in this version, whatever became of it. */
  public Set<String> everAsked(UUID versionId) {
    return ids(
        "SELECT DISTINCT definition_id FROM evidence_request WHERE version_id = :v", versionId);
  }

  /** Requirements with accepted evidence. */
  public Set<String> evidenced(UUID versionId) {
    return ids(
        "SELECT DISTINCT requirement_id FROM evidence_mapping WHERE version_id = :v", versionId);
  }

  /** Requirements for which evidence was neither requested nor received. */
  public Set<String> notRequested(UUID versionId) {
    return ids(
        "SELECT requirement_id FROM requirement_status WHERE version_id = :v"
            + " AND evidence_collection = 'not_requested'",
        versionId);
  }

  private Set<String> ids(String sql, UUID versionId) {
    return new HashSet<>(jdbc.sql(sql).param("v", versionId).query(String.class).list());
  }

  /** Whom the plan names for a definition; the first in its order. */
  public Map<String, UUID> plannedOwners(UUID versionId) {
    Map<String, UUID> owners = new HashMap<>();
    jdbc.sql(
            "SELECT definition_id, owner_user_id FROM evidence_plan_entry WHERE version_id = :v"
                + " AND definition_id IS NOT NULL AND owner_user_id IS NOT NULL"
                + " AND state = 'planned' ORDER BY ordinal, id")
        .param("v", versionId)
        .query((rs, n) -> owners.putIfAbsent(rs.getString(1), rs.getObject(2, UUID.class)))
        .list();
    return owners;
  }

  /** Requests nobody has answered: neither collected nor blocked with a reason. */
  public int unanswered(UUID versionId) {
    return jdbc.sql(
            "SELECT count(*) FROM evidence_request WHERE version_id = :v"
                + " AND status IN ('requested', 'partially_collected')")
        .param("v", versionId)
        .query(Integer.class)
        .single();
  }

  private static RuntimeException refusal(DataAccessException e) {
    if (e instanceof DuplicateKeyException) {
      return ApiException.conflict(
          "REQUEST_ALREADY_OPEN", "This evidence is already requested in this assessment");
    }
    if (DatabaseRefusals.reason(e).filter("version_immutable"::equals).isPresent()) {
      return ApiException.conflict("VERSION_IMMUTABLE", "The assessment version is closed");
    }
    return e;
  }

  private static Request request(ResultSet rs) throws SQLException {
    return new Request(
        rs.getObject("id", UUID.class),
        rs.getObject("assessment_id", UUID.class),
        rs.getObject("version_id", UUID.class),
        rs.getString("definition_id"),
        List.of((String[]) rs.getArray("requirement_ids").getArray()),
        rs.getObject("owner_user_id", UUID.class),
        rs.getObject("due_date", LocalDate.class),
        rs.getString("status"),
        rs.getString("blocked_reason"),
        rs.getLong("row_version"),
        rs.getObject("created_at", OffsetDateTime.class),
        rs.getInt("accepted_uploads"));
  }
}
