package com.psc.core.transition.internal.persistence;

import com.psc.core.shared.persistence.DatabaseRefusals;
import com.psc.core.shared.persistence.TenantJdbc;
import com.psc.core.shared.security.TenantContextHolder;
import com.psc.core.shared.web.ApiException;
import com.psc.core.shared.web.Reasons;
import com.psc.core.transition.RequirementStatuses.Conclusion;
import com.psc.core.transition.RequirementStatuses.Counts;
import com.psc.core.transition.internal.guard.CurrentStatus;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * Requirement status reads and the guarded writes. Status rows are changed only through the
 * database transition functions (psc_app has no UPDATE on {@code requirement_status}).
 */
@Component
public class StatusStore {

  /** A status row for the API. */
  public record StatusRow(
      CurrentStatus status,
      String packId,
      UUID acceptedBy,
      OffsetDateTime acceptedAt,
      UUID verificationId,
      int ordinal) {}

  /** One write through {@code apply_requirement_transition}. */
  public record Write(
      UUID versionId,
      String requirementId,
      String dimension,
      long expectedRowVersion,
      String to,
      String proposed,
      String verdict,
      String source,
      UUID actor,
      UUID proposalId,
      UUID reviewId,
      List<UUID> ruleEvaluations,
      String reasonsJson,
      UUID verificationId) {}

  /** A proposal record. */
  public record ProposalRecord(
      UUID id,
      UUID versionId,
      String requirementId,
      String dimension,
      String proposedValue,
      String rationale,
      List<UUID> evidenceIds,
      String source,
      UUID author,
      String verdict,
      String resultingValue,
      UUID reviewId) {}

  private static final String COLUMNS =
      "SELECT s.requirement_id, s.critical, s.applicability, s.evidence_collection,"
          + " s.evidence_validation, s.testing, s.finding, s.remediation, s.approval, s.row_version,"
          + " s.accepted_by, s.accepted_at, s.verification_id, s.ordinal, v.pack_id"
          + " FROM requirement_status s JOIN pack_version v ON v.id = s.pack_version_id";

  /** Problem code when a database CHECK refuses a write. */
  public static final String CONSTRAINT_REFUSED = "CONSTRAINT_REFUSED";

  private final TenantJdbc jdbc;

  StatusStore(TenantJdbc jdbc) {
    this.jdbc = jdbc;
  }

  public int enumerate(UUID versionId) {
    return guarded(() ->
        jdbc.sql("SELECT enumerate_requirement_status(:v)")
            .param("v", versionId)
            .query(Integer.class)
            .single());
  }

  /**
   * Takes a shared lock on the version row, so completion (which locks it exclusively) and status
   * changes are serialised, and returns whether the version is closed.
   */
  public boolean lockVersionShared(UUID versionId) {
    return jdbc.sql(
            "SELECT immutable_at IS NOT NULL FROM assessment_version WHERE id = :v FOR SHARE")
        .param("v", versionId)
        .query(Boolean.class)
        .optional()
        .orElseThrow(ApiException::notFound);
  }

  /**
   * Row-locks a requirement status in the caller's tenant (definer {@code lock_requirement_status},
   * psc_app has no UPDATE privilege) and returns its row version. Callers take the version's shared
   * lock first.
   */
  public long lockRow(UUID versionId, String requirementId) {
    return guarded(() ->
        jdbc.sql("SELECT lock_requirement_status(:v, :r)")
            .param("v", versionId)
            .param("r", requirementId)
            .query(Long.class)
            .single());
  }

  /**
   * Reads the current values without a lock (psc_app has no UPDATE privilege on the table). The
   * write is optimistic: the transition function locks the row and refuses a changed row version,
   * so guards always decide on the values the write replaces.
   */
  public Optional<CurrentStatus> read(UUID versionId, String requirementId) {
    return jdbc.sql(
            "SELECT requirement_id, critical, applicability, evidence_collection,"
                + " evidence_validation, testing, finding, remediation, approval, row_version"
                + " FROM requirement_status WHERE version_id = :v AND requirement_id = :r")
        .param("v", versionId)
        .param("r", requirementId)
        .query((rs, n) -> current(rs))
        .optional();
  }

