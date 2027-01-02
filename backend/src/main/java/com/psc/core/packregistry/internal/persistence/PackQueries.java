package com.psc.core.packregistry.internal.persistence;

import com.psc.core.packregistry.PackCatalogue;
import com.psc.core.shared.persistence.TenantJdbc;
import com.psc.pack.json.Json;
import com.psc.pack.validate.ScopeCategories;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Component;

/** Reads for the customer API: packs the active tenant is entitled to (RLS on entitlements). */
@Component
public class PackQueries {

  /** One version row with its advisories, flattened. */
  public record VersionRow(
      String packId,
      String name,
      String version,
      String state,
      String severity,
      String description,
      OffsetDateTime raisedAt) {}

  private final TenantJdbc jdbc;

  PackQueries(TenantJdbc jdbc) {
    this.jdbc = jdbc;
  }

  public List<VersionRow> entitledVersions() {
    return jdbc.sql(
            "SELECT p.pack_id, p.name, v.pack_version, v.state, a.severity, a.description, a.raised_at"
                + " FROM pack_entitlement e"
                + " JOIN compliance_pack p ON p.pack_id = e.pack_id"
                + " JOIN pack_version v ON v.pack_id = p.pack_id"
                + " LEFT JOIN pack_advisory a ON a.pack_version_id = v.id"
                + " ORDER BY p.pack_id, v.installed_at, a.raised_at")
        .query((rs, n) ->
            new VersionRow(
                rs.getString(1),
                rs.getString(2),
                rs.getString(3),
                rs.getString(4),
                rs.getString(5),
                rs.getString(6),
                rs.getObject(7, OffsetDateTime.class)))
        .list();
  }

  private static final String VERSION_COLUMNS =
      "SELECT v.id, v.pack_id, v.pack_version, v.state, v.rules_runtime_range,"
          + " EXISTS (SELECT 1 FROM pack_advisory a WHERE a.pack_version_id = v.id) AS advisory"
          + " FROM pack_version v";

  public boolean entitled(String packId) {
    return jdbc.sql("SELECT 1 FROM pack_entitlement WHERE pack_id = :p")
        .param("p", packId)
        .query(Integer.class)
        .optional()
        .isPresent();
  }

  public Optional<PackCatalogue.PackVersion> publishedVersion(String packId) {
    return jdbc.sql(VERSION_COLUMNS + " WHERE v.pack_id = :p AND v.state = 'published'")
        .param("p", packId)
        .query((rs, n) -> packVersion(rs))
        .optional();
  }

  public Optional<PackCatalogue.PackVersion> version(UUID versionId) {
    return jdbc.sql(VERSION_COLUMNS + " WHERE v.id = :id")
        .param("id", versionId)
        .query((rs, n) -> packVersion(rs))
        .optional();
  }

  public Optional<PackCatalogue.PackVersion> version(String packId, String packVersion) {
    return jdbc.sql(VERSION_COLUMNS + " WHERE v.pack_id = :p AND v.pack_version = :v")
        .param("p", packId)
        .param("v", packVersion)
        .query((rs, n) -> packVersion(rs))
        .optional();
  }

  /** Rules covering the requirement (all when null), of {@code ruleType} (every type when null). */
  public List<PackCatalogue.Rule> rules(UUID packVersionId, String requirementId, String ruleType) {
    return jdbc.sql(
            "SELECT id, rule_id, rule_type, definition::text, rule_version FROM rule_version"
                + " WHERE pack_version_id = :v AND (CAST(:t AS text) IS NULL OR rule_type = :t)"
                + " AND (CAST(:r AS text) IS NULL OR :r = ANY(requirement_ids)) ORDER BY rule_id")
        .param("v", packVersionId)
        .param("t", ruleType)
        .param("r", requirementId)
        .query((rs, n) ->
            new PackCatalogue.Rule(
                rs.getObject(1, UUID.class),
                rs.getString(2),
                rs.getString(3),
                Json.parse(rs.getString(4)),
                rs.getString(5)))
        .list();
  }

  public PackCatalogue.DiscoveryQuestions discovery(UUID packVersionId) {
    return artefacts(packVersionId, "discovery").stream()
        .findFirst()
        .map(d ->
            new PackCatalogue.DiscoveryQuestions(
                d.path("componentsQuestion").asString(null),
                d.path("questions")
                    .valueStream()
                    .map(q ->
                        new PackCatalogue.Question(
                            q.path("fact").asString(),
                            q.path("type").asString(),
                            q.path("text").asString()))
                    .toList()))
        .orElseGet(() -> new PackCatalogue.DiscoveryQuestions(null, List.of()));
  }

