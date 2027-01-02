package com.psc.core.assessment;

import static com.psc.core.support.AssessmentWorld.decide;
import static com.psc.core.support.AssessmentWorld.ok;
import static org.assertj.core.api.Assertions.assertThat;

import com.psc.core.support.AssessmentWorld;
import com.psc.core.support.AssessmentWorld.Actor;
import com.psc.core.support.Fixtures;
import com.psc.core.support.IntegrationTest;
import com.psc.core.support.Json;
import com.psc.core.support.PackFixtures;
import com.psc.core.support.Passkey;
import com.psc.core.support.ReleaseGate;
import com.psc.pack.validate.PackContent;
import java.io.IOException;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Value;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Release gate 20, historical assessment preservation: "0 changes to approved versions after
 * pack/rule/runtime updates". A synthetic SDS-1 assessment is completed; then a new pack version
 * with a changed rule, catalogue text and an added requirement is installed, an advisory is raised
 * and the old version withdrawn, a further rules runtime is registered, and a migration to the new
 * version is approved. After each update the completed version is compared with its baseline,
 * through the API and as database rows (including the rule evaluations its history cites). A
 * negative control shows the comparison detects a change. Report: {@code
 * build/historical-preservation-report.json}.
 */
// Release gate 20 (historical assessment preservation) evidence.
@ReleaseGate(20)
class HistoricalPreservationGateTest extends IntegrationTest {

  static final Path REPORT = Path.of("build/historical-preservation-report.json");
  private static final String OPERATOR = "email:ops.alice@ops.example.test";

  /** The completed version's rows, ordered, per table (all filtered on the version). */
  private static final Map<String, String> TABLES = new LinkedHashMap<>();

  static {
    TABLES.put(
        "assessment_version",
        "SELECT to_jsonb(t)::text FROM psc.assessment_version t WHERE id = ?");
    TABLES.put(
        "assessment_pack",
        "SELECT to_jsonb(t)::text FROM psc.assessment_pack t WHERE version_id = ?");
    TABLES.put(
        "requirement_status",
        "SELECT to_jsonb(t)::text FROM psc.requirement_status t WHERE version_id = ?");
    TABLES.put(
        "status_proposal",
        "SELECT to_jsonb(t)::text FROM psc.status_proposal t WHERE version_id = ?");
    TABLES.put(
        "requirement_status_history",
        "SELECT to_jsonb(t)::text FROM psc.requirement_status_history t WHERE version_id = ?");
    TABLES.put(
        "lifecycle_history",
        "SELECT to_jsonb(t)::text FROM psc.lifecycle_history t WHERE version_id = ?");
    TABLES.put(
        "evidence_plan", "SELECT to_jsonb(t)::text FROM psc.evidence_plan t WHERE version_id = ?");
    TABLES.put(
        "evidence_plan_entry",
        "SELECT to_jsonb(t)::text FROM psc.evidence_plan_entry t WHERE version_id = ?");
    TABLES.put(
        "scope_decision",
        "SELECT to_jsonb(t)::text FROM psc.scope_decision t WHERE version_id = ?");
    TABLES.put(
        "rule_evaluation",
        "SELECT to_jsonb(e)::text FROM psc.rule_evaluation e WHERE e.id IN (SELECT unnest("
            + "h.rule_evaluation_ids) FROM psc.requirement_status_history h WHERE h.version_id = ?)");
    TABLES.put(
        "pinned_pack_version",
        "SELECT (to_jsonb(p) - 'state' - 'state_changed_at')::text FROM psc.pack_version p"
            + " JOIN psc.assessment_pack a ON a.pack_version_id = p.id WHERE a.version_id = ?");
    TABLES.put(
        "pinned_rule_versions",
        "SELECT to_jsonb(r)::text FROM psc.rule_version r WHERE r.pack_version_id IN (SELECT"
            + " pack_version_id FROM psc.assessment_pack WHERE version_id = ?)");
  }

  /** Fields of a pinned pack in the version view that report the registry's current state. */
  static final List<String> LIVE_FIELDS = List.of("advisory");

  @Value("${local.server.port}")
  private int port;

  @TempDir Path artifacts;

  /** A snapshot: digest per API document and per table, and how many rows and documents. */
  private record Snapshot(Map<String, String> digests, int rows, int documents) {
    String total() {
      return sha256(digests.toString());
    }
  }

  private static String sha256(String text) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  /** Documents of version 1 itself, compared after every update. */
  private static final List<String> VERSION_DOCUMENTS = List.of("/versions/1");

  /**
   * Views of the current version, compared while version 1 is current (U1 to U4); after the
   * migration they show version 2, so only the version-1 document and the rows are compared.
   */
  private static final List<String> CURRENT_DOCUMENTS =
      List.of("/requirements", "/coverage", "/scope-decisions");

  private static Snapshot snapshot(Actor reader, String assessmentId, UUID versionId)
      throws SQLException {
    try (Connection c = Fixtures.superuser()) {
      return snapshot(c, reader, assessmentId, versionId);
    }
  }