  public Optional<StatusRow> find(UUID versionId, String requirementId) {
    return jdbc.sql(COLUMNS + " WHERE s.version_id = :v AND s.requirement_id = :r")
        .param("v", versionId)
        .param("r", requirementId)
        .query((rs, n) -> row(rs))
        .optional();
  }

  /** Catalogue order, keyset by ordinal and requirement id. */
  public List<StatusRow> page(UUID versionId, Integer afterOrdinal, String afterId, int limit) {
    return jdbc.sql(
            COLUMNS
                + " WHERE s.version_id = :v AND (CAST(:o AS integer) IS NULL"
                + "   OR (s.ordinal, s.requirement_id) > (CAST(:o AS integer), CAST(:i AS text)))"
                + " ORDER BY s.ordinal, s.requirement_id LIMIT :l")
        .param("v", versionId)
        .param("o", afterOrdinal)
        .param("i", afterId)
        .param("l", limit)
        .query((rs, n) -> row(rs))
        .list();
  }

  public long apply(Write w) {
    return guarded(
        () ->
            jdbc.sql(
                    "SELECT apply_requirement_transition(:v, :r, :d, :rv, :to, :p, :verdict, :src, :a,"
                        + " :prop, :rev, CAST(:ev AS uuid[]), CAST(:reasons AS jsonb), :ver)")
                .param("v", w.versionId())
                .param("r", w.requirementId())
                .param("d", w.dimension())
                .param("rv", w.expectedRowVersion())
                .param("to", w.to())
                .param("p", w.proposed())
                .param("verdict", w.verdict())
                .param("src", w.source())
                .param("a", w.actor())
                .param("prop", w.proposalId())
                .param("rev", w.reviewId())
                .param("ev", w.ruleEvaluations().toArray(UUID[]::new))
                .param("reasons", w.reasonsJson())
                .param("ver", w.verificationId())
                .query(Long.class)
                .single(),
        true);
  }

  public long recordAcceptance(
      UUID versionId,
      String requirementId,
      long expectedRowVersion,
      UUID actor,
      boolean accept,
      String reasonsJson) {
    return guarded(() ->
        jdbc.sql(
                "SELECT record_requirement_acceptance(:v, :r, :rv, :a, :ok, CAST(:reasons AS jsonb))")
            .param("v", versionId)
            .param("r", requirementId)
            .param("rv", expectedRowVersion)
            .param("a", actor)
            .param("ok", accept)
            .param("reasons", reasonsJson)
            .query(Long.class)
            .single());
  }

  public void insertProposal(ProposalRecord p) {
    guarded(() ->
        jdbc.sql(
                "INSERT INTO status_proposal (id, tenant_id, version_id, requirement_id, dimension,"
                    + " proposed_value, rationale, evidence_ids, source, author_id, verdict,"
                    + " resulting_value, review_id) VALUES (:id, :t, :v, :r, :d, :pv, :rat,"
                    + " CAST(:ev AS uuid[]), :src, :a, :verdict, :res, :rev)")
            .param("id", p.id())
            .param("t", TenantContextHolder.require().tenantId())
            .param("v", p.versionId())
            .param("r", p.requirementId())
            .param("d", p.dimension())
            .param("pv", p.proposedValue())
            .param("rat", p.rationale())
            .param("ev", p.evidenceIds().toArray(UUID[]::new))
            .param("src", p.source())
            .param("a", p.author())
            .param("verdict", p.verdict())
            .param("res", p.resultingValue())
            .param("rev", p.reviewId())
            .update());
  }

  /**
   * Who set a dimension's current value: the source of its latest history row ({@code core} when
   * none), and whether the requirement's conclusion carries a human acceptance.
   */
  public record Ownership(String source, boolean accepted) {}

