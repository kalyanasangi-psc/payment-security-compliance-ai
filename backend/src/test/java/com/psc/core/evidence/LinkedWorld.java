package com.psc.core.evidence;

import static com.psc.core.support.AssessmentWorld.created;

import com.psc.core.support.AssessmentWorld;
import com.psc.core.support.AssessmentWorld.Actor;
import com.psc.core.support.PackFixtures;
import com.psc.core.support.Passkey;
import com.psc.pack.validate.ControlLibrary;
import com.psc.pack.validate.PackContent;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.UnaryOperator;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * One product with an assessment of each sample standard, and a library that says that SDS-1.2 and
 * SDS2-LG-1 look at the same control. Synthetic data only.
 */
final class LinkedWorld {

  static final String OPERATOR = "email:ops.alice@ops.example.test";
  static final String KEYREV = "SDS-EV-KEYREV"; // SDS-1.2: 365 days
  static final String LOG = "SDS2-EV-LOG"; // SDS2-LG-1: 90 days
  static final String LOG_TOO = "SDS2-EV-LOG-TOO"; // only withTwoDefinitions
  static final String CLEANED =
      "{\"format\":\"csv\",\"units\":[{\"name\":\"routine.csv\",\"format\":\"csv\","
          + "\"content\":[[\"checked\",\"logs kept\"],[\"yes\",\"400 days\"]]}]}";

  final AssessmentWorld world;
  final PackContent second;
  final String one;
  final String other;
  final Actor contributor;
  private final Path artifacts;

  LinkedWorld(int port, Path artifacts) throws Exception {
    this(port, artifacts, UnaryOperator.identity());
  }

  /** The second standard asks two sets of questions about the same requirement. */
  static LinkedWorld withTwoDefinitions(int port, Path artifacts) throws Exception {
    return new LinkedWorld(
        port,
        artifacts,
        pack ->
            PackFixtures.edit(
                PackFixtures.edit(pack, "rules/sufficiency-logging.json", LinkedWorld::usingBoth),
                "evidence-definitions.json",
                file -> {
                  ArrayNode all = (ArrayNode) file.path("definitions");
                  for (JsonNode d : List.copyOf(all.valueStream().toList())) {
                    if (LOG.equals(d.path("definitionId").asString())) {
                      ObjectNode more = (ObjectNode) d.deepCopy();
                      more.put("definitionId", LOG_TOO);
                      more.put("factKey", "log_more");
                      more.put("title", "Log settings, second set of questions");
                      all.add(more);
                    }
                  }
                  return file;
                }));
  }

  private static ObjectNode usingBoth(ObjectNode rule) {
    ((ArrayNode) rule.path("inputFacts")).add("evidence.log_more.retention_days");
    ((ObjectNode) rule.path("logic"))
        .put(
            "expression",
            "facts.evidence.log_config.retention_days >= 365"
                + " && facts.evidence.log_more.retention_days >= 365"
                + " ? 'sufficient' : 'insufficient'");
    for (JsonNode example : rule.path("regressionCases")) {
      ObjectNode facts = (ObjectNode) example.at("/facts/evidence");
      facts.set("log_more", facts.path("log_config").deepCopy());
    }
    return rule;
  }

  private LinkedWorld(int port, Path artifacts, UnaryOperator<PackContent> change)
      throws Exception {
    this.artifacts = artifacts;
    world = new AssessmentWorld(port, artifacts, "sds-1");
    second =
        change.apply(PackFixtures.unique("sds-2", UUID.randomUUID().toString().substring(0, 8)));
    world.operator.install(
        second.packId(), second.packVersion(), world.packs.stage(second), OPERATOR);
    world.operator.entitle(world.tenant.id(), second.packId(), OPERATOR);
    install(UnaryOperator.identity());
    one = world.createAssessment(world.manager);
    other = assessment(world.environmentId, second.packId());
    contributor = world.actor("evidence_contributor");
  }