  public List<PackCatalogue.EvidenceDefinition> evidenceDefinitions(UUID packVersionId) {
    return jdbc
        .sql(
            "SELECT content::text FROM pack_artefact WHERE pack_version_id = :v"
                + " AND kind = 'evidence-definition' ORDER BY path")
        .param("v", packVersionId)
        .query(String.class)
        .list()
        .stream()
        .flatMap(content -> Json.parse(content).path("definitions").valueStream())
        .map(d ->
            new PackCatalogue.EvidenceDefinition(
                d.path("definitionId").asString(),
                d.path("factKey").asString(null),
                d.path("title").asString(d.path("definitionId").asString()),
                d.path("requirementIds")
                    .valueStream()
                    .map(tools.jackson.databind.JsonNode::asString)
                    .toList(),
                d.path("evidenceType").asString(),
                d.path("frequency").asString(),
                d.path("validityDays").asInt(),
                d.path("questions")
                    .valueStream()
                    .map(q ->
                        new PackCatalogue.Question(
                            q.path("fact").asString(),
                            q.path("type").asString(),
                            q.path("text").asString()))
                    .toList(),
                strings(d.path("acceptableSources")),
                d.path("collectorMappings").valueStream().map(PackQueries::mapping).toList(),
                strings(d.path("testingProcedureIds")),
                strings(d.path("targetComponentTypes")),
                strings(d.path("collectionMethods")),
                d.path("coverage").asString(null),
                d.path("humanReview").path("required").isBoolean()
                    ? d.path("humanReview").path("required").booleanValue()
                    : null,
                d.path("humanReview").path("reviewerRole").asString(null)))
        .toList();
  }

  public List<PackCatalogue.TestDefinition> testDefinitions(UUID packVersionId) {
    return jdbc
        .sql(
            "SELECT content::text FROM pack_artefact WHERE pack_version_id = :v"
                + " AND kind = 'security-test-definition' ORDER BY path")
        .param("v", packVersionId)
        .query(String.class)
        .list()
        .stream()
        .flatMap(content -> Json.parse(content).path("tests").valueStream())
        .map(t ->
            new PackCatalogue.TestDefinition(
                t.path("testId").asString(),
                strings(t.path("applicableRequirements")),
                t.path("objective").asString(),
                t.path("methodology").asString(""),
                strings(t.path("supportedTools")),
                t.path("approvedProfiles")
                    .valueStream()
                    .map(p ->
                        new PackCatalogue.TestProfile(
                            p.path("profileId").asString(),
                            p.path("intrusive").asBoolean(true),
                            p.path("maxRatePerSecond").asInt(0)))
                    .toList(),
                t.path("safetyClass").asString(""),
                t.path("frequency").asString(""),
                t.path("limitations").asString(""),
                new PackCatalogue.TestConditions(
                    t.path("networkPerspective").asString(""),
                    t.path("requiredCredentials").asString(""),
                    strings(t.path("prerequisites")),
                    t.path("automationFeasibility").asString(""),
                    strings(t.path("testerQualifications")),
                    strings(t.path("approvalRequirements")),
                    t.path("laboratoryInvolvement").asString(""),
                    t.path("retesting").asString(""))))
        .toList();
  }

  private static PackCatalogue.CollectorMapping mapping(tools.jackson.databind.JsonNode m) {
    return new PackCatalogue.CollectorMapping(
        m.path("provider").asString(),
        m.path("capability").asString(),
        m.path("answers")
            .valueStream()
            .map(a -> {
              tools.jackson.databind.JsonNode e = a.path("every");
              return new PackCatalogue.CollectedAnswer(
                  a.path("fact").asString(),
                  a.path("field").asString(null),
                  e.isObject()
                      ? new PackCatalogue.EveryPassed(
                          e.path("items").asString(),
                          e.path("name").asString(),
                          strings(e.path("contains")),
                          e.path("state").asString(),
                          strings(e.path("passed")))
                      : null);
            })
            .toList());
  }

