package com.psc.core.transition.internal.persistence;

import com.psc.core.shared.persistence.DatabaseRefusals;
import com.psc.core.shared.persistence.TenantJdbc;
import com.psc.core.shared.web.ApiException;
import com.psc.core.transition.AssessmentTransitions;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/** Lifecycle and scope through the functions of V45; nothing here writes a table itself. */
@Component
public class AssessmentStateStore {

  /** A scope decision in force. The AI replaces none that a person made or decided on. */
  public record ScopeRow(
      UUID id,
      UUID versionId,
      String component,
      String source,
      String approvalState,
      boolean humanOwned) {}

  private static final String SCOPE =
      "SELECT id, version_id, component_ref AS component, source, approval_state, (source <> 'ai'"
          + " OR person_decided OR approval_state IN ('accepted', 'rejected')) AS human_owned"
          + " FROM scope_decision";

  private final TenantJdbc jdbc;

  AssessmentStateStore(TenantJdbc jdbc) {
    this.jdbc = jdbc;
  }

  public void applyLifecycle(
      UUID versionId,
      long expectedRowVersion,
      String to,
      UUID actor,
      String rationale,
      String conditionsJson) {
    guarded(() ->
        jdbc.sql(
                "SELECT apply_lifecycle_transition(:v, :rv, :to, :a, CAST(:why AS text),"
                    + " CAST(:c AS jsonb))")
            .param("v", versionId)
            .param("rv", expectedRowVersion)
            .param("to", to)
            .param("a", actor)
            .param("why", rationale)
            .param("c", conditionsJson)
            .query(Long.class)
            .single());
  }

  public int createNext(AssessmentTransitions.NextVersion next) {
    return guarded(() ->
        jdbc.sql("SELECT create_next_assessment_version(:r, :id, :rt, CAST(:p AS jsonb), :why)")
            .param("r", next.reviewId())
            .param("id", next.newVersionId())
            .param("rt", next.rulesRuntime())
            .param("p", next.pinsJson())
            .param("why", next.reason())
            .query(Integer.class)
            .single());
  }

  /** The decisions in force of a version. */
  public List<ScopeRow> live(UUID versionId) {
    return jdbc.sql(SCOPE + " WHERE version_id = :v AND approval_state <> 'superseded'")
        .param("v", versionId)
        .query(ScopeRow.class)
        .list();
  }

  /** One proposal at a time per version; the database function takes the same lock. */
  public void lockScope(UUID versionId) {
    jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended('psc:scope:' || :v, 0))")
        .param("v", versionId.toString())
        .query(rs -> {});
  }

  /**
   * The decisions in force for a component, locked until the transaction ends: one, or several
   * whose names differ in capitals only (possible before V45), the one of exactly this name first.
   */
  public List<ScopeRow> lockLive(UUID versionId, String component) {
    return jdbc.sql(
            SCOPE
                + " WHERE version_id = :v AND component_key(component_ref) = component_key(:c)"
                + " AND approval_state <> 'superseded' ORDER BY component_ref <> :c, id FOR UPDATE")
        .param("v", versionId)
        .param("c", component)
        .query(ScopeRow.class)
        .list();
  }

  /** The one of these names that is this component, by the rule of {@link #lockLive}. */
  public Optional<String> sameName(String component, Collection<String> names) {
    return jdbc.sql(
            "SELECT n FROM unnest(CAST(:names AS text[])) n WHERE component_key(n) = component_key(:c)"
                + " ORDER BY n <> :c, n LIMIT 1")
        .param("names", names.toArray(String[]::new))
        .param("c", component)
        .query(String.class)
        .optional();
  }

  public Optional<ScopeRow> lock(UUID id) {
    return jdbc.sql(SCOPE + " WHERE id = :id FOR UPDATE")
        .param("id", id)
        .query(ScopeRow.class)
        .optional();
  }

  /** Returns the decision that this one took the place of. */
  public Optional<UUID> recordScope(
      UUID id,
      UUID versionId,
      String component,
      String category,
      String decision,
      String justification,
      UUID actor,
      UUID agentRunId,
      String citationsJson,
      UUID reviewId) {
    try {
      return guarded(() ->
          jdbc.sql(
                  "SELECT record_scope_decision(:id, :v, :c, CAST(:cat AS text), :d, :j, :a,"
                      + " CAST(:run AS uuid), CAST(:cit AS jsonb), CAST(:r AS uuid))")
              .param("id", id)
              .param("v", versionId)
              .param("c", component)
              .param("cat", category)
              .param("d", decision)
              .param("j", justification)
              .param("a", actor)
              .param("run", agentRunId)
              .param("cit", citationsJson)
              .param("r", reviewId)
              .query((rs, n) -> Optional.ofNullable(rs.getObject(1, UUID.class)))
              .single());
    } catch (DuplicateKeyException e) {
      // Two first decisions on a component at once: there was nothing yet that either could lock.
      throw ApiException.conflict(
          "SCOPE_DECISION_CHANGED", "Somebody has just decided on this component; look again");
    }
  }

  public void decideScope(UUID id, UUID reviewId, boolean approve) {
    guarded(() ->
        jdbc.sql("SELECT decide_scope_decision(:id, :r, :ok)")
            .param("id", id)
            .param("r", reviewId)
            .param("ok", approve)
            .query((rs, n) -> true)
            .single());
  }

  private static <T> T guarded(Supplier<T> write) {
    try {
      return write.get();
    } catch (DataAccessException e) {
      String reason = DatabaseRefusals.reason(e).orElseThrow(() -> e);
      throw switch (reason) {
        case "not_found" -> ApiException.notFound();
        case "version_immutable" ->
            ApiException.conflict("VERSION_IMMUTABLE", "The assessment version is closed");
        case "stale_row_version" ->
            new ApiException(
                HttpStatus.PRECONDITION_FAILED,
                "PRECONDITION_FAILED",
                "The assessment has changed");
        case "lifecycle_state" ->
            ApiException.conflict("LIFECYCLE_STATE", "The assessment is at another step by now");
        case "lifecycle_condition_false" ->
            ApiException.conflict(
                "LIFECYCLE_CONDITION_CHANGED",
                "A condition of this step does not hold any more; look again");
        case "version_request_stale" ->
            ApiException.conflict("VERSION_REQUEST_STALE", "A newer version already exists");
        case "pack_version_not_usable" ->
            ApiException.conflict(
                "PACK_VERSION_NOT_USABLE", "The target pack version is no longer usable");
        case "scope_review_open" ->
            ApiException.conflict(
                "SCOPE_REVIEW_OPEN",
                "The review of the earlier decision is still open; look again");
        case "scope_decision_human_owned" ->
            ApiException.conflict(
                "SCOPE_DECISION_HUMAN_OWNED",
                "A person's or an accepted decision for this component is not replaced by the AI");
        case "scope_decision_decided" ->
            ApiException.conflict("SCOPE_DECISION_DECIDED", "The scope decision is decided");
        case "scope_evidence_missing" ->
            new ApiException(
                HttpStatus.UNPROCESSABLE_CONTENT,
                "SCOPE_EVIDENCE_MISSING",
                "An exclusion needs accepted evidence before it can be approved; attach some first");
        case "scope_decision_granted" ->
            ApiException.conflict(
                "SCOPE_DECISION_GRANTED",
                "An approved scope decision changes only in a new assessment version");
        case "sod_violation" ->
            ApiException.forbidden(
                "SOD_VIOLATION",
                "Whoever proposed an exclusion or attached its evidence cannot approve it");
        default -> e;
      };
    }
  }
}