  private static Snapshot snapshot(Connection c, Actor reader, String assessmentId, UUID versionId)
      throws SQLException {
    Map<String, String> digests = new LinkedHashMap<>();
    int rows = 0;
    for (Map.Entry<String, String> table : TABLES.entrySet()) {
      List<String> lines = new ArrayList<>();
      try (PreparedStatement s = c.prepareStatement(table.getValue())) {
        s.setObject(1, versionId);
        try (ResultSet rs = s.executeQuery()) {
          while (rs.next()) {
            lines.add(rs.getString(1));
          }
        }
      }
      lines.sort(null);
      rows += lines.size();
      digests.put("db:" + table.getKey(), sha256(String.join("\n", lines)));
    }
    String base = "/api/v1/assessments/" + assessmentId;
    boolean versionOneCurrent =
        ok(reader.browser().get(base)).path("currentVersionNo").asInt() == 1;
    List<String> documents = new ArrayList<>(VERSION_DOCUMENTS);
    if (versionOneCurrent) {
      documents.addAll(CURRENT_DOCUMENTS);
    }
    for (String path : documents) {
      JsonNode doc = ok(reader.browser().get(base + path));
      for (JsonNode pack : doc.path("packs")) {
        // A live notice about the pinned pack version, not part of the recorded version
        // (FR-PACK-10): it turns true when an advisory is raised and is asserted separately.
        ((ObjectNode) pack).remove(LIVE_FIELDS);
      }
      digests.put("api:" + path, sha256(doc.toString()));
    }
    return new Snapshot(digests, rows, documents.size());
  }