  private static List<String> strings(tools.jackson.databind.JsonNode list) {
    return list.valueStream().map(tools.jackson.databind.JsonNode::asString).toList();
  }

  public Optional<PackCatalogue.Requirement> requirement(UUID packVersionId, String requirementId) {
    return requirementRows(packVersionId, requirementId).stream().findFirst();
  }

  public List<PackCatalogue.Requirement> requirements(UUID packVersionId) {
    return requirementRows(packVersionId, null);
  }

  /** One requirement, or all when the id is null. */
  private List<PackCatalogue.Requirement> requirementRows(
      UUID packVersionId, String requirementId) {
    Map<String, List<PackCatalogue.Procedure>> procedures = new HashMap<>();
    jdbc.sql(
            "SELECT requirement_id, procedure_id, procedure_types FROM testing_procedure"
                + " WHERE pack_version_id = :v"
                + " AND (CAST(:r AS text) IS NULL OR requirement_id = :r) ORDER BY procedure_id")
        .param("v", packVersionId)
        .param("r", requirementId)
        .query((rs, n) ->
            procedures
                .computeIfAbsent(rs.getString(1), k -> new java.util.ArrayList<>())
                .add(
                    new PackCatalogue.Procedure(
                        rs.getString(2), List.of((String[]) rs.getArray(3).getArray()))))
        .list();
    return jdbc.sql(
            "SELECT requirement_id, parent_id, level, short_title, critical, assessable"
                + " FROM requirement WHERE pack_version_id = :v"
                + " AND (CAST(:r AS text) IS NULL OR requirement_id = :r)"
                + " ORDER BY ordinal, requirement_id")
        .param("v", packVersionId)
        .param("r", requirementId)
        .query((rs, n) ->
            new PackCatalogue.Requirement(
                rs.getString(1),
                rs.getString(2),
                rs.getInt(3),
                rs.getString(4),
                rs.getBoolean(5),
                rs.getBoolean(6),
                procedures.getOrDefault(rs.getString(1), List.of())))
        .list();
  }

  private List<tools.jackson.databind.JsonNode> artefacts(UUID packVersionId, String kind) {
    return jdbc
        .sql(
            "SELECT content::text FROM pack_artefact WHERE pack_version_id = :v AND kind = :k"
                + " ORDER BY path")
        .param("v", packVersionId)
        .param("k", kind)
        .query(String.class)
        .list()
        .stream()
        .map(Json::parse)
        .toList();
  }

  public List<PackCatalogue.ScopeCategory> scopeCategories(UUID packVersionId) {
    return named(
        artefacts(packVersionId, "pack-manifest")
            .getFirst()
            .path("contents")
            .path("scopeCategories")
            .valueStream()
            .map(c -> {
              String inScope = c.path("inScope").asString("");
              return new PackCatalogue.ScopeCategory(
                  c.path("categoryId").asString(),
                  c.path("label").path("en").asString(c.path("categoryId").asString()),
                  ScopeCategories.decision(inScope),
                  Set.of("yes", "no").contains(inScope),
                  c.has("defaultFor"));
            })
            .toList());
  }

  /**
   * For a pack from before the SDK checked names: if one is not plain or repeated, all show their
   * identifier, so that no two can look the same.
   */
  static List<PackCatalogue.ScopeCategory> named(List<PackCatalogue.ScopeCategory> declared) {
    List<String> names = declared.stream().map(c -> ScopeCategories.name(c.label())).toList();
    if (declared.stream().allMatch(c -> ScopeCategories.plain(c.label()))
        && names.stream().distinct().count() == names.size()) {
      return declared;
    }
    return declared.stream()
        .map(c ->
            new PackCatalogue.ScopeCategory(
                c.categoryId(),
                c.label() + " (" + c.categoryId() + ")",
                c.decision(),
                c.exact(),
                c.byDefault()))
        .toList();
  }

