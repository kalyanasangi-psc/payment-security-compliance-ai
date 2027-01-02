package com.psc.core.agentrun;

import static com.psc.core.agentrun.AgentToolSupport.AI;
import static com.psc.core.agentrun.AgentToolSupport.json;
import static com.psc.core.agentrun.AgentToolSupport.map;
import static com.psc.core.support.AssessmentWorld.ok;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.psc.core.agentrun.AgentToolSupport.StartedRun;
import com.psc.core.agentrun.AgentToolSupport.ToolClient;
import com.psc.core.agentrun.internal.RecordingAgentRuntime;
import com.psc.core.evidence.AgentEvidence;
import com.psc.core.evidence.EvidenceIntake;
import com.psc.core.identityaccess.internal.listener.ToolListener;
import com.psc.core.orchestration.internal.LeadTicks;
import com.psc.core.support.AssessmentWorld;
import com.psc.core.support.AssessmentWorld.Actor;
import com.psc.core.support.Fixtures;
import com.psc.core.support.Json;
import com.psc.core.support.OpenApiSchemas;
import com.psc.core.support.PackFixtures;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;

/**
 * Core leads an assessment (ADR-0025 amendment 9): it starts what is next after each decision of a
 * person and waits where one is needed. The AI service is recorded here; {@code LeadEndToEndTest}
 * has the real one.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class LeadTest extends ToolListenerIntegrationTest {

  private static final String VERSION =
      "(SELECT id FROM psc.assessment_version WHERE assessment_id = ?::uuid)";

  @Value("${local.server.port}")
  private int port;

  @Autowired private ToolListener listener;
  @Autowired private RecordingAgentRuntime runtime;
  @Autowired private ApplicationContext core;
  @Autowired private EvidenceIntake intake;

  private AssessmentWorld world;
  private AssessmentWorld large;
  private ToolClient ai;

  @BeforeAll
  void worlds() throws Exception {
    world = new AssessmentWorld(port, Files.createTempDirectory("psc-lead-packs"), "sds-1");
    large =
        new AssessmentWorld(
            port,
            Files.createTempDirectory("psc-lead-large"),
            "sds-1",
            small ->
                PackFixtures.renamed(
                    PackFixtures.large(),
                    "sds-large-" + UUID.randomUUID().toString().substring(0, 8)));
    runtime.bindCertificate(AgentToolSupport.thumbprint(AI));
    ai = new ToolClient(AI, listener.port());
  }

  @AfterEach
  void recover() {
    runtime.recover();
  }

  private static String path(String assessment) {
    return "/api/v1/assessments/" + assessment + "/ai-lead";
  }

  private static HttpResponse<String> lead(Actor by, String assessment, boolean on) {
    return by.browser().post(path(assessment), "{\"led\":" + on + "}");
  }

  private static JsonNode view(Actor by, String assessment) {
    JsonNode view = ok(by.browser().get(path(assessment)));
    OpenApiSchemas.assertValid("AiLead", view);
    return view;
  }

  private String look(String assessment) {
    return LeadTicks.look(core, assessment);
  }

  private String settle(String assessment) {
    return LeadTicks.settle(core, assessment);
  }

  private static long runs(String assessment, String graph) {
    return Fixtures.count(
        "SELECT count(*) FROM psc.agent_run WHERE assessment_id = ?::uuid AND graph = ?",
        assessment,
        graph);
  }

  /** The run of this kind that is going on, as the AI service sees it. */
  private StartedRun running(String assessment, String graph) {
    String run =
        Fixtures.text(
            "SELECT id::text FROM psc.agent_run WHERE assessment_id = ?::uuid AND graph = ?"
                + " AND status = 'running' ORDER BY created_at LIMIT 1",
            assessment,
            graph);
    String thread =
        Fixtures.text("SELECT thread_id::text FROM psc.agent_run WHERE id = ?::uuid", run);
    return new StartedRun(
        UUID.fromString(run),
        thread,
        runtime.started(UUID.fromString(thread)).orElseThrow().token().value());
  }

  private void end(StartedRun run, Object body) {
    HttpResponse<String> done =
        ai.call(
            "complete_run", run.token(), run.threadId(), UUID.randomUUID().toString(), json(body));
    assertThat(done.statusCode()).as(done.body()).isEqualTo(200);
  }

  private void done(String assessment, String graph) {
    end(running(assessment, graph), map("outcome", "completed"));
  }

  /** From the start to scoping, with the decisions people make there. */
  private void toScoping(AssessmentWorld w, String assessment) {
    assertThat(settle(assessment)).isEqualTo("discovery");
    AssessmentWorld.move(w.manager, assessment, "profile_confirmation");
    assertThat(settle(assessment)).isEqualTo("conditions");
    String profile =
        Fixtures.text(
            "SELECT id::text FROM psc.review_task WHERE assessment_id = ?::uuid"
                + " AND kind = 'profile_confirmation' AND status = 'open'",
            assessment);
    ok(AssessmentWorld.decide(w.owner, profile, "approve"));
    assertThat(settle(assessment)).isEqualTo("ai_working");
    assertThat(LeadTicks.state(assessment)).isEqualTo("scoping");
  }

  private static void allApplicable(String assessment) {
    Fixtures.asBefore(
        "UPDATE psc.requirement_status SET applicability = 'applicable' WHERE version_id = "
            + VERSION,
        assessment);
  }

  private static void state(String assessment, String state) {
    Fixtures.asBefore(
        "UPDATE psc.assessment_version SET lifecycle_state = '"
            + state
            + "' WHERE assessment_id = ?::uuid",
        assessment);
  }

  // ---------- The switch ----------

  @Test
  void itIsOffUntilAPersonSwitchesItOnAndCanBeSwitchedOff() {
    String assessment = world.createAssessment(world.manager);
    JsonNode off = view(world.manager, assessment);
    assertThat(off.path("led").asBoolean()).isFalse();
    assertThat(off.path("available").asBoolean()).isTrue();

    assertThat(lead(world.assessor, assessment, true).statusCode()).isEqualTo(403);
    assertThat(lead(world.owner, assessment, true).statusCode()).isEqualTo(403);
    JsonNode on = ok(lead(world.manager, assessment, true));
    OpenApiSchemas.assertValid("AiLead", on);
    assertThat(on.path("led").asBoolean()).isTrue();
    assertThat(on.path("ledByMe").asBoolean()).isTrue();
    assertThat(view(world.manager2, assessment).path("ledByMe").asBoolean()).isFalse();
    assertThat(settle(assessment)).isEqualTo("discovery");
    assertThat(LeadTicks.state(assessment)).isEqualTo("discovery");

    ok(lead(world.manager, assessment, false));
    AssessmentWorld.move(world.manager, assessment, "profile_confirmation");
    String profile =
        Fixtures.text(
            "SELECT id::text FROM psc.review_task WHERE assessment_id = ?::uuid"
                + " AND kind = 'profile_confirmation' AND status = 'open'",
            assessment);
    ok(AssessmentWorld.decide(world.owner, profile, "approve"));
    look(assessment);
    assertThat(LeadTicks.state(assessment)).isEqualTo("profile_confirmation");
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.audit_event WHERE action = 'setAiLead' AND subject_id = "
                    + VERSION
                    + "::text",
                assessment))
        .isEqualTo(2);
  }

  @Test
  void anotherCompanySeesAndSwitchesNothing() {
    String assessment = world.createAssessment(world.manager);
    assertThat(large.manager.browser().get(path(assessment)).statusCode()).isEqualTo(404);
    assertThat(lead(large.manager, assessment, true).statusCode()).isEqualTo(404);
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.assessment_lead WHERE version_id = " + VERSION,
                assessment))
        .isZero();
  }

  @Test
  void theDatabaseRefusesToSwitchItOnForSomebodyElse() {
    String assessment = world.createAssessment(world.manager);
    ok(lead(world.manager, assessment, true));
    assertThatThrownBy(
            () -> {
              try (Connection c = Fixtures.asApp();
                  Statement session = c.createStatement()) {
                session.execute(
                    "SELECT set_config('app.tenant_id', '"
                        + world.tenant.id()
                        + "', false), set_config('app.user_id', '"
                        + world.manager2.userId()
                        + "', false)");
                session.execute(
                    "UPDATE psc.assessment_lead SET (user_id, membership_id) = (SELECT user_id, id FROM"
                        + " psc.membership WHERE user_id = '"
                        + world.owner.userId()
                        + "' LIMIT 1) WHERE version_id = (SELECT id FROM psc.assessment_version WHERE"
                        + " assessment_id = '"
                        + assessment
                        + "')");
              }
            })
        .hasMessageContaining("psc:actor_mismatch");
  }

  // ---------- The steps ----------

  @Test
  void peopleDecideAndCoreGoesOnAfterEachDecision() {
    String assessment = world.createAssessment(world.manager);
    ok(lead(world.manager, assessment, true));
    toScoping(world, assessment);
    assertThat(runs(assessment, "scoping_applicability")).isOne();
    look(assessment);
    assertThat(runs(assessment, "scoping_applicability")).isOne(); // one at a time
    done(assessment, "scoping_applicability");

    // The AI proposed nothing, so a person decides what is in scope.
    assertThat(settle(assessment)).isEqualTo("conditions");
    JsonNode waits = view(world.manager, assessment);
    assertThat(waits.path("waitingStep").asString()).isEqualTo("scope_review");
    assertThat(waits.path("messages").get(0).asString()).contains("scope decision");
    AssessmentWorld.created(
        AssessmentWorld.scope(
            world.manager, assessment, AssessmentWorld.COMPONENT, "in", "It stores the data"));
    // Nothing is left to do, also before Core has looked again.
    assertThat(view(world.manager, assessment).path("waiting").asString()).isEqualTo("ai_working");
    assertThat(settle(assessment)).isEqualTo("conditions");
    assertThat(LeadTicks.state(assessment)).isEqualTo("applicability");
    ok(
        AssessmentWorld.propose(
            world.manager, assessment, "SDS-1.1", "applicability", "applicable", "It stores data"));
    JsonNode na =
        ok(
            AssessmentWorld.propose(
                world.manager,
                assessment,
                "SDS-1.2",
                "applicability",
                "not_applicable",
                "The component handles marketing content only and is outside the boundary."));
    assertThat(settle(assessment)).isEqualTo("reviews"); // not before the second person
    ok(AssessmentWorld.decide(world.assessor, na.path("reviewId").asString(), "approve"));

    // The AI looks at the plan; whether it has remarks or not, the evidence is asked for.
    assertThat(settle(assessment)).isEqualTo("ai_working");
    assertThat(LeadTicks.state(assessment)).isEqualTo("planning");
    done(assessment, "planning_collection");
    assertThat(settle(assessment)).isEqualTo("ai_working"); // a second try, not a third
    done(assessment, "planning_collection");

    // Evidence is asked for from the plan, once, and then it waits for people.
    assertThat(settle(assessment)).isEqualTo("evidence");
    assertThat(LeadTicks.state(assessment)).isEqualTo("collection");
    long asked =
        Fixtures.count(
            "SELECT count(*) FROM psc.evidence_request WHERE assessment_id = ?::uuid", assessment);
    assertThat(asked).isPositive();
    settle(assessment);
    assertThat(
            Fixtures.count(
                "SELECT count(DISTINCT definition_id) FROM psc.evidence_request"
                    + " WHERE assessment_id = ?::uuid AND requested_by = ?",
                assessment,
                world.manager.userId()))
        .isEqualTo(asked);
    Fixtures.asBefore(
        "UPDATE psc.evidence_request SET status = 'blocked', blocked_reason = 'Not there yet'"
            + " WHERE assessment_id = ?::uuid",
        assessment);

    assertThat(settle(assessment)).isEqualTo("ai_working");
    assertThat(LeadTicks.state(assessment)).isEqualTo("validation");
    StartedRun run = running(assessment, "validation_gaps");
    HttpResponse<String> left =
        ai.call(
            "request_human_review",
            run.token(),
            run.threadId(),
            UUID.randomUUID().toString(),
            json(map("subjectRef", "SDS-1.1", "reason", "No evidence was given for it")));
    assertThat(left.statusCode()).as(left.body()).isEqualTo(200);
    end(run, map("outcome", "completed"));

    // What the AI left to a person waits for a person, and is named.
    assertThat(settle(assessment)).isEqualTo("reviews");
    assertThat(LeadTicks.state(assessment)).isEqualTo("verification");
    JsonNode progress = view(world.manager, assessment).path("progress");
    assertThat(progress.path("forPerson").get(0).path("requirementId").asString())
        .isEqualTo("SDS-1.1");
    assertThat(progress.path("forPerson").get(0).path("reason").asString()).isEqualTo("ai_asked");
    assertThat(
            progress.path("judged").asInt()
                + progress.path("leftToPerson").asInt()
                + progress.path("waiting").asInt()
                + progress.path("undetermined").asInt()
                + progress.path("notApplicable").asInt())
        .isEqualTo(progress.path("total").asInt());
    allMarkedAsLed(assessment, "startAgentRun", true);
    allMarkedAsLed(assessment, "createEvidenceRequest", true);
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.audit_event WHERE action = 'transitionAssessmentLifecycle'"
                    + " AND details ->> 'led' = 'true' AND subject_id IN (?, (SELECT id::text FROM"
                    + " psc.assessment_version WHERE assessment_id = ?::uuid))",
                assessment,
                assessment))
        .isPositive();
  }

  @Test
  void everyRequirementOfALargeStandardIsDealtWithOnceWithoutAPerson() {
    String assessment = large.createAssessment(large.manager);
    allApplicable(assessment);
    state(assessment, "validation");
    ok(lead(large.manager, assessment, true));
    List<String> seen = new ArrayList<>();
    for (int n = 0; n < 38; n++) {
      assertThat(look(assessment)).isEqualTo("ai_working");
      StartedRun run = running(assessment, "validation_gaps");
      for (String id :
          runtime
              .started(UUID.fromString(run.threadId()))
              .orElseThrow()
              .input()
              .get("requirementIds")
              .split(",")) {
        seen.add(id);
      }
      // Nobody has sent evidence; the AI leaves all of the part to a person.
      for (String id : seen.subList(n * 8, seen.size())) {
        HttpResponse<String> left =
            ai.call(
                "request_human_review",
                run.token(),
                run.threadId(),
                UUID.randomUUID().toString(),
                json(map("subjectRef", id, "reason", "No evidence was given for it")));
        assertThat(left.statusCode()).as(left.body()).isEqualTo(200);
      }
      end(run, map("outcome", "completed"));
    }
    assertThat(seen).hasSize(300).doesNotHaveDuplicates();
    JsonNode progress = view(large.manager, assessment).path("progress");
    assertThat(progress.path("leftToPerson").asInt()).isEqualTo(300);
    assertThat(progress.path("waiting").asInt()).isZero();
    look(assessment);
    assertThat(runs(assessment, "validation_gaps")).isEqualTo(38);
  }

  @Test
  void planningOfALargeStandardGoesInPartsAndStaysInThem() {
    String assessment = large.createAssessment(large.manager);
    allApplicable(assessment);
    state(assessment, "planning");
    ok(lead(large.manager, assessment, true));
    List<String> seen = new ArrayList<>();
    for (int n = 0; n < 2; n++) {
      assertThat(look(assessment)).isEqualTo("ai_working");
      StartedRun run = running(assessment, "planning_collection");
      List<String> part =
          List.of(
              runtime
                  .started(UUID.fromString(run.threadId()))
                  .orElseThrow()
                  .input()
                  .get("requirementIds")
                  .split(","));
      assertThat(part).hasSize(40);
      String outside =
          Fixtures.text(
              "SELECT min(requirement_id) FROM psc.requirement_status s WHERE version_id = "
                  + VERSION
                  + " AND NOT EXISTS (SELECT 1 FROM psc.agent_run_requirement b WHERE b.version_id ="
                  + " s.version_id AND b.requirement_id = s.requirement_id)",
              assessment);
      for (String tool : List.of("get_planning_basis", "propose_evidence_requirements")) {
        Object body =
            tool.startsWith("get")
                ? map("requirementId", outside)
                : map("requirementId", outside, "items", List.of());
        HttpResponse<String> refused =
            ai.call(tool, run.token(), run.threadId(), UUID.randomUUID().toString(), json(body));
        assertThat(refused.statusCode()).as(refused.body()).isEqualTo(404);
      }
      for (String id : part) {
        HttpResponse<String> looked =
            ai.call(
                "propose_evidence_requirements",
                run.token(),
                run.threadId(),
                UUID.randomUUID().toString(),
                json(map("requirementId", id, "items", List.of())));
        assertThat(looked.statusCode()).as(looked.body()).isEqualTo(200);
      }
      seen.addAll(part);
      end(run, map("outcome", "completed"));
    }
    assertThat(seen).hasSize(80).doesNotHaveDuplicates();
  }

  @Test
  void theDraftOfTheReportIsMadeAlsoWhenTheAiWritesNothing() {
    String assessment = world.createAssessment(world.manager);
    toReporting(assessment);
    ok(lead(world.manager, assessment, true));
    for (int n = 0; n < 2; n++) {
      assertThat(look(assessment)).isEqualTo("ai_working");
      done(assessment, "reporting");
    }
    settle(assessment);
    assertThat(LeadTicks.state(assessment))
        .as(view(world.manager, assessment).toString())
        .isEqualTo("final_review");
    assertThat(runs(assessment, "reporting")).isEqualTo(2);
    assertThat(reports(assessment)).isOne();
  }

  @Test
  void theTextOfTheAiIsInTheDraft() {
    String assessment = world.createAssessment(world.manager);
    toReporting(assessment);
    ok(lead(world.manager, assessment, true));
    assertThat(look(assessment)).isEqualTo("ai_working");
    StartedRun run = running(assessment, "reporting");
    String results =
        Json.read(
                ai.call(
                        "get_report_basis",
                        run.token(),
                        run.threadId(),
                        UUID.randomUUID().toString(),
                        "{}")
                    .body())
            .at("/data/results")
            .asString();
    HttpResponse<String> written =
        ai.call(
            "submit_report_narrative",
            run.token(),
            run.threadId(),
            UUID.randomUUID().toString(),
            json(
                map(
                    "results",
                    results,
                    "sectionId",
                    "overview",
                    "text",
                    "Looked at: {requirements}.")));
    assertThat(written.statusCode()).as(written.body()).isEqualTo(200);
    end(run, map("outcome", "completed"));
    settle(assessment);
    assertThat(LeadTicks.state(assessment))
        .as(view(world.manager, assessment).toString())
        .isEqualTo("final_review");
    assertThat(runs(assessment, "reporting")).isOne();
    assertThat(reports(assessment)).isOne();
    assertThat(
            Fixtures.count(
                "SELECT count(*) FROM psc.report WHERE assessment_id = ?::uuid"
                    + " AND content::text LIKE '%Written by an AI%'"
                    + " AND label = 'ai_generated_draft'",
                assessment))
        .isOne();
    // It is a draft until a second person has reviewed it.
    String report =
        Fixtures.text("SELECT id FROM psc.report WHERE assessment_id = ?::uuid", assessment);
    HttpResponse<String> asked =
        world.manager.browser().post("/api/v1/reports/" + report + "/approval-requests", "{}");
    assertThat(asked.statusCode()).as(asked.body()).isEqualTo(202);
    String review = Json.read(asked.body()).path("reviewId").asString();
    AssessmentWorld.decide(world.owner, review, "approve", "Read and agreed.");
    assertThat(Fixtures.text("SELECT label FROM psc.report WHERE id = ?::uuid", report))
        .isEqualTo("customer_reviewed");
  }

  private void toReporting(String assessment) {
    AgentToolSupport.toScoping(world, assessment);
    AssessmentWorld.created(
        AssessmentWorld.scope(
            world.manager, assessment, AssessmentWorld.COMPONENT, "in", "It stores the data"));
    allApplicable(assessment);
    state(assessment, "reporting");
  }

  private static long reports(String assessment) {
    return Fixtures.count(
        "SELECT count(*) FROM psc.report WHERE assessment_id = ?::uuid", assessment);
  }

  // ---------- When it cannot go on ----------

  @Test
  void itWaitsAtTheLimitAndGoesOnAfterwards() {
    String assessment = world.createAssessment(world.manager);
    allApplicable(assessment);
    state(assessment, "validation");
    ok(lead(world.manager, assessment, true));
    assertThat(look(assessment)).isEqualTo("ai_working");
    end(
        running(assessment, "validation_gaps"),
        map("outcome", "failed", "stoppedBy", "spending_limit"));
    assertThat(look(assessment)).isEqualTo("money_limit");
    assertThat(runs(assessment, "validation_gaps")).isOne();
    assertThat(LeadTicks.state(assessment)).isEqualTo("validation");

    // Later it tries the same requirements again: they were not at fault.
    String first = input(assessment);
    Fixtures.asBefore(
        "UPDATE psc.agent_run SET created_at = created_at - interval '1 hour', segment_started_at ="
            + " segment_started_at - interval '1 hour', segment_ends_at = segment_ends_at -"
            + " interval '1 hour', ended_at = ended_at - interval '1 hour'"
            + " WHERE assessment_id = ?::uuid",
        assessment);
    assertThat(look(assessment)).isEqualTo("ai_working");
    assertThat(input(assessment)).isEqualTo(first);
  }

  @Test
  void afterFiveEarlyEndsInARowOnlyAPersonStartsItAgain() {
    String assessment = world.createAssessment(world.manager);
    allApplicable(assessment);
    state(assessment, "validation");
    ok(lead(world.manager, assessment, true));
    for (int n = 0; n < 5; n++) {
      assertThat(look(assessment)).as("run " + n).isEqualTo("ai_working");
      end(
          running(assessment, "validation_gaps"),
          map("outcome", "failed", "stoppedBy", "model_unavailable"));
      assertThat(look(assessment)).isIn("ai_unavailable", "ai_keeps_failing");
      // The pause is over, whatever its length.
      Fixtures.asBefore(
          "UPDATE psc.agent_run SET segment_started_at = segment_started_at - interval '1 day',"
              + " segment_ends_at = segment_ends_at - interval '1 day', ended_at = ended_at -"
              + " interval '1 day' WHERE assessment_id = ?::uuid",
          assessment);
    }
    assertThat(look(assessment)).isEqualTo("ai_keeps_failing");
    assertThat(runs(assessment, "validation_gaps")).isEqualTo(5);
    ok(lead(world.manager, assessment, false));
    ok(lead(world.manager, assessment, true));
    assertThat(look(assessment)).isEqualTo("ai_working");
  }

  @Test
  void whatPeopleFinishedThemselvesNeedsNoFurtherTry() {
    String assessment = world.createAssessment(world.manager);
    allApplicable(assessment);
    state(assessment, "verification");
    ok(lead(world.manager, assessment, true));
    for (int n = 0; n < 5; n++) {
      assertThat(look(assessment)).as("run " + n).isEqualTo("ai_working");
      end(
          running(assessment, "validation_gaps"),
          map("outcome", "failed", "stoppedBy", "model_unavailable"));
      Fixtures.asBefore(
          "UPDATE psc.agent_run SET segment_started_at = segment_started_at - interval '1 day',"
              + " segment_ends_at = segment_ends_at - interval '1 day', ended_at = ended_at -"
              + " interval '1 day' WHERE assessment_id = ?::uuid",
          assessment);
    }
    assertThat(look(assessment)).isEqualTo("ai_keeps_failing");
    Fixtures.asBefore(
        "UPDATE psc.requirement_status SET applicability = 'not_applicable'"
            + " WHERE version_id = "
            + VERSION,
        assessment);
    assertThat(look(assessment)).isNotEqualTo("ai_keeps_failing");
  }

  @Test
  void whoTakesOverWaitsUntilTheStepUnderWayHasEnded() {
    String assessment = world.createAssessment(world.manager);
    ok(lead(world.manager, assessment, true));
    Fixtures.asBefore(
        "UPDATE psc.assessment_lead SET lease = gen_random_uuid(), lease_until = now() +"
            + " interval '5 minutes' WHERE version_id = "
            + VERSION,
        assessment);
    ok(lead(world.manager, assessment, false));
    ok(lead(world.manager, assessment, true));
    look(assessment);
    assertThat(LeadTicks.state(assessment)).isEqualTo("created");
    // The step under way ended, or its Core was lost.
    Fixtures.asBefore(
        "UPDATE psc.assessment_lead SET lease = NULL, lease_until = NULL WHERE version_id = "
            + VERSION,
        assessment);
    look(assessment);
    assertThat(LeadTicks.state(assessment)).isEqualTo("discovery");
  }

  @Test
  void nothingUnjudgedIsPassedOverAfterTheValidation() {
    String assessment = world.createAssessment(world.manager);
    allApplicable(assessment);
    state(assessment, "verification");
    ok(lead(world.manager, assessment, true));
    // Still due, for example because evidence came late: the AI looks at it now.
    assertThat(settle(assessment)).isEqualTo("ai_working");
    assertThat(runs(assessment, "validation_gaps")).isOne();
    state(assessment, "gap_analysis");
    assertThat(look(assessment)).isEqualTo("unassessed");
    assertThat(LeadTicks.state(assessment)).isEqualTo("gap_analysis");
  }

  /** What Core did in somebody's name says so in the audit trail; what they did themselves not. */
  private static void allMarkedAsLed(String assessment, String action, boolean led) {
    String events =
        " FROM psc.audit_event WHERE action = ? AND (subject_id = ? OR subject_id IN (SELECT id::text"
            + " FROM psc.assessment_version WHERE assessment_id = ?::uuid UNION SELECT id::text FROM"
            + " psc.agent_run WHERE assessment_id = ?::uuid UNION SELECT id::text FROM"
            + " psc.evidence_request WHERE assessment_id = ?::uuid))";
    Object[] of = {action, assessment, assessment, assessment, assessment};
    assertThat(Fixtures.count("SELECT count(*)" + events, of)).as(action).isPositive();
    assertThat(
            Fixtures.count(
                "SELECT count(*)"
                    + events
                    + " AND (details ->> 'led') IS DISTINCT FROM "
                    + (led ? "'true'" : "'false'"),
                of))
        .as(action)
        .isEqualTo(led ? 0 : Fixtures.count("SELECT count(*)" + events, of));
  }

  private static String input(String assessment) {
    return Fixtures.text(
        "SELECT string_agg(requirement_id, ',' ORDER BY requirement_id)"
            + " FROM psc.agent_run_requirement WHERE run_id = (SELECT id FROM psc.agent_run"
            + " WHERE assessment_id = ?::uuid ORDER BY created_at DESC LIMIT 1)",
        assessment);
  }

  @Test
  void whatTwoRunsDidNotFinishIsLeftToAPerson() {
    String assessment = world.createAssessment(world.manager);
    allApplicable(assessment);
    state(assessment, "validation");
    ok(lead(world.manager, assessment, true));
    for (int n = 0; n < 2; n++) {
      assertThat(look(assessment)).isEqualTo("ai_working");
      StartedRun run = running(assessment, "validation_gaps");
      ai.call(
          "get_assessment_state",
          run.token(),
          run.threadId(),
          UUID.randomUUID().toString(),
          json(map()));
      end(run, map("outcome", "failed"));
    }
    look(assessment);
    JsonNode progress = view(world.manager, assessment).path("progress");
    assertThat(progress.path("leftToPerson").asInt()).isEqualTo(progress.path("total").asInt());
    assertThat(progress.path("forPerson"))
        .allSatisfy(p -> assertThat(p.path("reason").asString()).isEqualTo("not_finished"));
    assertThat(runs(assessment, "validation_gaps")).isEqualTo(2);
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aConclusionWithoutASecondOpinionIsNamed(boolean accepted) {
    String assessment = world.createAssessment(world.manager);
    allApplicable(assessment);
    UUID evidence =
        AgentEvidence.readable(
            intake,
            world.tenant.id(),
            world.owner,
            assessment,
            "{\"format\":\"zip\",\"units\":[{\"name\":\"record.txt\",\"format\":\"text\","
                + "\"content\":\"No demo key was reviewed.\"}]}",
            "SDS-1.1");
    state(assessment, "validation");
    ok(lead(world.manager, assessment, true));
    assertThat(look(assessment)).isEqualTo("ai_working");
    StartedRun run = running(assessment, "validation_gaps");
    HttpResponse<String> judged =
        ai.call(
            "save_draft_finding",
            run.token(),
            run.threadId(),
            UUID.randomUUID().toString(),
            json(
                map(
                    "requirementId",
                    "SDS-1.1",
                    "proposedStatus",
                    "not_satisfied",
                    "rationale",
                    "The record says that no key was looked at",
                    "citations",
                    List.of(
                        map("kind", "catalogue", "ref", "SDS-1.1"),
                        map("kind", "evidence", "ref", evidence.toString())),
                    "quotes",
                    List.of(
                        map(
                            "evidenceId",
                            evidence.toString(),
                            "quote",
                            "No demo key was reviewed")),
                    "evidenceRead",
                    List.of(map("evidenceId", evidence.toString(), "evidenceVersion", 1)),
                    "procedures",
                    AgentToolSupport.procedures("SDS-1.1", "not_met", evidence))));
    assertThat(judged.statusCode()).as(judged.body()).isEqualTo(200);
    HttpResponse<String> left =
        ai.call(
            "request_human_review",
            run.token(),
            run.threadId(),
            UUID.randomUUID().toString(),
            json(map("subjectRef", "SDS-1.2", "reason", "No evidence was given for it")));
    assertThat(left.statusCode()).as(left.body()).isEqualTo(200);
    end(run, map("outcome", "completed"));
    state(assessment, "verification");
    for (int n = 0; n < 2; n++) {
      assertThat(look(assessment)).as("try " + n).isEqualTo("ai_working");
      assertThat(view(world.manager, assessment).path("progress").path("withoutOpinion")).isEmpty();
      StartedRun opinion = running(assessment, "verification");
      ai.call(
          "get_assessment_state",
          opinion.token(),
          opinion.threadId(),
          UUID.randomUUID().toString(),
          json(map()));
      end(opinion, map("outcome", "failed"));
    }
    // No third try: a person looks at it without one, and sees that it is missing.
    assertThat(look(assessment)).isEqualTo("reviews");
    assertThat(runs(assessment, "verification")).isEqualTo(2);
    JsonNode missing = view(world.manager, assessment).path("progress").path("withoutOpinion");
    assertThat(missing.valueStream().map(JsonNode::asString)).containsExactly("SDS-1.1");

    // The result waits for a person, who sees that and has to say what the approval rests on.
    assertThat(finding(assessment)).isEqualTo("assessor_review_required");
    String review =
        Fixtures.text(
            "SELECT id::text FROM psc.review_task WHERE assessment_id = ?::uuid"
                + " AND kind = 'finding_acceptance' AND status = 'open'",
            assessment);
    assertThat(ok(world.assessor.browser().get("/api/v1/reviews/" + review)).path("details"))
        .anyMatch(d -> "no_opinion".equals(d.path("value").asString()));
    HttpResponse<String> silent = AssessmentWorld.decide(world.assessor, review, "approve", null);
    assertThat(silent.statusCode()).as(silent.body()).isEqualTo(400);
    assertThat(silent.body()).contains("RATIONALE_REQUIRED");
    assertThat(finding(assessment)).isEqualTo("assessor_review_required");
    if (!accepted) {
      // A conclusion nobody accepts is no result: the requirement is a person's now.
      assertThat(
              AssessmentWorld.decide(world.assessor, review, "reject", "It is an old record")
                  .statusCode())
          .isEqualTo(200);
      assertThat(look(assessment)).isEqualTo("reviews"); // the one of SDS-1.2
      JsonNode progress = view(world.manager, assessment).path("progress");
      assertThat(progress.path("judged").asInt()).isZero();
      assertThat(progress.path("forPerson").findValuesAsString("reason")).contains("rejected");
      assertThat(progress.path("withoutOpinion")).isEmpty();
      // What a person said and a second one refused is not the AI's.
      Fixtures.asBefore(
          "UPDATE psc.status_proposal SET source = 'human' WHERE source = 'ai'"
              + " AND dimension = 'finding' AND version_id = "
              + VERSION,
          assessment);
      assertThat(
              view(world.manager, assessment)
                  .path("progress")
                  .path("forPerson")
                  .findValuesAsString("reason"))
          .contains("person_open")
          .doesNotContain("rejected");
      return;
    }
    HttpResponse<String> reasoned =
        AssessmentWorld.decide(world.assessor, review, "approve", "I read the record myself");
    assertThat(reasoned.statusCode()).as(reasoned.body()).isEqualTo(200);
    assertThat(finding(assessment)).isEqualTo("not_satisfied");
  }

  private static String finding(String assessment) {
    return Fixtures.text(
        "SELECT finding FROM psc.requirement_status WHERE requirement_id = 'SDS-1.1'"
            + " AND version_id = "
            + VERSION,
        assessment);
  }

  /** One kind of evidence serves two requirements; only one of them has some. */
  @Test
  void evidenceIsAskedForWhenOneOfItsRequirementsHasNone() throws Exception {
    AssessmentWorld shared =
        new AssessmentWorld(
            port,
            Files.createTempDirectory("psc-lead-shared"),
            "sds-1",
            pack ->
                PackFixtures.edit(
                    pack,
                    "evidence-definitions.json",
                    file -> {
                      for (JsonNode d : file.path("definitions")) {
                        if ("SDS-EV-KEYREV".equals(d.path("definitionId").asString())) {
                          ((ArrayNode) d.path("requirementIds")).add("SDS-1.1");
                        }
                      }
                      return file;
                    }));
    String assessment = shared.createAssessment(shared.manager);
    allApplicable(assessment);
    AgentEvidence.readable(
        intake,
        shared.tenant.id(),
        shared.owner,
        assessment,
        "{\"format\":\"zip\",\"units\":[{\"name\":\"record.txt\",\"format\":\"text\","
            + "\"content\":\"The data is encrypted.\"}]}",
        "SDS-1.1");
    state(assessment, "collection");
    ok(lead(shared.manager, assessment, true));
    assertThat(settle(assessment)).isEqualTo("evidence");
    assertThat(
            Fixtures.text(
                "SELECT string_agg(definition_id, ',' ORDER BY definition_id)"
                    + " FROM psc.evidence_request WHERE assessment_id = ?::uuid",
                assessment))
        // SDS-1.1 takes two kinds now, and nobody knows of which its file is.
        .contains("SDS-EV-KEYREV", "SDS-EV-ENC");
  }

  @Test
  void evidenceMappedAfterTheLastReadingIsRead() {
    String assessment = world.createAssessment(world.manager);
    AssessmentWorld.evidence(assessment, world.owner.userId());
    ok(lead(world.manager, assessment, true));
    assertThat(settle(assessment)).isEqualTo("ai_working");
    done(assessment, "discovery");
    assertThat(look(assessment)).isEqualTo("discovery");
    Fixtures.asBefore(
        "UPDATE psc.evidence_mapping SET created_at = now() WHERE version_id = " + VERSION,
        assessment);
    assertThat(look(assessment)).isEqualTo("ai_working");
    assertThat(runs(assessment, "discovery")).isEqualTo(2);
    done(assessment, "discovery");
  }

  @Test
  void withoutTheAiServiceItSaysSo() {
    String assessment = world.createAssessment(world.manager);
    allApplicable(assessment);
    state(assessment, "validation");
    ok(lead(world.manager, assessment, true));
    runtime.failOn("start");
    assertThat(look(assessment)).isEqualTo("ai_unavailable");
    runtime.recover();
    assertThat(look(assessment)).isEqualTo("ai_unavailable"); // no new try within a minute
    assertThat(runs(assessment, "validation_gaps")).isOne();
  }

  @Test
  void whoLostTheRightLeadsNothingAnyMore() {
    Actor former = world.actor("compliance_manager");
    String assessment = world.createAssessment(world.manager);
    ok(lead(former, assessment, true));
    Fixtures.asBefore(
        "UPDATE psc.membership SET roles = '{internal_assessor}' WHERE user_id = ?",
        former.userId());
    assertThat(look(assessment)).isEqualTo("rights_missing");
    assertThat(LeadTicks.state(assessment)).isEqualTo("created");
    // A colleague takes over.
    ok(lead(world.manager, assessment, true));
    assertThat(settle(assessment)).isEqualTo("discovery");
  }
}
