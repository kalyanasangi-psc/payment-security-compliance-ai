package com.psc.core.evidence.internal.persistence;

import com.psc.core.evidence.EvidenceDirectory;
import com.psc.core.packregistry.PackCatalogue.EvidenceDefinition;
import com.psc.core.shared.persistence.DatabaseRefusals;
import com.psc.core.shared.persistence.TenantJdbc;
import com.psc.core.shared.security.TenantContextHolder;
import com.psc.core.shared.web.ApiException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;

/** What people read in evidence (V27). The database keeps its rules independently of this class. */
@Component
public class ReadingStore {

  /**
   * The current version of a record, with where its cleaned file is. {@code provider} and {@code
   * capability}: what it was read from, null for an uploaded file.
   */
  public record Source(
      UUID evidenceId,
      UUID assessmentId,
      UUID evidenceVersionId,
      int versionNo,
      String objectKey,
      String sha256,
      UUID collectedBy,
      Set<UUID> connectedBy,
      String provider,
      String capability,
      OffsetDateTime createdAt) {

    public Source {
      connectedBy = Set.copyOf(connectedBy);
    }

    /** Whoever had it collected, planned that or gave the access does not record what it shows. */
    public boolean contributedBy(UUID user) {
      return user.equals(collectedBy) || connectedBy.contains(user);
    }
  }

  /** Evidence of a requirement, current versions only. */
  public record Item(
      UUID evidenceId,
      UUID evidenceVersionId,
      int versionNo,
      String fileName,
      String trustLevel,
      UUID collectedBy,
      Set<UUID> connectedBy,
      OffsetDateTime createdAt,
      String provider,
      UUID assessmentId) {

    public Item {
      connectedBy = Set.copyOf(connectedBy);
    }
  }

  /** A reading to store. */
  public record NewReading(
      UUID id,
      UUID evidenceVersionId,
      UUID versionId,
      String definitionId,
      String factKey,
      List<String> requirementIds,
      String answersJson,
      List<String> procedureTypes,
      LocalDate evidenceDate,
      UUID recordedBy,
      String collectedAnswersJson) {

    public NewReading {
      requirementIds = List.copyOf(requirementIds);
      procedureTypes = List.copyOf(procedureTypes);
    }
  }

  /**
   * A stored reading; {@code latest} = no later one for the same evidence and definition, {@code
   * mapped} = the evidence still belongs to the requirement (it does not once a linked assessment's
   * evidence was withdrawn).
   */
  public record Reading(
      UUID evidenceId,
      UUID evidenceVersionId,
      boolean currentVersion,
      boolean latest,
      boolean mapped,
      String trustLevel,
      String definitionId,
      String factKey,
      String answersJson,
      List<String> procedureTypes,
      LocalDate evidenceDate,
      UUID recordedBy,
      OffsetDateTime createdAt,
      OffsetDateTime receivedAt,
      String collectedAnswersJson) {

    public Reading {
      procedureTypes = List.copyOf(procedureTypes);
    }

    /** Whether it counts: superseded files and answers do not, nor does withdrawn evidence. */
    public boolean counts() {
      return currentVersion && latest && mapped;
    }
  }

  /** Joins version {@code v} to the connection and plan it was collected through, if any. */
  static final String CONNECTION =
      " LEFT JOIN evidence_upload cu ON cu.tenant_id = v.tenant_id AND cu.id = v.upload_id"
          + " LEFT JOIN evidence_collection_job cj ON cj.tenant_id = cu.tenant_id"
          + "   AND cj.id = cu.collection_job_id"
          + " LEFT JOIN connection c ON c.tenant_id = cj.tenant_id AND c.id = cj.connection_id"
          + " LEFT JOIN evidence_collection_plan cp ON cp.tenant_id = cj.tenant_id"
          + "   AND cp.id = cj.plan_id"
          + " LEFT JOIN security_test_job tj ON tj.tenant_id = cu.tenant_id"
          + "   AND tj.id = cu.test_job_id";

  /** From which system it comes, or null for an uploaded file; needs {@link #CONNECTION}. */
  static final String PROVIDER =
      " CASE WHEN tj.id IS NOT NULL THEN '"
          + EvidenceDefinition.SECURITY_TEST
          + "' ELSE c.provider END AS provider";

  /**
   * Who connected the system or ever planned the collection, or wrote the plan of the security
   * test; needs {@link #CONNECTION}.
   */
  static final String CONNECTED_BY =
      " CASE WHEN c.id IS NOT NULL THEN array_append(cp.planners, c.created_by)"
          + " WHEN tj.id IS NOT NULL THEN ARRAY(SELECT DISTINCT tr.author_id"
          + "   FROM security_test_plan_revision tr WHERE tr.tenant_id = tj.tenant_id"
          + "   AND tr.plan_id = tj.plan_id) ELSE '{}'::uuid[] END"
          + " AS connected_by";