  @Test
  void approvedVersionsAreUnchangedByPackRuleAndRuntimeUpdates() throws Exception {
    AssessmentWorld world = new AssessmentWorld(port, artifacts, "sds-1");
    Actor m = world.manager;
    String id = world.completeSds1();
    UUID versionId =
        UUID.fromString(
            Fixtures.text(
                "SELECT id::text FROM psc.assessment_version WHERE assessment_id = ?::uuid"
                    + " AND version_no = 1",
                id));
    String oldVersion = world.pack.packVersion();

    Snapshot baseline = snapshot(m, id, versionId);
    assertThat(baseline.rows()).as("rows compared").isGreaterThan(10);
    // The pinned rule versions are compared. This path records no rule evaluation: Core evaluates
    // sufficiency rules only for a claim backed by evidence, and the assessment has none (Phase 1
    // human path); the rule_evaluation rows are still compared, and the report says how many.
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.rule_version r JOIN psc.assessment_pack a"
                    + " ON a.pack_version_id = r.pack_version_id WHERE a.version_id = ?",
                versionId))
        .as("pinned rule versions compared")
        .isPositive();
    long evaluations =
        Fixtures.count(
            "SELECT count(*) FROM psc.requirement_status_history h, unnest(h.rule_evaluation_ids)"
                + " WHERE h.version_id = ?",
            versionId);

    List<ObjectNode> steps = new ArrayList<>();

    // U1: a new pack version with a changed rule, changed catalogue text and a new requirement.
    String newVersion = "9.0.0";
    PackContent next = PackFixtures.withVersion(world.pack, newVersion);
    next =
        PackFixtures.edit(
            next,
            "rules/applicability-1.1.json",
            rule -> {
              ((ObjectNode) rule.path("logic"))
                  .put(
                      "expression",
                      "facts.environment.stores_demo_data ? 'applicable' : 'investigate'");
              return rule;
            });
    next =
        PackFixtures.edit(
            next,
            "catalogue.json",
            catalogue -> {
              ArrayNode requirements = (ArrayNode) catalogue.path("requirements");
              for (JsonNode r : requirements) {
                if ("SDS-1.1".equals(r.path("requirementId").asString())) {
                  ((ObjectNode) r).put("shortTitle", "Encrypt demo data at rest (revised)");
                }
              }
              ObjectNode added = (ObjectNode) requirements.get(requirements.size() - 1).deepCopy();
              added.put("requirementId", "SDS-1.9");
              added.put("shortTitle", "A requirement added by the new version");
              added.put("assessable", false);
              added.putArray("testingProcedures");
              requirements.add(added);
              return catalogue;
            });
    world.operator.install(world.packId, newVersion, world.packs.stage(next), OPERATOR);
    steps.add(compare("install-new-pack-version", baseline, snapshot(m, id, versionId)));

    // U2: an advisory on the pinned version.
    world.operator.raiseAdvisory(
        world.packId,
        oldVersion,
        "high",
        "Synthetic advisory for gate 20",
        List.of("SDS-1.1"),
        OPERATOR);
    steps.add(compare("raise-advisory", baseline, snapshot(m, id, versionId)));
    assertThat(
            ok(m.browser().get("/api/v1/assessments/" + id + "/versions/1"))
                .path("packs")
                .get(0)
                .path("advisory")
                .asBoolean())
        .as("the version view shows the advisory on its pinned pack")
        .isTrue();

    // U3: the pinned version is withdrawn; the completed assessment stays readable and unchanged.
    world.operator.withdraw(world.packId, oldVersion, OPERATOR);
    steps.add(compare("withdraw-pinned-version", baseline, snapshot(m, id, versionId)));
    assertThat(
            ok(m.browser().get("/api/v1/assessments/" + id + "/requirements/SDS-1.1"))
                .path("rules")
                .isNull())
        .as("the page of a requirement opens, and no rule is asked again")
        .isTrue();
    assertThat(
            Fixtures.text(
                "SELECT state FROM psc.pack_version WHERE pack_id = ? AND pack_version = ?",
                world.packId,
                oldVersion))
        .isEqualTo("withdrawn");

    // U4: a further rules runtime is registered.
    Fixtures.exec(
        "INSERT INTO psc.rules_runtime_version (version, library_digest, fact_schema_digest)"
            + " VALUES ('gate20-' || substr(md5(random()::text), 1, 8), repeat('a', 64),"
            + " repeat('b', 64))");
    steps.add(compare("register-rules-runtime", baseline, snapshot(m, id, versionId)));

    // U5: an approved migration creates version 2; version 1 stays as it was.
    String body =
        "{\"reason\":\"Reassess on the revised pack\",\"migrateTo\":[{\"packId\":\""
            + world.packId
            + "\",\"packVersion\":\""
            + newVersion
            + "\"}]}";
    HttpResponse<String> requested =
        m.browser().post("/api/v1/assessments/" + id + "/versions", body);
    assertThat(requested.statusCode()).as(requested.body()).isEqualTo(202);
    String review = Json.read(requested.body()).path("reviewId").asString();
    HttpResponse<String> approved = decide(world.manager2, review, "approve");
    assertThat(approved.statusCode()).as(approved.body()).isEqualTo(200);
    JsonNode summary = ok(m.browser().get("/api/v1/assessments/" + id));
    assertThat(summary.path("currentVersionNo").asInt()).isEqualTo(2);
    assertThat(summary.path("packs").get(0).path("packVersion").asString()).isEqualTo(newVersion);
    steps.add(compare("approved-migration", baseline, snapshot(m, id, versionId)));

    // Negative control: a change to one history row of version 1 is detected (rolled back).
    boolean detected;
    try (Connection c = Fixtures.superuser()) {
      c.setAutoCommit(false);
      try (PreparedStatement s =
          c.prepareStatement("ALTER TABLE psc.requirement_status_history DISABLE TRIGGER USER")) {
        s.execute();
      }
      try (PreparedStatement s =
          c.prepareStatement(
              "UPDATE psc.requirement_status_history SET reasons = reasons || '[\"tampered\"]'"
                  + " WHERE id = (SELECT id FROM psc.requirement_status_history"
                  + " WHERE version_id = ? LIMIT 1)")) {
        s.setObject(1, versionId);
        assertThat(s.executeUpdate()).isEqualTo(1);
      }
      detected =
          compare("negative-control", baseline, snapshot(c, m, id, versionId))
              .path("changed")
              .asBoolean();
      c.rollback();
    }
    steps.add(compare("after-negative-control", baseline, snapshot(m, id, versionId)));
    write(baseline, steps, detected, evaluations);

    assertThat(detected).as("the comparison detects a changed history row").isTrue();
    assertThat(steps)
        .allSatisfy(
            step -> assertThat(step.path("changed").asBoolean()).as(step.toString()).isFalse());
  }

  private static ObjectNode compare(String update, Snapshot baseline, Snapshot after) {
    ObjectNode step = Passkey.json().createObjectNode();
    step.put("update", update);
    step.put("before", baseline.total());
    step.put("after", after.total());
    List<String> differing = new ArrayList<>();
    baseline
        .digests()
        .forEach((k, v) -> {
          if (after.digests().containsKey(k) && !v.equals(after.digests().get(k))) {
            differing.add(k);
          }
        });
    step.put("changed", !differing.isEmpty());
    step.put("compared", after.digests().size());
    ArrayNode diff = step.putArray("differing");
    differing.forEach(diff::add);
    return step;
  }

  private static void write(
      Snapshot baseline, List<ObjectNode> steps, boolean controlDetected, long evaluations)
      throws IOException {
    ObjectNode report = Passkey.json().createObjectNode();
    report.put("gate", 20);
    ArrayNode live = report.putArray("liveFieldsExcluded");
    LIVE_FIELDS.forEach(f -> live.add("packs[*]." + f));
    report.put("suite", "historical-preservation");
    report.put("generatedAt", Instant.now().toString());
    report.put("rowsCompared", baseline.rows());
    report.put("apiDocumentsCompared", baseline.documents());
    report.put("tablesCompared", TABLES.size());
    report.put("negativeControlDetected", controlDetected);
    report.put("ruleEvaluationsCited", evaluations);
    ArrayNode updates = report.putArray("updates");
    steps.forEach(updates::add);
    report.put(
        "changedVersions", steps.stream().filter(s -> s.path("changed").asBoolean()).count());
    Files.createDirectories(REPORT.toAbsolutePath().getParent());
    Files.writeString(
        REPORT, Passkey.json().writerWithDefaultPrettyPrinter().writeValueAsString(report));
  }
}