  public PackCatalogue.ReportBasis reportBasis(UUID packVersionId) {
    var standard = artefacts(packVersionId, "pack-manifest").getFirst().path("standard");
    Map<String, String> references = new HashMap<>();
    artefacts(packVersionId, "requirement-catalogue").stream()
        .flatMap(c -> c.path("requirements").valueStream())
        .forEach(r -> {
          var source = r.path("sourceRef");
          references.put(
              r.path("requirementId").asString(),
              (source.path("documentId").asString("")
                      + " "
                      + source.path("documentVersion").asString("")
                      + " "
                      + source.path("location").asString(""))
                  .strip());
        });
    Map<String, List<String>> procedures = new HashMap<>();
    jdbc.sql(
            "SELECT requirement_id, procedure_id FROM testing_procedure"
                + " WHERE pack_version_id = :v ORDER BY procedure_id")
        .param("v", packVersionId)
        .query((rs, n) ->
            procedures
                .computeIfAbsent(rs.getString(1), k -> new java.util.ArrayList<>())
                .add(rs.getString(2)))
        .list();
    Map<String, PackCatalogue.ReportedRequirement> requirements = new java.util.LinkedHashMap<>();
    jdbc.sql(
            "SELECT requirement_id, short_title FROM requirement WHERE pack_version_id = :v"
                + " ORDER BY ordinal, requirement_id")
        .param("v", packVersionId)
        .query((rs, n) ->
            requirements.put(
                rs.getString(1),
                new PackCatalogue.ReportedRequirement(
                    rs.getString(2),
                    references.getOrDefault(rs.getString(1), ""),
                    procedures.getOrDefault(rs.getString(1), List.of()))))
        .list();
    return new PackCatalogue.ReportBasis(
        standard.path("name").asString(""),
        standard.path("version").asString(""),
        requirements,
        artefacts(packVersionId, "report-template"));
  }

  public Map<String, String> titles(UUID packVersionId) {
    Map<String, String> titles = new HashMap<>();
    jdbc.sql("SELECT requirement_id, short_title FROM requirement WHERE pack_version_id = :v")
        .param("v", packVersionId)
        .query((rs, n) -> titles.put(rs.getString(1), rs.getString(2)))
        .list();
    return titles;
  }

  /** Both the manifest's licence and the catalogue must permit the full text. */
  public boolean fullTextPermitted(UUID packVersionId) {
    return jdbc.sql(
            "SELECT 1 FROM pack_artefact WHERE pack_version_id = :v AND kind = 'pack-manifest'"
                + " AND (content -> 'licensing' -> 'fullTextPermitted') = 'true'::jsonb")
        .param("v", packVersionId)
        .query(Integer.class)
        .optional()
        .isPresent();
  }

  public Optional<String> permittedText(UUID packVersionId, String requirementId) {
    return jdbc.sql(
            "SELECT r.value ->> 'normativeText' FROM pack_artefact c"
                + " JOIN pack_artefact m ON m.pack_version_id = c.pack_version_id"
                + "   AND m.kind = 'pack-manifest'"
                + "   AND (m.content -> 'licensing' -> 'fullTextPermitted') = 'true'::jsonb"
                + " CROSS JOIN LATERAL jsonb_array_elements(c.content -> 'requirements') r"
                + " WHERE c.pack_version_id = :v AND c.kind = 'requirement-catalogue'"
                + "   AND (c.content -> 'fullTextPermitted') = 'true'::jsonb"
                + "   AND r.value ->> 'requirementId' = :r"
                + "   AND r.value ->> 'normativeText' IS NOT NULL")
        .param("v", packVersionId)
        .param("r", requirementId)
        .query(String.class)
        .optional();
  }

  public boolean requirementExists(UUID packVersionId, String requirementId) {
    return jdbc.sql("SELECT 1 FROM requirement WHERE pack_version_id = :v AND requirement_id = :r")
        .param("v", packVersionId)
        .param("r", requirementId)
        .query(Integer.class)
        .optional()
        .isPresent();
  }

  /** A registered rules runtime with its digests. */
  public record Runtime(String version, String libraryDigest, String factSchemaDigest) {}

  public List<Runtime> runtimes() {
    return jdbc.sql(
            "SELECT version, library_digest, fact_schema_digest FROM rules_runtime_version"
                + " ORDER BY version")
        .query((rs, n) -> new Runtime(rs.getString(1), rs.getString(2), rs.getString(3)))
        .list();
  }

  private static PackCatalogue.PackVersion packVersion(java.sql.ResultSet rs)
      throws java.sql.SQLException {
    return new PackCatalogue.PackVersion(
        rs.getObject("id", UUID.class),
        rs.getString("pack_id"),
        rs.getString("pack_version"),
        rs.getString("state"),
        rs.getBoolean("advisory"),
        rs.getString("rules_runtime_range"));
  }
}