  static Set<UUID> connectedBy(ResultSet rs) throws SQLException {
    return Set.copyOf(List.of((UUID[]) rs.getArray("connected_by").getArray()));
  }

  private final TenantJdbc jdbc;

  ReadingStore(TenantJdbc jdbc) {
    this.jdbc = jdbc;
  }

  public Optional<Source> source(UUID evidenceId) {
    return jdbc.sql(
            "SELECT r.id, r.assessment_id, v.id AS version_id, v.version_no, v.object_key,"
                + " v.integrity_sha256, v.collected_by, v.created_at, "
                + PROVIDER
                + ", coalesce(tj.test_id, cp.capability) AS capability,"
                + CONNECTED_BY
                + " FROM evidence_record r JOIN evidence_version v ON v.tenant_id = r.tenant_id"
                + " AND v.evidence_id = r.id AND v.version_no = r.current_version_no"
                + CONNECTION
                + " WHERE r.id = :id")
        .param("id", evidenceId)
        .query((rs, n) ->
            new Source(
                rs.getObject("id", UUID.class),
                rs.getObject("assessment_id", UUID.class),
                rs.getObject("version_id", UUID.class),
                rs.getInt("version_no"),
                rs.getString("object_key"),
                rs.getString("integrity_sha256"),
                rs.getObject("collected_by", UUID.class),
                connectedBy(rs),
                rs.getString("provider"),
                rs.getString("capability"),
                rs.getObject("created_at", OffsetDateTime.class)))
        .optional();
  }

  /** Requirements for which answers to this definition count: shared evidence only as accepted. */
  public List<String> answerable(UUID evidenceVersionId, UUID versionId, String definitionId) {
    return jdbc.sql(
            "SELECT m.requirement_id FROM evidence_mapping m WHERE m.evidence_version_id = :e"
                + " AND m.version_id = :v AND evidence_counts_for(m.tenant_id,"
                + "   m.evidence_version_id, m.version_id, :d, m.requirement_id)"
                + " ORDER BY m.requirement_id")
        .param("e", evidenceVersionId)
        .param("v", versionId)
        .param("d", definitionId)
        .query(String.class)
        .list();
  }

  /** Requirements the evidence is mapped to on the assessment version. */
  public List<String> mapped(UUID evidenceVersionId, UUID versionId) {
    return jdbc.sql(
            "SELECT requirement_id FROM evidence_mapping WHERE evidence_version_id = :e"
                + " AND version_id = :v ORDER BY requirement_id")
        .param("e", evidenceVersionId)
        .param("v", versionId)
        .query(String.class)
        .list();
  }

  public List<Item> evidence(UUID versionId, String requirementId) {
    return jdbc.sql(
            "SELECT v.evidence_id, v.id, v.version_no, u.file_name, v.trust_level, v.collected_by,"
                + " r.assessment_id,"
                + CONNECTED_BY
                + ", v.created_at, "
                + PROVIDER
                + " FROM evidence_mapping m"
                + " JOIN evidence_version v ON v.tenant_id = m.tenant_id"
                + "   AND v.id = m.evidence_version_id"
                + " JOIN evidence_record r ON r.tenant_id = v.tenant_id AND r.id = v.evidence_id"
                + "   AND r.current_version_no = v.version_no"
                + " JOIN evidence_upload u ON u.tenant_id = v.tenant_id AND u.id = v.upload_id"
                + CONNECTION
                + " WHERE m.version_id = :v AND m.requirement_id = :r"
                + " ORDER BY v.created_at DESC, v.id")
        .param("v", versionId)
        .param("r", requirementId)
        .query((rs, n) ->
            new Item(
                rs.getObject("evidence_id", UUID.class),
                rs.getObject("id", UUID.class),
                rs.getInt("version_no"),
                rs.getString("file_name"),
                rs.getString("trust_level"),
                rs.getObject("collected_by", UUID.class),
                connectedBy(rs),
                rs.getObject("created_at", OffsetDateTime.class),
                rs.getString("provider"),
                rs.getObject("assessment_id", UUID.class)))
        .list();
  }

