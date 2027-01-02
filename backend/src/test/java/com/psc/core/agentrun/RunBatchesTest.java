package com.psc.core.agentrun;

import static com.psc.core.agentrun.AgentToolSupport.AI;
import static com.psc.core.agentrun.AgentToolSupport.json;
import static com.psc.core.agentrun.AgentToolSupport.map;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.psc.core.agentrun.AgentToolSupport.StartedRun;
import com.psc.core.agentrun.AgentToolSupport.ToolClient;
import com.psc.core.agentrun.internal.RecordingAgentRuntime;
import com.psc.core.evidence.AgentEvidence;
import com.psc.core.evidence.EvidenceIntake;
import com.psc.core.identityaccess.internal.listener.ToolListener;
import com.psc.core.support.AssessmentWorld;
import com.psc.core.support.Fixtures;
import com.psc.core.support.PackFixtures;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import tools.jackson.databind.JsonNode;

/**
 * A large standard is dealt with in parts, each requirement exactly once (ADR-0025 amendment 9).
 * The invented large standard has 300 assessable requirements.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RunBatchesTest extends ToolListenerIntegrationTest {

  private static final String QUOTE = "All demo keys were reviewed";
  private static final String TEXT =
      "{\"format\":\"zip\",\"units\":[{\"name\":\"record.txt\",\"format\":\"text\","
          + "\"content\":\"Key review. All demo keys were reviewed.\"}]}";

  @Value("${local.server.port}")
  private int port;

  @Autowired private ToolListener listener;
  @Autowired private RecordingAgentRuntime runtime;
  @Autowired private EvidenceIntake intake;

  private AssessmentWorld world;
  private ToolClient ai;

  @BeforeAll
  void world() throws Exception {
    world =
        new AssessmentWorld(
            port,
            Files.createTempDirectory("psc-batch-packs"),
            "sds-1",
            small ->
                PackFixtures.renamed(
                    PackFixtures.large(),
                    "sds-large-" + UUID.randomUUID().toString().substring(0, 8)));
    runtime.bindCertificate(AgentToolSupport.thumbprint(AI));
    ai = new ToolClient(AI, listener.port());
  }

  private StartedRun start(String assessment, String graph) {
    return AgentToolSupport.start(runtime, world.manager, assessment, graph, null);
  }

  /** What the AI service was told to deal with; empty: everything. */
  private List<String> part(StartedRun run) {
    String ids =
        runtime
            .started(UUID.fromString(run.threadId()))
            .orElseThrow()
            .input()
            .get("requirementIds");
    return ids == null ? List.of() : List.of(ids.split(","));
  }

  private HttpResponse<String> call(StartedRun run, String tool, Object body) {
    return ai.call(tool, run.token(), run.threadId(), UUID.randomUUID().toString(), json(body));
  }

  private void done(StartedRun run) {
    HttpResponse<String> response = call(run, "complete_run", map("outcome", "completed"));
    assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
  }

  private static List<String> catalogue(String assessment) {
    return List.of(
        Fixtures.text(
                "SELECT string_agg(s.requirement_id, ',' ORDER BY s.ordinal)"
                    + " FROM psc.requirement_status s JOIN psc.assessment_version v"
                    + " ON v.id = s.version_id WHERE v.assessment_id = ?::uuid",
                assessment)
            .split(","));
  }

  private static void allApplicable(String assessment) {
    Fixtures.asBefore(
        "UPDATE psc.requirement_status SET applicability = 'applicable' WHERE version_id IN"
            + " (SELECT id FROM psc.assessment_version WHERE assessment_id = ?::uuid)",
        assessment);
  }

  private HttpResponse<String> leaveToAPerson(StartedRun run, String requirement) {
    return call(
        run,
        "request_human_review",
        map("subjectRef", requirement, "reason", "No evidence was given for it"));
  }

  @Test
  void scopingTakesInEveryRequirementOnceInPartsOf40() {
    String assessment = world.createAssessment(world.manager);
    List<String> seen = new ArrayList<>();
    for (int n = 0; n < 8; n++) {
      StartedRun run = start(assessment, "scoping_applicability");
      List<String> part = part(run);
      assertThat(part).hasSize(40);
      if (n < 7) {
        seen.addAll(part);
      } else {
        // 20 are left; the rest of the part is what was looked at longest ago.
        assertThat(part.subList(0, 20)).doesNotContainAnyElementsOf(seen);
        seen.addAll(part.subList(0, 20));
      }
      done(run);
    }
    assertThat(seen).containsExactlyElementsOf(catalogue(assessment));
  }

  @Test
  void validationGoesOnWhereItStoppedAndStaysWithinItsPart() {
    String assessment = world.createAssessment(world.manager);
    allApplicable(assessment);
    List<String> all = catalogue(assessment);

    StartedRun first = start(assessment, "validation_gaps");
    assertThat(part(first)).containsExactlyElementsOf(all.subList(0, 8));
    assertThat(leaveToAPerson(first, all.get(8)).statusCode()).isEqualTo(404);
    // The AI service is lost after two of eight.
    for (String requirement : all.subList(0, 2)) {
      HttpResponse<String> left = leaveToAPerson(first, requirement);
      assertThat(left.statusCode()).as(left.body()).isEqualTo(200);
    }
    AgentToolSupport.cancelIfActive(world.manager, assessment, first.runId());

    // Never tried comes before tried and lost; nothing dealt with is done again.
    StartedRun second = start(assessment, "validation_gaps");
    assertThat(part(second)).containsExactlyElementsOf(all.subList(8, 16));
    done(second);
    assertThat(new HashSet<>(part(second))).doesNotContainAnyElementsOf(all.subList(0, 2));
  }

  @Test
  void anInterviewIsNotMetByWhatADocumentSays() {
    String assessment = world.createAssessment(world.manager);
    allApplicable(assessment);
    JsonNode requirement =
        world
            .pack
            .files()
            .get("catalogue.json")
            .path("requirements")
            .valueStream()
            .filter(r ->
                catalogue(assessment).subList(0, 8).contains(r.path("requirementId").asString()))
            .filter(r ->
                r.path("testingProcedures")
                    .valueStream()
                    .anyMatch(p -> byPerson(p.path("procedureTypes"))))
            .findFirst()
            .orElseThrow();
    String id = requirement.path("requirementId").asString();
    UUID evidence =
        AgentEvidence.readable(intake, world.tenant.id(), world.owner, assessment, TEXT, id);
    StartedRun run = start(assessment, "validation_gaps");
    HttpResponse<String> refused =
        call(
            run,
            "save_draft_finding",
            map(
                "requirementId",
                id,
                "proposedStatus",
                "satisfied",
                "rationale",
                "The record says that everybody was asked",
                "citations",
                List.of(
                    map("kind", "catalogue", "ref", id),
                    map("kind", "evidence", "ref", evidence.toString())),
                "quotes",
                List.of(map("evidenceId", evidence.toString(), "quote", QUOTE)),
                "evidenceRead",
                List.of(map("evidenceId", evidence.toString(), "evidenceVersion", 1)),
                "procedures",
                requirement
                    .path("testingProcedures")
                    .valueStream()
                    .map(p ->
                        map(
                            "procedureId",
                            p.path("procedureId").asString(),
                            "result",
                            "met",
                            "evidenceIds",
                            List.of(evidence.toString()),
                            "reason",
                            "The record says so"))
                    .toList()));
    assertThat(refused.statusCode()).as(refused.body()).isEqualTo(422);
    assertThat(refused.body()).contains("PROCEDURE_NEEDS_A_PERSON");
    AgentToolSupport.cancelIfActive(world.manager, assessment, run.runId());
  }

  private static boolean byPerson(JsonNode types) {
    return types
        .valueStream()
        .allMatch(t -> List.of("interview", "observation").contains(t.asString()));
  }

  @Test
  void aSmallRemainderIsOneRunWithoutAPart() {
    String assessment = world.createAssessment(world.manager);
    Fixtures.asBefore(
        "UPDATE psc.requirement_status SET applicability = CASE WHEN ordinal <= (SELECT"
            + " ordinal FROM psc.requirement_status x WHERE x.version_id ="
            + " requirement_status.version_id ORDER BY ordinal OFFSET 7 LIMIT 1)"
            + " THEN 'applicable' ELSE 'not_applicable' END WHERE version_id IN"
            + " (SELECT id FROM psc.assessment_version WHERE assessment_id = ?::uuid)",
        assessment);
    StartedRun run = start(assessment, "validation_gaps");
    assertThat(part(run)).isEmpty();
    done(run);
  }

  @Test
  void whatIsAcceptedIsNotAssessedAgainInASmallStandardNeither() {
    String assessment = world.createAssessment(world.manager);
    List<String> all = catalogue(assessment);
    Fixtures.asBefore(
        "UPDATE psc.requirement_status SET applicability = CASE WHEN requirement_id = ANY"
            + " (string_to_array(?, ',')) THEN 'applicable' ELSE 'not_applicable' END,"
            + " approval = CASE WHEN requirement_id = ? THEN 'accepted' ELSE approval END"
            + " WHERE version_id IN"
            + " (SELECT id FROM psc.assessment_version WHERE assessment_id = ?::uuid)",
        String.join(",", all.subList(0, 3)),
        all.get(0),
        assessment);
    StartedRun run = start(assessment, "validation_gaps");
    assertThat(part(run)).containsExactlyElementsOf(all.subList(1, 3));
    done(run);
  }

  @Test
  void whatIsLeftOfALargeStandardStaysAPart() {
    String assessment = world.createAssessment(world.manager);
    allApplicable(assessment);
    String accept =
        "UPDATE psc.requirement_status SET approval = 'accepted' WHERE version_id IN"
            + " (SELECT id FROM psc.assessment_version WHERE assessment_id = ?::uuid)";
    Fixtures.asBefore(
        accept
            + " AND ordinal NOT IN (SELECT ordinal FROM psc.requirement_status x"
            + " WHERE x.version_id = requirement_status.version_id ORDER BY ordinal DESC LIMIT 3)",
        assessment);
    List<String> all = catalogue(assessment);
    StartedRun run = start(assessment, "validation_gaps");
    assertThat(part(run)).containsExactlyElementsOf(all.subList(297, 300));
    done(run);

    Fixtures.asBefore(accept, assessment);
    HttpResponse<String> refused =
        world
            .manager
            .browser()
            .post(
                "/api/v1/assessments/" + assessment + "/agent-runs",
                "{\"graph\":\"validation_gaps\"}");
    assertThat(refused.statusCode()).isEqualTo(409);
    assertThat(refused.body()).contains("NOTHING_TO_ASSESS");
  }

  @Test
  void theDatabaseKeepsThePartOfARunAsItWasStarted() {
    String assessment = world.createAssessment(world.manager);
    StartedRun run = start(assessment, "scoping_applicability");
    assertThatThrownBy(() ->
            Fixtures.exec("DELETE FROM psc.agent_run_requirement WHERE run_id = ?", run.runId()))
        .hasMessageContaining("psc:");
    assertThatThrownBy(() ->
            Fixtures.exec(
                "INSERT INTO psc.agent_run_requirement (tenant_id, run_id, version_id,"
                    + " requirement_id) SELECT r.tenant_id, r.id, r.version_id,"
                    + " s.requirement_id FROM psc.agent_run r JOIN psc.requirement_status s"
                    + " ON s.version_id = r.version_id WHERE r.id = ? AND NOT EXISTS (SELECT 1 FROM"
                    + " psc.agent_run_requirement b WHERE b.run_id = r.id"
                    + " AND b.requirement_id = s.requirement_id) LIMIT 1",
                run.runId()))
        .hasMessageContaining("psc:agent_run_requirement_invalid");
    done(run);
  }
}