  public Ownership ownership(UUID versionId, String requirementId, String dimension) {
    String source =
        jdbc.sql(
                "SELECT source FROM requirement_status_history WHERE version_id = :v"
                    + " AND requirement_id = :r AND dimension = :d"
                    + " ORDER BY row_version DESC, created_at DESC LIMIT 1")
            .param("v", versionId)
            .param("r", requirementId)
            .param("d", dimension)
            .query(String.class)
            .optional()
            .orElse("core");
    boolean accepted =
        jdbc.sql(
                "SELECT accepted_by IS NOT NULL FROM requirement_status"
                    + " WHERE version_id = :v AND requirement_id = :r")
            .param("v", versionId)
            .param("r", requirementId)
            .query(Boolean.class)
            .optional()
            .orElse(false);
    return new Ownership(source, accepted);
  }

  /**
   * Authors of every proposal on the requirement's dimensions in this version (SoD, G15). Whoever
   * decided about an earlier repair had no part in it and may decide about the next one; so may
   * whoever confirmed an earlier critical result, if {@code exceptConfirmations}.
   */
  public Set<UUID> proposalAuthors(
      UUID versionId, String requirementId, List<String> dimensions, boolean exceptConfirmations) {
    return new HashSet<>(
        jdbc.sql(
                "SELECT DISTINCT author_id FROM status_proposal WHERE version_id = :v"
                    + " AND requirement_id = :r AND dimension = ANY(CAST(:d AS text[]))"
                    + " AND author_id IS NOT NULL"
                    + " AND NOT (dimension = 'remediation' AND source = 'review')"
                    + " AND NOT (:c AND source = 'review' AND EXISTS (SELECT 1"
                    + "   FROM requirement_status_history h JOIN verification_record c"
                    + "     ON c.tenant_id = h.tenant_id AND c.review_id = h.review_id"
                    + "   WHERE h.tenant_id = status_proposal.tenant_id"
                    + "     AND h.version_id = status_proposal.version_id"
                    + "     AND h.proposal_id = status_proposal.id))")
            .param("c", exceptConfirmations)
            .param("v", versionId)
            .param("r", requirementId)
            .param("d", dimensions.toArray(String[]::new))
            .query(UUID.class)
            .list());
  }

  /** Evidence ids a proposal cited, if it belongs to this version and requirement. */
  public List<UUID> proposalEvidenceIds(UUID proposalId, UUID versionId, String requirementId) {
    return jdbc.sql(
            "SELECT evidence_ids FROM status_proposal WHERE id = :id AND version_id = :v"
                + " AND requirement_id = :r")
        .param("id", proposalId)
        .param("v", versionId)
        .param("r", requirementId)
        .query((rs, n) -> List.of((UUID[]) rs.getArray(1).getArray()))
        .optional()
        .orElse(List.of());
  }

  /** A proposal as shown on the requirement's page. */
  public record ProposalRow(
      UUID id,
      String dimension,
      String proposedValue,
      String resultingValue,
      String verdict,
      String rationale,
      String source,
      UUID author,
      UUID reviewId,
      OffsetDateTime createdAt) {}

  /** The latest proposals, newest first. */
  public List<ProposalRow> proposals(UUID versionId, String requirementId, int limit) {
    return jdbc.sql(
            "SELECT id, dimension, proposed_value, resulting_value, verdict, rationale, source,"
                + " author_id, review_id, created_at FROM status_proposal WHERE version_id = :v"
                + " AND requirement_id = :r ORDER BY created_at DESC, id LIMIT :l")
        .param("v", versionId)
        .param("r", requirementId)
        .param("l", limit)
        .query((rs, n) ->
            new ProposalRow(
                rs.getObject("id", UUID.class),
                rs.getString("dimension"),
                rs.getString("proposed_value"),
                rs.getString("resulting_value"),
                rs.getString("verdict"),
                rs.getString("rationale"),
                rs.getString("source"),
                rs.getObject("author_id", UUID.class),
                rs.getObject("review_id", UUID.class),
                rs.getObject("created_at", OffsetDateTime.class)))
        .list();
  }