  public List<Reading> readings(UUID versionId, String requirementId) {
    return jdbc.sql(
            "SELECT v.evidence_id, g.evidence_version_id,"
                + " v.version_no = r.current_version_no AS current_version,"
                + " NOT EXISTS (SELECT 1 FROM evidence_reading l WHERE l.tenant_id = g.tenant_id"
                + "   AND l.evidence_version_id = g.evidence_version_id"
                + "   AND l.version_id = g.version_id AND l.definition_id = g.definition_id"
                + "   AND l.seq > g.seq) AS latest,"
                + " evidence_counts_for(g.tenant_id, g.evidence_version_id, g.version_id,"
                + "   g.definition_id, :r) AS mapped,"
                + " v.trust_level, g.definition_id, g.fact_key, g.answers::text AS answers,"
                + " g.collected_answers::text AS collected_answers,"
                + " g.procedure_types, g.evidence_date, g.recorded_by, g.created_at,"
                + " u.created_at AS received_at"
                + " FROM evidence_reading g"
                + " JOIN evidence_version v ON v.tenant_id = g.tenant_id"
                + "   AND v.id = g.evidence_version_id"
                + " JOIN evidence_record r ON r.tenant_id = v.tenant_id AND r.id = v.evidence_id"
                + " JOIN evidence_upload u ON u.tenant_id = v.tenant_id AND u.id = v.upload_id"
                + " WHERE g.version_id = :v AND :r = ANY (g.requirement_ids) ORDER BY g.seq")
        .param("v", versionId)
        .param("r", requirementId)
        .query((rs, n) -> reading(rs))
        .list();
  }

  /** A yes or no that counts: the latest answers for the current version of a file. */
  public record YesNo(
      UUID readingId,
      UUID evidenceId,
      String definitionId,
      String factKey,
      String question,
      boolean yes,
      List<String> requirementIds) {

    public YesNo {
      requirementIds = List.copyOf(requirementIds);
    }
  }

  /** In the order they were given. */
  public List<YesNo> yesOrNo(UUID versionId) {
    return jdbc
        .sql(
            "SELECT g.id, v.evidence_id, g.definition_id, g.fact_key, a.key, (a.value)::boolean AS yes,"
                + " ARRAY(SELECT q.id FROM unnest(g.requirement_ids) AS q (id)"
                + "   WHERE evidence_counts_for(g.tenant_id, g.evidence_version_id, g.version_id,"
                + "     g.definition_id, q.id) ORDER BY q.id) AS counting"
                + " FROM evidence_reading g"
                + " JOIN evidence_version v ON v.tenant_id = g.tenant_id"
                + "   AND v.id = g.evidence_version_id"
                + " JOIN evidence_record r ON r.tenant_id = v.tenant_id AND r.id = v.evidence_id"
                + "   AND r.current_version_no = v.version_no"
                + " CROSS JOIN LATERAL jsonb_each(g.answers) AS a (key, value)"
                + " WHERE g.version_id = :v AND jsonb_typeof(a.value) = 'boolean'"
                + " AND NOT EXISTS (SELECT 1 FROM evidence_reading l WHERE l.tenant_id = g.tenant_id"
                + "   AND l.evidence_version_id = g.evidence_version_id"
                + "   AND l.version_id = g.version_id AND l.definition_id = g.definition_id"
                + "   AND l.seq > g.seq) ORDER BY g.seq, a.key")
        .param("v", versionId)
        .query((rs, n) ->
            new YesNo(
                rs.getObject("id", UUID.class),
                rs.getObject("evidence_id", UUID.class),
                rs.getString("definition_id"),
                rs.getString("fact_key"),
                rs.getString("key"),
                rs.getBoolean("yes"),
                List.of((String[]) rs.getArray("counting").getArray())))
        .list()
        .stream()
        .filter(a -> !a.requirementIds().isEmpty())
        .toList();
  }

  /** A person's upload for this version that passed every check and is not replaced. */
  public Optional<EvidenceDirectory.HandedIn> acceptedUpload(UUID versionId, UUID uploadId) {
    return jdbc.sql(
            "SELECT u.received_sha256, u.uploaded_by, u.file_name, u.created_at"
                + " FROM evidence_upload u"
                + " JOIN evidence_version v ON v.tenant_id = u.tenant_id AND v.upload_id = u.id"
                + " JOIN evidence_record r ON r.tenant_id = v.tenant_id AND r.id = v.evidence_id"
                + "   AND r.current_version_no = v.version_no"
                + " WHERE u.id = :u AND u.version_id = :v AND u.stage = 'accepted'"
                + " AND u.collection_job_id IS NULL AND u.test_job_id IS NULL")
        .param("u", uploadId)
        .param("v", versionId)
        .query((rs, n) ->
            new EvidenceDirectory.HandedIn(
                rs.getString("received_sha256"),
                rs.getObject("uploaded_by", UUID.class),
                rs.getString("file_name"),
                rs.getObject("created_at", java.time.OffsetDateTime.class)))
        .optional();
  }

