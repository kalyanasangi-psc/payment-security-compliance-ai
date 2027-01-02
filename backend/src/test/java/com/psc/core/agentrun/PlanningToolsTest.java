package com.psc.core.agentrun;

import static com.psc.core.agentrun.AgentToolSupport.AI;
import static com.psc.core.agentrun.AgentToolSupport.json;
import static com.psc.core.agentrun.AgentToolSupport.map;
import static com.psc.core.support.AssessmentWorld.ok;
import static org.assertj.core.api.Assertions.assertThat;

import com.psc.core.agentrun.AgentToolSupport.StartedRun;
import com.psc.core.agentrun.AgentToolSupport.ToolClient;
import com.psc.core.agentrun.internal.RecordingAgentRuntime;
import com.psc.core.identityaccess.internal.listener.ToolListener;
import com.psc.core.support.AssessmentWorld;
import com.psc.core.support.Fixtures;
import com.psc.core.support.Json;
import com.psc.core.support.OpenApiSchemas;
import com.psc.core.support.ReleaseGate;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import tools.jackson.databind.JsonNode;

/**
 * What the AI says about the evidence and tests to plan (V51): only what the pack and the confirmed
 * architecture know, kept as a remark. It changes no plan, asks nobody and starts no test.
 */
// Release gate 1 (multi-tenant isolation) evidence.
@ReleaseGate(1)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PlanningToolsTest extends ToolListenerIntegrationTest {

  private static final String REQ = "SDS-1.1";
  private static final String ENC = "SDS-EV-ENC";
  private static final String DATABASE = "Customer database";

  @Value("${local.server.port}")
  private int port;

  @Autowired private ToolListener listener;
  @Autowired private RecordingAgentRuntime runtime;

  private AssessmentWorld world;
  private ToolClient ai;
  private String assessment;
  private StartedRun run;

  @BeforeAll
  void world() throws Exception {
    world = new AssessmentWorld(port, Files.createTempDirectory("psc-planning-packs"), "sds-1");
    runtime.bindCertificate(AgentToolSupport.thumbprint(AI));
    ai = new ToolClient(AI, listener.port());
  }

  @BeforeEach
  void aPlanningRun() {
    // The first one describes the company's systems; then a database is added to them.
    world.createAssessment(world.manager);
    JsonNode versions =
        ok(
            world
                .manager
                .browser()
                .get("/api/v1/environments/" + world.environmentId + "/architecture-versions"));
    world.saveArchitecture(
        map(
            "basedOn",
            versions.get(0).path("architectureVersionId").asString(),
            "elements",
            List.of(
                map("elementId", "c-1", "type", "application", "name", AssessmentWorld.COMPONENT),
                map("elementId", "c-2", "type", "database", "name", DATABASE)),
            "relationships",
            List.of(),
            "dataFlows",
            List.of(),
            "trustBoundaries",
            List.of()),
        true);
    assessment = world.createAssessment(world.manager);
    AgentToolSupport.toScoping(world, assessment);
    run = AgentToolSupport.start(runtime, world.manager, assessment, "planning_collection", null);
  }

  @AfterEach
  void endTheRun() {
    AgentToolSupport.cancelIfActive(world.manager, assessment, run.runId());
  }

  private HttpResponse<String> call(String tool, Object body) {
    return ai.call(tool, run.token(), run.threadId(), UUID.randomUUID().toString(), json(body));
  }

  private JsonNode data(String tool, Object body) {
    HttpResponse<String> response = call(tool, body);
    assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
    JsonNode data = Json.read(response.body()).path("data");
    AgentToolSupport.assertOutput(tool, data);
    return data;
  }

  private void refused(String tool, Object body, int status, String code) {
    HttpResponse<String> response = call(tool, body);
    assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
    assertThat(response.body()).contains(code);
  }

  private static Map<String, Object> evidence(String definition, String component, String reason) {
    return map(
        "requirementId",
        REQ,
        "items",
        List.of(
            map("definitionId", definition, "components", List.of(component), "reason", reason)));
  }

  private static Map<String, Object> tests(String... ids) {
    return map(
        "requirementId",
        REQ,
        "tests",
        java.util.Arrays.stream(ids)
            .map(id -> map("testId", id, "reason", "It shows it"))
            .toList());
  }

  private JsonNode results() {
    JsonNode list =
        ok(
            world
                .assessor
                .browser()
                .get("/api/v1/assessments/" + assessment + "/requirements/" + REQ + "/ai-results"));
    OpenApiSchemas.assertValid("AiResultList", list);
    return list.path("items");
  }

  @Test
  void itSeesThePlanAndOnlyTheComponentsThatFit() {
    JsonNode basis = data("get_planning_basis", map("requirementId", REQ));
    assertThat(basis.path("evidence").valueStream().map(e -> e.path("definitionId").asString()))
        .containsExactly(ENC);
    assertThat(basis.path("components").valueStream().map(e -> e.path("name").asString()))
        .containsExactly(DATABASE);
    assertThat(basis.path("tests").isEmpty()).isFalse();
    refused("get_planning_basis", map("requirementId", "SDS-9.9"), 404, "NOT_FOUND");
  }

  @Test
  void itsRemarksAreShownAndChangeNothing() {
    String test =
        data("get_planning_basis", map("requirementId", REQ))
            .path("tests")
            .get(0)
            .path("testId")
            .asString();
    long changes =
        Fixtures.count(
            "SELECT count(*) FROM psc.status_history WHERE version_id = (SELECT id FROM"
                + " psc.assessment_version WHERE assessment_id = ?::uuid)",
            assessment);
    data("propose_evidence_requirements", evidence(ENC, DATABASE, "An earlier thought"));
    data("propose_evidence_requirements", evidence(ENC, DATABASE, "The records are kept there"));
    data("create_security_test_plan", tests(test));
    JsonNode said = results();
    assertThat(said.valueStream().map(s -> s.path("kind").asString()))
        .containsExactlyInAnyOrder("evidence_plan", "test_plan"); // the latest of each
    JsonNode plan =
        said.valueStream()
            .filter(s -> s.path("kind").asString().equals("evidence_plan"))
            .findFirst()
            .orElseThrow();
    assertThat(plan.at("/content/items/0/components/0").asString()).isEqualTo(DATABASE);
    assertThat(plan.at("/content/items/0/reason").asString())
        .isEqualTo("The records are kept there");
    for (String table : List.of("evidence_request", "security_test_plan")) {
      assertThat(
              Fixtures.count(
                  "SELECT count(*) FROM psc." + table + " WHERE assessment_id = ?::uuid",
                  assessment))
          .as(table)
          .isZero();
    }
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.status_history WHERE version_id = (SELECT id FROM"
                    + " psc.assessment_version WHERE assessment_id = ?::uuid)",
                assessment))
        .isEqualTo(changes);
  }

  @Test
  void itCannotInventEvidenceComponentsOrTests() {
    String evidence = "propose_evidence_requirements";
    refused(evidence, evidence("SDS-EV-KEYREV", DATABASE, "Why"), 422, "EVIDENCE_NOT_PLANNED");
    refused(evidence, evidence(ENC, "Another database", "Why"), 422, "COMPONENT_UNKNOWN");
    // It exists, but this evidence does not come from such a component.
    refused(evidence, evidence(ENC, AssessmentWorld.COMPONENT, "Why"), 422, "COMPONENT_UNKNOWN");
    refused(evidence, evidence(ENC, DATABASE, "arn:aws:iam::123456789012:role/x"), 422, "code");
    refused("create_security_test_plan", tests("SDS-T-NONE"), 422, "TEST_UNKNOWN");
    String test =
        data("get_planning_basis", map("requirementId", REQ))
            .path("tests")
            .get(0)
            .path("testId")
            .asString();
    refused("create_security_test_plan", tests(test, test), 422, "TEST_UNKNOWN");
    assertThat(results().isEmpty()).isTrue();
  }

  @Test
  void aRunOfAnotherKindMayNotPlan() {
    AgentToolSupport.cancelIfActive(world.manager, assessment, run.runId());
    run = AgentToolSupport.start(runtime, world.manager, assessment, "validation_gaps", null);
    HttpResponse<String> response = call("get_planning_basis", map("requirementId", REQ));
    assertThat(response.statusCode()).as(response.body()).isEqualTo(403);
  }
}