  /** Whether the latest conclusion of {@code s} was made on evidence that was withdrawn since. */
  private static final String ON_LOST_EVIDENCE =
      "EXISTS (SELECT 1 FROM (SELECT q.evidence_versions, q.created_at"
          + " FROM status_proposal q"
          + " WHERE q.tenant_id = s.tenant_id AND q.version_id = s.version_id"
          + " AND q.requirement_id = s.requirement_id AND q.dimension = 'finding'"
          + " ORDER BY q.created_at DESC, q.id LIMIT 1) p, unnest(p.evidence_versions) AS u (id)"
          + " WHERE NOT EXISTS (SELECT 1 FROM evidence_mapping m WHERE m.tenant_id = s.tenant_id"
          + "   AND m.version_id = s.version_id AND m.requirement_id = s.requirement_id"
          + "   AND m.evidence_version_id = u.id)"
          // It may still belong to the requirement through another accepted offer.
          + " OR EXISTS (SELECT 1 FROM evidence_share h WHERE h.tenant_id = s.tenant_id"
          + "   AND h.version_id = s.version_id AND h.evidence_version_id = u.id"
          + "   AND s.requirement_id = ANY (h.requirement_ids) AND h.status = 'withdrawn'"
          + "   AND h.decided_by IS NOT NULL AND h.withdrawn_at > p.created_at"
          + "   AND NOT h.after_closure))";

  /** Whether the finding is exactly what a person said last, on the evidence of today (V40). */
  public boolean statedByPerson(UUID versionId, String requirementId) {
    return jdbc.sql("SELECT finding_stated_by_person(:t, :v, :r)")
        .param("t", TenantContextHolder.require().tenantId())
        .param("v", versionId)
        .param("r", requirementId)
        .query(Boolean.class)
        .single();
  }

  /** Whether the latest conclusion was made on evidence that no longer belongs to it. */
  public boolean restsOnLostEvidence(UUID versionId, String requirementId) {
    return jdbc.sql(
            "SELECT EXISTS (SELECT 1 FROM requirement_status s WHERE s.version_id = :v"
                + " AND s.requirement_id = :r AND "
                + ON_LOST_EVIDENCE
                + ")")
        .param("v", versionId)
        .param("r", requirementId)
        .query(Boolean.class)
        .single();
  }

  /**
   * Concluded requirements whose conclusion was made on evidence that was replaced or withdrawn
   * since.
   */
  public List<String> concludedOnReplacedEvidence(UUID versionId) {
    return jdbc.sql(
            "SELECT s.requirement_id FROM requirement_status s JOIN LATERAL (SELECT"
                + " q.evidence_versions FROM status_proposal q WHERE q.tenant_id = s.tenant_id"
                + " AND q.version_id = s.version_id AND q.requirement_id = s.requirement_id"
                + " AND q.dimension = 'finding' ORDER BY q.created_at DESC, q.id LIMIT 1) p ON true"
                + " WHERE s.version_id = :v AND s.finding IN ('satisfied', 'not_satisfied')"
                + " AND (EXISTS (SELECT 1 FROM evidence_mapping m"
                + "   JOIN evidence_version e ON e.tenant_id = m.tenant_id"
                + "     AND e.id = m.evidence_version_id"
                + "   JOIN evidence_record r ON r.tenant_id = e.tenant_id AND r.id = e.evidence_id"
                + "     AND r.current_version_no > e.version_no"
                + "   WHERE m.tenant_id = s.tenant_id AND m.version_id = s.version_id"
                + "     AND m.requirement_id = s.requirement_id"
                + "     AND (p.evidence_versions IS NULL OR e.id = ANY (p.evidence_versions)))"
                + " OR "
                + ON_LOST_EVIDENCE
                + ") ORDER BY s.ordinal, s.requirement_id")
        .param("v", versionId)
        .query(String.class)
        .list();
  }

  /** Whether the task is the confirmation of a critical result by a second person (G5). */
  public boolean isConfirmation(UUID reviewId) {
    return jdbc.sql(
            "SELECT EXISTS (SELECT 1 FROM review_task WHERE id = :id"
                + " AND kind = 'verification_escalation')")
        .param("id", reviewId)
        .query(Boolean.class)
        .single();
  }