  /** Installs the sample library, made for this world's packs, after a change. */
  void install(UnaryOperator<ObjectNode> change) throws Exception {
    String text =
        Files.readString(PackFixtures.REPO.resolve("compliance-packs/common-controls/sample.json"))
            .replace("\"packId\": \"sds-1\"", "\"packId\": \"" + world.packId + "\"")
            .replace("\"packId\": \"sds-2\"", "\"packId\": \"" + second.packId() + "\"");
    ObjectNode library = (ObjectNode) PackFixtures.json(text);
    library.put("libraryId", "sample-" + UUID.randomUUID().toString().substring(0, 8));
    library = change.apply(library);
    Path file = Files.createTempFile(artifacts, "library", ".json");
    Files.writeString(file, library.toString());
    world.operator.installControls(file, ControlLibrary.sha256(library), OPERATOR);
  }

  String assessment(String environmentId, String packId) {
    return created(
            world
                .manager
                .browser()
                .post(
                    "/api/v1/assessments",
                    json(
                        Map.of(
                            "environmentId",
                            environmentId,
                            "packIds",
                            List.of(packId),
                            "name",
                            "Second standard"))))
        .path("assessmentId")
        .asString();
  }

  static HttpResponse<String> link(Actor by, String from, String to) {
    return by.browser()
        .post("/api/v1/assessments/" + from + "/links", json(Map.of("assessmentId", to)));
  }

  LinkedWorld linked() {
    created(link(world.manager, one, other));
    return this;
  }

  /** Accepted evidence for SDS-1.2 of the first assessment. */
  UUID evidence(EvidenceIntake intake) {
    return EvidenceFlow.readable(intake, contributor, world.tenant.id(), one, CLEANED, "SDS-1.2");
  }

  HttpResponse<String> offer(Actor by, UUID evidence, int version) {
    return offer(by, evidence, version, LOG);
  }

  HttpResponse<String> offer(Actor by, UUID evidence, int version, String definitionId) {
    return by.browser()
        .post(
            "/api/v1/evidence/records/" + evidence + "/offers",
            json(
                Map.of(
                    "evidenceVersion",
                    version,
                    "assessmentId",
                    other,
                    "definitionId",
                    definitionId)));
  }

  static HttpResponse<String> decide(
      Actor by, JsonNode offer, boolean accept, boolean ageFits, String comment) {
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("accept", accept);
    body.put("scopeFits", true);
    body.put("ageFits", ageFits);
    body.put("methodFits", true);
    body.put("coverageFits", true);
    if (comment != null) {
      body.put("comment", comment);
    }
    return by.browser()
        .post(
            "/api/v1/shared-evidence/" + offer.path("sharedEvidenceId").asString() + "/decision",
            json(body),
            Map.of("If-Match", offer.path("etag").asString()));
  }

  static HttpResponse<String> withdraw(Actor by, JsonNode offer) {
    return by.browser()
        .post(
            "/api/v1/shared-evidence/" + offer.path("sharedEvidenceId").asString() + "/withdrawal",
            json(Map.of("reason", "Meant for another system.")),
            Map.of("If-Match", offer.path("etag").asString()));
  }

  /** With the signed-in user, as Core's connection has it, but without Core's own checks. */
  static void execAs(UUID user, String sql, Object... args) {
    try (var connection = com.psc.core.support.Fixtures.superuser();
        var statement = connection.prepareStatement(sql);
        var signedIn = connection.createStatement()) {
      signedIn.execute("SELECT set_config('app.user_id', '" + user + "', false)");
      for (int i = 0; i < args.length; i++) {
        statement.setObject(i + 1, args[i]);
      }
      statement.executeUpdate();
    } catch (java.sql.SQLException e) {
      throw new IllegalStateException(e);
    }
  }

  static String json(Object body) {
    return Passkey.json().writeValueAsString(body);
  }
}