  /** The current accepted evidence of a version per requirement it is mapped to. */
  public List<EvidenceDirectory.Item> accepted(UUID versionId) {
    return jdbc.sql(
            "SELECT m.requirement_id, v.evidence_id, v.version_no, u.file_name, v.trust_level,"
                + " v.integrity_sha256, v.collected_by, u.created_at,"
                + " EXISTS (SELECT 1 FROM evidence_reading g WHERE g.tenant_id = m.tenant_id"
                + "   AND g.evidence_version_id = v.id AND g.version_id = m.version_id"
                + "   AND m.requirement_id = ANY (g.requirement_ids)) AS read,"
                + " EXISTS (SELECT 1 FROM evidence_reading g WHERE g.tenant_id = m.tenant_id"
                + "   AND g.evidence_version_id = v.id AND g.version_id = m.version_id"
                + "   AND m.requirement_id = ANY (g.requirement_ids)"
                + "   GROUP BY g.definition_id HAVING count(*) > 1) AS answered_again"
                + " FROM evidence_mapping m"
                + " JOIN evidence_version v ON v.tenant_id = m.tenant_id"
                + "   AND v.id = m.evidence_version_id"
                + " JOIN evidence_record r ON r.tenant_id = v.tenant_id AND r.id = v.evidence_id"
                + "   AND r.current_version_no = v.version_no"
                + " JOIN evidence_upload u ON u.tenant_id = v.tenant_id AND u.id = v.upload_id"
                + " WHERE m.version_id = :v ORDER BY m.requirement_id, u.created_at DESC, v.id")
        .param("v", versionId)
        .query((rs, n) ->
            new EvidenceDirectory.Item(
                rs.getString("requirement_id"),
                rs.getObject("evidence_id", UUID.class),
                rs.getInt("version_no"),
                rs.getString("file_name"),
                rs.getString("trust_level"),
                rs.getString("integrity_sha256"),
                rs.getObject("collected_by", UUID.class),
                rs.getObject("created_at", OffsetDateTime.class),
                rs.getBoolean("read"),
                rs.getBoolean("answered_again")))
        .list();
  }

  private static Reading reading(ResultSet rs) throws SQLException {
    return new Reading(
        rs.getObject("evidence_id", UUID.class),
        rs.getObject("evidence_version_id", UUID.class),
        rs.getBoolean("current_version"),
        rs.getBoolean("latest"),
        rs.getBoolean("mapped"),
        rs.getString("trust_level"),
        rs.getString("definition_id"),
        rs.getString("fact_key"),
        rs.getString("answers"),
        List.of((String[]) rs.getArray("procedure_types").getArray()),
        rs.getObject("evidence_date", LocalDate.class),
        rs.getObject("recorded_by", UUID.class),
        rs.getObject("created_at", OffsetDateTime.class),
        rs.getObject("received_at", OffsetDateTime.class),
        rs.getString("collected_answers"));
  }

  public void insert(NewReading r) {
    try {
      jdbc.sql(
              "INSERT INTO evidence_reading (id, tenant_id, evidence_version_id, version_id,"
                  + " definition_id, fact_key, requirement_ids, answers, procedure_types,"
                  + " evidence_date, recorded_by, collected_answers) VALUES (:id, :t, :e, :v, :d,"
                  + " :k, CAST(:r AS text[]), CAST(:a AS jsonb), CAST(:p AS text[]), :date, :by,"
                  + " CAST(:c AS jsonb))")
          .param("c", r.collectedAnswersJson())
          .param("id", r.id())
          .param("t", TenantContextHolder.require().tenantId())
          .param("e", r.evidenceVersionId())
          .param("v", r.versionId())
          .param("d", r.definitionId())
          .param("k", r.factKey())
          .param("r", r.requirementIds().toArray(String[]::new))
          .param("a", r.answersJson())
          .param("p", r.procedureTypes().toArray(String[]::new))
          .param("date", r.evidenceDate())
          .param("by", r.recordedBy())
          .update();
    } catch (DataAccessException e) {
      String reason = DatabaseRefusals.reason(e).orElseThrow(() -> e);
      throw switch (reason) {
        case "version_immutable" ->
            ApiException.conflict("VERSION_IMMUTABLE", "The assessment version is closed");
        case "evidence_reading_own" -> own();
        case "evidence_reading_invalid" ->
            ApiException.badRequest("INVALID_REQUEST", "The request is not valid");
        default -> e;
      };
    }
  }

  /** Whether this version of the evidence is offered to or accepted in one of the assessments. */
  public boolean sharedWith(UUID evidenceVersionId, Set<UUID> assessmentIds) {
    return jdbc.sql(
            "SELECT EXISTS (SELECT 1 FROM evidence_share WHERE evidence_version_id = :e"
                + " AND assessment_id = ANY(CAST(:a AS uuid[])) AND status IN ('offered', 'accepted'))")
        .param("e", evidenceVersionId)
        .param("a", assessmentIds.toArray(UUID[]::new))
        .query(Boolean.class)
        .single();
  }

  /** Whoever contributed the evidence may not record what it shows. */
  public static ApiException own() {
    return ApiException.forbidden(
        "EVIDENCE_READING_OWN", "Somebody else has to record what your evidence shows");
  }
}