  /**
   * Records that the caller, who approved the review, confirms the proposed conclusion on exactly
   * the evidence and answers it was made on (V36 checks all of it again).
   */
  public void confirm(
      UUID versionId, String requirementId, UUID reviewId, UUID proposalId, UUID verifiedBy) {
    try {
      jdbc.sql(
              "INSERT INTO verification_record (id, tenant_id, version_id, requirement_id,"
                  + " review_id, proposal_id, verified_by) VALUES (:id, :t, :v, :r, :rev, :p, :u)")
          .param("id", UUID.randomUUID())
          .param("t", TenantContextHolder.require().tenantId())
          .param("v", versionId)
          .param("r", requirementId)
          .param("rev", reviewId)
          .param("p", proposalId)
          .param("u", verifiedBy)
          .update();
    } catch (DataAccessException e) {
      throw switch (DatabaseRefusals.reason(e).orElseThrow(() -> e)) {
        case "verification_own" ->
            ApiException.forbidden(
                "SOD_VIOLATION", "The reviewer requested or contributed to the reviewed subject");
        case "verification_outdated", "verification_invalid" ->
            ApiException.conflict(
                "REVIEW_SUBJECT_CHANGED",
                "The evidence or the answers changed after the conclusion; conclude again");
        default -> e;
      };
    }
  }

  /** Whether the evidence and the answers are still those the proposal was made on. */
  public boolean basisUnchanged(UUID proposalId) {
    return jdbc.sql(
            "SELECT p.evidence_versions IS NOT DISTINCT FROM b.evidence_versions"
                + " AND p.readings IS NOT DISTINCT FROM b.readings FROM status_proposal p,"
                + " LATERAL evidence_basis(p.tenant_id, p.version_id, p.requirement_id) b"
                + " WHERE p.id = :p")
        .param("p", proposalId)
        .query(Boolean.class)
        .optional()
        .orElse(false);
  }

  private static final String STILL_VALID =
      "EXISTS (SELECT 1 FROM evidence_basis(c.tenant_id, c.version_id, c.requirement_id) b"
          + " WHERE b.evidence_versions = c.evidence_versions AND b.readings = c.readings)";

  /**
   * The confirmation of the requirement's result by a second person. It counts only for the
   * decision it was made with: whatever reopens the result later, another conclusion needs another
   * one.
   */
  public Optional<UUID> confirmation(UUID versionId, String requirementId, UUID reviewId) {
    if (reviewId == null) {
      return Optional.empty();
    }
    return jdbc.sql(
            "SELECT c.id FROM verification_record c WHERE c.version_id = :v"
                + " AND c.requirement_id = :r AND c.review_id = :rev AND "
                + STILL_VALID)
        .param("rev", reviewId)
        .param("v", versionId)
        .param("r", requirementId)
        .query(UUID.class)
        .optional();
  }

  /** Satisfied critical requirements whose confirmation no longer counts. */
  public List<String> confirmationOutdated(UUID versionId) {
    return jdbc.sql(
            "SELECT s.requirement_id FROM requirement_status s JOIN verification_record c"
                + " ON c.tenant_id = s.tenant_id AND c.id = s.verification_id"
                + " WHERE s.version_id = :v AND s.critical AND s.finding = 'satisfied' AND NOT ("
                + STILL_VALID
                + ") ORDER BY s.ordinal, s.requirement_id")
        .param("v", versionId)
        .query(String.class)
        .list();
  }

  /** The latest proposal of a finding per requirement. */
  public Map<String, Conclusion> conclusions(UUID versionId) {
    Map<String, Conclusion> latest = new HashMap<>();
    jdbc.sql(
            "SELECT p.*, o.rationale AS o_rationale, o.source AS o_source FROM (SELECT DISTINCT ON"
                + " (requirement_id) requirement_id, rationale, evidence_ids, source, author_id,"
                + " created_at, proposed_value, resulting_value FROM status_proposal"
                + " WHERE version_id = :v AND dimension = 'finding'"
                + " ORDER BY requirement_id, created_at DESC, id) p"
                + " LEFT JOIN LATERAL (SELECT rationale, source FROM status_proposal q"
                + " WHERE p.source = 'review' AND q.version_id = :v AND q.dimension = 'finding'"
                + " AND q.requirement_id = p.requirement_id AND q.source <> 'review'"
                + " AND q.proposed_value = p.proposed_value AND q.created_at <= p.created_at"
                + " ORDER BY q.created_at DESC, q.id LIMIT 1) o ON true")
        .param("v", versionId)
        .query((rs, n) ->
            latest.put(
                rs.getString("requirement_id"),
                new Conclusion(
                    rs.getString("rationale"),
                    List.of((UUID[]) rs.getArray("evidence_ids").getArray()),
                    rs.getString("source"),
                    rs.getObject("author_id", UUID.class),
                    rs.getObject("created_at", OffsetDateTime.class),
                    rs.getString("proposed_value"),
                    rs.getString("resulting_value"),
                    rs.getString("o_source") == null
                        ? null
                        : new Conclusion.Original(
                            rs.getString("o_rationale"), rs.getString("o_source")))))
        .list();
    return latest;
  }

  public Map<String, String> applicabilityReasons(UUID versionId) {
    Map<String, String> reasons = new HashMap<>();
    jdbc.sql(
            "SELECT p.requirement_id, p.rationale FROM (SELECT DISTINCT ON (requirement_id)"
                + " requirement_id, rationale, resulting_value FROM status_proposal"
                + " WHERE version_id = :v AND dimension = 'applicability'"
                + " ORDER BY requirement_id, created_at DESC, id) p JOIN requirement_status s"
                + " ON s.version_id = :v AND s.requirement_id = p.requirement_id"
                + " AND s.applicability = p.resulting_value")
        .param("v", versionId)
        .query(rs -> {
          reasons.put(rs.getString(1), rs.getString(2));
        });
    return reasons;
  }

  /** A change of a value; {@code reasonsJson} holds the guards' codes and messages. */
  public record ChangeRow(
      String dimension,
      String from,
      String to,
      String source,
      String reasonsJson,
      OffsetDateTime createdAt) {}

  /** The latest changes, newest first. */
  public List<ChangeRow> changes(UUID versionId, String requirementId, int limit) {
    return jdbc.sql(
            "SELECT dimension, from_value, to_value, source, reasons::text AS reasons, created_at"
                + " FROM requirement_status_history WHERE version_id = :v AND requirement_id = :r"
                + " ORDER BY row_version DESC, created_at DESC LIMIT :l")
        .param("v", versionId)
        .param("r", requirementId)
        .param("l", limit)
        .query((rs, n) ->
            new ChangeRow(
                rs.getString("dimension"),
                rs.getString("from_value"),
                rs.getString("to_value"),
                rs.getString("source"),
                rs.getString("reasons"),
                rs.getObject("created_at", OffsetDateTime.class)))
        .list();
  }

  private static final Set<String> LEFT_OUT =
      Set.of("not_applicable", "not_applicable_pending_approval");

  private static final Set<String> NO_CONCLUSION =
      Set.of("not_assessed", "assessment_in_progress", "not_applicable");

  /** True for a value that a change can make wrong: left out, or concluded. */
  public static boolean stands(String dimension, String value) {
    return "applicability".equals(dimension)
        ? LEFT_OUT.contains(value)
        : !NO_CONCLUSION.contains(value);
  }

  /**
   * What stands: not applicable, approved or not, or a conclusion, accepted or not. It was decided
   * when somebody last proposed it; approving or accepting it later decides nothing new.
   */
  public List<com.psc.core.transition.RequirementStatuses.Decided> decided(UUID versionId) {
    return jdbc.sql(
            "SELECT s.requirement_id, d.dimension, d.value, (SELECT max(p.created_at)"
                + " FROM status_proposal p WHERE p.version_id = s.version_id"
                + " AND p.requirement_id = s.requirement_id AND p.dimension = d.dimension"
                + " AND p.source <> 'review') AS changed_at FROM requirement_status s"
                + " CROSS JOIN LATERAL (SELECT CASE WHEN s.applicability = ANY(CAST(:out AS text[]))"
                + " THEN 'applicability' ELSE 'finding' END AS dimension,"
                + " CASE WHEN s.applicability = ANY(CAST(:out AS text[])) THEN s.applicability"
                + " ELSE s.finding END AS value) d WHERE s.version_id = :v"
                + " AND (d.dimension = 'applicability' OR d.value <> ALL(CAST(:none AS text[])))"
                + " ORDER BY s.ordinal")
        .param("v", versionId)
        .param("out", LEFT_OUT.toArray(String[]::new))
        .param("none", NO_CONCLUSION.toArray(String[]::new))
        .query(com.psc.core.transition.RequirementStatuses.Decided.class)
        .list();
  }

  /** Who wrote a proposal: a code of {@code Source}. */
  public Optional<String> proposalSource(UUID proposalId) {
    return jdbc.sql("SELECT source FROM status_proposal WHERE id = :id")
        .param("id", proposalId)
        .query(String.class)
        .optional();
  }

  /** Requirements that are not applicable where the last proposal of that came from the AI. */
  public List<String> notApplicableByAi(UUID versionId) {
    return jdbc.sql(
            "SELECT s.requirement_id FROM requirement_status s WHERE s.version_id = :v"
                + " AND s.applicability = 'not_applicable' AND 'ai' = (SELECT p.source"
                + " FROM status_proposal p WHERE p.version_id = s.version_id"
                + " AND p.requirement_id = s.requirement_id AND p.dimension = 'applicability'"
                + " AND p.proposed_value = 'not_applicable' AND p.source <> 'review'"
                + " ORDER BY p.created_at DESC LIMIT 1) ORDER BY s.requirement_id")
        .param("v", versionId)
        .query(String.class)
        .list();
  }

  public Optional<String> proposalRationale(UUID proposalId) {
    return jdbc.sql("SELECT rationale FROM status_proposal WHERE id = :id")
        .param("id", proposalId)
        .query(String.class)
        .optional();
  }

  /** Only an approved "not applicable" is exempt, not one that waits for approval. */
  private static final String APPLIES = "s.applicability <> 'not_applicable'";

  /** The reason if a person said last that the evidence of requirement {@code s} is missing. */
  private static final String WHY_MISSING =
      "(SELECT CASE WHEN p.source = 'human' AND p.proposed_value = 'missing' THEN p.rationale END"
          + " FROM status_proposal p WHERE p.version_id = s.version_id"
          + " AND p.requirement_id = s.requirement_id AND p.dimension = 'evidence_validation'"
          + " AND s.evidence_validation = 'missing' ORDER BY p.created_at DESC, p.id LIMIT 1)";

  public Counts counts(UUID versionId) {
    return jdbc.sql(
            "SELECT count(*),"
                + " count(*) FILTER (WHERE applicability = 'applicable'),"
                + " count(*) FILTER (WHERE applicability = 'not_applicable'),"
                + " count(*) FILTER (WHERE applicability = 'conditionally_applicable'),"
                + " count(*) FILTER (WHERE applicability = 'undetermined'),"
                + " count(*) FILTER (WHERE applicability = 'not_applicable_pending_approval'),"
                + " count(*) FILTER (WHERE finding IN ('not_assessed', 'assessment_in_progress')),"
                + " count(*) FILTER (WHERE applicability <> 'not_applicable' AND finding IN"
                + "   ('not_satisfied', 'insufficient_evidence', 'missing_evidence',"
                + "    'conflicting_evidence', 'undetermined', 'blocked', 'specialist_review_required',"
                + "    'assessor_review_required')),"
                + " count(*) FILTER (WHERE finding = 'satisfied' AND testing = 'blocked'),"
                + " count(*) FILTER (WHERE testing NOT IN ('not_required', 'blocked')),"
                + " count(*) FILTER (WHERE testing IN ('planned', 'awaiting_authorization')),"
                + " count(*) FILTER (WHERE testing IN ('authorized', 'running', 'pending_results')),"
                + " count(*) FILTER (WHERE finding = 'satisfied' AND testing IN ('planned',"
                + "   'awaiting_authorization', 'authorized', 'running', 'pending_results', 'cancelled')),"
                + " count(*) FILTER (WHERE "
                + APPLIES
                + " AND s.evidence_collection <> 'not_requested')"
                + " FROM requirement_status s WHERE s.version_id = :v")
        .param("v", versionId)
        .query((rs, n) ->
            new Counts(
                rs.getInt(1),
                rs.getInt(2),
                rs.getInt(3),
                rs.getInt(4),
                rs.getInt(5),
                rs.getInt(6),
                rs.getInt(7),
                rs.getInt(8),
                rs.getInt(9),
                rs.getInt(10),
                rs.getInt(11),
                rs.getInt(12),
                rs.getInt(13),
                rs.getInt(14)))
        .single();
  }

  /**
   * Nobody asked for evidence or received any, and no person said with a reason that it is missing.
   */
  public List<String> evidenceNotRequested(UUID versionId) {
    record Open(String requirementId, String whyMissing) {}
    return jdbc
        .sql(
            "SELECT s.requirement_id, "
                + WHY_MISSING
                + " FROM requirement_status s WHERE s.version_id = :v AND "
                + APPLIES
                + " AND s.evidence_collection = 'not_requested' ORDER BY s.ordinal, s.requirement_id")
        .param("v", versionId)
        .query((rs, n) -> new Open(rs.getString(1), rs.getString(2)))
        .list()
        .stream()
        .filter(open -> !Reasons.visible(open.whyMissing()))
        .map(Open::requirementId)
        .toList();
  }

  public List<String> undetermined(UUID versionId, int limit) {
    return jdbc.sql(
            "SELECT requirement_id FROM requirement_status WHERE version_id = :v"
                + " AND applicability = 'undetermined' ORDER BY ordinal, requirement_id LIMIT :l")
        .param("v", versionId)
        .param("l", limit)
        .query(String.class)
        .list();
  }

  private static <T> T guarded(java.util.function.Supplier<T> write) {
    return guarded(write, false);
  }

  /**
   * Maps database refusals to problems. {@code statusWrite}: a CHECK refusal on a status write is a
   * combination no guard caught (409); on other writes it is invalid input (400), re-review N2.
   */
  private static <T> T guarded(java.util.function.Supplier<T> write, boolean statusWrite) {
    try {
      return write.get();
    } catch (DataAccessException e) {
      if (DatabaseRefusals.checkViolation(e)) {
        // Never a 500 (review M1).
        throw statusWrite
            ? ApiException.conflict(
                CONSTRAINT_REFUSED, "The change conflicts with the requirement's other dimensions")
            : ApiException.badRequest("INVALID_REQUEST", "The request is not valid");
      }
      String reason = DatabaseRefusals.reason(e).orElseThrow(() -> e);
      throw switch (reason) {
        case "version_immutable" ->
            ApiException.conflict("VERSION_IMMUTABLE", "The assessment version is closed");
        case "stale_row_version" ->
            new ApiException(
                HttpStatus.PRECONDITION_FAILED,
                "PRECONDITION_FAILED",
                "The requirement status has changed");
        case "not_found" -> ApiException.notFound();
        case "not_concluded" ->
            ApiException.conflict(
                "NOT_CONCLUDED", "Only a concluded finding can be accepted or rejected");
        case "sod_violation" ->
            ApiException.forbidden(
                "GUARDRAIL_G15_SOD_AUTHOR", "The proposal author may not accept it");
        case "actor_mismatch" ->
            ApiException.forbidden("ACTOR_MISMATCH", "The actor is not the signed-in user");
        default -> e;
      };
    }
  }

  private static CurrentStatus current(ResultSet rs) throws SQLException {
    return new CurrentStatus(
        rs.getString("requirement_id"),
        rs.getBoolean("critical"),
        rs.getString("applicability"),
        rs.getString("evidence_collection"),
        rs.getString("evidence_validation"),
        rs.getString("testing"),
        rs.getString("finding"),
        rs.getString("remediation"),
        rs.getString("approval"),
        rs.getLong("row_version"));
  }

  private static StatusRow row(ResultSet rs) throws SQLException {
    return new StatusRow(
        current(rs),
        rs.getString("pack_id"),
        rs.getObject("accepted_by", UUID.class),
        rs.getObject("accepted_at", OffsetDateTime.class),
        rs.getObject("verification_id", UUID.class),
        rs.getInt("ordinal"));
  }
}
